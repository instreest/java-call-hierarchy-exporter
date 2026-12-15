// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import jche.analysis.CallEdgeExtractor.SourceFile;
import jche.cache.FileAnalysis;
import jche.cache.TypeFact;
import jche.util.FileHash;
import jche.util.Messages;
import jche.util.Progress;
import jche.util.Warnings;

/**
 * 解析結果（{@link FileAnalysis}。ソースファイル 1 つ分の事実）を受け取って即座にキャッシュの 1 ブロックとして
 * 書き出し、件数と進捗を数える。1ファイル分だけをヒープに載せ、書き出したら即破棄する。
 *
 * <p>「事実をどの行にどう並べるか」は {@link BlockRows} が決める（状態を持たない関数）。ここは書き出しと、
 * 書いたあとの数え方・連鎖の判定を持つ。
 *
 * <p>差分更新（{@link CacheUpdater}）の中では、パス2（変わったファイル）とパス3・4（変わった型に触れるファイル）の
 * 解析結果の受け手として使われる。解析し直したファイルの型を「変わった型」（{@link StaleTypes}）に加えるかは
 * {@link ReanalysisCascade} で決める。
 */
final class BlockWriter implements CallEdgeExtractor.Sink {
    private final BufferedWriter cacheOut;
    private final CachePhaseResult result;
    private final Progress progress;
    /** 解析したファイルの内容ハッシュを求める（F行に書くため） */
    private final Function<SourceFile, String> hasher;
    /** 相対パス -> 旧キャッシュの自分の宣言の指紋（{@link ReanalysisCascade#WHEN_DECLARATIONS_CHANGED} の判定用） */
    private final Map<String, String> oldDeclarations;
    /** 解析のあいだに中身が変わったファイル（{@link CacheUpdater#changedDuringRun}）を積む先 */
    private final Set<String> changedDuringRun;
    /** この実行で解析したファイル（{@link CacheUpdater#parsedThisRun}）を積む先 */
    private final Set<String> parsedThisRun;
    /** ファイルの置き場所のフォルダのパッケージ（{@link StaleTypes#packageOfUnit}。解析に失敗したファイルに使う） */
    private final Function<SourceFile, String> packageOfFile;
    /** 最後にブロックを書いたファイル（受け手の途中で失敗したときに、印のブロックを重ねて書かないため） */
    private String lastWritten;
    /** 書いた印のブロックの数（{@link #failed}。Z 行のブロック数に足す） */
    private long failedBlocks;
    /** 「変わった型」の集合。非nullのときだけ {@link #cascade} に従って型を加える（連鎖の判定にも使う） */
    StaleTypes stale;
    /** 解析したファイルが宣言する型を「変わった型」に加える条件 */
    ReanalysisCascade cascade = ReanalysisCascade.ALWAYS;
    /** 解析した理由。集計の内訳にだけ使う（UNTOUCHED は「自分が変わった・新規」。連鎖の判定には使わない） */
    ReanalysisReason countAs = ReanalysisReason.UNTOUCHED;
    /**
     * 解析し直したら、宣言する型を必ず「変わった型」に加えるファイル（相対パス）。旧キャッシュの I 行が中身の分からない
     * パッケージ（{@link StaleTypes#addOpaque}。解析に失敗したファイルの）に触れていたファイルと、型解決に失敗していて
     * 変わった jar に触れていたファイル。どの理由で選ばれたか（{@link #countAs}）に依らない（Q84）。
     * 理由で決めると、同じファイルがソースの変化にも触れていたときに連鎖を落とす（Q89）
     */
    final Set<String> jarDriven = new HashSet<>();
    /**
     * 旧キャッシュの I 行が、変わった jar の型かパッケージに触れていた、型解決に失敗していなかったファイル（相対パス。
     * {@link #jarDriven} に入れたものは除く）。解析し直したら、宣言する型のうち<b>変わった jar の型を継承しているもの</b>
     * （{@link StaleTypes#inheritsChangedLibrary}）があるときだけ、宣言する型を「変わった型」に加える。
     *
     * <p>以前は {@link #jarDriven} と同じく必ず加えていた（Q84。jar の親の親から継承したものは宣言の指紋に入らない）。
     * 継承したものが変わるのは、H 行に載っている jar の祖先のどれかが変わったときだけなので、それを直接見る。
     * jar の型を本体の中でだけ使うファイル（宣言も祖先も変わらない）からは連鎖しない。解析し直した結果が型解決に
     * 失敗しているときは、祖先が H 行に載っていないことがあるので必ず加える。無名クラス・ローカルクラスだけが
     * 継承しているときは、その型だけを加える（ほかのファイルからは名前にできない）
     */
    final Set<String> libraryDriven = new HashSet<>();
    private long done;

    BlockWriter(BufferedWriter cacheOut, CachePhaseResult result, Progress progress,
                Function<SourceFile, String> hasher, Map<String, String> oldDeclarations,
                Set<String> changedDuringRun, Set<String> parsedThisRun,
                Function<SourceFile, String> packageOfFile) {
        this.cacheOut = cacheOut;
        this.result = result;
        this.progress = progress;
        this.hasher = hasher;
        this.oldDeclarations = oldDeclarations;
        this.changedDuringRun = changedDuringRun;
        this.parsedThisRun = parsedThisRun;
        this.packageOfFile = packageOfFile;
    }

    /** 書いた印のブロックの数 */
    long failedBlocks() {
        return failedBlocks;
    }

    /** 無名クラス・ローカルクラスの名前か（{@code $} の直後が数字。JDT の 2 進の名前の決まり） */
    private static boolean isLocalOrAnonymous(String typeFqn) {
        for (int i = typeFqn.indexOf('$'); i >= 0; i = typeFqn.indexOf('$', i + 1)) {
            if (i + 1 < typeFqn.length() && Character.isDigit(typeFqn.charAt(i + 1))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析したファイルが宣言する型を「変わった型」に加えるか。
     * パス4 では、必ず連鎖させるファイル（{@link #jarDriven}）と、
     * sealed な型かアノテーション型を宣言しているとき（{@link FileAnalysis#cascadesWhenReanalysed}）と、
     * 自分の宣言の指紋が旧キャッシュと違うときだけ加える（変わった jar に触れていたファイルは、これとは別に
     * {@link #inheritsChangedLibrary(SourceFile, FileAnalysis)} でも見る）。
     * このファイルの旧キャッシュと解析結果だけで決まり、ほかのファイルをどの順に解析し直したか
     * （「変わった型」がその時点で何を含むか）にも、どの理由で選ばれたかにも依らない
     */
    private boolean shouldCascade(SourceFile file, FileAnalysis fa) {
        return cascade == ReanalysisCascade.ALWAYS || jarDriven.contains(file.relativePath())
                || fa.cascadesWhenReanalysed
                || !oldDeclarations.getOrDefault(file.relativePath(), "").equals(BlockRows.declarationsDigestOf(fa));
    }

    /**
     * 変わった jar に触れていたファイル（{@link #libraryDriven}）の、宣言する型すべてを「変わった型」に加えるか。
     * 型解決に失敗しているか、名前のある型（無名クラス・ローカルクラス以外）のどれかが変わった jar の型を継承していれば加える
     */
    private boolean inheritsChangedLibrary(SourceFile file, FileAnalysis fa) {
        if (!libraryDriven.contains(file.relativePath())) {
            return false;
        }
        if (fa.resolutionFailed()) {
            return true;
        }
        for (TypeFact t : fa.types) {
            if (!isLocalOrAnonymous(t.typeFqn()) && stale.inheritsChangedLibrary(t)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void accept(SourceFile file, FileAnalysis fa) throws IOException {
        parsedThisRun.add(file.relativePath());
        fa.hash = hashAfterParse(file);
        // ブロックの行はメモリ上で組み終えてから書くので、組む途中で例外が出ても書きかけは残らない
        // （例外は呼び出し元がこのファイルの失敗として数える）。書けたら直後に数え、Z 行の数と揃える
        for (String line : BlockRows.of(fa)) {
            CacheUpdater.writeLine(cacheOut, line);
        }
        lastWritten = file.relativePath();
        result.parsed++;
        result.unresolved += fa.unresolvedCount();
        result.countErrors(file.relativePath(), fa.errors, fa.syntaxErrors);
        if (fa.syntaxErrors > 0) {
            // 本体を読めていないので、このファイルの呼び出しは出力に出ない。黙って落とさない
            Warnings.warn(Warnings.Topic.BUILD,
                    Messages.format("analysis.syntaxError", file.relativePath(), fa.syntaxErrors));
        }
        countReason();
        if (stale != null) {
            // 今回の親型の関係も部分型の索引に足す（親型の連鎖）。パッケージは今のソースのもの
            for (TypeFact t : fa.types) {
                stale.register(t);
                stale.packageNow(t.pkg());
            }
        }
        boolean all = stale != null && (shouldCascade(file, fa) || inheritsChangedLibrary(file, fa));
        if (stale != null && !all && libraryDriven.contains(file.relativePath())) {
            // 変わった jar の型を継承しているのは無名クラス・ローカルクラスだけ（か、どれも継承していない）
            for (TypeFact t : fa.types) {
                if (stale.inheritsChangedLibrary(t)) {
                    stale.add(t.typeFqn(), t.pkg());
                }
            }
        }
        if (all) {
            for (TypeFact t : fa.types) {
                if (cascade == ReanalysisCascade.ALWAYS && countAs == ReanalysisReason.UNTOUCHED) {
                    // ファイル自身が変わった・増えた。新しい型かも見る（jar の追加で解析し直すファイルは
                    // 中身が変わっていないので、宣言する型も前回と同じ）
                    stale.addDeclared(t.typeFqn(), t.pkg());
                } else {
                    stale.add(t.typeFqn(), t.pkg());
                }
            }
        }
        progress.step(++done);
    }

    /**
     * F 行に書く内容ハッシュ。解析の前（パス1 で求めたもの）と、JDT が読み終えた今とで中身が同じなら、そのハッシュ。
     * 違えば空文字（JDT が読んだのが前と後のどちらの中身か分からない。空のハッシュはどの中身とも一致しないので、
     * 次の実行で必ず解析し直す）。前のハッシュのまま書くと、解析のあいだに書き換えて元に戻したファイルが、
     * 書き換えた中身の事実のまま再利用され続ける（クラスの説明「実行中に書き換えられたソース」）
     */
    private String hashAfterParse(SourceFile file) {
        String before = hasher.apply(file);
        String now;
        try {
            now = FileHash.of(file.path());
        } catch (IOException e) {
            now = "";
        }
        if (!before.isEmpty() && before.equals(now)) {
            return before;
        }
        if (!before.isEmpty()) {
            changedDuringRun.add(file.relativePath());
        }
        return "";
    }

    /**
     * 解析に失敗したファイル（JDT のスタックが溢れた・受け手の失敗。経緯は docs/cache-unification-qa.md の Q62・Q69）。
     *
     * <p>事実は書けないが、そのファイルの型は JDT がソースパスから読むので、ほかのファイルの解決には効いている。
     * 以前は何も残さなかったので、そのファイルを書き換えても・消しても、その型を使うファイルを解析し直さなかった。
     * <ul>
     *   <li>印のブロック（F 行と空の I 行だけ。内容ハッシュは空で、次の実行でも必ず解析し直す）を書く。消したときに、旧キャッシュに
     *       ファイルがあったことが分かる（パス1 は型を宣言しないブロックの置き場所のパッケージを中身の分からない
     *       パッケージにする。{@link CacheUpdater#finishOldBlock}）。ブロックを書いたあとの受け手の失敗なら書かない</li>
     *   <li>置き場所のパッケージを中身の分からないパッケージにする（{@link StaleTypes#addOpaque}）。宣言する型は
     *       分からないので、変わった jar のパッケージと同じ決まりで、そのパッケージの型を使うファイルを解析し直す。
     *       失敗が続くあいだは実行のたびに解析し直す（安全側の費用）</li>
     * </ul>
     */
    @Override
    public void failed(SourceFile file, Exception error) {
        result.failed++;
        countReason();
        Warnings.warn(Warnings.Topic.INCOMPLETE,
                Messages.format("analysis.fileFailed", file.relativePath(), error.getMessage()));
        String rel = file.relativePath();
        parsedThisRun.add(rel);
        if (!rel.equals(lastWritten)) {
            try {
                for (String line : BlockRows.failedMarker(rel, file.size())) {
                    CacheUpdater.writeLine(cacheOut, line);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);   // 書けなければ実行ごと失敗させる（解析の呼び出し元が戻す）
            }
            failedBlocks++;
        }
        if (stale != null && !CacheUpdater.declaresNoType(rel)) {
            stale.addOpaque(packageOfFile.apply(file));
        }
        progress.step(++done);
    }

    private void countReason() {
        if (countAs == ReanalysisReason.BY_SOURCE) {
            result.dependents++;
        } else if (countAs == ReanalysisReason.BY_LIBRARY) {
            result.libraryDependents++;
        }
    }

    /** 再利用したぶんを進捗に足す */
    void skipped(long count) {
        done += count;
        progress.step(done);
    }
}
