// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.cache;

/**
 * 型解決に失敗した箇所（X 行）。同じ種別・同じ名前・同じ「説明できたか」の箇所は 1 行にまとめ、最初の行と箇所の数を持つ。
 *
 * <p><b>記録のための行</b>で、差分更新の判定には X 行の名前を使わない（判定に使うのは F 行の解決状態と I 行。
 * {@link FileAnalysis#resolutionState}）。足りない型の名前がソースに現れない失敗（jar のクラスのシグネチャが無いクラスを
 * 指す場合など）があるので、どの失敗も名前で絞ると取りこぼす。書き手は、箇所ごとに「足りない型の名前で説明できたか」
 * （{@link #named}）を決め、すべての箇所が説明できたファイルだけを I 行の名前で当てる
 * （{@code jche.analysis.FailureExplainer}・{@code jche.analysis.CacheUpdater} の「型解決に失敗していたファイル」）。
 * 呼び出し階層の出力（CSV）の材料にもしない。
 *
 * @param kind  どこで失敗したか（{@link #TYPE}・{@link #IMPORT}・{@link #CALL}・{@link #NAME}）
 * @param name  ソースに書いてあった名前（型の節・import・式の中の名前は書いたままの名前、呼び出しはメソッド名。
 *              コンストラクタは {@link MethodRef#CONSTRUCTOR}）
 * @param line  最初に現れた行
 * @param count 同じ種別・同じ名前の箇所の数
 * @param named 失敗を、足りない型の名前（失敗した単一型 import か完全修飾名）で説明できたか。X 行では
 *              {@link #NAMED} / {@link #UNKNOWN}
 */
public record ResolutionFailure(String kind, String name, int line, int count, boolean named) {

    /** X 行の最後の列: 足りない型の名前で説明できた */
    public static final String NAMED = "NAMED";
    /** X 行の最後の列: 説明できない（足りないのが何かを名前から言えない） */
    public static final String UNKNOWN = "UNKNOWN";

    /** 型の節（宣言の型・{@code new} の型・キャストの型・アノテーションの型など）の型が解決できなかった */
    public static final String TYPE = "TYPE";
    /** import 文が解決できなかった */
    public static final String IMPORT = "IMPORT";
    /** 呼び出し先（メソッド・コンストラクタ）が解決できなかった（理由が BINDING_FAILED の U 行と同じ箇所） */
    public static final String CALL = "CALL";
    /** 式の中の名前（変数・フィールド・修飾に書いた型やパッケージ）が解決できなかった */
    public static final String NAME = "NAME";

    public String toRow() {
        return CacheFormat.joinRow(String.valueOf(CacheFormat.ROW_RESOLUTION_FAILURE), kind, name,
                String.valueOf(line), String.valueOf(count), named ? NAMED : UNKNOWN);
    }

    /** 列が足りない・数でなければ null */
    public static ResolutionFailure fromRow(String[] cols) {
        if (cols.length < 6) {
            return null;
        }
        try {
            return new ResolutionFailure(cols[1], cols[2], Integer.parseInt(cols[3]), Integer.parseInt(cols[4]),
                    NAMED.equals(cols[5]));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
