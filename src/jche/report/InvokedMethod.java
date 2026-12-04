// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.report;

import jche.graph.BindKind;
import jche.graph.CallGraph;
import jche.graph.MethodTable;

/**
 * call-hierarchy.csv の「ソースに書いた呼び出し」の 3 列（{@code invoked-method} / {@code descriptor} /
 * {@code invocation-mode}）を、辺（C 行）の事実から作る。
 *
 * <p>3 列はクラスファイルのメソッド参照（JVMS 4.4.2: 修飾する型・名前・ディスクリプタ）と呼び出し命令に当たる。
 * ただし {@code .class} を読んだ値ではなく、ソースから言語仕様のとおりに導いた値である（jar からの被参照の行だけは
 * {@code .class} の値そのもの。{@code jche.external.ExternalUsageScanner}）。
 * <ul>
 *   <li>{@code invoked-method} … {@code 修飾する型の単純名.メソッド名}。修飾する型は JLS 13.1 の qualifying type
 *       （C 行の qualifier。空なら呼び出し先を宣言した型）。private のメソッドとコンストラクタは宣言した型と同じ</li>
 *   <li>{@code descriptor} … 呼び出し先の宣言のメソッドディスクリプタ（JVMS 4.3.3）。実装（{@code implementation} 列）の
 *       宣言のディスクリプタとは、総称型のブリッジ・共変の戻り値で食い違うことがある。配列の clone() と
 *       シグネチャ多相のメソッド（呼び出し箇所ごと）は、クラスファイルのメソッド参照のとおり</li>
 *   <li>{@code invocation-mode} … 呼び出し命令。<b>Java 25 の javac が出す形</b>で書く（private メソッドは
 *       invokespecial ではなく invokevirtual / invokeinterface。JEP 181）</li>
 * </ul>
 * ラムダ式を作った箇所の辺は、書いた呼び出しが無い（invokedynamic だけ）ので {@code invoked-method} と
 * {@code descriptor} は空。import から型名を推定した辺は、書いてあった名前だけが分かる。
 */
final class InvokedMethod {

    static final String INVOKESTATIC = "invokestatic";
    static final String INVOKESPECIAL = "invokespecial";
    static final String INVOKEVIRTUAL = "invokevirtual";
    static final String INVOKEINTERFACE = "invokeinterface";
    static final String INVOKEDYNAMIC = "invokedynamic";

    private InvokedMethod() {
    }

    /** {@code invoked-method} 列。辺が無い（-1）・ラムダ式を作った箇所の辺なら空 */
    static String labelOf(CallGraph g, int edge) {
        if (edge < 0 || g.isLambdaCreation(edge)) {
            return "";
        }
        MethodTable mt = g.methods();
        int callee = g.calleeOf(edge);
        String qualifier = g.qualifierOf(edge);
        String type = (qualifier == null) ? mt.simpleTypeName(callee) : g.simpleTypeNameOf(qualifier);
        return type + "." + mt.displayMethodName(callee);
    }

    /** {@code descriptor} 列。分からなければ空 */
    static String descriptorOf(CallGraph g, int edge) {
        if (edge < 0 || g.isLambdaCreation(edge)) {
            return "";
        }
        return g.descriptorOf(edge);
    }

    /** {@code invocation-mode} 列。import から型名を推定した辺（呼び出し先の種類が分からない）は空 */
    static String modeOf(CallGraph g, int edge) {
        if (edge < 0) {
            return "";
        }
        if (g.isLambdaCreation(edge) || g.isMethodRef(edge)) {
            return INVOKEDYNAMIC;
        }
        char kind = g.bindKindOf(edge);
        if (kind == BindKind.GUESSED) {
            return "";
        }
        if (kind == BindKind.CONSTRUCTOR) {
            return INVOKESPECIAL;
        }
        // static は束縛の種類より先に見る（private static は種類が PRIVATE、super.staticMethod() は SUPER になる）
        if (g.isStaticCall(edge)) {
            return INVOKESTATIC;
        }
        if (kind == BindKind.SUPER) {
            return INVOKESPECIAL;
        }
        // private のインスタンスメソッドもここ（Java 11 以降の javac は invokespecial にしない）
        return g.viaInterface(edge) ? INVOKEINTERFACE : INVOKEVIRTUAL;
    }
}
