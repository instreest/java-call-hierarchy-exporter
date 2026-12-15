// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.cache;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * ソース1ファイルから抽出した解析結果（キャッシュの1ブロック分）。
 * キャッシュへ書き出したら破棄される一時オブジェクトで、ヒープには残さない。
 */
public final class FileAnalysis {

    public final String relativePath;
    public final long size;
    /**
     * JDT が報告したエラーの数（型が見つからない、import が解決できない等）。
     * 0 でなければこのファイルの解決結果は不完全で、依存 jar が増えたときに解析し直す対象になる
     * （{@link jche.analysis.CacheUpdater}）。数えるだけで、何のエラーかは判断しない
     */
    public int errors;
    /**
     * JDT が報告した<b>構文</b>エラーの数（{@code errors} の内数）。
     *
     * <p>{@code errors} と分けて持つのは、意味がまるで違うからである。型が見つからない類の
     * エラーは依存 jar の不足で、AST は最後まで組み上がっていて<b>呼び出しは全部拾えている</b>。
     * 一方、構文エラーが出たファイルは<b>本体を読めていない</b>ので、そこに書かれた呼び出しは
     * まるごと出力に出ない。後者だけは利用者に伝えないと、影響調査の結果が静かに欠ける
     * （経緯は docs/syntax-error-report-qa.md）。
     */
    public int syntaxErrors;
    /**
     * 内容のハッシュ（{@link jche.util.FileHash}）。F行の最後の列で、差分更新の同一性判定の本体。
     * 書き手（{@link jche.analysis.CacheUpdater}）がキャッシュへ書く直前に入れる。
     * 空文字なら「不明」で、そのブロックは次回かならず解析し直される（安全側）
     */
    public String hash = "";

    public final List<TypeFact> types = new ArrayList<>();
    /**
     * エラー（{@link #errors}）の引数に現れた名前（{@code Foo}・{@code org.missing.Lib}・{@code q.Bar} のような
     * 点区切りの識別子。エラーの位置に書かれた名前の頭の部分なら、書かれた名前全体。
     * {@code jche.analysis.CallEdgeExtractor#namesOf}）。キャッシュには書かない。JDT が止まったあとに関わるファイルを
     * 添えて解析し直すとき、jar のクラスが参照するソースの入れ子の型（{@code app.Outer$Inner}）のファイルを探すのに使う
     * （{@code jche.analysis.CallEdgeExtractor#memberTypeFilesOf}）
     */
    public final Set<String> unresolvedNames = new TreeSet<>();
    /**
     * 同じメソッドの中で new された型の証拠（キャッシュの行にはしない）。書き手がブロックを書くときに、
     * 呼び出し元とレシーバの変数のキー（{@link CallSiteValues#recvKey}）でこのファイルの呼び出し箇所に
     * 結びつけ、C 行・U 行の hints 列に書く
     */
    public final List<HintFact> hints = new ArrayList<>();
    public final List<MethodDeclFact> declarations = new ArrayList<>();
    /**
     * メソッド宣言が上書きしている宣言（O行。{@link OverrideFact} 参照）。
     * シグネチャが自分と同じ上書きは持たない（キーの照合で引けるため）
     */
    public final List<OverrideFact> overrides = new ArrayList<>();
    public final List<FieldDeclFact> fieldDecls = new ArrayList<>();
    /** このファイルが宣言するコンパイル時定数（K行。{@link ConstantFact} 参照） */
    public final List<ConstantFact> constants = new ArrayList<>();
    /**
     * このファイルが宣言する型（親型・型引数とその上限・関数型も）と、その型が宣言するメソッド・フィールドの、
     * JDT のバインディングの鍵と修飾子など（継承したものは含めない。何を入れるかは
     * {@code jche.analysis.TypeContextTracker#recordDeclarations} が決める）。行にはせず、
     * 書き手が {@link #constants} の指紋と合わせて 1 つの指紋（自分の宣言の指紋。I 行の最後の列）にする。
     * 差分更新は、中身の変わっていないファイルを解析し直したとき、この指紋が前回と違えば宣言する型を
     * 「変わった型」にする（経緯は docs/cache-unification-qa.md の Q83）
     */
    public final List<String> declarationKeys = new ArrayList<>();
    /**
     * このファイルが sealed な型かアノテーション型を宣言しているか（行にはしない）。差分更新は、中身の変わっていない
     * このファイルを解析し直したら、自分の宣言の指紋が前回と同じでも、宣言する型を「変わった型」にする
     * （{@code jche.analysis.CacheUpdater} の連鎖の判定）。
     *
     * <p>sealed な型を使うファイルの事実（switch の網羅性・キャストと instanceof が成り立つか。JLS 14.11.1.1・5.1.6.1）は、
     * 許した部分型（入れ子の sealed の許した部分型まで）の宣言に依るが、使う側はそれらの名前を書いていないことがある。
     * アノテーションを使うファイルの事実（付けられる場所・繰り返せるか。JLS 9.6.4.1・9.6.3）は、注釈型のメタ注釈の
     * 解決先と、{@code @Repeatable} の入れ物の型の中身に依るが、使う側はそれらの名前を書いていない。どちらも、
     * それらの名前を書いているのは宣言したファイルの側（permits・メタ注釈）なので、そのファイルは変化のたびに
     * 解析し直される。そこで連鎖させれば、部分型の決まりと同じ経路で使う側まで届く。何が変わったかを JLS から
     * 選んで指紋に入れる代わりに、「解析し直したら連鎖」の 1 つの決まりにしてある
     */
    public boolean cascadesWhenReanalysed;
    /** フィールドへの代入（J 行）。値は {@link #valueNodes} のノード番号 */
    public final List<FieldAssignFact> fieldAssigns = new ArrayList<>();
    public final List<FieldAccessFact> fieldAccesses = new ArrayList<>();
    /** バインディング解決で参照した型のFQN（I行の元。自分が宣言する型は書き出し時に除く） */
    public final Set<String> referencedTypes = new LinkedHashSet<>();
    /** import 文の型（I行の元。オンデマンド import は "pkg.*"） */
    public final Set<String> imports = new LinkedHashSet<>();
    /** 呼び出し箇所（{@link CallEdgeFact} と {@link UnresolvedCallFact}）をソース上の順で */
    public final List<CallSite> callSites = new ArrayList<>();
    /** return の値（R 行）。値は {@link #valueNodes} のノード番号 */
    public final List<ReturnFact> returns = new ArrayList<>();
    /**
     * 値グラフのノード（N 行）。上限の無い形で値の流れを持つ。番号は並びの位置。
     * 戻り値・フィールドへの代入・条件の subject・呼び出し箇所のレシーバと実引数は、どれもここを指す
     */
    public final List<ValueNode> valueNodes = new ArrayList<>();
    /**
     * 呼び出し箇所ごとの値。{@link #callSites} と<b>同じ数・同じ順</b>で並び、同じ位置どうしが組になる。
     * キャッシュでは組にした 2 つを 1 行（C 行・U 行）に書く（条件のアトムは G 行の表にまとめ、番号で指す）。
     * 条件の調査（{@code jche.analysis.CallConditionScanner}）もキャッシュを通さず、同じ位置で組にして
     * アトムをそのまま読む（subject は {@link #valueNodes} で引く）
     */
    public final List<CallSiteValues> callSiteValues = new ArrayList<>();
    public final List<FunctionalImplFact> functionalImpls = new ArrayList<>();

    /**
     * 型解決に失敗した箇所（X 行の元）。鍵は種別と名前で、同じ種別・同じ名前の箇所は 1 件にまとめる
     * （{@link #noteFailure}）。1 件でもあれば、このファイルの解決状態は失敗（{@link #resolutionFailed}）
     */
    private final Map<String, ResolutionFailure> failures = new LinkedHashMap<>();
    /**
     * エラーと宣言する型の親型まで含めて、失敗が足りない型の名前で説明できたか（書き手が、箇所をすべて見たあとに入れる。
     * {@code jche.analysis.FailureExplainer#allExplained}）。箇所ごとの判定（{@link ResolutionFailure#named}）と合わせて
     * {@link #resolutionState} が決まる
     */
    public boolean failuresExplained;

    public FileAnalysis(String relativePath, long size) {
        this.relativePath = relativePath;
        this.size = size;
    }

    /**
     * 型解決できなかった呼び出しの数。読み手がエッジにできる U 行（import から推定した候補があり、
     * 呼び出し元も分かるもの。{@link UnresolvedCallFact#hasUsableCandidate}）は除く。
     * F 行の未解決数（{@link FileRow#unresolved}）もこの数
     */
    public int unresolvedCount() {
        int n = 0;
        for (CallSite site : callSites) {
            if (site instanceof UnresolvedCallFact u && !u.hasUsableCandidate()) {
                n++;
            }
        }
        return n;
    }

    /**
     * 型解決に失敗した箇所を 1 つ足す（同じ種別・同じ名前の箇所は、最初の行と数だけを持つ）。
     *
     * @param kind  {@link ResolutionFailure} の種別
     * @param name  ソースに書いてあった名前
     * @param line  その箇所の行
     * @param named その箇所の失敗を、足りない型の名前で説明できたか（{@code jche.analysis.FailureExplainer}）
     */
    public void noteFailure(String kind, String name, int line, boolean named) {
        String written = (name == null) ? "" : name;
        failures.merge(kind + '\u0000' + written + '\u0000' + named,
                new ResolutionFailure(kind, written, line, 1, named),
                (a, b) -> new ResolutionFailure(a.kind(), a.name(), Math.min(a.line(), b.line()),
                        a.count() + b.count(), a.named()));
    }

    /** 型解決に失敗した箇所（X 行）。最初の行・種別・名前の順（訪問の順に依らせない） */
    public List<ResolutionFailure> failures() {
        List<ResolutionFailure> sorted = new ArrayList<>(failures.values());
        sorted.sort(Comparator.comparingInt(ResolutionFailure::line).thenComparing(ResolutionFailure::kind)
                .thenComparing(ResolutionFailure::name).thenComparing(ResolutionFailure::named));
        return sorted;
    }

    /**
     * F 行の解決状態（{@link CacheFormat#RESOLUTION_OK}・{@link CacheFormat#RESOLUTION_NAMED}・
     * {@link CacheFormat#RESOLUTION_FAILED}）。失敗していて（{@link #resolutionFailed}）、失敗した箇所がどれも足りない型の
     * 名前で説明でき、ファイル全体の決まり（{@link #failuresExplained}）も満たせば「名前で特定できた失敗」。差分更新は
     * そのブロックを、必ず解析し直す代わりに I 行の名前で当てる（{@code jche.analysis.CacheUpdater} の
     * 「型解決に失敗していたファイル」）
     */
    public String resolutionState() {
        if (!resolutionFailed()) {
            return CacheFormat.RESOLUTION_OK;
        }
        return (failuresExplained && allFailuresNamed()) ? CacheFormat.RESOLUTION_NAMED : CacheFormat.RESOLUTION_FAILED;
    }

    /** 失敗した箇所が 1 つ以上あり、どれも足りない型の名前で説明できたか（{@link ResolutionFailure#named}） */
    public boolean allFailuresNamed() {
        if (failures.isEmpty()) {
            return false;
        }
        for (ResolutionFailure f : failures.values()) {
            if (!f.named()) {
                return false;
            }
        }
        return true;
    }

    /**
     * 型解決に失敗したか（F 行の解決状態）。次のどれかなら失敗。
     * <ul>
     *   <li>JDT がエラーを報告した（{@link #errors}）</li>
     *   <li>バインディングが無いか、回復して作ったものだった箇所がある（{@link #noteFailure}。型の節・import・
     *       式の中の名前・呼び出し先。エラーとして報告されないものも含む）</li>
     *   <li>理由が BINDING_FAILED の U 行がある</li>
     * </ul>
     * 失敗したブロックは、差分更新が何かが変わった実行で必ず解析し直す。ただし、失敗が足りない型の名前で説明できた
     * ブロック（{@link #resolutionState}）は、I 行の名前で当てる
     * （{@code jche.analysis.CacheUpdater} の「型解決に失敗していたファイル」）
     */
    public boolean resolutionFailed() {
        if (errors > 0 || !failures.isEmpty()) {
            return true;
        }
        for (CallSite site : callSites) {
            if (site instanceof UnresolvedCallFact u && UnresolvedCallFact.BINDING_FAILED.equals(u.reason())) {
                return true;
            }
        }
        return false;
    }
}
