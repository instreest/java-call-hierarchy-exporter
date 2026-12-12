// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.cache;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 依存 jar の型索引（{@code library-index.tsv}）。キャッシュと同じフォルダに置く、キャッシュの<b>付き添い</b>のファイルで、
 * 依存 jar・クラスフォルダの 1 件ごとに、中のクラスの一覧（エントリ名と、中身を表す値）を持つ。
 *
 * <h2>何のためにあるか</h2>
 * 依存 jar が変わったとき、L 行（jar のパス・指紋・パッケージ一覧）だけでは「jar のどのクラスが変わったか」が
 * 分からないので、その jar のパッケージの型を名前にするファイルをすべて解析し直すしかなかった。前回の実行で見た
 * クラスの一覧をここに残しておけば、今回の一覧と比べて、中身の変わったクラスと、名前が増えた・減ったパッケージだけを
 * 影響範囲にできる（{@code jche.analysis.LibraryDiff}）。旧版にだけあったクラスも、消した jar のクラスも、ここから分かる。
 *
 * <h2>無くても壊れていてもよい</h2>
 * 影響範囲を<b>狭める</b>ためだけの情報で、事実（ブロック）は持たない。無い・読めない・途中で切れている・L 行の指紋と
 * 合わないときは、その jar を今までどおり「パッケージすべてが変わった」として扱う（広いほうに倒れるだけで、結果は
 * 変わらない）。そのため、キャッシュ本体と別のファイルにしてあり、キャッシュの版（{@link CacheFormat#VERSION}）にも
 * 入れない。形を変えるときはこのファイルの版（{@link #VERSION}）を変える（古い索引は読めないものとして捨てる）。
 *
 * <h2>形式</h2>
 * <pre>
 *   ヘッダ行   {@link #VERSION}
 *   L 行       jar のパス（L 行と同じ綴り）  指紋（L 行と同じ値）  形の指紋を取ったか（{@code S} / {@code -}）
 *   E 行       エントリ名  中身を表す値  形の指紋    直前の L 行の jar のクラス 1 つ。エントリ名の順
 *   Z 行       L 行の数（最後まで書き終えた印）
 * </pre>
 * 列の符号化はキャッシュと同じ（{@link CacheFormat#joinRow}）。行の区切りは {@code '\n'}。
 * 形の指紋（メソッドの本体を除いたクラスファイルのハッシュ。{@code jche.analysis.ClassShape}）は、クラスの中身を読まないと
 * 作れないので、jar の指紋が前回の索引と同じなら、前回の索引の E 行をそのまま写す（{@link Sections}・{@link Writer#copy}）。
 */
public final class LibraryIndex {

    /** 索引の形式の版。違う版の索引は読まない（無いものとして扱う） */
    public static final String VERSION = "jche-library-index-v2";
    /** 索引のファイル名（キャッシュと同じフォルダ） */
    public static final String FILE_NAME = "library-index.tsv";

    private LibraryIndex() {
    }

    /**
     * jar のクラス 1 つ。
     *
     * @param name  エントリ名（{@code a/b/C.class}。jar の中の名前そのまま）
     * @param rest  中身を表す値（同じなら、JDT がそのクラスから読むものは同じ）
     * @param shape 形の指紋（メソッドの本体を除いた中身のハッシュ）。取っていない・取れなかったなら空文字。
     *              {@code rest} が違っても、両方にあって同じなら、JDT がそのクラスから読むものは同じ
     */
    public record Entry(String name, String rest, String shape) {
    }

    /** キャッシュのファイルに対する索引のファイル */
    public static Path fileFor(Path cacheFile) {
        return cacheFile.resolveSibling(FILE_NAME);
    }

    /**
     * 索引を書く。{@link #close} で最終行（Z 行）を書く。書けなくても例外は投げず（索引は無くてもよい）、
     * {@link #written} が偽になる（呼び出し側は書きかけのファイルを捨てる）
     */
    public static final class Writer implements Closeable {
        private OutputStream out;
        private int libraries;
        private boolean failed;

        public Writer(Path file) {
            try {
                out = new BufferedOutputStream(Files.newOutputStream(file));
                line(VERSION);
            } catch (IOException | RuntimeException e) {
                failed = true;
            }
        }

        private void line(String row) throws IOException {
            out.write(row.getBytes(StandardCharsets.UTF_8));
            out.write('\n');
        }

        /**
         * jar 1 件ぶん（L 行と E 行）を書く。
         *
         * @param shaped 形の指紋を取ったか（取れなかったクラスの E 行は空でよい）
         */
        public void library(String path, String fingerprint, boolean shaped, List<Entry> entries) {
            if (failed) {
                return;
            }
            try {
                line(CacheFormat.joinRow("L", path, fingerprint, shaped ? SHAPED : UNSHAPED));
                for (Entry e : entries) {
                    line(CacheFormat.joinRow("E", e.name(), e.rest(), e.shape()));
                }
                libraries++;
            } catch (IOException | RuntimeException e) {
                failed = true;
            }
        }

        /** 前回の索引の jar 1 件ぶん（L 行と E 行）を、バイトのまま写す（行に戻さない。ヒープに載せない） */
        public void copy(Sections from, String path) {
            if (failed) {
                return;
            }
            long[] range = from.ranges.get(path);
            try (FileChannel in = FileChannel.open(from.file, StandardOpenOption.READ)) {
                out.flush();
                InputStream bytes = Channels.newInputStream(in.position(range[0]));
                long left = range[1] - range[0];
                byte[] buffer = new byte[8192];
                while (left > 0) {
                    int n = bytes.read(buffer, 0, (int) Math.min(buffer.length, left));
                    if (n < 0) {
                        throw new IOException("truncated");
                    }
                    out.write(buffer, 0, n);
                    left -= n;
                }
                libraries++;
            } catch (IOException | RuntimeException e) {
                failed = true;
            }
        }

        /** 最後まで書けたか（{@link #close} のあとで見る） */
        public boolean written() {
            return !failed;
        }

        @Override
        public void close() {
            if (out == null) {
                return;
            }
            try {
                if (!failed) {
                    line(CacheFormat.joinRow("Z", Integer.toString(libraries)));
                }
            } catch (IOException | RuntimeException e) {
                failed = true;
            } finally {
                try {
                    out.close();
                } catch (IOException | RuntimeException e) {
                    failed = true;
                }
            }
        }
    }

    /**
     * 前回の索引のどこに、どの jar の行があるか（jar のパス -> L 行の先頭と、次の L 行か Z 行の先頭のバイトの位置）。
     * 形の指紋を取ってある jar だけを持つ。E 行はヒープに載せない
     */
    public static final class Sections {
        private final Path file;
        private final Map<String, long[]> ranges = new HashMap<>();
        private final Map<String, String> fingerprints = new HashMap<>();

        private Sections(Path file) {
            this.file = file;
        }

        /** その jar（パスと指紋が合うもの）の行が、形の指紋つきであるか */
        public boolean has(String path, String fingerprint) {
            return !fingerprint.isEmpty() && fingerprint.equals(fingerprints.get(path));
        }
    }

    /**
     * 前回の索引を 1 回読み、形の指紋を取ってある jar の行の位置を集める。無い・版が違う・途中で切れている・読めない・
     * 同じパスが 2 回あるなら、何も持たない（どの jar も写せないので、呼び出し側は形の指紋を取り直す）
     */
    public static Sections sectionsOf(Path file) {
        Sections found = new Sections(file);
        if (file == null || !Files.isRegularFile(file)) {
            return found;
        }
        Sections none = new Sections(file);
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
            long position = 0;
            long lineStart = 0;
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int first = -1;          // 行の最初のバイト
            boolean header = true;
            String open = null;      // 位置を集めている jar（写せない jar なら null）
            int libraries = 0;
            boolean finished = false;
            for (int b = in.read(); b >= 0; b = in.read()) {
                position++;
                if (b != '\n') {
                    if (first < 0) {
                        first = b;
                    }
                    // 中身を見るのはヘッダ行と L 行・Z 行だけ（E 行はバイトを数えるだけ）
                    if (header || first == 'L' || first == 'Z') {
                        line.write(b);
                    }
                    continue;
                }
                String text = line.toString(StandardCharsets.UTF_8);
                line.reset();
                int kind = first;
                first = -1;
                if (header) {
                    if (!VERSION.equals(text)) {
                        return none;
                    }
                    header = false;
                } else if (finished) {
                    return none;
                } else if (kind == 'L' || kind == 'Z') {
                    if (open != null) {
                        found.ranges.get(open)[1] = lineStart;
                        open = null;
                    }
                    String[] cols = CacheFormat.columnsOf(text);
                    if (kind == 'Z') {
                        if (cols.length != 2 || !cols[1].equals(Integer.toString(libraries))) {
                            return none;
                        }
                        finished = true;
                    } else {
                        if (cols.length != 4) {
                            return none;
                        }
                        libraries++;
                        if (found.fingerprints.containsKey(cols[1])) {
                            return none;
                        }
                        if (SHAPED.equals(cols[3]) && !cols[2].isEmpty()) {
                            found.fingerprints.put(cols[1], cols[2]);
                            found.ranges.put(cols[1], new long[] {lineStart, -1});
                            open = cols[1];
                        }
                    }
                } else if (kind != 'E') {
                    return none;
                }
                lineStart = position;
            }
            return (finished && line.size() == 0 && first < 0) ? found : none;
        } catch (IOException | RuntimeException e) {
            return none;
        }
    }

    private static final String SHAPED = "S";
    private static final String UNSHAPED = "-";

    /**
     * 索引から、求める jar のクラスの一覧を読む。
     *
     * @param file   索引のファイル（無くてもよい）
     * @param wanted 求める jar のパス -> その指紋。パスと指紋の両方が合う jar だけを返す
     * @return jar のパス -> クラスの一覧。索引が無い・版が違う・途中で切れている・読めないなら空（どの jar も
     *         「索引に無い」ことになり、呼び出し側は広いほうに倒す）
     */
    public static Map<String, List<Entry>> read(Path file, Map<String, String> wanted) {
        Map<String, List<Entry>> found = new HashMap<>();
        if (file == null || wanted.isEmpty() || !Files.isRegularFile(file)) {
            return found;
        }
        try (BufferedReader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            if (!VERSION.equals(in.readLine())) {
                return new HashMap<>();
            }
            List<Entry> current = null;
            int libraries = 0;
            boolean finished = false;
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                if (finished) {
                    return new HashMap<>();   // 最終行のあとに行がある
                }
                String[] cols = CacheFormat.columnsOf(line);
                if (cols.length == 4 && cols[0].equals("L")) {
                    libraries++;
                    current = null;
                    // 同じパスが 2 回あれば、どちらが本物か分からないので、その jar は索引に無いものとする
                    if (cols[2].equals(wanted.get(cols[1])) && !cols[2].isEmpty()) {
                        if (found.containsKey(cols[1])) {
                            return new HashMap<>();
                        }
                        current = new ArrayList<>();
                        found.put(cols[1], current);
                    }
                } else if (cols.length == 4 && cols[0].equals("E")) {
                    if (libraries == 0) {
                        return new HashMap<>();
                    }
                    if (current != null) {
                        current.add(new Entry(cols[1], cols[2], cols[3]));
                    }
                } else if (cols.length == 2 && cols[0].equals("Z")) {
                    if (!cols[1].equals(Integer.toString(libraries))) {
                        return new HashMap<>();
                    }
                    finished = true;
                } else {
                    return new HashMap<>();
                }
            }
            return finished ? found : new HashMap<>();
        } catch (IOException | RuntimeException e) {
            return new HashMap<>();
        }
    }
}
