// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.graph;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import jche.cache.MethodRef;
import jche.cache.OverrideFact;
import jche.cache.TypeFact;

/**
 * 実装を探す順（{@link MethodSelection}）の検査。手で書いた小さな型階層（H 行・D 行・O 行に当たる事実）を
 * 表に入れて、3 つの入口（{@code implementationOf}・{@code implementationOfSignature}・{@code resolvedDeclaration}）の
 * 答えを見る。
 *
 * <p>この順は、題材プロジェクトを解析して出力 CSV を比べる検査（{@code test/regression}・{@code test/pruning}・
 * {@code test/jls}）でしか守られていなかった。順を誤っても「CSV が違う」としか出ず、どの決まりを破ったかは
 * 題材を読み解かないと分からない。ここでは決まり 1 つにつき 1 つの形を置き、破った決まりの名前で落とす。
 *
 * <p>同じ順の写しが {@code search}（選択）と {@code resolvedDeclaration}（解決）の 2 つにあるので、どちらでも
 * 同じ答えになるはずの形では 2 つを突き合わせる（片方だけ直したときに落ちる）。3 つ目の写し
 * {@code jche.analysis.ImplicitCalls#findNoArgMethod} は JDT のバインディングが材料なので、ここでは見られない
 * （docs/resolution-selection-design.md の 4 節）。
 *
 * <p>どの形も、型と宣言を表に入れる順を逆にしても同じ答えになることを見る（キャッシュのブロックの並びは差分更新で
 * 変わるので、読んだ順に依ると出力が実行ごとに変わる）。
 */
public final class MethodSelectionCheck {

    private static int failures;
    private static int checked;

    private MethodSelectionCheck() {
    }

    /** 型・宣言・上書きを貯めておき、指定の順で表に入れる */
    private static final class World {
        private final List<Runnable> steps = new ArrayList<>();
        final MethodTable methods = new MethodTable();
        final TypeHierarchy hierarchy = new TypeHierarchy();
        final OverrideIndex overrides = new OverrideIndex();
        final MethodSelection selection = new MethodSelection(methods, hierarchy, overrides);
        private int ordinal;

        /**
         * ソースの型（H 行）。
         *
         * @param supers 直接の親型（クラスもインターフェースも。カンマ区切り）
         * @param chain  親クラスの連鎖（H 行の 7 列目。ソースの親クラスならその 1 つ、jar の親クラスならその先も）
         */
        void type(String fqn, char kind, String supers, String chain) {
            steps.add(() -> hierarchy.add(new TypeFact(fqn, kind, split(supers), packageOf(fqn), "", split(chain),
                    List.of(), List.of())));
        }

        /** ソースの宣言（D 行）。{@code sig} は {@code m()} / {@code save(g.User)} の形 */
        void method(String type, String sig, String mods, boolean body) {
            steps.add(() -> {
                int id = intern(type, sig);
                methods.setDeclaration(id, type.replace('.', '/') + ".java", 1, 1, body, ordinal++);
                methods.setDeclarationDetails(id, "", mods);
            });
        }

        /** jar の宣言（D 行が無い。呼び出し先として表にだけある） */
        void libraryMethod(String type, String sig) {
            steps.add(() -> intern(type, sig));
        }

        /** 上書き（O 行）。{@code type#sig} が {@code overriddenKeys} を上書きしている */
        void overrides(String type, String sig, String... overriddenKeys) {
            steps.add(() -> overrides.add(new OverrideFact(ref(type, sig), List.of(overriddenKeys)),
                    intern(type, sig)));
        }

        World build(boolean reversed) {
            // 宣言の中身（setDeclaration）は intern のあとならいつでもよいので、並べ替えは段の単位で行う
            List<Runnable> order = new ArrayList<>(steps);
            if (reversed) {
                Collections.reverse(order);
            }
            order.forEach(Runnable::run);
            hierarchy.sortForDeterminism();
            return this;
        }

        int id(String type, String sig) {
            return methods.idOf(type + "#" + sig);
        }

        private int intern(String type, String sig) {
            return methods.intern(ref(type, sig));
        }

        private static MethodRef ref(String type, String sig) {
            int paren = sig.indexOf('(');
            return new MethodRef(packageOf(type), type, sig.substring(0, paren),
                    sig.substring(paren + 1, sig.length() - 1));
        }

        private static String packageOf(String fqn) {
            int dot = fqn.indexOf('.');
            return (dot < 0) ? "" : fqn.substring(0, dot);
        }

        private static List<String> split(String csv) {
            return csv.isEmpty() ? List.of() : Arrays.asList(csv.split(","));
        }
    }

    /** 形 1 つ。型と宣言を置く */
    private interface Shape {
        void fill(World w);
    }

    /** 形 1 つに対する問い。表に入れる順を変えた 2 つの世界のどちらでも同じ答えを期待する */
    private interface Question {
        void ask(World w, String order);
    }

    private static void shape(String rule, Shape shape, Question question) {
        for (boolean reversed : new boolean[] {false, true}) {
            World w = new World();
            shape.fill(w);
            w.build(reversed);
            question.ask(w, rule + (reversed ? "（逆順に入れた表）" : ""));
        }
    }

    public static void main(String[] args) {
        // ---- 1. クラスのメソッドは、親インターフェースの default に常に勝つ（JLS 8.4.8。親クラスの連鎖を根まで先に見る） ----
        shape("クラスのメソッドは default に勝つ", w -> {
            w.type("p.Api", TypeFact.INTERFACE, "", "");
            w.type("p.Base", TypeFact.CONCRETE, "", "");
            w.type("p.Mid", TypeFact.CONCRETE, "p.Base", "p.Base");
            w.type("p.Impl", TypeFact.CONCRETE, "p.Api,p.Mid", "p.Mid");
            w.method("p.Api", "m()", "public,default", true);
            w.method("p.Base", "m()", "public", true);
        }, (w, rule) -> {
            implementationIs(w, rule, "p.Impl", "p.Api", "m()", "p.Base#m()");
            signatureIs(w, rule, "p.Impl", "m()", "p.Base#m()");
            sameAsResolution(w, rule, "p.Impl", "m()");
        });

        // ---- 2. 親インターフェースの宣言のうち、最も特定的なもの（JVMS 5.4.3.3）。並びや深さでは決めない ----
        shape("最も特定的な親インターフェース", w -> {
            w.type("p.I1", TypeFact.INTERFACE, "", "");
            w.type("p.I2", TypeFact.INTERFACE, "p.I1", "");
            w.type("p.C", TypeFact.CONCRETE, "p.I1,p.I2", "");
            w.method("p.I1", "m()", "public,default", true);
            w.method("p.I2", "m()", "public,default", true);
        }, (w, rule) -> {
            implementationIs(w, rule, "p.C", "p.I1", "m()", "p.I2#m()");
            signatureIs(w, rule, "p.C", "m()", "p.I2#m()");
            sameAsResolution(w, rule, "p.C", "m()");
        });

        // ---- 3. その型より上の private は継承されないので飛ばす（JLS 8.4.8） ----
        shape("親クラスの private は飛ばす", w -> {
            w.type("p.Api", TypeFact.INTERFACE, "", "");
            w.type("p.Base", TypeFact.CONCRETE, "", "");
            w.type("p.Impl", TypeFact.CONCRETE, "p.Api,p.Base", "p.Base");
            w.method("p.Api", "m()", "public,default", true);
            w.method("p.Base", "m()", "private", true);
        }, (w, rule) -> {
            implementationIs(w, rule, "p.Impl", "p.Api", "m()", "p.Api#m()");
            // その型自身の private は、private の呼び出し先を引くときのために飛ばさない
            implementationIs(w, rule + " / 自分の private は採る", "p.Base", "p.Base", "m()", "p.Base#m()");
        });

        // ---- 4. インターフェースの private・static は継承されない（JLS 9.4.1） ----
        shape("インターフェースの static・private は採らない", w -> {
            w.type("p.Util", TypeFact.INTERFACE, "", "");
            w.type("p.Hidden", TypeFact.INTERFACE, "", "");
            w.type("p.Api", TypeFact.INTERFACE, "", "");
            w.type("p.C", TypeFact.CONCRETE, "p.Api,p.Hidden,p.Util", "");
            w.method("p.Util", "m()", "public,static", true);
            w.method("p.Hidden", "m()", "private", true);
            w.method("p.Api", "m()", "public,default", true);
        }, (w, rule) -> {
            signatureIs(w, rule, "p.C", "m()", "p.Api#m()");
            sameAsResolution(w, rule, "p.C", "m()");
        });

        // ---- 5. 継承: キーが同じ宣言を親へ辿る ----
        shape("親クラスから継承した実装", w -> {
            w.type("p.Dao", TypeFact.INTERFACE, "", "");
            w.type("p.AbstractDao", TypeFact.ABSTRACT, "p.Dao", "");
            w.type("p.UserDao", TypeFact.CONCRETE, "p.AbstractDao", "p.AbstractDao");
            w.method("p.Dao", "select()", "public,abstract", false);
            w.method("p.AbstractDao", "select()", "public", true);
        }, (w, rule) -> {
            implementationIs(w, rule, "p.UserDao", "p.Dao", "select()", "p.AbstractDao#select()");
            signatureIs(w, rule, "p.UserDao", "select()", "p.AbstractDao#select()");
            sameAsResolution(w, rule, "p.UserDao", "select()");
        });

        // ---- 6. 型引数の置換: キーの違う上書きは O 行から引く（継承と同じ探索の各段で見る） ----
        shape("型引数を具体化した上書き（O 行）", w -> {
            w.type("p.Repo", TypeFact.INTERFACE, "", "");
            w.type("p.UserRepo", TypeFact.CONCRETE, "p.Repo", "");
            w.type("p.SubRepo", TypeFact.CONCRETE, "p.UserRepo", "p.UserRepo");
            w.method("p.Repo", "save(java.lang.Object)", "public,abstract", false);
            w.method("p.UserRepo", "save(g.User)", "public", true);
            w.overrides("p.UserRepo", "save(g.User)", "p.Repo#save(java.lang.Object)");
        }, (w, rule) -> {
            implementationIs(w, rule, "p.UserRepo", "p.Repo", "save(java.lang.Object)", "p.UserRepo#save(g.User)");
            implementationIs(w, rule + " / 部分型から", "p.SubRepo", "p.Repo", "save(java.lang.Object)",
                    "p.UserRepo#save(g.User)");
            signatureIs(w, rule, "p.UserRepo", "save(java.lang.Object)", "p.UserRepo#save(g.User)");
            // javac はその型にブリッジ save(Object) を作るので、jar からの参照の解決もこの宣言に結び付く
            sameAsResolution(w, rule, "p.UserRepo", "save(java.lang.Object)");
        });

        // ---- 7. 本体の無い宣言: 選択は実装なし、解決は抽象の宣言で止まる（JVMS 5.4.3.3 と 5.4.6 の違い） ----
        shape("本体が無ければ選択は -1、解決は抽象の宣言", w -> {
            w.type("p.Api", TypeFact.INTERFACE, "", "");
            w.type("p.Impl", TypeFact.ABSTRACT, "p.Api", "");
            w.method("p.Api", "m()", "public,abstract", false);
        }, (w, rule) -> {
            implementationIs(w, rule, "p.Impl", "p.Api", "m()", null);
            signatureIs(w, rule, "p.Impl", "m()", null);
            resolutionIs(w, rule, "p.Impl", "m()", "p.Api#m()");
        });

        // ---- 8. パッケージアクセスのメソッドは、別のパッケージの同じシグネチャの宣言に上書きされない（JLS 8.4.8.1） ----
        shape("パッケージアクセスは別パッケージから上書きされない", w -> {
            w.type("p.Base", TypeFact.CONCRETE, "", "");
            w.type("q.Other", TypeFact.CONCRETE, "p.Base", "p.Base");
            w.type("p.Same", TypeFact.CONCRETE, "p.Base", "p.Base");
            w.method("p.Base", "m()", "", true);
            w.method("q.Other", "m()", "public", true);
            w.method("p.Same", "m()", "", true);
        }, (w, rule) -> {
            implementationIs(w, rule, "q.Other", "p.Base", "m()", "p.Base#m()");
            implementationIs(w, rule + " / 同じパッケージなら上書き", "p.Same", "p.Base", "m()", "p.Same#m()");
        });

        // ---- 9. 呼び出しが別の本体へ振り分けられうるか ----
        shape("hasOverriders", w -> {
            w.type("p.Base", TypeFact.CONCRETE, "", "");
            w.type("p.Sub", TypeFact.CONCRETE, "p.Base", "p.Base");
            w.type("p.Leaf", TypeFact.CONCRETE, "", "");
            for (String[] m : new String[][] {{"open()", "public"}, {"fixed()", "public,final"},
                    {"util()", "public,static"}, {"secret()", "private"}, {"kept()", "public"}}) {
                w.method("p.Base", m[0], m[1], true);
            }
            // 部分型が同じシグネチャを宣言していても、static と private は上書きではない（隠蔽か別のメソッド）
            for (String sig : new String[] {"open()", "util()", "secret()"}) {
                w.method("p.Sub", sig, sig.equals("util()") ? "public,static" : "public", true);
            }
            w.method("p.Leaf", "m()", "public", true);
            w.libraryMethod("lib.Thing", "run()");
        }, (w, rule) -> {
            overridersAre(w, rule + " / 部分型が上書きしている", "p.Base", "open()", true);
            overridersAre(w, rule + " / 部分型が上書きしていない", "p.Base", "kept()", false);
            overridersAre(w, rule + " / final", "p.Base", "fixed()", false);
            overridersAre(w, rule + " / static", "p.Base", "util()", false);
            overridersAre(w, rule + " / private", "p.Base", "secret()", false);
            overridersAre(w, rule + " / 部分型の無い型", "p.Leaf", "m()", false);
            // jar のメソッドは部分型を漏れなく数えられないので「振り分けられうる」（使わない側に倒す）
            overridersAre(w, rule + " / jar のメソッド", "lib.Thing", "run()", true);
        });

        // ---- 10. 連鎖に jar のクラスが挟まれば、見つけた default を「その型で動く本体」と決めない ----
        shape("jar のクラスが挟まる", w -> {
            w.type("p.Fac", TypeFact.INTERFACE, "", "");
            w.type("p.Impl", TypeFact.CONCRETE, "lib.Holder,p.Fac", "lib.Holder");
            w.type("p.Plain", TypeFact.CONCRETE, "p.Fac", "");
            w.method("p.Fac", "create()", "public,default", true);
        }, (w, rule) -> {
            int create = w.id("p.Fac", "create()");
            expect(rule + " / passesBinaryClass(p.Impl)", true, w.selection.passesBinaryClass("p.Impl", create));
            expect(rule + " / passesBinaryClass(p.Plain)", false, w.selection.passesBinaryClass("p.Plain", create));
            // 候補に並べるのは構わない（多すぎる側）。振り分けられうるとみなす
            implementationIs(w, rule, "p.Impl", "p.Fac", "create()", "p.Fac#create()");
            overridersAre(w, rule + " / hasOverriders", "p.Fac", "create()", true);
        });

        // ---- 11. 分からないものは -1（例外にしない） ----
        shape("無い型・空の名前", w -> {
            w.type("p.A", TypeFact.CONCRETE, "", "");
            w.method("p.A", "m()", "public", true);
        }, (w, rule) -> {
            signatureIs(w, rule + " / 無い型", "p.Nowhere", "m()", null);
            signatureIs(w, rule + " / 無いシグネチャ", "p.A", "x()", null);
            expect(rule + " / null の型", -1, w.selection.implementationOfSignature(null, "m()"));
            expect(rule + " / 空の型", -1, w.selection.resolvedDeclaration("", "m()"));
            expect(rule + " / null のシグネチャ", -1, w.selection.resolvedDeclaration("p.A", null));
        });

        if (failures == 0) {
            System.out.println("  OK   実装を探す順（MethodSelection）: " + checked + " 件");
        } else {
            System.out.println("  NG   実装を探す順（MethodSelection）: " + failures + " / " + checked + " 件が期待と違います");
            System.exit(1);
        }
    }

    /** {@code implementationOf(type, declaring#sig)} の答え。{@code expectedKey} が null なら実装なし（-1） */
    private static void implementationIs(World w, String rule, String type, String declaring, String sig,
                                         String expectedKey) {
        int callee = w.id(declaring, sig);
        if (callee < 0) {
            failed(rule + ": 呼び出し先 " + declaring + "#" + sig + " が表にありません（検査の書き間違い）");
            return;
        }
        expect(rule + ": implementationOf(" + type + ", " + declaring + "#" + sig + ")", expectedKey,
                keyOf(w, w.selection.implementationOf(type, callee)));
    }

    private static void signatureIs(World w, String rule, String type, String sig, String expectedKey) {
        expect(rule + ": implementationOfSignature(" + type + ", " + sig + ")", expectedKey,
                keyOf(w, w.selection.implementationOfSignature(type, sig)));
    }

    private static void resolutionIs(World w, String rule, String type, String sig, String expectedKey) {
        expect(rule + ": resolvedDeclaration(" + type + ", " + sig + ")", expectedKey,
                keyOf(w, w.selection.resolvedDeclaration(type, sig)));
    }

    /** 本体のある宣言に結び付く形では、解決（resolvedDeclaration）は選択（implementationOfSignature）と同じ宣言を返す */
    private static void sameAsResolution(World w, String rule, String type, String sig) {
        expect(rule + ": resolvedDeclaration と implementationOfSignature が同じ（" + type + ", " + sig + "）",
                keyOf(w, w.selection.implementationOfSignature(type, sig)),
                keyOf(w, w.selection.resolvedDeclaration(type, sig)));
    }

    private static void overridersAre(World w, String rule, String type, String sig, boolean expected) {
        int id = w.id(type, sig);
        if (id < 0) {
            failed(rule + ": " + type + "#" + sig + " が表にありません（検査の書き間違い）");
            return;
        }
        expect(rule + ": hasOverriders(" + type + "#" + sig + ")", expected, w.selection.hasOverriders(id));
    }

    private static String keyOf(World w, int id) {
        return (id < 0) ? null : w.methods.key(id);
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
}
