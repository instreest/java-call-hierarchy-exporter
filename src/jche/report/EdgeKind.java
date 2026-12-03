// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.report;

/**
 * call-hierarchy.csv の {@code edge-kind} 列の語彙。ソースに書いた呼び出し（{@code invoked-method} 列）から、
 * その行の実装（{@code implementation} 列）へ<b>どう届いたか</b>を表す。
 *
 * <p>{@link #DIRECT} の行だけが「書いた呼び出しそのものが実装に届く」行で、{@code descriptor} 列を JVM が実装を
 * 探すキー（JVMS 5.4.6 の選択）として読める。それ以外は、JVM の 1 回の呼び出しではなくツールが繋いだ辺で、
 * {@code invoked-method} と {@code implementation} は別のメソッド（名前もディスクリプタも対応しない）。
 * 確度（{@link ResolvedBy}）とは別の軸なので列を分けてある（docs/call-hierarchy-semantic-columns-qa.md）。
 */
final class EdgeKind {

    /** 書いた呼び出しそのものが実装に届く（{@code dao.find()} から {@code OrderDaoImpl.find}） */
    static final String DIRECT = "DIRECT";
    /** jar の中のメソッドが、渡した値を呼び戻す規則で繋いだ（{@code Thread.start} から {@code MyTask.run}） */
    static final String CALLBACK = "CALLBACK";
    /** リフレクションで指定したメソッド・コンストラクタに繋いだ（{@code Method.invoke} から対象のメソッド） */
    static final String REFLECTION = "REFLECTION";
    /** クラスの初期化に繋いだ（{@code Class.forName} から {@code <clinit>}） */
    static final String CLASS_INIT = "CLASS_INIT";
    /**
     * ラムダ式・メソッド参照に繋いだ。関数型インターフェースのメソッドの呼び出し（{@code r.run()}）から、渡ってきた
     * メソッド参照の先・ラムダの本体へ届いた行と、メソッド参照・ラムダを作った箇所から張った行
     */
    static final String LAMBDA = "LAMBDA";

    private EdgeKind() {
    }
}
