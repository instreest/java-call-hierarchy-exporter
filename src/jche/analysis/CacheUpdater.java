// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

import java.io.BufferedWriter;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import jche.cache.BlockChecksum;
import jche.cache.CacheFormat;
import jche.cache.CacheReader;
import jche.cache.ConstantFact;
import jche.cache.DependenciesRow;
import jche.cache.FileAnalysis;
import jche.cache.FileRow;
import jche.cache.LibraryFact;
import jche.cache.LibraryIndex;
import jche.cache.TempFiles;
import jche.cache.TypeFact;
import jche.analysis.CallEdgeExtractor.SourceFile;
import jche.config.Config;
import jche.config.ProjectLayout;
import jche.util.FileHash;
import jche.util.Log;
import jche.util.Progress;
import jche.util.RunControl;
import jche.util.Messages;

/**
 * フェーズ1: 旧キャッシュを先頭から読みながら新キャッシュを書き出す、ストリーミングマージ（差分更新）。
 *
 * <p><b>規則の正本は docs/cache-design.md</b>（「差分更新」の規則の一覧と、その下の各節）。どのファイルを解析し直すか・
 * なぜそうするかは文書に書き、規則を変えるときは文書の側を先に直す。ここに書くのは、その規則を<b>どの順に・どの入出力で
 * 行うか</b>（パス0〜5 の手順）と、規則がコードのどこにあるかの対応だけ。規則の理由や例をここに写さない
 * （写すと 2 か所を直すことになり、片方が古くなる）。
 *
 * <h2>ヒープに持つもの</h2>
 * 1ファイル分の結果が出来るたびにキャッシュファイルへ直接書き出して破棄するため、全件保持は不要。
 * ヒープ常駐は「ソースファイルの一覧＋サイズ」「変わった型の集合」と、書き写すブロックの位置（ブロックあたり
 * 数十バイトの配列）だけ。未解決呼び出しの件数も、この過程で同時に数える（溜め込まない）。
 * パース自体は {@link CallEdgeExtractor#BATCH_SIZE} 件ずつまとめて行う（1ファイルずつでは規模に比例して遅くなるため）。
 * 全件解析と差分更新とでは一緒に JDT に渡すファイルが違うので、事実はバッチの組み方に依らないようにしてある
 * （{@link CallEdgeExtractor#analyzeBatch}。docs/cache-design.md の「JDT に一緒に渡すファイル（バッチ）」）。
 *
 * <h2>手順</h2>
 * キャッシュ（{@code analysis-cache.tsv}。行の形は {@link jche.cache.CacheFormat}）は、ソースファイル 1 つにつき
 * 1 ブロック。一時ファイルに書いてから本物に差し替える。括弧の中の「」は下の「規則とコードの対応」の項目。
 * <pre>
 *   始め  … 以前の形式が残した {@code dataflow-cache.tsv} と、残った一時ファイルを消す。前回が途中で終わっていれば、
 *           その一時ファイルを退避する（「中断した実行からの引き継ぎ」）。旧キャッシュを 1 回だけ開く。
 *   パス0 … 旧キャッシュのヘッダ（形式・ソースレベル・文字コード・JDK・JDT・ソースフォルダの並び。フォルダを足した・
 *           外しただけなら使い続ける。{@link CacheFormat#headerReusable}）と
 *           先頭の行の検査値（T 行の最後の列）を検証し、合わなければ丸ごと捨てる。
 *           L 行（解析時の依存 jar）を読んで今回のクラスパスと突き合わせ、追加・変更・削除された jar をクラスごとに比べて、
 *           変わった jar の型と、クラスの名前が増えた・減ったパッケージを集める（{@link LibraryDiff}。依存 jar の型索引
 *           {@link LibraryIndex} と比べる。比べられないときは、その jar のパッケージすべて）。
 *           ソースフォルダか jar が変わっていれば、JDT が今回のクラスパスを受け付けるかを確かめ、
 *           受け付けなければ旧キャッシュを使わない（{@link #environmentStillAccepted}）。
 *   パス1 … 旧キャッシュを順に読み、サイズと内容ハッシュが一致し、ブロックの検査値（F 行の crc）も合うファイル
 *           （有効）を覚える（「同一性」）。無効・消滅したファイルのブロックが宣言していた型（H 行）を「変わった型」として
 *           集め、型を宣言していなかった無効なブロック・検査値の合わないブロックは置き場所のパッケージを中身の分からない
 *           パッケージにする（「解析に失敗したファイル」）。どのブロックの H 行の親型も部分型の索引に足す（「親型の連鎖」）。
 *           有効なブロックの自分の宣言の指紋（I 行の最後の列。「宣言の連鎖」）もここで覚える。
 *           今のソースに無いファイルと同じコンパイル単位の名前のファイルも有効から外す
 *           （{@link SameUnitFiles#pairedWithDeleted}）。
 *           旧キャッシュを行として読むのはこの 1 回だけ。有効なブロックの依存（I 行）は一時ファイル
 *           （依存の索引。{@link DepsIndex}）に書き、ファイル上の範囲と F 行の件数は配列に覚えておく（パス3・パス5 が使う）。
 *           最終行（Z 行）のブロック数が合わない・読めないキャッシュは、丸ごと捨てて全件解析し直す。
 *   （解析するファイルが 1 つも無く、先頭の行も同じなら、旧キャッシュをそのまま残してここで終わる。
 *     {@link #canKeepAsIs}。旧キャッシュが書き手の書くとおりの形でない（空行・CRLF）ときは書き直す）
 *   パス2 … 変更・追加されたファイルを解析して新キャッシュへ書く（引き継げるブロックは解析せずに写す）。
 *           そのファイルが宣言する型も「変わった型」に加える（改名・追加に備える）。H 行の親型は部分型の索引に足す。
 *           前回どのブロックも宣言していなかったトップレベルの型のパッケージは「新しい型ができたパッケージ」としても
 *           覚える（「新しい型」）。
 *   パス3 … 依存の索引を読み、有効なブロックのうち規則（{@link StaleRule}）に当たるものを再解析に回す
 *           （{@link StaleTypes}。索引を書けなかったときは旧キャッシュから I 行を読む。結果は変わらない）。
 *           その前に、型解決に失敗していたブロック（F 行の解決状態が FAILED）をすべて回す
 *           （「型解決に失敗していたファイル」）。
 *   パス4 … パス3で再解析に回したファイルを解析し、追記する。解析し直したファイルの型を「変わった型」に加えるか
 *           （{@link ReanalysisCascade}。「宣言の連鎖」）を決め、加えたらパス3へ戻る。「変わった型」が増えなくなるまで
 *           繰り返す。
 *   パス5 … 最後まで有効だったブロックを、F 行ごとそのまま書き写す（行に戻さず、バイトの範囲のまま）。最終行（Z 行）を書く。
 *   終わり … 解析のあいだにソース・依存 jar が書き換えられていないかを見直す（「実行中に書き換えられたソース」）。
 *           旧キャッシュを閉じ、一時ファイルを本物に差し替え、依存 jar の型索引も差し替える。依存の索引は実行の
 *           終わりに（失敗しても）消す。
 * </pre>
 *
 * <h2>規則とコードの対応</h2>
 * 規則の中身・理由・確かめている検査は、どれも docs/cache-design.md の各節にある。ここは、その節とコードを結ぶ索引。
 * <dl>
 *   <dt>同一性</dt>
 *   <dd>同じファイルかは<b>相対パス・サイズ・内容ハッシュ</b>で見る。更新時刻は記録も参照もしない（{@link #isValidBlock}。
 *       依存 jar は {@link LibraryDiff}、ソース一覧は {@link #fingerprintOf}）。
 *       文書の「何をもって『同じファイル』とみなすか」</dd>
 *   <dt>宣言の連鎖</dt>
 *   <dd>中身の変わっていないファイルを解析し直したとき、自分の宣言の指紋（宣言と定数の値。材料は
 *       {@link jche.cache.FileAnalysis#declarationKeys} と TypeContextTracker#recordDeclarations、K 行は
 *       {@link jche.cache.ConstantFact}）が旧キャッシュと違う・旧キャッシュの I 行が変わった jar に触れていて、解析し直した
 *       型が変わった jar の型を継承している（{@link StaleTypes#inheritsChangedLibrary}）・型解決に失敗していたか
 *       中身の分からないパッケージに触れていた・sealed な型かアノテーション型を宣言する
 *       （{@link jche.cache.FileAnalysis#cascadesWhenReanalysed}）のどれかなら、宣言する型を「変わった型」に加えてパス3 へ
 *       戻る（{@link ReanalysisCascade}・{@code BlockWriter#shouldCascade}）。
 *       文書の「宣言と定数の値が変わったとき」「定数の値を変えたとき」。
 *       経緯は docs/cache-unification-qa.md の Q83・Q84・Q89・Q144</dd>
 *   <dt>親型の連鎖</dt>
 *   <dd>ある型が「変わった型」になったら、その部分型もすべて（推移的に）「変わった型」にする。部分型は H 行の親型の列から
 *       作る索引で引き（{@link StaleTypes#register}）、「変わった型」はどの時点でも索引について部分型で閉じている。
 *       jar の型の親は H 行に無いので、書き手が名前にした型の頭を I 行に載せる（BindingNames#noteHeaderTypes。選ばれなかった
 *       オーバーロードの引数の型は {@link BindingNames#noteCandidates}）。
 *       文書の「差分更新」の「親の親が変わった」。経緯は docs/cache-unification-qa.md の Q77・Q78・Q86</dd>
 *   <dt>新しい型</dt>
 *   <dd>前回どのブロックも宣言していなかった型（{@link StaleTypes#declaredInValidBlock} で見る）は、名前を隠す・
 *       パッケージと衝突する形で、I 行に触れずに他のファイルの解決を変える。型かパッケージの単位で当て、名前の一部は
 *       照合しない（{@link StaleTypes#touches}・{@code StaleTypes#underChangedType}・
 *       {@link StaleTypes#collidesWithChangedPackage}。jar の型は {@link StaleTypes#touchesLibrary}、jar の無名パッケージは
 *       {@link LibraryFact#UNNAMED_PACKAGE}）。
 *       文書の「差分更新」の規則の一覧と「前回は無かった型ができた」、「依存 jar を変えたとき」。
 *       経緯は docs/cache-unification-qa.md の Q54・Q87・Q131</dd>
 *   <dt>型解決に失敗していたファイル</dt>
 *   <dd>F 行の解決状態が {@code FAILED} のブロック（書き手が決めて書く。{@link jche.cache.FileAnalysis#resolutionFailed}。
 *       失敗した箇所は X 行＝{@link jche.cache.ResolutionFailure}）は、何かが変わった実行（{@link StaleTypes#isEmpty} で
 *       ない）では名前を照合せず必ず解析し直す（{@code #reanalyzeDependents} の最初）。何も変わっていない実行では
 *       解析し直さない。どの失敗も足りない型の名前で説明できたブロック（解決状態が {@code NAMED}。
 *       {@link FailureExplainer}）は、必ず解析し直す代わりに、ほかのブロックと同じく I 行の名前で当てる。
 *       文書の「差分更新」の「型解決に失敗していたファイル」。経緯は docs/unresolved-names-qa.md</dd>
 *   <dt>型階層が変わったとき</dt>
 *   <dd>親の付け替え・インターフェースの追加・入れ子の型の追加で型階層（H 行）が変わっても、全件解析には切り替えず、
 *       ほかの変化と同じく依存で選ぶ（書き換えたファイルの型と、その部分型が「変わった型」になる。jar の型の親が
 *       変わったときは、その型を継承するソースの型を変わった型にする。{@link BlockWriter#libraryDriven}）。
 *       文書の「差分更新」の「型階層が変わった」。経緯は docs/cache-unification-qa.md の Q131・Q145</dd>
 *   <dt>解析に失敗したファイル</dt>
 *   <dd>事実を書けなかったファイル（JDT のスタックが溢れた・JDT が止まった。{@link CallEdgeExtractor#analyzeBatch}）には
 *       印のブロック（内容ハッシュは空）を書き、置き場所のパッケージを「中身の分からないパッケージ」にして、変わった jar の
 *       パッケージと同じ決まりで扱う（{@link StaleTypes#addOpaque}・{@code BlockWriter#failed}）。検査値の合わない
 *       （壊れた）ブロックも同じ。文書の「差分更新」の「解析に失敗したファイル」と「壊れたキャッシュ」。
 *       経緯は docs/cache-unification-qa.md の Q62・Q138</dd>
 *   <dt>実行中に書き換えられたソース</dt>
 *   <dd>内容ハッシュは解析の前に取り、JDT はそのあとで読むので、そのあいだに書き換えられたファイルは F 行の内容ハッシュを
 *       空にして、次の実行で必ず解析し直させる。解析したファイルは JDT が読んだ直後にハッシュを取り直し
 *       （{@link BlockWriter#hashAfterParse}）、書き終えたらソースの大きさと更新時刻・消えた／増えたソース
 *       （{@link #invalidateChangedDuringRun}）と、依存 jar・クラスフォルダの見かけ
 *       （{@link #invalidateClasspathChangedDuringRun}）を見直す。更新時刻は実行のあいだの見張りにだけ使い、キャッシュには
 *       書かない。文書の「解析のあいだにソースや依存 jar を書き換えたとき」</dd>
 *   <dt>中断した実行からの引き継ぎ</dt>
 *   <dd>前回の実行が残した一時ファイル（{@code .tmp}）のうち、ソース一覧と依存 jar が今回と同じで、書き終えているブロックは
 *       解析せずに引き継ぐ（{@code #takeOverPartial}・{@code #salvageFrom}）。文書の「実行を途中で止めたとき」</dd>
 * </dl>
 *
 * <h2>旧キャッシュの読み方（1 つのチャネル）</h2>
 * 旧キャッシュは実行の最初に 1 回だけ開き（{@link #openOldCache}）、パス0 のヘッダ、パス1 の全体、パス3 の I 行
 * （索引を書けなかったとき）、パス5 の書き写しまで、同じチャネルで読む。パス5 はパス1 で覚えたバイトの範囲を
 * そのまま写すので、名前で開き直すと、そのあいだに差し替えられた別のファイルの、関係の無い範囲を写しかねない。
 * 読むたびに大きさが開いたときのままかを確かめ、違えば止める（{@link #checkOldCacheUnchanged}。パス1 の中なら
 * 読めないキャッシュとして丸ごと捨て、パス3・パス5 なら解析を失敗にする）。
 * 同じキャッシュのフォルダを使う実行は、フェーズ1 とフェーズ2 のあいだ錠で 1 つずつにしてある
 * （{@link jche.cache.CacheLock}。{@code jche.Exporter} が取る）ので、ふつうは差し替えも書き換えも起きない。
 *
 * <h2>一時ファイル</h2>
 * キャッシュ本体の一時ファイル（{@code .tmp}。中断からの引き継ぎに使う）のほかに、パス1 が書いて
 * パス3 が読む依存の索引（{@link DepsIndex}。{@link TempFiles}）を使う。強制終了（SIGINT / SIGTERM）のときは
 * JVM の終了フックが消し、それでも残ったものは実行の最初に消す。
 * 文書の「1 回の実行で読む回数と一時ファイル」
 *
 * <h2>部品（同じパッケージの package-private なクラス）</h2>
 * <pre>
 *   {@link StaleRule}           中身の変わっていないブロックを解析し直す規則の表（文書の「規則の一覧」と同じ名前）
 *   {@link StaleTypes}          「変わった型」とパッケージの集合。どのブロックを解析し直すかの判定（パス1〜4）
 *   {@link ReanalysisReason}    解析し直す理由（集計の内訳）
 *   {@link ReanalysisCascade}   解析し直したファイルの型を「変わった型」に加えるか（宣言の連鎖）
 *   {@link BlockWriter}         解析結果を 1 ブロックとして書く（行の並び・記号表・I 行・検査値。パス2〜4 の受け手）
 *   {@link OldBlock}            パス1 で読んでいる途中の旧キャッシュのブロック 1 つ
 *   {@link OldCache}            パス1 で読んだ有効なブロックの範囲と件数（パス5 がバイトのまま書き写す）
 *   {@link DepsIndex}           パス1 が書き、パス3 が読む依存の索引（一時ファイル）
 *   {@link SameUnitFiles}       同じコンパイル単位の名前のファイルの組
 *   {@link LibraryDiff}         依存 jar・クラスフォルダの指紋と変化（パス0）
 *   {@link CallEdgeExtractor}   JDT に渡すバッチの組み方と、事実の収集（{@link FactVisitor}）
 * </pre>
 * このクラス自身が持つのは、パスの順序と、旧キャッシュを読む・書き写す・差し替える手順である。
 */
public final class CacheUpdater {

    private final ProjectLayout layout;
    private final Config config;
    /**
     * 相対パス -> 今のソースの内容ハッシュ。同じファイルを 2 度読まないように覚える
     * （パス1 の再利用の判定、T 行のソース一覧の指紋、F 行に書く値で使う）
     */
    private final Map<String, String> hashes = new HashMap<>();
    /**
     * 相対パス -> 旧キャッシュの自分の宣言の指紋（I 行の指紋の列。有効なブロックのぶん）。
     * パス4で解析し直した結果と突き合わせて、宣言と定数の値が変わったかだけを見る（「宣言の連鎖」）。
     * ファイルごとに 16 文字のハッシュ1つなので、ヒープに載せても軽い
     */
    private final Map<String, String> oldDeclarations = new HashMap<>();
    /**
     * 検査値が合わなかったブロックのうち、そのファイルを今回解析し直すものの数
     * （旧キャッシュと引き継ぎの一時ファイルの合計。ログに 1 回だけ出す）。
     * 今のソースに無いファイルのブロックと、旧キャッシュを丸ごと捨てたときのブロックは数えない
     * （「それらのファイルは解析し直す」という案内が事実と食い違うため）
     */
    private int damagedBlocks;
    /**
     * 解析したファイルのうち、解析のあいだに中身が変わったもの（解析の前と後で内容ハッシュが違う）。
     * F 行の内容ハッシュを空にして書いてある（次の実行で必ず解析し直す）。クラスの説明「実行中に書き換えられたソース」
     */
    private final Set<String> changedDuringRun = new HashSet<>();
    /**
     * この実行で解析したファイル（ブロックを書いたものも、解析に失敗したものも）。解析のあいだにソースが消えた・増えた
     * ときは、これらのブロックの内容ハッシュを空にする（{@link #invalidateChangedDuringRun}。JDT がその一時的な状態を
     * 読んだかもしれないのは、この実行で解析したファイルだけ）。文字列は {@code live} のものを共有する
     */
    private final Set<String> parsedThisRun = new HashSet<>();
    /** パス0 で今回のクラスパスを走査した結果。書き終えたときに見かけを見比べる（{@link #invalidateClasspathChangedDuringRun}） */
    private LibraryDiff libraries;
    /** 今回の依存 jar の型索引の一時ファイル（{@link #libraryIndexFor}）。書き終えたら前回の索引と差し替える */
    private Path nextLibraryIndex;
    /** 同じコンパイル単位の名前のファイル（同じクラスが 2 つのソースフォルダにある）。run の最初に作る */
    private SameUnitFiles units = SameUnitFiles.NONE;
    /**
     * ソースの一覧の順（相対パス -> 位置）。run の最初に作る。解析し直す一覧はどのパスのものも、JDT に渡す前にこの順に
     * 並べる（{@link #analyzeInBatches}。全件解析はソースの一覧の順に 100 件ずつ渡すので、同じ順で渡す）
     */
    private Map<String, Integer> sourceOrder = Map.of();
    /**
     * 旧キャッシュのヘッダ行のソースフォルダ（{@link CacheFormat#foldersOf}）。パス0 で読む。
     * 消えたファイルのコンパイル単位の名前を求めるのに使う（{@link SameUnitFiles#pairedWithDeleted}）
     */
    private List<String> oldFolders = List.of();
    /** 旧キャッシュのヘッダ行と今回のヘッダ行で、ソースフォルダの一覧だけが違うか。パス0 で読む */
    private boolean foldersChanged;
    /**
     * 旧キャッシュ。パス0 で開き、パス1（全体を読む）・パス3（索引が無いときの I 行）・パス5（書き写し）まで
     * このチャネルだけで読む（名前で開き直さない）。無い・使わない設定なら null
     */
    private FileChannel oldChannel;
    /** 開いたときの旧キャッシュの大きさ。読むたびに見比べ、違えば止める（{@link #checkOldCacheUnchanged}） */
    private long oldSize;

    /**
     * 検査用の差し込み口（test/incremental の EditDuringRunCheck だけが使う。本番では null）。
     * バッチを JDT に渡す直前に、そのバッチのファイルを渡す。解析の途中でソースを書き換える場面を、
     * 時間に頼らずに作るため
     */
    static volatile Consumer<List<SourceFile>> beforeBatchForTest;

    public CacheUpdater(ProjectLayout layout, Config config) {
        this.layout = layout;
        this.config = config;
    }

    public CachePhaseResult run() throws IOException {
        CachePhaseResult result = new CachePhaseResult();

        List<Path> javaFiles = layout.listJavaFiles();
        Log.info(Messages.format("analysis.javaFileCount", javaFiles.size()));

        // 相対パス -> ソースファイルの実体情報（これだけはヒープに載せる）。
        // あわせて、解析を始めたときの更新時刻を live の並びの順に覚える。実行中にソースが書き換えられたかを
        // 見るためだけに使い、キャッシュには書かない（クラスの説明「実行中に書き換えられたソース」）
        Map<String, SourceFile> live = new LinkedHashMap<>();
        long[] startTimes = new long[javaFiles.size()];
        for (Path f : javaFiles) {
            String rel = layout.relativeOf(f);
            BasicFileAttributes attrs = Files.readAttributes(f, BasicFileAttributes.class);
            startTimes[live.size()] = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS);
            live.put(rel, new SourceFile(f, rel, attrs.size()));
        }
        units = SameUnitFiles.of(live, layout);
        sourceOrder = new HashMap<>();
        for (String rel : live.keySet()) {
            sourceOrder.put(rel, sourceOrder.size());
        }

        Path parent = config.cacheFile.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        deleteLegacyFiles();
        TempFiles.deleteLeftovers(config.cacheFile);
        Path tmpCache = config.cacheFile.resolveSibling(config.cacheFile.getFileName() + ".tmp");
        // 前回が途中で終わっていれば、その一時ファイルを退避して「パースの使い回し」に使う
        // （決まった名前だが、同じキャッシュのフォルダを使う実行は錠で 1 つずつにしてある。jche.cache.CacheLock）
        Path partialCache = takeOverPartial(config.cacheFile, tmpCache);

        Progress progress = new Progress(Messages.get("analysis.progress.parse"), javaFiles.size(),
                CallEdgeExtractor.BATCH_SIZE);
        CallEdgeExtractor extractor = new CallEdgeExtractor(layout, config);
        // ソースの全体を構文だけで読み、どのバッチにも添えるファイルを決める（CallEdgeExtractor#prepare）。
        // 解析するファイルが少ない差分更新でも全体を読む。添えるファイルと下の警告がソースの中身だけで決まり、
        // 全件解析と同じになるようにするため
        ProjectScan scan = extractor.prepare(new ArrayList<>(live.values()));
        if (!scan.context.isEmpty()) {
            Log.info(Messages.format("analysis.contextFiles", scan.context.size()));
        }
        scan.warnPackageMismatches();

        // 旧キャッシュはここで 1 回だけ開き、パス0 からパス5 まで同じチャネルで読む（クラスの説明「旧キャッシュの読み方」）。
        // 差し替える（最後の move）前に必ず閉じる（Windows は開いているファイルを置き換えられない）
        openOldCache();
        try {
            boolean written;
            try {
                written = update(live, tmpCache, partialCache, progress, extractor, result);
            } finally {
                closeOldCache();
            }
            if (!written) {
                installLibraryIndex();
                return result;   // 何も変わっていない。旧キャッシュをそのまま残した
            }
            progress.finish();

            invalidateChangedDuringRun(tmpCache, live, startTimes);
            invalidateClasspathChangedDuringRun(tmpCache);
            Files.move(tmpCache, config.cacheFile, StandardCopyOption.REPLACE_EXISTING);
            installLibraryIndex();
            return result;
        } finally {
            // 差し替えたあとは無い。差し替えなかった（失敗した・書けなかった）ときに消す
            TempFiles.delete(nextLibraryIndex);
            nextLibraryIndex = null;
        }
    }

    /**
     * 今回の依存 jar の型索引の書き先を作る（{@link LibraryDiff.Index}）。作れなければ null（索引を使わない。
     * 変わった jar はパッケージすべてが影響範囲になるだけで、結果は変わらない）。
     *
     * <p>クラスごとに比べるのは、旧キャッシュがあり、解析するソースに {@code module-info.java} が無いときだけ
     * （{@link LibraryDiff} の「クラスごとに比べる」）
     */
    private LibraryDiff.Index libraryIndexFor(boolean hasOldCache, Map<String, SourceFile> live) {
        try {
            nextLibraryIndex = TempFiles.create(config.cacheFile, TempFiles.LIBRARIES);
        } catch (IOException | RuntimeException e) {
            return null;
        }
        boolean narrow = hasOldCache;
        for (String rel : live.keySet()) {
            if (declaresNoType(rel)) {
                narrow = false;
                break;
            }
        }
        // 前の結果を使わない設定（cache.enabled=false）では、形の指紋のためにクラスの中身を読まない
        return new LibraryDiff.Index(LibraryIndex.fileFor(config.cacheFile), nextLibraryIndex, narrow,
                config.cacheEnabled);
    }

    /**
     * 今回の依存 jar の型索引を、前回のものと差し替える。キャッシュを書き終えた（か、そのまま残すと決めた）あとで呼ぶ
     * （先に差し替えると、この実行が途中で終わったときに、旧キャッシュの L 行と合わない索引が残る。合わない索引は
     * 指紋で見分けて使わないので結果は変わらないが、次の実行で狭められなくなる）。
     * 差し替えられなくても解析の結果には関わらないので、知らせるだけにする
     */
    private void installLibraryIndex() {
        if (nextLibraryIndex == null || libraries == null || !libraries.indexWritten) {
            return;
        }
        try {
            Files.move(nextLibraryIndex, LibraryIndex.fileFor(config.cacheFile), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            Log.info(Messages.format("analysis.libraryIndexNotWritten", LibraryIndex.fileFor(config.cacheFile), e));
        }
    }

    /**
     * パス0〜パス5。新キャッシュを一時ファイルに書く。
     *
     * @return 一時ファイルに書いたか。何も変わっていなくて旧キャッシュをそのまま残すなら false
     */
    private boolean update(Map<String, SourceFile> live, Path tmpCache, Path partialCache, Progress progress,
                           CallEdgeExtractor extractor, CachePhaseResult result) throws IOException {
        // --- パス0: 旧キャッシュの依存 jar（L行）と今回のクラスパスを突き合わせる ---
        List<LibraryFact> oldLibraries = (oldChannel != null) ? readOldLibraries() : null;
        LibraryDiff libraries = LibraryDiff.compute(layout.classpathArray(),
                (oldLibraries != null) ? oldLibraries : List.of(), layout.projectRoot,
                libraryIndexFor(oldLibraries != null, live));
        this.libraries = libraries;
        boolean oldCacheUsable = (oldLibraries != null) && environmentStillAccepted(extractor, libraries);
        if (oldCacheUsable && libraries.any()) {
            Log.info(Messages.format("analysis.libraryChanged", libraries));
        }

        // パス1 が書き、パス3 が読む依存の索引（有効なブロックの I 行）。何があっても最後に消す
        try (DepsIndex deps = new DepsIndex(config.cacheFile)) {
            // --- パス1: 有効なブロックと「変わった型」を集める ---
            Set<String> valid = new HashSet<>();
            StaleTypes stale = new StaleTypes(libraries.changedPackages, libraries.changedTypes);
            // 今のソースの置き場所のフォルダのパッケージ（前回のぶんはパス1 で旧キャッシュの F 行のパスから数える）。
            // JDT はパッケージがあるかをフォルダで決めるので、型の無いファイルだけのパッケージも数える（StaleTypes#endOfSources）
            for (SourceFile f : live.values()) {
                stale.packageNow(StaleTypes.packageOfUnit(layout.unitNameOf(f.path())));
            }
            OldCache old = oldCacheUsable ? scanOldCache(live, valid, stale, deps) : null;
            if (old == null) {
                // 途中で切れている・読めないキャッシュ。中途半端に再利用すると呼び出しが静かに欠けるので、
                // 丸ごと捨てて全件解析し直す（ヘッダが違ったときと同じ扱い）
                valid.clear();
                oldDeclarations.clear();
            } else {
                // 同じ名前のファイルの組の片方が消えた（フォルダを外した場合も）。残ったほうのブロックには、組が同じ
                // バッチにいたときの「型が重複している」エラーが残っているので、再利用せずに解析し直す（SameUnitFiles）
                valid.removeAll(SameUnitFiles.pairedWithDeleted(old.deleted, oldFolders, live, layout));
            }
            // ここまでに集めた型（無効になったブロックが宣言していた型）が「前回宣言されていた型」。
            // パス2 で宣言された型がこれに無ければ「新しい型」（クラスの説明「新しい型」）
            stale.endOfOldCache();
            // ソース一覧の指紋（T行）。ハッシュはパス1 と共通で、1ファイル 1 回しか読まない（hashOf）
            String sources = fingerprintOf(live);
            // ヘッダ・L 行・T 行。この並びは形式で決まっている
            List<String> head = headLinesOf(libraries.current, sources);

            // --- パス2 で解析するファイル ---
            List<SourceFile> changed = new ArrayList<>();
            for (Map.Entry<String, SourceFile> en : live.entrySet()) {
                if (!valid.contains(en.getKey())) {
                    changed.add(en.getValue());
                }
            }
            // 同じクラスが 2 つのソースフォルダにあるとき、その組は必ず一緒に解析する（SameUnitFiles）
            units.pullInto(changed, new ArrayList<>(), valid, live);

            if (canKeepAsIs(old, changed, stale, head)) {
                // 何も変わっていない。書き直しても同じバイト列になるので、旧キャッシュをそのまま残す
                if (partialCache != null) {
                    salvageFrom(partialCache, changed, live, sources, libraries.current, null, stale, result);
                }
                deletePartial(partialCache);
                keepAsIs(old, result);
                progress.step(result.reused);
                progress.finish();
                return false;
            }

            FileChannel outChannel = FileChannel.open(tmpCache, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            // 閉じると outChannel も閉じる（Channels.newOutputStream の close は元のチャネルを閉じる）
            try (BufferedWriter cacheOut = new BufferedWriter(new OutputStreamWriter(
                    Channels.newOutputStream(outChannel), StandardCharsets.UTF_8.newEncoder()))) {
                for (String line : head) {
                    writeLine(cacheOut, line);
                }
                BlockWriter writer = new BlockWriter(cacheOut, result, progress, this::hashOf, oldDeclarations,
                        changedDuringRun, parsedThisRun,
                        f -> StaleTypes.packageOfUnit(layout.unitNameOf(f.path())));

                // --- パス2: 変更・追加されたファイルを解析 ---
                writer.stale = stale;
                // ファイル自身が変わっているので、宣言する型は無条件に「変わった型」へ（改名・追加に備える）
                writer.cascade = ReanalysisCascade.ALWAYS;
                if (partialCache != null) {
                    changed = salvageFrom(partialCache, changed, live, sources, libraries.current, cacheOut,
                            stale, result);
                    writer.skipped(result.salvaged);
                }
                deletePartial(partialCache);
                if (damagedBlocks > 0) {
                    // 検査値の合わないブロックは再利用も引き継ぎもしていない（そのファイルは解析し直す）
                    Log.info(Messages.format("analysis.cache.damagedBlocks", damagedBlocks));
                }
                analyzeInBatches(extractor, changed, writer);

                // --- パス3・パス4: 依存で無効になったファイルを解析し直す（宣言が変わると連鎖するので不動点まで） ---
                writer.cascade = ReanalysisCascade.WHEN_DECLARATIONS_CHANGED;
                if (old != null && !valid.isEmpty()) {
                    reanalyzeDependents(extractor, writer, live, valid, stale, deps, old);

                    // --- パス5: 最後まで有効だったブロックを書き写す ---
                    copyValidBlocks(old, valid, outChannel, cacheOut, result);
                    writer.skipped(result.reused);
                }

                // 最終行。次回、ここまで書き終えたキャッシュかどうか（とブロックの数）を見分けるための印。
                // 解析に失敗したファイルの印のブロック（BlockWriter#failed）も数える
                writeLine(cacheOut, CacheFormat.trailerFor(result.parsed + result.reused + result.salvaged
                        + writer.failedBlocks()));
            }
        }
        return true;
    }

    /**
     * 旧キャッシュを書いたときからソースフォルダか依存 jar が変わったなら、JDT が今回のクラスパス・ソースパスを
     * 受け付けるかを確かめる（{@link CallEdgeExtractor#environmentProblem}）。受け付けなければ false（旧キャッシュを使わない）。
     *
     * <p>受け付けられないと、どのファイルも解析できない（全件解析ではすべて失敗し、ブロックが 1 つも無い）。
     * それでも旧キャッシュのブロックを使うと、差分更新だけが前の設定の結果を出す（経緯は docs/cache-unification-qa.md の Q73）。
     * どちらも変わっていなければ確かめない。ヘッダ行（JDK・ソースレベル・文字コード・ソースフォルダ）と L 行が同じなら
     * JDT に渡すものも同じで、旧キャッシュにブロックがあるならそれを書いた実行で受け付けられている（受け付けられなかった
     * 実行はブロックを書かない）。何も変わっていない実行で JDT を読み込まずに済ませるため（確かめると 0.3 秒ほどかかる）
     */
    private boolean environmentStillAccepted(CallEdgeExtractor extractor, LibraryDiff libraries) {
        if (!foldersChanged && !libraries.any()) {
            return true;
        }
        String problem = extractor.environmentProblem();
        if (problem == null) {
            return true;
        }
        Log.info(Messages.format("analysis.cache.environmentRejected", problem));
        return false;
    }

    /**
     * キャッシュの先頭の行（ヘッダ行・依存 jar の L 行・ソース一覧の T 行）。書くときも、旧キャッシュと比べるときも使う。
     * T 行の最後の列は先頭の行の検査値（ヘッダ行・L 行と、検査値の列を空にした T 行の CRC32。{@link BlockChecksum}）
     */
    private List<String> headLinesOf(List<LibraryFact> libraries, String sources) {
        List<String> lines = new ArrayList<>(libraries.size() + 2);
        BlockChecksum checksum = new BlockChecksum();
        String header = expectedHeader();
        lines.add(header);
        checksum.add(header);
        for (LibraryFact l : libraries) {
            String row = l.toRow();
            lines.add(row);
            checksum.add(row);
        }
        checksum.addWithoutLastColumn(CacheFormat.sourcesRow(sources, ""));
        lines.add(CacheFormat.sourcesRow(sources, checksum.hex()));
        return lines;
    }

    /**
     * 今回のヘッダ行（キャッシュの鍵）。形式の版・ソースレベル・文字コード・JDK・JDT の版に加えて、
     * ソースフォルダの並び（project.root からの相対パス）も入れる。JDT は同じ名前の型が 2 つのソースフォルダに
     * あると先に並ぶ方で解決するので、並びが変われば同じソースでも解決先が変わる（{@link CacheFormat#headerFor}）。
     * フォルダを足した・外しただけなら旧キャッシュを使い続ける（{@link CacheFormat#headerReusable}）
     */
    private String expectedHeader() {
        List<String> folders = new ArrayList<>(layout.sourceFolders.size());
        for (Path sf : layout.sourceFolders) {
            folders.add(layout.relativeOf(sf));
        }
        return CacheFormat.headerFor(config.sourceLevel, config.sourceEncoding, JdtVersion.current(), folders);
    }

    /**
     * 旧キャッシュを書き直さずにそのまま残してよいか。書き直した結果が旧キャッシュとバイト単位で同じになるときだけ
     * true にする（残しても書き直しても、次の実行とフェーズ2 が読むものは同じ）。
     * <ul>
     *   <li>解析するファイルが無い（変更・追加・jar の追加で解析し直すファイルが無い。依存で解析し直すファイルも
     *       無い＝「変わった型」も「変わった jar のパッケージ」も無い）</li>
     *   <li>旧キャッシュのどのブロックも有効（消えたファイル・壊れたブロックが無い）</li>
     *   <li>先頭の行（ヘッダ・L 行の中身と並び・T 行）が今回書くものと同じ</li>
     *   <li>旧キャッシュが書き手の書くとおりの形（空行・CRLF が無く、最終行の Z 行が 1 つだけ）。
     *       そうでなければ、書き直すと形が整うぶんだけバイト列が変わる</li>
     * </ul>
     * 中断した前回の実行から引き継ぐものも無い（解析するファイルが無ければ引き継ぎもしない）。
     */
    private boolean canKeepAsIs(OldCache old, List<SourceFile> changed, StaleTypes stale, List<String> head)
            throws IOException {
        if (old == null || !old.allKept || !old.writtenAsIs || !changed.isEmpty() || !stale.isEmpty()) {
            return false;
        }
        StringBuilder sb = new StringBuilder();
        for (String line : head) {
            sb.append(line).append('\n');
        }
        byte[] expected = sb.toString().getBytes(StandardCharsets.UTF_8);
        if (old.blocksStart != expected.length) {
            return false;
        }
        checkOldCacheUnchanged();
        ByteBuffer actual = ByteBuffer.allocate(expected.length);
        while (actual.hasRemaining() && oldChannel.read(actual, actual.position()) > 0) {
            // 旧キャッシュの先頭を、パス1 と同じチャネルから読む
        }
        return !actual.hasRemaining() && Arrays.equals(actual.array(), expected);
    }

    /**
     * 旧キャッシュをそのまま残すときの集計。書き直したとき（パス5 で全ブロックを書き写したとき）と同じ数え方にする
     */
    private static void keepAsIs(OldCache old, CachePhaseResult result) {
        Log.info(Messages.get("analysis.cache.unchanged"));
        for (int i = 0; i < old.size; i++) {
            result.reused++;
            // 前の実行でエラーだったファイルは、今回もエラーのままである（数えないと警告が消える）
            result.countErrors(old.paths[i], old.errors[i], old.syntaxErrors[i]);
            result.unresolved += old.unresolved[i];
        }
    }

    /**
     * 以前の形式（キャッシュが 2 ファイルだった版）が残した {@code dataflow-cache.tsv} と、
     * その一時ファイル・退避ファイルを消す。
     *
     * 今の形式は読まないので、残しておくとディスクを食うだけでなく、GitHub Actions のキャッシュのように
     * フォルダごと保存する使い方では保存のたびに持ち越される。利用者が対処することは無いので、
     * 消したことは {@code Log.info} で知らせるだけにする（{@code warnings.txt} には載せない）
     */
    private void deleteLegacyFiles() {
        Path legacy = config.cacheFile.resolveSibling(Config.LEGACY_DATAFLOW_CACHE_FILE_NAME);
        for (Path p : List.of(legacy, legacy.resolveSibling(legacy.getFileName() + ".tmp"),
                legacy.resolveSibling(legacy.getFileName() + ".partial"))) {
            try {
                if (Files.deleteIfExists(p)) {
                    Log.info(Messages.format("analysis.cache.legacyDeleted", p.getFileName()));
                }
            } catch (IOException e) {
                Log.info(Messages.format("analysis.cache.legacyNotDeleted", p.getFileName(), e));
            }
        }
    }

    private static List<SourceFile> filesOf(List<String> relativePaths, Map<String, SourceFile> live) {
        List<SourceFile> files = new ArrayList<>();
        for (String rel : relativePaths) {
            SourceFile file = live.get(rel);
            if (file != null) {
                files.add(file);
            }
        }
        return files;
    }

    /**
     * BATCH_SIZE 件ずつまとめてパースし、1ファイル分ずつ writer に渡す。
     * 同じコンパイル単位の名前のファイル（同じクラスが 2 つのソースフォルダにある）は、同じバッチに並べる
     * （{@link SameUnitFiles#batches}。全件解析でも差分更新でも同じ組で JDT に渡すため）。
     *
     * <p>渡す前に、一覧をソースの一覧の順（{@link #sourceOrder}）に並べる。JDT は {@code createASTs} の中でファイルを
     * 渡した順に解決し、解決できない型が絡む結果はその順で変わる（戻り値の型が無いパッケージを参照するメソッドの
     * バインディングを、そのファイルを先に解決すると捨てる・無い型を引数に持つ候補と継承した候補のどちらを選ぶか）。
     * 全件解析はソースの一覧の順に渡すが、パス3・4 の一覧は旧キャッシュのブロックの順（差分更新のたびに動く）だったので、
     * 差分更新だけが全件解析と食い違った（経緯は docs/cache-unification-qa.md の Q137）
     */
    private void analyzeInBatches(CallEdgeExtractor extractor, List<SourceFile> unordered,
                                  BlockWriter writer) throws IOException {
        List<SourceFile> files = new ArrayList<>(unordered);
        files.sort(Comparator.comparingInt(f -> sourceOrder.getOrDefault(f.relativePath(), Integer.MAX_VALUE)));
        int done = 0;
        for (List<SourceFile> batch : units.batches(files, CallEdgeExtractor.BATCH_SIZE)) {
            // 中止の確認はバッチの切れ目で行う。ここで抜けてもキャッシュはテンポラリのままなので壊れない
            RunControl.checkCancelled();
            RunControl.progress(Messages.get("analysis.progress.parse"), done, files.size());
            Consumer<List<SourceFile>> hook = beforeBatchForTest;
            if (hook != null) {
                hook.accept(batch);
            }
            extractor.analyzeBatch(batch, writer);
            done += batch.size();
        }
    }

    /**
     * ブロックのF行が、今のソースと一致しているか。サイズと内容ハッシュの両方で見る。
     * 更新時刻は見ない（クラスの説明「同一性」のとおり）。
     *
     * <p>サイズを先に見るのは、違えば中身も違うと分かり、ファイルを読まずに済むため。
     * ハッシュが記録されていない F 行（読み取りに失敗したなど）は不一致とみなす。
     */
    private boolean isValidBlock(FileRow f, Map<String, SourceFile> live) {
        SourceFile st = (f.path() == null) ? null : live.get(f.path());
        if (st == null) {
            return false;
        }
        if (st.size() != f.size()) {
            // サイズ違いは中身も違う。ハッシュを取るまでもない。壊れた F 行（サイズが無い・数でない）もここで外れ、
            // このブロックは破棄されて後で再解析される
            return false;
        }
        return !f.hash().isEmpty() && f.hash().equals(hashOf(st));
    }

    /** 旧キャッシュを開く（無い・使わない設定なら開かない。開けなければ使わない） */
    private void openOldCache() {
        if (!config.cacheEnabled || !Files.isRegularFile(config.cacheFile)) {
            return;
        }
        try {
            oldChannel = FileChannel.open(config.cacheFile, StandardOpenOption.READ);
            oldSize = oldChannel.size();
        } catch (IOException | RuntimeException e) {
            // 読めない・開けないキャッシュ。全件解析し直せば済むので、解析ごと失敗させない
            Log.warn(Messages.format("analysis.cache.unreadable", e));
            closeOldCache();
        }
    }

    private void closeOldCache() {
        if (oldChannel == null) {
            return;
        }
        try {
            oldChannel.close();
        } catch (IOException e) {
            Log.info(Messages.format("analysis.cache.unreadable", e));
        }
        oldChannel = null;
    }

    /**
     * 旧キャッシュが開いたときの大きさのままか。違えば、読んでいるあいだに書き換えられた（同じキャッシュのフォルダを
     * 錠を持たずに使うもの＝錠を知らない古い版のこのツールや、手での書き換え）。パス1 で覚えた位置が当てにならないので、
     * 例外にして解析を止める（パス1 の中なら、読めないキャッシュとして丸ごと捨てる）
     */
    private void checkOldCacheUnchanged() throws IOException {
        if (oldChannel == null || oldChannel.size() != oldSize) {
            throw new IOException(Messages.format("analysis.cache.changedWhileReading", config.cacheFile));
        }
    }

    /**
     * 解析のあいだにソースが書き換えられていたら、そのファイルのブロックの内容ハッシュを空にする
     * （次の実行で必ず解析し直し、そのファイルの型を「変わった型」として依存するファイルも解析し直す）。
     *
     * <p>JDT は解析するファイルのほかに、参照している型のソースもソースパスから読む。解析のあいだに書き換えられた
     * ファイル X を読んだ別のファイルの事実は、X の書き換え後の中身に基づく。X の F 行に解析を始めたときのハッシュが
     * 残っていると、X を元に戻したあとの実行で X は「変わっていない」と見なされ、書き換え後の中身で解析したファイルが
     * 古いまま再利用され続ける。更新時刻（と大きさ）で見るのは実行のあいだの見張りだけで、キャッシュには書かない
     * （同一性は内容ハッシュで見る。クラスの説明「同一性」）。解析したファイルは JDT が読んだ直後のハッシュでも
     * 確かめてある（{@link BlockWriter#hashAfterParse}）
     *
     * <p>ソースが消えた・増えたときも同じ。解析のあいだに消えた（読めない）ファイルは、そのブロックの内容ハッシュを
     * 空にする（あとで同じ中身のまま戻されると、空にしなければ「変わっていない」と読んでしまう）。一覧を作ったときに
     * 無かったファイルが今ある（解析のあいだに足された）かも、ソースフォルダを歩き直して見る。どちらかがあれば、
     * この実行で解析したファイル（{@link #parsedThisRun}）のブロックの内容ハッシュもすべて空にする。JDT はそれらを
     * 解析するときに、消えていた・一時的にあったファイルをソースパスから読んだ（読めなかった）かもしれず、そのファイルが
     * 戻された・消されたあとは、どのブロックにもその痕跡が残らないため。再利用したブロックは前の実行で作ったもので、
     * この実行の一時的な状態を読んでいない
     *
     * @param startTimes 解析を始めたときの更新時刻（{@code live} の並びの順）
     */
    private void invalidateChangedDuringRun(Path tmpCache, Map<String, SourceFile> live, long[] startTimes)
            throws IOException {
        Set<String> blank = new HashSet<>();
        boolean sourceSetChanged = false;
        int i = 0;
        for (SourceFile f : live.values()) {
            long started = startTimes[i++];
            if (changedDuringRun.contains(f.relativePath())) {
                continue;   // 内容ハッシュを空にして書いてある
            }
            try {
                BasicFileAttributes attrs = Files.readAttributes(f.path(), BasicFileAttributes.class);
                if (attrs.size() == f.size() && attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS) == started) {
                    continue;
                }
            } catch (IOException e) {
                // 消された（あとで戻されるかもしれない）。消えたままなら、次の実行でブロックごと落ちる
                sourceSetChanged = true;
            }
            blank.add(f.relativePath());
        }
        if (!sourceSetChanged) {
            sourceSetChanged = sourcesAdded(live);
        }
        if (sourceSetChanged) {
            blank.addAll(parsedThisRun);
        }
        if (blank.isEmpty() && changedDuringRun.isEmpty()) {
            return;
        }
        // 解析したファイルを空にするときは、中身が変わったファイル（changedDuringRun）と重なりうる。同じファイルを 2 回数えない
        List<String> all = new ArrayList<>(new TreeSet<>(changedDuringRun));
        for (String rel : new TreeSet<>(blank)) {
            if (!changedDuringRun.contains(rel)) {
                all.add(rel);
            }
        }
        Log.info(Messages.format("analysis.cache.changedDuringRun", all.size(),
                String.join(", ", all.subList(0, Math.min(all.size(), 5)))));
        if (!blank.isEmpty()) {
            blankHashes(tmpCache, blank);
        }
    }

    /**
     * 解析を始めたときのソースの一覧（{@code live}）に無いファイルが、今のソースフォルダにあるか（解析のあいだに
     * 足された）。歩けなければ、あるとみなす（安全側。この実行で解析したファイルを次の実行で解析し直すだけ）
     */
    private boolean sourcesAdded(Map<String, SourceFile> live) {
        try {
            for (Path p : layout.listJavaFiles()) {
                if (!live.containsKey(layout.relativeOf(p))) {
                    return true;
                }
            }
            return false;
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    /**
     * 解析のあいだに依存 jar・クラスフォルダが書き換えられていた（パス0 で走査したときと見かけが違う）か、JDK が
     * このプロセスの中で前の中身の目次を見せ続けていた（{@link LibraryDiff#staleInProcess}）なら、この実行で解析した
     * ファイルのブロックの内容ハッシュを空にする。次の実行はそれらを解析し直し、宣言する型を「変わった型」にして
     * 依存するファイルも解析し直す（クラスの説明「実行中に書き換えられたソース」）。
     *
     * <p>どのファイルが書き換えた中身を読んだかは分からない（JDT はどのバッチでもクラスパスを読みうる）ので、解析した
     * ものすべてを空にする。再利用したブロック（と引き継いだブロック）は、パス0 の指紋と同じ中身に対して前の実行が
     * 作ったものなので残す。書き換えたまま戻さなかったときは、次の実行で指紋が変わるので、ふつうの jar の変化としても
     * 解析し直す
     */
    private void invalidateClasspathChangedDuringRun(Path tmpCache) throws IOException {
        if (libraries == null || parsedThisRun.isEmpty()) {
            return;
        }
        List<Path> changed = libraries.changedSinceScan();
        if (changed.isEmpty() && !libraries.staleInProcess) {
            return;
        }
        if (!changed.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (Path p : changed.subList(0, Math.min(changed.size(), 5))) {
                names.add(p.toString());
            }
            Log.info(Messages.format("analysis.cache.classpathChangedDuringRun", changed.size(),
                    String.join(", ", names), parsedThisRun.size()));
        }
        blankHashes(tmpCache, parsedThisRun);
    }

    /**
     * 書き終えた一時ファイルのうち、{@code paths} のブロックの F 行の内容ハッシュを空にする（検査値も求め直す）。
     * めったに通らない経路なので、一時ファイルを行として読み直して別の一時ファイルに書き、差し替える
     * （ヒープに載せるのは書き直すブロック 1 つ分だけ）
     */
    private void blankHashes(Path tmpCache, Set<String> paths) throws IOException {
        Path rewritten = TempFiles.create(config.cacheFile, TempFiles.REWRITE);
        try {
            try (CacheReader in = CacheReader.open(tmpCache);
                 BufferedWriter out = new BufferedWriter(new OutputStreamWriter(Files.newOutputStream(rewritten),
                         StandardCharsets.UTF_8.newEncoder()))) {
                writeLine(out, in.header());
                in.forEachBlock(new CacheReader.BlockVisitor() {
                    private FileRow rewriting;                         // 書き直すブロックの F 行（書き直さないなら null）
                    private final List<String> body = new ArrayList<>();

                    @Override
                    public void outside(CacheReader at) throws IOException {
                        writeLine(out, at.line());
                    }

                    @Override
                    public void begin(CacheReader at, FileRow file) throws IOException {
                        if (paths.contains(at.filePath())) {
                            rewriting = file;
                        } else {
                            writeLine(out, at.line());
                        }
                    }

                    @Override
                    public void row(CacheReader at) throws IOException {
                        if (rewriting != null) {
                            body.add(at.line());
                        } else {
                            writeLine(out, at.line());
                        }
                    }

                    @Override
                    public void end(CacheReader at, boolean complete) throws IOException {
                        if (rewriting != null) {
                            // 内容ハッシュを空にした F 行と、求め直した検査値でブロックを書く
                            writeLine(out, rewriting.withHash("").sealedWith(body).toRow());
                            for (String line : body) {
                                writeLine(out, line);
                            }
                        }
                        rewriting = null;
                        body.clear();
                    }

                    @Override
                    public void trailer(CacheReader at) throws IOException {
                        writeLine(out, at.line());
                    }
                });
            }
            Files.move(rewritten, tmpCache, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            TempFiles.delete(rewritten);
        }
    }

    /** 今のソースの内容ハッシュ（計算は 1 ファイル 1 回）。読めなければ空文字 */
    private String hashOf(SourceFile file) {
        String h = hashes.get(file.relativePath());
        if (h == null) {
            try {
                h = FileHash.of(file.path());
            } catch (IOException e) {
                Log.warn(Messages.format("analysis.hashFailed", file.relativePath(), e));
                h = "";
            }
            hashes.put(file.relativePath(), h);
        }
        return h;
    }

    /**
     * パス0。旧キャッシュのヘッダを検証し、L 行（解析時の依存 jar）を読む。
     *
     * 次のどれかに当たれば null（旧キャッシュを使わずに全件再解析）。
     * <pre>
     *   - キャッシュが無い
     *   - ヘッダの形式（版・ソースレベル・文字コード・JDK・JDT）が違う
     *   - 読めない
     * </pre>
     * ここで読むのはヘッダと L 行・T 行だけ（最初の F 行で打ち切る）。<b>キャッシュ全体は走らない。</b>
     * 毎回の実行で通る経路なので、ここでフルスキャンすると差分更新の利点をそのぶん削ってしまう。
     * 途中で切れている・壊れているかは、全体を読むパス1（{@link #scanOldCache}）が見る
     */
    private List<LibraryFact> readOldLibraries() {
        try (CacheReader in = CacheReader.open(oldChannel)) {
            CacheHead head = headOf(in, true);
            if (head == null) {
                // 形式が変わった場合のほか、source.level・ソースの文字コード・実行 JDK・JDT・ソースフォルダの並びが
                // 変わった場合もここで破棄する。言語バージョン・文字コード・ブートクラスパスが違えば
                // 同じソースでも解析結果が変わるため、F 行の同一性が一致していても再利用してはいけない
                Log.info(Messages.get("analysis.cache.incompatible"));
                return null;
            }
            foldersChanged = !in.headerMatches(expectedHeader());
            if (foldersChanged) {
                // ソースフォルダを足した・外しただけ（並びは同じ。CacheFormat#headerReusable）。そのフォルダの
                // ファイルは、足した・消したファイルとして扱う（経緯は docs/cache-unification-qa.md の Q67）
                Log.info(Messages.get("analysis.cache.foldersChanged"));
            }
            oldFolders = CacheFormat.foldersOf(in.header());
            if (!head.intact()) {
                // L 行・T 行が書き換えられた・化けた。L 行を信用できなければ、どの jar が変わったかを言えない
                Log.info(Messages.get("analysis.cache.headDamaged"));
                return null;
            }
            return head.libraries();
        } catch (IOException | RuntimeException e) {
            // 読めない・文字が壊れているキャッシュ。全件解析し直せば済むので、解析ごと失敗させない
            Log.warn(Messages.format("analysis.cache.unreadable", e));
            return null;
        }
    }

    // ------------------------------------------------------------
    // 中断した前回の実行からの引き継ぎ
    // ------------------------------------------------------------

    /**
     * 前回の実行が途中で終わったときに残る一時ファイルを、引き継ぎ用に退避する。
     *
     * キャッシュは一時ファイルへ書いてから本物に差し替えるので、フェーズ1の途中で実行が終わると
     * 一時ファイルだけが残る。これを退避しておき、これから解析するファイルのぶんは
     * パースし直さずに書き写す（{@link #salvageFrom}）。
     * 退避しておくのは、これから書く一時ファイルと名前がぶつかるため。
     * ついでに、残りっぱなしになっていた一時ファイルの掃除にもなる。
     *
     * @return 引き継ぎに使うファイル。残っていない・引き継がない設定なら null
     */
    private Path takeOverPartial(Path cacheFile, Path tmpCache) {
        Path partial = cacheFile.resolveSibling(cacheFile.getFileName() + ".partial");
        try {
            // cache.enabled=false は「前の結果を使わない」指定なので、引き継ぎもしない
            if (!config.cacheEnabled) {
                Files.deleteIfExists(partial);
                return null;
            }
            if (Files.isRegularFile(tmpCache)) {
                Files.move(tmpCache, partial, StandardCopyOption.REPLACE_EXISTING);
            }
            // 一時ファイルが無くても、前回が退避した直後に落ちていれば退避先が残っている
            return Files.isRegularFile(partial) ? partial : null;
        } catch (IOException e) {
            Log.warn(Messages.format("analysis.resume.cannotStash", e));
            return null;
        }
    }

    /**
     * 中断した前回の実行から、これから解析するファイルのブロックを書き写す。
     *
     * <p>退避した一時ファイルは<b>正しいキャッシュではない</b>（再利用ぶんのブロックが入っておらず、
     * 依存の判定も通っていない）。そのため「どのブロックが有効か」の判断には使わず、
     * <b>パースの使い回し</b>にだけ使う。引き継いだファイルは、解析したファイルとまったく同じ扱いで
     * 「変わったファイル」のまま（宣言する型は「変わった型」に入り、依存の判定も連鎖も回る）。
     * 変わるのは「JDT でパースするか、書き写すか」だけなので、差分更新の正しさの理屈には触れない。
     *
     * <p>引き継ぐ条件（{@link #isPartialUsable}）:
     * <ul>
     *   <li>ヘッダ（形式・ソースレベル・文字コード・JDK・JDT）が今回と一致する</li>
     *   <li>ソース一覧（T行。パス・サイズ・内容ハッシュ）が当時と丸ごと同じ。
     *       ブロックは他のファイルの内容にも依存するため</li>
     *   <li>依存 jar が当時から変わっていない。ブロックは当時のクラスパスでのバインディング解決の
     *       結果なので、jar が変われば同じソースでも呼び出し先や親型が変わりうる</li>
     *   <li>ファイルのサイズと内容ハッシュが一致する（{@link #isValidBlock}）</li>
     *   <li>ブロックの検査値が合う（旧キャッシュのパス1と同じ）</li>
     *   <li>ブロックが最後まで書けている。次の F 行か、最後まで書き終えた印（Z 行）に
     *       出会ったブロックだけを使う。最後の F 行から始まるブロックは、書き込みバッファの
     *       途中で切れている可能性があるので使わない</li>
     * </ul>
     *
     * @param sources   今回のソース一覧の指紋（T 行）
     * @param libraries 今回の依存 jar（L 行。{@link LibraryDiff#current}）
     * @param cacheOut  書き写す先。解析するファイルが無いとき（{@code toAnalyze} が空）は書かないので null でもよい
     * @return まだ解析が必要なファイル（引き継げたぶんを除いたもの）
     */
    private List<SourceFile> salvageFrom(Path partial, List<SourceFile> toAnalyze,
                                         Map<String, SourceFile> live, String sources,
                                         List<LibraryFact> libraries, BufferedWriter cacheOut,
                                         StaleTypes stale, CachePhaseResult result) throws IOException {
        Set<String> taken = new HashSet<>();
        if (isPartialUsable(partial, sources, libraries)) {
            Set<String> wanted = pathsOf(toAnalyze);
            if (!wanted.isEmpty()) {
                copySalvageable(partial, wanted, live, cacheOut, stale, result, taken);
            }
        }
        if (taken.isEmpty()) {
            return toAnalyze;
        }
        Log.info(Messages.format("analysis.resume.taken", taken.size()));
        List<SourceFile> rest = new ArrayList<>();
        for (SourceFile f : toAnalyze) {
            if (!taken.contains(f.relativePath())) {
                rest.add(f);
            }
        }
        return rest;
    }

    private static Set<String> pathsOf(List<SourceFile> files) {
        Set<String> paths = new HashSet<>(files.size() * 2);
        for (SourceFile f : files) {
            paths.add(f.relativePath());
        }
        return paths;
    }

    /** 引き継ぎに使った（あるいは使えなかった）退避ファイルを消す */
    private static void deletePartial(Path partial) {
        if (partial == null) {
            return;
        }
        try {
            Files.deleteIfExists(partial);
        } catch (IOException e) {
            Log.warn(Messages.format("analysis.resume.cannotDelete", e));
        }
    }

    /**
     * 退避した一時ファイルを引き継いでよいか。
     *
     * ヘッダ（形式・ソースレベル・文字コード・JDK・JDT・ソースフォルダの並び）・先頭の行の検査値・依存 jar・
     * <b>ソース一覧</b>がどれも当時と同じ（検査値は合う）ときだけ引き継ぐ。
     *
     * <p>ソース一覧まで見るのは、引き継ぐブロックが「そのファイルの内容」だけでなく
     * 「他のファイルの内容」にも依存するため。呼び出し先・親型・コンパイル時定数の値は
     * バインディング解決の結果なので、<b>別のファイルが変わっていれば、そのファイル自身が
     * 変わっていなくてもブロックは古い</b>。差分更新はこれを I 行の依存で見分けるが、
     * 引き継ぎのブロックは「今このファイルを解析した結果」として書き込むので依存の判定を通らない。
     * 判定を通す作りにもできるが（退避した一時ファイルを既存キャッシュと同じ扱いで読む）、
     * 引き継ぎが効いてほしい場面は「中断してすぐ同じソースで実行し直す」なので、
     * 一覧が丸ごと同じときだけに絞る簡単な形にした。違えば引き継がないだけで、
     * 差分更新はこれまでどおり動く。
     *
     * <p>依存 jar は、今回の L 行（パス0 で旧キャッシュと突き合わせた {@link LibraryDiff#current}）と比べる。
     * クラスパスを走査し直さない（クラスフォルダなら {@code .class} をすべて読み直すことになる）。
     * 比べ方は {@link LibraryDiff#unchangedSince} を参照（走査し直して突き合わせたときと同じ答えになる）。
     */
    private boolean isPartialUsable(Path partial, String sources, List<LibraryFact> libraries) {
        CacheHead head;
        try (CacheReader in = CacheReader.open(partial)) {
            head = headOf(in, false);
        } catch (IOException | RuntimeException e) {
            Log.warn(Messages.format("analysis.resume.readFailed", e));
            return false;
        }
        if (head == null) {
            Log.info(Messages.get("analysis.resume.incompatible"));
            return false;
        }
        if (!head.intact()) {
            Log.info(Messages.get("analysis.resume.headDamaged"));
            return false;
        }
        if (!head.sources().equals(sources)) {
            Log.info(Messages.get("analysis.resume.sourcesChanged"));
            return false;
        }
        LibraryDiff diff = LibraryDiff.unchangedSince(head.libraries(), libraries);
        if (diff.any()) {
            Log.info(Messages.format("analysis.resume.librariesChanged", diff));
            return false;
        }
        return true;
    }

    /**
     * 引き継げるブロックを新キャッシュへ書き写す。書き写せたファイルを taken に積む。
     * 検査値の合わないブロックは書き写さない（そのファイルは解析し直す）
     */
    private void copySalvageable(Path partial, Set<String> wanted, Map<String, SourceFile> live,
                                 BufferedWriter cacheOut, StaleTypes stale, CachePhaseResult result,
                                 Set<String> taken) throws IOException {
        try (CacheReader in = CacheReader.open(partial)) {
            in.forEachBlock(new CacheReader.BlockVisitor() {
                private final List<String> block = new ArrayList<>();   // 判定待ちのブロックの行（F 行から）
                private final BlockChecksum checksum = new BlockChecksum();
                private FileRow fileRow;                                // 判定待ちのブロックの F 行（引き継がないなら null）

                @Override
                public void begin(CacheReader at, FileRow f) {
                    fileRow = null;
                    block.clear();
                    checksum.reset();
                    // 同じクラスが 2 つのソースフォルダにあるファイルは引き継がない（組のもう片方と一緒に解析し直す。
                    // 片方だけ引き継ぐと、組が別々のバッチで解析されたことになる。SameUnitFiles）
                    if (f.path() != null && wanted.contains(f.path()) && !taken.contains(f.path())
                            && !units.contains(f.path()) && isValidBlock(f, live)) {
                        fileRow = f;
                        block.add(at.line());   // F 行の中身（パス・サイズ・ハッシュ）は今と一致している
                        at.addWithoutLastColumnTo(checksum);
                    }
                }

                @Override
                public void row(CacheReader at) {
                    if (fileRow != null) {
                        block.add(at.line());
                        at.addTo(checksum);
                    }
                }

                @Override
                public void end(CacheReader at, boolean complete) throws IOException {
                    // 次のブロックが始まった、または最後まで書き終えた印に出会ったなら、ここまでのブロックは書き終えている。
                    // ファイルの終わりで終わったブロック（最後の F 行から始まる）は、途中で切れている可能性があるので使わない
                    if (fileRow == null || !complete) {
                        return;
                    }
                    if (checksum.hex().equals(fileRow.crc())) {
                        flushSalvaged(fileRow, block, cacheOut, stale, result, taken);
                    } else {
                        damagedBlocks++;
                    }
                }
            });
        } catch (IOException | RuntimeException e) {
            Log.warn(Messages.format("analysis.resume.readFailedPartial", e));
        }
    }

    /**
     * 引き継ぐブロック1件を書き写し、宣言する型と未解決の件数を数える。
     * 数え方は解析したときと同じにする（{@link ReanalysisCascade#ALWAYS} 相当）。
     * 未解決の件数は F 行の列から取る（U 行は読まない）
     *
     * @param fileRow ブロックの F 行
     * @param block   F 行を含むブロックの行（ファイルに書かれたまま）
     */
    private static void flushSalvaged(FileRow fileRow, List<String> block, BufferedWriter cacheOut,
                                      StaleTypes stale, CachePhaseResult result, Set<String> taken)
            throws IOException {
        String rel = fileRow.path();
        // 引き継いだファイルも、解析したファイルと同じくエラーを数える（数えないと警告が消える）
        result.countErrors(rel, fileRow.errors(), fileRow.syntaxErrors());
        result.unresolved += fileRow.unresolved();
        for (String line : block) {
            writeLine(cacheOut, line);
            if (CacheFormat.rowTypeOf(line) == CacheFormat.ROW_TYPE) {
                TypeFact t = TypeFact.fromRow(CacheFormat.columnsOf(line));
                if (t != null) {
                    stale.register(t);
                    stale.packageNow(t.pkg());
                    stale.addDeclared(t.typeFqn(), t.pkg());
                }
            }
        }
        result.salvaged++;
        taken.add(rel);
    }

    /**
     * キャッシュのヘッダの直後にある情報。
     *
     * @param libraries  解析時の依存 jar（L行）
     * @param sources    解析開始時のソース一覧の指紋（T行）。無ければ空文字
     * @param intact     先頭の行の検査値（T 行の最後の列）が合うか。合わなければ L 行・T 行を信用しない
     */
    private record CacheHead(List<LibraryFact> libraries, String sources, boolean intact) {
    }

    /**
     * ヘッダが今回と一致すれば、続く T 行・L 行を返す。一致しなければ null。
     * 既存キャッシュ（パス0）と、中断した前回の実行の一時ファイル（引き継ぎ）で共通。
     * 先頭の行の検査値（T 行の最後の列。{@link #headLinesOf}）も確かめる。T 行が無い・2 つある・L 行が T 行より
     * 後ろにある・検査値が合わないなら {@link CacheHead#intact} が false
     *
     * @param foldersMayChange ソースフォルダを足した・外しただけのヘッダも一致とみなすか（既存キャッシュは true。
     *                         {@link CacheReader#headerReusable}）。引き継ぎはソースの一覧が丸ごと同じときだけなので false
     */
    private CacheHead headOf(CacheReader in, boolean foldersMayChange) throws IOException {
        String expected = expectedHeader();
        if (!(foldersMayChange ? in.headerReusable(expected) : in.headerMatches(expected))) {
            return null;
        }
        BlockChecksum checksum = new BlockChecksum();
        checksum.add(in.header());
        List<LibraryFact> libraries = new ArrayList<>();
        String sources = "";
        String expectedCrc = null;
        boolean wellFormed = true;
        while (in.next()) {
            if (in.is(CacheFormat.ROW_LIBRARY)) {
                wellFormed &= (expectedCrc == null);   // L 行は T 行より前
                in.addTo(checksum);
                LibraryFact l = LibraryFact.fromRow(in.columns());
                if (l != null) {
                    libraries.add(l);
                }
            } else if (in.is(CacheFormat.ROW_SOURCES)) {
                wellFormed &= (expectedCrc == null);   // T 行は 1 つだけ
                in.addWithoutLastColumnTo(checksum);
                sources = in.column(1);
                expectedCrc = CacheFormat.headCrcOf(in.columns());
            } else {
                break;   // ブロックが始まった
            }
        }
        return new CacheHead(libraries, sources,
                wellFormed && expectedCrc != null && expectedCrc.equals(checksum.hex()));
    }

    /**
     * 解析対象のソース一覧の指紋（相対パス・サイズ・内容ハッシュ）。
     *
     * 引き継ぎの判定に使う。1ファイルぶんの同一性が一致していても、他のファイルが
     * 変わっていればそのブロックの解決結果は古いので、一覧が丸ごと同じときだけ引き継ぐ。
     *
     * <p>中身は差分更新の同一性（{@link #isValidBlock}）と同じ3つ立て。更新時刻は入れない
     * （クラスの説明「同一性」、経緯は docs/cache-identity-qa.md）。
     *
     * <p>全ファイルのハッシュが要るが、読むのは 1 ファイル 1 回だけ（{@link #hashOf}）。
     * 差分更新の判定（パス1 の {@link #isValidBlock}）と、これから解析するファイルの F 行と、
     * この指紋とで同じハッシュを使い回す。
     */
    private String fingerprintOf(Map<String, SourceFile> live) {
        List<String> lines = new ArrayList<>(live.size());
        for (SourceFile f : live.values()) {
            lines.add(f.relativePath() + "\t" + f.size() + "\t" + hashOf(f));
        }
        Collections.sort(lines);
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        return FileHash.ofText(sb.toString());
    }

    /**
     * パス1。旧キャッシュを読み、有効なファイルの集合と「変わった型」を集める。
     *
     * <p>ブロックごとに検査値（F 行の crc）を計算し直して突き合わせる。合わないブロックは
     * 書き換えられた・化けたもので、中身を信用できないので有効にしない（そのファイルは
     * パス2 で解析し直す。ほかのブロックはそのまま再利用する）。
     *
     * <p>最後まで書き終えたキャッシュか（最終行の印。{@link CacheFormat#trailerFor}）もここで見る。
     * 途中で切れたキャッシュは、切れた場所より前のブロックが「サイズもハッシュも一致する」ように
     * 見えるため、そのまま再利用すると呼び出しが静かに欠ける。印が無い・ブロック数が合わなければ
     * null を返して丸ごと捨てさせる。読めない（文字が壊れている）ときも同じ。
     *
     * <p>宣言の連鎖のために、有効なブロックの自分の宣言の指紋（I 行の指紋の列）もここで覚える
     * （{@link #oldDeclarations}）。
     *
     * <p>旧キャッシュを行として読むのは実行ごとにこの 1 回だけにする。あとで要るものはここで取っておく。
     * <ul>
     *   <li>パス3 が見る依存（I 行）… 有効なブロックのぶんを一時ファイル（{@link DepsIndex}）に書く。
     *       ヒープには持たない（依存の型名はブロックの数に比例して多い）。書けなくても続ける
     *       （パス3 が旧キャッシュから読む）</li>
     *   <li>パス5 が書き写すブロックの範囲と F 行の件数 … {@link OldCache} に持つ</li>
     * </ul>
     *
     * @param deps 有効なブロックの依存を書く索引（依存の無いブロックは書かない）
     * @return 旧キャッシュをそのまま使ってよければ、書き写す候補。途中で切れている・読めないなら null
     */
    private OldCache scanOldCache(Map<String, SourceFile> live, Set<String> valid, StaleTypes stale, DepsIndex deps) {
        OldCache old = new OldCache();
        OldCacheScan scan = new OldCacheScan(old, live, valid, stale, deps);
        // 索引への書き込みの失敗はここでは受けない（索引の側で受けて、パス3 を旧キャッシュから読む形に切り替える）。
        // 受けると「既存キャッシュを読めない」と取り違えて、読めているキャッシュを丸ごと捨ててしまう
        try (CacheReader in = CacheReader.open(oldChannel)) {   // ヘッダはパス0で検証済み
            checkOldCacheUnchanged();
            in.forEachBlock(scan);
            old.writtenAsIs = (in.irregularities() == 0 && scan.trailers == 1);
            // 読んでいるあいだに書き換えられていれば、読んだものを信用しない（丸ごと捨てて全件解析し直す）
            checkOldCacheUnchanged();
        } catch (IOException | RuntimeException e) {
            Log.warn(Messages.format("analysis.cache.unreadable", e));
            return null;
        }
        if (!scan.lastLine.equals(CacheFormat.trailerFor(old.blocks))) {
            Log.info(Messages.format("analysis.cache.truncated", old.blocks));
            return null;
        }
        // 丸ごと捨てるときは数えないので、読み終えてから足す
        damagedBlocks += scan.damaged;
        deps.finishWriting();
        return old;
    }

    /** パス1 の読み取り（{@link #scanOldCache}）。旧キャッシュのブロックを 1 つずつ溜め、終わりで判定する */
    private final class OldCacheScan implements CacheReader.BlockVisitor {
        private final OldCache old;
        private final Map<String, SourceFile> live;
        private final Set<String> valid;
        private final StaleTypes stale;
        private final DepsIndex deps;
        /** 読んでいる途中のブロック */
        private OldBlock block;
        /** 検査値が合わず、そのファイルを解析し直すブロックの数 */
        int damaged;
        /** Z 行の数（1 つでなければ、書き手の書くとおりの形ではない） */
        int trailers;
        /** 最後に読んだ行（Z 行のはず。ブロックの数が合うかを見る） */
        String lastLine = "";

        OldCacheScan(OldCache old, Map<String, SourceFile> live, Set<String> valid, StaleTypes stale,
                     DepsIndex deps) {
            this.old = old;
            this.live = live;
            this.valid = valid;
            this.stale = stale;
            this.deps = deps;
        }

        /** 最初のブロックより前（L 行・T 行） */
        @Override
        public void outside(CacheReader in) {
            lastLine = in.line();
        }

        @Override
        public void begin(CacheReader in, FileRow f) {
            lastLine = in.line();
            markBlocksStart(in);
            old.blocks++;
            boolean inSources = f.path() != null && live.containsKey(f.path());
            if (!inSources && f.path() != null) {
                old.deleted.add(f.path());
            }
            block = new OldBlock(f, inSources, isValidBlock(f, live), in.lineStart(), in.irregularities());
            // F 行の件数（エラー数・未解決数など）も検査値で守る（crc 列だけを空にした形で足す）
            in.addWithoutLastColumnTo(block.checksum);
        }

        @Override
        public void row(CacheReader in) {
            lastLine = in.line();
            char rowType = in.rowType();
            if (block.firstRow) {
                // F 行の直後。I 行なら依存（パス3 が見る）。無ければ依存なしとみなす
                block.firstRow = false;
                if (rowType == CacheFormat.ROW_DEPENDENCIES) {
                    DependenciesRow i = in.dependenciesRow();
                    block.deps = i.deps();
                    block.declarations = i.declarations();
                }
            }
            in.addTo(block.checksum);
            if (rowType == CacheFormat.ROW_TYPE) {
                block.typeRows.add(in.line());
            }
        }

        /** 次の F 行・Z 行でも、ファイルの終わりでも同じに判定する（切れたキャッシュは Z 行の検査で丸ごと捨てる） */
        @Override
        public void end(CacheReader in, boolean complete) {
            damaged += finishOldBlock(block, in.lineStart(), in.irregularities(), live, valid, stale, old, deps);
            block = null;
        }

        @Override
        public void trailer(CacheReader in) {
            lastLine = in.line();
            markBlocksStart(in);
            trailers++;
        }

        private void markBlocksStart(CacheReader in) {
            if (old.blocksStart < 0) {
                old.blocksStart = in.lineStart();
            }
        }
    }

    /**
     * パス1 で 1 ブロックを読み終えたときの判定。
     *
     * <ul>
     *   <li>検査値が合い、サイズと内容ハッシュも一致する … 有効。書き写す候補（{@code old}）に積み、
     *       依存（I 行）を索引（{@code deps}）に書く。型解決に失敗していたブロックもここに入る
     *       （何かが変わった実行ではパス3 で必ず解析し直す。名前で特定できた失敗のブロックは依存で当てる。
     *       {@link #reanalyzeDependents}）</li>
     *   <li>それ以外 … 無効。宣言していた型（H 行）を「変わった型」に加える
     *       （改名・削除された型を参照していたファイルを解析し直すため）</li>
     * </ul>
     *
     * @param end              ブロックの終わり（次の F 行・Z 行の先頭）のファイル上の位置
     * @param irregularAtEnd   そのときの {@link CacheReader#irregularities}
     * @return 検査値が合わず、そのファイルを解析し直すブロックなら 1（ログの件数に数える）。それ以外は 0
     */
    private int finishOldBlock(OldBlock block, long end, long irregularAtEnd, Map<String, SourceFile> live,
                               Set<String> valid, StaleTypes stale, OldCache old, DepsIndex deps) {
        boolean intact = block.checksum.hex().equals(block.expectedCrc);
        // 置き場所のフォルダのパッケージも前回のパッケージに数える（JDT はパッケージがあるかをフォルダで決める。
        // 型を宣言しないファイル・解析に失敗したファイルだけのパッケージも、できた・無くなったと分かる）。
        // 今回のぶんは run の最初に今のソースの一覧から数える
        String unitPackage = (block.rel == null) ? null
                : StaleTypes.packageOfUnit(SameUnitFiles.unitNameOf(block.rel, oldFolders));
        stale.packageBefore(unitPackage);
        // 親型の関係はどのブロックのものも部分型の索引に足す（有効なブロックの型が、無効になったブロックや
        // 今回解析するファイルの型の部分型かもしれない。壊れたブロックの関係を足しても、解析し直すファイルが増えるだけ）
        List<TypeFact> declared = new ArrayList<>(block.typeRows.size());
        for (String row : block.typeRows) {
            TypeFact t = TypeFact.fromRow(CacheFormat.columnsOf(row));
            if (t != null) {
                stale.register(t);
                stale.packageBefore(t.pkg());
                declared.add(t);
            }
        }
        if (intact && block.identical) {
            // 有効なブロックは今のソースにある（isValidBlock）。パスは今のソース一覧の文字列を使い回す
            String rel = live.get(block.rel).relativePath();
            valid.add(rel);
            if (!block.declarations.isEmpty()) {
                oldDeclarations.put(rel, block.declarations);
            }
            for (TypeFact t : declared) {
                stale.packageNow(t.pkg());
                stale.declaredInValidBlock(t.typeFqn());
            }
            old.add(rel, block.start, end, block.errors, block.syntaxErrors, block.unresolved,
                    irregularAtEnd != block.irregularAtStart, block.resolutionFailed, block.resolutionNamed,
                    declared.isEmpty() ? null : declared.get(0).pkg());
            if (!block.deps.isEmpty()) {
                deps.add(old.size - 1, block.deps);
            }
            return 0;
        }
        old.allKept = false;
        for (TypeFact t : declared) {
            stale.add(t.typeFqn(), t.pkg());
        }
        if (unitPackage != null && (!intact || (declared.isEmpty() && !declaresNoType(block.rel)))) {
            // 型を 1 つも宣言していなかったブロック（解析に失敗したファイルの印のブロック。BlockWriter#failed。
            // エラーで JDT が型を落としたファイル・型を宣言しない package-info.java（宣言することもある）も）と、
            // 壊れたブロック（検査値が合わない。H 行が読めても、その H 行が本当の型かは分からない。経緯は docs/cache-unification-qa.md の
            // Q138）。前回そのファイルが宣言していた型が分からないので、置き場所のパッケージを中身の分からないパッケージにする
            // （変わった jar のパッケージと同じ扱い）
            stale.addOpaque(unitPackage);
        }
        // 今のソースに無いファイルのブロックは、壊れていても解析し直さないので数えない
        return (!intact && block.inSources) ? 1 : 0;
    }

    /**
     * 型を宣言できないコンパイル単位（{@code module-info.java}）か。相対パスのファイル名で見る（{@code endsWith} だと
     * {@code Xmodule-info.java} にも当たる）。{@code package-info.java} はふつう型を宣言しないが宣言できる（JLS 7.4.1 は
     * 推奨しないだけ）ので除かない。除いていたときは、そこに宣言したクラスの解析が失敗しても・そのファイルを消しても
     * パッケージが中身の分からないパッケージにならず、そのクラスを使うファイルを解析し直さなかった
     * （経緯は docs/cache-unification-qa.md の Q138）
     */
    static boolean declaresNoType(String relativePath) {
        int slash = relativePath.lastIndexOf('/');
        return relativePath.substring(slash + 1).equals("module-info.java");
    }

    /**
     * パス3・パス4。「変わった型」に触れる有効ブロックを再解析に回し、解析し直した結果として
     * 「変わった型」が増えていたら（宣言の連鎖。{@link CacheUpdater} のクラスコメント参照）もう一周する。
     *
     * ふつうは1周で止まる。周回が続くのは、解析し直したファイルの宣言か定数の値が変わったとき（数珠つなぎに
     * なっているとき）と、jar の変化で解析し直したファイルがあったときだけ。1周ごとに valid は減るだけで増えないので、必ず止まる。
     *
     * <p>パス3 は、パス1 が書いた依存の索引を先頭から読み、まだ有効なブロックのうち「変わった型」または
     * 「変わった jar のパッケージ」に触れるものを valid から外し、再解析の一覧に積む（旧キャッシュのブロックの順）。
     * 索引に無いブロックは依存が無い（どの型にも触れない）。旧キャッシュは読み直さない（索引を書けなかったときだけ
     * 読む。{@link #selectDependentsFromCache}）。ここでは何も書き出さない。書き写しは、連鎖が止まってから
     * {@link #copyValidBlocks} で行う。
     *
     * @param deps 依存の索引
     * @param old  パス1 で覚えたブロックの位置（索引を書けなかったときに、旧キャッシュから I 行を読むのに使う）
     */
    private void reanalyzeDependents(CallEdgeExtractor extractor, BlockWriter writer,
                                     Map<String, SourceFile> live, Set<String> valid, StaleTypes stale,
                                     DepsIndex deps, OldCache old)
            throws IOException {
        // 今のソースのパッケージはパス2 でそろった。できた・無くなったパッケージを決める
        stale.endOfSources();
        if (stale.isEmpty()) {
            return;   // 触れる先が無いので、読み直すだけ無駄
        }
        int mark;
        boolean first = true;
        do {
            mark = stale.mark();
            List<String> dependents = new ArrayList<>();
            List<String> libraryDependents = new ArrayList<>();
            if (first) {
                // 型とパッケージの衝突（JLS 7.1）。自分のパッケージの下にパッケージができた・無くなった・変わった jar の
                // パッケージがあるブロック。I 行に載らない（自分の型の名前が衝突する）ので依存では見つけられない。
                // パッケージは周回で変わらないので、最初の周回だけ見る（StaleTypes#collidesWithChangedPackage）
                for (int i = 0; i < old.size; i++) {
                    ReanalysisReason collides = stale.collidesWithChangedPackage(old.packages[i]);
                    if (collides != ReanalysisReason.UNTOUCHED && valid.remove(old.paths[i])) {
                        (collides == ReanalysisReason.BY_SOURCE ? dependents : libraryDependents).add(old.paths[i]);
                    }
                }
                first = false;
            }
            // 型解決に失敗していたブロックは、名前を照合せず必ず解析し直す（クラスの説明「型解決に失敗していたファイル」）。
            // 名前で特定できた失敗（NAMED）のブロックはここに入れず、下の select で I 行の名前に当てる。
            // 無い型・見えない型の名前は依存（I 行の型）に残らないので、依存では見つけられない。ここに来るのは何かが
            // 変わった実行だけ（isEmpty なら上で返している）。連鎖させるか（jarDriven・libraryDriven）は I 行から決める（下の select）
            for (int i = old.unresolvedTypes.nextSetBit(0); i >= 0; i = old.unresolvedTypes.nextSetBit(i + 1)) {
                if (valid.remove(old.paths[i])) {
                    (stale.hasSourceChanges() ? dependents : libraryDependents).add(old.paths[i]);
                }
            }
            DepsIndex.Consumer select = (index, depsCsv) -> {
                String rel = old.paths[index];
                // jar（か中身の分からないパッケージ）に触れていたかは、ほかの理由で選ばれた（名前が当たった・ソースの変化にも
                // 触れた・同じ名前のファイルの組として引き込まれた）ファイルでも見る。連鎖は選ばれた理由ではなくこれで決める（Q89）
                // 変わった jar に触れていただけのファイルは、解析し直した型が変わった jar の型を継承しているときだけ連鎖させる
                // （BlockWriter#libraryDriven）。中身の分からないパッケージに触れていたファイルと、型解決に失敗していた
                // ファイルは、今までどおり必ず連鎖させる
                if (stale.touchesOpaque(depsCsv, old.packages[index])) {
                    writer.jarDriven.add(rel);
                } else if (stale.touchesLibrary(depsCsv, old.packages[index])) {
                    (old.unresolvedTypes.get(index) || old.namedFailures.get(index)
                            ? writer.jarDriven : writer.libraryDriven).add(rel);
                }
                if (!valid.contains(rel)) {
                    return;   // すでに再解析に回した
                }
                ReanalysisReason touched = stale.touches(depsCsv, old.packages[index]);
                if (touched == ReanalysisReason.BY_SOURCE) {
                    valid.remove(rel);
                    dependents.add(rel);
                } else if (touched == ReanalysisReason.BY_LIBRARY) {
                    valid.remove(rel);
                    libraryDependents.add(rel);
                }
            };
            if (deps.usable()) {
                deps.forEach(select);
            } else {
                selectDependentsFromCache(old, select);
            }
            // 同じクラスが 2 つのソースフォルダにあるとき、その組は必ず一緒に解析する（SameUnitFiles）
            units.pullIntoPaths(dependents, libraryDependents, valid);
            writer.countAs = ReanalysisReason.BY_SOURCE;
            analyzeInBatches(extractor, filesOf(dependents, live), writer);
            writer.countAs = ReanalysisReason.BY_LIBRARY;
            analyzeInBatches(extractor, filesOf(libraryDependents, live), writer);
        } while (stale.mark() != mark && !valid.isEmpty());
    }

    /**
     * パス3 で依存の索引が使えない（書けなかった）ときの代わり。旧キャッシュを読み、パス1 で書き写す候補にした
     * ブロック（{@code old} に覚えた F 行の位置）の I 行を、索引に書くはずだったのと同じ順に渡す
     * （索引を使う前の読み方。ブロックの位置で照らすので、同じパスのブロックが 2 つある壊れたキャッシュでも
     * 索引と同じものを読む）。
     *
     * @throws IOException 読めない、または覚えた位置に F 行が無い（実行の途中で旧キャッシュが書き換えられた）
     */
    private void selectDependentsFromCache(OldCache old, DepsIndex.Consumer select) throws IOException {
        if (old.size == 0) {
            return;
        }
        int k = 0;
        int pending = -1;   // F 行を読んだ、依存の判定待ちのブロック（OldCache の添字）
        checkOldCacheUnchanged();
        try (CacheReader in = CacheReader.openAt(oldChannel, old.starts[0])) {
            while (in.next()) {
                char rowType = in.rowType();
                if (pending >= 0) {
                    // F 行の直後。I 行なら依存、無ければ依存なし（パス1 と同じ見方）
                    select.accept(pending, (rowType == CacheFormat.ROW_DEPENDENCIES)
                            ? in.dependenciesRow().deps() : "");
                    pending = -1;
                }
                if (k == old.size) {
                    break;
                }
                if (rowType == CacheFormat.ROW_FILE && in.lineStart() == old.starts[k]) {
                    pending = k++;
                }
            }
        }
        if (pending >= 0) {
            select.accept(pending, "");
        }
        if (k != old.size) {
            // 依存を読み落としたまま進めると、解析し直すべきファイルを静かに再利用してしまう
            throw new IOException(Messages.format("analysis.cache.changedWhileReading", config.cacheFile));
        }
    }

    /**
     * パス5。最後まで有効だったブロックを、旧キャッシュでの順のまま新キャッシュへ書き写す。
     *
     * F 行も含めてそのまま書き写す。F 行の中身（パス・サイズ・内容ハッシュ・検査値）は、有効だと
     * 判定した時点で今のファイルと一致しているので、書き直す必要がない。
     * L 行はブロックの外（先頭）にあり、ここでは書き写さない（新しいものを先頭に書いている）。
     *
     * <p>パス1 で覚えたブロックの範囲を、行に戻さずバイトのまま写す（{@link FileChannel#transferTo}。
     * 隣り合うブロックはまとめて 1 回で写す）。書き手の書くとおりの形でないブロック（空行・CRLF を含む。
     * 手で直した・改行を変換したキャッシュ）だけは行に戻し、{@code '\n'} で書き直す（行として読んで
     * 書き直していたときと同じバイト列にするため）。
     *
     * 書き写したブロックの数を {@code result.reused} に、そこに含まれる型解決できなかった
     * 呼び出しの件数（F 行の未解決数）を {@code result.unresolved} に足す。数は最終行
     * （{@link CacheFormat#trailerFor}）にも出すので、valid の件数ではなく実際に書いた数を数える。
     */
    private void copyValidBlocks(OldCache old, Set<String> valid, FileChannel out, BufferedWriter cacheOut,
                                 CachePhaseResult result) throws IOException {
        // パス1 で読んだのと同じチャネルから写す（名前で開き直すと、そのあいだに差し替えられたファイルの、
        // パス1 で覚えた位置とは関係の無いバイトを写しかねない）。大きさが変わっていれば止める
        checkOldCacheUnchanged();
        FileChannel in = oldChannel;
        long pendingStart = -1;   // まだ写していない、隣り合うブロックをまとめた範囲
        long pendingEnd = -1;
        for (int i = 0; i < old.size; i++) {
            String rel = old.paths[i];
            if (!valid.contains(rel)) {
                continue;   // パス3 で解析し直した
            }
            result.reused++;
            // 前の実行でエラーだったファイルは、書き写した今回もエラーのままである。
            // ここで数えないと、2回目以降の実行で警告が消えてしまう
            result.countErrors(rel, old.errors[i], old.syntaxErrors[i]);
            result.unresolved += old.unresolved[i];
            if (old.irregular.get(i)) {
                transfer(in, pendingStart, pendingEnd, out, cacheOut);
                pendingStart = -1;
                pendingEnd = -1;
                rewriteLines(old.starts[i], old.ends[i], cacheOut);
            } else if (pendingEnd == old.starts[i]) {
                pendingEnd = old.ends[i];
            } else {
                transfer(in, pendingStart, pendingEnd, out, cacheOut);
                pendingStart = old.starts[i];
                pendingEnd = old.ends[i];
            }
        }
        transfer(in, pendingStart, pendingEnd, out, cacheOut);
        checkOldCacheUnchanged();
    }

    /**
     * 旧キャッシュの {@code [start, end)} を新キャッシュの今の位置へバイトのまま写す（{@code start < 0} なら何もしない）。
     * それまでに {@code cacheOut} へ書いた行を先に吐き出してから写す（同じファイルの続きに並ぶように）
     */
    private void transfer(FileChannel in, long start, long end, FileChannel out, BufferedWriter cacheOut)
            throws IOException {
        if (start < 0 || end <= start) {
            return;
        }
        cacheOut.flush();
        long at = out.position();
        long done = 0;
        long count = end - start;
        while (done < count) {
            long n = in.transferTo(start + done, count - done, out);
            if (n <= 0) {
                // パス1 で読んだ範囲が読めない（実行の途中で旧キャッシュが書き換えられた）
                throw new EOFException(config.cacheFile + " @" + (start + done));
            }
            done += n;
            // 書いた先の位置を明示しておく（続きの行の書き出しと次の転送が、写した範囲の直後から始まるように）
            out.position(at + done);
        }
    }

    /** 旧キャッシュの {@code [start, end)} を行に戻し、空行を除いて {@code '\n'} で書き直す */
    private void rewriteLines(long start, long end, BufferedWriter cacheOut) throws IOException {
        try (CacheReader in = CacheReader.openAt(oldChannel, start)) {
            while (in.next() && in.lineStart() < end) {
                writeLine(cacheOut, in.line());
            }
        }
    }

    /**
     * 1 行を書く。行の区切りは OS によらず {@code '\n'}（{@code BufferedWriter.newLine()} は使わない。
     * どの OS で書いても同じバイト列になり、ブロックの検査値も OS によらず同じになる）
     */
    static void writeLine(BufferedWriter w, String line) throws IOException {
        w.write(line);
        w.write('\n');
    }

}
