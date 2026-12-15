// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.eclipse.jdt.core.compiler.IProblem;
import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.ASTVisitor;
import org.eclipse.jdt.core.dom.AbstractTypeDeclaration;
import org.eclipse.jdt.core.dom.Annotation;
import org.eclipse.jdt.core.dom.AnonymousClassDeclaration;
import org.eclipse.jdt.core.dom.ArrayAccess;
import org.eclipse.jdt.core.dom.CastExpression;
import org.eclipse.jdt.core.dom.ClassInstanceCreation;
import org.eclipse.jdt.core.dom.CompilationUnit;
import org.eclipse.jdt.core.dom.ConstructorInvocation;
import org.eclipse.jdt.core.dom.CreationReference;
import org.eclipse.jdt.core.dom.EnumConstantDeclaration;
import org.eclipse.jdt.core.dom.Expression;
import org.eclipse.jdt.core.dom.ExpressionMethodReference;
import org.eclipse.jdt.core.dom.FieldAccess;
import org.eclipse.jdt.core.dom.IBinding;
import org.eclipse.jdt.core.dom.IPackageBinding;
import org.eclipse.jdt.core.dom.ITypeBinding;
import org.eclipse.jdt.core.dom.IVariableBinding;
import org.eclipse.jdt.core.dom.ImportDeclaration;
import org.eclipse.jdt.core.dom.LambdaExpression;
import org.eclipse.jdt.core.dom.MethodInvocation;
import org.eclipse.jdt.core.dom.Name;
import org.eclipse.jdt.core.dom.NameQualifiedType;
import org.eclipse.jdt.core.dom.NodeFinder;
import org.eclipse.jdt.core.dom.ParenthesizedExpression;
import org.eclipse.jdt.core.dom.QualifiedName;
import org.eclipse.jdt.core.dom.SimpleName;
import org.eclipse.jdt.core.dom.SimpleType;
import org.eclipse.jdt.core.dom.SuperConstructorInvocation;
import org.eclipse.jdt.core.dom.SuperMethodInvocation;
import org.eclipse.jdt.core.dom.Type;
import org.eclipse.jdt.core.dom.TypeMethodReference;
import org.eclipse.jdt.core.dom.VariableDeclaration;

import jche.cache.FileAnalysis;

/**
 * 型解決に失敗した箇所が、<b>足りない型の名前で説明できるか</b>を決める（ファイル 1 つにつき 1 つ作る）。
 *
 * <p>ファイルの失敗がすべて説明できれば、そのファイルの解決状態は「名前で特定できた失敗」
 * （{@link jche.cache.CacheFormat#RESOLUTION_NAMED}）になり、差分更新は、何かが変わった実行で必ず解析し直す代わりに、
 * ほかのファイルと同じく I 行の名前で当てる（{@link CacheUpdater} の「型解決に失敗していたファイル」）。足りない型の名前は
 * I 行に載っている（import に書いた名前は {@link FileAnalysis#imports}、型の節に完全修飾名で書いた無い型は
 * {@link FileAnalysis#referencedTypes}。式の中に完全修飾名で書いた名前はここで足す）。
 *
 * <p>JDT は、この区別を返さない。{@code import org.missing.Lib;} があっても、{@code Lib} に返る回復した型は鍵が
 * {@code LLib;} で、オンデマンド import 頼みの無い型と同じ形になる（経緯は docs/unresolved-names-qa.md の Q1）。そこで、
 * 書いてある名前と import 文を自分で突き合わせる。<b>説明できると言い切れないものは、説明できないほうに倒す</b>
 * （説明できないファイルは今までどおり必ず解析し直されるだけ）。
 *
 * <h2>説明できる失敗</h2>
 * 足りない名前の出どころは 2 つだけ。
 * <ul>
 *   <li><b>失敗した単一型 import</b>（{@code import org.missing.Lib;}。static・オンデマンドは除く）の単純名 {@code Lib}</li>
 *   <li><b>完全修飾名</b>（{@code org.missing.Lib}・{@code java.util.Mapp}）。修飾された名前で、先頭から辿って解決できた部分が
 *       パッケージか、先頭が何にも解決できないもの。先頭が型に解決できた名前（{@code Map.Entri}。ある型の無いメンバー）は
 *       説明できない</li>
 * </ul>
 * 箇所ごとの決まり（{@link jche.cache.ResolutionFailure} の種別ごと）。
 * <ul>
 *   <li>型の節・アノテーションの型: 書いた名前が上の 2 つのどちらか。型引数だけが無い型（{@code List<Lib>} の
 *       {@code List}）は、型引数がどれも説明できること</li>
 *   <li>import: 単一型 import であること</li>
 *   <li>式の中の名前: 上の 2 つのどちらか（{@code Lib.stat()} の {@code Lib}）。変数から始まる名前（{@code p.field}）は、
 *       解決できた最後の部分の型が、説明できる無い型であること。型の決まらなかったラムダの引数（{@code lib.each(x -> x.run())}
 *       の {@code x}）は、ラムダを渡した呼び出しの失敗が説明できること</li>
 *   <li>フィールドの参照・呼び出し先: 修飾する式（呼び出しは実引数のどれかでもよい）の型が、説明できる無い型であること。
 *       修飾する式も実引数も解決できているのにバインディングが無いもの（ある型に無いメソッド）は説明できない</li>
 * </ul>
 * ファイル全体の決まり（{@link #allExplained}）。
 * <ul>
 *   <li>JDT のエラーが、import が無い・型が無い・名前が無い・変数が無いの 4 種類だけで、どれも説明できた箇所の中か、
 *       説明できる無い型の値の式にある</li>
 *   <li>このファイルが宣言する型（匿名・ローカルも）の親型が、推移的にすべて解決できている。親型から継承した
 *       メンバーの型は単一型 import を隠す（JLS 6.4.1）ので、親型が無いと {@code Lib} が import の型だと言い切れない</li>
 * </ul>
 *
 * <h2>名前で当てれば足りる理由</h2>
 * 説明できた失敗の結果が変わるのは、(1) 足りない名前の型ができたとき（I 行の名前に当たる。入れ子の型・パッケージと
 * 型の読み替えは、名前の頭の部分で当たる。{@link StaleTypes#touches}）、(2) 同じ単純名の型が、自分のパッケージ・
 * オンデマンド import のパッケージ・親型にできたとき（JDT は import が失敗していると、そちらに解決する。成功している
 * ファイルと同じく、パッケージ単位の決まりと親型の依存で当たる）、(3) ほかのファイルの宣言の型が解決できるように
 * なったとき（そのファイルを解析し直したときの宣言の連鎖で当たる）、のどれかである。
 */
final class FailureExplainer {

    /**
     * 無い型で JDT が出すエラー: import が解決できない・型が無い・名前が無い・変数が無い（{@code Lib.CONST} の {@code Lib}）。
     * これ以外のエラーがあれば説明できない
     */
    private static final Set<Integer> EXPLAINABLE_PROBLEMS = Set.of(IProblem.ImportNotFound, IProblem.UndefinedType,
            IProblem.UndefinedName, IProblem.UnresolvedVariable);
    /** 型引数・配列を辿る深さの上限（自分を含む型は無いはずだが、止まらないよりは説明できないほうに倒す） */
    private static final int MAX_DEPTH = 16;
    private static final String RECOVERED_KEY_PREFIX = "Recovered#typeBinding";

    private final CompilationUnit cu;
    private final FileAnalysis out;
    /** 失敗した単一型 import の単純名 -> 書いてあった名前。最初に要るときに作る */
    private Map<String, String> failedImports;
    /** 説明できた箇所の範囲（先頭と、末尾の次の位置）。エラーの位置と照らす */
    private final List<int[]> explainedRanges = new ArrayList<>();
    /** {@link #lambdaParameterExplained} の入れ子の深さ（ラムダの中のラムダを外へ辿る） */
    private int nesting;

    FailureExplainer(CompilationUnit cu, FileAnalysis out) {
        this.cu = cu;
        this.out = out;
    }

    /** JDT が解決できた（バインディングがあり、回復して作ったものでない）か */
    static boolean resolved(IBinding b) {
        return b != null && !b.isRecovered();
    }

    // ---- 箇所ごとの判定（失敗した箇所だけを渡す） ----

    /** 解決できなかった型の節（{@link SimpleType}・{@code QualifiedType}・{@link NameQualifiedType}） */
    boolean typeExplained(Type node) {
        ITypeBinding b = node.resolveBinding();
        boolean ok;
        if (argumentsOnlyMissing(b)) {
            ok = typeExplained(b, 0);
        } else if (node instanceof SimpleType t) {
            ok = nameExplained(t.getName());
        } else if (node instanceof NameQualifiedType t) {
            ok = qualifiedExplained(t.getQualifier(),
                    t.getQualifier().getFullyQualifiedName() + "." + t.getName().getIdentifier());
        } else {
            ok = false;   // Outer<X>.Inner の形は、どこが無いのかを名前から言えない
        }
        return noted(ok, node);
    }

    /** 解決できなかったアノテーションの型 */
    boolean annotationExplained(Annotation node) {
        return noted(nameExplained(node.getTypeName()), node.getTypeName());
    }

    /** 解決できなかった import 文。単一型 import だけ */
    boolean importExplained(ImportDeclaration node) {
        return noted(!node.isOnDemand() && !node.isStatic() && node.getName().isQualifiedName(), node);
    }

    /** 式の位置にある、解決できなかった名前 */
    boolean expressionNameExplained(Name node) {
        return noted(nameExplained(node), node);
    }

    /** 解決できなかったフィールドの参照（{@code a.b().f}）。{@code qualifier} は修飾する式で、{@code super.f} なら null */
    boolean fieldExplained(Expression qualifier, SimpleName field) {
        return noted(tainted(qualifier, 0), field);
    }

    /**
     * 解決できなかった呼び出し先（メソッド・コンストラクタ・メソッド参照）。範囲は覚えない（呼び出しそのものに JDT は
     * 上の種類のエラーを出さない。中の名前・型の節のエラーは、その節の判定で数える）
     */
    boolean callExplained(ASTNode node) {
        return callExplained(node, 0);
    }

    private boolean callExplained(ASTNode node, int depth) {
        if (node instanceof MethodInvocation n) {
            return tainted(n.getExpression(), depth) || anyTainted(n.arguments(), depth);
        }
        if (node instanceof ClassInstanceCreation n) {
            return missingAndExplained(n.getType().resolveBinding()) || tainted(n.getExpression(), depth)
                    || anyTainted(n.arguments(), depth);
        }
        if (node instanceof SuperMethodInvocation n) {
            return anyTainted(n.arguments(), depth);
        }
        if (node instanceof ConstructorInvocation n) {
            return anyTainted(n.arguments(), depth);
        }
        if (node instanceof SuperConstructorInvocation n) {
            return anyTainted(n.arguments(), depth);
        }
        if (node instanceof EnumConstantDeclaration n) {
            return anyTainted(n.arguments(), depth);
        }
        if (node instanceof ExpressionMethodReference n) {
            return tainted(n.getExpression(), depth);
        }
        if (node instanceof TypeMethodReference n) {
            return missingAndExplained(n.getType().resolveBinding());
        }
        if (node instanceof CreationReference n) {
            return missingAndExplained(n.getType().resolveBinding());
        }
        return false;   // 暗黙の呼び出し（iterator()・close()）・super::m は、足りない型を名指さない
    }

    private boolean anyTainted(List<?> arguments, int depth) {
        for (Object a : arguments) {
            if (tainted((Expression) a, depth)) {
                return true;
            }
        }
        return false;
    }

    // ---- ファイル全体の判定 ----

    /**
     * エラーと宣言する型の親型が、ファイル全体の決まりを満たすか（クラスの説明）。箇所ごとの判定を済ませたあとに呼ぶ
     *
     * @param problems {@link CompilationUnit#getProblems}
     */
    boolean allExplained(IProblem[] problems) {
        for (IProblem p : problems) {
            if (p.isError() && !(EXPLAINABLE_PROBLEMS.contains(p.getID())
                    && (inExplainedRange(p) || onMissingValue(p)))) {
                return false;
            }
        }
        return supertypesResolved();
    }

    private boolean inExplainedRange(IProblem p) {
        int start = p.getSourceStart();
        int end = p.getSourceEnd() + 1;
        for (int[] r : explainedRanges) {
            if (r[0] <= start && end <= r[1]) {
                return true;
            }
        }
        return false;
    }

    /**
     * 「型が無い」エラーが、説明できる無い型の値の式に付いているか。JDT はこのエラーを、無い型を書いた節だけでなく、
     * 無い型の値を使った式（{@code List<Lib>} の {@code libs.get(0).run()} の {@code libs}）にも出す
     */
    private boolean onMissingValue(IProblem p) {
        if (p.getID() != IProblem.UndefinedType) {
            return false;
        }
        ASTNode node = NodeFinder.perform(cu, p.getSourceStart(), p.getSourceEnd() + 1 - p.getSourceStart());
        return node instanceof Expression e && tainted(e, 0);
    }

    /** このファイルが宣言する型（匿名・ローカルも）の親型が、推移的にすべて解決できているか */
    private boolean supertypesResolved() {
        boolean[] ok = { true };
        Set<String> seen = new HashSet<>();
        cu.accept(new ASTVisitor() {
            @Override
            public boolean preVisit2(ASTNode node) {
                if (!ok[0]) {
                    return false;
                }
                if (node instanceof AbstractTypeDeclaration t) {
                    ok[0] = hierarchyResolved(t.resolveBinding(), seen);
                } else if (node instanceof AnonymousClassDeclaration t) {
                    ok[0] = hierarchyResolved(t.resolveBinding(), seen);
                }
                return ok[0];
            }
        });
        return ok[0];
    }

    private static boolean hierarchyResolved(ITypeBinding start, Set<String> seen) {
        if (start == null) {
            return false;
        }
        ArrayDeque<ITypeBinding> work = new ArrayDeque<>();
        work.add(start);
        while (!work.isEmpty()) {
            ITypeBinding t = work.poll().getErasure();
            if (t == null || t.isRecovered()) {
                return false;
            }
            String key = t.getKey();
            if (key == null || !seen.add(key)) {
                continue;
            }
            ITypeBinding parent = t.getSuperclass();
            if (parent != null) {
                work.add(parent);
            } else if (t.isClass() && !"java.lang.Object".equals(t.getQualifiedName())) {
                return false;   // 親クラスを辿れないクラス（jar のクラスの親が無い）
            }
            for (ITypeBinding i : t.getInterfaces()) {
                if (i == null) {
                    return false;
                }
                work.add(i);
            }
        }
        return true;
    }

    // ---- 名前と型 ----

    private boolean noted(boolean explained, ASTNode node) {
        if (explained) {
            explainedRanges.add(new int[] { node.getStartPosition(), node.getStartPosition() + node.getLength() });
        }
        return explained;
    }

    private Map<String, String> failedImports() {
        if (failedImports == null) {
            failedImports = new HashMap<>();
            for (Object o : cu.imports()) {
                ImportDeclaration imp = (ImportDeclaration) o;
                if (imp.isOnDemand() || imp.isStatic() || resolved(imp.resolveBinding())
                        || !(imp.getName() instanceof QualifiedName q)) {
                    continue;
                }
                failedImports.put(q.getName().getIdentifier(), q.getFullyQualifiedName());
            }
        }
        return failedImports;
    }

    /** 解決できなかった名前（型の節の名前・アノテーションの型の名前・式の位置の名前）が説明できるか */
    private boolean nameExplained(Name name) {
        if (name instanceof SimpleName s) {
            return failedImports().containsKey(s.getIdentifier()) || lambdaParameterExplained(s);
        }
        return qualifiedExplained(((QualifiedName) name).getQualifier(), name.getFullyQualifiedName());
    }

    /**
     * 解決できなかった単純名が、型の決まらなかったラムダの引数で、その理由を説明できるか。{@code lib.each(x -> x.run())} の
     * {@code x} は、{@code lib.each} が解決できないと型が決まらない。ラムダを実引数に直接書いた呼び出しが解決できず、
     * その呼び出しの失敗が説明できるときだけ（ラムダの引数の型は、その呼び出しが解決できれば決まる）
     */
    private boolean lambdaParameterExplained(SimpleName name) {
        if (nesting >= MAX_DEPTH) {
            return false;
        }
        String id = name.getIdentifier();
        for (ASTNode n = name.getParent(); n != null; n = n.getParent()) {
            if (!(n instanceof LambdaExpression lambda) || !declares(lambda, id)) {
                continue;
            }
            ASTNode call = lambda.getParent();
            if (lambda.getLocationInParent() == null || !"arguments".equals(lambda.getLocationInParent().getId())
                    || !callUnresolved(call)) {
                return false;
            }
            nesting++;
            try {
                return callExplained(call, 0);
            } finally {
                nesting--;
            }
        }
        return false;
    }

    private static boolean declares(LambdaExpression lambda, String id) {
        for (Object p : lambda.parameters()) {
            if (((VariableDeclaration) p).getName().getIdentifier().equals(id)) {
                return true;
            }
        }
        return false;
    }

    /** 呼び出しの節で、呼び出し先のバインディングが無いか */
    private static boolean callUnresolved(ASTNode call) {
        if (call instanceof MethodInvocation n) {
            return n.resolveMethodBinding() == null;
        }
        if (call instanceof ClassInstanceCreation n) {
            return n.resolveConstructorBinding() == null;
        }
        if (call instanceof SuperMethodInvocation n) {
            return n.resolveMethodBinding() == null;
        }
        if (call instanceof ConstructorInvocation n) {
            return n.resolveConstructorBinding() == null;
        }
        if (call instanceof SuperConstructorInvocation n) {
            return n.resolveConstructorBinding() == null;
        }
        return false;
    }

    /**
     * 修飾された名前（{@code qualifier.最後の名前}）が説明できるか。
     *
     * @param qualifier 最後の名前を除いた部分
     * @param written   書いてあった名前の全体（完全修飾名として説明できたら I 行に足す）
     */
    private boolean qualifiedExplained(Name qualifier, String written) {
        // 先頭から辿って、解決できた最後の部分を探す
        Name prefix = qualifier;
        while (!resolved(prefix.resolveBinding()) && prefix instanceof QualifiedName q) {
            prefix = q.getQualifier();
        }
        IBinding b = prefix.resolveBinding();
        if (resolved(b)) {
            if (b instanceof IVariableBinding) {
                // p.field・p.a.b。変数の型が、説明できる無い型のときだけ
                return missingAndExplained(((IVariableBinding) b).getType());
            }
            if (!(b instanceof IPackageBinding)) {
                return false;   // ある型の無いメンバー（Map.Entri）。足りないのが何かを名前から言えない
            }
        } else if (failedImports().containsKey(((SimpleName) prefix).getIdentifier())) {
            return true;        // Lib.Nested・Lib.CONST。import に書いた名前が I 行にある
        }
        // 完全修飾名（先頭がパッケージか、何にも解決できない）。書いてあった名前を I 行に足す。型の節なら JDT の回復した
        // 型の名前としてすでに載っているが、式の中の名前は載らない（解決できなかった名前は数えない。FactVisitor#preVisit2）。
        // 書いてあった名前は、一緒に解析したファイルに依らない
        out.referencedTypes.add(written);
        return true;
    }

    /** 式の型が「説明できる無い型」か（その式を修飾に使った参照・呼び出しの失敗を、その型で説明できるか） */
    private boolean tainted(Expression e, int depth) {
        if (e == null || depth > MAX_DEPTH) {
            return false;
        }
        if (e instanceof ParenthesizedExpression p) {
            return tainted(p.getExpression(), depth + 1);
        }
        if (e instanceof Name n && !resolved(n.resolveBinding())) {
            // 型が付いているかは一緒に解析したファイルで変わりうるので、解決できなかった名前は書いてある名前で決める
            return nameExplained(n);
        }
        ITypeBinding t = e.resolveTypeBinding();
        if (t != null) {
            return missingAndExplained(t);
        }
        // 型の付かない式。無い型の値に対する参照・呼び出しを辿る（lib.get().run() の lib.get()）
        if (e instanceof MethodInvocation m) {
            return m.resolveMethodBinding() == null && callExplained(m, depth + 1);
        }
        if (e instanceof FieldAccess f) {
            return !resolved(f.resolveFieldBinding()) && tainted(f.getExpression(), depth + 1);
        }
        if (e instanceof ClassInstanceCreation c) {
            return c.resolveConstructorBinding() == null && callExplained(c, depth + 1);
        }
        if (e instanceof ArrayAccess a) {
            return tainted(a.getArray(), depth + 1);
        }
        if (e instanceof CastExpression c) {
            return missingAndExplained(c.getType().resolveBinding());
        }
        return false;
    }

    /** 無い型（か、無い型を型引数・要素に持つ型）で、それが説明できるか */
    private boolean missingAndExplained(ITypeBinding t) {
        while (t != null && t.isArray()) {
            t = t.getElementType();
        }
        return t != null && t.isRecovered() && typeExplained(t, 0);
    }

    /** 回復した型のうち、型そのものはあって型引数だけが無いもの（{@code List<Lib>} の {@code List}）か */
    private static boolean argumentsOnlyMissing(ITypeBinding b) {
        if (b == null || !b.isRecovered() || !(b.isParameterizedType() || b.isRawType())) {
            return false;
        }
        ITypeBinding declaration = b.getTypeDeclaration();
        return declaration != null && declaration != b && !declaration.isRecovered();
    }

    /**
     * 型のバインディングが、解決できているか、説明できる無い型か。節の無い型（式の型・推論された型引数）に使う。
     * <ul>
     *   <li>鍵が単純名だけの無い型（{@code LLib;}）は、失敗した単一型 import の単純名のとき</li>
     *   <li>鍵がパッケージか外側の型を持つ無い型（{@code Lorg/missing/Lib;}・{@code LLib/Nested;}）は、先頭が失敗した
     *       単一型 import の単純名か、そうでなければ完全修飾名として（名前は I 行に足す）</li>
     * </ul>
     * ほかのファイルの宣言から来た無い型も同じ形の鍵になる（JDT は回復した型をバッチの中で使い回す）。その型を
     * 名指したのは宣言したファイルで、解決できるようになれば、そのファイルの宣言の指紋が変わって連鎖する
     */
    private boolean typeExplained(ITypeBinding t, int depth) {
        if (t == null || depth > MAX_DEPTH) {
            return false;
        }
        if (t.isArray()) {
            return typeExplained(t.getElementType(), depth + 1);
        }
        if (!t.isRecovered()) {
            return true;
        }
        if (t.isWildcardType()) {
            return t.getBound() != null && typeExplained(t.getBound(), depth + 1);
        }
        if (t.isTypeVariable() || t.isCapture() || t.isIntersectionType()) {
            return false;
        }
        if (t.isParameterizedType() || t.isRawType()) {
            ITypeBinding declaration = t.getTypeDeclaration();
            if (declaration == null || declaration == t || !typeExplained(declaration, depth + 1)) {
                return false;
            }
            for (ITypeBinding argument : t.getTypeArguments()) {
                if (!typeExplained(argument, depth + 1)) {
                    return false;
                }
            }
            return true;
        }
        String name = missingNameOf(t);
        if (name == null) {
            return false;
        }
        int dot = name.indexOf('.');
        if (dot < 0) {
            return failedImports().containsKey(name);
        }
        if (!failedImports().containsKey(name.substring(0, dot))) {
            out.referencedTypes.add(name);
        }
        return true;
    }

    /**
     * 無い型の名前を鍵から作る（{@code LLib;} は {@code Lib}、{@code Lorg/missing/Lib;} は {@code org.missing.Lib}）。
     * {@code getQualifiedName()} は使わない（単純名から作った無い型には、バッチで最初に失敗したファイルのパッケージが付く。
     * {@link BindingNames#qualifiedNameOf}）。JDT が節に付ける回復した型（鍵が {@code Recovered#typeBindingLLib;0}）も同じ名前に
     * する。識別子と区切りだけでできていなければ null
     */
    static String missingNameOf(ITypeBinding t) {
        String key = t.getKey();
        if (key == null) {
            return null;
        }
        if (key.startsWith(RECOVERED_KEY_PREFIX)) {
            int end = key.lastIndexOf(';');
            if (end < 0) {
                return null;
            }
            key = key.substring(RECOVERED_KEY_PREFIX.length(), end + 1);
        }
        if (key.length() < 3 || key.charAt(0) != 'L' || key.charAt(key.length() - 1) != ';') {
            return null;
        }
        String name = key.substring(1, key.length() - 1).replace('/', '.');
        boolean start = true;
        for (int i = 0; i < name.length(); ) {
            int c = name.codePointAt(i);
            if (c == '.') {
                if (start) {
                    return null;
                }
                start = true;
            } else if (start ? !Character.isJavaIdentifierStart(c) : !Character.isJavaIdentifierPart(c)) {
                return null;
            } else {
                start = false;
            }
            i += Character.charCount(c);
        }
        return start ? null : name;
    }
}
