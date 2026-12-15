// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.graph;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import jche.util.Log;
import jche.util.Messages;

/**
 * ライブラリ呼び出し規則の行ごとに「効いたか」を数え、解析の最後に知らせる。
 *
 * <p>ライブラリ呼び出し規則はただの文字列なので、型名やシグネチャを間違えても実行時は「当たらない」だけで
 * 何も言わない。同梱の表ですら、当たらない行があることに検査（{@code test/rules/run.sh}）を
 * 書くまで気づけなかった。利用者が足した表にはその検査が無いので、一度も当たらなかった行を
 * 実行のたびに知らせる（経緯は docs/library-call-rules-qa.md の Q16）。
 *
 * <p>同梱の表は「そのプロジェクトで使っていない機能の行」が当たらないのが普通
 * （{@code Timer} を使っていなければ {@code Timer} の行は当たらない）なので、効いた行数だけを
 * 数えて列挙はしない。列挙するのは利用者が足した行だけにする。
 *
 * <p>数え上げはグラフ全体の走査が終わってから読むこと。呼び戻しの規則は
 * {@link CallResolver#inDegrees()} が全エッジについて、入口の規則は methods.csv の出力が
 * 全メソッドについて問い合わせるので、その両方が済んで初めて「一度も当たらなかった」と言える。
 */
public final class RuleUsage {

    /**
     * 出所の表示: 同梱の表。
     *
     * <p>{@code static final} にしないのは、クラスを読み込んだ時点の言語で凍ってしまうため
     * （{@code message.language} を読むのはそれより後）。毎回引き直す。
     */
    static String bundledOrigin() {
        return Messages.get("graph.rules.origin.bundled");
    }

    /** ライブラリ呼び出し規則の1行と、その出所（ライブラリ呼び出し規則のファイル名・同梱） */
    public record Line(String text, String origin, boolean bundled) {
    }

    /** 行に対応づかない（{@link CallbackRules#parse} を単体で呼んだ場合） */
    static final int NO_ROW = -1;

    private final List<Line> lines;
    /** 呼び戻し先（または入口）まで決まった行 */
    private final boolean[] applied;
    /** 種類Aのみ: 呼び出し先には一致したが、渡した値の具象型が決まらず繋げなかった行 */
    private final boolean[] reached;
    /**
     * 種類Cの算出の行のみ: 行 → 組み立てた型を採用できなかったキー（「キー =&gt; 組み立てた型」。見つけた順）。
     * 行は他のキーで効いていることがあるので、行ごとの {@link #applied} では分からない。
     * 覚えるのは 1 行につき {@link #MAX_UNADOPTED} 件まで（キーが大量に外れる行で報告を埋めない）
     */
    private final Map<Integer, Set<String>> unadopted = new TreeMap<>();
    /** 上限を超えて、覚えなかったキーがある行 */
    private final Set<Integer> unadoptedOverflow = new HashSet<>();

    /** 採用できなかったキーを 1 行につき挙げる上限 */
    static final int MAX_UNADOPTED = 20;

    public RuleUsage(List<Line> lines) {
        this.lines = List.copyOf(lines);
        this.applied = new boolean[this.lines.size()];
        this.reached = new boolean[this.lines.size()];
    }

    /** 同梱の表だけを持つ（ライブラリ呼び出し規則の設定を読まない経路と、テスト用） */
    static RuleUsage ofBundled(List<String> texts) {
        List<Line> out = new ArrayList<>(texts.size());
        for (String text : texts) {
            out.add(new Line(text, bundledOrigin(), true));
        }
        return new RuleUsage(out);
    }

    /** 読み込んだ行（並びは読み込んだ順。添字がそのまま行の番号） */
    List<Line> lines() {
        return lines;
    }

    /** その行で呼び戻し先（または入口）が決まった */
    void markApplied(int row) {
        if (row >= 0 && row < applied.length) {
            applied[row] = true;
        }
    }

    /**
     * 算出の行にキーを当てて組み立てた型を、採用できなかった（解析対象に無い・その呼び出しの本体を持たない）。
     *
     * @param derived 「キー =&gt; 組み立てた型」。算出の行から組み立てた規則でなければ空文字で、何もしない
     */
    void markUnadopted(int row, String derived) {
        if (row < 0 || row >= applied.length || derived == null || derived.isEmpty()) {
            return;
        }
        Set<String> keys = unadopted.computeIfAbsent(row, k -> new LinkedHashSet<>());
        if (keys.contains(derived)) {
            return;
        }
        if (keys.size() >= MAX_UNADOPTED) {
            unadoptedOverflow.add(row);
        } else {
            keys.add(derived);
        }
    }

    /** その行の呼び出し先には一致した（繋がったかは問わない） */
    void markReached(int row) {
        if (row >= 0 && row < reached.length) {
            reached[row] = true;
        }
    }

    /**
     * ライブラリ呼び出し規則の利用状況を知らせる。CSV を書き終えたあとに 1 回だけ呼ぶ。
     *
     * <p>自前の表を書いていなければ何も出さない。同梱の表だけで動かしている利用者の
     * ログを増やさないため（同梱の表が当たらないのは異常ではない）。
     *
     * @param callbacks 呼び戻しの表（種類 A）
     * @param entries   入口の表（種類 B）
     * @param types     具象型の表（種類 C）
     */
    public static void report(RuleUsage callbacks, RuleUsage entries, RuleUsage types) {
        int userRows = callbacks.userRows() + entries.userRows() + types.userRows();
        if (userRows == 0) {
            return;
        }
        int appliedUser = callbacks.appliedUser() + entries.appliedUser() + types.appliedUser();
        int appliedBundled = callbacks.appliedBundled() + entries.appliedBundled()
                + types.appliedBundled();
        Log.info(Messages.format("graph.rules.usage", appliedUser, userRows,
                callbacks.appliedUser(), callbacks.userRows(),
                entries.appliedUser(), entries.userRows(),
                types.appliedUser(), types.userRows(), appliedBundled));

        List<Line> unusedCallbacks = callbacks.unusedUser();
        List<Line> unused = new ArrayList<>(unusedCallbacks);
        unused.addAll(entries.unusedUser());
        unused.addAll(types.unusedUser());
        if (!unused.isEmpty()) {
            Log.warn(Messages.format("graph.rules.unused", unused.size()));
            for (Line line : unused) {
                Log.info("    " + line.origin() + ": " + line.text());
            }
            if (!unusedCallbacks.isEmpty()) {
                // 呼び戻しの行でいちばん多い間違い。入口・具象型の行しか無いときは関係が無いので出さない
                Log.info("    " + Messages.get("graph.rules.declaringTypeHint"));
            }
        }

        // 「当たらなかった」と原因も対処も違うので分けて出す。種類ごとに意味が違うため文面も分ける
        reportNearMiss(callbacks.reachedButUnappliedUser(),
                Messages.get("graph.rules.nearMiss.callback"),
                Messages.get("graph.rules.nearMiss.callbackHint"));
        reportNearMiss(types.reachedButUnappliedUser(),
                Messages.get("graph.rules.nearMiss.type"),
                Messages.get("graph.rules.nearMiss.typeHint"));
        types.reportUnadopted();
    }

    /** 算出の行で、組み立てた型を採用できなかったキーを挙げる。無ければ何も出さない */
    private void reportUnadopted() {
        int count = 0;
        for (Map.Entry<Integer, Set<String>> e : unadopted.entrySet()) {
            if (!lines.get(e.getKey()).bundled()) {
                count += e.getValue().size();
            }
        }
        if (count == 0) {
            return;
        }
        Log.info(Messages.format("graph.rules.unadopted", count));
        for (Map.Entry<Integer, Set<String>> e : unadopted.entrySet()) {
            Line line = lines.get(e.getKey());
            if (line.bundled()) {
                continue;
            }
            Log.info("    " + line.origin() + ": " + line.text());
            for (String derived : e.getValue()) {
                Log.info("        " + derived);
            }
            if (unadoptedOverflow.contains(e.getKey())) {
                Log.info("        " + Messages.format("graph.rules.unadopted.more", MAX_UNADOPTED));
            }
        }
        Log.info("    " + Messages.get("graph.rules.unadoptedHint"));
    }

    /** 「当たったが効かせられなかった」行を挙げる。無ければ何も出さない */
    private static void reportNearMiss(List<Line> lines, String what, String hint) {
        if (lines.isEmpty()) {
            return;
        }
        Log.info(Messages.format("graph.rules.nearMiss", what, lines.size()));
        for (Line line : lines) {
            Log.info("    " + line.origin() + ": " + line.text());
        }
        Log.info("    " + hint);
    }

    /** 利用者が足した行数 */
    private int userRows() {
        int n = 0;
        for (Line line : lines) {
            if (!line.bundled()) {
                n++;
            }
        }
        return n;
    }

    /** 効いた行数（利用者が足した分） */
    private int appliedUser() {
        return appliedCount(false);
    }

    /** 効いた行数（同梱の分） */
    private int appliedBundled() {
        return appliedCount(true);
    }

    private int appliedCount(boolean bundled) {
        int n = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).bundled() == bundled && applied[i]) {
                n++;
            }
        }
        return n;
    }

    /** 利用者が足した行のうち、呼び出し先にも一致しなかったもの（綴り違いが疑われる） */
    private List<Line> unusedUser() {
        List<Line> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).bundled() && !applied[i] && !reached[i]) {
                out.add(lines.get(i));
            }
        }
        return out;
    }

    /** 利用者が足した行のうち、呼び出し先には一致したが繋げなかったもの */
    private List<Line> reachedButUnappliedUser() {
        List<Line> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).bundled() && !applied[i] && reached[i]) {
                out.add(lines.get(i));
            }
        }
        return out;
    }
}
