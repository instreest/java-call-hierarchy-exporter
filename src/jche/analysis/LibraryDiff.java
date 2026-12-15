// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import jche.cache.LibraryFact;
import jche.cache.LibraryIndex;
import jche.config.ProjectLayout;
import jche.util.FileHash;
import jche.util.FileTree;
import jche.util.Log;
import jche.util.Messages;

/**
 * 旧キャッシュの依存 jar（L行）と今回のクラスパスを突き合わせ、追加・変更・削除を求める。
 *
 * <h2>同一性の見方</h2>
 * ソースファイルと同じく「<b>パスと中身</b>」で見る。更新時刻は使わない。中身と関係なく変わる
 * （git のチェックアウト、コピー、CI のたびに作り直されるワークスペース、ローカルリポジトリの
 * 取り直し）ためで、使うと「中身は同じなのに全部変わった」と判定されてしまう。
 *
 * <p>中身の指紋の取り方は、jar とクラスフォルダで変える。
 * <ul>
 *   <li><b>jar</b> … 中の一覧（エントリ名・サイズ・CRC）のハッシュ。
 *       jar の末尾にある目次（セントラルディレクトリ）を読むだけで、中身を展開も読み込みもしない。
 *       CRC は zip 形式が元から持っている値なので、内容が1バイト違えば指紋も変わる。
 *       ビルドし直して並び順が変わっただけの jar を「同じ」と見られるよう、エントリ名で並べ替えてから取る。
 *       ただし同じ名前のエントリが 2 つあれば、その 2 つの目次の順は残す（JDK と JDT は後ろのものを使うので、
 *       入れ替われば JDT が読むクラスが変わる。{@link #fingerprintOf}）。
 *       目次は {@link ZipDirectory} でファイルのバイトから読む（{@link java.util.zip.ZipFile} はプロセスの中で
 *       前の目次を返しうる。下の「同じプロセスでの解析の繰り返し」）。
 *       jmod（{@code *.jmod}）のクラスは {@code classes/} の下にあり、JDT はその下をパッケージとして読むので、
 *       パッケージは {@code classes/} を外した名前から取る</li>
 *   <li><b>クラスフォルダ</b>（マルチモジュールの兄弟モジュールの target/classes 等）…
 *       {@code .class} と {@code .java} の一覧（相対パス・サイズ・内容ハッシュ）のハッシュ。
 *       JDT はクラスパスのフォルダをソースとしても読む（{@code X.class} が無いか、{@code X.java} の更新時刻の方が
 *       新しければ {@code X.java} を使う）ので、{@code .java} も数え、同じ名前の {@code .class} があるときは
 *       どちらが新しいかも指紋に入れる（更新時刻そのものは入れない）。
 *       フォルダ自身の更新時刻は中のファイルの変更を反映しないので、毎回中を歩く。
 *       JDT と同じくシンボリックリンクをたどって歩く（{@link FileTree}）</li>
 * </ul>
 * どちらも1回の走査で、指紋とパッケージ一覧の両方を作る。
 *
 * <h2>解析のあいだの書き換え</h2>
 * 指紋はパス0 で 1 回だけ取り、JDT はそのあとバッチごとに jar とクラスフォルダを読む。そのあいだに書き換えられ
 * （兄弟モジュールの clean ビルドなど）、終わったあとで同じ中身に戻されると、指紋は一致するのに、書き換えた中身で
 * 解析したブロックが残り続ける。そこで走査するときに各件の見かけ（jar は大きさ・更新時刻・fileKey、クラスフォルダは
 * 中の {@code .class} / {@code .java} の一覧と大きさ・更新時刻）を覚えておき、書き終えたときに見比べる
 * （{@link #changedSinceScan}）。変わっていれば、呼び出し側（CacheUpdater）がこの実行で解析したファイルの
 * 内容ハッシュを空にし、次の実行で解析し直させる。見かけはキャッシュに書かない（同一性は中身で見る）。
 *
 * <h2>同じプロセスでの解析の繰り返し</h2>
 * JDT は開いた jar を閉じない（ガベージコレクションまで開いたまま）。開いているあいだ、JDK は同じ jar
 * （inode と更新時刻が同じもの）の目次をプロセスの中で共有するので、同じ更新時刻のまま上書きされた jar を、
 * 解析サーバーの次の解析の JDT は前の目次で読む。目次は自分で読む（{@link ZipDirectory}）ので変化は見えるが、
 * JDT にも今の中身を読ませる必要がある。このプロセスで前に走査したときと inode・更新時刻が同じなのに指紋が違う
 * jar があれば、JDK の見ている目次が今の中身と同じになるまでガベージコレクションを促して待つ
 * （{@link #releaseStaleView}）。待ちきれなければ警告し、この実行で解析したファイルを次の実行で解析し直させる
 * （{@link #staleInProcess}）。
 *
 * <p>影響範囲は型ではなくパッケージで持つ。jar の版を差し替えると型の増減があり、
 * 「旧版にあって新版に無い型」は新しい jar からは分からないため。
 * 削除された jar はもう開けないので、パッケージは旧 L 行から取る。
 *
 * <h2>クラスごとに比べる（依存 jar の型索引）</h2>
 * 前回の実行で見たクラスの一覧（{@link LibraryIndex}。キャッシュの付き添いのファイル）が残っていれば、変わった jar を
 * クラスごとに比べ、影響範囲を次の 2 つに狭める（{@link #narrow}）。
 * <ul>
 *   <li><b>変わった型</b>（{@link #changedTypes}）… 前回も今回もあって、形（メソッドの本体を除いた中身。
 *       {@link ClassShape}）が違うクラス。その型（と入れ子の型）を名前にするファイルだけを解析し直す。形の指紋を
 *       取れなかったクラスは、中身（jar なら大きさと CRC、クラスフォルダなら内容ハッシュ）が違えば変わった型にする</li>
 *   <li><b>変わったパッケージ</b>（{@link #changedPackages}）… クラスの名前が増えた・減ったパッケージ。同じパッケージの
 *       新しい型はほかの名前を隠しうる（JLS 6.4.1）ので、今までどおりパッケージの単位で当てる</li>
 * </ul>
 * クラスが 1 つも変わっていないパッケージは、どちらにも入らない（jar の版を上げても、その jar の型を使うファイルを
 * すべて解析し直すことにはならない）。jar のファイル名が変わる版上げ（{@code lib-1.0.jar} → {@code lib-1.1.jar}。
 * 削除と追加になる）も、変わった jar を前回・今回のそれぞれでクラスパス順に重ねた表どうしを比べるので、同じように狭まる。
 *
 * <p>狭めるのは、確かに言えるときだけにする。次のときは、その jar（かパッケージ）を今までどおり「パッケージすべてが
 * 変わった」として扱う（多すぎても解析し直すファイルが増えるだけ）。
 * <ul>
 *   <li>索引が無い・読めない・前回の指紋と合わない jar、今回読めなかった jar、同じ名前のエントリが 2 つある jar</li>
 *   <li>前回か今回のクラスパスで 2 つ以上の jar にあるパッケージ（どちらの jar のクラスが使われるかは並びで決まるので、
 *       変わった jar どうしの表だけでは決められない）</li>
 *   <li>{@code .java} のあるクラスフォルダ（JDT がソースとして読むファイルの型の形は、参照するほかのクラスの中身で
 *       変わる）と、{@code package-info} の変化（パッケージの注釈）</li>
 *   <li>解析するソースに {@code module-info.java} があるプロジェクト（jar のモジュール記述子の違いが、どの
 *       パッケージが見えるかを変える）。このときは索引を使わない</li>
 * </ul>
 * マルチリリース jar の版別クラス（{@code META-INF/versions/N/}）は、その版のクラスが変われば元のクラスを変わった型にし、
 * マニフェストの {@code Multi-Release} が変われば版別クラスをすべて変わったものとして扱う。クラス以外のエントリ
 * （リソース・マニフェストのほかの項目・署名）の違いは影響範囲に入れない（JDT は型を解決するのにそれらを読まない）。
 *
 * <h2>並び順</h2>
 * jar の集合が同じでも、<b>クラスパス上の並びが変われば解決先が変わりうる</b>。
 * JDT は同名クラスを先勝ちで解決するので、同じ FQN が 2 つの jar に入っていると、
 * 順を入れ替えただけで別の型に解決される（{@code pom.xml} の依存の並べ替え、
 * {@code library.folders} の書き換えで普通に起きる）。
 *
 * <p>効くのは「同じパッケージが 2 つ以上の jar に入っている」ときだけなので、
 * パッケージごとに「そのパッケージを含む jar の並び」を作って突き合わせ、違うものだけを
 * 「変わったパッケージ」に入れる（{@link #addReorderedPackages}）。
 */
final class LibraryDiff {

    /** 今回のクラスパス（新キャッシュの L 行になる。クラスパス順） */
    final List<LibraryFact> current = new ArrayList<>();
    /**
     * 追加・変更・削除された jar のパッケージ。これらの型を参照するファイルは解析し直す。クラスごとに比べられたとき
     * （クラスの説明「クラスごとに比べる」）は、クラスの名前が増えた・減ったパッケージだけ
     */
    final Set<String> changedPackages = new HashSet<>();
    /**
     * 中身の変わった jar の型（FQN。入れ子の型の区切りは {@code .}）。名前の増減は無いので、その型（と入れ子の型）を
     * 名前にするファイルだけを解析し直す。クラスごとに比べられなかったときは空（{@link #changedPackages} が担う）
     */
    final Set<String> changedTypes = new HashSet<>();
    int added;
    int changed;
    int removed;
    /** 並びが変わって解決先が変わりうるパッケージの数（下記「並び順」） */
    int reordered;
    /**
     * 走査したときの各件の見かけ（パス -> 見かけ）。書き終えたときに見比べる（クラスの説明「解析のあいだの書き換え」）。
     * キャッシュには書かない
     */
    private final Map<Path, String> stamps = new LinkedHashMap<>();
    /**
     * JDK がこのプロセスの中で前の中身の目次を見せ続けている jar があった（クラスの説明「同じプロセスでの解析の
     * 繰り返し」）。JDT が前の中身を読んだかもしれないので、この実行で解析したファイルは次の実行で解析し直す
     */
    boolean staleInProcess;
    /** 今回の依存 jar の型索引を最後まで書けたか（{@link Index#next}。書けていなければ呼び出し側は差し替えない） */
    boolean indexWritten;

    /**
     * このプロセスで前に走査した jar の、JDK が目次を共有する鍵（{@link #sharedViewKeyOf}）-> そのとき JDK が見せて
     * いる（と考える）目次の指紋。解析サーバーは同じプロセスで解析を繰り返すので、プロセスの中で持ち越す。
     *
     * <p>鍵はパスではなく JDK の鍵で持ち、見た鍵はすべて残す。JDK は閉じられていない {@link ZipFile} が持つすべての鍵で
     * 目次を共有する（パスには依らない）ので、パスごとに最後の 1 組だけを覚えると、鍵 K1 → K2（K1 を上書きして忘れる）→ K1
     * に戻す上書きと、同じ inode を別のパス（シンボリックリンク・ハードリンク）で読む形が素通りした
     * （経緯は docs/cache-unification-qa.md の Q136）
     */
    private static final Map<String, String> seenInProcess = new ConcurrentHashMap<>();
    /** JDK の目次が今の中身と同じになるのを待つ回数と間隔（{@link #releaseStaleView}） */
    private static final int RELEASE_TRIES = 50;
    private static final long RELEASE_WAIT_MILLIS = 100;
    /** 見かけを取れなかったもの（消えていた・読めなかった）の見かけ（{@link #stamps}） */
    private static final String UNREADABLE = "-";
    /** jmod の中でクラスを置くところ（JDT はこの下をクラスパスの根として読む） */
    private static final String JMOD_CLASSES = "classes/";
    /** マルチリリース jar の版別クラスを置くところ（この下の {@code N/} の下がクラスパスの根） */
    private static final String VERSIONS = "META-INF/versions/";

    private LibraryDiff() {
    }

    boolean any() {
        return added + changed + removed + reordered > 0;
    }

    @Override
    public String toString() {
        return Messages.format("analysis.libraryDiff", added, changed, removed, reordered,
                changedPackages.size(), changedTypes.size());
    }

    /**
     * 依存 jar の型索引の読み書き（クラスの説明「クラスごとに比べる」）。
     *
     * @param previous 前回の実行が残した索引（無くてもよい）
     * @param next     今回の索引の書き先（呼び出し側が、キャッシュを書き終えたあとで {@code previous} と差し替える）
     * @param narrow   クラスごとに比べて影響範囲を狭めるか（偽なら、索引は書くが比べない）
     * @param shapes   クラスの形の指紋（{@link ClassShape}）を取るか。取ると、本体だけが変わったクラスを「変わっていない」と
     *                 見られる。新しい・変わった jar のクラスの中身を 1 回読むので、前の結果を使わない設定では取らない
     */
    record Index(Path previous, Path next, boolean narrow, boolean shapes) {
    }

    /** 依存 jar の型索引を使わずに突き合わせる（変わった jar はパッケージすべてが影響範囲になる） */
    static LibraryDiff compute(String[] classpath, List<LibraryFact> old, Path projectRoot) {
        return compute(classpath, old, projectRoot, null);
    }

    /**
     * @param classpath   JDT に渡すクラスパス（jar のパス、またはクラスフォルダ）
     * @param old         旧キャッシュの L 行。キャッシュが無ければ空
     * @param projectRoot L 行のパスを相対にする基準
     * @param index       依存 jar の型索引。null なら読みも書きもしない
     */
    static LibraryDiff compute(String[] classpath, List<LibraryFact> old, Path projectRoot, Index index) {
        Map<String, LibraryFact> oldByPath = new HashMap<>();
        for (LibraryFact l : old) {
            oldByPath.put(l.path(), l);
        }
        List<LibraryFact> scanned = new ArrayList<>();
        Map<Path, String> stamps = new LinkedHashMap<>();
        boolean[] stale = {false};
        Set<String> seen = new HashSet<>();
        // 変わった jar のクラスの一覧（変わっていない jar のぶんは索引に書いたら捨てる。ヒープに全 jar のクラスを置かない）
        Map<String, List<LibraryIndex.Entry>> changedEntries = new HashMap<>();
        // 索引は書けなくても続ける（書き手は例外を投げない。LibraryIndex.Writer）
        LibraryIndex.Writer writer = (index != null) ? new LibraryIndex.Writer(index.next()) : null;
        boolean shapes = index != null && index.shapes();
        LibraryIndex.Sections previous = shapes ? LibraryIndex.sectionsOf(index.previous()) : null;
        try {
            for (String cp : classpath) {
                Path entry = Paths.get(cp);
                String key = keyOf(entry, projectRoot);
                if (!seen.add(key)) {
                    continue;   // 同じ jar が2度渡されても1件として扱う
                }
                Scanned one = scan(entry, key, stamps, stale);
                scanned.add(one.fact());
                if (writer != null && one.fact().known()) {
                    boolean changed = !sameAs(oldByPath.get(key), one.fact());
                    if (!changed && shapes && previous.has(key, one.fact().fingerprint())) {
                        // 変わっていない jar。形の指紋は前回の索引から写す（クラスの中身を読み直さない）
                        writer.copy(previous, key);
                        continue;
                    }
                    List<LibraryIndex.Entry> entries = shapes ? withShapes(entry, one.entries()) : one.entries();
                    writer.library(key, one.fact().fingerprint(), shapes, entries);
                    if (changed) {
                        changedEntries.put(key, entries);
                    }
                }
            }
        } finally {
            if (writer != null) {
                writer.close();
            }
        }
        boolean written = writer != null && writer.written();
        Narrowing narrowing = (index != null && index.narrow())
                ? new Narrowing(index.previous(), changedEntries) : null;
        LibraryDiff diff = diff(scanned, old, narrowing);
        diff.stamps.putAll(stamps);
        diff.staleInProcess = stale[0];
        diff.indexWritten = written;
        return diff;
    }

    /**
     * クラスの一覧に形の指紋（{@link ClassShape}）を付ける。クラスの中身を読み、読んだ中身が一覧の「中身を表す値」
     * （jar は大きさと CRC、クラスフォルダは大きさ）と合うものにだけ付ける（JDK が jar の前の目次を見せているとき・読んで
     * いるあいだに書き換えられたときに、別の中身の指紋を付けない）。読めない・合わない・同じ名前が 2 つある・{@code .java} は
     * 空のまま（そのクラスは大きさと CRC で比べる）。jmod のクラスは {@code classes/} の下にある
     */
    private static List<LibraryIndex.Entry> withShapes(Path library, List<LibraryIndex.Entry> entries) {
        if (entries.isEmpty() || !comparableByClass(entries)) {
            return entries;
        }
        List<LibraryIndex.Entry> shaped = new ArrayList<>(entries.size());
        if (Files.isDirectory(library)) {
            for (LibraryIndex.Entry e : entries) {
                String shape = "";
                try {
                    byte[] bytes = Files.readAllBytes(library.resolve(e.name()));
                    if (e.rest().startsWith(bytes.length + "\t")) {
                        shape = ClassShape.of(bytes);
                    }
                } catch (IOException | RuntimeException ex) {
                    // 空のまま
                }
                shaped.add(new LibraryIndex.Entry(e.name(), e.rest(), shape));
            }
            return shaped;
        }
        String prefix = library.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jmod") ? JMOD_CLASSES : "";
        try (ZipFile zip = new ZipFile(library.toFile())) {
            CRC32 crc = new CRC32();
            for (LibraryIndex.Entry e : entries) {
                String shape = "";
                try {
                    ZipEntry entry = zip.getEntry(prefix + e.name());
                    if (entry != null) {
                        byte[] bytes;
                        try (java.io.InputStream in = zip.getInputStream(entry)) {
                            bytes = in.readAllBytes();
                        }
                        crc.reset();
                        crc.update(bytes);
                        String rest = bytes.length + "\t" + crc.getValue();
                        if (e.rest().equals(rest) || e.rest().startsWith(rest + "\t")) {
                            shape = ClassShape.of(bytes);
                            // 版別クラスは、マニフェストの Multi-Release の値（中身を表す値の 3 つ目）も形のうち
                            if (!shape.isEmpty() && e.rest().length() > rest.length()) {
                                shape += e.rest().substring(rest.length()).replace('\t', ':');
                            }
                        }
                    }
                } catch (IOException | RuntimeException ex) {
                    // 空のまま
                }
                shaped.add(new LibraryIndex.Entry(e.name(), e.rest(), shape));
            }
            return shaped;
        } catch (IOException | RuntimeException ex) {
            return entries;
        }
    }

    /** 前回の L 行と指紋まで同じか（指紋が取れなかったものは同じとみなさない。毎回「変わった」に倒す） */
    private static boolean sameAs(LibraryFact prev, LibraryFact now) {
        return prev != null && now.known() && prev.fingerprint().equals(now.fingerprint());
    }

    /** クラスパスの 1 件を走査した結果（L 行と、索引に書くクラスの一覧） */
    private record Scanned(LibraryFact fact, List<LibraryIndex.Entry> entries) {
    }

    /**
     * クラスごとに比べるための材料。
     *
     * @param previous 前回の索引のファイル
     * @param entries  今回の、変わった jar のパス -> クラスの一覧
     */
    private record Narrowing(Path previous, Map<String, List<LibraryIndex.Entry>> entries) {
    }

    /**
     * 走査したときから見かけの変わった jar・クラスフォルダ（パス。クラスパス順）。空なら変わっていない。
     * 読めなくなったもの（消えた）も、走査したときに読めなかったのに読めるようになったものも、変わったものに数える。
     * クラスの説明「解析のあいだの書き換え」
     */
    List<Path> changedSinceScan() {
        List<Path> changed = new ArrayList<>();
        for (Map.Entry<Path, String> en : stamps.entrySet()) {
            String now;
            try {
                now = stampOf(en.getKey());
            } catch (IOException | RuntimeException e) {
                now = UNREADABLE;
            }
            if (!en.getValue().equals(now)) {
                changed.add(en.getKey());
            }
        }
        return changed;
    }

    /**
     * 記録してある依存 jar（{@code recorded}。中断した実行の一時ファイルの L 行）から、今回の依存 jar
     * （{@code current}。{@link #compute} で作った {@link #current}）までの差分。クラスパスを走査し直さない。
     *
     * <p>{@link #compute}（クラスパスを走査し直して {@code recorded} と突き合わせる）と同じ答えになる。
     * {@code current} は走査した結果（{@code scanned}）そのもので（{@link #diff} は中身の変わらない jar にも旧キャッシュの
     * 要素ではなく走査した結果を残す）、{@link #diff} が見るのはそれと {@code recorded} だけだからである。
     */
    static LibraryDiff unchangedSince(List<LibraryFact> recorded, List<LibraryFact> current) {
        // 索引は旧キャッシュの L 行に対するもので、一時ファイルの L 行に対するものではないので、クラスごとには比べない
        return diff(current, recorded, null);
    }

    /**
     * @param scanned   今回のクラスパスを走査した結果（クラスパス順、パスの重複なし）
     * @param old       突き合わせる相手の L 行
     * @param narrowing クラスごとに比べるための材料。null なら変わった jar のパッケージすべてを影響範囲にする
     */
    private static LibraryDiff diff(List<LibraryFact> scanned, List<LibraryFact> old, Narrowing narrowing) {
        Map<String, LibraryFact> oldByPath = new HashMap<>();
        for (LibraryFact l : old) {
            oldByPath.put(l.path(), l);
        }
        LibraryDiff diff = new LibraryDiff();
        Set<String> seen = new HashSet<>();
        Set<String> unchanged = new HashSet<>();   // 並び順の突き合わせに使う（addReorderedPackages）
        List<LibraryFact> changedNow = new ArrayList<>();      // 今回の、変わった・足した jar（クラスパス順）
        for (LibraryFact now : scanned) {
            String key = now.path();
            seen.add(key);
            LibraryFact prev = oldByPath.get(key);
            // 指紋が取れなかったものは同一性を判定できない。毎回「変わった」に倒す（安全側）
            if (sameAs(prev, now)) {
                // 旧キャッシュの要素ではなく走査した結果を残す。指紋が同じならふつうはパッケージも同じだが、
                // パッケージの取り方を直したとき（jmod の classes/ など）に、古い取り方のパッケージを持ち越さない
                diff.current.add(now);
                unchanged.add(key);
                continue;
            }
            diff.current.add(now);
            changedNow.add(now);
            if (prev == null) {
                diff.added++;
            } else {
                diff.changed++;
            }
        }
        List<LibraryFact> changedBefore = new ArrayList<>();   // 前回の、変わった・消した jar（クラスパス順）
        for (LibraryFact l : old) {
            if (!seen.contains(l.path())) {
                diff.removed++;
                changedBefore.add(l);
            } else if (!unchanged.contains(l.path())) {
                changedBefore.add(l);   // 旧版にだけあったパッケージ・クラスも影響する
            }
        }
        if (narrowing == null) {
            for (LibraryFact l : changedNow) {
                diff.changedPackages.addAll(l.packages());
            }
            for (LibraryFact l : changedBefore) {
                diff.changedPackages.addAll(l.packages());
            }
        } else {
            diff.narrow(changedBefore, changedNow, old, scanned, narrowing);
        }
        diff.addReorderedPackages(old, unchanged);
        return diff;
    }

    /**
     * 変わった jar をクラスごとに比べ、影響範囲を {@link #changedTypes}（中身の変わった型）と {@link #changedPackages}
     * （クラスの名前が増えた・減ったパッケージ）に入れる（クラスの説明「クラスごとに比べる」）。
     *
     * <p>前回の変わった jar（{@code before}）と今回の変わった jar（{@code now}）を、それぞれクラスパス順に重ねて
     * 「エントリ名 -> 中身を表す値」の表にし（同じ名前は先の jar が勝つ。JDT と同じ）、2 つの表を比べる。変わっていない jar は
     * 表に入れないので、変わっていない jar にもあるパッケージ（2 つ以上の jar にあるパッケージ）は表では決めず、
     * パッケージの単位で当てる。
     *
     * @param before 前回の、変わった・消した jar（クラスパス順）
     * @param now    今回の、変わった・足した jar（クラスパス順）
     * @param old    前回の jar すべて
     * @param all    今回の jar すべて
     */
    private void narrow(List<LibraryFact> before, List<LibraryFact> now, List<LibraryFact> old,
                        List<LibraryFact> all, Narrowing narrowing) {
        if (before.isEmpty() && now.isEmpty()) {
            return;
        }
        // 前回か今回のクラスパスで 2 つ以上の jar にあるパッケージ。変わった jar にあれば、パッケージの単位で当てる
        Set<String> shared = new HashSet<>();
        addSharedPackages(old, shared);
        addSharedPackages(all, shared);
        Map<String, String> wanted = new HashMap<>();
        for (LibraryFact l : before) {
            if (l.known()) {
                wanted.put(l.path(), l.fingerprint());
            }
        }
        Map<String, List<LibraryIndex.Entry>> previous = LibraryIndex.read(narrowing.previous(), wanted);
        Map<String, LibraryIndex.Entry> tableBefore = new HashMap<>();
        Map<String, LibraryIndex.Entry> tableNow = new HashMap<>();
        for (LibraryFact l : before) {
            addToTable(l, previous.get(l.path()), shared, tableBefore);
        }
        for (LibraryFact l : now) {
            addToTable(l, l.known() ? narrowing.entries().get(l.path()) : null, shared, tableNow);
        }
        Set<String> names = new HashSet<>(tableBefore.keySet());
        names.addAll(tableNow.keySet());
        for (String name : names) {
            LibraryIndex.Entry was = tableBefore.get(name);
            LibraryIndex.Entry is = tableNow.get(name);
            if (was != null && is != null && (was.rest().equals(is.rest())
                    || (!was.shape().isEmpty() && was.shape().equals(is.shape())))) {
                continue;   // 中身が同じか、メソッドの本体だけが違う（形の指紋が同じ）
            }
            ClassName c = ClassName.of(name);
            if (c == null) {
                continue;
            }
            if (was == null || is == null || c.byPackage()) {
                changedPackages.add(c.pkg());   // 名前が増えた・減った（か、中の型の名前が分からない）
            } else {
                changedTypes.add(c.fqn());
                if (c.enclosing() != null) {
                    changedTypes.add(c.enclosing());
                }
            }
        }
    }

    /** 2 つ以上の jar にあるパッケージを {@code out} に足す */
    private static void addSharedPackages(List<LibraryFact> facts, Set<String> out) {
        Set<String> once = new HashSet<>();
        for (LibraryFact l : facts) {
            for (String pkg : l.packages()) {
                if (!once.add(pkg)) {
                    out.add(pkg);
                }
            }
        }
    }

    /**
     * 変わった jar 1 件のクラスを表に足す（すでにある名前は足さない。先の jar が勝つ）。クラスごとに比べられない jar
     * （一覧が無い・{@link #comparableByClass} でない）は、パッケージすべてを {@link #changedPackages} に入れる。
     * 2 つ以上の jar にあるパッケージ（{@code shared}）のクラスは表に入れず、パッケージを {@link #changedPackages} に入れる
     */
    private void addToTable(LibraryFact library, List<LibraryIndex.Entry> entries, Set<String> shared,
                            Map<String, LibraryIndex.Entry> table) {
        for (String pkg : library.packages()) {
            if (shared.contains(pkg)) {
                changedPackages.add(pkg);
            }
        }
        if (entries == null || !comparableByClass(entries)) {
            changedPackages.addAll(library.packages());
            return;
        }
        for (LibraryIndex.Entry e : entries) {
            ClassName c = ClassName.of(e.name());
            if (c != null && !shared.contains(c.pkg())) {
                table.putIfAbsent(e.name(), e);
            }
        }
    }

    /**
     * クラスごとに比べられる一覧か。同じ名前のエントリが 2 つある jar（JDT は後ろのものを使う）と、{@code .java} のある
     * クラスフォルダは比べない。{@code .java} は JDT がソースとして読み、その型の形は（クラスファイルと違って）参照する
     * ほかのクラスの中身で変わるので、ファイルの中身が同じでも「変わっていない」と言えない
     */
    private static boolean comparableByClass(List<LibraryIndex.Entry> entries) {
        Set<String> names = new HashSet<>();
        for (LibraryIndex.Entry e : entries) {
            if (!names.add(e.name()) || e.name().endsWith(".java")) {
                return false;
            }
        }
        return true;
    }

    /**
     * 索引のエントリ名が指すクラス。
     *
     * @param pkg       パッケージ（無名パッケージは {@link LibraryFact#UNNAMED_PACKAGE}）
     * @param fqn       型の FQN（入れ子の型の区切り {@code $} は {@code .} にする。I 行の型の名前と同じ綴り）
     * @param enclosing 無名クラス・ローカルクラス（{@code Outer$1}・{@code Outer$1Local}）なら、それを囲む型の FQN。
     *                  ほかのファイルからは名前にできないので、囲む型を変わった型にする。そうでなければ null
     * @param byPackage 型の単位では当てられない（クラスフォルダの {@code .java}・{@code package-info}）
     */
    private record ClassName(String pkg, String fqn, String enclosing, boolean byPackage) {

        /** クラスでないエントリ・{@code module-info} は null */
        static ClassName of(String entryName) {
            String name = entryName;
            if (name.startsWith(VERSIONS)) {
                int slash = name.indexOf('/', VERSIONS.length());
                if (slash < 0) {
                    return null;
                }
                name = name.substring(slash + 1);   // マルチリリース jar の版別クラスは、元のクラスとして数える
            }
            boolean source = name.endsWith(".java");
            if ((!source && !name.endsWith(".class")) || name.startsWith("META-INF/")) {
                return null;
            }
            String base = name.substring(0, name.lastIndexOf('.'));
            int slash = base.lastIndexOf('/');
            String simple = base.substring(slash + 1);
            if (simple.isEmpty() || simple.equals("module-info")) {
                return null;
            }
            String pkg = (slash < 0) ? LibraryFact.UNNAMED_PACKAGE : base.substring(0, slash).replace('/', '.');
            String prefix = (slash < 0) ? "" : pkg + ".";
            String enclosing = null;
            for (int i = simple.indexOf('$'); i >= 0; i = simple.indexOf('$', i + 1)) {
                if (i > 0 && i + 1 < simple.length() && Character.isDigit(simple.charAt(i + 1))) {
                    enclosing = prefix + simple.substring(0, i).replace('$', '.');
                    break;
                }
            }
            return new ClassName(pkg, prefix + simple.replace('$', '.'), enclosing,
                    source || simple.equals("package-info"));
        }
    }

    /**
     * クラスパスの並びが変わったことで解決先が変わりうるパッケージを、changedPackages へ足す。
     *
     * <p>パッケージごとに「そのパッケージを含む jar の、クラスパス順の並び」を作り、
     * 旧 L 行から作ったものと突き合わせる。並びが違えば、そのパッケージの同名クラスは
     * 別の jar のものに解決されうるので、そのパッケージの型を参照するファイルを解析し直す。
     *
     * <p>突き合わせるのは<b>新旧に共通していて、中身も変わっていない jar だけ</b>。
     * そうしないと、jar を 1 本足した・消した・差し替えただけで「並びが変わった」と数えてしまう
     * （追加・変更・削除はすでにそれぞれ数えていて、パッケージも changedPackages に入っている）。
     * 絞ることで、ここが数えるのは「純粋な並び替え」だけになる。
     *
     * <p>1 つの jar にしかないパッケージは、どこに並んでいても解決先が変わらないので見ない。
     * 同じパッケージを 2 本以上の jar が持つ構成でなければ、突き合わせるものが無く、
     * 実質そのまま戻る。
     *
     * @param unchanged 新旧で指紋まで一致した jar のパス
     */
    private void addReorderedPackages(List<LibraryFact> old, Set<String> unchanged) {
        Map<String, List<String>> before = duplicatedPackages(old, unchanged);
        if (before.isEmpty()) {
            return;
        }
        Map<String, List<String>> after = duplicatedPackages(current, unchanged);
        for (Map.Entry<String, List<String>> en : before.entrySet()) {
            if (!en.getValue().equals(after.get(en.getKey()))) {
                reordered++;
                changedPackages.add(en.getKey());
            }
        }
    }

    /**
     * 2 つ以上の jar に入っているパッケージだけを「パッケージ -> jar のクラスパス順の並び」にする。
     *
     * @param keep 数える jar のパス（新旧で指紋まで一致したものだけを渡す）
     */
    private static Map<String, List<String>> duplicatedPackages(List<LibraryFact> facts, Set<String> keep) {
        Map<String, List<String>> byPackage = new LinkedHashMap<>();
        for (LibraryFact l : facts) {
            if (!keep.contains(l.path())) {
                continue;
            }
            for (String pkg : l.packages()) {
                byPackage.computeIfAbsent(pkg, k -> new ArrayList<>()).add(l.path());
            }
        }
        byPackage.values().removeIf(jars -> jars.size() < 2);
        return byPackage;
    }

    /**
     * クラスパスの1件を1回走査して、指紋とパッケージ一覧を作る。読めなければ指紋は空文字。
     * あわせて見かけを {@code stamps} に入れ、JDK が前の中身の目次を見せ続けていて解き放てなければ
     * {@code stale[0]} を真にする。
     *
     * <p>読めなかったもの（zip でない・書きかけ・パス0 の時点で消えていた）の見かけも入れる（取れなければ
     * {@link #UNREADABLE}）。読めなかったものは L 行にパッケージが無いので、あとで消えても変わっても、それを
     * 使うファイルを解析し直す手がかりが無い。解析のあいだに読める中身になって JDT がそれを読んだときに、書き終えたときの
     * 見比べ（{@link #changedSinceScan}）で気づけるようにする
     */
    private static Scanned scan(Path entry, String key, Map<Path, String> stamps, boolean[] stale) {
        String stamp = null;
        try {
            if (Files.isDirectory(entry)) {
                return scanClassFolder(entry, key, stamps);
            }
            // 見かけは中を読む前に取る（読んでいるあいだの書き換えも、書き終えたときに見比べて気づけるように）
            stamp = stampOfFile(entry);
            Scanned one = scanJar(entry, key, stale);
            stamps.put(entry, stamp);
            return one;
        } catch (IOException | RuntimeException e) {
            Log.warn(Messages.format("analysis.libraryUnreadable", entry, e));
            stamps.put(entry, (stamp != null) ? stamp : UNREADABLE);
            return new Scanned(new LibraryFact(key, "", List.of()), List.of());
        }
    }

    /**
     * jar の目次（セントラルディレクトリ）だけを読んで、指紋とパッケージを作る。
     * 中身の展開も読み込みもしないので、大きな jar でも件数に比例するだけで済む。
     *
     * <p>指紋はディスクのバイト（{@link ZipDirectory}）から作るが、その前に JDT と同じ読み手（{@link ZipFile}。同じ JDK）で
     * 開けるかも確かめる。{@code ZipFile} が受け付けない壊れ方（圧縮方式が stored・deflate 以外・暗号化の印・終わりの記録の
     * コメント長がファイルの終わりを越える・コメントが UTF-8 でない など）を {@link ZipDirectory} は見ないので、JDT が
     * 「読めない」としてクラスパスから外した jar に普通の指紋を作り、「依存 jar を読めません」の警告が出ず、同じ目次の正しい
     * jar に直しても指紋が変わらず解析し直さなかった。{@code ZipFile} の検査を移植すると JDK の版ごとの違いで食い違って
     * いくので、移植せずに開いて閉じる。開けなければ {@link IOException} で、読めない jar の道（警告・空の指紋）に乗る
     * （経緯は docs/cache-dependency-jars-qa.md の Q22）
     */
    private static Scanned scanJar(Path jar, String key, boolean[] stale) throws IOException {
        new ZipFile(jar.toFile()).close();   // 開けるかだけを見る（目次は下でファイルのバイトから読む）
        // JDT と同じ見分け方（拡張子。org.eclipse.jdt.internal.compiler.util.Util#archiveFormat）
        boolean jmod = jar.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jmod");
        TreeSet<String> packages = new TreeSet<>();
        List<Line> lines = new ArrayList<>();
        List<Line> classes = new ArrayList<>();   // 索引に書くクラス（jmod は classes/ を外した名前）
        boolean versioned = false;
        for (ZipDirectory.Entry e : ZipDirectory.read(jar)) {
            Line line = new Line(e.name(), e.size() + "\t" + e.crc());
            lines.add(line);
            String name = e.name();
            if (jmod) {
                if (!name.startsWith(JMOD_CLASSES)) {
                    continue;
                }
                name = name.substring(JMOD_CLASSES.length());
            }
            addPackageOf(packages, name);
            if (name.endsWith(".class")) {
                classes.add(jmod ? new Line(name, line.rest()) : line);
                versioned |= name.startsWith(VERSIONS);
            }
        }
        String fingerprint = fingerprintOf(lines);
        checkSharedView(jar, fingerprint, stale);
        // 版別クラスを JDT が読むかはマニフェストの Multi-Release で決まるので、その値も版別クラスの「中身を表す値」に入れる
        String release = versioned ? multiReleaseOf(jar) : "";
        classes.sort(Comparator.comparing(Line::name));
        List<LibraryIndex.Entry> entries = new ArrayList<>(classes.size());
        for (Line c : classes) {
            entries.add(new LibraryIndex.Entry(c.name(),
                    c.name().startsWith(VERSIONS) ? c.rest() + "\t" + release : c.rest(), ""));
        }
        return new Scanned(new LibraryFact(key, fingerprint, new ArrayList<>(packages)), entries);
    }

    /**
     * マニフェストの {@code Multi-Release} の値（小文字。無ければ空文字。マニフェストを読めなければ {@code ?}）。
     * 版別クラス（{@code META-INF/versions/N/}）のある jar でだけ読む
     */
    private static String multiReleaseOf(Path jar) {
        try (JarFile file = new JarFile(jar.toFile(), false)) {
            Manifest manifest = file.getManifest();
            String value = (manifest == null) ? null
                    : manifest.getMainAttributes().getValue(Attributes.Name.MULTI_RELEASE);
            return (value == null) ? "" : value.trim().toLowerCase(Locale.ROOT);
        } catch (IOException | RuntimeException e) {
            return "?";
        }
    }

    /**
     * このプロセスで前に JDK の鍵（{@link #sharedViewKeyOf}）が同じ jar を走査していて指紋が違えば、JDK が前の目次を
     * 共有し続けているかもしれない。今の中身と同じになるまで解き放つ。解き放てなければ警告し、{@code stale[0]} を真にする
     * （クラスの説明「同じプロセスでの解析の繰り返し」）。
     *
     * <p>{@link #seenInProcess} は鍵ごとに「JDK が見せている（と考える）目次の指紋」を持つ。解き放てなかったときは前の指紋を
     * 残す。今の指紋に置き換えると、次の解析では指紋が一致して確かめず、JDK が前の目次を見せたままなのに、
     * この実行で内容ハッシュを空にしたファイルを前の目次で解析し直して、正しいものとして書いてしまう。
     * 一致したとき・解き放てたときだけ、その鍵の記録を置き換える（ほかの鍵の記録は消さない。鍵を戻す上書きに備える）
     */
    private static void checkSharedView(Path jar, String fingerprint, boolean[] stale) throws IOException {
        String jdkKey = sharedViewKeyOf(jar);
        String before = seenInProcess.get(jdkKey);
        if (before != null && !before.equals(fingerprint) && !releaseStaleView(jar, fingerprint)) {
            stale[0] = true;
            Log.warn(Messages.format("analysis.libraryStaleInProcess", jar));
            return;   // 前の指紋を残す（次の解析でもまた確かめる）
        }
        seenInProcess.put(jdkKey, fingerprint);
    }

    /**
     * JDK が {@link ZipFile} の目次を共有する鍵（{@code ZipFile.Source.Key} と同じ見方）。更新時刻と fileKey（inode）で、
     * fileKey が取れない環境（Windows）では絶対パス。パス無しだと、同じ更新時刻の別の jar と衝突する。
     * シンボリックリンクはたどる（{@link Files#readAttributes} の既定。JDK も同じ）ので、別のパスから読む同じ inode は同じ鍵になる
     */
    private static String sharedViewKeyOf(Path jar) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(jar, BasicFileAttributes.class);
        Object fileKey = attrs.fileKey();
        return attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS) + "\t"
                + ((fileKey != null) ? fileKey.toString() : jar.toAbsolutePath().normalize().toString());
    }

    /**
     * JDK（{@link ZipFile}）の見せる目次から作った指紋が、ファイルのバイトから読んだ指紋と同じになるまで、
     * ガベージコレクションを促して待つ（JDT が閉じずに捨てた {@link ZipFile} が片付けば、JDK は目次を読み直す）。
     *
     * @return 同じになったか
     */
    private static boolean releaseStaleView(Path jar, String fingerprint) {
        for (int i = 0; i < RELEASE_TRIES; i++) {
            if (fingerprint.equals(sharedViewFingerprintOf(jar))) {
                return true;
            }
            System.gc();
            try {
                Thread.sleep(RELEASE_WAIT_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return fingerprint.equals(sharedViewFingerprintOf(jar));
    }

    /** JDK（{@link ZipFile}）の見せる目次から作った指紋。読めなければ空文字 */
    private static String sharedViewFingerprintOf(Path jar) {
        List<Line> lines = new ArrayList<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            for (Enumeration<? extends ZipEntry> it = zip.entries(); it.hasMoreElements();) {
                ZipEntry e = it.nextElement();
                lines.add(new Line(e.getName(), e.getSize() + "\t" + e.getCrc()));
            }
        } catch (IOException | RuntimeException e) {
            return "";
        }
        return fingerprintOf(lines);
    }

    /**
     * クラスフォルダを1回歩いて、指紋とパッケージを作る。見かけ（中の {@code .class} / {@code .java} の一覧と
     * 大きさ・更新時刻）も同じ走査で {@code stamps} に入れる。各ファイルの見かけは中を読む前に取る
     */
    private static Scanned scanClassFolder(Path dir, String key, Map<Path, String> stamps) throws IOException {
        TreeSet<String> packages = new TreeSet<>();
        List<Line> lines = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        Map<String, Long> classTimes = new HashMap<>();    // 拡張子を除いた相対パス -> .class の更新時刻（ミリ秒）
        Map<String, Long> sourceTimes = new HashMap<>();   // 拡張子を除いた相対パス -> .java の更新時刻（ミリ秒）
        Map<String, Line> sources = new HashMap<>();
        FileTree.forEachFile(dir, (p, attrs) -> {
            String rel = relativeOf(dir, p);
            boolean isClass = rel.endsWith(".class");
            if (!isClass && !rel.endsWith(".java")) {
                return;
            }
            seen.add(stampLineOf(rel, attrs));
            Line line = new Line(rel, attrs.size() + "\t" + FileHash.of(p));
            String base = rel.substring(0, rel.lastIndexOf('.'));
            // JDT は .java もそのパッケージの型として読む。パッケージの決め方は .class と同じにする
            addPackageOf(packages, base + ".class");
            if (isClass) {
                lines.add(line);
                classTimes.put(base, attrs.lastModifiedTime().toMillis());
            } else {
                sourceTimes.put(base, attrs.lastModifiedTime().toMillis());
                sources.put(base, line);
            }
        });
        for (Map.Entry<String, Line> en : sources.entrySet()) {
            // JDT（ClasspathDirectory）は X.class があっても、X.java の更新時刻（ミリ秒）の方が新しければ X.java を読む。
            // どちらを読むかだけを指紋に入れる（更新時刻そのものを入れると、チェックアウトのたびに変わる）
            Long classTime = classTimes.get(en.getKey());
            String which = (classTime == null) ? "source-only"
                    : (sourceTimes.get(en.getKey()) > classTime) ? "source" : "class";
            lines.add(new Line(en.getValue().name(), en.getValue().rest() + "\t" + which));
        }
        stamps.put(dir, stampOfLines(seen));
        String fingerprint = fingerprintOf(lines);   // lines を名前の順に並べ替える
        List<LibraryIndex.Entry> entries = new ArrayList<>(lines.size());
        for (Line line : lines) {
            entries.add(new LibraryIndex.Entry(line.name(), line.rest(), ""));
        }
        return new Scanned(new LibraryFact(key, fingerprint, new ArrayList<>(packages)), entries);
    }

    /** 見かけ（書き終えたときに見比べる）。jar は大きさ・更新時刻・fileKey、フォルダは中の一覧と大きさ・更新時刻 */
    private static String stampOf(Path entry) throws IOException {
        if (!Files.isDirectory(entry)) {
            return stampOfFile(entry);
        }
        List<String> seen = new ArrayList<>();
        FileTree.forEachFile(entry, (p, attrs) -> {
            String rel = relativeOf(entry, p);
            if (rel.endsWith(".class") || rel.endsWith(".java")) {
                seen.add(stampLineOf(rel, attrs));
            }
        });
        return stampOfLines(seen);
    }

    private static String stampOfFile(Path file) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
        return attrs.size() + "\t" + attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS) + "\t" + attrs.fileKey();
    }

    private static String stampLineOf(String rel, BasicFileAttributes attrs) {
        return rel + "\t" + attrs.size() + "\t" + attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS);
    }

    private static String stampOfLines(List<String> lines) {
        Collections.sort(lines);
        return FileHash.ofText(String.join("\n", lines));
    }

    private static String relativeOf(Path dir, Path file) {
        return dir.relativize(file).toString().replace('\\', '/');
    }

    /** 指紋の一覧の 1 行（エントリ名と、TAB で区切った残りの列） */
    private record Line(String name, String rest) {
    }

    /**
     * 一覧をエントリ名で並べ替えてハッシュにする。並び順に振り回されないため。
     *
     * <p>並べ替えは名前だけで、同じ名前の行は元の順（jar の目次の順）のまま残す（安定な並べ替え）。JDK と JDT は
     * 同じ名前のエントリのうち目次の後ろのものを使うので、その順が入れ替わると JDT が読むクラスが変わる。行全体で
     * 並べ替えていたときは、入れ替えても指紋が同じで、古い事実を再利用していた。名前がどれも違えば、行全体で
     * 並べ替えたときと同じ並びになる（名前に TAB より小さい文字が無い限り。指紋は以前と変わらない）
     */
    private static String fingerprintOf(List<Line> lines) {
        lines.sort(Comparator.comparing(Line::name));
        StringBuilder sb = new StringBuilder();
        for (Line line : lines) {
            sb.append(line.name()).append('\t').append(line.rest()).append('\n');
        }
        return FileHash.ofText(sb.toString());
    }

    /**
     * project.root 配下なら相対パス（プロジェクトを移動しても同じ jar と分かる）、外なら絶対パス。
     * 綴りは {@link ProjectLayout#pathKeyOf}（名前の中の {@code \} を区切りと取り違えない）
     */
    private static String keyOf(Path jar, Path projectRoot) {
        Path abs = jar.toAbsolutePath().normalize();
        if (abs.startsWith(projectRoot)) {
            return ProjectLayout.pathKeyOf(projectRoot.relativize(abs));
        }
        return ProjectLayout.pathKeyOf(abs);
    }

    /**
     * "a/b/C.class" のようなエントリ名からパッケージ "a.b" を集める（jar とクラスフォルダで共通）。
     * META-INF 配下（マルチリリース jar の版別クラス等）は含めない。
     *
     * <p>根にあるクラス（デフォルトパッケージのクラス {@code Base.class}）は {@link LibraryFact#UNNAMED_PACKAGE} にする。
     * ほかのパッケージのソースからは参照できないが、無名パッケージのソースからは参照できる（JLS 7.4.2）。以前は除いて
     * いたので、そのクラスを変えた・足した・消した・並びを変えた jar でも、それを使う無名パッケージのソースを解析し直さな
     * かった。{@code module-info.class} は型ではない（モジュールの jar の根に必ずある）ので除く
     */
    private static void addPackageOf(Set<String> packages, String entryName) {
        if (!entryName.endsWith(".class") || entryName.startsWith("META-INF/")) {
            return;
        }
        int slash = entryName.lastIndexOf('/');
        if (slash > 0) {
            packages.add(entryName.substring(0, slash).replace('/', '.'));
        } else if (slash < 0 && !entryName.equals("module-info.class")) {
            packages.add(LibraryFact.UNNAMED_PACKAGE);
        }
    }
}
