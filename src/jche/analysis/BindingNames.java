// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.eclipse.jdt.core.dom.ASTNode;
import org.eclipse.jdt.core.dom.CastExpression;
import org.eclipse.jdt.core.dom.ClassInstanceCreation;
import org.eclipse.jdt.core.dom.Expression;
import org.eclipse.jdt.core.dom.ExpressionStatement;
import org.eclipse.jdt.core.dom.IAnnotationBinding;
import org.eclipse.jdt.core.dom.IBinding;
import org.eclipse.jdt.core.dom.IMemberValuePairBinding;
import org.eclipse.jdt.core.dom.IMethodBinding;
import org.eclipse.jdt.core.dom.ITypeBinding;
import org.eclipse.jdt.core.dom.MethodInvocation;
import org.eclipse.jdt.core.dom.Modifier;

import jche.cache.AnnotationTokens;
import jche.cache.FileAnalysis;
import jche.cache.MethodRef;

/**
 * JDTのバインディングから、キャッシュに書く名前（型名・メソッドの4つ組・修飾子）を作る。
 *
 * 名前を求めた型は「このファイルの解決結果が依存する型」として {@link FileAnalysis#referencedTypes}
 * に記録する（I行の元）。差分更新で、依存先のファイルが変わったときに再解析するため。
 *
 * <h2>同じ型を何度も名前にしない</h2>
 * {@link #typeNameOf} は AST の走査中に極めて多く呼ばれる（フィールド参照1つ、実引数1つごとに
 * 呼ばれる）。{@code ITypeBinding.getQualifiedName()} はそのたびに名前を組み立てるため、
 * 同じ型について何度も同じ文字列を作り直すことになる。JDT のバインディングは1回のパースの中で
 * 同じ型なら同じインスタンスなので、<b>インスタンスの同一性</b>で結果を覚えておく
 * （{@link #typeNames}）。この表はファイル1件ぶんの寿命しかなく（{@link FactVisitor} が
 * ファイルごとに作る）、解析が終われば {@link FileAnalysis} ごと捨てられる。
 */
final class BindingNames {

    /** {@link #typeNames} で「名前が取れなかった」を表す印（Map は null を「未登録」と区別できないため） */
    private static final String NO_NAME = "";

    private final FileAnalysis out;
    /**
     * 型のバインディング -> 識別名。1ファイルの解析の間だけ持つ。
     * equals ではなくインスタンスの同一性で引くのは、{@code ITypeBinding.equals} が
     * 名前の比較まで行うため（覚える目的に対して高くつく）
     */
    private final Map<ITypeBinding, String> typeNames = new IdentityHashMap<>();

    BindingNames(FileAnalysis out) {
        this.out = out;
    }

    /** 消去型（ジェネリクスの型引数を落とした型）。取れなければそのまま */
    static ITypeBinding erasureOf(ITypeBinding t) {
        ITypeBinding erased = t.getErasure();
        return (erased != null) ? erased : t;
    }

    /**
     * メソッドの宣言のメソッドディスクリプタ（JVMS 4.3.3。{@code (Ljava/lang/String;I)V}）。クラスファイルの
     * メソッド参照が持つ、JVM が実装を探すキーで、引数と戻り値の型の消去（JLS 4.6）を 2 進の名前（JLS 13.1）で書く。
     * 求められなければ空。
     *
     * <p>空にするもの: コンストラクタ（内部クラスの外側のインスタンス・enum の name/ordinal・ローカルクラスが
     * 取り込んだ変数のような、コンパイラが足す引数がバインディングに無く、クラスファイルのディスクリプタと合わない）、
     * 型解決に失敗した型を含むもの（JDT が単純名から作った無い型のパッケージは、一緒に渡したファイルの組で変わる。
     * {@link #qualifiedNameOf}）、2 進の名前が無い型（到達しないコードのローカルクラス）を含むもの。
     *
     * <p>宣言のままにしないもの（クラスファイルのメソッド参照がそうなっているため）:
     * <ul>
     *   <li>配列の {@code clone()} … {@code ()Ljava/lang/Object;}。言語の上では戻り値が配列の型（JLS 10.7）で、
     *       JDT のバインディングもそうだが、javac は Object.clone のディスクリプタで参照する</li>
     *   <li>シグネチャ多相のメソッド（{@code MethodHandle#invokeExact} など。JLS 15.12.3）… 呼び出し箇所の実引数の型と、
     *       式文なら void・キャストの中ならその型・ほかは宣言の戻り値の型。呼び出し箇所ごとに違う
     *       （{@link jche.cache.ModifierTokens#SITE_DESCRIPTOR}）。メソッド参照（{@code node} が呼び出し式でない）は宣言のまま</li>
     * </ul>
     *
     * @param node 呼び出しを書いた箇所。無ければ null
     */
    static String descriptorOf(IMethodBinding b, ASTNode node) {
        if (b == null) {
            return "";
        }
        IMethodBinding decl = b.getMethodDeclaration();
        if (decl == null) {
            decl = b;
        }
        if (decl.isConstructor()) {
            return "";
        }
        if (isArrayClone(decl)) {
            return "()Ljava/lang/Object;";
        }
        if (node instanceof MethodInvocation call && isSignaturePolymorphic(b)) {
            return siteDescriptorOf(decl, call);
        }
        StringBuilder sb = new StringBuilder(48).append('(');
        for (ITypeBinding p : decl.getParameterTypes()) {
            if (!appendFieldDescriptor(sb, p)) {
                return "";
            }
        }
        sb.append(')');
        return appendFieldDescriptor(sb, decl.getReturnType()) ? sb.toString() : "";
    }

    /**
     * 配列の {@code clone()} か（JLS 10.7 が配列の型のメンバとして定める、戻り値が配列の型の clone）。
     * 利用者のクラスが宣言した {@code int[] clone()} は、宣言した型が Object でも配列でもないので当たらない
     */
    static boolean isArrayClone(IMethodBinding decl) {
        if (decl == null || !"clone".equals(decl.getName()) || decl.getParameterTypes().length != 0
                || decl.getReturnType() == null || !decl.getReturnType().isArray()) {
            return false;
        }
        ITypeBinding declaring = decl.getDeclaringClass();
        return declaring == null || declaring.isArray()
                || "java.lang.Object".equals(declaring.getQualifiedName());
    }

    /**
     * シグネチャ多相のメソッドか（JLS 15.12.3）: {@code java.lang.invoke.MethodHandle} / {@code VarHandle} が宣言した、
     * 引数が {@code Object...} 1 つだけの native メソッド
     */
    static boolean isSignaturePolymorphic(IMethodBinding b) {
        IMethodBinding decl = (b == null) ? null : b.getMethodDeclaration();
        if (decl == null || !decl.isVarargs() || !Modifier.isNative(decl.getModifiers())
                || decl.getParameterTypes().length != 1 || decl.getDeclaringClass() == null) {
            return false;
        }
        String owner = decl.getDeclaringClass().getQualifiedName();
        return ("java.lang.invoke.MethodHandle".equals(owner) || "java.lang.invoke.VarHandle".equals(owner))
                && "java.lang.Object[]".equals(decl.getParameterTypes()[0].getErasure().getQualifiedName());
    }

    /**
     * シグネチャ多相のメソッドの、呼び出し箇所でのディスクリプタ（JLS 15.12.3）。引数は実引数の式の型の消去
     * （{@code null} は {@code java.lang.Void}）。戻り値は、宣言の戻り値が Object でなければその型、Object なら
     * 式文のとき void・キャストの中ならキャストの型の消去・ほかは Object。書けない型があれば空
     */
    private static String siteDescriptorOf(IMethodBinding decl, MethodInvocation call) {
        StringBuilder sb = new StringBuilder(48).append('(');
        for (Object o : call.arguments()) {
            ITypeBinding t = ((Expression) o).resolveTypeBinding();
            if (t != null && t.isNullType()) {
                sb.append("Ljava/lang/Void;");
            } else if (!appendFieldDescriptor(sb, t)) {
                return "";
            }
        }
        sb.append(')');
        ITypeBinding ret = decl.getReturnType();
        if (ret != null && "java.lang.Object".equals(ret.getQualifiedName())) {
            ASTNode parent = call.getParent();
            if (parent instanceof ExpressionStatement) {
                return sb.append('V').toString();
            }
            if (parent instanceof CastExpression cast) {
                ret = cast.getType().resolveBinding();
            }
        }
        return appendFieldDescriptor(sb, ret) ? sb.toString() : "";
    }

    /** 型 1 つのディスクリプタ（JVMS 4.3.2。void も）を足す。書けない型なら false */
    private static boolean appendFieldDescriptor(StringBuilder sb, ITypeBinding t) {
        if (t == null) {
            return false;
        }
        if (t.isArray()) {
            // 配列の getErasure は自分自身を返すので、要素の型を消去する
            sb.append("[".repeat(t.getDimensions()));
            t = t.getElementType();
            if (t == null) {
                return false;
            }
        }
        ITypeBinding erased = erasureOf(t);
        if (erased.isRecovered() || erased.isNullType()) {
            return false;
        }
        String binary = erased.getBinaryName();
        if (binary == null || binary.isEmpty()) {
            return false;
        }
        if (erased.isPrimitive()) {
            sb.append(binary);          // I / J / Z / V …
        } else {
            sb.append('L').append(binary.replace('.', '/')).append(';');
        }
        return true;
    }

    /**
     * JDT が単純名から作った無い型（{@link #qualifiedNameOf}）の名前に付ける頭。{@code ?.Template} のように書く。
     * {@code ?} は Java の名前に使えない文字なので、本物の型の名前（特に無名パッケージの型 {@code Template}）とは重ならない
     */
    static final String MISSING_PREFIX = "?.";

    /** 型のパッケージ。単純名から作られた無い型（{@link #qualifiedNameOf}）はパッケージが分からないので空 */
    static String packageOf(ITypeBinding t) {
        if (missingSimpleNameOf(t) != null) {
            return "";
        }
        return (t.getPackage() != null) ? t.getPackage().getName() : "";
    }

    /**
     * キャッシュに書く型の完全修飾名（{@code getQualifiedName}）。配列は要素型に {@code []} を付ける。
     *
     * <p>ただし、JDT が<b>単純名から作った無い型</b>（依存 jar が無いときの {@code Template x}。鍵が {@code LTemplate;} の
     * ようにパッケージを持たない）は、鍵の名前に {@link #MISSING_PREFIX} を付けて {@code ?.Template} にする。JDT はこの型を、
     * 同じバッチ（1 回の {@code createASTs}）で最初にその名前の解決に失敗したファイルのパッケージに作って登録し、あとの
     * ファイルがオンデマンド import（{@code import app.other.*;}）で同じ名前を引くと、その型が当たる。そのため
     * {@code getQualifiedName} は、同じソースでも同じバッチに先に何が並んだかで {@code app.other.Template} にも
     * {@code app.web.Template} にもなり、メソッドの鍵（{@code B.go(app.other.Template)}）がバッチの組み方で変わっていた。
     * 鍵は {@code LTemplate;} のまま変わらないので宣言の指紋（{@link TypeContextTracker}）も変わらず、呼び出す側のキャッシュが
     * 古い鍵のまま残って呼び出しが切れた（docs/cache-unification-qa.md の「単純名から作られた無い型の名前」）。名前を鍵から
     * 作れば、名前はバッチに依らず、鍵の変化と一緒にしか変わらない。
     *
     * <p>頭を付けずに単純名 {@code Template} にすると、無名パッケージにある本物の型 {@code Template} と同じ名前になる。
     * 名前付きのパッケージのコードは無名パッケージの型を参照できない（JLS 7.5）ので別の型だが、読み手は名前で型を
     * 引くので、{@code class B extends Template}（無い型）を本物の {@code Template} の部分型とみなし、本物の
     * {@code Template.run()} の呼び出しの候補に {@code B.run()} を足して展開をやめ（{@code UNEXPANDED:CHA}）、
     * {@code B.run()} から先の呼び出しが出力から消えた。
     *
     * <p>鍵がパッケージを持つ無い型（{@code import org.missing.Lib;} の {@code Lib}。鍵は {@code Lorg/missing/Lib;}）は
     * そのまま完全修飾名にする（依存 jar が後から来たときに解析し直すための I 行の名前。docs/cache-unification-qa.md の Q79）
     */
    static String qualifiedNameOf(ITypeBinding t) {
        if (t.isArray()) {
            ITypeBinding element = t.getElementType();
            return qualifiedNameOf(element) + "[]".repeat(t.getDimensions());
        }
        String simple = missingSimpleNameOf(t);
        return (simple != null) ? MISSING_PREFIX + simple : t.getQualifiedName();
    }

    /**
     * JDT が単純名から作った無い型なら、その単純名。そうでなければ null。回復した型（{@code isRecovered}）のうち、鍵が
     * {@code L<識別子>;} の形（パッケージ・入れ子の型・型引数を持たない）のもの。無名パッケージの本物の型も同じ形の鍵を
     * 持つが、回復した型ではないので当たらない。
     *
     * <p>識別子はコードポイントで調べる（JLS 3.8。補助文字を含む名前 {@code Tem𝒳plate} は UTF-16 の 1 文字ずつでは
     * サロゲートの半分で弾かれる）。{@code $} も識別子の文字なので弾かない。JDT は無い入れ子の型を {@code LOuter/Inner;} と
     * 鍵にする（2 進の名前の {@code $} ではない）ので、パッケージの無い回復した鍵の {@code $} は単純名から来たものに限られる。
     * 弾いた型は {@code getQualifiedName()} に戻り、バッチで最初に解決に失敗したファイルのパッケージが付く
     * （docs/cache-unification-qa.md の Q107 の名前がバッチで変わる形に戻る）
     */
    private static String missingSimpleNameOf(ITypeBinding t) {
        if (t == null || !t.isRecovered() || t.isArray()) {
            return null;
        }
        String key = t.getKey();
        if (key == null || key.length() < 3 || key.charAt(0) != 'L' || key.charAt(key.length() - 1) != ';') {
            return null;
        }
        String name = key.substring(1, key.length() - 1);
        int first = name.codePointAt(0);
        if (!Character.isJavaIdentifierStart(first)) {
            return null;
        }
        for (int i = Character.charCount(first); i < name.length(); ) {
            int c = name.codePointAt(i);
            if (!Character.isJavaIdentifierPart(c)) {
                return null;
            }
            i += Character.charCount(c);
        }
        return name;
    }

    /**
     * 修飾子の語を組み立て済みで持っておく表。添字は {@link #modifierIndex} が作る 7 ビット。
     *
     * 修飾子は「public」「private,static,final」のように取りうる組み合わせが高々 128 通りしかないのに、
     * メソッド宣言1件・フィールド参照1件ごとに同じ文字列を作り直していた。組み立て済みのものを
     * 共有すれば、作り直しの手間も、同じ内容の文字列が事実（D行・A行）の数だけヒープに残るのも無くなる。
     * 中身は不変な文字列で、同じ添字には必ず同じ内容が入るため、埋める順序は結果に影響しない
     */
    private static final String[] MODIFIER_CACHE = new String[128];

    /** {@link #MODIFIER_CACHE} の添字。関係する修飾子ビットだけを詰めた 7 ビット */
    private static int modifierIndex(int modifiers) {
        int index = 0;
        if (Modifier.isPublic(modifiers)) {
            index |= 1;
        }
        if (Modifier.isProtected(modifiers)) {
            index |= 1 << 1;
        }
        if (Modifier.isPrivate(modifiers)) {
            index |= 1 << 2;
        }
        if (Modifier.isStatic(modifiers)) {
            index |= 1 << 3;
        }
        if (Modifier.isFinal(modifiers)) {
            index |= 1 << 4;
        }
        if (Modifier.isAbstract(modifiers)) {
            index |= 1 << 5;
        }
        if (Modifier.isDefault(modifiers)) {
            index |= 1 << 6;
        }
        return index;
    }

    /** 修飾子ビットをカンマ区切りの語に落とす（{@link jche.cache.ModifierTokens} の語彙） */
    static String modifiersOf(int modifiers) {
        int index = modifierIndex(modifiers);
        String cached = MODIFIER_CACHE[index];
        if (cached != null) {
            return cached;
        }
        String built = buildModifiers(modifiers);
        MODIFIER_CACHE[index] = built;
        return built;
    }

    private static String buildModifiers(int modifiers) {
        StringBuilder sb = new StringBuilder();
        appendIf(sb, Modifier.isPublic(modifiers), "public");
        appendIf(sb, Modifier.isProtected(modifiers), "protected");
        appendIf(sb, Modifier.isPrivate(modifiers), "private");
        appendIf(sb, Modifier.isStatic(modifiers), "static");
        appendIf(sb, Modifier.isFinal(modifiers), "final");
        appendIf(sb, Modifier.isAbstract(modifiers), "abstract");
        appendIf(sb, Modifier.isDefault(modifiers), "default");
        return sb.toString();
    }

    /**
     * 宣言に付いていたアノテーション（{@link jche.cache.AnnotationTokens} の形）。
     *
     * 収集の打ち切り（書き手の判断）: {@code java.lang} のアノテーション（Override、
     * SuppressWarnings 等）は、どの型が動くかに一切関わらないうえ全メソッドに付きうるので落とす。
     * 値は単一メンバか value / name が文字列のものだけ残す。DIコンテナが Bean を
     * 見分けるのに使うのは名前の文字列だけのため。
     *
     * <p>値には注釈のメンバの<b>既定値</b>も含まれる（{@code @Ann} だけ書いても
     * {@code String value() default "svc"} の "svc" が入る）ので、注釈の宣言を変えるとここの結果も変わる。
     * 注釈の型は、このファイルに書かれたアノテーションの節として I 行に載る（{@link FactVisitor#preVisit2}）。
     */
    String annotationsOf(IBinding binding) {
        if (binding == null) {
            return "";
        }
        IAnnotationBinding[] annotations = binding.getAnnotations();
        if (annotations == null || annotations.length == 0) {
            return "";
        }
        List<String> tokens = new ArrayList<>(annotations.length);
        for (IAnnotationBinding a : annotations) {
            ITypeBinding type = a.getAnnotationType();
            if (type == null) {
                continue;
            }
            String fqn = qualifiedNameOf(type);
            if (fqn == null || fqn.isEmpty() || fqn.startsWith("java.lang.")) {
                continue;
            }
            tokens.add(AnnotationTokens.token(fqn, stringMemberOf(a)));
        }
        return AnnotationTokens.join(tokens);
    }

    /**
     * アノテーションの値。単一メンバ、または value / name が文字列のもの。無ければ null。
     *
     * <p>書かれていないメンバーは注釈の型の既定値で埋める。既定値はメンバーごとに読み、読めないもの（例外）は飛ばす。
     * {@code getAllMemberValuePairs} でまとめて読むと、既定値の式が jar の型の参照している無いクラスに当たったとき
     * （{@code String k() default q.Api.probs();} で q.Api の親や引数の型のクラスが無い）JDT の打ち切り
     * （{@code AbortCompilation}）がそのまま抜け、このファイルの解析ごと失敗していた。ほかのメンバーの読める既定値まで
     * 失わないよう、1 つずつ読む（docs/cache-unification-qa.md の「後ろのファイルの型を先に解決させない」）。
     * メンバーは名前の順に見る（JDT が注釈の型のメソッドを並べる順と同じ）
     */
    private static String stringMemberOf(IAnnotationBinding a) {
        Map<String, Object> values = new TreeMap<>();
        for (IMemberValuePairBinding pair : a.getDeclaredMemberValuePairs()) {
            values.put(pair.getName(), pair.getValue());
        }
        ITypeBinding type = a.getAnnotationType();
        IMethodBinding[] members = (type == null) ? new IMethodBinding[0] : type.getDeclaredMethods();
        for (IMethodBinding m : members) {
            if (values.containsKey(m.getName())) {
                continue;
            }
            Object value;
            try {
                value = m.getDefaultValue();
            } catch (RuntimeException e) {
                continue;   // 既定値を読めない（上のとおり）。そのメンバーは無いものとして扱う
            }
            values.put(m.getName(), value);
        }
        int count = Math.max(members.length, values.size());
        String single = null;
        for (Map.Entry<String, Object> e : values.entrySet()) {
            if (!(e.getValue() instanceof String value) || value.isEmpty()) {
                continue;
            }
            String name = e.getKey();
            if ("value".equals(name) || "name".equals(name)) {
                return value;
            }
            if (count == 1) {
                single = value;
            }
        }
        return single;
    }

    private static void appendIf(StringBuilder sb, boolean condition, String token) {
        if (condition) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(token);
        }
    }

    /**
     * 型の識別名。取れなければ null。
     *
     * 匿名クラスは getQualifiedName() が空文字を返す。以前はそこでスキップしていたため、
     * 匿名クラスによるオーバーライドと、その内部の呼び出しが丸ごと欠落していた。
     * JDTは匿名クラスにも識別子を持っているので順に切り替えて拾う。
     */
    String typeNameOf(ITypeBinding t) {
        if (t == null) {
            return null;
        }
        String known = typeNames.get(t);
        if (known != null) {
            // 依存（I行）への記録は最初に名前を求めたときに済んでいる
            return known.isEmpty() ? null : known;
        }
        String name = resolveTypeName(t);
        typeNames.put(t, (name == null) ? NO_NAME : name);
        if (name != null && !t.isPrimitive() && !t.isArray() && !t.isTypeVariable() && !t.isCapture()
                && !t.isWildcardType() && !t.isIntersectionType() && !isJdk(t)) {
            noteHeaderTypes(t);
        }
        return name;
    }

    /**
     * 型の頭（宣言の見出し）に現れる型を、{@code java.*} でないものだけ I 行に数える（型引数・上限は辿る）。
     * {@link #typeNameOf} が {@code java.*} でない型を初めて名前にしたとき（ソースの型も jar の型も）に呼ぶ。
     * <ul>
     *   <li>親型（型引数ごと。{@code Keys extends ArrayList<Key>} の Key）。親型が {@code java.*} の型なら、その型は数えず
     *       型引数だけを数える。{@code java.*} でない親型は名前にするので、その頭も推移的に辿る</li>
     *   <li>型引数の上限（{@code class Box<T extends Foo>} の Foo）</li>
     *   <li>関数型インターフェースなら関数型（JLS 9.9。抽象メソッドの引数・戻り値・throws の型）</li>
     * </ul>
     *
     * <p>この型を使うファイルの事実は、頭に現れる型にも依る。{@code for (Base b : keys)}・{@code x.m(keys)}（候補
     * {@code m(Collection<? extends Base>)}）・{@code Collections.sort(keys)} は Key の親に、{@code Box<? extends Bar>} は
     * Foo の親に（上限が合うか）、{@code Ex.exec((Foo f) -> null)}（候補 {@code exec(FnA)} と {@code exec(FnB)}）は関数型の
     * 戻り値の型の親に依る。どれもこの型を使うファイルのソースには名前が無い。この型の宣言のファイルは頭に名前を書いているが、
     * その型の親が変わっても自分の宣言の指紋（型の鍵 {@code Ljava/util/ArrayList<Lg/Key;>;}）は変わらないので、宣言の側から
     * 連鎖しない。jar の型の親（別の jar の型）は部分型の索引（H 行）に無いので、jar の型では親型そのものも要る
     * （docs/cache-unification-qa.md の Q86）。
     * 名前にした型は {@link #typeNames} に先に入れてあり、辿った型は {@link #reachedAll} などに覚えるので、同じ型を 2 度見ない
     */
    private void noteHeaderTypes(ITypeBinding t) {
        noteReachedType(t.getSuperclass(), false);
        for (ITypeBinding i : t.getInterfaces()) {
            noteReachedType(i, false);
        }
        for (ITypeBinding p : t.getTypeParameters()) {
            noteReachedType(p, false);
        }
        noteSignatureTypes(t.getFunctionalInterfaceMethod(), false);
    }

    /**
     * メソッドのシグネチャ（引数・戻り値・throws・型変数）の型を数える（{@link #noteReachedType(ITypeBinding, boolean)}）。
     * 型変数は、引数・戻り値・throws に現れなくても数える（{@code <T extends Comparable<? super Foo>> void m()} を
     * {@code x.<Bar>m()} と呼ぶと、上限が合うかは Foo の親に依る。型の宣言の {@link #noteHeaderTypes} と同じ。
     * ジェネリックなコンストラクタ {@code new <Bar>Box()} も同じ。docs/cache-unification-qa.md の Q138）
     */
    private void noteSignatureTypes(IMethodBinding m, boolean jdkToo) {
        if (m == null) {
            return;
        }
        for (ITypeBinding p : m.getParameterTypes()) {
            noteReachedType(p, jdkToo);
        }
        for (ITypeBinding v : m.getTypeParameters()) {
            noteReachedType(v, jdkToo);
        }
        noteReachedType(m.getReturnType(), jdkToo);
        for (ITypeBinding e : m.getExceptionTypes()) {
            noteReachedType(e, false);
        }
    }

    /** {@link #typeNameOf} の本体（覚えていない型のときだけ通る） */
    private String resolveTypeName(ITypeBinding t) {
        String n = qualifiedNameOf(t);
        if (n == null || n.isEmpty()) {
            n = t.getBinaryName();               // 例: jp.co.xxx.Outer$1
        }
        if (n == null || n.isEmpty()) {
            String key = t.getKey();             // JDT内部の一意キー（最終手段）
            // キャッシュはタブ区切りのため、空白類が混ざると形式が壊れる
            n = (key == null) ? null : key.replaceAll("\\s", "_");
        }
        if (n == null || n.isEmpty()) {
            return null;
        }
        // ここを通った型は、このファイルの解決結果がそれに依存している（I行）。
        // 自分が宣言する型も混ざるが、書き出し時に除く
        if (!t.isPrimitive() && !t.isArray() && !t.isTypeVariable()) {
            out.referencedTypes.add(n);
        }
        return n;
    }

    /** 宣言型のFQN（消去型）。配列は要素型に "[]" を付ける。プリミティブはそのまま。取れなければ空 */
    String declTypeName(ITypeBinding t) {
        if (t == null) {
            return "";
        }
        if (t.isArray()) {
            return declTypeName(t.getComponentType()) + "[]";
        }
        if (t.isPrimitive()) {
            return t.getName();
        }
        String n = typeNameOf(erasureOf(t));
        return (n == null) ? "" : n;
    }

    /** 型を「このファイルの解決結果が依存する型」（I行）に数える。配列は要素型で */
    void noteDependency(ITypeBinding t) {
        while (t != null && t.isArray()) {
            t = t.getComponentType();
        }
        if (t == null || t.isPrimitive() || t.isTypeVariable()) {
            return;
        }
        typeNameOf(erasureOf(t));
    }

    /**
     * 式・型の節の型を I 行に数える（{@link FactVisitor#preVisit2}）。{@link #noteDependency} と違い、型変数・
     * 捕捉された型変数（{@code Box<?>} の {@code b.get()} の型）・ワイルドカード・交差型は飛ばさず、上限の消去で
     * 数える（上限が複数なら全部）。その型の名前はソースに無いことがあり（{@code a.getB().x()} の B、
     * {@code D extends E<Foo>} の {@code d.get()} の Foo）、数えないと、その型にメンバーを足す・親を変えても差分更新が
     * このファイルを解析し直さない（docs/cache-unification-qa.md の Q50）。型引数も数える（{@code List<Foo>} の Foo。Q85。
     * 非 static の入れ子の型は、囲む型の型引数も。{@code Outer<Foo>.Inner}）。名前にした型の頭（親型の型引数・型引数の上限・
     * 関数型）も数える（{@link #noteHeaderTypes}）。
     */
    void noteReachedType(ITypeBinding t) {
        noteReachedType(t, true);
    }

    /**
     * 呼び出したメソッド・コンストラクタの throws の型を I 行に数える（型変数は上限の消去）。
     *
     * <p>その例外が検査例外かどうか（JLS 11.1.1。親を {@code RuntimeException} から {@code Exception} に変えた）で、
     * 呼び出し側が「例外を処理していない」エラーになるかが変わる（11.2.3）。throws の型は呼び出し側のソースに
     * 書かれていないことが多く、ほかの経路では I 行に載らない（docs/cache-unification-qa.md の Q52）。
     * {@code java.*} の例外（{@code IOException} など）は数えない（JDK の版はキャッシュの鍵に入っていて、変われば
     * 全件解析になる）
     */
    void noteThrownTypes(IMethodBinding b) {
        if (b == null) {
            return;
        }
        for (ITypeBinding e : b.getExceptionTypes()) {
            if (e.isTypeVariable() || !isJdk(e)) {
                noteReachedType(e, true);
            }
        }
    }

    /** {@link #noteCandidates} で見終えた「型のキー#名前」（同じファイルで同じ型・同じ名前を 2 度辿らない） */
    private final Set<String> candidatesSeen = new HashSet<>();

    /**
     * 呼び出しの候補（JLS 15.12.2）のシグネチャ（引数・戻り値・throws）の型を I 行に数える。{@code searched}（探す型）と
     * その推移的な親型が宣言する、名前が {@code name} のメソッド（{@code name} が null ならコンストラクタ。探す型が宣言する
     * ものだけ）すべての、引数・戻り値・throws の型（型変数は上限の消去。型引数も数える。throws は {@code java.*} でない型
     * だけ。{@link #noteThrownTypes} と同じ）。探す型は型引数を付けたまま辿り（{@code Box<Foo>} の
     * {@code put(T)} は {@code put(Foo)}）、{@code java.*} の型が宣言するものは、型引数を置き換えた型のうち
     * {@code java.*} でない型だけを数える（{@code S extends ArrayList<Foo>} の {@code s.add(0, null)} の
     * {@code add(int, Foo)}。JDK の版は鍵に入っているので、JDK の型そのものは数えない。docs/cache-unification-qa.md の Q85）。
     *
     * <p>どのオーバーロードが選ばれるか（選べないか）は、選ばれなかった候補の引数の型にも依る。{@code x.n(null)} は
     * {@code n(Y)} と {@code n(Z)} で曖昧だが、Z を消すと {@code n(Y)} に決まる。ラムダを渡す {@code x.k(() -> {})} は、
     * 候補の関数型インターフェース（{@code k(Fn)} の Fn）の形が変わると選ばれる候補が変わる。選ばれた候補の引数の型は
     * 呼び出し先の鍵として数える（{@link #toRef}）が、選ばれなかった候補の型はこのファイルのどこにも現れない
     * （docs/cache-unification-qa.md の Q78）。throws も同じで、複数のインターフェースから継承した抽象メソッド
     * （{@code interface R extends I1, I2} の {@code close()}）を呼ぶと、投げうる例外は全候補の throws の共通部分になる
     * （JLS 15.12.2.5）。JDT の選んだバインディングの throws（{@link #noteThrownTypes}）はその共通部分で、E1・E2 そのものは
     * 載らない（共通部分が空なら何も載らない）。E2 の親を E1 にすると共通部分が変わり、例外を処理していないエラーになる。
     * どの候補が選ばれるか・どれとどれの共通部分をとるかを JLS から選ばず、シグネチャの型を全部数える
     */
    void noteCandidates(ITypeBinding searched, String name) {
        if (searched == null) {
            return;
        }
        if (searched.isIntersectionType() || searched.isTypeVariable() || searched.isCapture()) {
            for (ITypeBinding b : searched.getTypeBounds()) {
                noteCandidates(b, name);
            }
            return;
        }
        ITypeBinding type = searched;
        if (type.isArray() || type.isPrimitive() || !candidatesSeen.add(keyOf(type) + '#' + name)) {
            return;
        }
        List<ITypeBinding> types = new ArrayList<>();
        types.add(type);
        if (name != null) {
            types.addAll(supertypesOf(type));
        }
        for (ITypeBinding t : types) {
            // java.* の型が宣言する候補は、型引数を置き換えた引数の型（ArrayList<Foo> の add(int, E) の Foo）だけを見る
            boolean jdk = isJdk(t);
            if (jdk && !t.isParameterizedType()) {
                continue;
            }
            for (IMethodBinding m : t.getDeclaredMethods()) {
                if (name == null ? m.isConstructor() : (!m.isConstructor() && name.equals(m.getName()))) {
                    noteSignatureTypes(m, !jdk);
                }
            }
        }
    }

    /**
     * 型が継承するメソッドの戻り値と throws の型を I 行に数える（{@link TypeContextTracker} が型の宣言ごとに呼ぶ）。
     * 推移的な親型（型引数を具体化したまま）が宣言するメソッド（コンストラクタを除く）すべての、戻り値の型と throws の
     * 型のうち {@code java.*} でないもの（型引数・上限は辿る）。{@code java.*} の型が宣言するものは、型引数を置き換えた
     * 型だけを見る（{@link #noteCandidates} と同じ。JDK の版はキャッシュの鍵に入っている）。
     *
     * <p>JDT は型の宣言を解決するとき、継承したメソッドどうしが合うか（JLS 8.4.8.3・8.4.8.4・9.4.1.3。親クラスの
     * {@code Bar get()} がインターフェースの {@code Foo get()} を実装できるか＝Bar が Foo の部分型か、throws が
     * 収まるか）を確かめ、合わなければこのファイルのエラーにする。比べる型（Bar・Foo）は親型のメンバーの宣言にしか
     * 現れず、このファイルのどこにも書かれていない。部分型の決まり（親が変われば部分型も変わった型）は親型の側からしか
     * 届かないので、Bar の親を変えても、ここで数えておかなければ差分更新はこのファイルを解析し直さない
     * （docs/cache-unification-qa.md の「継承したメソッドどうしの突き合わせ」）。どのメソッドどうしが比べられるかを JLS から選ばず、全部数える
     */
    void noteInheritedSignatures(ITypeBinding type) {
        if (type == null) {
            return;
        }
        for (ITypeBinding t : supertypesOf(type)) {
            if (isJdk(t) && !t.isParameterizedType()) {
                continue;
            }
            for (IMethodBinding m : t.getDeclaredMethods()) {
                if (m.isConstructor()) {
                    continue;
                }
                noteReachedType(m.getReturnType(), false);
                for (ITypeBinding e : m.getExceptionTypes()) {
                    noteReachedType(e, false);
                }
            }
        }
    }

    /** {@code java.*} の型か（消去で見る） */
    private static boolean isJdk(ITypeBinding t) {
        String p = packageOf(erasureOf(t));
        return p.equals("java") || p.startsWith("java.");
    }

    /**
     * @param jdkToo {@code java.*} の型も数えるか。false なら {@code java.*} でない型だけを数える（型引数と上限は辿る）
     */
    private void noteReachedType(ITypeBinding t, boolean jdkToo) {
        while (t != null && t.isArray()) {
            t = t.getComponentType();
        }
        if (t == null || t.isPrimitive() || t.isNullType()) {
            return;
        }
        // 辿った型は覚えておき 2 度目は辿らない（T extends Comparable<T> のような自己参照でも止まる）。深さでは打ち切らない。
        // 打ち切ると、深い入れ子の奥の型が黙って抜けるうえ、先に深いところで出会った型の型引数を「辿り終えた」と
        // 覚えてしまい、同じ型の浅い式の型引数まで抜けていた（結果が式の並びに依る）。java.* の型も数えて辿った型は、
        // java.* でない型だけを数える辿り方の分も済んでいる
        if (jdkToo ? !reachedAll.add(t) : (reachedAll.contains(t) || !reachedNonJdk.add(t))) {
            return;
        }
        if (t.isWildcardType()) {
            noteReachedType(t.getBound(), jdkToo);
            return;
        }
        if (t.isTypeVariable() || t.isCapture() || t.isIntersectionType()) {
            ITypeBinding[] bounds = t.getTypeBounds();
            if (bounds != null) {
                for (ITypeBinding b : bounds) {
                    noteReachedType(b, jdkToo);
                }
            }
            if (t.isCapture()) {
                noteReachedType(t.getWildcard(), jdkToo);
            }
            return;
        }
        if (jdkToo || !isJdk(t)) {
            typeNameOf(erasureOf(t));
        }
        // 型引数も数える（List<Foo> の Foo）。a.foos() の型 List<Foo> の Foo は、ソースに名前が無いことがあり、
        // Foo の親を変えると for (Bar b : a.foos()) や m(Collection<? extends Bar>) の解決が変わる（Q85）
        for (ITypeBinding a : t.getTypeArguments()) {
            noteReachedType(a, jdkToo);
        }
        // 非 static の入れ子の型（内部クラス）は、囲む型の型引数も持つ。JDT は Outer<Foo>.Inner の Foo を Inner の
        // 型引数ではなく囲む型（getDeclaringClass() が Outer<Foo>）に置く。2 段（Outer<Foo>.Mid.Inner）でも辿れるよう、
        // 囲む型が型引数を持つかは見ずに辿る
        if (!Modifier.isStatic(t.getModifiers())) {
            noteReachedType(t.getDeclaringClass(), jdkToo);
        }
    }

    /** {@code java.*} の型も数えて辿った型（{@link #noteReachedType(ITypeBinding, boolean)}） */
    private final Set<ITypeBinding> reachedAll = Collections.newSetFromMap(new IdentityHashMap<>());
    /** {@code java.*} でない型だけを数えて辿った型（{@link #noteReachedType(ITypeBinding, boolean)}） */
    private final Set<ITypeBinding> reachedNonJdk = Collections.newSetFromMap(new IdentityHashMap<>());

    /** メソッドの4つ組。宣言型か引数型の名前が取れなければ null */
    MethodRef toRef(IMethodBinding binding) {
        if (binding == null) {
            return null;
        }
        // ジェネリクスの実体化された型ではなく宣言側を基準にする
        IMethodBinding decl = binding.getMethodDeclaration();
        if (decl == null) {
            return null;
        }
        ITypeBinding type = decl.getDeclaringClass();
        if (type == null) {
            return null;
        }
        ITypeBinding erased = type.getErasure();
        if (erased == null) {
            return null;
        }
        String typeFqn = typeNameOf(erased);
        if (typeFqn == null) {
            return null;
        }

        StringBuilder params = new StringBuilder();
        ITypeBinding[] paramTypes = decl.getParameterTypes();
        if (paramTypes != null) {
            for (int i = 0; i < paramTypes.length; i++) {
                if (i > 0) {
                    params.append(",");
                }
                ITypeBinding erasedParam = paramTypes[i].getErasure();
                params.append(qualifiedNameOf(erasedParam != null ? erasedParam : paramTypes[i]));
                // 引数型はメソッドキーの一部。改名されるとキーが変わるので依存に数える
                noteDependency(erasedParam != null ? erasedParam : paramTypes[i]);
            }
        }
        String name = decl.isConstructor() ? MethodRef.CONSTRUCTOR : decl.getName();
        return new MethodRef(packageOf(erased), typeFqn, name, params.toString());
    }

    /** 推移的な親型（型引数を具体化したまま）。循環と多重継承で同じ型を2度辿らないよう鍵で覚える */
    static List<ITypeBinding> supertypesOf(ITypeBinding type) {
        List<ITypeBinding> out = new ArrayList<>(4);
        ArrayDeque<ITypeBinding> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        queue.add(type);
        while (!queue.isEmpty()) {
            ITypeBinding current = queue.poll();
            ITypeBinding parent = current.getSuperclass();
            if (parent != null && seen.add(keyOf(parent))) {
                out.add(parent);
                queue.add(parent);
            }
            ITypeBinding[] interfaces = current.getInterfaces();
            if (interfaces == null) {
                continue;
            }
            for (ITypeBinding iface : interfaces) {
                if (seen.add(keyOf(iface))) {
                    out.add(iface);
                    queue.add(iface);
                }
            }
        }
        return out;
    }

    /** 訪問済みの判定用。バインディングの鍵が取れない型は名前で見る */
    static String keyOf(ITypeBinding t) {
        String key = t.getKey();
        return (key == null || key.isEmpty()) ? t.getQualifiedName() : key;
    }

    /** new された具象型。匿名クラスの場合は匿名型そのもの。取れなければ null */
    String createdTypeOf(ClassInstanceCreation cic) {
        ITypeBinding tb = cic.resolveTypeBinding();
        if (tb == null) {
            IMethodBinding cb = cic.resolveConstructorBinding();
            if (cb != null && cb.getMethodDeclaration() != null) {
                tb = cb.getMethodDeclaration().getDeclaringClass();
            }
        }
        if (tb == null) {
            return null;
        }
        return typeNameOf(erasureOf(tb));
    }
}
