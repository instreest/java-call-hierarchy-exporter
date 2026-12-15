// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.graph;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.function.IntConsumer;

import jche.cache.HintFact;
import jche.cache.Origin;
import jche.cache.RecvKind;
import jche.extension.Hint;
import jche.framework.GeneratedImpl;
import jche.extension.TypeCandidateProvider;
import jche.extension.UsageReporter;
import jche.util.Log;
import jche.util.Messages;

/**
 * エッジ単位の解決パイプライン。呼び出し先の具象候補を求める。
 * <pre>
 *   段0 STATIC_BOUND               仮想ディスパッチされない呼び出し（JLS 15.12.3 の static / nonvirtual / super）
 *       NOT_OVERRIDABLE            仮想呼び出しだが上書きできない（final メソッド・final クラス）
 *   段1 NO_OVERRIDE / SINGLE_IMPL  オーバーライド候補が1つに定まる
 *   段2 LOCAL_NEW(_MULTI)          同一メソッド内で new された型
 *   段3 CALL_RULE / CUSTOM_*        利用者が与えた条件（ライブラリ呼び出し規則の種類 C → 拡張の順に尋ねる）
 *   段4 DATAFLOW_*                 ファクトリの戻り値等から特定（経路非依存の分）
 *   段5 SPRING_DI(_QUALIFIER)      DIコンテナのBean定義で候補を絞る
 *   段6 CHA                        候補が複数のまま（低確度）
 * </pre>
 * 段1で確定するならそれが最も確実なので、証拠より先に採用する。
 * リフレクション（Method.invoke / Class.forName / newInstance）は段0の前に試す。
 * 呼び出し先はjar内のAPIなので静的束縛に見えるが、実際に動くのは名前で指定されたメソッド。
 *
 * 経路（呼び出し元から渡された引数・コンストラクタ実引数）に依存する分は
 * {@link #resolveOnPath} で、経路を歩く側（jche.report.StreamingTreeWalker）がもう一度試す。
 */
public final class CallResolver {

    private final CallGraph graph;
    private final MethodTable methods;
    private final DataflowResolver dataflow;
    private final List<TypeCandidateProvider> providers;
    /** ソースの外を経由して呼び戻される辺のライブラリ呼び出し規則（無ければ空の表） */
    private final CallbackRules callbacks;
    /** フレームワークが起点として呼ぶメソッドのライブラリ呼び出し規則（無ければ空の表） */
    private final FrameworkEntries frameworkEntries;
    /** 「この宣言型はこの具象型」のライブラリ呼び出し規則（無ければ空の表） */
    private final TypeRules typeRules;

    /** 段1の結果のメモ（メソッドIDごと。仮想呼び出しのみ対象） */
    private Resolution[] resolvedByDeclaration;
    /**
     * {@link #resolve} の結果のメモ（エッジごと）。
     *
     * 結果は決定的なので、同じエッジを何度解いても同じになる。呼び出す側は入次数の集計・到達判定・
     * methods.csv・呼び出し階層の展開と 4 つあり、特に階層の展開では同じエッジが経路の数だけ
     * 現れる。毎回ヒントの走査・拡張への問い合わせ・親を辿る BFS をやり直すと、
     * 大規模プロジェクトでは解決だけで時間の大半を使う。
     *
     * メモリはエッジあたり参照 2 本と 1 バイト。候補が 1 件の結果は {@link #singletonOf} で配列を
     * メソッドごとに共有し、種類は列挙の番号、添える語は定数か {@link #internDetail} で共有するので、
     * エッジ数ぶんの配列や文字列を新たに抱えることはない。
     */
    private int[][] edgeTargets;
    /** 種類（{@link Resolution.Kind} の番号） */
    private byte[] edgeKinds;
    /** 種類に添える語（無ければ null） */
    private String[] edgeDetails;
    private static final Resolution.Kind[] KINDS = Resolution.Kind.values();
    /** 候補 1 件の int[] をメソッドIDごとに共有する（エッジごとに new int[1] しない） */
    private int[][] singletons;
    /** 種類に添える語（拡張のラベル・フレームワーク名）の共有 */
    private final HashMap<String, String> detailPool = new HashMap<>();
    /** 既に警告した「使えない候補」（{@link #warnUnusableCandidate}）。同じものを繰り返さないため */
    private final HashSet<String> warnedCandidates = new HashSet<>();
    /** 解決後の入次数。宣言型ではなく解決先に対して数える */
    private int[] inDegree;
    /** ワークスペースの他のプロジェクトのメソッドを CSV に出す範囲（絞らなければ {@link WorkspaceScope#ALL}） */
    private WorkspaceScope workspaceScope = WorkspaceScope.ALL;

    public CallResolver(CallGraph graph, DataflowResolver dataflow,
                        List<TypeCandidateProvider> providers) {
        this(graph, dataflow, providers, CallbackRules.jdk(graph, dataflow),
                FrameworkEntries.bundled(graph), TypeRules.empty());
    }

    public CallResolver(CallGraph graph, DataflowResolver dataflow,
                        List<TypeCandidateProvider> providers, CallbackRules callbacks,
                        FrameworkEntries frameworkEntries, TypeRules typeRules) {
        this.graph = graph;
        this.methods = graph.methods;
        this.dataflow = dataflow;
        this.providers = providers;
        this.callbacks = callbacks;
        this.frameworkEntries = frameworkEntries;
        this.typeRules = typeRules;
    }

    /** フレームワークが起点として呼ぶメソッドのライブラリ呼び出し規則 */
    public FrameworkEntries frameworkEntries() {
        return frameworkEntries;
    }

    /**
     * ワークスペースの他のプロジェクトのメソッドを CSV に出す範囲。起点の選択・呼び出し階層の探索・methods.csv が見る。
     * 解決（候補・データフロー・DI）には使わない（絞るのは出す行だけ。docs/workspace-callers-design.md の 3.4 節）
     */
    public WorkspaceScope workspaceScope() {
        return workspaceScope;
    }

    public void setWorkspaceScope(WorkspaceScope scope) {
        this.workspaceScope = (scope == null) ? WorkspaceScope.ALL : scope;
    }

    /**
     * ライブラリ呼び出し規則と拡張が「効いたか」を知らせる。CSV を書き終えたあとに 1 回だけ呼ぶ。
     *
     * <p>グラフ全体の走査が済んでいることが前提。呼び戻しの規則は {@link #inDegrees()} が全エッジ、
     * 入口の規則は methods.csv の出力が全メソッドについて問い合わせるので、そこまで終わって初めて
     * 「一度も当たらなかった」と言える。部分的にしか辿らない経路（解析サーバー）からは呼ばない。
     */
    public void reportUsage() {
        RuleUsage.report(callbacks.usage(), frameworkEntries.usage(), typeRules.usage());
        for (TypeCandidateProvider provider : providers) {
            if (provider instanceof UsageReporter reporter) {
                try {
                    reporter.reportUsage();
                } catch (RuntimeException e) {
                    // 報告の失敗で解析の結果を捨てない。出せなかったことだけ知らせる
                    Log.warn(Messages.format("graph.provider.usageFailed",
                            provider.getClass().getName(), e));
                }
            }
        }
    }

    /**
     * その辺の呼び出し先（jar の中）が、規則で呼び戻すメソッド。無ければ空。
     *
     * 通常の解決（{@link #resolve}）とは別の候補として扱う。呼び出し先そのものの行は
     * そのまま出し、その次に呼び戻される側を {@link Resolution.Kind#CALLBACK} で並べる。
     *
     * @param ctx 経路で分かっていること。null なら経路に依らず決まるもの（new した型・ラムダ）だけ
     */
    public List<CallbackRules.Match> callbackTargets(int edgeIndex, DataflowContext ctx) {
        int callee = graph.calleeOf(edgeIndex);
        if (!callbacks.hasRule(callee)) {
            return List.of();
        }
        return callbacks.matchesOf(edgeIndex, ctx, this::functionalResolution);
    }

    public DataflowResolver dataflow() {
        return dataflow;
    }

    /** 経路に依存しない解決。結果は決定的で、同じエッジには常に同じ結果を返す */
    public Resolution resolve(int edgeIndex) {
        if (edgeTargets == null) {
            edgeTargets = new int[graph.edgeCount()][];
            edgeKinds = new byte[graph.edgeCount()];
            edgeDetails = new String[graph.edgeCount()];
        }
        int[] memo = edgeTargets[edgeIndex];
        if (memo != null) {
            return new Resolution(memo, KINDS[edgeKinds[edgeIndex]], edgeDetails[edgeIndex]);
        }
        Resolution res = resolveUncached(edgeIndex);
        int[] targets = res.targets();
        if (targets.length == 1) {
            targets = singletonOf(targets[0]);
        }
        edgeTargets[edgeIndex] = targets;
        edgeKinds[edgeIndex] = (byte) res.kind().ordinal();
        edgeDetails[edgeIndex] = internDetail(res.detail());
        return new Resolution(targets, res.kind(), edgeDetails[edgeIndex]);
    }

    private int[] singletonOf(int methodId) {
        if (singletons == null) {
            singletons = new int[methods.size()][];
        }
        int[] a = singletons[methodId];
        if (a == null) {
            a = new int[] {methodId};
            singletons[methodId] = a;
        }
        return a;
    }

    private String internDetail(String detail) {
        if (detail == null) {
            return null;
        }
        String shared = detailPool.putIfAbsent(detail, detail);
        return (shared == null) ? detail : shared;
    }

    private Resolution resolveUncached(int edgeIndex) {
        int calleeId = graph.calleeOf(edgeIndex);
        char bindKind = graph.bindKindOf(edgeIndex);

        // --- リフレクション（出所のリテラル・クラスリテラル・レシーバの連鎖から決める） ---
        if (dataflow.reflectiveKindOf(calleeId) != DataflowResolver.REFLECT_NONE) {
            Resolution reflective = dataflow.reflectiveResolution(edgeIndex, null);
            if (reflective != null) {
                return reflective;
            }
        }

        // --- importからの推定（未検証の外部ライブラリ呼び出し） ---
        if (bindKind == BindKind.GUESSED) {
            return Resolution.single(calleeId, Resolution.Kind.EXTERNAL_GUESS);
        }

        // --- 段0: 静的束縛・上書きできないメソッド ---
        if (bindKind != BindKind.VIRTUAL) {
            // 既定では確定として扱うが、ここで打ち切ると拡張に到達せず
            // 呼び出し階層が切れてしまう。opt-inした拡張には必ず声をかける。
            Resolution custom = askProviders(edgeIndex, calleeId, true, null);
            if (custom != null) {
                return custom;
            }
            return BindKind.resolutionOf(bindKind,
                    bindKind == BindKind.SUPER ? superTarget(edgeIndex, calleeId) : calleeId);
        }

        // --- ラムダ／メソッド参照が渡ってきた呼び出し（経路に依らず決まる分） ---
        // 関数型インターフェースのメソッドは、候補が0件（NO_IMPL）でも複数（CHA）でも、
        // 渡された値がラムダなら実行されるのはその本体。段1の候補数に関係なく先に決める。
        // 経路の引数で渡ってきたものは resolveOnPath で改めて試す
        if (dataflow.enabled() && graph.hasFunctionalImpl(calleeId)) {
            Resolution viaLambda = functionalResolution(graph.recvNode(edgeIndex), null);
            if (viaLambda != null) {
                return viaLambda;
            }
        }

        // --- 段1: オーバーライド候補 ---
        String qualifier = usableQualifier(edgeIndex, calleeId);
        Resolution base = resolveVirtual(calleeId, qualifier);
        if (base.kind() != Resolution.Kind.CHA) {
            return base;
        }

        // --- 段2: new された型 ---
        String sig = methods.signature(calleeId);
        IntArray fromNew = new IntArray(2);
        for (Hint h : graph.hintsOf(edgeIndex)) {
            if (!HintFact.KIND_NEW.equals(h.kind())) {
                continue;
            }
            // new された型が自分で宣言していない（親から継承した）実装も拾う。
            // 宣言だけを引くと、継承しているだけの型は候補が 0 件になって次の段へ落ちる
            int id = graph.selection().implementationOf(h.value(), calleeId);
            if (id >= 0) {
                fromNew.addIfAbsent(id);
            }
        }
        if (!fromNew.isEmpty()) {
            return new Resolution(fromNew.toArray(),
                    fromNew.size() == 1 ? Resolution.Kind.LOCAL_NEW : Resolution.Kind.LOCAL_NEW_MULTI);
        }

        // --- 段3: ライブラリ呼び出し規則（種類 C）→ 拡張 ---
        // 表のほうを先に引く。食い違ったときに「どちらが効いたか」を追いやすいのは、
        // 読み手が中身を見られる表のほう（docs/call-rules-unification-design.md の §4）
        Resolution fromRule = askTypeRules(edgeIndex, calleeId, null);
        if (fromRule != null) {
            return fromRule;
        }
        Resolution custom = askProviders(edgeIndex, calleeId, false, null);
        if (custom != null) {
            return custom;
        }

        // --- 段4: データフロー（経路に依存しない分） ---
        if (dataflow.enabled()) {
            int recv = graph.recvNode(edgeIndex);
            int resolved = dataflow.targetOf(recv, calleeId, null);
            if (resolved >= 0) {
                return Resolution.single(resolved, DataflowResolver.kindFor(graph.values().kind(recv)));
            }
        }

        // --- 段5: DIコンテナのBean定義 ---
        Resolution di = springResolution(edgeIndex, calleeId, base, qualifier);
        if (di != null) {
            return di;
        }

        // --- 段6: CHA ---
        return base;
    }

    /**
     * 経路の情報も使った解決。{@link #resolve} で絞れなかった呼び出しだけ、
     * この経路で渡ってきた引数の具象型を使ってもう一度試す。
     * 「必要なときだけ」にするのは、全呼び出しで試すと解析コストが呼び出し数に比例して効いてくるため。
     *
     * @param ctx この経路で分かっていること（無ければ null）
     */
    public Resolution resolveOnPath(int edgeIndex, DataflowContext ctx) {
        return resolveOnPath(edgeIndex, ctx, null);
    }

    /**
     * {@link #resolveOnPath(int, DataflowContext)} に、経路上で分かっている this の実行時クラスを添えたもの。
     *
     * <p>候補が複数のままの呼び出しのうち、レシーバが this のもの（{@link #callsOnSameObject}）は、いまメソッドを
     * 実行しているオブジェクトの実行時クラスからそのまま実装を選べる（JVMS 5.4.6 の選択そのもの）。
     * {@code new Sub().run()} が継承した {@code Base.run} を動かしている経路では、{@code Base.run} の中の
     * {@code hook()} は {@code Sub} から探した実装で、ほかの部分型の上書きは動かない。
     *
     * @param thisType この経路で、囲むメソッドを実行しているオブジェクトの実行時クラス（{@code new} された型まで
     *                 追えたもの。{@link #exactReceiverTypeOf}）。分からなければ null
     */
    public Resolution resolveOnPath(int edgeIndex, DataflowContext ctx, String thisType) {
        Resolution res = resolve(edgeIndex);
        int calleeId = graph.calleeOf(edgeIndex);

        // 実行時クラスそのものが分かっているなら、ほかのどの材料より先に使う（推定ではなく JVM と同じ選択になる）
        if (res.isMultiple() && thisType != null && graph.bindKindOf(edgeIndex) == BindKind.VIRTUAL
                && callsOnSameObject(edgeIndex)) {
            int impl = graph.selection().implementationOf(thisType, calleeId);
            if (impl >= 0) {
                res = Resolution.single(impl, Resolution.Kind.DATAFLOW_THIS);
            }
        }

        // 経路が分かってから、利用者が与えた条件（段3）をもう一度試す。
        // ファクトリに渡すキーが呼び出し元から引数で渡ってくる形は、経路が決まって初めて値が分かる
        //
        //   void run()            { helper("USER_DAO"); }     ← 呼び出し元では決まっている
        //   void helper(String k) { Factory.get(k).find(); }  ← ここは経路ごとに決まる
        //
        // 既に 1 件に絞れているものはやり直さない。広い指定（型単位の規則など）で決まったものを
        // 経路ごとに覆すと、同じ設定でも経路によって答えが変わり、読み手が追えなくなる
        if (res.isMultiple()) {
            Resolution viaRule = askTypeRules(edgeIndex, calleeId, ctx);
            if (viaRule == null) {
                viaRule = askProviders(edgeIndex, calleeId, false, ctx);
            }
            if (viaRule != null) {
                res = viaRule;
            }
        }
        // DI の段 5 で唯一の Bean に絞った呼び出しも、経路で実際に渡った値の具象型が分かればそちらを採る。
        // Bean のコンストラクタや @Autowired のメソッドも、利用者のコードが直接呼んで Bean でない実装を渡せる。
        // 値を追った結果はコンテナの構成からの推定より根拠が強い（docs/spring-di-qa.md の Q4・Q6）
        if ((res.isMultiple() || isSpringDi(res)) && dataflow.enabled()) {
            int recv = graph.recvNode(edgeIndex);
            int viaPath = dataflow.targetOf(recv, calleeId, ctx);
            if (viaPath >= 0) {
                res = Resolution.single(viaPath, DataflowResolver.kindFor(graph.values().kind(recv)));
            }
        }
        // 具象型までは決まらなくても、経路で渡ってきた値の宣言の型（実行時の型の上限）で候補を絞る
        if ((res.isMultiple() || isSpringDi(res)) && dataflow.enabled()) {
            Resolution narrowed = narrowByBound(edgeIndex, calleeId, res, ctx);
            if (narrowed != null) {
                res = narrowed;
            }
        }
        // ラムダ／メソッド参照が渡ってきた呼び出し。候補が複数かどうかに関係なく試す。
        // 関数型インターフェースのメソッドは、ソース上の実装が無い（Runnable#run 等）ことが
        // 多く、その場合は候補が1件（宣言のまま）になって上の条件に入らないため。
        //
        // 実装しているラムダが1つでもあるメソッド（M行がある＝hasFunctionalImpl）に限る。
        // そうしないと、ラムダを入れた変数への Object#toString() のような
        // 関数型インターフェースと関係ない呼び出しまでラムダ本体に繋いでしまう
        if (dataflow.enabled() && graph.hasFunctionalImpl(calleeId)) {
            Resolution viaLambda = functionalResolution(graph.recvNode(edgeIndex), ctx);
            if (viaLambda != null) {
                res = viaLambda;
            }
        }
        // リフレクション: クラス名・メソッド名が引数で渡ってくる形は、
        // この経路で分かっている引数の値を使ってもう一度試す
        if (dataflow.reflectiveKindOf(calleeId) != DataflowResolver.REFLECT_NONE && !res.isReflection()) {
            Resolution viaPath = dataflow.reflectiveResolution(edgeIndex, ctx);
            if (viaPath != null) {
                res = viaPath;
            }
        }
        return res;
    }

    /**
     * その辺が、囲むメソッドを実行しているのと<b>同じオブジェクト</b>への呼び出しか（{@code m()} / {@code this.m()} /
     * {@code super.m()}）。経路上の this の実行時クラス・コンストラクタ実引数を、呼び出し先へ引き継いでよいかの判定に使う。
     *
     * <p>レシーバの由来が this（{@link RecvKind#THIS}）というだけでは足りない。内部クラスの中の単純名の呼び出し
     * {@code m()} は、m が外側のクラスのメンバなら外側のインスタンス（{@code Outer.this.m()}）への呼び出しで、
     * 別のオブジェクトである。呼び出しを修飾する型（JLS 13.1。単純名なら m をメンバに持つ最も内側の囲む型）が
     * 囲むメソッドを宣言した型のときだけ、同じオブジェクトとみなす。修飾する型が書かれていない（宣言した型と同じ）
     * 辺は、宣言した型が囲むメソッドの型と同じか {@code java.lang.Object}（どの型もメンバに持つ）のとき。
     * {@code super.m()} は必ず同じオブジェクトなので、修飾する型（親の型）は見ない
     */
    public boolean callsOnSameObject(int edgeIndex) {
        if (graph.recvKindOf(edgeIndex) != RecvKind.THIS || graph.isStaticCall(edgeIndex)) {
            return false;   // static の呼び出しに受け手は無い（単純名で書いても this は渡らない）
        }
        if (graph.bindKindOf(edgeIndex) == BindKind.SUPER) {
            return true;
        }
        String callerType = methods.typeFqn(graph.callerOf(edgeIndex));
        String q = graph.qualifierOf(edgeIndex);
        if (q != null) {
            return q.equals(callerType);
        }
        String declType = methods.typeFqn(graph.calleeOf(edgeIndex));
        return declType.equals(callerType) || "java.lang.Object".equals(declType);
    }

    /**
     * その呼び出しのレシーバの実行時クラスが、{@code new} された型まで追えていれば、その型。追えていなければ null。
     * 呼び出し先の段の「this の実行時クラス」になる（{@link #resolveOnPath(int, DataflowContext, String)}）。
     *
     * <p>返すのは、型が「その型そのもの」と言えるものだけ: 同じメソッドの中の {@code new}
     * （{@link Resolution.Kind#LOCAL_NEW} / {@code LOCAL_NEW_MULTI}。{@code target} を選ぶ型が 1 つのとき）と、
     * レシーバの値を追って {@code new} に届いたもの（その場の {@code new}・ファクトリの戻り値・引数・フィールド）。
     * 後者は実装をどの段で決めたかを問わない（上書きが無くて段 0 で決まった {@code new A().run()} も A）。
     * 型の上限（{@code DATAFLOW_DECLARED_TYPE}・{@code SINGLE_IMPL}）、DI の Bean 定義（プロキシや部分型が
     * ありうる）、利用者の規則・拡張は「その型かその部分型」までしか言えないので、実装をそれで決めていても
     * ここでは使わない（部分型の上書きを落とさない側）。抽象クラス・インターフェース・ソースに無い型も返さない
     */
    public String exactReceiverTypeOf(int edgeIndex, DataflowContext ctx, Resolution res, int target) {
        int calleeId = graph.calleeOf(edgeIndex);
        Resolution.Kind kind = res.kind();
        String type = null;
        if (kind == Resolution.Kind.LOCAL_NEW || kind == Resolution.Kind.LOCAL_NEW_MULTI) {
            for (Hint h : graph.hintsOf(edgeIndex)) {
                if (!HintFact.KIND_NEW.equals(h.kind())
                        || graph.selection().implementationOf(h.value(), calleeId) != target) {
                    continue;
                }
                if (type != null && !type.equals(h.value())) {
                    return null;   // 同じ実装を選ぶ型が 2 つある。どちらかは決まらない
                }
                type = h.value();
            }
        } else if (!res.isMultiple() && dataflow.enabled()) {
            // 実装をどの段で決めたかは問わない（上書きが無くて段 0 で決まった new A().run() も、実行時クラスは A）。
            // 見るのはレシーバの値だけで、new まで追えなければ null のまま
            int recv = graph.recvNode(edgeIndex);
            type = (recv == ValueStore.NONE) ? null : dataflow.concreteTypeOf(recv, ctx);
            if (type != null && graph.selection().implementationOf(type, calleeId) != target) {
                type = null;
            }
        }
        return (type != null && graph.hierarchy.kindOf(type) == jche.cache.TypeFact.CONCRETE) ? type : null;
    }

    /**
     * ラムダ／メソッド参照が渡ってきた呼び出しの解決。渡ってきていなければ null。
     *
     * ラムダなら本体（合成メソッド）で確定。メソッド参照は参照先が「コンパイル時宣言」
     * （JLS 15.13.1）で、実際に動くのは呼び出し時のレシーバの実行時クラスの実装（JLS 15.13.3）。
     * そこで参照先が仮想メソッドなら、通常の呼び出しと同じ段を踏む:
     * <ol>
     *   <li>束縛したレシーバ（{@code dao::describe} の {@code dao}）の具象型が分かれば、その実装
     *       （{@link DataflowResolver#functionalTargetOf} が引く）</li>
     *   <li>分からなければ上書き候補（{@link #resolveVirtual}）。1件なら確定、複数なら CHA として
     *       候補を全部出す。本体を持つ候補が無ければ宣言のまま</li>
     * </ol>
     * 参照先を宣言のまま「確定」と書くと、本体の無い抽象メソッドが葉になり、その先の
     * 実装の階層が出ない（docs/lambda-expansion-qa.md の Q12）。
     *
     * @param ref 渡された値（値の表の参照。{@link CallGraph#recvNode} など）。無ければ {@link ValueStore#NONE}
     */
    private Resolution functionalResolution(int ref, DataflowContext ctx) {
        if (ref == ValueStore.NONE) {
            return null;
        }
        int functional = dataflow.functionalRefOf(ref, ctx);
        if (functional == ValueStore.NONE) {
            return null;
        }
        int target = graph.values().methodId(functional);
        if (target < 0) {
            return null;
        }
        if (methods.isLambdaBody(target)
                || BindKind.of(methods.methodName(target), methods.mods(target)) != BindKind.VIRTUAL) {
            return Resolution.single(target, Resolution.Kind.DATAFLOW_LAMBDA);
        }
        int viaReceiver = dataflow.functionalReceiverImpl(functional, target);
        if (viaReceiver >= 0) {
            return Resolution.single(viaReceiver, Resolution.Kind.DATAFLOW_LAMBDA);
        }
        Resolution base = resolveVirtual(target);
        if (base.isMultiple()) {
            return base;
        }
        // 1件（宣言のまま／唯一の実装）。本体を持つ候補が無い場合も宣言のままで確定と書く。
        // ここへ来た時点で「どのメソッド参照か」は決まっており、無いのはソース上の実装だけ
        return Resolution.single(base.targets()[0], Resolution.Kind.DATAFLOW_LAMBDA);
    }

    /**
     * 段1: 仮想呼び出しのオーバーライド候補を求める。
     * <pre>
     *  NO_OVERRIDE … オーバーライドしている型が1つも無い → 宣言のまま確定
     *  SINGLE_IMPL … 候補が1つだけ（IFに実装が1つ等） → その実装で確定
     *  CHA         … 候補が複数。ここは低確度
     *  NO_IMPL     … 本体を持つ候補が皆無（ソース外の実装等）。宣言のまま扱う
     *  GENERATED_IMPL:名 … 同上だが、実装がコンパイル時のアノテーション処理で生成される型
     * </pre>
     * 重要: 候補数は「サブタイプ数」ではなく「そのメソッドをオーバーライドしている
     * 宣言の数」。サブクラスが多くてもオーバーライドが1件なら候補は1件のまま。
     */
    private Resolution resolveVirtual(int calleeId) {
        return resolveVirtual(calleeId, null);
    }

    /**
     * {@code super.m()} / {@code X.super.m()} / {@code super::m} で実際に動く本体（JVMS 6.5 の invokespecial:
     * 修飾する型（C 行。{@code super.m()} なら囲む型の親クラス、{@code X.super.m()} なら X）から JVMS 5.4.6 の順で選ぶ）。
     * 書き手が記録した呼び出し先は JDT の束縛で、インターフェースのダイヤモンド（{@code Both extends Top, Mid} で
     * {@code Both.super.hi()}、{@code Y0 implements Top, Mid} の子の {@code super.hi()}）では特定性の低い {@code Top.hi} を
     * 指すことがある（実際に動くのは {@code Mid.hi}。Issue #177）。修飾する型が無ければ（宣言した型と同じ・jar の型）
     * 宣言した型から引き、選べなければ呼び出し先のまま
     */
    private int superTarget(int edgeIndex, int calleeId) {
        String q = graph.qualifierOf(edgeIndex);
        String from = (q == null || q.isEmpty()) ? methods.typeFqn(calleeId) : q;
        int impl = graph.selection().implementationOf(from, calleeId);
        return (impl >= 0) ? impl : calleeId;
    }

    /**
     * そのエッジの、呼び出しを修飾する型（JLS 13.1）。CHA の候補をそこから引いてよいときだけ返し、
     * 宣言した型から引くべきときは null。
     *
     * 実行時に動くのは受け手の実行時のクラスから探した実装で（JLS 15.12.4.4）、受け手の実行時の
     * クラスは修飾する型の部分型である。{@code Plain p; p.greet()} で {@code greet} を宣言した
     * {@code Greeter} の実装のうち、{@code Plain} の部分型でないものは動かない。
     *
     * ただし修飾する型がソースの型のときに限る。ソースに宣言の無い型（jar の型）が修飾する型なら、受け手は
     * その jar の型そのものでもあり、その実装（jar の宣言）は修飾する型から {@code implementationOf} で引いても
     * 見つからない。宣言した型から引けば宣言そのものが候補に入る（多すぎる側に倒す。jar の型を経由した部分型は
     * H 行の 9 列目から数えられるので、数え漏らしが理由ではない。docs/jls-conformance-qa.md の Q38）。
     * 型階層の上で宣言した型の部分型になっていないときも同じ。
     */
    private String usableQualifier(int edgeIndex, int calleeId) {
        String q = graph.qualifierOf(edgeIndex);
        if (q == null || !graph.hierarchy.contains(q)
                || !graph.hierarchy.isSubtypeOf(q, methods.typeFqn(calleeId))) {
            return null;
        }
        return q;
    }

    /** 修飾する型ごとの段 1 の結果（"呼び出し先ID|型"。修飾する型があるエッジは少ないので Map で持つ） */
    private final HashMap<String, Resolution> qualifiedResolutions = new HashMap<>();

    /**
     * {@link #resolveVirtual(int)} の候補を、修飾する型 {@code qualifier} の部分型に限ったもの。
     * null なら宣言した型から引く（従来どおり）。
     *
     * 修飾する型から見た実装（{@code implementationOf(qualifier, …)}。宣言した型から継承したものか、
     * 間の型での上書き）と、その部分型それぞれの実装が候補になる。宣言した型そのものの実装は、
     * 修飾する型が継承していなければ候補に入らない（その型の実行時のインスタンスは受け手になりえない）。
     */
    private Resolution resolveVirtual(int calleeId, String qualifier) {
        if (qualifier == null) {
            return resolveVirtualByDeclaration(calleeId);
        }
        String memoKey = calleeId + "|" + qualifier;
        Resolution known = qualifiedResolutions.get(memoKey);
        if (known != null) {
            return known;
        }
        IntArray cands = new IntArray(4);
        int own = graph.selection().implementationOf(qualifier, calleeId);
        if (own >= 0) {
            cands.add(own);
        }
        for (String sub : graph.hierarchy.transitiveSubtypes(qualifier)) {
            int id = graph.selection().implementationOf(sub, calleeId);
            if (id >= 0) {
                cands.addIfAbsent(id);
            }
        }
        Resolution res = labelCandidates(calleeId, cands);
        qualifiedResolutions.put(memoKey, res);
        return res;
    }

    private Resolution resolveVirtualByDeclaration(int calleeId) {
        if (resolvedByDeclaration == null) {
            resolvedByDeclaration = new Resolution[methods.size()];
        }
        if (resolvedByDeclaration[calleeId] != null) {
            return resolvedByDeclaration[calleeId];
        }

        String declType = methods.typeFqn(calleeId);
        String sig = methods.signature(calleeId);

        IntArray cands = new IntArray(4);
        if (methods.hasBody(calleeId)) {
            cands.add(calleeId);   // 宣言型自身の実装（IFの抽象メソッドは除外される）
        }
        for (String sub : graph.hierarchy.transitiveSubtypes(declType)) {
            // サブタイプ自身の宣言ではなく「そのサブタイプで実際に動く実装」を候補にする。
            // 直接の宣言だけを見ると、次の 2 つを取りこぼす。
            //   (1) 親クラスから継承した実装: abstract class Base { m(){} }、
            //       class C extends Base implements I {} のとき、I.m() の実装は Base.m だが
            //       C#m は宣言されていないので候補が 0 件（実装なし）になっていた
            //   (2) サブインターフェースでの抽象な再宣言: interface B extends A { m(); } は
            //       本体を持たないのに候補に数えられ、実装が 1 件でも CHA（未展開）のままになっていた
            // implementationOf は本体を持つ宣言まで親を辿るので、どちらも正しく扱える
            int id = graph.selection().implementationOf(sub, calleeId);
            if (id >= 0) {
                cands.addIfAbsent(id);
            }
        }

        Resolution res = labelCandidates(calleeId, cands);
        resolvedByDeclaration[calleeId] = res;
        return res;
    }

    /** 段 1 の候補に名前を付ける（{@link #resolveVirtual(int)} の表） */
    private Resolution labelCandidates(int calleeId, IntArray cands) {
        String declType = methods.typeFqn(calleeId);
        if (cands.isEmpty()) {
            // 実装がコンパイル時のアノテーション処理で生成される型（Doma の @Dao 等）は、
            // 生成物がソースに無いだけで「実装が無い」わけではない。両者を混ぜない
            GeneratedImpl generated = GeneratedImpl.of(graph.hierarchy.annotationsOf(declType));
            return (generated == null) ? Resolution.single(calleeId, Resolution.Kind.NO_IMPL)
                    : Resolution.single(calleeId, Resolution.Kind.GENERATED_IMPL, generated.label());
        }
        if (cands.size() == 1) {
            return Resolution.single(cands.get(0),
                    (cands.get(0) == calleeId) ? Resolution.Kind.NO_OVERRIDE : Resolution.Kind.SINGLE_IMPL);
        }
        return new Resolution(cands.toArray(), Resolution.Kind.CHA);
    }

    /**
     * 段5: DIコンテナ（Spring）が実際に注入しうる型だけに候補を絞る。
     *
     * CHAの候補は「宣言型のサブタイプすべて」だが、コンテナが注入するのは
     * Beanとして登録された型だけ。候補のうちBeanが1つだけなら、そのBeanが動く。
     * &#64;Qualifier / &#64;Resource(name) の指定があればBean名でさらに絞る。
     *
     * レシーバが注入点（コンテナが値を入れうるフィールド・引数。{@link #isInjectionPoint}）のときだけ適用する。
     * DIで受け取ったインスタンスは必ずこの形で現れ、それ以外のフィールド・引数・その場で new したレシーバ
     * （段2で解決済み）・static 呼び出しにコンテナの都合を持ち込むと、かえって誤って絞ることになるため。
     *
     * 候補は宣言型のサブタイプから引き直す。Beanクラス自身がそのメソッドを
     * オーバーライドせず、抽象基底クラスから継承している場合、CHAの候補には
     * 基底クラスの宣言しか現れず、Beanかどうかで照合できないため。
     *
     * @param base 段1の結果（CHA＝候補が複数）
     * @param searchFrom 呼び出しを修飾する型（JLS 13.1。{@link #usableQualifier}）。null なら宣言した型。
     *                   段 1 と同じ型から引かないと、段 1 が候補から外した型の Bean に確定してしまう
     * @return 1つに定まったときだけ Resolution。定まらなければ null
     */
    private Resolution springResolution(int edgeIndex, int calleeId, Resolution base, String searchFrom) {
        SpringBeans beans = graph.beans();
        if (!beans.enabled() || !base.isMultiple()) {
            return null;
        }
        if (!isInjectionPoint(edgeIndex, calleeId, beans)) {
            return null;
        }
        int recv = graph.recvNode(edgeIndex);
        String qualifier = (graph.values().kind(recv) == Origin.FIELD)
                ? beans.qualifierOf(graph.values().value(recv)) : null;

        String declType = (searchFrom == null) ? methods.typeFqn(calleeId) : searchFrom;
        IntArray hits = new IntArray(2);
        List<String> types = new ArrayList<>(graph.hierarchy.transitiveSubtypes(declType));
        types.add(declType);
        if (beans.mayBeUndeterminedBean(types)) {
            // 返す具象型の決まらない @Bean メソッドの Bean が、この呼び出しに注入されうる。
            // 分かっている Bean だけで 1 つに決めると、その Bean の実装への呼び出しを黙って落とす
            return null;
        }
        for (String type : types) {
            if (!beans.isBean(type) || (qualifier != null && !beans.hasBeanName(type, qualifier))) {
                continue;
            }
            int id = graph.selection().implementationOf(type, calleeId);
            if (id >= 0) {
                hits.addIfAbsent(id);
            }
        }
        if (hits.size() != 1) {
            return null;   // Beanが無い、または複数。絞れないことより誤って絞ることの方が害が大きい
        }
        return Resolution.single(hits.get(0),
                (qualifier == null) ? Resolution.Kind.SPRING_DI : Resolution.Kind.SPRING_DI_QUALIFIER);
    }

    /**
     * そのエッジのレシーバが、コンテナが値を入れうる注入点か（段 5 で Bean に絞ってよいか）。
     *
     * <ul>
     *   <li>フィールド … 値の表で {@code this} のフィールドと分かり（{@code F:型#名前}）、
     *       {@link SpringBeans#isInjectedField} が注入点と答えるもの</li>
     *   <li>引数 … その呼び出しを書いたメソッドの引数で、{@link SpringBeans#injectsParameters} が
     *       注入点と答えるメソッド（Bean のコンストラクタ・&#64;Autowired 等を付けたメソッド・&#64;Bean メソッド）</li>
     * </ul>
     * 以前はレシーバがフィールドか引数なら何でも絞っていた。Bean でないクラスの static メソッドの引数や、
     * 利用者が {@code new} して渡したフィールドまで唯一の Bean に確定し、実際に渡した実装への呼び出しを
     * 落としていた（docs/spring-di-qa.md の Q5・Q6）
     */
    private boolean isInjectionPoint(int edgeIndex, int calleeId, SpringBeans beans) {
        char recvKind = graph.recvKindOf(edgeIndex);
        if (recvKind != RecvKind.FIELD && recvKind != RecvKind.PARAM) {
            return false;
        }
        int caller = graph.callerOf(edgeIndex);
        if (caller < 0) {
            return false;
        }
        // 引数が注入点になるメソッドか（ラムダの本体の引数は、関数型インターフェースを呼んだ側が渡す）
        boolean injectedParams = !methods.isLambdaBody(caller)
                && beans.injectsParameters(caller, methods.isConstructor(caller), methods.typeFqn(caller),
                        graph.hierarchy);
        if (!dataflow.enabled()) {
            // 値を読まない指定。レシーバがどのフィールド・引数かは値の表にしか無いので、呼び出しを書いた
            // メソッドから判定する（フィールドは、そのメソッドの型か親に注入点のフィールドがあり、読みうるフィールドに
            // ソースが引数でない値を入れるもの（型の当たるもの）が無いとき。引数は、そのメソッドの引数が注入点のとき）。
            // 値を読むときより粗い（docs/spring-di-qa.md の Q5・Q16）
            if (recvKind != RecvKind.FIELD) {
                return injectedParams;
            }
            String callerType = methods.typeFqn(caller);
            String written = graph.qualifierOf(edgeIndex);
            String receiverType = (written == null || written.isEmpty()) ? methods.typeFqn(calleeId) : written;
            return beans.hasInjectedFields(callerType, graph.hierarchy)
                    && !graph.mayReadOwnValuedField(callerType, receiverType);
        }
        int recv = graph.recvNode(edgeIndex);
        ValueStore values = graph.values();
        if (recvKind == RecvKind.FIELD) {
            // ソースが引数でない値を入れるフィールド（初期化子・new の代入など）には、コンテナが入れた値だけが
            // 来るとは言えない（@Autowired(required = false) の既定・コンテナの外で new したインスタンス・
            // 後からの差し替え。docs/spring-di-qa.md の Q15）
            return values.kind(recv) == Origin.FIELD && !graph.isOwnValued(values.value(recv))
                    && beans.isInjectedField(values.value(recv), graph.hierarchy);
        }
        // 引数。本体で書き換えた引数は値が分からない（A: にならない）ので、ここで外れる
        return values.kind(recv) == Origin.PARAM && injectedParams;
    }

    /** 段 5（DI）で絞った結果か。経路で具象型が分かれば、そちらで置き換える（{@link #resolveOnPath}） */
    private static boolean isSpringDi(Resolution res) {
        return res.kind().isSpringDi();
    }

    /**
     * 経路で渡ってきた値の宣言の型（実行時の型の上限。{@link DataflowResolver#boundTypeOf}）で候補を絞る。
     *
     * <p>具象クラスの型で宣言したフィールド・引数を渡しているなら、受け手の実行時の型はその部分型に限られる
     * （JLS 4.10・5.2。消去型の代入互換性は実行時にも保たれる）。そこで、上限の型を修飾する型（JLS 13.1）と同じように
     * 候補の起点にして（{@link #resolveVirtual(int, String)}）、段 1 の候補との交わりを採る。
     * Spring のコンストラクタ注入した具象型のフィールドを、インターフェース型の引数で別のメソッドへ渡す形
     * （Issue #192）がこれで経路ごとに 1 つに定まる。値を追った結果（{@code DATAFLOW_*}）より根拠は弱いので、
     * ラベルは {@link Resolution.Kind#DATAFLOW_DECLARED_TYPE} で言い分ける。
     *
     * <p>絞るのは段 1 の候補が複数のまま（{@code CHA}）か、段 5（DI）で絞ったものだけ。ライブラリ呼び出し規則・拡張・{@code new} した型・
     * リフレクションで集めた候補は、利用者が与えた条件や別の材料で決めたものなので、経路の宣言の型で覆さない
     * （{@link #resolveOnPath} のライブラリ呼び出し規則の扱いと同じ）。段 5 の結論が上限の部分型なら（矛盾しない）そのまま残し、
     * 部分型でなければ（コンテナの Bean でない実装をその経路で渡している）経路の事実を採って上限の候補に置き換える
     * （docs/spring-di-qa.md の Q5）。候補が複数残れば、上限の型を起点に段 5 をもう一度引く（修飾する型と同じ扱い）。
     *
     * <p>上限がソース上に無い型（jar の型）なら部分型を漏れなく数えられないので絞らない（{@link #usableQualifier} と
     * 同じ理由）。上限の部分型に本体を持つ実装が 1 つも無いとき（{@code NO_IMPL}）や、交わりが空になるとき
     * （型階層に載らない jar の型を経由した部分型など）も絞らない（候補を落とさない側）。
     *
     * @return 絞れたら新しい結果。絞れなければ null
     */
    private Resolution narrowByBound(int edgeIndex, int calleeId, Resolution res, DataflowContext ctx) {
        boolean di = isSpringDi(res);
        if (!di && res.kind() != Resolution.Kind.CHA) {
            return null;
        }
        String bound = dataflow.boundTypeOf(graph.recvNode(edgeIndex), ctx);
        if (bound == null || !graph.hierarchy.contains(bound)) {
            return null;
        }
        String qualifier = usableQualifier(edgeIndex, calleeId);
        if (bound.equals((qualifier == null) ? methods.typeFqn(calleeId) : qualifier)) {
            return null;   // 段 1 と同じ型から引くことになる。絞れない
        }
        Resolution viaBound = resolveVirtual(calleeId, bound);
        if (viaBound.kind() == Resolution.Kind.NO_IMPL || viaBound.isGeneratedImpl()) {
            return null;
        }
        // 段 1 の候補（修飾する型の部分型の実装）との交わり。実行時の型は修飾する型と上限の両方の部分型なので、
        // どちらの候補にも入っていないものは動かない。並びは段 1 のまま（出力の行順を変えない）
        int[] kept = intersect(resolveVirtual(calleeId, qualifier).targets(), viaBound.targets());
        if (kept.length == 0) {
            return null;
        }
        if (di) {
            if (contains(kept, res.targets()[0])) {
                return null;   // 段 5 の結論は上限と矛盾しない。そのまま
            }
        } else if (kept.length == res.targets().length) {
            return null;   // 上限で候補が減らない
        }
        if (kept.length == 1) {
            return Resolution.single(kept[0], Resolution.Kind.DATAFLOW_DECLARED_TYPE);
        }
        Resolution narrowed = new Resolution(kept, Resolution.Kind.CHA);
        Resolution viaDi = springResolution(edgeIndex, calleeId, narrowed, bound);
        return (viaDi != null) ? viaDi : narrowed;
    }

    /** {@code a} の並びのまま、{@code b} にもあるものだけ */
    private static int[] intersect(int[] a, int[] b) {
        IntArray out = new IntArray(a.length);
        for (int x : a) {
            if (contains(b, x)) {
                out.add(x);
            }
        }
        return out.toArray();
    }

    private static boolean contains(int[] a, int x) {
        for (int y : a) {
            if (y == x) {
                return true;
            }
        }
        return false;
    }

    /**
     * ライブラリ呼び出し規則（種類 C）で具象型が決まるか見る。決まらなければ null。
     *
     * <p>ファクトリ＋キーの行（C-3）は、レシーバの出所がファクトリの戻り値なら、そこに載っている
     * 実引数の値で引く。フェーズAの証拠採取は要らない（{@link TypeRules} の「C-3 のキーは
     * どこから来るか」）。
     *
     * <p>{@code ctx} が null なら経路に依存しない分だけを決める（{@link #resolve} から）。
     * 経路が分かってからの呼び出し（{@link #resolveOnPath}）では、呼び出し元から引数で渡ってきた
     * キーも値まで辿れる。
     *
     * <p>右辺の型を 1 つも採用できないとき（その型にも親にもその本体が無い）は候補を落として
     * CHA に戻す。ここで警告は出さず、解析の最後に {@link RuleUsage} がまとめて挙げる
     * （エッジごとに呼ばれるので、その場で出すと同じ行の警告が何度も並ぶ）。
     */
    private Resolution askTypeRules(int edgeIndex, int calleeId, DataflowContext ctx) {
        if (typeRules.isEmpty()) {
            return null;
        }
        // 引く順番は C-3（ファクトリ＋キー）→ C-2（型＋メソッド）→ C-1（型）。狭いほうが先
        TypeRules.Rule rule = dataflow.enabled()
                ? typeRules.matchFactory(graph.recvNode(edgeIndex), dataflow, ctx) : null;
        if (rule == null) {
            rule = typeRules.matchFor(methods.typeFqn(calleeId), methods.signature(calleeId));
        }
        if (rule == null) {
            return null;
        }
        String sig = methods.signature(calleeId);
        IntArray ids = new IntArray(rule.candidates().length);
        for (String fqn : rule.candidates()) {
            // 規則が指す型が自分で宣言していない（親から継承した）実装も拾う。拡張と同じ扱い
            int id = graph.selection().implementationOf(fqn, calleeId);
            if (id >= 0) {
                ids.addIfAbsent(id);
            }
        }
        if (ids.isEmpty()) {
            return null;
        }
        typeRules.usage().markApplied(rule.row());
        return new Resolution(ids.toArray(), Resolution.Kind.CALL_RULE);
    }

    /**
     * 拡張（フェーズB）に候補を尋ねる。
     *
     * @param staticBoundOnly true なら appliesToStaticBound() が true の拡張だけに尋ねる
     * @return 解決できた場合のみ Resolution。できなければ null
     */
    private Resolution askProviders(int edgeIndex, int calleeId, boolean staticBoundOnly,
                                    DataflowContext ctx) {
        if (providers.isEmpty()) {
            return null;
        }
        List<Hint> hints = hintsFor(edgeIndex, ctx);
        String declType = methods.typeFqn(calleeId);
        String sig = methods.signature(calleeId);

        for (TypeCandidateProvider provider : providers) {
            if (staticBoundOnly && !provider.appliesToStaticBound()) {
                continue;
            }
            String[] candidates;
            try {
                candidates = provider.candidates(declType, sig, hints);
            } catch (RuntimeException e) {
                Log.warn(Messages.format("graph.provider.failed", provider.getClass().getName(), e));
                continue;
            }
            if (candidates == null || candidates.length == 0) {
                continue;
            }
            IntArray ids = new IntArray(candidates.length);
            for (String c : candidates) {
                // 拡張が返した型が自分で宣言していない（親から継承した）実装も拾う。
                // 宣言だけを引くと、継承しているだけの型を返した拡張が黙って効かなくなる。
                // 単純名で返されたものは FQN に直す（1 件に定まるときだけ。TypeNames）
                int id = graph.selection().implementationOf(graph.typeNames().toFqn(c), calleeId);
                if (id >= 0) {
                    ids.addIfAbsent(id);
                } else {
                    warnUnusableCandidate(provider, c, sig);
                }
            }
            if (!ids.isEmpty()) {
                return new Resolution(ids.toArray(), Resolution.Kind.PROVIDER, provider.label());
            }
        }
        return null;
    }

    /** キーの種別（{@link FactoryCalls}）を、拡張へ渡す証拠の種別に直す */
    private static String hintKindOf(char keyKind) {
        return switch (keyKind) {
            case Origin.CONST -> Hint.KIND_FACTORY_CONST;
            case Origin.CLASS -> Hint.KIND_FACTORY_CLASS;
            default -> Hint.KIND_FACTORY_KEY;
        };
    }

    /**
     * 拡張に渡す証拠。
     *
     * <p>キャッシュに載っている組み込みの証拠（C 行・U 行の hints 列。{@code NEW}）に加えて、<b>ファクトリに
     * 渡されたキーをデータフローから読んで足す</b>。キーは値グラフに載っているので、
     * 呼び出し箇所を走査し直す必要が無い（ライブラリ呼び出し規則の種類 C と同じ読み口。{@link FactoryCalls}）。
     *
     * <p>「どのファクトリから来た値か」も {@link Hint#KIND_FACTORY} で渡すので、同じ型を返す
     * ファクトリが複数あって規則が違う場合も、拡張の中だけで場合分けできる。
     *
     * <p>同じ証拠が既に並んでいれば足さない（同じものが 2 つ並ばないように）。
     */
    private List<Hint> hintsFor(int edgeIndex, DataflowContext ctx) {
        List<Hint> stored = graph.hintsOf(edgeIndex);
        if (!dataflow.enabled()) {
            return stored;
        }
        List<FactoryCalls.Key> keys = FactoryCalls.keysOf(graph.recvNode(edgeIndex), dataflow, ctx);
        if (keys.isEmpty()) {
            return stored;
        }
        List<Hint> all = new ArrayList<>(stored.size() + keys.size() + 1);
        all.addAll(stored);
        addIfAbsent(all, new Hint(Hint.KIND_FACTORY, keys.get(0).typeAndName()));
        for (FactoryCalls.Key key : keys) {
            addIfAbsent(all, new Hint(hintKindOf(key.kind()), key.key()));
        }
        return all;
    }

    private static void addIfAbsent(List<Hint> hints, Hint hint) {
        if (!hints.contains(hint)) {
            hints.add(hint);
        }
    }

    /**
     * 拡張が返した候補を採用できなかったことを知らせる（同じものは 1 回だけ）。
     *
     * 採用できないのは、その型（と親）にそのシグネチャの本体が無いとき。FQN の打ち間違い、
     * 解析対象外の型、シグネチャ違いが原因になる。候補を落とすだけなので呼び出しは漏れないが、
     * 黙って CHA に戻ると「対応表を書いたのに効いていない」ことに気づけない。
     * エッジごとに呼ばれるので、同じ候補で何度も出さないよう記録しておく。
     */
    private void warnUnusableCandidate(TypeCandidateProvider provider, String fqn, String sig) {
        if (!warnedCandidates.add(provider.label() + "\t" + fqn + "#" + sig)) {
            return;
        }
        List<String> conflicts = graph.typeNames().ambiguousCandidates(fqn);
        if (!conflicts.isEmpty()) {
            // 単純名が複数の型に当たる。どちらかに決めると誤った型へ静かに解決するので使わない
            Log.warn(Messages.format("graph.provider.ambiguous", fqn, conflicts.size(),
                    String.join(" / ", conflicts), provider.getClass().getName()));
            return;
        }
        Log.warn(Messages.format("graph.provider.unusable", fqn, sig,
                provider.getClass().getName(), provider.label()));
    }

    // ------------------------------------------------------------
    // 解決後のグラフの集計
    // ------------------------------------------------------------

    /**
     * 入次数を数える。
     *
     * 重要: 宣言型の呼び出し先ではなく「解決後の候補」に対して数える。
     * そうしないと、IF経由でしか呼ばれない実装クラス（DAO実装など）が
     * すべて入次数0となり、真の入口と区別がつかなくなる。
     */
    public int[] inDegrees() {
        if (inDegree != null) {
            return inDegree;
        }
        inDegree = new int[methods.size()];
        for (int caller = 0; caller < methods.size(); caller++) {
            for (int e = graph.edgeStart(caller); e < graph.edgeEnd(caller); e++) {
                // 規則で呼び戻される側も「呼ばれている」。ここで数えないと
                // Thread で起動する Runnable の run が ENTRY_CANDIDATE に混ざる
                forEachTarget(e, EdgeTargets.RESOLVED_AND_CALLBACKS, t -> inDegree[t]++);
            }
        }
        return inDegree;
    }

    /** 起点集合から解決後のエッジを辿って到達できるメソッドに印を付ける */
    public boolean[] reachableFrom(int[] roots) {
        boolean[] seen = new boolean[methods.size()];
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        for (int r : roots) {
            if (!seen[r]) {
                seen[r] = true;
                queue.add(r);
            }
        }
        while (!queue.isEmpty()) {
            int cur = queue.poll();
            for (int e = graph.edgeStart(cur); e < graph.edgeEnd(cur); e++) {
                forEachTarget(e, EdgeTargets.RESOLVED_AND_CALLBACKS, t -> {
                    if (!seen[t]) {
                        seen[t] = true;
                        queue.add(t);
                    }
                });
            }
        }
        return seen;
    }

    /**
     * 「解決済みの辺」として辿る相手の集合。経路に依らない解決（{@link #resolve}）を辿る場所は、
     * どの集合を辿るかをここから選ぶ（{@link #forEachTarget}）。
     *
     * <p>辿る場所と集合の対応（場所ごとに辿り方を書いていたころは、規則で呼び戻される側を数える場所と
     * 数えない場所の違いが、読み比べないと分からなかった）:
     * <pre>
     *  入次数・到達の判定（{@link #inDegrees}・{@link #reachableFrom}） … RESOLVED_AND_CALLBACKS
     *  ワークスペースの範囲（{@link WorkspaceScope#callers}）             … 転置索引（RESOLVED）に CALLBACKS を足して同じ集合にする
     *  転置索引（{@link InboundIndex#build}。解析サーバーの呼び出し元の木）   … RESOLVED
     *  解析サーバーの呼び出し先の木（jche.server.CallTree）                  … RESOLVED
     * </pre>
     * call-hierarchy.csv の行を作る側（jche.report.StreamingTreeWalker）は、経路の情報を使い（{@link #resolveOnPath}）、
     * 行ごとに解決結果と規則そのものが要るので、{@link #resolveOnPath} と {@link #callbackTargets} を直接呼ぶ。
     * 辿る相手は RESOLVED_AND_CALLBACKS と同じ考え方（経路で絞れたぶんだけ狭い）。
     *
     * <p>解析サーバーの 2 つが規則で呼び戻される側を辿らないのは、今の作りがそうだというだけで、望んでそうしている
     * わけではない（CSV には出る行が IDE の木に出ない）。そろえると木の行が増えて test/server の期待が変わるので、
     * 別の変更として扱う（docs/resolution-kind-qa.md の Q6）。
     */
    public enum EdgeTargets {
        /** 解決した呼び出し先だけ */
        RESOLVED(true, false),
        /** 解決した呼び出し先と、ライブラリ呼び出し規則で呼び戻される側 */
        RESOLVED_AND_CALLBACKS(true, true),
        /** ライブラリ呼び出し規則で呼び戻される側だけ */
        CALLBACKS(false, true);

        private final boolean resolved;
        private final boolean callbacks;

        EdgeTargets(boolean resolved, boolean callbacks) {
            this.resolved = resolved;
            this.callbacks = callbacks;
        }
    }

    /**
     * その辺から辿る相手（経路に依らない解決）を、解決した呼び出し先 → 規則で呼び戻される側の順に渡す。
     * 同じ相手が 2 度渡ることがある（呼び出し先でもあり、呼び戻される側でもある）
     */
    public void forEachTarget(int edgeIndex, EdgeTargets which, IntConsumer action) {
        if (which.resolved) {
            for (int t : resolve(edgeIndex).targets()) {
                action.accept(t);
            }
        }
        if (which.callbacks) {
            for (CallbackRules.Match m : callbackTargets(edgeIndex, null)) {
                action.accept(m.target());
            }
        }
    }
}
