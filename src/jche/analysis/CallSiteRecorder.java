// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

import java.util.List;

import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.ClassInstanceCreation;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.Expression;
import org.eclipse.jdt.core.dom.FieldAccess;
import org.eclipse.jdt.core.dom.IBinding;
import org.eclipse.jdt.core.dom.IMethodBinding;
import org.eclipse.jdt.core.dom.ITypeBinding;
import org.eclipse.jdt.core.dom.IVariableBinding;
import org.eclipse.jdt.core.dom.ImportDeclaration;
import org.eclipse.jdt.core.dom.MethodInvocation;
import org.eclipse.jdt.core.dom.Modifier;
import org.eclipse.jdt.core.dom.QualifiedName;
import org.eclipse.jdt.core.dom.SimpleName;
import org.eclipse.jdt.core.dom.SuperMethodInvocation;
import org.eclipse.jdt.core.dom.ThisExpression;

import jche.cache.CallEdgeFact;
import jche.cache.CallSiteValues;
import jche.cache.FileAnalysis;
import jche.cache.Guard;
import jche.cache.MethodRef;
import jche.cache.ModifierTokens;
import jche.cache.RecvKind;
import jche.cache.UnresolvedCallFact;

/**
 * 呼び出し箇所（C行・U行）とその値（{@link CallSiteValues}）を記録する。
 * 呼び出し元のスタックは {@link FactVisitor} が持ち、ここには「今の呼び出し元」を渡してもらう。
 *
 * <p>{@code out.callSites} に 1 件積むたびに {@code out.callSiteValues} にも必ず 1 件積む
 * （同じ位置どうしが組になり、キャッシュでは 1 行に書かれる）。
 */
final class CallSiteRecorder {

    private final CompilationUnit cu;
    private final FileAnalysis out;
    private final BindingNames names;
    private final GuardCollector guards;
    /**
     * 単一型インポートの「単純名 -> FQN」。{@link #externalGuessRef} 用に、
     * このファイルで最初に必要になったときだけ作る（インポートが無いファイルでは作らない）
     */
    private java.util.Map<String, String> singleTypeImports;

    CallSiteRecorder(CompilationUnit cu, FileAnalysis out, BindingNames names,
                     GuardCollector guards) {
        this.cu = cu;
        this.out = out;
        this.names = names;
        this.guards = guards;
    }

    /**
     * 呼び出し箇所の行。javac は {@code メソッド呼び出し} の行を「{@code (} のある行」にする（JVM のスタックトレースの行）ので、
     * 複数行にまたがる連鎖 {@code a\n.b()\n.c()} の {@code c} は式の先頭（{@code a} の行）ではなく {@code c} の行にする。
     * 式の先頭にすると、連鎖の呼び出しが全部同じ行になり、貼り付けたスタックトレースとも合わない。
     * AST に {@code (} のノードは無いので名前の末尾の位置で代える（{@code .c\n()} のような書き方でだけ 1 行ずれる）。
     * {@code new} とコンストラクタ呼び出し（{@code this(...)} / {@code super(...)}）は javac も式の先頭の行なので、そのまま
     */
    private int lineOf(ASTNode node) {
        SimpleName name = (node instanceof MethodInvocation call) ? call.getName()
                : (node instanceof SuperMethodInvocation call) ? call.getName()
                : null;
        return (name == null)
                ? cu.getLineNumber(node.getStartPosition())
                : cu.getLineNumber(name.getStartPosition() + name.getLength());
    }

    /**
     * 呼び出し箇所を1件記録する。
     *
     * 解決できれば C 行（呼び出し元ごとに1本）。解決できなければ U 行に、
     * 理由コードと import から推定した候補（{@link #externalGuessRef}）を事実として残す。
     * 候補をエッジとして採用するかは読み手（jche.graph.CallGraphBuilder）が決める。
     *
     * @param guessSource 候補を推定する元の呼び出し式。<b>解決に失敗したときだけ</b>使うので、
     *                    推定そのものもここまで遅らせる（呼び出しの大半は解決できるため、
     *                    先に求めておくと、使われない推定をすべての呼び出しぶん行うことになる）。
     *                    推定の対象でない形（new・super 呼び出し・メソッド参照）では null
     */
    void record(List<MethodRef> callers, int lambdaDepth, IMethodBinding binding, ASTNode node,
                String displayName, String calleeMods, String recvKey, char recvKind,
                MethodInvocation guessSource, CallValues values) {
        record(callers, lambdaDepth, binding, node, displayName, calleeMods, recvKey, recvKind,
                guessSource, values, "");
    }

    /**
     * {@link #record} に、呼び出しを修飾する型（JLS 13.1。{@link #qualifierOf} で求める）を添えたもの。
     * 宣言した型と同じなら空文字列を渡す。
     */
    void record(List<MethodRef> callers, int lambdaDepth, IMethodBinding binding, ASTNode node,
                String displayName, String calleeMods, String recvKey, char recvKind,
                MethodInvocation guessSource, CallValues values, String qualifier) {
        int line = lineOf(node);
        // 呼び出し先の throws の型（検査例外かどうかで、呼び出し側のエラーが変わる）
        names.noteThrownTypes(binding);
        // 呼び出し箇所を囲む条件分岐（その経路で呼ばれないと言い切れるかは読み手が判断する）
        List<Guard.Atom> guard = guards.guardOf(node);
        if (callers == null) {
            // 呼び出し元の型・コンストラクタ自体を特定できないケース
            // （型のバインディング解決に失敗した等）
            out.callSites.add(new UnresolvedCallFact(line, null, displayName,
                    UnresolvedCallFact.CALLER_UNRESOLVED, "", recvKind, lambdaDepth));
            addValues(values, recvKey, guard);
            return;
        }
        MethodRef callee = names.toRef(binding);
        if (callee == null) {
            // 呼び出し先の型解決に失敗したケース。呼び出し元ごとに1件残す
            // （C行と同じく、初期化子の中なら根のコンストラクタそれぞれに属する）
            String externalGuess = (guessSource == null) ? null : externalGuessRef(guessSource);
            for (MethodRef caller : callers) {
                out.callSites.add(new UnresolvedCallFact(line, caller, displayName,
                        UnresolvedCallFact.BINDING_FAILED, externalGuess, recvKind, lambdaDepth));
                addValues(values, recvKey, guard);
            }
            return;
        }
        // クラスファイルのメソッド参照が持つディスクリプタ（出力の descriptor 列）。呼び出し先の宣言で決まる。
        // シグネチャ多相のメソッド（JLS 15.12.3）だけは呼び出し箇所ごとに違うので、その印を付けて読み手に知らせる
        String descriptor = BindingNames.descriptorOf(binding, node);
        if (BindingNames.isSignaturePolymorphic(binding)) {
            calleeMods = ModifierTokens.with(calleeMods, ModifierTokens.SITE_DESCRIPTOR);
        }
        // 呼び出し元が複数（インスタンス初期化子等）でも全件をエッジにする。
        // 実際にコンパイル後それぞれから1回ずつ呼ばれるため、これは近似ではない
        for (MethodRef caller : callers) {
            out.callSites.add(new CallEdgeFact(caller, callee, line, calleeMods,
                    recvKind, lambdaDepth, qualifier, descriptor));
            addValues(values, recvKey, guard);
        }
    }

    /**
     * 呼び出しを修飾する型（JLS 13.1 の qualifying class or interface）。呼び出し先を宣言した型と
     * 同じ・private のメソッド・コンストラクタ・求められないときは空文字列。
     *
     * javac はこの型でメソッドを参照し、実行時に動くのは受け手の実行時のクラスから探した実装である
     * （JLS 15.12.4.4）。受け手の実行時のクラスはこの型の部分型なので、宣言した型の部分型のうち
     * この型の部分型でないもの（{@code Plain p; p.greet()} で {@code greet} を宣言した {@code Greeter} の、
     * {@code Plain} と無関係な実装）は動かない。読み手はここから CHA の候補を引く。
     *
     * <ul>
     *   <li>{@code 式.m()} / {@code 式::m} … 式のコンパイル時の型の消去（交差型なら最初の型）</li>
     *   <li>{@code 型名::m} … その型の消去</li>
     *   <li>{@code m()}（単純名）… m をメンバに持つ、最も内側の囲む型（{@code enclosingForSimpleName}）。
     *       static インポートした m なら、インポート宣言に書いた型</li>
     * </ul>
     * static のメソッドにも付ける（{@code Sub.util()} で親 {@code Base} の util を呼ぶと、javac の invokestatic の
     * 所有型は {@code Sub}）。動くメソッドは変わらないが、出力の invoked-method 列を書いたとおりにするため。
     * 宣言した型が {@code java.lang.Object} のときは JLS 13.1 の通り Object なので空。
     *
     * @param qualifying JLS 13.1 の規則で選んだ型（消去前でよい）。null なら空
     */
    String qualifierOf(IMethodBinding b, ITypeBinding qualifying) {
        if (b == null || qualifying == null) {
            return "";
        }
        IMethodBinding decl = b.getMethodDeclaration();
        if (decl == null || decl.isConstructor() || Modifier.isPrivate(decl.getModifiers())) {
            return "";
        }
        if (BindingNames.isArrayClone(decl) && qualifying.isArray()) {
            // 配列の clone() だけは、javac が配列の型でメソッドを参照する（invokevirtual [I.clone）。JLS 10.7
            return arrayTypeName(qualifying);
        }
        ITypeBinding declaring = decl.getDeclaringClass();
        if (declaring == null || "java.lang.Object".equals(declaring.getErasure().getQualifiedName())) {
            return "";
        }
        ITypeBinding q = erasedQualifying(qualifying, declaring);
        if (q == null || q.isArray() || q.isPrimitive() || q.isNullType()) {
            return "";
        }
        String name = names.typeNameOf(q);
        String declName = names.typeNameOf(declaring.getErasure());
        return (name == null || name.equals(declName)) ? "" : name;
    }

    /**
     * 修飾する型の消去。交差型は最初の型、型変数は左端の境界（JLS 4.6）。ただし型変数・交差型・ワイルドカードの
     * 受け手で、その消去が呼び出し先を宣言した型の部分型でないとき（{@code <X extends A & I>} の {@code x.im()} で
     * im が I のメソッド）は、宣言した型にする。javac は受け手を宣言した型へキャストしてから呼ぶ
     * （checkcast I; invokeinterface I.im）ので、クラスファイルのメソッド参照も宣言した型になる
     */
    static ITypeBinding erasedQualifying(ITypeBinding qualifying, ITypeBinding declaring) {
        ITypeBinding q = qualifying;
        boolean bounded = q.isTypeVariable() || q.isIntersectionType() || q.isCapture() || q.isWildcardType();
        if (q.isIntersectionType() && q.getTypeBounds().length > 0) {
            q = q.getTypeBounds()[0];
        }
        q = q.getErasure();
        if (bounded && q != null && !isSubtype(q, declaring.getErasure())) {
            return declaring.getErasure();
        }
        return q;
    }

    /** 配列の型の名前（{@code int[]}・{@code java.lang.String[][]}）。要素の型の名前が取れなければ空 */
    private String arrayTypeName(ITypeBinding array) {
        ITypeBinding element = array.getElementType();
        String name = (element == null) ? null
                : element.isPrimitive() ? element.getName() : names.typeNameOf(element.getErasure());
        return (name == null) ? "" : name + "[]".repeat(array.getDimensions());
    }

    /**
     * 単純名の呼び出し {@code m()} を修飾する型: m をメンバに持つ（宣言か継承で）、最も内側の囲む型
     * （JLS 13.1）。見つからなければ null。{@code node} から親をたどって型の宣言を探す
     */
    static ITypeBinding enclosingForSimpleName(ASTNode node, IMethodBinding b) {
        IMethodBinding decl = (b == null) ? null : b.getMethodDeclaration();
        ITypeBinding declaring = (decl == null) ? null : decl.getDeclaringClass();
        if (declaring == null) {
            return null;
        }
        for (ASTNode n = node.getParent(); n != null; n = n.getParent()) {
            ITypeBinding t = null;
            if (n instanceof org.eclipse.jdt.core.dom.AbstractTypeDeclaration td) {
                t = td.resolveBinding();
            } else if (n instanceof org.eclipse.jdt.core.dom.AnonymousClassDeclaration ac) {
                t = ac.resolveBinding();
            }
            if (t != null && isSubtype(t, declaring.getErasure())) {
                return t;
            }
        }
        return Modifier.isStatic(decl.getModifiers()) ? staticImportTypeOf(node, decl, declaring) : null;
    }

    /**
     * static インポートした static メソッドの単純名の呼び出しを修飾する型: インポート宣言に書いた型。
     * {@code import static p.Sub.m;} / {@code import static p.Sub.*;} で親 {@code Base} の {@code m} を呼ぶと、
     * javac は {@code Sub.m} を参照する（JLS 13.1 は囲む型のメンバでない単純名を定めていない）。
     * 名指しのインポート（JLS 7.5.3）がオンデマンド（JLS 7.5.4）を隠すので先に見る。見つからなければ null
     * （呼び出し先を宣言した型で書く）
     */
    private static ITypeBinding staticImportTypeOf(ASTNode node, IMethodBinding decl, ITypeBinding declaring) {
        if (!(node.getRoot() instanceof CompilationUnit cu)) {
            return null;
        }
        ITypeBinding onDemand = null;
        for (Object o : cu.imports()) {
            ImportDeclaration imp = (ImportDeclaration) o;
            if (!imp.isStatic()) {
                continue;
            }
            if (imp.isOnDemand()) {
                if (onDemand == null && imp.getName().resolveBinding() instanceof ITypeBinding t
                        && isSubtype(t, declaring.getErasure())) {
                    onDemand = t;
                }
            } else if (imp.getName() instanceof QualifiedName qn
                    && qn.getName().getIdentifier().equals(decl.getName())
                    && qn.getQualifier().resolveBinding() instanceof ITypeBinding t
                    && isSubtype(t, declaring.getErasure())) {
                return t;
            }
        }
        return onDemand;
    }

    /**
     * {@code super.m()} / {@code X.super.m()} / {@code super::m} を修飾する型（JLS 13.1）。
     * {@code X} がインターフェースなら X。{@code X} がクラス（{@code Outer.super.m()}）なら X の親クラス。
     * 修飾が無ければ、その式を囲む最も内側の型（匿名クラスを含む）の親クラス。求められなければ null。
     * 読み手はこの型から実際に動く実装を選び直す（JVMS 6.5 の invokespecial。{@code C = 直接の親クラス}
     * か名指しのインターフェース）
     */
    static ITypeBinding superQualifierOf(ASTNode node, org.eclipse.jdt.core.dom.Name qualifier) {
        if (qualifier != null) {
            IBinding qb = qualifier.resolveBinding();
            if (!(qb instanceof ITypeBinding qt)) {
                return null;
            }
            return qt.isInterface() ? qt : qt.getSuperclass();
        }
        for (ASTNode n = node.getParent(); n != null; n = n.getParent()) {
            if (n instanceof org.eclipse.jdt.core.dom.AbstractTypeDeclaration td) {
                ITypeBinding t = td.resolveBinding();
                return (t == null) ? null : t.getSuperclass();
            }
            if (n instanceof org.eclipse.jdt.core.dom.AnonymousClassDeclaration ac) {
                ITypeBinding t = ac.resolveBinding();
                return (t == null) ? null : t.getSuperclass();
            }
        }
        return null;
    }

    /** {@code type}（の消去）が {@code ancestor}（消去した型）かその部分型か。バインディングの親型をたどる */
    private static boolean isSubtype(ITypeBinding type, ITypeBinding ancestor) {
        java.util.ArrayDeque<ITypeBinding> queue = new java.util.ArrayDeque<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        queue.add(type);
        String target = ancestor.getKey();
        while (!queue.isEmpty()) {
            ITypeBinding t = queue.poll().getErasure();
            if (t == null || !seen.add(t.getKey())) {
                continue;
            }
            if (t.getKey().equals(target)) {
                return true;
            }
            if (t.getSuperclass() != null) {
                queue.add(t.getSuperclass());
            }
            for (ITypeBinding i : t.getInterfaces()) {
                queue.add(i);
            }
        }
        return false;
    }

    /**
     * こちらで作ったメソッド（ラムダの合成メソッド）への辺を1本記録する。
     *
     * 呼び出し先がバインディングではなく合成した {@link MethodRef} なので
     * {@link #record} は通せないが、呼び出し箇所と値の1対1（同じ数・同じ順）は
     * 1 行に組にして書く前提なので、値が無くても {@link #addValues} は必ず通す。
     */
    void recordSynthetic(List<MethodRef> callers, MethodRef callee, ASTNode node,
                         String calleeMods, char recvKind, int lambdaDepth) {
        if (callers == null) {
            // 呼び出し元を特定できないなら辺にしない。根の無い辺は階層に出ない
            // （特定できない場合の空リストは、下のループが0回になることで同じ結果になる）
            return;
        }
        recordSyntheticAt(callers, callee, lineOf(node), calleeMods, recvKind, lambdaDepth,
                guards.guardOf(node));
    }

    /**
     * ソースに対応するASTノードが無い辺を1本記録する（暗黙の {@code super()} など）。
     *
     * 行だけを渡すのは、合成した宣言（暗黙のデフォルトコンストラクタ）から張る辺には
     * 対応するノードが無いため。暗黙の {@code super()} は条件（guard）も持たない（空を渡す）。
     * コンストラクタ本体の先頭で必ず実行される呼び出しなので、囲む分岐はありえない（JLS 8.8.7）。
     */
    void recordSyntheticAt(List<MethodRef> callers, MethodRef callee, int line,
                           String calleeMods, char recvKind, int lambdaDepth, List<Guard.Atom> guard) {
        if (callers == null) {
            return;
        }
        for (MethodRef caller : callers) {
            out.callSites.add(new CallEdgeFact(caller, callee, line, calleeMods,
                    recvKind, lambdaDepth, "", ""));
            addValues(CallValues.NONE, "", guard);
        }
    }

    /**
     * 呼び出し箇所の値を1件積む。{@code out.callSites} に1行積むたびに必ず1件積むので、
     * 呼び出し箇所と値は同じ数・同じ順で並ぶ（書き手が同じ位置どうしを 1 行にする）。
     */
    private void addValues(CallValues values, String recvKey, List<Guard.Atom> guard) {
        out.callSiteValues.add(new CallSiteValues(values.recvNode(), values.argNodes(), recvKey, guard));
    }

    /**
     * バインディング解決が完全に失敗した場合の最後の手段。
     * レシーバの単純名が、このファイルの単一型インポート（{@code import a.b.C;}）と
     * 一致すれば、そのFQNを候補として返す。あくまでソース上のテキストからの
     * 推定であり、JDTによる検証済みの型解決ではない
     * （メンバの実在・オーバーロードの妥当性までは確認できない）。
     * ワイルドカードimport・static import・型不明のレシーバでは使わない。
     */
    private String externalGuessRef(MethodInvocation n) {
        if (!(n.getExpression() instanceof SimpleName recv)) {
            return null;
        }
        return singleTypeImports().get(recv.getIdentifier());
    }

    /**
     * 単一型インポートを単純名で引ける表にして1回だけ作る。
     *
     * 以前は呼び出し1件ごとに import 文を先頭から走査し、比較のたびに {@code "." + 単純名} の
     * 文字列を作っていた。インポートも呼び出しも多いファイルでは、その掛け算ぶんの手間になる。
     * 同じ単純名のインポートが2つある（コンパイルの通らないソース）場合は、
     * 走査していたときと同じく<b>先に書かれている方</b>を残す。
     */
    private java.util.Map<String, String> singleTypeImports() {
        if (singleTypeImports != null) {
            return singleTypeImports;
        }
        java.util.Map<String, String> map = new java.util.HashMap<>();
        for (Object o : cu.imports()) {
            ImportDeclaration imp = (ImportDeclaration) o;
            if (imp.isOnDemand() || imp.isStatic()) {
                continue;
            }
            String name = imp.getName().getFullyQualifiedName();
            map.putIfAbsent(name.substring(name.lastIndexOf('.') + 1), name);
        }
        singleTypeImports = map;
        return map;
    }

    /**
     * 呼び出し先（宣言側）の修飾子（事実）。静的束縛かどうかの判定は
     * 読み手が行う（jche.graph.BindKind）。
     * 宣言クラスが final なら finalclass を足す（サブクラスを作れない＝オーバーライド不能）
     */
    static String targetModsOf(IMethodBinding b) {
        if (b == null) {
            return "";
        }
        IMethodBinding decl = b.getMethodDeclaration();
        if (decl == null) {
            decl = b;
        }
        String mods = BindingNames.modifiersOf(decl.getModifiers());
        ITypeBinding owner = decl.getDeclaringClass();
        if (owner != null && Modifier.isFinal(owner.getModifiers())) {
            mods = ModifierTokens.with(mods, ModifierTokens.FINAL_CLASS);
        }
        return mods;
    }

    /**
     * {@link #targetModsOf} に、呼び出しを修飾する型（JLS 13.1）がインターフェースである事実
     * （{@link ModifierTokens#VIA_INTERFACE}）を足したもの。javac はその呼び出しを invokeinterface にする。
     *
     * <p>修飾する型の決め方は {@link #qualifierOf} と同じ（交差型は最初の型・{@code java.lang.Object} が宣言した
     * メソッドは Object）。式の型が配列・求められないときは、呼び出し先を宣言した型で見る。static のメソッド
     * （invokestatic）とコンストラクタには付けない。private のメソッドにも付ける（Java 11 以降の javac は、
     * インターフェースの private メソッドの呼び出しを invokeinterface にする）
     *
     * @param qualifying JLS 13.1 の規則で選んだ型（消去前でよい）。null なら呼び出し先を宣言した型
     */
    static String callModsOf(IMethodBinding b, ITypeBinding qualifying) {
        String mods = targetModsOf(b);
        IMethodBinding decl = (b == null) ? null : b.getMethodDeclaration();
        if (decl == null || decl.isConstructor() || Modifier.isStatic(decl.getModifiers())) {
            return mods;
        }
        ITypeBinding declaring = decl.getDeclaringClass();
        if (declaring == null || "java.lang.Object".equals(declaring.getErasure().getQualifiedName())) {
            return mods;
        }
        ITypeBinding q = (qualifying == null) ? null : erasedQualifying(qualifying, declaring);
        if (q == null || q.isArray() || q.isPrimitive() || q.isNullType() || Modifier.isPrivate(decl.getModifiers())) {
            q = declaring;
        }
        return q.isInterface() ? ModifierTokens.with(mods, ModifierTokens.VIA_INTERFACE) : mods;
    }

    /** super.m() / super::m の呼び出し先。super 経由である事実を足す */
    static String superMods(IMethodBinding b) {
        return ModifierTokens.with(targetModsOf(b), ModifierTokens.SUPER);
    }

    /**
     * レシーバの識別キー（{@link HintKeys#ofReceiver}）。変数でなければ空。
     * new の証拠（{@link FileAnalysis#hints}）を呼び出し箇所に結びつけるためだけに使い、キャッシュには書かない
     */
    static String recvKeyOf(Expression ex) {
        return HintKeys.ofReceiver(ex);
    }

    /**
     * レシーバがどこから来たかを判定する（{@link RecvKind}）。
     *
     * CHAで実装を絞れなかったときに「なぜ絞れないのか」を出力へ載せるため。
     * 例: 戻り値ならファクトリメソッド、引数ならメソッド外から渡されている、
     * という具合に、利用者が次に何を調べるべきかが変わる。
     */
    static char recvKindOf(Expression ex) {
        if (ex == null) {
            return RecvKind.THIS;
        }
        // this.m() も同じオブジェクトへの呼び出し。読み手はレシーバが this の呼び出しでだけ、今のオブジェクトの
        // コンストラクタ実引数を呼び出し先へ引き継ぐ（jche.report.StreamingTreeWalker の bindConstructorArguments）。
        // Outer.this.m() は別のインスタンスなので含めない
        if (ex instanceof ThisExpression t && t.getQualifier() == null) {
            return RecvKind.THIS;
        }
        if (ex instanceof MethodInvocation) {
            return RecvKind.RETURN;
        }
        if (ex instanceof ClassInstanceCreation) {
            return RecvKind.LOCAL;   // new した直後に呼ぶ形。型は確定している
        }
        if (ex instanceof FieldAccess) {
            return RecvKind.FIELD;
        }
        if (ex instanceof SimpleName || ex instanceof QualifiedName) {
            IBinding b = (ex instanceof SimpleName sn) ? sn.resolveBinding()
                    : ((QualifiedName) ex).resolveBinding();
            if (b instanceof ITypeBinding) {
                return RecvKind.TYPE;
            }
            if (b instanceof IVariableBinding vb) {
                if (vb.isField()) {
                    return RecvKind.FIELD;
                }
                if (vb.isParameter()) {
                    return RecvKind.PARAM;
                }
                return RecvKind.LOCAL;
            }
        }
        return RecvKind.OTHER;
    }
}
