// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.cache;

/**
 * 修飾子をカンマ区切りの語にしたもの（D行・V行・C行で共通の語彙）。
 *
 * 基本の語: public / protected / private / static / final / abstract / default
 * （JDTの修飾子ビットからの変換は jche.analysis.BindingNames#modifiersOf）。
 * 書き手が状況に応じて足す語:
 * <ul>
 *   <li>implicit … ソースに無い暗黙のコンストラクタを合成した（D行）</li>
 *   <li>delegating … コンストラクタ本体の先頭が this(...) 委譲（D行）</li>
 *   <li>finalclass … 宣言クラスが final（C行の calleeMods）</li>
 *   <li>super … super.m() 形式の呼び出し（C行の calleeMods）</li>
 *   <li>viainterface … 呼び出しを修飾する型（JLS 13.1）がインターフェース（C行の calleeMods。javac が
 *       invokeinterface にする呼び出し。{@code java.lang.Object} が宣言したメソッドは、修飾する型が Object なので付かない）</li>
 *   <li>methodref … 呼び出し式ではなくメソッド参照（{@code obj::m} / {@code Type::m} / {@code super::m} /
 *       {@code Type::new}）から張った辺（C行の calleeMods。クラスファイルでは invokedynamic）</li>
 *   <li>ctorinvocation … コンストラクタ本体の先頭の {@code this(...)} / {@code super(...)}（JLS 8.8.7.1。書いていない
 *       暗黙の {@code super()} も）。{@code new} と違い、同じオブジェクトの別のコンストラクタを呼ぶ（C行の calleeMods）</li>
 * </ul>
 */
public final class ModifierTokens {

    public static final String IMPLICIT = "implicit";
    public static final String DELEGATING = "delegating";
    public static final String FINAL_CLASS = "finalclass";
    public static final String SUPER = "super";
    public static final String LAMBDA = "lambda";
    public static final String VIA_INTERFACE = "viainterface";
    public static final String METHOD_REF = "methodref";
    public static final String CTOR_INVOCATION = "ctorinvocation";
    /**
     * C 行のディスクリプタが、呼び出し先の宣言のものではなく呼び出し箇所ごとのもの（シグネチャ多相のメソッド
     * {@code MethodHandle#invokeExact} など。JLS 15.12.3、JVMS 2.9.3）。読み手は呼び出し先ごとではなく辺ごとに持つ
     */
    public static final String SITE_DESCRIPTOR = "sitedescriptor";

    private ModifierTokens() {
    }

    /** 語を1つ足す */
    public static String with(String mods, String token) {
        return (mods == null || mods.isEmpty()) ? token : mods + "," + token;
    }

    /**
     * その語が含まれるか。
     *
     * カンマ区切りの語をその場で走査する。以前は {@code "," + mods + ","} と
     * {@code "," + token + ","} の2つの文字列を毎回作ってから探していたが、
     * この判定は行を読むたびに何度も通るため、作った文字列がそのままゴミになっていた
     */
    public static boolean has(String mods, String token) {
        if (mods == null || mods.isEmpty() || token == null || token.isEmpty()) {
            return false;
        }
        int length = token.length();
        int from = 0;
        while (from <= mods.length() - length) {
            int at = mods.indexOf(token, from);
            if (at < 0) {
                return false;
            }
            boolean headOk = (at == 0) || mods.charAt(at - 1) == ',';
            int end = at + length;
            boolean tailOk = (end == mods.length()) || mods.charAt(end) == ',';
            if (headOk && tailOk) {
                return true;
            }
            from = at + 1;
        }
        return false;
    }
}
