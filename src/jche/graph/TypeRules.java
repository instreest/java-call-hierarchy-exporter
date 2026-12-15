// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.graph;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jche.cache.Origin;
import jche.util.Log;
import jche.util.Messages;

/**
 * 具象型のライブラリ呼び出し規則（種類 C）。「この宣言型（またはこの型のこのメソッド、このファクトリのこのキー）は、
 * この具象型」をライブラリ呼び出し規則の 1 行で書く（docs/call-rules-unification-design.md）。
 *
 * <h2>規則の1行</h2>
 * <pre>
 *   jp.co.xxx.dao.UserDao            =&gt; jp.co.xxx.dao.UserDaoImpl     … C-1 宣言型
 *   jp.co.xxx.dao.UserDao#find       =&gt; jp.co.xxx.dao.CachedUserDao    … C-2 宣言型#メソッド名
 *   jp.co.xxx.DaoFactory#get("USER") =&gt; jp.co.xxx.dao.UserDaoImpl      … C-3 ファクトリ＋キー
 * </pre>
 * C-3 のキーは 3 通り書ける（読み口は {@link FactoryCalls} の 1 か所）。
 * <pre>
 *   #get("USER")                  文字列。コンパイル時定数は値まで評価される
 *   #get(jp.co.app.Kind.USER)     列挙定数。引用符を付けず定数の FQN で書く
 *   #getDao(jp.co.xxx.UserDao.class)  Class リテラル。型の FQN に .class を付ける
 * </pre>
 * 右辺はカンマ区切りで複数書ける。ただし 1 件に絞れたときだけ展開される規則は変わらないので、
 * 複数書いた箇所は {@code [UNEXPANDED:CHA]} になる。
 *
 * <h2>算出の行（キーから型名を組み立てる C-3）</h2>
 * キーを 1 つずつ並べる代わりに、キーを {@code *} で受けて右辺に置き換えの印を書ける。
 * <pre>
 *   jp.co.app.ServiceFactory#get("*")  =&gt; jp.co.app.impl.{Key}Service     … 文字列のキー
 *   jp.co.app.DaoFactory#get(jp.co.app.Kind.*) =&gt; jp.co.app.dao.{KeyCamel}Impl  … 列挙定数（印に入るのは定数名）
 *   jp.co.app.DaoBase#getDao(*.class)  =&gt; {package}.impl.{SimpleName}Impl  … Class リテラル
 * </pre>
 * 印は決まった数種類だけ（{@link #expand}）で、式や正規表現は書けない。ファクトリの中の文字列演算
 * （{@code "jp.co.app.impl." + capitalize(key) + "Service"}）を、利用者が規則として書き写すためのもので、
 * 以前は自前の拡張（Java）に書かせていた。利用者のコードを読み込んで動かす口を無くしたので
 * （CONTRIBUTING.md の 6 節）、設定ファイルで書ける形にした（経緯は docs/computed-call-rules-qa.md）。
 * <ul>
 *   <li>キーを明示した行があれば、そちらが先に当たる（狭いほうが先）</li>
 *   <li>実引数が複数あれば先頭から見て、<b>組み立てた型が解析対象にある最初のキー</b>を使う
 *       （キーでない引数から組み立てた、存在しない型で止まらないため）</li>
 *   <li>組み立てた型が解析対象に無い・その呼び出しの本体を持たないときは、ふつうの行と同じく候補を落として
 *       CHA に戻す。行は他のキーで効いていることがあるので、採用できなかったキーは {@link RuleUsage} が
 *       キーごとに挙げる</li>
 * </ul>
 *
 * <p>型名は完全修飾名でも<b>単純名</b>でもよい（{@link TypeNames}）。単純名が複数の型に当たる
 * ときは使わず、どれのことか分からないと知らせる。誤った型に静かに解決するのを避けるため。
 *
 * <p>引く順番は C-3（ファクトリ＋キー）→ C-2（型＋メソッド）→ C-1（型）。
 * 呼び出しごとに狭いほうを先に見る（同梱の {@link jche.builtin.TypeMappingProvider} と同じ考え方）。
 *
 * <h2>C-3 のキーはどこから来るか</h2>
 * 呼び出し箇所を走査し直す必要は無い。
 * {@code Dao dao = DaoFactory.get("USER"); dao.find();} の {@code dao} の値は、値の表（{@link ValueStore}）の
 * メソッドの戻り値のノード（値がファクトリのメソッドキー、実引数 0 が文字列の葉 {@code USER}）として
 * 既に手元にあり、ここからファクトリのメソッドキーと実引数の値の両方が読める（{@link FactoryCalls}）。
 * 値は切り詰めずに読むので、キーが {@code | ;} を含む行（{@code get("A;B")}）も書いたとおりに引ける。
 * 変数に受けずに続けて呼ぶ形（{@code DaoFactory.get("USER").find()}）でも同じ。
 *
 * <p>キーの値は {@link DataflowResolver#literalValueOf} で引くので、文字列リテラルのほか
 * コンパイル時定数（{@code static final String} の参照、リテラルの連結）も値まで評価される。
 * 表に書くのは<b>定数の単純名ではなく値</b>のほう。
 *
 * <p>列挙定数をキーにしているファクトリ（{@code get(Kind.USER)}）は、引用符を付けずに
 * <b>定数の FQN</b> で書く（{@code #get(jp.co.app.Kind.USER)}）。Java のソースに書く形と同じで、
 * 文字列のキー（引用符あり）と見分けがつく。引用符も修飾名も無い形は読めない行として弾く。
 *
 * <p>実引数は先頭から順に見て、<b>最初に表に載っているキー</b>を使う。多引数のファクトリ
 * （{@code get(scope, "USER")}）でも位置を書かずに済ませるための規則で、どの引数が当たったかで
 * 結果が揺れないよう「先頭から最初の 1 つ」に固定している。
 *
 * <p>効かせる位置は段3（拡張と同じ）で、拡張より先に引く。利用者が表に書いた条件を、
 * ツールの推測（段4 データフロー・段5 Spring DI）より先に効かせるという既存の判断
 * （経緯は docs/instance-analysis-plugin-qa.md の Q24）を引き継ぐ。段0（静的束縛）には効かせない。
 */
public final class TypeRules {

    /** Class リテラルのキーの書き方（{@code jp.co.app.UserDao.class}） */
    private static final String CLASS_SUFFIX = ".class";

    /**
     * 規則の1行。
     *
     * @param declaredType 左辺の型。C-1 / C-2 は呼び出し先を宣言している型、C-3 はファクトリの型
     * @param methodName   左辺のメソッド名。C-1（型だけ）なら空文字
     * @param key          C-3 のキー（ファクトリに渡す値）。C-1 / C-2 なら空文字
     * @param keyKind      キーの種別。{@link Origin#LITERAL}（文字列）・{@link Origin#CONST}（列挙定数）・
     *                     {@link Origin#CLASS}（Class リテラル）のいずれか。
     *                     C-1 / C-2 なら {@code 0}
     * @param candidates   右辺の具象型の FQN
     * @param text         元の行（報告用）
     * @param row          ライブラリ呼び出し規則の何行目か（{@link RuleUsage} の添字）
     * @param derived      算出の行から、ある呼び出しのキーで組み立てた規則なら「キー =&gt; 組み立てた型」。
     *                     採用できなかったときの報告に使う。書いたとおりの行なら空文字
     */
    record Rule(String declaredType, String methodName, String key, char keyKind,
                    String[] candidates, String text, int row, String derived) {

        /** 算出の行（キーを {@code *} で受ける行）か。そのままでは引けず、キーを当てて規則を組み立てる */
        boolean computed() {
            return key.equals(WILDCARD) || (keyKind == Origin.CONST && key.endsWith("." + WILDCARD));
        }
    }

    /** 算出の行で、キーを受ける印 */
    private static final String WILDCARD = "*";
    /** 右辺の置き換えの印（{@code {Key}}） */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z]*)\\}");

    /** C-1 / C-2: 左辺の型ごとの規則。同じ型に C-1 と C-2 が並ぶことがある */
    private final Map<String, List<Rule>> byType = new LinkedHashMap<>();
    /** C-3: "型FQN#メソッド名(キー)" ごとの規則 */
    private final Map<String, Rule> byFactoryKey = new LinkedHashMap<>();
    /** 算出の行: "型FQN#メソッド名" ごと。書いた順（同じ形の行が 2 つあれば、先に書いたほうを使う） */
    private final Map<String, List<Rule>> computedByFactory = new LinkedHashMap<>();
    /** 算出の行にキーを当てて組み立てた規則の覚え書き（同じ呼び出しを経路ごとに何度も引くため） */
    private final Map<String, Rule> derivedRules = new HashMap<>();
    private final RuleUsage usage;
    /** 組み立てた型名を FQN に直し、解析対象にあるかを見る道具。null なら直さない・見ない */
    private final TypeNames typeNames;

    /**
     * @param usage     読み込んだ行
     * @param typeNames 単純名で書かれた型名を FQN に直す道具。null なら直さない
     */
    public TypeRules(RuleUsage usage, TypeNames typeNames) {
        this.usage = usage;
        this.typeNames = typeNames;
        List<RuleUsage.Line> lines = usage.lines();
        for (int row = 0; row < lines.size(); row++) {
            Rule c = parse(lines.get(row).text(), row);
            if (c == null) {
                continue;
            }
            c = withFqn(c, typeNames);
            if (c.key().isEmpty()) {
                byType.computeIfAbsent(c.declaredType(), k -> new ArrayList<>()).add(c);
            } else if (c.computed()) {
                computedByFactory.computeIfAbsent(c.declaredType() + "#" + c.methodName(),
                        k -> new ArrayList<>()).add(c);
            } else {
                // 同じファクトリ・同じキーの行が 2 つあれば、先に書いたほうを使う
                byFactoryKey.putIfAbsent(leftSideOf(c), c);
            }
        }
    }

    /** 規則を 1 行も持たない表（同梱の行は無いので、設定を読まない経路はこれになる） */
    public static TypeRules empty() {
        return new TypeRules(new RuleUsage(List.of()), null);
    }

    /**
     * 単純名で書かれた型名を FQN に直した規則。
     *
     * <p>読み込みのときに 1 回だけ直す。引くたびに直すと、同じ判断を呼び出しの数だけ繰り返すうえ、
     * 「曖昧なので使わなかった」という知らせも呼び出しの数だけ出てしまう。
     */
    private static Rule withFqn(Rule c, TypeNames typeNames) {
        if (typeNames == null) {
            return c;
        }
        String type = resolve(typeNames, c.declaredType(), c.text());
        String[] candidates = new String[c.candidates().length];
        boolean changed = !type.equals(c.declaredType());
        for (int i = 0; i < candidates.length; i++) {
            // 算出の行の右辺は印を含むひな形なので、ここでは直さない（キーを当てて組み立ててから直す）
            candidates[i] = c.computed() ? c.candidates()[i] : resolve(typeNames, c.candidates()[i], c.text());
            changed |= !candidates[i].equals(c.candidates()[i]);
        }
        return changed
                ? new Rule(type, c.methodName(), c.key(), c.keyKind(), candidates, c.text(), c.row(), "")
                : c;
    }

    /** 単純名なら FQN に直す。曖昧なら直さず、どれのことか分からないと知らせる */
    private static String resolve(TypeNames typeNames, String name, String text) {
        List<String> conflicts = typeNames.ambiguousCandidates(name);
        if (!conflicts.isEmpty()) {
            Log.warn(Messages.format("graph.rules.ambiguousType", name, conflicts.size(),
                    String.join(" / ", conflicts), text));
            return name;
        }
        return typeNames.toFqn(name);
    }

    /** 行ごとの利用状況（どの規則が効いたか） */
    public RuleUsage usage() {
        return usage;
    }

    public boolean isEmpty() {
        return byType.isEmpty() && byFactoryKey.isEmpty() && computedByFactory.isEmpty();
    }

    /** ファクトリ＋キーの行（C-3）を持つか。データフローを切った実行で知らせるために使う */
    public boolean hasFactoryRows() {
        return !byFactoryKey.isEmpty() || !computedByFactory.isEmpty();
    }

    /** 1行を読む。形が違えば null（黙って捨てず、呼び出し側がログに出せるよう null を返す） */
    static Rule parse(String line) {
        return parse(line, RuleUsage.NO_ROW);
    }

    /**
     * 左辺に実引数を書いた形（C-3）か。形が違って読めなかったときに、
     * 「キーは引用符で囲む」という助言を添えられるようにするために見分ける
     */
    static boolean hasArguments(String line) {
        String s = (line == null) ? "" : line.trim();
        int arrow = s.indexOf("=>");
        return arrow > 0 && s.substring(0, arrow).indexOf('(') >= 0;
    }

    /**
     * 右辺に波括弧がある行か。読めなかったときに、置き換えの印の書き方の助言を添えるために見分ける
     * （印を使えるのは算出の行だけで、綴りも決まっている）
     */
    static boolean hasPlaceholder(String line) {
        String s = (line == null) ? "" : line;
        int arrow = s.indexOf("=>");
        return arrow > 0 && (s.indexOf('{', arrow) >= 0 || s.indexOf('}', arrow) >= 0);
    }

    /** @param row ライブラリ呼び出し規則の何行目か（利用状況の記録用） */
    private static Rule parse(String line, int row) {
        String s = (line == null) ? "" : line.trim();
        if (s.isEmpty() || s.startsWith("#")) {
            return null;
        }
        int arrow = s.indexOf("=>");
        if (arrow <= 0) {
            return null;
        }
        String left = s.substring(0, arrow).trim();
        String[] candidates = candidatesOf(s.substring(arrow + 2));
        if (left.isEmpty() || candidates.length == 0) {
            return null;
        }
        String key = "";
        char keyKind = 0;
        int open = left.indexOf('(');
        if (open >= 0) {
            if (!left.endsWith(")")) {
                return null;
            }
            String inner = left.substring(open + 1, left.length() - 1).trim();
            if (inner.equals("\"" + WILDCARD + "\"")) {
                // 算出の行。文字列のキーを何でも受け、右辺の印に入れる
                key = WILDCARD;
                keyKind = Origin.LITERAL;
            } else if (inner.equals(WILDCARD + CLASS_SUFFIX)) {
                // 算出の行。Class リテラルを何でも受ける
                key = WILDCARD;
                keyKind = Origin.CLASS;
            } else if (inner.endsWith("." + WILDCARD)
                    && isQualifiedName(inner.substring(0, inner.length() - WILDCARD.length() - 1))) {
                // 算出の行。その列挙型の定数を何でも受ける（印に入るのは定数名）
                key = inner;
                keyKind = Origin.CONST;
            } else if (inner.length() >= 2 && inner.charAt(0) == '"'
                    && inner.charAt(inner.length() - 1) == '"') {
                // "…" で囲んだキー。文字列リテラルとコンパイル時定数の値に当たる
                key = inner.substring(1, inner.length() - 1);
                keyKind = Origin.LITERAL;
            } else if (inner.endsWith(CLASS_SUFFIX)
                    && isQualifiedName(inner.substring(0, inner.length() - CLASS_SUFFIX.length()))) {
                // Class リテラル。Java のソースに書く形（UserDao.class の FQN）に合わせる。
                // 列挙定数より先に見る。「FQN + .class」も修飾名の形をしているため
                key = inner.substring(0, inner.length() - CLASS_SUFFIX.length());
                keyKind = Origin.CLASS;
            } else if (isQualifiedName(inner)) {
                // 修飾名は列挙定数。Java のソースに書く形（Kind.USER の FQN）に合わせる
                key = inner;
                keyKind = Origin.CONST;
            } else {
                return null;
            }
            if (key.isEmpty()) {
                return null;
            }
            left = left.substring(0, open).trim();
        }
        String type = left;
        String methodName = "";
        int hash = left.indexOf('#');
        if (hash >= 0) {
            type = left.substring(0, hash).trim();
            methodName = left.substring(hash + 1).trim();
            if (type.isEmpty() || methodName.isEmpty()) {
                return null;
            }
        }
        if (!key.isEmpty() && methodName.isEmpty()) {
            return null;   // C-3 はメソッド名が要る
        }
        Rule rule = new Rule(type, methodName, key, keyKind, candidates, s, row, "");
        return placeholdersFit(rule) ? rule : null;
    }

    /**
     * 右辺の印が、その行で使える綴りだけか。印を使えるのは算出の行だけで、種別ごとに使える印が決まっている
     * （{@link #expand}）。知らない印・閉じていない波括弧・算出の行でないのに印がある行は、読めない行として弾く
     * （印のまま型名として引くと、一度も当たらない行になるだけで書き間違いに気づけない）
     */
    private static boolean placeholdersFit(Rule rule) {
        for (String candidate : rule.candidates()) {
            Matcher m = PLACEHOLDER.matcher(candidate);
            while (m.find()) {
                if (!rule.computed() || expand(m.group(1), rule.keyKind(), "x.Y") == null) {
                    return false;
                }
            }
            String rest = m.replaceAll("");
            if (rest.indexOf('{') >= 0 || rest.indexOf('}') >= 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * 置き換えの印 1 つを、キーの値で置き換えた文字列。その種別で使えない印なら null。
     *
     * <pre>
     *   文字列のキー・列挙定数（定数名）          例) user_dao        例) USER
     *     {key}        書いたまま                    user_dao            USER
     *     {Key}        先頭の 1 文字だけ大文字       User_dao            USER
     *     {KEY}        全部大文字                    USER_DAO            USER
     *     {KeyCamel}   語ごとに先頭を大文字・残りを小文字にしてつなぐ   UserDao    User
     *     {keyCamel}   同じ。ただし最初の語は全部小文字                 userDao    user
     *   Class リテラル（jp.co.app.dao.UserDao）
     *     {type}        型の FQN                     jp.co.app.dao.UserDao
     *     {package}     最後の区切りより前           jp.co.app.dao
     *     {SimpleName}  最後の区切りより後           UserDao
     * </pre>
     * 語の区切りは {@code _}・{@code -}・{@code .}・空白。変換を増やすときはここに足す
     * （式を書かせる口にはしない。利用者のコードを動かさないという決まりの内側に留める）
     *
     * @param name  印の名前（波括弧の中）
     * @param kind  キーの種別
     * @param value キーの値。列挙定数は定数名、Class リテラルは型の FQN
     */
    static String expand(String name, char kind, String value) {
        if (kind == Origin.CLASS) {
            int dot = value.lastIndexOf('.');
            return switch (name) {
                case "type" -> value;
                case "package" -> (dot < 0) ? "" : value.substring(0, dot);
                case "SimpleName" -> value.substring(dot + 1);
                default -> null;
            };
        }
        return switch (name) {
            case "key" -> value;
            case "Key" -> value.isEmpty() ? value
                    : value.substring(0, 1).toUpperCase(Locale.ROOT) + value.substring(1);
            case "KEY" -> value.toUpperCase(Locale.ROOT);
            case "KeyCamel" -> camel(value, true);
            case "keyCamel" -> camel(value, false);
            default -> null;
        };
    }

    /** {@code USER_DAO} / {@code user-dao} → {@code UserDao}（{@code upperFirst} が false なら {@code userDao}） */
    private static String camel(String value, boolean upperFirst) {
        StringBuilder sb = new StringBuilder(value.length());
        for (String word : value.split("[_\\-.\\s]+")) {
            if (word.isEmpty()) {
                continue;
            }
            String lower = word.toLowerCase(Locale.ROOT);
            if (sb.length() == 0 && !upperFirst) {
                sb.append(lower);
            } else {
                sb.append(lower.substring(0, 1).toUpperCase(Locale.ROOT)).append(lower.substring(1));
            }
        }
        return sb.toString();
    }

    /** 右辺（カンマ区切りの具象型） */
    private static String[] candidatesOf(String right) {
        List<String> out = new ArrayList<>(1);
        for (String one : right.split(",")) {
            String fqn = one.trim();
            if (!fqn.isEmpty()) {
                out.add(fqn);
            }
        }
        return out.toArray(new String[0]);
    }

    /**
     * C-3: レシーバがファクトリの戻り値なら、渡されたキーで規則を引く。無ければ null。
     *
     * @param recv     レシーバの値（値の表の参照。{@link CallGraph#recvNode}）。無ければ {@link ValueStore#NONE}
     * @param dataflow キーの値を引くのに使う
     * @param ctx      この経路で分かっていること。無ければ null
     */
    Rule matchFactory(int recv, DataflowResolver dataflow, DataflowContext ctx) {
        if (!hasFactoryRows() || dataflow.values().kind(recv) != Origin.RETURN) {
            return null;
        }
        List<FactoryCalls.Key> keys = FactoryCalls.keysOf(recv, dataflow, ctx);
        for (FactoryCalls.Key key : keys) {
            Rule hit = byFactoryKey.get(leftSideOf(key.typeAndName(), key.key(), key.kind()));
            if (hit != null) {
                usage.markReached(hit.row());
                return hit;   // 実引数の先頭から見て、最初に表に載っているキーを使う
            }
        }
        if (computedByFactory.isEmpty()) {
            return null;
        }
        // キーを明示した行が無ければ、算出の行。組み立てた型が解析対象にある最初のキーを使う。
        // どのキーでも無ければ最初のものを返す（呼び出し側が採用できず CHA に戻し、採用できなかったキーとして挙がる）
        Rule first = null;
        for (FactoryCalls.Key key : keys) {
            Rule rule = derive(key);
            if (rule == null) {
                continue;
            }
            if (first == null) {
                first = rule;
            }
            if (anyCandidateKnown(rule)) {
                usage.markReached(rule.row());
                return rule;
            }
        }
        if (first != null) {
            usage.markReached(first.row());
        }
        return first;
    }

    /** 算出の行にその呼び出しのキーを当てて、規則を組み立てる。当たる行が無ければ null */
    private Rule derive(FactoryCalls.Key key) {
        List<Rule> rows = computedByFactory.get(key.typeAndName());
        if (rows == null) {
            return null;
        }
        for (Rule row : rows) {
            String value = valueFor(row, key);
            if (value == null) {
                continue;
            }
            return derivedRules.computeIfAbsent(row.row() + "\u0000" + key.kind() + key.key(),
                    k -> derive(row, key, value));
        }
        return null;
    }

    /** その算出の行の印に入れる値。行がそのキーを受けないなら null */
    private static String valueFor(Rule row, FactoryCalls.Key key) {
        if (row.keyKind() != key.kind()) {
            return null;
        }
        if (row.keyKind() != Origin.CONST) {
            return key.key();
        }
        // 列挙定数は「型FQN.定数名」。行に書いた列挙型の定数だけを受け、印には定数名を入れる
        String prefix = row.key().substring(0, row.key().length() - WILDCARD.length());
        String name = key.key().startsWith(prefix) ? key.key().substring(prefix.length()) : "";
        return (name.isEmpty() || name.indexOf('.') >= 0) ? null : name;
    }

    private Rule derive(Rule row, FactoryCalls.Key key, String value) {
        List<String> candidates = new ArrayList<>(row.candidates().length);
        List<String> shown = new ArrayList<>(row.candidates().length);
        for (String template : row.candidates()) {
            Matcher m = PLACEHOLDER.matcher(template);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                m.appendReplacement(sb, Matcher.quoteReplacement(expand(m.group(1), row.keyKind(), value)));
            }
            m.appendTail(sb);
            String name = sb.toString();
            shown.add(name);
            // 型名の形をしていないもの（キーに記号が入っていた）は候補にしない。当てずっぽうの名前で引かない
            if (isTypeName(name)) {
                candidates.add((typeNames == null) ? name : typeNames.toFqn(name));
            }
        }
        String left = leftSideOf(key.typeAndName(), key.key(), key.kind());
        String derived = left.substring(left.indexOf('(') + 1, left.length() - 1) + " => " + String.join(", ", shown);
        return new Rule(row.declaredType(), row.methodName(), key.key(), key.kind(),
                candidates.toArray(new String[0]), row.text(), row.row(), derived);
    }

    /** 組み立てた型のどれかが解析対象にあるか（道具が無ければ、あるものとして扱う） */
    private boolean anyCandidateKnown(Rule rule) {
        if (typeNames == null) {
            return rule.candidates().length > 0;
        }
        for (String candidate : rule.candidates()) {
            if (typeNames.known(candidate)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 呼び出し箇所のレシーバが「ファクトリの戻り値」なら、ライブラリ呼び出し規則に書ける左辺
     * （{@code 型#メソッド("キー")} / {@code 型#メソッド(列挙定数のFQN)}）の候補を、
     * 実引数の位置の順に返す。ファクトリの戻り値でなければ空。
     *
     * <p>読み取りそのものは {@link FactoryCalls} が持つ。ここはそれをライブラリ呼び出し規則の綴りに直すだけ。
     * 絞れなかった呼び出しからひな形を作る側（{@code jche.report.RuleSuggestions}）も
     * これを使うので、ひな形が出す行と実際に引ける行が食い違わない。
     *
     * @param recv レシーバの値（値の表の参照。{@link CallGraph#recvNode}）。無ければ {@link ValueStore#NONE}
     */
    public static List<String> factoryLeftSidesOf(int recv, DataflowResolver dataflow, DataflowContext ctx) {
        List<FactoryCalls.Key> keys = FactoryCalls.keysOf(recv, dataflow, ctx);
        if (keys.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(keys.size());
        for (FactoryCalls.Key key : keys) {
            out.add(leftSideOf(key.typeAndName(), key.key(), key.kind()));
        }
        return out;
    }

    /**
     * C-2 / C-1: その呼び出しの宣言型（とメソッド名）で規則を引く。無ければ null。
     *
     * <p>当たった行には「左辺が一致した」印を付ける。実際に具象型を決められたかは
     * 呼び出し側（{@link CallResolver}）が {@link RuleUsage#markApplied} で付ける。
     * 分けてあるのは、「左辺が一度も一致しない（綴り違い）」と「一致したが右辺を採用できない」を
     * 報告で区別するため。
     *
     * @param declaredType 呼び出し先を宣言している型の FQN
     * @param signature    呼び出し先のシグネチャ（{@code find(java.lang.String)}）
     */
    Rule matchFor(String declaredType, String signature) {
        List<Rule> rows = byType.get(declaredType);
        if (rows == null) {
            return null;
        }
        String methodName = methodNameOf(signature);
        Rule byMethod = null;
        Rule byTypeOnly = null;
        for (Rule c : rows) {
            if (c.methodName().isEmpty()) {
                if (byTypeOnly == null) {
                    byTypeOnly = c;
                }
            } else if (byMethod == null && c.methodName().equals(methodName)) {
                byMethod = c;
            }
        }
        Rule hit = (byMethod != null) ? byMethod : byTypeOnly;
        if (hit != null) {
            usage.markReached(hit.row());
        }
        return hit;
    }

    /**
     * C-3 の索引の鍵＝ライブラリ呼び出し規則に書く左辺の正規形。
     * {@link #factoryLeftSidesOf} が呼び出し箇所から組み立てる形と一致させる
     */
    private static String leftSideOf(Rule c) {
        return leftSideOf(c.declaredType() + "#" + c.methodName(), c.key(), c.keyKind());
    }

    private static String leftSideOf(String typeAndName, String key, char keyKind) {
        String inner = switch (keyKind) {
            case Origin.LITERAL -> "\"" + key + "\"";
            case Origin.CLASS -> key + CLASS_SUFFIX;
            default -> key;
        };
        return typeAndName + "(" + inner + ")";
    }

    /** 修飾名（{@code jp.co.app.Kind.USER}）の形か。列挙定数のキーと、ただの書き間違いを分ける */
    private static boolean isQualifiedName(String s) {
        return s.indexOf('.') >= 0 && isTypeName(s);
    }

    /** 型名（単純名か修飾名）の形か */
    private static boolean isTypeName(String s) {
        for (String part : s.split("\\.", -1)) {
            if (part.isEmpty() || !Character.isJavaIdentifierStart(part.charAt(0))) {
                return false;
            }
            for (int i = 1; i < part.length(); i++) {
                if (!Character.isJavaIdentifierPart(part.charAt(i))) {
                    return false;
                }
            }
        }
        return true;
    }

    /** シグネチャ "find(java.lang.String)" からメソッド名だけを取り出す */
    private static String methodNameOf(String signature) {
        if (signature == null) {
            return "";
        }
        int paren = signature.indexOf('(');
        return (paren < 0) ? signature.trim() : signature.substring(0, paren).trim();
    }
}
