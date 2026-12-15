// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.report;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Path;

import jche.cache.MethodRef;
import jche.graph.MethodTable;

/**
 * 呼び出し階層のCSV（call-hierarchy.csv）を1行ずつ書き出す。
 *
 * ヘッダー:
 * <pre>
 *   caller,callee,resolved-by,depth,call-hierarchy...
 * </pre>
 * callee は「クラス名.メソッド名」。Excel のフィルタで呼び出し先を選びやすくする
 * ため、引数型は付けない（オーバーロードは同じ表記にまとまる）。
 * <ul>
 *   <li>呼び出し1件につき1行（起点自身は呼び出し元が無いため出力しない）</li>
 *   <li>caller は Eclipse の Java Stack Trace Console が認識する
 *       "at Class.method(File.java:行)" 形式。貼り付けるだけでソースへ飛べる。
 *       行番号は、呼び出し元が「このノードを呼んでいる行」＝呼び出し箇所</li>
 *   <li>resolved-by は解決方法（{@link ResolvedBy}）。この1本の辺（caller から callee）の
 *       性質なので callee の隣に置く。注記と違って必ず値が入るので、
 *       Excel のフィルタで確度・手法ごとに行を選べる</li>
 *   <li>depth は起点からの階層の深さ（起点が0、その呼び出し先が1）。
 *       call-hierarchy 列に並ぶノードのうち、先頭の起点を除いた数と必ず一致する。
 *       call-hierarchy と同じく「この行が木のどこにあるか」を表す列なので、並べる</li>
 *   <li>call-hierarchy は起点から現ノードまでを1ノード1列で展開する。見出しは先頭の
 *       1列（起点の列）にだけ付き、2ノード目以降の列には付かないため、ヘッダー行と
 *       データ行の列数は一致しない（意図した仕様）。起点は階層の先頭のノードとして
 *       扱う（見出しを別に立てない。経緯は docs/call-hierarchy-columns-qa.md の Q9）</li>
 *   <li>call-hierarchy より後ろに列を追加してはならない（行末マッチが壊れるため）。
 *       固定列を足すときは call-hierarchy の左に入れる（経緯は docs/call-hierarchy-columns-qa.md）</li>
 * </ul>
 * 型解決に失敗した呼び出し（{@link #writeUnresolvedRow}）と外部jarからの被参照
 * （{@link #writeExternalUsageRow}）も同じファイルに出すが、列の詰め方が異なる。
 */
public final class CallHierarchyCsvWriter implements AutoCloseable {

    /** 型解決に失敗した行の起点の列（call-hierarchy の先頭）。起点が無いことを示す固定マーカー */
    static final String UNRESOLVED_ROOT = "(unresolved)";

    private final BufferedWriter writer;
    private final StringBuilder buf = new StringBuilder(512);

    public CallHierarchyCsvWriter(Path outputCsv, Charset encoding, boolean bom) throws IOException {
        this.writer = Csv.writer(outputCsv, encoding, bom);
        writer.write(String.join(Csv.DELIM,
                "caller", "callee", "resolved-by", "depth", "call-hierarchy"));
        writer.newLine();
    }

    /**
     * 呼び出し階層の1行。path[depth] のノードを、path[depth-1] が呼んでいる。
     *
     * @param depth 1以上（起点自身は出力しない）。そのまま depth 列になる
     */
    void writeRow(MethodTable mt, int rootId, PathFrame[] path, int depth) throws IOException {
        writeLine(formatRow(mt, rootId, path, depth));
    }

    /** 1 行を書いて改行する */
    void writeLine(String line) throws IOException {
        writer.write(line);
        writer.newLine();
    }

    /** {@link #writeRow} が書く 1 行（改行なし）。書かずに文字列だけ欲しいとき（同じ行を重ねて書かないための照合）に使う */
    String formatRow(MethodTable mt, int rootId, PathFrame[] path, int depth) {
        buf.setLength(0);

        // caller: 呼び出し元が「このノードを呼んでいる行」を指すスタックトレース形式。
        // 表示用の shownId ではなく、その段の本物のメソッド（畳んだラムダの段ならラムダの本体）から作る。
        // callLine はそのメソッドの中の行なので、ファイルとメソッドもそこから取らないと別の場所を指す
        buf.append(Csv.esc(stackTrace(mt, path[depth - 1].methodId, path[depth].callLine)))
                .append(Csv.DELIM);

        // callee: クラス名 + メソッド名（引数は付けない）。
        // Excelのフィルタで選べるよう、行番号は含めない安定した表記にする
        // （行番号を混ぜるとフィルタの選択肢が呼び出し箇所ごとに散らばる）。
        buf.append(Csv.esc(mt.shortLabel(path[depth].shownId))).append(Csv.DELIM);

        // resolved-by: 解決方法。注記と違い、確定した呼び出しでも必ず値が入る
        buf.append(Csv.esc(path[depth].resolvedBy)).append(Csv.DELIM);

        // depth: 起点からの深さ。call-hierarchy 列のノード数（先頭の起点を除く）と一致する
        buf.append(depth).append(Csv.DELIM);

        // call-hierarchy の先頭: 起点メソッド。これもフィルタで使えるよう短縮表記にする
        buf.append(Csv.esc(mt.shortLabel(rootId)));

        // call-hierarchy の続き: 起点の次のノードから現ノードまでを1ノード1列で展開。
        // 必ず最終列に置く（後ろに固定列を足すと可変長の階層が途中で切れるため）。
        for (int i = 1; i <= depth; i++) {
            buf.append(Csv.DELIM).append(Csv.esc(mt.shortLabel(path[i].shownId)));
        }
        // 注記（[UNEXPANDED:*]・[EXTERNAL]・[UNREACHABLE]・[RESOLVED:*]）は階層の最後に付ける
        if (path[depth].note != null) {
            buf.append(Csv.DELIM).append(Csv.esc(path[depth].note));
        }
        return buf.toString();
    }

    /**
     * 型解決に失敗した呼び出しの1行。
     *
     * 呼び出し「元」はソース上のメソッドなので分かるが、呼び出し「先」の型が
     * 特定できていない。よって callee にはソースに書かれていた式（メソッド名）を
     * そのまま置き、call-hierarchy の先頭（起点の列）には起点が無いことを示す固定マーカーを入れる。
     * その列でフィルタすれば、型解決に失敗した箇所だけをまとめて見られる。
     *
     * @param mt         呼び出し元の解決に使うメソッド表
     * @param callerId   呼び出し元メソッドのID。-1 なら特定できていない
     * @param location   callerId が -1 のときに caller 列へ出す位置情報
     * @param line       呼び出し箇所の行番号
     * @param expression ソースに書かれていた呼び出しの式（メソッド名）
     * @param reason     失敗の理由
     * @param resolvedBy resolved-by 列（{@link ResolvedBy#UNRESOLVED} + 理由コード）
     */
    void writeUnresolvedRow(MethodTable mt, int callerId, String location,
                            int line, String expression, String reason, String resolvedBy)
            throws IOException {
        buf.setLength(0);
        String caller = (callerId >= 0) ? stackTrace(mt, callerId, line) : location;
        buf.append(Csv.esc(caller)).append(Csv.DELIM);
        buf.append(Csv.esc(expression)).append(Csv.DELIM);
        buf.append(Csv.esc(resolvedBy)).append(Csv.DELIM);
        // 階層は無いが、階層列には式を1つ置くので depth は1。
        // 「depth = call-hierarchy 列のノード数（先頭の起点を除く）」をどの種類の行でも保つ
        buf.append(1).append(Csv.DELIM);
        buf.append(Csv.esc(UNRESOLVED_ROOT));
        buf.append(Csv.DELIM).append(Csv.esc(expression));
        buf.append(Csv.DELIM).append(Csv.esc(reason));
        writer.write(buf.toString());
        writer.newLine();
    }

    /**
     * 被参照スキャンの1行。呼び出し階層とは意味が違うため専用の詰め方をする。
     *
     * caller は呼び出し階層の行と同じスタックトレース形式（{@link #stackTrace(String, String, String, int)}）。
     * 起点も呼び出し階層も無いので、call-hierarchy の先頭（起点の列）には「どのjarから参照されているか」を入れる。
     *
     * @param caller      参照している側（外部jar内）。スタックトレース形式。命令列から辿れなかった
     *                    参照はクラス名だけ
     * @param callee      参照されている自分のメソッド（callee列と同じ表記）
     * @param shortCallee 階層列に置く短縮表記
     * @param jarName     参照元のjar名
     * @param note        照合の種類（EXACT / INHERITED / MISSING_NOARG_CTOR）
     */
    public void writeExternalUsageRow(String caller, String callee,
                                      String shortCallee, String jarName, String note)
            throws IOException {
        buf.setLength(0);
        buf.append(Csv.esc(caller)).append(Csv.DELIM);
        buf.append(Csv.esc(callee)).append(Csv.DELIM);
        buf.append(Csv.esc(ResolvedBy.EXTERNAL_USAGE + note)).append(Csv.DELIM);
        buf.append(1).append(Csv.DELIM);
        buf.append(Csv.esc(jarName));
        buf.append(Csv.DELIM).append(Csv.esc(shortCallee));
        buf.append(Csv.DELIM).append(Csv.esc("external-ref:" + note));
        writer.write(buf.toString());
        writer.newLine();
    }

    /**
     * Java のスタックトレースと同じ "at バイナリ名.メソッド(ファイル:行)" 形式。
     *
     * typeFqn() はソース上の正規名（内部クラスも Outer.Inner のようにドット区切り）
     * を返すが、実際のJVMスタックトレースやEclipseの「Javaスタック・トレース・
     * コンソール」が期待するのは内部クラスを $ で区切ったバイナリ名（Outer$Inner）。
     * ドットのままだと内部クラスのメソッドへのジャンプが解決できない。
     *
     * <p>ラムダの本体（合成メソッド）は、ラムダを書いたメソッドの名前にする
     * （{@link MethodRef#lambdaEnclosingName}。ファイルと行は本体のもの＝ラムダを書いた場所）。合成メソッドの名前は
     * ソースに無く CSV には出さない決まりで、呼び出し階層の行（畳んだラムダの段）・型解決に失敗した行・
     * ライブラリ呼び出し規則のひな形（{@link RuleSuggestions}）のどれもここを通すので、同じ呼び出し箇所は同じ表記になる
     */
    static String stackTrace(MethodTable mt, int id, int line) {
        String method = mt.methodName(id);
        if (mt.isLambdaBody(id)) {
            String enclosing = MethodRef.lambdaEnclosingName(method);
            if (enclosing != null) {
                method = enclosing;
            }
        }
        String file = mt.declFile(id);
        if (file == null || line < 0) {
            return unknownLocation(mt, id, method);
        }
        String fileName = file.substring(file.lastIndexOf('/') + 1);
        String pkg = mt.pkg(id);
        String binaryType = mt.simpleTypeName(id).replace('.', '$');
        if (!pkg.isEmpty()) {
            binaryType = pkg + "." + binaryType;
        }
        return stackTrace(binaryType, method, fileName, line);
    }

    /**
     * 位置が分からないときの表記（{@code 単純クラス名.メソッド (unknown)}）。ラムダの本体は、合成メソッドの名前を出さず
     * ラムダを書いたメソッドの名前にする（コンストラクタは {@link MethodTable#shortLabel} と同じくクラスの単純名）
     */
    private static String unknownLocation(MethodTable mt, int id, String method) {
        if (!mt.isLambdaBody(id)) {
            return mt.shortLabel(id) + " (unknown)";
        }
        String simple = mt.simpleTypeName(id);
        String shown = MethodRef.CONSTRUCTOR.equals(method) ? simple.substring(simple.lastIndexOf('.') + 1) : method;
        return simple + "." + shown + " (unknown)";
    }

    /**
     * 同じ形式を、class ファイルから読んだ値（被参照スキャン）で組み立てる。
     * ファイル名か行番号が無いときは JVM のスタックトレースと同じ {@code (Unknown Source)}。
     * Eclipse の Java Stack Trace Console はこの形も受け付け、クラス名とメソッド名で飛ぶ
     *
     * @param binaryType バイナリ名（内部クラスは {@code Outer$Inner}）
     * @param method     メソッド名（コンストラクタは {@code <init>}）
     * @param fileName   SourceFile 属性のファイル名。無ければ null
     * @param line       行番号。無ければ -1
     */
    public static String stackTrace(String binaryType, String method, String fileName, int line) {
        String where = (fileName != null && line >= 0) ? fileName + ":" + line : "Unknown Source";
        return "at " + binaryType + "." + method + "(" + where + ")";
    }

    @Override
    public void close() throws IOException {
        writer.close();
    }
}
