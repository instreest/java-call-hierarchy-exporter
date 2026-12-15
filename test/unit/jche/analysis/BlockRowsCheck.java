// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import jche.cache.BlockChecksum;
import jche.cache.CacheFormat;
import jche.cache.CacheReader;
import jche.cache.DependenciesRow;
import jche.cache.FileAnalysis;
import jche.cache.FileRow;
import jche.cache.ResolutionFailure;
import jche.cache.TypeFact;

/**
 * キャッシュのブロックの「書く形」（{@link BlockRows}）と「読む形」（{@link FileRow}・{@link DependenciesRow}・
 * {@link CacheReader#forEachBlock}）の検査。
 *
 * <p>ブロックの形（F 行の列・F 行の直後の I 行・検査値の求め方・ブロックの切れ目）は、書き手と 11 か所の読み手が
 * それぞれ知っていた。ここでは 1 ブロックを手で組んで行にし、読み手の入口で読み戻して、書いたものがそのまま
 * 返ること・検査値が合うこと・切れ目が正しく伝わることを見る。書くバイト列が版ごとに変わっていないことは
 * {@code test/cacheversion}（題材を解析したキャッシュの指紋）が見る。
 */
public final class BlockRowsCheck {

    private static int failures;
    private static int checked;

    private BlockRowsCheck() {
    }

    public static void main(String[] args) throws IOException {
        // ---- 書く形: 先頭が F 行、次が I 行。F 行の検査値は残りの行から求め直したものと合う ----
        FileAnalysis fa = new FileAnalysis("src/p/A.java", 123);
        fa.errors = 2;
        fa.syntaxErrors = 1;
        fa.hash = "abc";
        fa.types.add(new TypeFact("p.A", TypeFact.CONCRETE, List.of("p.Base"), "p", "", List.of(), List.of(),
                List.of()));
        fa.referencedTypes.add("p.A");       // 自分が宣言する型は I 行に書かない
        fa.referencedTypes.add("q.Used");
        fa.imports.add("r.*");
        List<String> rows = BlockRows.of(fa);
        expect("先頭は F 行", CacheFormat.ROW_FILE, CacheFormat.rowTypeOf(rows.get(0)));
        expect("次は I 行", CacheFormat.ROW_DEPENDENCIES, CacheFormat.rowTypeOf(rows.get(1)));
        FileRow f = FileRow.fromRow(CacheFormat.columnsOf(rows.get(0)));
        expect("F 行: path", "src/p/A.java", f.path());
        expect("F 行: size", 123L, f.size());
        expect("F 行: errors", 2, f.errors());
        expect("F 行: syntaxErrors", 1, f.syntaxErrors());
        expect("F 行: hash", "abc", f.hash());
        expect("F 行: unresolved", 0, f.unresolved());
        expect("F 行は読んで書き直しても同じ行", rows.get(0), f.toRow());
        List<String> body = rows.subList(1, rows.size());
        expect("F 行の検査値は残りの行から求めたもの", f.crc(), f.withCrc("").sealedWith(body).crc());
        expect("内容ハッシュを変えれば検査値も変わる", false,
                f.crc().equals(f.withHash("").sealedWith(body).crc()));
        DependenciesRow i = DependenciesRow.fromRow(CacheFormat.columnsOf(rows.get(1)));
        expect("I 行: 参照した型と import から自分の型を除き、名前の順", "q.Used,r.*", i.deps());
        expect("I 行: 宣言の指紋は BlockRows が求めるもの", BlockRows.declarationsDigestOf(fa), i.declarations());
        expect("I 行は読んで書き直しても同じ行", rows.get(1), i.toRow());
        expect("同じ解析結果からは同じ行", rows, BlockRows.of(fa));

        // ---- 解決状態（F 行）と失敗した箇所（X 行。I 行の次）。書いた状態を読み手が同じに読む ----
        expect("エラーのあるファイルは FAILED", CacheFormat.RESOLUTION_FAILED, f.resolution());
        expect("FAILED: resolutionFailed", true, f.resolutionFailed());
        expect("FAILED: resolutionNamed", false, f.resolutionNamed());
        FileRow clean = FileRow.fromRow(CacheFormat.columnsOf(BlockRows.of(new FileAnalysis("src/p/C.java", 1)).get(0)));
        expect("失敗の無いファイルは OK", CacheFormat.RESOLUTION_OK, clean.resolution());
        expect("OK: resolutionFailed", false, clean.resolutionFailed());
        FileAnalysis named = new FileAnalysis("src/p/N.java", 7);
        named.errors = 1;
        named.noteFailure(ResolutionFailure.IMPORT, "gone.lib.Lib", 2, true);
        named.failuresExplained = true;
        List<String> namedRows = BlockRows.of(named);
        FileRow n = FileRow.fromRow(CacheFormat.columnsOf(namedRows.get(0)));
        expect("どの失敗も名前で説明できたファイルは NAMED", CacheFormat.RESOLUTION_NAMED, n.resolution());
        expect("NAMED: resolutionFailed（失敗ではある）", true, n.resolutionFailed());
        expect("NAMED: resolutionNamed", true, n.resolutionNamed());
        expect("NAMED: F 行は読んで書き直しても同じ行", namedRows.get(0), n.toRow());
        expect("X 行は I 行の次", CacheFormat.ROW_RESOLUTION_FAILURE, CacheFormat.rowTypeOf(namedRows.get(2)));
        expect("NAMED: 検査値が合う", n.crc(),
                n.withCrc("").sealedWith(namedRows.subList(1, namedRows.size())).crc());
        named.noteFailure(ResolutionFailure.CALL, "run", 3, false);
        expect("説明できない失敗が 1 つでもあれば FAILED", CacheFormat.RESOLUTION_FAILED,
                FileRow.fromRow(CacheFormat.columnsOf(BlockRows.of(named).get(0))).resolution());
        FileAnalysis notWhole = new FileAnalysis("src/p/M.java", 7);
        notWhole.noteFailure(ResolutionFailure.IMPORT, "gone.lib.Lib", 2, true);
        expect("ファイル全体の決まりを満たさなければ FAILED", CacheFormat.RESOLUTION_FAILED,
                FileRow.fromRow(CacheFormat.columnsOf(BlockRows.of(notWhole).get(0))).resolution());

        // ---- 解析できなかったファイルの印: F 行と I 行だけ。内容ハッシュは空（次回かならず解析し直す） ----
        List<String> marker = BlockRows.failedMarker("src/p/Broken.java", 9);
        FileRow failed = FileRow.fromRow(CacheFormat.columnsOf(marker.get(0)));
        expect("印: path", "src/p/Broken.java", failed.path());
        expect("印: hash は空", "", failed.hash());
        expect("印: 解決状態は FAILED", CacheFormat.RESOLUTION_FAILED, failed.resolution());
        expect("印: 検査値が合う", failed.crc(),
                failed.withCrc("").sealedWith(marker.subList(1, marker.size())).crc());

        // ---- 壊れた F 行: 落ちずに「どれとも一致しない値」になる ----
        FileRow bare = FileRow.fromRow(new String[] {"F"});
        expect("列の無い F 行: path は null", null, bare.path());
        expect("列の無い F 行: size", FileRow.NO_SIZE, bare.size());
        expect("列の無い F 行: crc は空", "", bare.crc());
        expect("列の無い F 行: 解決状態は失敗とみなす", true, bare.resolutionFailed());
        expect("列の無い F 行: 名前で特定できた失敗ではない", false, bare.resolutionNamed());
        expect("読めない解決状態は失敗とみなし、名前で特定できた失敗にはしない", List.of(true, false),
                List.of(FileRow.fromRow(new String[] {"F", "x.java", "1", "0", "h", "0", "0", "named", "c"})
                                .resolutionFailed(),
                        FileRow.fromRow(new String[] {"F", "x.java", "1", "0", "h", "0", "0", "named", "c"})
                                .resolutionNamed()));
        FileRow junk = FileRow.fromRow(new String[] {"F", "x.java", "12x", "?", "h"});
        expect("数でない size", FileRow.NO_SIZE, junk.size());
        expect("数でない errors は 0", 0, junk.errors());
        expect("I 行の列が無ければ空", DependenciesRow.EMPTY, DependenciesRow.fromRow(new String[] {"I"}));

        // ---- 読む形: ブロックの切れ目。F 行から次の F 行・Z 行の手前までが 1 ブロック ----
        List<String> second = BlockRows.of(new FileAnalysis("src/p/B.java", 5));
        List<String> file = new ArrayList<>();
        file.add("header");
        file.add("T\tbefore-blocks");
        file.addAll(rows);
        file.addAll(second);
        file.add(CacheFormat.trailerFor(2));
        List<String> events = visit(file);
        List<String> want = new ArrayList<>();
        want.add("outside T");
        want.add("begin src/p/A.java");
        for (int r = 1; r < rows.size(); r++) {
            want.add("row " + CacheFormat.rowTypeOf(rows.get(r)));
        }
        want.add("end complete crc-ok");
        want.add("begin src/p/B.java");
        for (int r = 1; r < second.size(); r++) {
            want.add("row " + CacheFormat.rowTypeOf(second.get(r)));
        }
        want.add("end complete crc-ok");
        want.add("trailer");
        expect("ブロック 2 つと Z 行", want, events);

        // Z 行が無いまま終わったブロックは complete でない（書いている途中で切れたかもしれない）
        List<String> cut = new ArrayList<>(file.subList(0, file.size() - 1));
        List<String> cutEvents = visit(cut);
        expect("Z 行の無いファイル: 最後のブロックは complete でない", "end cut crc-ok",
                cutEvents.get(cutEvents.size() - 1));
        expect("Z 行の無いファイル: 手前のブロックは complete", true, cutEvents.contains("end complete crc-ok"));
        // 最後のブロックの行が欠ければ、検査値が合わない
        List<String> torn = new ArrayList<>(file.subList(0, 2 + rows.size() - 1));
        List<String> tornEvents = visit(torn);
        expect("行の欠けたブロック: 検査値が合わない", "end cut crc-NG", tornEvents.get(tornEvents.size() - 1));
        // ブロックが 1 つも無ければ begin も end も呼ばれない
        expect("ブロックの無いファイル", List.of("outside T", "trailer"),
                visit(List.of("header", "T\tx", CacheFormat.trailerFor(0))));

        if (failures == 0) {
            System.out.println("  OK   ブロックの書く形と読む形（BlockRows・FileRow・forEachBlock）: " + checked + " 件");
        } else {
            System.out.println("  NG   ブロックの書く形と読む形（BlockRows・FileRow・forEachBlock）: " + failures + " / "
                    + checked + " 件が期待と違います");
            System.exit(1);
        }
    }

    /** 行をファイルに書いて {@link CacheReader#forEachBlock} で読み、呼ばれた順を文字列で返す */
    private static List<String> visit(List<String> lines) throws IOException {
        Path file = Files.createTempFile("jche-blockrows", ".tsv");
        try {
            Files.write(file, (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
            List<String> events = new ArrayList<>();
            try (CacheReader in = CacheReader.open(file)) {
                in.forEachBlock(new CacheReader.BlockVisitor() {
                    private final BlockChecksum checksum = new BlockChecksum();
                    private FileRow current;

                    @Override
                    public void outside(CacheReader at) {
                        events.add("outside " + at.rowType());
                    }

                    @Override
                    public void begin(CacheReader at, FileRow f) {
                        current = f;
                        checksum.reset();
                        at.addWithoutLastColumnTo(checksum);
                        events.add("begin " + f.path());
                    }

                    @Override
                    public void row(CacheReader at) {
                        at.addTo(checksum);
                        events.add("row " + at.rowType());
                    }

                    @Override
                    public void end(CacheReader at, boolean complete) {
                        events.add("end " + (complete ? "complete" : "cut")
                                + (checksum.hex().equals(current.crc()) ? " crc-ok" : " crc-NG"));
                    }

                    @Override
                    public void trailer(CacheReader at) {
                        events.add("trailer");
                    }
                });
            }
            return events;
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static void expect(String what, Object expected, Object actual) {
        checked++;
        if (!java.util.Objects.equals(expected, actual)) {
            failures++;
            System.out.println("  NG   " + what + " = " + actual + "（期待: " + expected + "）");
        }
    }
}
