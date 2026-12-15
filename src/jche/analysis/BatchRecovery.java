// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import jche.util.Log;
import jche.util.Messages;

/**
 * 一括パースの<b>立て直し</b>: JDT が途中で止まったバッチを、どう組み直して解析し直すかを決める手続き。
 *
 * <p>JDT を呼ぶ・添えるファイルを足す・1 つだけで解析する、といった操作は {@link Engine} として受け取り、ここは
 * 「止まった 1 回ごとに何をするか」と「どのバッチを作業の列に積むか」だけを持つ。JDT も AST も知らないので、
 * 止まり方を決めた偽の {@link Engine} で単体で確かめられる（{@code test/unit} の {@code BatchRecoveryCheck}）。
 * 以前は {@link CallEdgeExtractor} の中で JDT の呼び出しと同じクラスにあり、確かめるには JDT が実際に止まる題材
 * （依存 jar に無いクラス・数千段の式）を {@code test/incremental} で解析するしかなかった。
 *
 * <h2>状態</h2>
 * <ul>
 *   <li><b>作業の列</b>（{@code work}）: これから解析するバッチ。元の並びで、前のものから取り出す</li>
 *   <li><b>脇に置いたファイル</b>（{@code aside}）: 列が空になったあと、1 つずつ解析する（{@link Engine#alone}）</li>
 * </ul>
 * バッチを 1 つ取り出して解析し（{@link Engine#parse}）、全部受け取れたら次へ。受け取れないファイルが残ったら
 * （＝止まったら）、下の段のどれか 1 つをして、解析し直すバッチを列に積む。
 *
 * <h2>止まった 1 回ごとにすること（{@link Step}。上から順に試す）</h2>
 * <ol>
 *   <li><b>関わるファイルを添える</b>（{@link Step#ADD_RELATED}。スタックの溢れのときは除く）。止まったファイル
 *       （受け取れなかった最初のファイルと、その同じ名前の組。{@link SameUnitFiles}）に関わるファイルのうち、
 *       まだ JDT に渡していないものがあれば、それを以後ずっと添えて解析し直す（{@link Engine#addRelated}）。
 *       例外の無い打ち切りは、ソースパスから読んだ型の中の、依存 jar に無いクラスで起き、その型を同じバッチに
 *       入れれば起きない。その型はたいてい止まったファイルと同じパッケージか、名前を書いた型なので、添えれば
 *       全件解析で同じバッチにいたときと同じ事実になる。添えたものはバッチの残りにも添えるので、同じ原因で
 *       多くのファイルが止まっても、止まるのは 1 回で済む。スタックの溢れはファイルの深さで起き、添えても
 *       直らないので、この段を飛ばす</li>
 *   <li><b>最初の組だけで試し、止まらなければ半分に分ける</b>（{@link Step#SPLIT_IN_HALVES}。まだ 1 つも受け取って
 *       いず、組が 2 つ以上あるとき）。JDT は本体を解決する前に、バッチの全ファイルの構文解析・型の束縛・親型の
 *       つなぎを済ませる（深く入れ子にした型の宣言はそこで溢れる）ので、1 つも受け取っていなければ、どのファイルで
 *       止まったかは分からない。ふつうは最初のファイルの本体の解決で止まっている（深い式・打ち切り）ので、最初の
 *       組だけを 1 回の解析で試す（{@link Engine#stopsAlone}。事実は集めない）。それでも止まれば、その組が原因なので
 *       次の段に進む（残りは元のまま 1 つのバッチで続く）。止まらなければ原因はバッチの後ろにあるので、
 *       前後の半分に分けて（同じ名前の組は分けない）それぞれ解析し直す。最初のファイルを確かめずに外すと、原因が
 *       バッチの後ろにあるとき、前から 1 つずつ関係の無いファイルを外しながらバッチ全体を何十回も解析し直し、
 *       関係の無いファイルの名前を挙げることになる。半分に分ければ log2(件数) 段で原因のファイルに行き着き、
 *       原因でないファイルはまとめて解析される。はじめから半分に分けないのは、分けるとバッチの大きさ（全件解析と
 *       差分更新とで違う）で JDT の呼び出しの組み方が変わり、呼び出しの組み方に依ることが分かっている事実
 *       （見つからないクラスのエラーが最初に出会ったファイルにだけ付く。経緯は docs/cache-unification-qa.md の
 *       「打ち切ったファイルの失敗の理由」の Q の残るもの）が、ふつうの形（最初のファイルが原因）でまで
 *       全件解析と差分更新とで食い違うため</li>
 *   <li><b>添えるファイルが止めていないかを確かめる</b>（{@link Step#DROP_BROKEN_CONTEXT}。1 つも受け取らないうちに
 *       例外で止まり、最初の組だけでも止まったとき。{@link Engine#dropBrokenContext}）。添えるファイルだけを JDT に
 *       渡してみて、それだけでも例外で止まれば、原因のファイルを見つけて、この実行の残りでは添えない。添えない
 *       ファイルが増えたら、同じバッチをそのまま解析し直す。型の宣言を数千段つないだファイルは、添えるだけで
 *       バッチの全ファイルを止める（JDT は最初のファイルを返す前に全ユニットの親型をつなぐ）。確かめるのは
 *       止まったときだけなので、ふつうは費用がかからない</li>
 *   <li><b>止まったファイルを脇に置く</b>（{@link Step#SET_ASIDE}。上のどれもしなかったとき: 1 つでも受け取ったあと、
 *       組が 1 つだけ、または最初の組だけでも止まった）。JDT は準備を済ませて渡した順に解決しているので、
 *       受け取れなかった最初のファイルで止まっている。その組を脇に置き、最後に 1 つずつ解析する
 *       （{@link Engine#alone}。それでも受け取れなければ失敗として数えるのは {@link Engine} の側）</li>
 * </ol>
 * 関わるファイルを添えたとき・脇に置いたときは、止まる前に受け取ったファイル（事実はまだ集めていない）を、
 * 止まったファイルからあとに同じ名前の組のもう片方がいるものを除いて、それだけで 1 つのバッチとして解析し直し、
 * 止まったファイルからあとは別のバッチにする（{@link #splitAt}）。一度 JDT が最後まで解決できたファイルの並びなので、
 * ふつうはそのまま通る。止まったところで分けずに全部をまとめ直すと、止まるファイルがいくつもあるバッチでは、
 * 前のほうのファイルを止まるたびに解析し直すことになる（止まる数 × バッチの大きさ）。分けておけば、どのファイルも
 * 解析し直すのは高々数回で済む。
 *
 * <h2>終わること</h2>
 * 添えるたびに添えるファイルが増え（ソースのファイルの数で頭打ち）、添えないファイルを増やしたときも同じく頭打ちが
 * ある。それ以外のときは、列に積むバッチが元より小さい（分けた・脇に置いた）。
 *
 * <h2>守っていること（単体の検査が見る）</h2>
 * <ul>
 *   <li>どのファイルも、受け取られる（{@link Engine#parse} が全部受け取ったバッチに入る）か、脇に置かれて 1 つだけで
 *       解析されるかの<b>どちらか一方に、ちょうど 1 回</b>なる。黙って消えるファイルも、2 回渡るファイルも無い</li>
 *   <li>同じ名前の組は、同じバッチに入れたまま動かす（半分に分けるとき・止まったところで分けるとき・脇に置くとき）</li>
 *   <li>バッチの中の並びは、元の並びのまま</li>
 * </ul>
 *
 * @param <F> ファイル（本体では {@link CallEdgeExtractor.SourceFile}）
 */
final class BatchRecovery<F> {

    /** 立て直しが使う操作。本体では JDT を呼ぶ（{@link CallEdgeExtractor} の {@code Batch}） */
    interface Engine<F> {
        /**
         * {@code todo} を 1 回で解析する。全部受け取れたら、事実を集めて渡すところまで済ませる。
         * 途中で止まったら事実は集めない（受け取った分も解析し直す）
         */
        Attempt<F> parse(List<F> todo) throws IOException;

        /** コンパイル単位の名前（同じ名前のファイルが組。{@link SameUnitFiles}） */
        String unitNameOf(F file);

        /** ログに書く名前（相対パス） */
        String nameOf(F file);

        /**
         * 止まったファイルの組（{@code unit}）に関わるファイルを、以後の解析に添えるものに足す。
         *
         * @return 今回 JDT に渡していなかったもの（{@code todo} に無いもの）が 1 つでも増えたか
         *         （添えて解析し直すと結果が変わりうる）
         */
        boolean addRelated(List<F> unit, List<F> todo);

        /** {@code unit} だけを解析して、また止まるか（事実は集めない） */
        boolean stopsAlone(List<F> unit) throws IOException;

        /**
         * 添えるファイルが JDT を止めていないかを確かめ、止めているものをこの実行の残りでは添えないことにする。
         *
         * @return 添えないファイルを増やしたか（増やしたなら同じバッチを解析し直す）
         */
        boolean dropBrokenContext(List<F> unit) throws IOException;

        /** 脇に置いたファイルを 1 つだけで解析する（受け取れなければ失敗として数える） */
        void alone(F file) throws IOException;
    }

    /**
     * 1 回の解析の結果。
     *
     * @param finished 受け取ったファイル（受け取った順）
     * @param pending  受け取れなかったファイル（渡した順）。空なら全部受け取れた（事実も渡し終えた）
     * @param stop     JDT が投げた例外。例外なしに戻ったなら null（止まったかどうかは {@code pending} で見る）
     */
    record Attempt<F>(List<F> finished, List<F> pending, Throwable stop) {
    }

    /** 止まった 1 回ごとにすること（クラスの説明の 1〜4） */
    enum Step { ADD_RELATED, SPLIT_IN_HALVES, DROP_BROKEN_CONTEXT, SET_ASIDE }

    private final Engine<F> engine;
    /** これから解析するバッチ（前のものから） */
    private final Deque<List<F>> work = new ArrayDeque<>();
    /** 脇に置いたファイル（置いた順。最後に 1 つずつ解析する） */
    private final Set<F> aside = new LinkedHashSet<>();

    BatchRecovery(Engine<F> engine) {
        this.engine = engine;
    }

    /** {@code files} をまとめて解析し、止まったら立て直す（クラスの説明） */
    void run(List<F> files) throws IOException {
        work.add(files);
        while (!work.isEmpty()) {
            List<F> todo = work.poll();
            Attempt<F> attempt = engine.parse(todo);
            if (attempt.pending().isEmpty()) {
                continue;   // 事実を集めて渡し終えた
            }
            recover(todo, attempt);
        }
        for (F f : aside) {
            engine.alone(f);
        }
    }

    /** 止まった 1 回の立て直し。解析し直すバッチを {@link #work} に積む */
    private Step recover(List<F> todo, Attempt<F> attempt) throws IOException {
        List<F> finished = attempt.finished();
        Throwable stop = attempt.stop();
        List<F> unit = firstUnit(attempt.pending());
        String at = engine.nameOf(unit.get(0));
        // 1 つも受け取らないうちに止まり、組が 2 つ以上あれば、どのファイルで止まったかは分からない
        List<List<F>> halves = finished.isEmpty() ? halves(todo, engine::unitNameOf) : List.of(todo);
        boolean unknown = halves.size() == 2;
        logStop(stop, at, unknown, todo.size());

        // 1. 関わるファイルを添える
        if (!(stop instanceof StackOverflowError) && engine.addRelated(unit, todo)) {
            Log.info(Messages.format("analysis.batchRetry", todo.size(), at));
            splitAt(todo, attempt, List.of(), at);
            return Step.ADD_RELATED;
        }
        // 2. どのファイルで止まったか分からなければ、最初の組だけで試し、止まらなければ半分に分ける
        if (unknown && !engine.stopsAlone(unit)) {
            Log.info(Messages.format("analysis.batchSplit", todo.size()));
            work.push(halves.get(1));
            work.push(halves.get(0));
            return Step.SPLIT_IN_HALVES;
        }
        // 3. 1 つも受け取らないうちに止まり、最初の組だけでも止まるなら、添えるファイルが止めていないかを確かめる
        if (finished.isEmpty() && stop != null && engine.dropBrokenContext(unit)) {
            work.push(todo);
            return Step.DROP_BROKEN_CONTEXT;
        }
        // 4. 止まったファイル（の組）を脇に置き、最後に 1 つだけで解析する
        aside.addAll(unit);
        Log.info(Messages.format("analysis.batchSetAside", at, todo.size() - unit.size()));
        splitAt(todo, attempt, unit, at);
        return Step.SET_ASIDE;
    }

    /**
     * 止まったことをログに書く。どのファイルで止まったか分からない（1 つも受け取らないうちに止まり、組が 2 つ以上
     * ある）なら、関係の無いファイルを原因のように挙げないよう、名前を挙げない
     */
    private static void logStop(Throwable stop, String at, boolean unknown, int size) {
        if (stop instanceof StackOverflowError) {
            Log.info(unknown ? Messages.format("analysis.batchTooDeepEarly", size)
                    : Messages.format("analysis.batchTooDeep", at));
        } else if (stop != null) {
            Log.info(unknown ? Messages.format("analysis.batchFailedEarly", size, stop)
                    : Messages.format("analysis.batchFailed", at, stop));
        } else {
            Log.info(unknown ? Messages.format("analysis.batchStoppedEarly", size)
                    : Messages.format("analysis.batchStopped", at));
        }
    }

    /**
     * 止まる前に受け取ったファイル（事実はまだ集めていない）を 1 つのバッチに、止まったファイルからあと
     * （{@code setAside} を除く）をもう 1 つのバッチにして、作業の列に積む（前のものから解析する）。
     * 同じ名前の組は分けない（受け取ったファイルでも、組のもう片方がまだなら、あとのバッチに入れる）。
     * 受け取ったファイルが無ければ、残り全部を 1 つのバッチにする
     */
    private void splitAt(List<F> todo, Attempt<F> attempt, List<F> setAside, String at) {
        Set<String> pendingUnits = new HashSet<>();
        for (F f : attempt.pending()) {
            pendingUnits.add(engine.unitNameOf(f));
        }
        Set<F> before = new LinkedHashSet<>();
        for (F f : attempt.finished()) {
            if (!pendingUnits.contains(engine.unitNameOf(f))) {
                before.add(f);
            }
        }
        List<F> after = new ArrayList<>();
        for (F f : todo) {
            if (!before.contains(f) && !setAside.contains(f)) {
                after.add(f);
            }
        }
        if (!after.isEmpty()) {
            work.push(after);
        }
        if (!before.isEmpty()) {
            Log.info(Messages.format("analysis.batchRedoFinished", before.size(), at));
            work.push(new ArrayList<>(before));
        }
    }

    /** 受け取れなかった最初のファイルと、それと同じコンパイル単位の名前のファイル（組。pending の並び） */
    private List<F> firstUnit(List<F> pending) {
        String name = engine.unitNameOf(pending.get(0));
        List<F> unit = new ArrayList<>();
        for (F f : pending) {
            if (engine.unitNameOf(f).equals(name)) {
                unit.add(f);
            }
        }
        return unit;
    }

    /**
     * バッチを前後の半分に分ける（元の並びのまま。同じ名前の組は分けない）。組が 1 つしか無ければ分けられないので、
     * 元のバッチ 1 つだけを返す
     */
    static <F> List<List<F>> halves(List<F> files, Function<F, String> unitNameOf) {
        Map<String, Integer> group = new LinkedHashMap<>();
        for (F f : files) {
            group.putIfAbsent(unitNameOf.apply(f), group.size());
        }
        if (group.size() < 2) {
            return List.of(files);
        }
        int mid = group.size() / 2;
        List<F> front = new ArrayList<>();
        List<F> back = new ArrayList<>();
        for (F f : files) {
            (group.get(unitNameOf.apply(f)) < mid ? front : back).add(f);
        }
        return List.of(front, back);
    }
}
