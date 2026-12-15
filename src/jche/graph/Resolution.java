// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.graph;

/**
 * 1本のエッジの解決結果。呼び出し先の候補（メソッドID）と、どの段で・何を根拠に決めたか。
 *
 * <p>根拠は {@link Kind}（列挙）で持つ。段どうしの判定（「CHA のままか」「DI で絞ったか」）は種類の比較で行い、
 * 文字列（{@link #label()}）は出力に書くときにだけ作る。以前は文字列の定数を {@code equals} / {@code startsWith} で
 * 比べていて、種類を足したときに比べている場所を直し忘れても何も言わなかった
 * （docs/resolution-kind-qa.md）。
 *
 * @param targets 呼び出し先の候補。1件なら確定、複数ならCHA等で絞れなかった候補集合
 * @param kind    解決の根拠
 * @param detail  種類に添える語（{@link Kind#hasDetail()} の種類だけ。ほかは null）
 */
public record Resolution(int[] targets, Kind kind, String detail) {

    /**
     * 解決の根拠。並びは {@link CallResolver} の段の順。
     *
     * <p>出力の綴り（call-hierarchy.csv の resolved-by 列の後半）は {@link #label(String)} が作る。添える語の無い種類は
     * 列挙子の名前そのまま。綴りを変えると出力が変わるので、列挙子の名前は変えない。
     */
    public enum Kind {
        // --- リフレクション（段の前に見る） ---
        /** リフレクションで指定されたメソッド・コンストラクタに解決した */
        REFLECTION,
        /** Class.forName によるクラス初期化（static 初期化子へ繋ぐ） */
        REFLECTION_INIT,
        /** import からの推定（未検証の外部ライブラリ呼び出し） */
        EXTERNAL_GUESS,
        // --- 段0: 候補が呼び出し先の 1 件に決まる（{@link BindKind#resolutionOf}） ---
        /** 仮想呼び出しでない（JLS 15.12.3 の static / nonvirtual / super とコンストラクタ）。"STATIC_BOUND:理由" の形 */
        STATIC_BOUND(true),
        /**
         * 仮想呼び出しだが上書きできない（final メソッド・final クラスのメソッド）。"NOT_OVERRIDABLE:理由" の形。
         * JLS 15.12.3 の呼び出し方式は virtual なので STATIC_BOUND とは呼ばない
         */
        NOT_OVERRIDABLE(true),
        // --- 段1: オーバーライド候補が1つに定まる ---
        NO_OVERRIDE,
        SINGLE_IMPL,
        /** 本体を持つ候補が皆無（ソース外の実装等）。宣言のまま扱う */
        NO_IMPL,
        /**
         * 本体を持つ候補が皆無で、かつ実装がコンパイル時のアノテーション処理で生成される型
         * （"GENERATED_IMPL:フレームワーク名" の形。{@link jche.framework.GeneratedImpl}）。
         * NO_IMPL の特殊形で、「実装を書き忘れている」のではないことを読み手に示す
         */
        GENERATED_IMPL(true),
        // --- 段2: 同一メソッド内で new された型 ---
        LOCAL_NEW,
        LOCAL_NEW_MULTI,
        // --- 段3: 利用者が与えた条件 ---
        /**
         * 利用者がライブラリ呼び出し規則に書いた「この宣言型（またはこのメソッド）はこの具象型」で決めた
         * （{@link TypeRules}）。ツールの推測ではなく、人が与えた条件
         */
        CALL_RULE,
        /**
         * 拡張（{@link jche.extension.TypeCandidateProvider}）が返した候補。綴りは拡張の {@code label()} そのまま。
         * 拡張がツールのラベルと同じ綴り（{@code CHA} など）を名乗っても、種類はこれのまま（段の判定を騙せない）
         */
        PROVIDER(true),
        // --- 段4: データフロー（綴りは "DATAFLOW_" で始まる。何を材料に決めたかで分ける） ---
        DATAFLOW_NEW,
        DATAFLOW_FACTORY,
        DATAFLOW_PARAM,
        DATAFLOW_FIELD,
        /**
         * 経路で渡ってきた値の宣言の型（具象クラスの型で宣言したフィールド・引数）の部分型に候補を絞ったら
         * 1 つに定まった。具象型を追えたわけではなく、実行時の型の上限で絞った結果
         * （{@link CallResolver#resolveOnPath}。Issue #192）
         */
        DATAFLOW_DECLARED_TYPE,
        /**
         * レシーバが this の呼び出しを、経路上で分かっている「いまメソッドを実行しているオブジェクト」の実行時クラス
         * （経路の手前で {@code new} された型まで追えたもの）の実装に決めた。{@code new Sub().run()} が親の
         * {@code Base.run} を動かすとき、その中の {@code this.hook()} は {@code Sub} の実装になる
         * （{@link CallResolver#resolveOnPath(int, DataflowContext, String)}。docs/call-hierarchy-semantic-columns-qa.md）
         */
        DATAFLOW_THIS,
        /**
         * ラムダ式かメソッド参照が、その関数型インターフェースの実装として
         * この呼び出し箇所まで渡ってきたと特定できた
         */
        DATAFLOW_LAMBDA,
        /**
         * ソースの外（JDK 等）のメソッドが、渡された値を呼び戻す規則で繋いだ
         * （{@link CallbackRules}）。jar の中を読んだわけではない
         */
        CALLBACK,
        // --- 段5: DIコンテナ（Spring）のBean定義で絞る ---
        /** 候補のうちBean登録されている型が1つだけだった */
        SPRING_DI,
        /** &#64;Qualifier / &#64;Resource(name) で指定されたBean名で1つに定まった */
        SPRING_DI_QUALIFIER,
        // --- 段6: 候補が複数のまま（低確度） ---
        CHA;

        private final boolean hasDetail;

        Kind() {
            this(false);
        }

        Kind(boolean hasDetail) {
            this.hasDetail = hasDetail;
        }

        /** 綴りに添える語（理由・フレームワーク名・拡張のラベル）を持つ種類か */
        public boolean hasDetail() {
            return hasDetail;
        }

        /** データフロー（段4）で決めたか。綴りが "DATAFLOW_" で始まる種類 */
        public boolean isDataflow() {
            return this == DATAFLOW_NEW || this == DATAFLOW_FACTORY || this == DATAFLOW_PARAM
                    || this == DATAFLOW_FIELD || this == DATAFLOW_DECLARED_TYPE || this == DATAFLOW_THIS
                    || this == DATAFLOW_LAMBDA;
        }

        /** 段 5（DI）で絞ったか */
        public boolean isSpringDi() {
            return this == SPRING_DI || this == SPRING_DI_QUALIFIER;
        }

        /** リフレクションの引数から決めたか（クラスの初期化も含む） */
        public boolean isReflection() {
            return this == REFLECTION || this == REFLECTION_INIT;
        }

        /** 候補が呼び出し先の 1 件に決まっていて、ほかの本体へ振り分けられない（段0。宣言のままの NO_OVERRIDE は含まない） */
        public boolean isFixedByDeclaration() {
            return this == STATIC_BOUND || this == NOT_OVERRIDABLE;
        }

        /** 出力に書く綴り */
        public String label(String detail) {
            if (!hasDetail) {
                return name();
            }
            return (this == PROVIDER) ? detail : name() + ":" + detail;
        }
    }

    public Resolution {
        if (kind.hasDetail() != (detail != null)) {
            throw new IllegalArgumentException(kind + " / " + detail);
        }
    }

    public Resolution(int[] targets, Kind kind) {
        this(targets, kind, null);
    }

    public static Resolution single(int target, Kind kind) {
        return new Resolution(new int[] {target}, kind, null);
    }

    public static Resolution single(int target, Kind kind, String detail) {
        return new Resolution(new int[] {target}, kind, detail);
    }

    /** 出力に書く綴り（resolved-by 列の後半、サーバーの行の理由）。判定には使わない（{@link #kind()} を見る） */
    public String label() {
        return kind.label(detail);
    }

    /** 候補が複数のまま（1つに絞れなかった）か */
    public boolean isMultiple() {
        return targets.length > 1;
    }

    public boolean isDataflow() {
        return kind.isDataflow();
    }

    /** 実装がコンパイル時に生成される型への呼び出しか */
    public boolean isGeneratedImpl() {
        return kind == Kind.GENERATED_IMPL;
    }

    public boolean isReflection() {
        return kind.isReflection();
    }
}
