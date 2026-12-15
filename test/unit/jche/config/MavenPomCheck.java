// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeSet;

/**
 * pom.xml の読み取り（{@link MavenModels} の実効 POM と {@link MavenBuild} の依存 jar の収集）の検査。
 *
 * <p>Maven を実行せずに Maven と同じ答えを出す部分で、誤ると「違う版の jar を見る」「jar を 1 つ見ない」になる。
 * 見ない jar の型は解決できず、そこを通る呼び出しが出力から静かに消える。守っていたのは題材 2 つ
 * （{@code regression/maven}・{@code regression/mavenmulti}）の出力 CSV だけで、題材に無い形（親の連鎖・BOM・
 * 版の衝突・exclusion）は誰も見ていなかった。ここでは一時フォルダに小さな pom.xml とローカルリポジトリを書き、
 * Maven の決まり 1 つにつき 1 つの形で答えを当てる。jar の中身は読まないので、jar は空のファイルで足りる。
 *
 * <p>期待は本体の今の動きではなく Maven の決まり（POM Reference の Inheritance・Dependency Management、
 * Introduction to the Dependency Mechanism）から書く。
 */
public final class MavenPomCheck {

    private static int failures;
    private static int checked;

    private MavenPomCheck() {
    }

    public static void main(String[] args) throws IOException {
        // この検査の題材にだけ効くように、展開に使うシステムプロパティを 1 つ決めておく
        System.setProperty("jche.unit.sysprop", "from-system");
        Path tmp = Files.createTempDirectory("jche-unit-pom");
        try {
            interpolation();
            inheritance(tmp.resolve("inherit"));
            imports(tmp.resolve("bom"));
            brokenParents(tmp.resolve("broken"));
            collection(tmp.resolve("collect"));
        } finally {
            deleteTree(tmp);
        }
        if (failures == 0) {
            System.out.println("  OK   pom.xml の読み取り（MavenModels / MavenBuild）: " + checked + " 件");
        } else {
            System.out.println("  NG   pom.xml の読み取り（MavenModels / MavenBuild）: " + failures + " / " + checked
                    + " 件が期待と違います");
            System.exit(1);
        }
    }

    // ---- ${...} の展開 ----
    private static void interpolation() {
        Map<String, String> props = Map.of("a", "1", "b", "${a}.2", "self", "${self}", "x", "${y}", "y", "${x}");
        expect("展開: 変数なし", "plain", MavenModels.interpolate("plain", props));
        expect("展開: null はそのまま", null, MavenModels.interpolate(null, props));
        expect("展開: 1 つ", "v1", MavenModels.interpolate("v${a}", props));
        expect("展開: 値の中の変数も展開する", "1.2-1", MavenModels.interpolate("${b}-${a}", props));
        // 分からない変数を空文字列にすると、決まらない依存が「版が空の依存」に化ける。そのまま残して呼ぶ側に見せる
        expect("展開: 分からない変数はそのまま残す", "${nope}-1", MavenModels.interpolate("${nope}-${a}", props));
        expect("展開: 自分を指す変数で止まる", "${self}", MavenModels.interpolate("${self}", props));
        expect("展開: 互いを指す変数で止まる（展開されないまま残る）", true,
                MavenModels.interpolate("${x}", props).contains("${"));
        expect("展開: 閉じていない ${", "${a", MavenModels.interpolate("${a", props));
        expect("展開: システムプロパティ", "from-system", MavenModels.interpolate("${jche.unit.sysprop}", props));
        expect("展開: POM のプロパティがシステムプロパティより先", "1",
                MavenModels.interpolate("${jche.unit.sysprop}", Map.of("jche.unit.sysprop", "1")));
    }

    // ---- 親からの継承（relativePath とローカルリポジトリ） ----
    private static void inheritance(Path dir) throws IOException {
        Path repo = dir.resolve("repo");
        // 祖父母はローカルリポジトリにだけある（会社の共通の親 POM の形）
        repoPom(repo, "corp", "base", "5", """
                <groupId>corp</groupId><artifactId>base</artifactId><version>5</version><packaging>pom</packaging>
                <properties><lib.version>1.0</lib.version><only.base>base</only.base></properties>
                <dependencyManagement><dependencies>
                  <dependency><groupId>lib</groupId><artifactId>managed</artifactId><version>${lib.version}</version></dependency>
                  <dependency><groupId>lib</groupId><artifactId>both</artifactId><version>1</version></dependency>
                </dependencies></dependencyManagement>
                <dependencies>
                  <dependency><groupId>lib</groupId><artifactId>frombase</artifactId><version>1</version></dependency>
                </dependencies>
                """);
        pom(dir.resolve("app/pom.xml"), """
                <parent><groupId>corp</groupId><artifactId>base</artifactId><version>5</version><relativePath/></parent>
                <groupId>app</groupId><artifactId>parent</artifactId><version>2.0</version><packaging>pom</packaging>
                <modules><module>core</module></modules>
                <properties><lib.version>2.0</lib.version></properties>
                <dependencyManagement><dependencies>
                  <dependency><groupId>lib</groupId><artifactId>both</artifactId><version>2</version></dependency>
                </dependencies></dependencyManagement>
                <dependencies>
                  <dependency><groupId>lib</groupId><artifactId>fromparent</artifactId><version>${project.version}</version></dependency>
                  <dependency><groupId>lib</groupId><artifactId>redeclared</artifactId><version>1</version></dependency>
                </dependencies>
                """);
        // relativePath を書かなければ ../pom.xml。groupId と version は親から
        pom(dir.resolve("app/core/pom.xml"), """
                <parent><groupId>app</groupId><artifactId>parent</artifactId><version>2.0</version></parent>
                <artifactId>core</artifactId>
                <dependencies>
                  <dependency><groupId>lib</groupId><artifactId>redeclared</artifactId><version>9</version></dependency>
                  <dependency><groupId>${project.groupId}</groupId><artifactId>sibling</artifactId><version>${project.version}</version></dependency>
                </dependencies>
                """);
        MavenModels models = new MavenModels(repositories(dir, repo));
        MavenProject core = models.project(dir.resolve("app/core/pom.xml"));
        if (core == null) {
            failed("継承: app/core/pom.xml を読めません");
            return;
        }
        expect("継承: 座標（groupId と version は親から）", "app:core:2.0", core.gav());
        expect("継承: packaging の既定は jar（親の pom を継がない）", "jar", core.packaging);
        expect("継承: 子に近い親のプロパティが勝つ", "2.0", core.properties.get("lib.version"));
        expect("継承: 祖父母だけにあるプロパティ", "base", core.properties.get("only.base"));
        expect("継承: 依存（子が同じ依存を書けば子の版。親・祖父母の依存も継ぐ）",
                sorted("lib:redeclared:9", "app:sibling:2.0", "lib:fromparent:2.0", "lib:frombase:1"),
                gavs(core.dependencies));
        // 祖父母の ${lib.version} は、子に近い親が上書きした値で展開する（展開は継承を重ねた後）
        expect("継承: dependencyManagement（プロパティは重ねた後に展開。同じ鍵は子に近い方）",
                sorted("lib:managed:2.0", "lib:both:2"), gavs(core.managed.values()));
        expect("継承: modules は継がない", List.of(), core.modules);
        expect("継承: 同じファイルは 1 度だけ読む", true,
                core == models.project(dir.resolve("app/core/../core/pom.xml")));

        // relativePath の先の POM の座標が <parent> と違えば、それは親ではない。ローカルリポジトリの親を使う
        repoPom(repo, "app", "parent", "1.0", """
                <groupId>app</groupId><artifactId>parent</artifactId><version>1.0</version><packaging>pom</packaging>
                <properties><which>repository</which></properties>
                """);
        pom(dir.resolve("app/old/pom.xml"), """
                <parent><groupId>app</groupId><artifactId>parent</artifactId><version>1.0</version></parent>
                <artifactId>old</artifactId>
                """);
        MavenProject old = models.project(dir.resolve("app/old/pom.xml"));
        expect("継承: relativePath の POM の版が違えばローカルリポジトリの親", "repository",
                (old == null) ? null : old.properties.get("which"));
        expect("継承: そのときの座標", "app:old:1.0", (old == null) ? null : old.gav());
    }

    // ---- BOM の import ----
    private static void imports(Path dir) throws IOException {
        Path repo = dir.resolve("repo");
        repoPom(repo, "bom", "platform", "1", """
                <groupId>bom</groupId><artifactId>platform</artifactId><version>1</version><packaging>pom</packaging>
                <properties><x.version>3.1</x.version></properties>
                <dependencyManagement><dependencies>
                  <dependency><groupId>lib</groupId><artifactId>x</artifactId><version>${x.version}</version></dependency>
                  <dependency><groupId>lib</groupId><artifactId>y</artifactId><version>1</version></dependency>
                </dependencies></dependencyManagement>
                """);
        pom(dir.resolve("pom.xml"), """
                <groupId>app</groupId><artifactId>web</artifactId><version>1</version>
                <properties><x.version>9.9</x.version></properties>
                <dependencyManagement><dependencies>
                  <dependency><groupId>bom</groupId><artifactId>platform</artifactId><version>1</version><type>pom</type><scope>import</scope></dependency>
                  <dependency><groupId>bom</groupId><artifactId>absent</artifactId><version>1</version><type>pom</type><scope>import</scope></dependency>
                  <dependency><groupId>lib</groupId><artifactId>y</artifactId><version>2</version></dependency>
                </dependencies></dependencyManagement>
                """);
        MavenProject web = new MavenModels(repositories(dir, repo)).project(dir.resolve("pom.xml"));
        if (web == null) {
            failed("BOM: pom.xml を読めません");
            return;
        }
        // BOM の版は BOM 自身のプロパティで決まる（import する側の同名のプロパティは効かない）。
        // 自分で書いた版は BOM より先。import の行そのものと、見つからない BOM は一覧に残さない
        expect("BOM: import した dependencyManagement（自分の版が先・BOM の中のプロパティは BOM のもの）",
                sorted("lib:x:3.1", "lib:y:2"), gavs(web.managed.values()));
    }

    // ---- 親が無い・親が循環している POM でも止まらず、分かる範囲で返す ----
    private static void brokenParents(Path dir) throws IOException {
        Path repo = dir.resolve("repo");
        Files.createDirectories(repo);
        pom(dir.resolve("orphan/pom.xml"), """
                <parent><groupId>gone</groupId><artifactId>parent</artifactId><version>1</version></parent>
                <artifactId>orphan</artifactId>
                <dependencies><dependency><groupId>lib</groupId><artifactId>a</artifactId><version>1</version></dependency></dependencies>
                """);
        pom(dir.resolve("loop/a/pom.xml"), """
                <parent><groupId>loop</groupId><artifactId>b</artifactId><version>1</version><relativePath>../b</relativePath></parent>
                <groupId>loop</groupId><artifactId>a</artifactId><version>1</version>
                <dependencies><dependency><groupId>lib</groupId><artifactId>a</artifactId><version>1</version></dependency></dependencies>
                """);
        pom(dir.resolve("loop/b/pom.xml"), """
                <parent><groupId>loop</groupId><artifactId>a</artifactId><version>1</version><relativePath>../a</relativePath></parent>
                <groupId>loop</groupId><artifactId>b</artifactId><version>1</version>
                """);
        Files.createDirectories(dir.resolve("bad"));
        Files.writeString(dir.resolve("bad/pom.xml"), "<project><artifactId>bad", StandardCharsets.UTF_8);
        MavenModels models = new MavenModels(repositories(dir, repo));
        MavenProject orphan = models.project(dir.resolve("orphan/pom.xml"));
        expect("親が見つからない: 座標は <parent> の宣言から", "gone:orphan:1", (orphan == null) ? null : orphan.gav());
        expect("親が見つからない: 自分の依存は残る", sorted("lib:a:1"),
                (orphan == null) ? null : gavs(orphan.dependencies));
        MavenProject loop = models.project(dir.resolve("loop/a/pom.xml"));
        expect("親が循環: 止まって自分の依存を返す", sorted("lib:a:1"), (loop == null) ? null : gavs(loop.dependencies));
        expect("壊れた XML: null", null, models.project(dir.resolve("bad/pom.xml")));
        expect("無いファイル: null", null, models.project(dir.resolve("nowhere/pom.xml")));
    }

    // ---- 依存 jar の収集（版の決め方・推移的な依存・除くもの） ----
    private static void collection(Path dir) throws IOException {
        Path repo = dir.resolve("repo");
        // near:1 → shared:1.0             （深さ 2）
        // far:1 → hop:1 → shared:3.0      （深さ 3。近い方が勝つので使わない）
        artifact(repo, "lib", "near", "1", deps(dep("lib", "shared", "1.0", "")));
        artifact(repo, "lib", "far", "1", deps(dep("lib", "hop", "1", "")));
        artifact(repo, "lib", "hop", "1", deps(dep("lib", "shared", "3.0", "")));
        artifact(repo, "lib", "shared", "1.0", "");
        artifact(repo, "lib", "shared", "3.0", "");
        // 推移的な依存のうち、test / provided / optional は持ち込まれない。runtime は持ち込む
        artifact(repo, "lib", "scopes", "1", deps(dep("lib", "t", "1", "<scope>test</scope>"),
                dep("lib", "p", "1", "<scope>provided</scope>"), dep("lib", "o", "1", "<optional>true</optional>"),
                dep("lib", "r", "1", "<scope>runtime</scope>")));
        for (String a : new String[] {"t", "p", "o", "r", "direct-test", "kept", "dropped", "pinned-dep"}) {
            artifact(repo, "lib", a, "1", "");
        }
        // exclusion は、その依存の下のどの深さにも効く
        artifact(repo, "lib", "excl", "1", deps(dep("lib", "kept", "1", ""), dep("lib", "mid", "1", "")));
        artifact(repo, "lib", "mid", "1", deps(dep("lib", "dropped", "1", "")));
        // ルートの dependencyManagement は、推移的な依存の版も決める
        artifact(repo, "lib", "pinned", "1", deps(dep("lib", "pinned-dep", "0.1", "")));
        // 版の無い直接の依存は dependencyManagement から
        artifact(repo, "lib", "managed", "4", "");
        // POM はあるが jar が無い / jar はあるが POM が無い
        repoPom(repo, "lib", "nojar", "1",
                "<groupId>lib</groupId><artifactId>nojar</artifactId><version>1</version>");
        Path noPom = repo.resolve("lib/nopom/1/nopom-1.jar");
        Files.createDirectories(noPom.getParent());
        Files.createFile(noPom);

        pom(dir.resolve("app/pom.xml"), "<groupId>app</groupId><artifactId>app</artifactId><version>1</version>"
                + "<dependencyManagement><dependencies>" + dep("lib", "managed", "4", "")
                + dep("lib", "pinned-dep", "1", "") + "</dependencies></dependencyManagement>"
                + deps(dep("lib", "near", "1", ""), dep("lib", "far", "1", ""), dep("lib", "scopes", "1", ""),
                        dep("lib", "direct-test", "1", "<scope>test</scope>"),
                        dep("lib", "excl", "1", "<exclusions><exclusion><groupId>lib</groupId>"
                                + "<artifactId>dropped</artifactId></exclusion></exclusions>"),
                        dep("lib", "pinned", "1", ""),
                        "<dependency><groupId>lib</groupId><artifactId>managed</artifactId></dependency>",
                        dep("lib", "nojar", "1", ""), dep("lib", "nopom", "1", ""),
                        "<dependency><groupId>lib</groupId><artifactId>noversion</artifactId></dependency>",
                        dep("lib", "unknownvar", "${no.such.property}", "")));
        LocalRepositories repos = repositories(dir, repo);
        DependencyCollector.Result result = MavenBuild.resolve(dir.resolve("app"), repos, new MavenModels(repos));
        if (result == null) {
            failed("収集: app/pom.xml を読めません");
            return;
        }
        List<String> found = new ArrayList<>();
        for (DependencyCollector.Entry e : result.entries) {
            found.add(e.coordinates());
        }
        // 直接の依存はスコープを問わず集める（テストコードも解析対象になりうる）
        expect("収集: 集めた jar", sorted("lib:near:1", "lib:far:1", "lib:hop:1", "lib:shared:1.0", "lib:scopes:1",
                "lib:r:1", "lib:direct-test:1", "lib:excl:1", "lib:kept:1", "lib:mid:1", "lib:pinned:1",
                "lib:pinned-dep:1", "lib:managed:4", "lib:nopom:1"), sorted(found.toArray(new String[0])));
        expect("収集: 同じ jar を 2 度入れない", found.size(), new TreeSet<>(found).size());
        // 見つからないものは黙って飛ばさず、種類ごとに報告する（jar が足りないまま解析すると呼び出しが消える）
        expect("収集: jar が無い依存を報告する", 1, count(result.missingJars, "lib:nojar:1"));
        expect("収集: jar が無いと報告するのはそれだけ", 1, result.missingJars.size());
        expect("収集: POM が無い依存を報告する", 1, count(result.missingPoms, "lib:nopom:1"));
        expect("収集: 版が決まらない依存を報告する", 1, count(result.unresolved, "lib:noversion"));
        expect("収集: 変数を展開できない依存を報告する", 1, count(result.unresolved, "lib:unknownvar"));
        expect("収集: pom.xml が無いフォルダ", null,
                MavenBuild.resolve(dir.resolve("nowhere"), repos, new MavenModels(repos)));
    }

    // ---- 題材を書く ----

    private static String dep(String g, String a, String v, String more) {
        return "<dependency><groupId>" + g + "</groupId><artifactId>" + a + "</artifactId><version>" + v
                + "</version>" + more + "</dependency>";
    }

    private static String deps(String... dependencies) {
        return "<dependencies>" + String.join("", dependencies) + "</dependencies>";
    }

    /** ローカルリポジトリに POM と（空の）jar を置く */
    private static void artifact(Path repo, String g, String a, String v, String body) throws IOException {
        repoPom(repo, g, a, v, "<groupId>" + g + "</groupId><artifactId>" + a + "</artifactId><version>" + v
                + "</version>" + body);
        Files.createFile(repo.resolve(g.replace('.', '/')).resolve(a).resolve(v).resolve(a + "-" + v + ".jar"));
    }

    private static void repoPom(Path repo, String g, String a, String v, String body) throws IOException {
        pom(repo.resolve(g.replace('.', '/')).resolve(a).resolve(v).resolve(a + "-" + v + ".pom"), body);
    }

    private static void pom(Path file, String body) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<project xmlns=\"http://maven.apache.org/POM/4.0.0\"><modelVersion>4.0.0</modelVersion>\n"
                + body + "\n</project>\n", StandardCharsets.UTF_8);
    }

    /** {@code library.repositories} にこのフォルダだけを指定したローカルリポジトリ（実行環境の ~/.m2 を見ない） */
    private static LocalRepositories repositories(Path projectRoot, Path repo) throws IOException {
        Files.createDirectories(repo);
        Files.createDirectories(projectRoot.resolve("src"));
        Properties p = new Properties();
        p.setProperty("project.root", projectRoot.toString());
        p.setProperty("source.folders", "src");
        p.setProperty("library.repositories", repo.toString());
        return LocalRepositories.discover(new Config(p, projectRoot, projectRoot, LocalDateTime.now()));
    }

    // ---- 比べる ----

    private static List<String> gavs(Iterable<Dependency> dependencies) {
        TreeSet<String> out = new TreeSet<>();
        for (Dependency d : dependencies) {
            out.add(d.groupId() + ":" + d.artifactId() + ":" + d.version());
        }
        return new ArrayList<>(out);
    }

    private static List<String> sorted(String... values) {
        return new ArrayList<>(new TreeSet<>(List.of(values)));
    }

    private static int count(List<String> messages, String coordinates) {
        int n = 0;
        for (String m : messages) {
            if (m.contains(coordinates)) {
                n++;
            }
        }
        return n;
    }

    private static void expect(String what, Object expected, Object actual) {
        checked++;
        if (!java.util.Objects.equals(expected, actual)) {
            failures++;
            System.out.println("  NG   " + what + " = " + actual + "（期待: " + expected + "）");
        }
    }

    private static void failed(String message) {
        checked++;
        failures++;
        System.out.println("  NG   " + message);
    }

    private static void deleteTree(Path root) {
        try (var walk = Files.walk(root)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException | UncheckedIOException e) {
            // 一時フォルダの後始末。消せなくても検査の結果は変わらない
        }
    }
}
