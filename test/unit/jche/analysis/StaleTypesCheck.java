// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

import java.util.List;
import java.util.Set;

import jche.cache.LibraryFact;
import jche.cache.TypeFact;

/**
 * 差分更新で「どのブロックを解析し直すか」の判定（{@link StaleTypes}）の検査。
 *
 * <p>この判定を誤ると、解析し直すべきファイルが古い事実のまま再利用され、出力が静かに食い違う。守っていたのは
 * {@code test/incremental}（ソースを書き換えて差分更新と全件解析を比べる。直列で 9 分ほど）だけで、判定の規則
 * 1 つを確かめるにも題材の書き換えと本体の起動 3 回が要った。ここでは集合を手で育てて I 行の文字列を当て、
 * 規則 1 つにつき「触れる例」と「触れない例」を並べる。全件解析との一致そのものは {@code test/incremental} が見る
 * （ここで見るのは判定の関数だけで、I 行に何を載せるか・いつ集合に足すかは見ない）。
 *
 * <p>規則の一覧は {@link StaleRule}（規則・理由・確かめている検査の表）と {@link CacheUpdater} のクラスの説明、docs/cache-design.md の「差分更新」。
 */
public final class StaleTypesCheck {

    private static int failures;
    private static int checked;
    /** {@code rule}・{@code collision} で当たった規則（表のすべての規則に例があることを見る） */
    private static final Set<StaleRule> SEEN = java.util.EnumSet.noneOf(StaleRule.class);

    private StaleTypesCheck() {
    }

    public static void main(String[] args) {
        // ---- 何も変わっていなければ、何にも触れない ----
        StaleTypes none = new StaleTypes(Set.of());
        expect("変化なし: isEmpty", true, none.isEmpty());
        touches("変化なし", none, "p.A,q.*", "p", ReanalysisReason.UNTOUCHED);

        // ---- 変わった型: I 行の型の一致と、オンデマンド import ----
        StaleTypes changed = new StaleTypes(Set.of());
        changed.add("p.A", "p");
        expect("変わった型: isEmpty", false, changed.isEmpty());
        expect("変わった型: hasSourceChanges", true, changed.hasSourceChanges());
        touches("変わった型を I 行に持つ", changed, "x.Y,p.A", "z", ReanalysisReason.BY_SOURCE);
        touches("変わった型のパッケージをオンデマンド import", changed, "p.*", "z", ReanalysisReason.BY_SOURCE);
        touches("別の型だけ", changed, "p.B,q.A", "z", ReanalysisReason.UNTOUCHED);
        touches("名前の頭が同じだけの別の型（p.AB）", changed, "p.AB", "z", ReanalysisReason.UNTOUCHED);
        touches("I 行が空", changed, "", "p", ReanalysisReason.UNTOUCHED);
        // 入れ子の型は外側の型の名前の続きとして当たる（多すぎる側）。$ も区切り（jar が参照したソースの入れ子の型）
        touches("変わった型の入れ子の型", changed, "p.A.Inner", "z", ReanalysisReason.BY_SOURCE);
        touches("変わった型の入れ子の型（クラスファイルの名前）", changed, "p.A$Inner", "z", ReanalysisReason.BY_SOURCE);

        // ---- 部分型の閉包: 親が変われば部分型も変わった型。H 行を読む順と、型を足す順のどちらが先でも同じ ----
        StaleTypes registeredFirst = new StaleTypes(Set.of());
        registeredFirst.register(type("p.Sub", "p.A"));
        registeredFirst.register(type("p.SubSub", "p.Sub,p.Api"));
        registeredFirst.add("p.A", "p");
        StaleTypes addedFirst = new StaleTypes(Set.of());
        addedFirst.add("p.A", "p");
        addedFirst.register(type("p.SubSub", "p.Sub,p.Api"));
        addedFirst.register(type("p.Sub", "p.A"));
        for (StaleTypes s : List.of(registeredFirst, addedFirst)) {
            String order = (s == registeredFirst) ? "H 行が先" : "変わった型が先";
            touches("部分型（" + order + "）", s, "p.Sub", "z", ReanalysisReason.BY_SOURCE);
            touches("部分型の部分型（" + order + "）", s, "p.SubSub", "z", ReanalysisReason.BY_SOURCE);
            touches("親でも部分型でもない型（" + order + "）", s, "p.Api", "z", ReanalysisReason.UNTOUCHED);
        }

        // ---- 新しいトップレベルの型は、同じパッケージのファイルの名前を隠す（JLS 6.4.1）。名前は照合しない ----
        StaleTypes fresh = new StaleTypes(Set.of());
        fresh.declaredInValidBlock("p.Old");
        fresh.add("p.Gone", "p");
        fresh.endOfOldCache();
        fresh.addDeclared("p.New", "p");
        touches("新しい型と同じパッケージのブロック", fresh, "java.util.List", "p", ReanalysisReason.BY_SOURCE);
        touches("新しい型のパッケージをオンデマンド import", fresh, "p.*", "z", ReanalysisReason.BY_SOURCE);
        touches("新しい型と別のパッケージのブロック", fresh, "java.util.List", "z", ReanalysisReason.UNTOUCHED);
        touches("自分のパッケージが分からないブロック（package-info）", fresh, "java.util.List", null,
                ReanalysisReason.BY_SOURCE);
        // 前回もあった型・入れ子の型は「新しい型」に数えない（同じパッケージのブロックを巻き込まない）
        StaleTypes notFresh = new StaleTypes(Set.of());
        notFresh.declaredInValidBlock("p.Old");
        notFresh.add("p.Edited", "p");
        notFresh.endOfOldCache();
        notFresh.addDeclared("p.Old", "p");
        notFresh.addDeclared("p.Edited", "p");
        notFresh.addDeclared("p.Edited.Inner", "p");
        touches("前回もあった型・入れ子の型は名前を隠さない", notFresh, "java.util.List", "p", ReanalysisReason.UNTOUCHED);
        // パス1 を読み終える前（前回の型が分からないうち）は、新しい型を数えない
        StaleTypes early = new StaleTypes(Set.of());
        early.addDeclared("p.New", "p");
        touches("パス1 の途中で足した型は新しい型に数えない", early, "java.util.List", "p", ReanalysisReason.UNTOUCHED);

        // ---- 型と同じ名前のパッケージ（JLS 6.5.2・7.1）: 名前の頭が変わった型 ----
        StaleTypes shadow = new StaleTypes(Set.of());
        shadow.add("a.b", "a");
        touches("名前の頭が変わった型（a.b.C と型 a.b）", shadow, "a.b.C", "z", ReanalysisReason.BY_SOURCE);
        touches("頭が違う（a.bc.C）", shadow, "a.bc.C", "z", ReanalysisReason.UNTOUCHED);

        // ---- できた・無くなったパッケージ ----
        StaleTypes packages = new StaleTypes(Set.of());
        packages.packageBefore("a.b");
        packages.packageBefore("a.old");
        packages.packageNow("a.b");
        packages.packageNow("a.c");
        packages.endOfSources();
        expect("できた・無くなったパッケージ: isEmpty", false, packages.isEmpty());
        touches("できたパッケージをオンデマンド import", packages, "a.c.*", "z", ReanalysisReason.BY_SOURCE);
        touches("無くなったパッケージの型", packages, "a.old.T", "z", ReanalysisReason.BY_SOURCE);
        touches("変わっていないパッケージの型", packages, "a.b.T", "z", ReanalysisReason.UNTOUCHED);
        expect("できたパッケージの親のパッケージのブロック（型とパッケージの衝突）", ReanalysisReason.BY_SOURCE,
                packages.collidesWithChangedPackage("a"));
        expect("関係の無いパッケージのブロック", ReanalysisReason.UNTOUCHED, packages.collidesWithChangedPackage("z"));
        expect("自分のパッケージが分からないブロックは衝突を見ない", ReanalysisReason.UNTOUCHED,
                packages.collidesWithChangedPackage(null));

        // ---- 変わった jar のパッケージ: どの型が変わったか分からないので、パッケージの単位で当てる ----
        StaleTypes library = new StaleTypes(Set.of("org.lib"));
        expect("jar だけの変化: isEmpty", false, library.isEmpty());
        expect("jar だけの変化: hasSourceChanges", false, library.hasSourceChanges());
        touches("jar のパッケージの型", library, "org.lib.K", "z", ReanalysisReason.BY_LIBRARY);
        touches("jar のパッケージの入れ子の型・下のパッケージの型", library, "org.lib.K.Inner", "z",
                ReanalysisReason.BY_LIBRARY);
        touches("jar のパッケージをオンデマンド import", library, "org.lib.*", "z", ReanalysisReason.BY_LIBRARY);
        touches("jar のパッケージの頭をオンデマンド import（import org.*）", library, "org.*", "z",
                ReanalysisReason.BY_LIBRARY);
        touches("jar の型のメンバーを持ち込む import（import static org.lib.K.*）", library, "org.lib.K.*", "z",
                ReanalysisReason.BY_LIBRARY);
        touches("型の名前が jar のパッケージの頭と同じ（型とパッケージの衝突）", library, "org", "z",
                ReanalysisReason.BY_LIBRARY);
        touches("自分のパッケージが jar にもある", library, "java.util.List", "org.lib", ReanalysisReason.BY_LIBRARY);
        touches("自分のパッケージが分からないブロック", library, "java.util.List", null, ReanalysisReason.BY_LIBRARY);
        touches("名前の頭が同じだけの別のパッケージ（org.libx）", library, "org.libx.K,org.libx.*", "z",
                ReanalysisReason.UNTOUCHED);
        expect("jar のパッケージの親のパッケージのブロック（型とパッケージの衝突）", ReanalysisReason.BY_LIBRARY,
                library.collidesWithChangedPackage("org"));
        // 無名パッケージのクラスを持つ jar: 点の無い名前と、無名パッケージのブロックに当たる
        StaleTypes unnamedLibrary = new StaleTypes(Set.of(LibraryFact.UNNAMED_PACKAGE));
        touches("jar の無名パッケージの型（点の無い名前）", unnamedLibrary, "Base", "z", ReanalysisReason.BY_LIBRARY);
        touches("無名パッケージのブロック", unnamedLibrary, "java.util.List", "", ReanalysisReason.BY_LIBRARY);
        touches("点のある名前は無名パッケージに当たらない", unnamedLibrary, "p.Base", "z", ReanalysisReason.UNTOUCHED);

        // ---- ソースの変化と jar の変化の両方に触れるなら、理由はソース（集計の内訳） ----
        StaleTypes both = new StaleTypes(Set.of("org.lib"));
        both.add("p.A", "p");
        touches("ソースと jar の両方", both, "org.lib.K,p.A", "z", ReanalysisReason.BY_SOURCE);
        expect("jar の側だけを見る touchesLibrary", true, both.touchesLibrary("org.lib.K,p.A", "z"));
        expect("jar に触れない I 行の touchesLibrary", false, both.touchesLibrary("p.A", "z"));

        // ---- 中身の変わった jar の型（クラスごとに比べられたとき）: その型と入れ子の型にだけ当てる ----
        StaleTypes libraryTypes = new StaleTypes(Set.of(), Set.of("org.lib.K"));
        expect("jar の型だけの変化: isEmpty", false, libraryTypes.isEmpty());
        expect("jar の型だけの変化: hasSourceChanges", false, libraryTypes.hasSourceChanges());
        rule("中身の変わった jar の型", libraryTypes, "org.lib.K", "z", StaleRule.LIBRARY_CHANGED_TYPE);
        rule("中身の変わった jar の型の入れ子の型", libraryTypes, "org.lib.K.Inner", "z", StaleRule.LIBRARY_CHANGED_TYPE);
        rule("クラスファイルの名前のまま残った入れ子の型（$）", libraryTypes, "org.lib.K$Inner", "z",
                StaleRule.LIBRARY_CHANGED_TYPE);
        rule("中身の変わった jar の型のメンバーを持ち込む import", libraryTypes, "org.lib.K.*", "z",
                StaleRule.LIBRARY_CHANGED_TYPE);
        rule("同じパッケージの変わっていない jar の型", libraryTypes, "org.lib.Other", "z", null);
        rule("そのパッケージのオンデマンド import（名前の増減は無い）", libraryTypes, "org.lib.*", "z", null);
        rule("自分のパッケージが同じでも当てない", libraryTypes, "java.util.List", "org.lib", null);
        rule("名前の頭が同じだけの別の型（org.lib.Kx）", libraryTypes, "org.lib.Kx", "z", null);
        expect("jar の型だけの変化は衝突を見ない", ReanalysisReason.UNTOUCHED,
                libraryTypes.collidesWithChangedPackage("org"));
        expect("変わった jar の型を継承する型", true,
                libraryTypes.inheritsChangedLibrary(type("p.Sub", "org.lib.K")));
        expect("変わっていない jar の型を継承する型", false,
                libraryTypes.inheritsChangedLibrary(type("p.Sub", "org.lib.Other")));
        expect("変わった jar のパッケージの型を継承する型", true,
                library.inheritsChangedLibrary(type("p.Sub", "org.lib.Any")));
        expect("自分のパッケージが jar にあるだけの型は継承していない", false,
                library.inheritsChangedLibrary(type("org.Sub", "java.lang.Object")));

        // ---- 中身の分からないパッケージ（解析に失敗したファイルのパッケージ）: jar と同じ決まりで、理由はソース ----
        StaleTypes opaque = new StaleTypes(Set.of());
        opaque.addOpaque("p");
        opaque.addOpaque(null);
        expect("中身の分からないパッケージ: hasSourceChanges", true, opaque.hasSourceChanges());
        touches("中身の分からないパッケージの型", opaque, "p.X", "z", ReanalysisReason.BY_SOURCE);
        touches("パッケージを求められないファイルは無名パッケージ扱い", opaque, "Foo", "z", ReanalysisReason.BY_SOURCE);
        touches("中身の分からないパッケージに触れない", opaque, "q.X", "z", ReanalysisReason.UNTOUCHED);
        expect("touchesOpaque", true, opaque.touchesOpaque("p.X", "z"));

        // ---- 連鎖の打ち切りに使う数は、増えたときだけ変わる ----
        StaleTypes counted = new StaleTypes(Set.of());
        int before = counted.mark();
        counted.add("p.A", "p");
        int afterAdd = counted.mark();
        counted.add("p.A", "p");
        expect("同じ型を足し直しても mark は変わらない", afterAdd, counted.mark());
        expect("型を足すと mark が増える", true, afterAdd > before);

        // ---- コンパイル単位の名前からパッケージ ----
        expect("packageOfUnit(a/b/C.java)", "a.b", StaleTypes.packageOfUnit("a/b/C.java"));
        expect("packageOfUnit(C.java)", "", StaleTypes.packageOfUnit("C.java"));

        // ---- 規則の表（StaleRule）: 当たった規則を名前で返す。表のすべての規則に、ここに例がある ----
        rule("新しい型が名前を隠す", fresh, "java.util.List", "p", StaleRule.NEW_TYPE_HIDES_NAMES);
        rule("変わった型", changed, "x.Y,p.A", "z", StaleRule.CHANGED_TYPE);
        rule("部分型の閉包で変わった型", addedFirst, "p.SubSub", "z", StaleRule.CHANGED_TYPE);
        rule("名前の頭が変わった型", shadow, "a.b.C", "z", StaleRule.UNDER_CHANGED_TYPE);
        rule("変わった型の入れ子の型（クラスファイルの名前）", changed, "p.A$Inner", "z", StaleRule.UNDER_CHANGED_TYPE);
        rule("できたパッケージをオンデマンド import", packages, "a.c.*", "z", StaleRule.PACKAGE_APPEARED_OR_VANISHED);
        rule("無くなったパッケージの型", packages, "a.old.T", "z", StaleRule.PACKAGE_APPEARED_OR_VANISHED);
        rule("変わった型のパッケージをオンデマンド import", changed, "p.*", "z", StaleRule.ON_DEMAND_OF_CHANGED_PACKAGE);
        rule("自分のパッケージが中身の分からないパッケージ", opaque, "java.util.List", "p", StaleRule.OPAQUE_OWN_PACKAGE);
        rule("中身の分からないパッケージの型", opaque, "p.X", "z", StaleRule.OPAQUE_TYPE);
        rule("中身の分からないパッケージをオンデマンド import", opaque, "p.*", "z", StaleRule.OPAQUE_ON_DEMAND);
        rule("自分のパッケージが jar にもある", library, "java.util.List", "org.lib", StaleRule.LIBRARY_OWN_PACKAGE);
        rule("jar のパッケージの型", library, "org.lib.K", "z", StaleRule.LIBRARY_TYPE);
        rule("型の名前が jar のパッケージの頭と同じ", library, "org", "z", StaleRule.LIBRARY_TYPE);
        rule("jar のパッケージの頭をオンデマンド import", library, "org.*", "z", StaleRule.LIBRARY_ON_DEMAND);
        rule("当たらなければ規則は無い", library, "org.libx.K", "z", null);
        // いくつも当たるときは、ソースの変化・中身の分からないパッケージ・変わった jar の順（集計の内訳はソースが先）
        rule("ソースと jar の両方ならソースの規則", both, "org.lib.K,p.A", "z", StaleRule.CHANGED_TYPE);
        StaleTypes opaqueAndLibrary = new StaleTypes(Set.of("org.lib"));
        opaqueAndLibrary.addOpaque("p");
        rule("中身の分からないパッケージと jar の両方", opaqueAndLibrary, "org.lib.K,p.X", "z", StaleRule.OPAQUE_TYPE);
        // 型とパッケージの衝突は I 行を見ない
        collision("できたパッケージの親のパッケージ", packages, "a", StaleRule.COLLIDES_WITH_SOURCE_PACKAGE);
        collision("jar のパッケージの親のパッケージ", library, "org", StaleRule.COLLIDES_WITH_LIBRARY_PACKAGE);
        collision("関係の無いパッケージ", packages, "z", null);
        for (StaleRule r : StaleRule.values()) {
            expect("規則 " + r + " に例がある", true, SEEN.contains(r));
            expect("規則 " + r + " の内訳は UNTOUCHED でない", true, r.reason != ReanalysisReason.UNTOUCHED);
        }

        if (failures == 0) {
            System.out.println("  OK   解析し直すブロックの判定（StaleTypes）: " + checked + " 件");
        } else {
            System.out.println("  NG   解析し直すブロックの判定（StaleTypes）: " + failures + " / " + checked + " 件が期待と違います");
            System.exit(1);
        }
    }

    private static TypeFact type(String fqn, String supers) {
        return new TypeFact(fqn, TypeFact.CONCRETE, List.of(supers.split(",")), fqn.substring(0, fqn.indexOf('.')),
                "", List.of(), List.of(), List.of());
    }

    private static void touches(String what, StaleTypes stale, String depsCsv, String ownPackage,
                                ReanalysisReason expected) {
        expect(what + ": touches(\"" + depsCsv + "\", " + ownPackage + ")", expected,
                stale.touches(depsCsv, ownPackage));
    }

    /** 当たる規則の名前を当てる。集計の内訳（{@code touches}）が規則のものと同じことも見る */
    private static void rule(String what, StaleTypes stale, String depsCsv, String ownPackage, StaleRule expected) {
        StaleRule actual = stale.ruleFor(depsCsv, ownPackage);
        expect(what + ": ruleFor(\"" + depsCsv + "\", " + ownPackage + ")", expected, actual);
        expect(what + ": touches は規則の内訳", StaleRule.reasonOf(actual), stale.touches(depsCsv, ownPackage));
        if (actual != null) {
            SEEN.add(actual);
        }
    }

    private static void collision(String what, StaleTypes stale, String ownPackage, StaleRule expected) {
        StaleRule actual = stale.collisionRule(ownPackage);
        expect(what + ": collisionRule(" + ownPackage + ")", expected, actual);
        expect(what + ": collidesWithChangedPackage は規則の内訳", StaleRule.reasonOf(actual),
                stale.collidesWithChangedPackage(ownPackage));
        if (actual != null) {
            SEEN.add(actual);
        }
    }

    private static void expect(String what, Object expected, Object actual) {
        checked++;
        if (!java.util.Objects.equals(expected, actual)) {
            failures++;
            System.out.println("  NG   " + what + " = " + actual + "（期待: " + expected + "）");
        }
    }
}
