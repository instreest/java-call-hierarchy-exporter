import java.io.IOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.attribute.InnerClassInfo;
import java.lang.classfile.attribute.MethodParameterInfo;
import java.lang.classfile.attribute.RecordComponentInfo;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LineNumber;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDesc;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Java 言語仕様（JLS SE 26）への適合と、javac（JDK 26）との整合を見る検査（test/jls/run.sh から呼ぶ）。
 *
 * <pre>
 *   java JlsCheck.java expect.tsv 出力フォルダ cache-dump.tsv javacのクラスフォルダ
 * </pre>
 *
 * 検査は 2 段ある。
 *
 * <h2>1. 期待値の検査（expect.tsv）</h2>
 * 1 行が 1 つのテストで、JLS の節番号・ID・検査の種類・引数・説明を持つ。節ごとの意味（何が呼ばれるはずか）を
 * 人が書いた期待値で、ツールの出力（call-hierarchy.csv / methods.csv）とキャッシュ（analysis-cache.tsv）に
 * 当てる。種類は {@link #check} の switch を参照。
 *
 * <p>キャッシュはメソッドをブロックの記号表（S 行）の番号で指すので、そのままでは名前で照合できない。
 * run.sh がツールの {@code jche.cache.CacheDump} で記号を 4 列（pkg・typeFqn・名前・引数）に戻した形
 * （{@code build/cache-dump.tsv}）を作って渡すので、ここではその列を位置で読む。この検査は JDK 26 で
 * ソースのまま動かし、ツールのクラスを読み込まない（読み込めない）ため、戻すのはツールに任せている。
 *
 * <h2>2. javac のバイトコードとの突き合わせ</h2>
 * 同じソースを javac 26 でコンパイルしたクラスファイルを {@code java.lang.classfile} で読み、ツールの
 * キャッシュの事実と突き合わせる。人が期待値を書き漏らした呼び出しも、ここで拾える。
 * <ul>
 *   <li>型: javac が作ったクラス（合成のものを除く）と H 行が 1 対 1 であること。名前は JLS 6.7 の正準名、
 *       正準名を持たない型（匿名・ローカル）は JLS 13.1 のバイナリ名で照合する</li>
 *   <li>宣言: javac のメソッド（合成・ブリッジを除く）と D 行が 1 対 1 であること。JLS が「暗黙に宣言される」
 *       と定めるメンバのうち、ソースに本体が無いもの（enum の values/valueOf、record の書かれなかった
 *       アクセサと toString/hashCode/equals）は D 行を持たない作りなので、INFO として数だけ出す</li>
 *   <li>呼び出し: javac の invoke 命令のうち、呼び出し先がこのソースで宣言されたメソッドのものが、すべて
 *       C 行にあること。逆に C 行のうち同じ条件のものが、すべて javac にあること。
 *       照合は（呼び出し元・行・呼び出し先）の組で行う。呼び出し先の宣言は JVMS 5.4.3.3 の手順
 *       （まず親クラス、次に親インターフェース）で所有型から引き直す。javac は JLS 13.1 の通り
 *       「修飾する型」を書くので、宣言した型とは限らないため</li>
 *   <li>ラムダ本体の合成メソッドの番号は javac の版で違い、JLS も決めていないので、ラムダの中の呼び出しは
 *       それを囲む本物のメソッドの呼び出しとして照合する（ラムダを生成した側へ辿る）。
 *       ラムダそのものは（囲む本物のメソッド・行）で照合する</li>
 *   <li>呼び出しを修飾する型（JLS 13.1）: invokevirtual / invokeinterface / invokestatic の所有型が、C 行の qualifier
 *       （空なら呼び出し先を宣言した型）と同じであること。CHA の候補はこの型の部分型から引く</li>
 *   <li>呼び出し命令とディスクリプタ: javac が書いた命令（invokestatic / invokespecial / invokevirtual /
 *       invokeinterface、メソッド参照は invokedynamic）とメソッドディスクリプタ（JVMS 4.3.3）が、C 行から導いたもの
 *       （call-hierarchy.csv の invocation-mode / descriptor 列）と同じであること</li>
 *   <li>ブリッジメソッド: javac が消去後のシグネチャの違う上書きのために作ったブリッジ（JLS 15.12.4.5）には、
 *       対応する O 行があること。親クラスから継承したメソッドがインターフェースのメソッドを実装するためのブリッジ
 *       （{@code class UserRepo extends BaseRepo implements Repo<User>}）なら、ブリッジを置いた型の H 行の
 *       「継承した実装」に載っていること</li>
 * </ul>
 * javac がソースに無い呼び出しを足す翻訳のうち、呼び出し先が JDK のもの（文字列連結・ボックス化・
 * enum の switch の ordinal・null 検査など）は突き合わせの外にある。呼び出し先がこのソースで宣言された
 * ものだけを見るからで、ツールもそれらは JDK の呼び出しとして出力から除く（exclude.packages）。
 */
public final class JlsCheck {

    private static int failures;

    public static void main(String[] args) throws IOException {
        if (args.length != 4) {
            System.err.println("usage: java JlsCheck.java expect.tsv outDir cache-dump.tsv javacClasses");
            System.exit(2);
        }
        Tool tool = Tool.load(Path.of(args[2]), Path.of(args[1]));
        Javac javac = Javac.load(Path.of(args[3]));

        System.out.println("== 期待値の検査（JLS SE 26 の節ごと。test/jls/expect.tsv）");
        checkExpectations(Path.of(args[0]), tool);

        System.out.println("== javac 26 のバイトコードとの突き合わせ（節＝パッケージごと）");
        crossCheck(tool, javac);

        System.out.println(failures == 0 ? "PASS" : "FAIL (" + failures + ")");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void ok(String section, String id, String text) {
        System.out.printf("  OK   JLS %-9s %-28s %s%n", section, id, text);
    }

    private static void ng(String section, String id, String text, List<String> details) {
        failures++;
        System.out.printf("  NG   JLS %-9s %-28s %s%n", section, id, text);
        for (String d : details) {
            System.out.println("         " + d);
        }
    }

    // ================================================================
    // 1. 期待値の検査
    // ================================================================

    private static void checkExpectations(Path expect, Tool tool) throws IOException {
        Set<String> ids = new LinkedHashSet<>();
        for (String line : Files.readAllLines(expect, StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] c = line.split("\t", -1);
            if (c.length != 7) {
                ng("?", "?", "expect.tsv の列数が 7 ではない: " + line, List.of());
                continue;
            }
            String section = c[0];
            String id = c[1];
            if (!ids.add(id)) {
                ng(section, id, "ID が重複している", List.of());
                continue;
            }
            List<String> why = new ArrayList<>();
            if (check(tool, c[2], arg(c[3]), arg(c[4]), arg(c[5]), why)) {
                ok(section, id, c[6]);
            } else {
                ng(section, id, c[6], why);
            }
        }
    }

    private static String arg(String s) {
        return "-".equals(s) ? "" : s;
    }

    /**
     * 1 行の検査。引数のメソッドのキーは {@code 型#名前(引数型,…)}（キャッシュと同じ形。コンストラクタは
     * {@code <init>}）、CSV の呼び出し元は {@code call-hierarchy.csv} の caller 列の {@code at } と
     * {@code (} の間（スタックトレースと同じ形）、呼び出し先は callee 列の表示名。
     */
    private static boolean check(Tool t, String kind, String a, String b, String c, List<String> why) {
        switch (kind) {
            case "call" -> {                    // C 行がある（行は問わない）
                if (t.hasCall(a, b)) {
                    return true;
                }
                why.add("C 行が無い: " + a + " -> " + b);
                why.addAll(t.callsFrom(a));
                return false;
            }
            case "nocall" -> {
                if (!t.hasCall(a, b)) {
                    return true;
                }
                why.add("C 行があってはならない: " + a + " -> " + b);
                return false;
            }
            case "csv" -> {                     // call-hierarchy.csv の行がある（c は resolved-by の前方一致）
                if (t.hasCsv(a, b, c)) {
                    return true;
                }
                why.add("call-hierarchy.csv に行が無い: " + a + " -> " + b
                        + (c.isEmpty() ? "" : " (" + c + ")"));
                why.addAll(t.csvFrom(a));
                return false;
            }
            case "nocsv" -> {
                if (!t.hasCsv(a, b, "")) {
                    return true;
                }
                why.add("call-hierarchy.csv に行があってはならない: " + a + " -> " + b);
                return false;
            }
            case "callcount" -> {               // C 行の数（ソース上の呼び出し箇所の数）
                long n = t.calls.stream().filter(x -> x[0].equals(a) && x[1].equals(b)).count();
                if (String.valueOf(n).equals(c)) {
                    return true;
                }
                why.add("C 行が " + n + " 件（期待は " + c + " 件）: " + a + " -> " + b);
                return false;
            }
            case "path" -> {                    // call-hierarchy 列（先頭が起点）に、「 > 」区切りのノードがこの順で連続して現れる
                if (t.hasPath(a)) {
                    return true;
                }
                why.add("call-hierarchy 列にこの並びが無い: " + a);
                return false;
            }
            case "nopath" -> {
                if (!t.hasPath(a)) {
                    return true;
                }
                why.add("call-hierarchy 列にこの並びがあってはならない: " + a);
                return false;
            }
            case "decl" -> {                    // D 行がある（b は修飾子の語。空なら問わない）
                String mods = t.decls.get(a);
                if (mods != null && (b.isEmpty() || List.of(mods.split(",")).contains(b))) {
                    return true;
                }
                why.add(mods == null ? "D 行が無い: " + a : "D 行の修飾子に " + b + " が無い: " + mods);
                return false;
            }
            case "nodecl" -> {
                if (!t.decls.containsKey(a)) {
                    return true;
                }
                why.add("D 行があってはならない: " + a);
                return false;
            }
            case "type" -> {
                if (t.types.containsKey(a)) {
                    return true;
                }
                why.add("H 行が無い: " + a);
                return false;
            }
            case "override" -> {                // O 行で a が b を上書きしている
                if (t.overrides.getOrDefault(a, List.of()).contains(b)) {
                    return true;
                }
                why.add("O 行が無い: " + a + " -> " + b + "（実際: " + t.overrides.get(a) + "）");
                return false;
            }
            case "nooverride" -> {
                if (!t.overrides.containsKey(a)) {
                    return true;
                }
                why.add("O 行があってはならない: " + a + " -> " + t.overrides.get(a));
                return false;
            }
            case "role" -> {                    // methods.csv の role 列
                String role = t.roles.get(a);
                if (b.equals(role)) {
                    return true;
                }
                why.add("methods.csv の " + a + " の role が " + role + "（期待は " + b + "）");
                return false;
            }
            case "noerror" -> {                 // F 行のエラー数が 0（JDT が構文・型の誤りを報告していない）
                Integer n = t.fileErrors.get(a);
                if (n != null && n == 0) {
                    return true;
                }
                why.add(n == null ? "F 行が無い: " + a : "JDT が報告したエラーが " + n + " 件");
                return false;
            }
            default -> {
                why.add("検査の種類が不明: " + kind);
                return false;
            }
        }
    }

    // ================================================================
    // 2. javac のバイトコードとの突き合わせ
    // ================================================================

    /** 突き合わせる呼び出しの 1 件。呼び出し元はラムダを畳んだ本物のメソッド */
    private record Edge(String caller, int line, String callee) implements Comparable<Edge> {
        @Override
        public int compareTo(Edge o) {
            return toString().compareTo(o.toString());
        }

        @Override
        public String toString() {
            return caller + " -> " + callee + " (行 " + line + ")";
        }
    }

    private static void crossCheck(Tool tool, Javac javac) {
        // 節（＝パッケージの先頭の2段目）ごとに集める
        Map<String, List<String>> problems = new TreeMap<>(JlsCheck::compareSections);
        Map<String, int[]> counts = new TreeMap<>(JlsCheck::compareSections);
        Map<String, List<String>> infos = new TreeMap<>(JlsCheck::compareSections);
        for (String pkg : javac.packages()) {
            problems.put(sectionOf(pkg), new ArrayList<>());
            counts.put(sectionOf(pkg), new int[6]);
            infos.put(sectionOf(pkg), new ArrayList<>());
        }

        // --- 型 ---
        Set<String> javacTypes = javac.toolTypeNames();
        for (String t : javacTypes) {
            String s = sectionOf(javac.packageOfTool(t));
            counts.get(s)[0]++;
            if (!tool.types.containsKey(t)) {
                problems.get(s).add("javac にある型が H 行に無い: " + t);
            }
        }
        for (String t : tool.types.keySet()) {
            if (!javacTypes.contains(t)) {
                problems.computeIfAbsent(sectionOf(tool.types.get(t)), k -> new ArrayList<>())
                        .add("H 行の型が javac に無い: " + t);
            }
        }

        // --- 宣言 ---
        Map<String, Javac.Method> javacDecls = javac.declaredMethods();
        Map<String, Set<String>> implicitMembers = new TreeMap<>();
        for (Map.Entry<String, Javac.Method> e : javacDecls.entrySet()) {
            String s = sectionOf(e.getValue().owner.pkg);
            counts.get(s)[1]++;
            if (tool.decls.containsKey(e.getKey())) {
                continue;
            }
            String implicit = e.getValue().implicitMember();
            if (implicit != null) {
                implicitMembers.computeIfAbsent(s, k -> new TreeSet<>())
                        .add(shortKey(e.getKey()) + "（" + implicit + "）");
            } else {
                problems.get(s).add("javac にあるメソッドが D 行に無い: " + e.getKey());
            }
        }
        for (Map.Entry<String, String> e : tool.decls.entrySet()) {
            if (tool.isLambda(e.getKey()) || javacDecls.containsKey(e.getKey())) {
                continue;
            }
            String type = e.getKey().substring(0, e.getKey().indexOf('#'));
            problems.computeIfAbsent(sectionOf(tool.types.getOrDefault(type, "")), k -> new ArrayList<>())
                    .add("D 行のメソッドが javac に無い: " + e.getKey());
        }

        // --- 呼び出し ---
        Set<Edge> javacEdges = javac.edges();
        Set<Edge> toolEdges = tool.edges(javacTypes);
        // JDT のコンパイル時宣言が、最も特定的な宣言ではなくそれに上書きされた親インターフェースの宣言になった呼び出し
        // （ツールの側の辺）。下の逆向きの突き合わせで「javac は呼ばない」に数えない
        Set<Edge> overriddenDecl = new TreeSet<>();
        for (Edge e : javacEdges) {
            String s = sectionOf(javac.packageOfKey(e.caller));
            counts.get(s)[2]++;
            if (toolEdges.contains(e)) {
                continue;
            }
            Edge parent = overriddenParentDeclaration(e, toolEdges, javac);
            if (parent != null) {
                // class C implements I1, I2（I2 extends I1 が同じ m() を再宣言）の c.m() で、JDT は上書きされた I1.m を
                // 呼び出し先にする（JLS 8.4.8 では C は I1.m を継承しない。JVMS の解決も maximally-specific の I2.m）。
                // 書き手は解決を JDT に任せるのでそのまま C 行になる。読み手の選択（TypeHierarchy#mostSpecific）は
                // I1.m からでも動く本体を I2.m に決めるので、call-hierarchy.csv の行（csv の期待値）は正しい。
                // 突き合わせでは、この形だけを INFO にして記録する（docs/jls-conformance-test-qa.md の Q21）
                overriddenDecl.add(parent);
                infos.get(s).add("JDT のコンパイル時宣言が、最も特定的な宣言ではなく、それに上書きされた親インターフェースの宣言"
                        + "（JLS 8.4.8 では継承されない）: " + e + "（C 行の呼び出し先は " + parent.callee + "）");
            } else if (emittedTwice(e, javacEdges, toolEdges)) {
                // try-with-resources の close() や finally の中の呼び出しは、javac が正常終了の経路と
                // 例外の経路に 1 つずつ書く。ソースの 1 か所がバイトコードの 2 か所（別の行）になる
                infos.get(s).add("javac が同じ呼び出しを別の行にも書いている（finally・try-with-resources の翻訳）: "
                        + e);
            } else if (lineOnly(e, toolEdges)) {
                problems.get(s).add("行番号が違う（javac は " + e.line + " 行）: " + e.caller + " -> " + e.callee
                        + "（ツールは " + linesOf(e, toolEdges) + " 行）");
            } else {
                problems.get(s).add("javac が呼ぶのに C 行に無い: " + e);
            }
        }
        for (Edge e : toolEdges) {
            if (javacEdges.contains(e) || lineOnly(e, javacEdges) || overriddenDecl.contains(e)) {
                continue;
            }
            String s = sectionOf(javac.packageOfKey(e.caller));
            problems.computeIfAbsent(s, k -> new ArrayList<>()).add("C 行にあるのに javac は呼ばない: " + e);
        }

        // --- 呼び出しを修飾する型（JLS 13.1） ---
        // javac の invokevirtual / invokeinterface / invokestatic の所有型は、JLS 13.1 の「修飾する型」そのもの。
        // ツールは C 行の qualifier（空なら呼び出し先を宣言した型）に持つ。両方にある呼び出しで突き合わせる
        Map<Edge, Set<String>> toolQualifiers = tool.qualifiers(javacTypes);
        for (Map.Entry<Edge, Set<String>> e : javac.qualifiers().entrySet()) {
            Set<String> mine = toolQualifiers.get(e.getKey());
            if (mine == null) {
                continue;   // 呼び出しそのものの食い違いは上で数えている
            }
            String s = sectionOf(javac.packageOfKey(e.getKey().caller));
            counts.get(s)[4]++;
            if (!mine.equals(e.getValue()) && !outerStaticBySimpleName(e.getKey(), e.getValue(), mine)) {
                problems.get(s).add("修飾する型が違う（javac は " + e.getValue() + "、ツールは " + mine + "）: "
                        + e.getKey());
            }
        }

        // --- 呼び出し命令とディスクリプタ（call-hierarchy.csv の invocation-mode / descriptor 列の元） ---
        // ツールはクラスファイルを読まず、C 行の修飾子（static・super・viainterface・methodref）とディスクリプタから
        // 命令を導く。javac が実際に書いた命令・ディスクリプタと同じであること
        Map<Edge, Set<String>> toolInvocations = tool.invocations(javacTypes);
        for (Map.Entry<Edge, Set<String>> e : javac.invocations().entrySet()) {
            Set<String> mine = toolInvocations.get(e.getKey());
            if (mine == null) {
                continue;   // 呼び出しそのものの食い違いは上で数えている
            }
            String s = sectionOf(javac.packageOfKey(e.getKey().caller));
            counts.get(s)[5]++;
            // javac はメソッド参照の一部（super::m など）を合成メソッドに訳し、その中から invokespecial などで呼ぶ。
            // ソースに書いてあるのはメソッド参照で、ツールは invokedynamic と書く（合成メソッドの中の命令は訳し方の都合）
            boolean translatedRef = tool.methodRefSites().contains(e.getKey().caller + "@" + e.getKey().line)
                    && mine.stream().allMatch(m -> m.startsWith("invokedynamic "));
            if (!mine.equals(e.getValue()) && !translatedRef) {
                problems.get(s).add("呼び出し命令かディスクリプタが違う（javac は " + e.getValue() + "、ツールは " + mine
                        + "）: " + e.getKey());
            }
        }

        // --- ラムダ（囲む本物のメソッドと行で照合） ---
        Set<String> javacLambdas = javac.lambdaSites();
        Set<String> toolLambdas = tool.lambdaSites();
        Set<String> toolRefs = tool.methodRefSites();
        for (String site : javacLambdas) {
            String s = sectionOf(javac.packageOfKey(site.substring(0, site.lastIndexOf('@'))));
            counts.get(s)[3]++;
            if (!toolLambdas.contains(site) && !toolRefs.contains(site)) {
                problems.get(s).add("javac のラムダが D 行（合成メソッド）に無い: " + site);
            }
        }
        for (String site : toolLambdas) {
            if (!javacLambdas.contains(site)) {
                String s = sectionOf(javac.packageOfKey(site.substring(0, site.lastIndexOf('@'))));
                problems.computeIfAbsent(s, k -> new ArrayList<>())
                        .add("ラムダの合成メソッドが javac に無い: " + site);
            }
        }

        // --- ブリッジメソッドと O 行 ---
        for (Javac.Bridge br : javac.bridges()) {
            String s = sectionOf(br.pkg());
            List<String> ov = tool.overrides.getOrDefault(br.target(), List.of());
            boolean found = ov.stream().anyMatch(k -> k.endsWith("#" + br.bridgeSignature()));
            // 親クラスから継承したメソッドがインターフェースのメソッドを実装するときのブリッジは、ブリッジを置いた型の
            // H 行の「継承した実装」に載る（その型から見たときだけの関係なので O 行には書かない）
            List<String> inherited = tool.inheritedImpls.getOrDefault(br.owner(), List.of());
            found = found || inherited.stream().anyMatch(
                    p -> p.endsWith(">" + br.target()) && p.substring(0, p.indexOf('>')).endsWith("#" + br.bridgeSignature()));
            if (!found) {
                problems.get(s).add("javac のブリッジ " + br.bridgeSignature() + " に対応する O 行も H 行の継承した実装も無い: "
                        + br.owner() + " -> " + br.target() + "（O 行: " + ov + "・継承した実装: " + inherited + "）");
            }
        }

        for (Map.Entry<String, List<String>> e : problems.entrySet()) {
            String s = e.getKey();
            int[] n = counts.getOrDefault(s, new int[6]);
            String summary = String.format(
                    "型 %d・宣言 %d・呼び出し %d（修飾する型 %d・命令とディスクリプタ %d）・ラムダ %d 件が javac と一致",
                    n[0], n[1], n[2], n[4], n[5], n[3]);
            String id = "javac-" + s.replace('.', '_');
            if (e.getValue().isEmpty()) {
                ok(s, id, summary);
            } else {
                ng(s, id, "javac と食い違う（" + e.getValue().size() + " 件）", e.getValue());
            }
            for (String info : infos.getOrDefault(s, List.of())) {
                System.out.println("         INFO " + info);
            }
            Set<String> implicit = implicitMembers.get(s);
            if (implicit != null) {
                System.out.println("         INFO JLS が暗黙に宣言し、ソースに本体の無いメンバは D 行を持たない（"
                        + implicit.size() + " 件）: " + String.join(", ", implicit));
            }
        }
    }

    /** キーの型を単純名にしたもの（{@code a.b.T#m(java.lang.Object)} → {@code T#m(java.lang.Object)}） */
    private static String shortKey(String key) {
        int hash = key.indexOf('#');
        return key.substring(key.lastIndexOf('.', hash) + 1);
    }

    /** javac が同じ呼び出しを別の行にも書いていて、そちらの行はツールと一致している */
    private static boolean emittedTwice(Edge e, Set<Edge> javacEdges, Set<Edge> toolEdges) {
        return toolEdges.stream().anyMatch(t -> t.caller.equals(e.caller) && t.callee.equals(e.callee)
                && t.line != e.line && javacEdges.contains(t));
    }

    /**
     * javac の呼び出し {@code e}（呼び出し先は maximally-specific の宣言）と同じ呼び出し元・行で、ツールの呼び出し先が
     * 同じシグネチャで、それを宣言した型が javac の呼び出し先の型の真の親インターフェースであるもの（JDT が上書きされた
     * 親インターフェースの宣言をコンパイル時宣言にした形）。無ければ null
     */
    private static Edge overriddenParentDeclaration(Edge e, Set<Edge> toolEdges, Javac javac) {
        int hash = e.callee.indexOf('#');
        String type = e.callee.substring(0, hash);
        String sig = e.callee.substring(hash);
        for (Edge t : toolEdges) {
            if (!t.caller.equals(e.caller) || t.line != e.line || !t.callee.endsWith(sig)) {
                continue;
            }
            String toolType = t.callee.substring(0, t.callee.length() - sig.length());
            if (!toolType.equals(type) && javac.isProperSuperinterfaceByToolName(toolType, type)) {
                return t;
            }
        }
        return null;
    }

    private static boolean lineOnly(Edge e, Set<Edge> others) {
        return others.stream().anyMatch(o -> o.caller.equals(e.caller) && o.callee.equals(e.callee));
    }

    private static String linesOf(Edge e, Set<Edge> others) {
        return String.join(",", others.stream()
                .filter(o -> o.caller.equals(e.caller) && o.callee.equals(e.callee))
                .map(o -> String.valueOf(o.line)).sorted().toList());
    }

    /**
     * 内部クラスから、外側の型が継承した static メソッドを単純名で呼ぶ形か。JLS 13.1 の修飾する型は「そのメソッドを
     * メンバに持つ最も内側の囲む型」（ツールはこれを書く）だが、javac は宣言した型を所有型に書く。動くメソッドは同じで、
     * 仕様の側に合わせているので食い違いに数えない
     */
    static boolean outerStaticBySimpleName(Edge e, Set<String> javac, Set<String> tool) {
        String callerType = e.caller.substring(0, e.caller.indexOf('#'));
        String calleeType = e.callee.substring(0, e.callee.indexOf('#'));
        if (!javac.equals(Set.of(calleeType))) {
            return false;
        }
        for (String t : tool) {
            if (!callerType.startsWith(t + ".")) {
                return false;
            }
        }
        return true;
    }

    /**
     * パッケージ名から JLS の節番号を作る（{@code jls.s08_04_08.a} → {@code 8.4.8}）。
     * 無名パッケージはコンパクトなコンパイル単位（§7.3）だけが置かれている。
     */
    static String sectionOf(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return "7.3";
        }
        String[] parts = pkg.split("\\.");
        if (parts.length < 2 || !parts[1].startsWith("s")) {
            return pkg;
        }
        StringBuilder sb = new StringBuilder();
        for (String n : parts[1].substring(1).split("_")) {
            if (sb.length() > 0) {
                sb.append('.');
            }
            sb.append(Integer.parseInt(n));
        }
        return sb.toString();
    }

    private static int compareSections(String a, String b) {
        String[] x = a.split("\\.");
        String[] y = b.split("\\.");
        for (int i = 0; i < Math.min(x.length, y.length); i++) {
            int c = Integer.compare(num(x[i]), num(y[i]));
            if (c != 0) {
                return c;
            }
        }
        return Integer.compare(x.length, y.length);
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    // ================================================================
    // ツールの出力とキャッシュ
    // ================================================================

    private static final class Tool {
        /** H 行: 型 → パッケージ */
        final Map<String, String> types = new LinkedHashMap<>();
        /** D 行: キー → 修飾子 */
        final Map<String, String> decls = new LinkedHashMap<>();
        /** D 行の宣言行 */
        final Map<String, Integer> declLines = new HashMap<>();
        /** O 行: キー → 上書き先のキー */
        final Map<String, List<String>> overrides = new HashMap<>();
        /** H 行の継承した実装: 型 → 「実装される側のキー&gt;実装する側のキー」 */
        final Map<String, List<String>> inheritedImpls = new HashMap<>();
        /** C 行（呼び出し元, 呼び出し先, 行, 呼び出し先の修飾子, 修飾する型） */
        final List<String[]> calls = new ArrayList<>();
        /** M 行（呼び出し元, 行, 種別） */
        final List<String[]> functionals = new ArrayList<>();
        /** F 行: 相対パス → エラー数 */
        final Map<String, Integer> fileErrors = new HashMap<>();
        /** call-hierarchy.csv（caller, implementation, resolved-by） */
        final List<String[]> csv = new ArrayList<>();
        /** call-hierarchy.csv の call-hierarchy 列（先頭が起点で、その先のノードが続く） */
        final List<List<String>> paths = new ArrayList<>();
        /** methods.csv: method → role */
        final Map<String, String> roles = new HashMap<>();

        static Tool load(Path cache, Path outDir) throws IOException {
            Tool t = new Tool();
            for (String line : Files.readAllLines(cache, StandardCharsets.UTF_8)) {
                String[] c = line.split("\t", -1);
                switch (c[0]) {
                    case "H" -> {
                        t.types.put(c[1], c[4]);
                        if (c.length > 7 && !c[7].isEmpty()) {
                            t.inheritedImpls.put(c[1], List.of(c[7].split(";")));
                        }
                    }
                    case "D" -> {
                        String key = key(c[2], c[3], c[4]);
                        t.decls.put(key, c[7]);
                        t.declLines.put(key, Integer.parseInt(c[5]));
                    }
                    case "O" -> t.overrides.put(key(c[2], c[3], c[4]), List.of(c[5].split(";")));
                    case "C" -> t.calls.add(new String[] {
                            key(c[2], c[3], c[4]), key(c[6], c[7], c[8]), c[9], c[10],
                            c.length > 13 ? c[13] : "", c.length > 18 ? c[18] : ""});
                    case "M" -> t.functionals.add(new String[] {key(c[3], c[4], c[5]), c[1], c[7]});
                    case "F" -> t.fileErrors.put(c[1], Integer.parseInt(c[3]));
                    default -> {
                    }
                }
            }
            for (List<String> row : readCsv(outDir.resolve("call-hierarchy.csv"))) {
                String caller = row.get(0);
                if (caller.startsWith("at ") && caller.indexOf('(') > 0) {
                    caller = caller.substring(3, caller.indexOf('('));
                }
                t.csv.add(new String[] {caller, row.get(6), row.get(7)});
                t.paths.add(row.subList(10, row.size()));
            }
            for (List<String> row : readCsv(outDir.resolve("methods.csv"))) {
                t.roles.put(row.get(0), row.get(8));
            }
            return t;
        }

        static String key(String type, String method, String params) {
            return type + "#" + method + "(" + params + ")";
        }

        boolean hasCall(String caller, String callee) {
            return calls.stream().anyMatch(c -> c[0].equals(caller) && c[1].equals(callee));
        }

        List<String> callsFrom(String caller) {
            return calls.stream().filter(c -> c[0].equals(caller))
                    .map(c -> "  実際の C 行: " + c[1] + " (行 " + c[2] + ")").toList();
        }

        boolean hasCsv(String caller, String callee, String resolvedBy) {
            return csv.stream().anyMatch(r -> r[0].equals(caller) && r[1].equals(callee)
                    && r[2].startsWith(resolvedBy));
        }

        List<String> csvFrom(String caller) {
            return csv.stream().filter(r -> r[0].equals(caller)).map(r -> "  実際の行: " + r[1] + " " + r[2])
                    .distinct().toList();
        }

        boolean hasPath(String arrows) {
            List<String> want = List.of(arrows.split(" > "));
            for (List<String> path : paths) {
                for (int i = 0; i + want.size() <= path.size(); i++) {
                    if (path.subList(i, i + want.size()).equals(want)) {
                        return true;
                    }
                }
            }
            return false;
        }

        boolean isLambda(String key) {
            String mods = decls.get(key);
            return mods != null && List.of(mods.split(",")).contains("lambda");
        }

        /** ラムダの合成メソッド → それを生成した側（C 行の呼び出し先がラムダのもの） */
        private Map<String, Set<String>> lambdaParents() {
            Map<String, Set<String>> parents = new HashMap<>();
            for (String[] c : calls) {
                if (isLambda(c[1])) {
                    parents.computeIfAbsent(c[1], k -> new TreeSet<>()).add(c[0]);
                }
            }
            return parents;
        }

        /** ラムダを畳んだ本物のメソッド（ラムダでなければ自分） */
        private Set<String> roots(String key, Map<String, Set<String>> parents) {
            if (!isLambda(key)) {
                return Set.of(key);
            }
            Set<String> out = new TreeSet<>();
            for (String p : parents.getOrDefault(key, Set.of())) {
                out.addAll(roots(p, parents));
            }
            return out;
        }

        /** 呼び出し先がソースの型（javac が作った型）の C 行。ラムダの生成の辺は除く */
        Set<Edge> edges(Set<String> sourceTypes) {
            Map<String, Set<String>> parents = lambdaParents();
            Set<Edge> out = new TreeSet<>();
            for (String[] c : calls) {
                String calleeType = c[1].substring(0, c[1].indexOf('#'));
                if (isLambda(c[1]) || !sourceTypes.contains(calleeType)) {
                    continue;
                }
                for (String root : roots(c[0], parents)) {
                    out.add(new Edge(root, Integer.parseInt(c[2]), c[1]));
                }
            }
            return out;
        }

        /**
         * 呼び出しごとの修飾する型（JLS 13.1）。C 行の qualifier、空なら呼び出し先を宣言した型。
         * 呼び出し先がソースの型（javac が作った型）のものだけ
         */
        Map<Edge, Set<String>> qualifiers(Set<String> sourceTypes) {
            Map<String, Set<String>> parents = lambdaParents();
            Map<Edge, Set<String>> out = new HashMap<>();
            for (String[] c : calls) {
                String calleeType = c[1].substring(0, c[1].indexOf('#'));
                if (isLambda(c[1]) || !sourceTypes.contains(calleeType)) {
                    continue;
                }
                String q = c[4].isEmpty() ? calleeType : c[4];
                for (String root : roots(c[0], parents)) {
                    out.computeIfAbsent(new Edge(root, Integer.parseInt(c[2]), c[1]), k -> new TreeSet<>()).add(q);
                }
            }
            return out;
        }

        /**
         * 呼び出しごとの「命令 ディスクリプタ」。命令は、ツールの出力（invocation-mode 列）と同じ決め方で C 行の
         * 修飾子から導く（jche.report.InvokedMethod#modeOf）。コンストラクタは除く（クラスファイルのコンストラクタの
         * 引数には、外側のインスタンス・enum の name/ordinal・取り込んだ変数が足され、ソースからは決まらないので、
         * ツールはディスクリプタを持たない）。呼び出し先がソースの型（javac が作った型）のものだけ
         */
        Map<Edge, Set<String>> invocations(Set<String> sourceTypes) {
            Map<String, Set<String>> parents = lambdaParents();
            Map<Edge, Set<String>> out = new HashMap<>();
            for (String[] c : calls) {
                String calleeType = c[1].substring(0, c[1].indexOf('#'));
                if (isLambda(c[1]) || !sourceTypes.contains(calleeType) || c[1].contains("#<init>(")) {
                    continue;
                }
                List<String> mods = List.of(c[3].split(","));
                String mode;
                if (mods.contains("methodref")) {
                    mode = "invokedynamic";
                } else if (mods.contains("static")) {
                    mode = "invokestatic";
                } else if (mods.contains("super")) {
                    mode = "invokespecial";
                } else {
                    mode = mods.contains("viainterface") ? "invokeinterface" : "invokevirtual";
                }
                for (String root : roots(c[0], parents)) {
                    out.computeIfAbsent(new Edge(root, Integer.parseInt(c[2]), c[1]), k -> new TreeSet<>())
                            .add(mode + " " + c[5]);
                }
            }
            return out;
        }

        /** ラムダの合成メソッドを「囲む本物のメソッド@行」で表したもの */
        Set<String> lambdaSites() {
            Map<String, Set<String>> parents = lambdaParents();
            Set<String> out = new TreeSet<>();
            for (String key : decls.keySet()) {
                if (!isLambda(key)) {
                    continue;
                }
                for (String root : roots(key, parents)) {
                    out.add(root + "@" + declLines.get(key));
                }
            }
            return out;
        }

        /**
         * メソッド参照を書いた場所（M 行の種別 methodref / ctorref）。javac はメソッド参照の一部
         * （super::m・配列の ::new など）を合成メソッドにするので、javac のラムダとの照合で使う
         */
        Set<String> methodRefSites() {
            Map<String, Set<String>> parents = lambdaParents();
            Set<String> out = new TreeSet<>();
            for (String[] m : functionals) {
                if (!"lambda".equals(m[2])) {
                    for (String root : roots(m[0], parents)) {
                        out.add(root + "@" + m[1]);
                    }
                }
            }
            return out;
        }
    }

    /** 引用符に対応した最小限の CSV の読み取り（BOM を除く） */
    static List<List<String>> readCsv(Path path) throws IOException {
        String text = Files.readString(path, StandardCharsets.UTF_8);
        if (text.startsWith("﻿")) {
            text = text.substring(1);
        }
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else if (ch == '"') {
                    quoted = false;
                } else {
                    cell.append(ch);
                }
            } else if (ch == '"') {
                quoted = true;
            } else if (ch == ',') {
                row.add(cell.toString());
                cell.setLength(0);
            } else if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                row.add(cell.toString());
                cell.setLength(0);
                rows.add(row);
                row = new ArrayList<>();
            } else {
                cell.append(ch);
            }
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        return rows.isEmpty() ? rows : rows.subList(1, rows.size());   // 見出し行を除く
    }

    // ================================================================
    // javac のクラスファイル
    // ================================================================

    private static final class Javac {
        /** 内部名（q/A$B）→ クラス */
        final Map<String, Cls> classes = new TreeMap<>();

        final class Cls {
            final ClassModel model;
            final String internal;
            final String pkg;
            final boolean synthetic;
            final List<Method> methods = new ArrayList<>();

            Cls(ClassModel model) {
                this.model = model;
                this.internal = model.thisClass().asInternalName();
                int slash = internal.lastIndexOf('/');
                this.pkg = (slash < 0) ? "" : internal.substring(0, slash).replace('/', '.');
                this.synthetic = model.flags().has(AccessFlag.SYNTHETIC);
            }

            boolean isEnum() {
                return model.flags().has(AccessFlag.ENUM);
            }

            /**
             * ツールの型名。JLS 6.7 の正準名があればそれ（メンバ型は外側の型名 + "." + 単純名）、
             * 無ければ（匿名・ローカルと、その中のメンバ）JLS 13.1 のバイナリ名
             */
            String toolName() {
                String canonical = canonicalName(internal);
                return canonical != null ? canonical : internal.replace('/', '.');
            }

            List<String> recordComponents() {
                return model.findAttribute(Attributes.record())
                        .map(r -> r.components().stream().map(RecordComponentInfo::name)
                                .map(u -> u.stringValue()).toList())
                        .orElse(List.of());
            }
        }

        final class Method {
            final Cls owner;
            final MethodModel model;
            final String name;
            final MethodTypeDesc type;

            Method(Cls owner, MethodModel model) {
                this.owner = owner;
                this.model = model;
                this.name = model.methodName().stringValue();
                this.type = model.methodTypeSymbol();
            }

            boolean synthetic() {
                return model.flags().has(AccessFlag.SYNTHETIC);
            }

            boolean bridge() {
                return model.flags().has(AccessFlag.BRIDGE);
            }

            boolean lambda() {
                return synthetic() && name.startsWith("lambda$");
            }

            /**
             * ツールのキー。コンストラクタは javac が足した引数（外側のインスタンスは mandated、enum の
             * name/ordinal と取り込んだ変数は synthetic。MethodParameters に印がある）を除いた
             * ソース上の引数で作る
             */
            String key() {
                List<ClassDesc> params = type.parameterList();
                List<String> names = new ArrayList<>();
                List<MethodParameterInfo> infos = model.findAttribute(Attributes.methodParameters())
                        .map(a -> a.parameters()).orElse(List.of());
                for (int i = 0; i < params.size(); i++) {
                    if ("<init>".equals(name) && i < infos.size() && compilerAdded(infos.get(i))) {
                        continue;
                    }
                    names.add(typeName(params.get(i)));
                }
                if (lambda()) {
                    names.clear();   // ツールは合成メソッドに引数を持たせない
                }
                return owner.toolName() + "#" + name + "(" + String.join(",", names) + ")";
            }

            /**
             * コンストラクタの引数のうち javac が足したもの。取り込んだ変数と enum の name/ordinal は
             * synthetic。外側のインスタンス（{@code this$0}）は mandated（JLS 8.8.1 で暗黙に宣言される）。
             * コンパクトな正準コンストラクタの引数も mandated だが、こちらはソース上の成分なので残す
             */
            private static boolean compilerAdded(MethodParameterInfo p) {
                int f = p.flagsMask();
                if ((f & 0x1000) != 0) {
                    return true;
                }
                return (f & 0x8000) != 0
                        && p.name().map(n -> n.stringValue().startsWith("this$")).orElse(false);
            }

            /** JLS が暗黙に宣言し、ソースに本体の無いメンバなら、その根拠の節。違えば null */
            String implicitMember() {
                String d = type.descriptorString();
                if (owner.isEnum() && model.flags().has(AccessFlag.STATIC)
                        && ("values".equals(name) && d.startsWith("()")
                            || "valueOf".equals(name) && d.startsWith("(Ljava/lang/String;)"))) {
                    return "§8.9.3";
                }
                List<String> comps = owner.recordComponents();
                if (!comps.isEmpty()) {
                    if (comps.contains(name) && d.startsWith("()")) {
                        return "§8.10.3";
                    }
                    if ("toString".equals(name) && d.equals("()Ljava/lang/String;")
                            || "hashCode".equals(name) && d.equals("()I")
                            || "equals".equals(name) && d.equals("(Ljava/lang/Object;)Z")) {
                        return "§8.10.3";
                    }
                }
                return null;
            }
        }

        record Bridge(String pkg, String owner, String bridgeSignature, String target) {
        }

        static Javac load(Path dir) throws IOException {
            Javac j = new Javac();
            List<Path> files;
            try (Stream<Path> s = Files.walk(dir)) {
                files = s.filter(p -> p.toString().endsWith(".class")).sorted().toList();
            }
            for (Path p : files) {
                ClassModel cm = ClassFile.of().parse(Files.readAllBytes(p));
                Cls c = j.new Cls(cm);
                for (MethodModel mm : cm.methods()) {
                    c.methods.add(j.new Method(c, mm));
                }
                j.classes.put(c.internal, c);
            }
            return j;
        }

        /** 正準名。無ければ null（JLS 6.7: ローカル・匿名クラスとそのメンバは正準名を持たない） */
        String canonicalName(String internal) {
            Cls c = classes.get(internal);
            if (c == null) {
                return internal.replace('/', '.').replace('$', '.');   // JDK の型（メンバ型だけが $ を持つ）
            }
            Optional<InnerClassInfo> self = c.model.findAttribute(Attributes.innerClasses())
                    .flatMap(a -> a.classes().stream()
                            .filter(i -> i.innerClass().asInternalName().equals(internal)).findFirst());
            if (self.isEmpty()) {
                return internal.replace('/', '.');   // トップレベル
            }
            InnerClassInfo info = self.get();
            if (info.outerClass().isEmpty() || info.innerName().isEmpty()) {
                return null;   // 匿名・ローカル
            }
            String outer = canonicalName(info.outerClass().get().asInternalName());
            return (outer == null) ? null : outer + "." + info.innerName().get().stringValue();
        }

        String typeName(ClassDesc d) {
            if (d.isPrimitive()) {
                return d.displayName();
            }
            if (d.isArray()) {
                return typeName(d.componentType()) + "[]";
            }
            String internal = d.descriptorString().substring(1, d.descriptorString().length() - 1);
            Cls c = classes.get(internal);
            return (c != null) ? c.toolName() : canonicalName(internal);
        }

        List<String> packages() {
            return classes.values().stream().filter(c -> !c.synthetic).map(c -> c.pkg).distinct().toList();
        }

        Set<String> toolTypeNames() {
            Set<String> out = new TreeSet<>();
            for (Cls c : classes.values()) {
                if (!c.synthetic) {
                    out.add(c.toolName());
                }
            }
            return out;
        }

        String packageOfTool(String toolType) {
            for (Cls c : classes.values()) {
                if (c.toolName().equals(toolType)) {
                    return c.pkg;
                }
            }
            return "";
        }

        String packageOfKey(String key) {
            return packageOfTool(key.substring(0, key.indexOf('#')));
        }

        /** 合成・ブリッジでないメソッド（キー → メソッド） */
        Map<String, Method> declaredMethods() {
            Map<String, Method> out = new TreeMap<>();
            for (Cls c : classes.values()) {
                if (c.synthetic) {
                    continue;
                }
                for (Method m : c.methods) {
                    if (!m.synthetic() && !m.bridge()) {
                        out.put(m.key(), m);
                    }
                }
            }
            return out;
        }

        /**
         * 呼び出し先の宣言を引き直す（JVMS 5.4.3.3 / 5.4.3.4: 所有型、その親クラスを順に、次に親インターフェース）。
         * 親インターフェースの段は、連鎖の型が実装するインターフェースを推移的に集め、名前とディスクリプタの一致する
         * private・static でない宣言（JVMS 5.4.3.3 の手順 3・4）をすべて拾ってから、<b>maximally-specific</b>
         * （宣言した型が、ほかの宣言した型の真の親インターフェースでないもの）に絞る。非 abstract がちょうど 1 つならそれ、
         * そうでなければ絞った中の幅優先で最初のもの（JVM なら任意に選ぶ形。JLS ではコンパイルエラーになる）。
         * 幅優先の最初の一致を採ると、{@code interface I2 extends I1} が同じ {@code m()} を宣言し
         * {@code class C implements I1, I2} で I1 が先に並ぶ形で、上書きされた I1.m に引き直してしまい、
         * ツール本体（{@code TypeHierarchy#mostSpecific}）とずれる（Issue #187）。
         * このソースの型で見つからなければ null（JDK のメソッド）
         */
        Method resolve(String owner, String name, String desc) {
            List<Cls> chain = new ArrayList<>();
            for (Cls c = classes.get(owner); c != null;
                    c = c.model.superclass().map(e -> classes.get(e.asInternalName())).orElse(null)) {
                chain.add(c);
                Method m = find(c, name, desc);
                if (m != null) {
                    return m;
                }
            }
            List<Method> found = new ArrayList<>();
            ArrayList<Cls> queue = new ArrayList<>(chain);
            Set<String> seen = new java.util.HashSet<>();
            while (!queue.isEmpty()) {
                Cls c = queue.remove(0);
                for (ClassEntry ie : c.model.interfaces()) {
                    Cls i = classes.get(ie.asInternalName());
                    if (i != null && seen.add(i.internal)) {
                        Method m = find(i, name, desc);
                        if (m != null && !m.model.flags().has(AccessFlag.PRIVATE)
                                && !m.model.flags().has(AccessFlag.STATIC)) {
                            found.add(m);
                        }
                        queue.add(i);
                    }
                }
            }
            List<Method> specific = new ArrayList<>();
            for (Method m : found) {
                boolean overridden = false;
                for (Method other : found) {
                    if (other != m && isProperSuperinterface(m.owner, other.owner)) {
                        overridden = true;
                        break;
                    }
                }
                if (!overridden) {
                    specific.add(m);
                }
            }
            List<Method> concrete = specific.stream().filter(m -> !m.model.flags().has(AccessFlag.ABSTRACT)).toList();
            if (concrete.size() == 1) {
                return concrete.get(0);
            }
            return specific.isEmpty() ? null : specific.get(0);
        }

        /** {@code sup} が {@code sub} の真の親インターフェースか（このソースの型の範囲で推移的に辿る） */
        private boolean isProperSuperinterface(Cls sup, Cls sub) {
            ArrayList<Cls> queue = new ArrayList<>(List.of(sub));
            Set<String> seen = new java.util.HashSet<>();
            while (!queue.isEmpty()) {
                Cls c = queue.remove(0);
                for (ClassEntry ie : c.model.interfaces()) {
                    Cls i = classes.get(ie.asInternalName());
                    if (i == null || !seen.add(i.internal)) {
                        continue;
                    }
                    if (i == sup) {
                        return true;
                    }
                    queue.add(i);
                }
            }
            return false;
        }

        /**
         * ツールの型名 {@code toolSup} が {@code toolSub} の真の親インターフェースか。
         * 突き合わせで、JDT のコンパイル時宣言が上書きされた親インターフェースの宣言になる形を見分けるのに使う
         */
        boolean isProperSuperinterfaceByToolName(String toolSup, String toolSub) {
            Cls sup = null;
            Cls sub = null;
            for (Cls c : classes.values()) {
                if (c.toolName().equals(toolSup)) {
                    sup = c;
                } else if (c.toolName().equals(toolSub)) {
                    sub = c;
                }
            }
            return sup != null && sub != null && sup.model.flags().has(AccessFlag.INTERFACE)
                    && isProperSuperinterface(sup, sub);
        }

        private static Method find(Cls c, String name, String desc) {
            for (Method m : c.methods) {
                if (m.name.equals(name) && m.type.descriptorString().equals(desc)) {
                    return m;
                }
            }
            return null;
        }

        /**
         * 呼び出し 1 件（呼び出し元のメソッド・行・呼び出し先）と、ラムダの生成 1 件。
         * {@code qualifier} は invokevirtual / invokeinterface / invokestatic の所有型（JLS 13.1 の修飾する型）を
         * ツールの型名にしたもの。それ以外（コンストラクタ・super・private・invokedynamic）は null。
         * {@code invocation} は「命令 ディスクリプタ」（メソッド参照は invokedynamic と参照先のディスクリプタ）。
         * ラムダの生成は null
         */
        private record Site(Method caller, int line, Method callee, boolean lambda, String qualifier,
                            String invocation) {
        }

        private List<Site> sites;

        List<Site> sites() {
            if (sites != null) {
                return sites;
            }
            sites = new ArrayList<>();
            for (Cls c : classes.values()) {
                if (c.synthetic) {
                    continue;   // enum の switch の表を持つ合成クラスなど
                }
                for (Method m : c.methods) {
                    if (m.bridge() || (m.synthetic() && !m.lambda())) {
                        continue;   // ブリッジ・$values など、ソースに無いメソッドの中身
                    }
                    Optional<CodeModel> code = m.model.code();
                    if (code.isEmpty()) {
                        continue;
                    }
                    int line = -1;
                    for (CodeElement e : code.get()) {
                        if (e instanceof LineNumber ln) {
                            line = ln.line();
                        } else if (e instanceof InvokeInstruction ii) {
                            Method target = resolve(ii.owner().asInternalName(), ii.name().stringValue(),
                                    ii.typeSymbol().descriptorString());
                            if (target != null && !target.synthetic()) {
                                boolean virtual = ii.opcode() == Opcode.INVOKESTATIC
                                        || (ii.opcode() == Opcode.INVOKEVIRTUAL
                                        || ii.opcode() == Opcode.INVOKEINTERFACE)
                                        && !target.model.flags().has(AccessFlag.PRIVATE);
                                sites.add(new Site(m, line, target, false,
                                        virtual ? typeName(ii.owner().asSymbol()) : null,
                                        ii.opcode().name().toLowerCase(java.util.Locale.ROOT) + " "
                                                + ii.typeSymbol().descriptorString()));
                            }
                        } else if (e instanceof InvokeDynamicInstruction indy) {
                            addIndy(m, line, indy);
                        }
                    }
                }
            }
            return sites;
        }

        /**
         * invokedynamic のうち LambdaMetafactory のもの。実装メソッドが合成のラムダ本体ならラムダの生成、
         * そうでなければメソッド参照（§15.13.3）なので、参照先への呼び出しとして数える
         */
        private void addIndy(Method m, int line, InvokeDynamicInstruction indy) {
            if (!indy.bootstrapMethod().owner().descriptorString()
                    .equals("Ljava/lang/invoke/LambdaMetafactory;")) {
                return;
            }
            List<ConstantDesc> bsArgs = indy.bootstrapArgs();
            if (bsArgs.size() < 2 || !(bsArgs.get(1) instanceof DirectMethodHandleDesc impl)) {
                return;
            }
            String owner = impl.owner().descriptorString();
            owner = owner.substring(1, owner.length() - 1);
            Method target = resolve(owner, impl.methodName(), impl.lookupDescriptor());
            if (target == null) {
                return;
            }
            if (target.lambda()) {
                sites.add(new Site(m, line, target, true, null, null));
            } else if (!target.synthetic()) {
                sites.add(new Site(m, line, target, false, null, "invokedynamic " + impl.lookupDescriptor()));
            }
        }

        private Map<Method, Set<Method>> lambdaParents() {
            Map<Method, Set<Method>> parents = new HashMap<>();
            for (Site s : sites()) {
                if (s.lambda) {
                    parents.computeIfAbsent(s.callee, k -> new LinkedHashSet<>()).add(s.caller);
                }
            }
            return parents;
        }

        private Set<String> roots(Method m, Map<Method, Set<Method>> parents) {
            if (!m.lambda()) {
                return Set.of(m.key());
            }
            Set<String> out = new TreeSet<>();
            for (Method p : parents.getOrDefault(m, Set.of())) {
                out.addAll(roots(p, parents));
            }
            return out;
        }

        Set<Edge> edges() {
            Map<Method, Set<Method>> parents = lambdaParents();
            Set<Edge> out = new TreeSet<>();
            for (Site s : sites()) {
                if (s.lambda) {
                    continue;
                }
                for (String root : roots(s.caller, parents)) {
                    out.add(new Edge(root, s.line, s.callee.key()));
                }
            }
            return out;
        }

        /** invokevirtual / invokeinterface / invokestatic の呼び出しごとの所有型（JLS 13.1 の修飾する型） */
        Map<Edge, Set<String>> qualifiers() {
            Map<Method, Set<Method>> parents = lambdaParents();
            Map<Edge, Set<String>> out = new HashMap<>();
            for (Site s : sites()) {
                if (s.lambda || s.qualifier == null) {
                    continue;
                }
                for (String root : roots(s.caller, parents)) {
                    out.computeIfAbsent(new Edge(root, s.line, s.callee.key()), k -> new TreeSet<>())
                            .add(s.qualifier);
                }
            }
            return out;
        }

        /** 呼び出しごとの「命令 ディスクリプタ」。コンストラクタは除く（ツールがディスクリプタを持たない） */
        Map<Edge, Set<String>> invocations() {
            Map<Method, Set<Method>> parents = lambdaParents();
            Map<Edge, Set<String>> out = new HashMap<>();
            for (Site s : sites()) {
                if (s.lambda || s.invocation == null || s.callee.name.equals("<init>")) {
                    continue;
                }
                for (String root : roots(s.caller, parents)) {
                    out.computeIfAbsent(new Edge(root, s.line, s.callee.key()), k -> new TreeSet<>())
                            .add(s.invocation);
                }
            }
            return out;
        }

        Set<String> lambdaSites() {
            Map<Method, Set<Method>> parents = lambdaParents();
            Set<String> out = new TreeSet<>();
            for (Site s : sites()) {
                if (s.lambda) {
                    for (String root : roots(s.caller, parents)) {
                        out.add(root + "@" + s.line);
                    }
                }
            }
            return out;
        }

        /** ブリッジメソッドと、それが呼ぶ本物の上書き（引数の型が違うものだけ。共変の戻り値だけのものは除く） */
        List<Bridge> bridges() {
            List<Bridge> out = new ArrayList<>();
            for (Cls c : classes.values()) {
                for (Method m : c.methods) {
                    if (!m.bridge() || m.model.code().isEmpty()) {
                        continue;
                    }
                    for (CodeElement e : m.model.code().get()) {
                        if (e instanceof InvokeInstruction ii && ii.name().stringValue().equals(m.name)) {
                            Method target = resolve(ii.owner().asInternalName(), ii.name().stringValue(),
                                    ii.typeSymbol().descriptorString());
                            String bridgeKey = m.key();
                            String sig = bridgeKey.substring(bridgeKey.indexOf('#') + 1);
                            if (target != null && !target.key().endsWith("#" + sig)) {
                                out.add(new Bridge(c.pkg, c.toolName(), sig, target.key()));
                            }
                        }
                    }
                }
            }
            return out;
        }
    }
}
