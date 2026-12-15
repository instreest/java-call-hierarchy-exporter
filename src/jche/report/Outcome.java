// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.report;

import jche.graph.Resolution;

/**
 * 1 本の辺の解決結果を、読み手に何と言うかの結論。
 *
 * <p>同じ結論を 3 か所が別の言い方で出す: call-hierarchy.csv の resolved-by 列
 * （{@link StreamingTreeWalker}）、同じ行の注記、methods.csv の unresolvedCause（{@link InventoryReport}）。
 * 以前は 3 か所がそれぞれ if の連鎖で判定していて、「判定の順をそろえる」ことをコメントで頼んでいた。
 * 判定はここの {@link #of} だけにし、3 か所は結論ごとの言い方だけを持つ（結論を足すと、言い方を足していない
 * {@code switch} がコンパイルで落ちる）。
 *
 * <p>判定の順に意味がある。{@link #LAMBDA_RESOLVED} を {@link #LAMBDA_UNDETERMINED} より先に見るのは、
 * 「どのラムダが渡ってきたかまで分かった」と「ラムダが実装しているが未特定」が逆の結論だから。
 * {@link #LAMBDA_UNDETERMINED} を {@link #NO_IMPL} より先に見るのは、ラムダが実装しているメソッドは
 * ソース上に実装クラスが無くても「実装が無い」のではないから。
 */
enum Outcome {
    /** 1 件に絞れなかったが、候補の数が expand.max.candidates 以下なので候補ごとに先へ降りる */
    CANDIDATES,
    /** 1 件に絞れず、候補の数が expand.max.candidates を超えたので先へ降りない */
    UNEXPANDED_CANDIDATES,
    /** どのラムダ／メソッド参照が渡ってきたかまで分かった */
    LAMBDA_RESOLVED,
    /** ラムダ／メソッド参照が同じメソッドを実装していて、どれが動くかは未特定（ソース上の実装が 1 件でも） */
    LAMBDA_UNDETERMINED,
    /** 実装がコンパイル時のアノテーション処理で生成される型。その先へは降りられない */
    GENERATED_IMPL,
    /** 本体を持つ実装がソース上に無い。その先へは降りられない */
    NO_IMPL,
    /** 1 件に確定した */
    RESOLVED;

    /**
     * @param functionalImpl    宣言された呼び出し先を、ラムダ／メソッド参照が実装しているか
     *                          （{@link jche.graph.CallGraph#hasFunctionalImpl}）
     * @param withinExpandLimit 候補の数が expand.max.candidates 以下か（候補が複数のときだけ見る）
     */
    static Outcome of(Resolution res, boolean functionalImpl, boolean withinExpandLimit) {
        if (res.isMultiple()) {
            return withinExpandLimit ? CANDIDATES : UNEXPANDED_CANDIDATES;
        }
        if (res.kind() == Resolution.Kind.DATAFLOW_LAMBDA) {
            return LAMBDA_RESOLVED;
        }
        if (functionalImpl) {
            return LAMBDA_UNDETERMINED;
        }
        if (res.isGeneratedImpl()) {
            return GENERATED_IMPL;
        }
        if (res.kind() == Resolution.Kind.NO_IMPL) {
            return NO_IMPL;
        }
        return RESOLVED;
    }

    /** 候補が複数のままか */
    boolean isMultiple() {
        return this == CANDIDATES || this == UNEXPANDED_CANDIDATES;
    }

    /** methods.csv で「具象クラスを 1 つに絞れなかった呼び出し」に数えるか */
    boolean isUnresolved() {
        return this != RESOLVED && this != LAMBDA_RESOLVED;
    }
}
