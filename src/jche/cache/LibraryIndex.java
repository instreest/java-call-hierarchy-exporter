// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.cache;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
 *   L 行       jar のパス（L 行と同じ綴り）  指紋（L 行と同じ値）
 *   E 行       エントリ名  中身を表す値          直前の L 行の jar のクラス 1 つ。エントリ名の順
 *   Z 行       L 行の数（最後まで書き終えた印）
 * </pre>
 * 列の符号化はキャッシュと同じ（{@link CacheFormat#joinRow}）。行の区切りは {@code '\n'}。
 */
public final class LibraryIndex {

    /** 索引の形式の版。違う版の索引は読まない（無いものとして扱う） */
    public static final String VERSION = "jche-library-index-v1";
    /** 索引のファイル名（キャッシュと同じフォルダ） */
    public static final String FILE_NAME = "library-index.tsv";

    private LibraryIndex() {
    }

    /**
     * jar のクラス 1 つ。
     *
     * @param name エントリ名（{@code a/b/C.class}。jar の中の名前そのまま）
     * @param rest 中身を表す値（同じなら、JDT がそのクラスから読むものは同じ）
     */
    public record Entry(String name, String rest) {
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
        private BufferedWriter out;
        private int libraries;
        private boolean failed;

        public Writer(Path file) {
            try {
                out = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
                out.write(VERSION);
                out.write('\n');
            } catch (IOException | RuntimeException e) {
                failed = true;
            }
        }

        /** jar 1 件ぶん（L 行と E 行）を書く */
        public void library(String path, String fingerprint, List<Entry> entries) {
            if (failed) {
                return;
            }
            try {
                out.write(CacheFormat.joinRow("L", path, fingerprint));
                out.write('\n');
                for (Entry e : entries) {
                    out.write(CacheFormat.joinRow("E", e.name(), e.rest()));
                    out.write('\n');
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
                    out.write(CacheFormat.joinRow("Z", Integer.toString(libraries)));
                    out.write('\n');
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
                if (cols.length == 3 && cols[0].equals("L")) {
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
                } else if (cols.length == 3 && cols[0].equals("E")) {
                    if (libraries == 0) {
                        return new HashMap<>();
                    }
                    if (current != null) {
                        current.add(new Entry(cols[1], cols[2]));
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
