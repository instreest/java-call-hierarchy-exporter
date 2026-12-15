// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.graph;

import jche.cache.Origin;

/**
 * 具象型のライブラリ呼び出し規則（種類 C）の「算出の行」の読み方と、置き換えの印の変換。
 *
 * <p>算出の行は、ファクトリのキーを {@code *} で受けて右辺の印（{@code {Key}} など）に入れ、型名を組み立てる
 * （{@link TypeRules}）。変換を誤ると違う具象クラスへ静かに解決するので、印ごとの答えを 1 つずつ当てる。
 * 読めない行（知らない印・算出の行でないのに印がある・閉じていない波括弧）は、読めない行として弾くこと
 * （印のまま型名として引くと、一度も当たらない行になるだけで書き間違いに気づけない）。
 *
 * <p>呼び出しのキーを当てて規則を引くところ（キーを明示した行が先・組み立てた型が解析対象にある最初のキー）は
 * 値の表が要るので、題材を通した {@code test/regression} の {@code plugin} ケースが見る。
 */
public final class TypeRulesCheck {

    private static int failures;
    private static int checked;

    private TypeRulesCheck() {
    }

    public static void main(String[] args) {
        // ---- 1. 算出の行として読める形 ----
        computed("文字列のキー", "p.F#get(\"*\") => p.impl.{Key}Service", Origin.LITERAL);
        computed("Class リテラル", "p.F#get(*.class) => {package}.impl.{SimpleName}Impl", Origin.CLASS);
        computed("列挙定数", "p.F#get(p.Kind.*) => p.{KeyCamel}Impl", Origin.CONST);
        computed("印の無い右辺（どのキーでも同じ型）", "p.F#get(\"*\") => p.OnlyImpl", Origin.LITERAL);
        computed("右辺が複数", "p.F#get(\"*\") => p.{Key}A, p.{Key}B", Origin.LITERAL);

        // ---- 2. キーを明示した行は今までどおり（算出の行にならない） ----
        plain("文字列のキー", "p.F#get(\"USER\") => p.UserImpl");
        plain("列挙定数", "p.F#get(p.Kind.USER) => p.UserImpl");
        plain("Class リテラル", "p.F#get(p.User.class) => p.UserImpl");
        plain("宣言型", "p.Dao => p.DaoImpl");

        // ---- 3. 読めない行 ----
        unreadable("知らない印", "p.F#get(\"*\") => p.{Name}Impl");
        unreadable("文字列のキーに Class リテラルの印", "p.F#get(\"*\") => {package}.{SimpleName}Impl");
        unreadable("Class リテラルに文字列のキーの印", "p.F#get(*.class) => p.{Key}Impl");
        unreadable("算出の行でないのに印がある", "p.F#get(\"USER\") => p.{Key}Impl");
        unreadable("宣言型の行に印がある", "p.Dao => p.{Key}Impl");
        unreadable("閉じていない波括弧", "p.F#get(\"*\") => p.{Key");
        unreadable("引用符の無い *", "p.F#get(*) => p.{Key}Impl");
        unreadable("列挙型を書かない .*", "p.F#get(.*) => p.{Key}Impl");

        // ---- 4. 印の変換（文字列のキー・列挙定数の定数名） ----
        expands("{key}", "key", Origin.LITERAL, "user_dao", "user_dao");
        expands("{Key}", "Key", Origin.LITERAL, "user", "User");
        expands("{Key} は残りを変えない", "Key", Origin.LITERAL, "userDao", "UserDao");
        expands("{KEY}", "KEY", Origin.LITERAL, "user", "USER");
        expands("{KeyCamel}", "KeyCamel", Origin.LITERAL, "USER_DAO", "UserDao");
        expands("{KeyCamel} 区切りなし", "KeyCamel", Origin.LITERAL, "USER", "User");
        expands("{KeyCamel} ハイフン", "KeyCamel", Origin.LITERAL, "user-dao", "UserDao");
        expands("{keyCamel}", "keyCamel", Origin.LITERAL, "USER_DAO", "userDao");
        expands("{KeyCamel} 列挙定数", "KeyCamel", Origin.CONST, "ORDER_ITEM", "OrderItem");
        expands("空のキー", "Key", Origin.LITERAL, "", "");

        // ---- 5. 印の変換（Class リテラル） ----
        expands("{type}", "type", Origin.CLASS, "p.dao.UserDao", "p.dao.UserDao");
        expands("{package}", "package", Origin.CLASS, "p.dao.UserDao", "p.dao");
        expands("{SimpleName}", "SimpleName", Origin.CLASS, "p.dao.UserDao", "UserDao");
        expands("{package} 既定パッケージ", "package", Origin.CLASS, "UserDao", "");
        expands("{SimpleName} 既定パッケージ", "SimpleName", Origin.CLASS, "UserDao", "UserDao");

        System.out.println((failures == 0 ? "  OK   " : "  NG   ") + "TypeRulesCheck: " + checked + " 項目"
                + (failures == 0 ? "" : "（" + failures + " 件が食い違う）"));
        if (failures != 0) {
            System.exit(1);
        }
    }

    private static void computed(String what, String line, char kind) {
        TypeRules.Rule rule = TypeRules.parse(line);
        check("算出の行として読める（" + what + "）: " + line,
                rule != null && rule.computed() && rule.keyKind() == kind);
    }

    private static void plain(String what, String line) {
        TypeRules.Rule rule = TypeRules.parse(line);
        check("算出の行にならない（" + what + "）: " + line, rule != null && !rule.computed());
    }

    private static void unreadable(String what, String line) {
        check("読めない行として弾く（" + what + "）: " + line, TypeRules.parse(line) == null);
    }

    private static void expands(String what, String name, char kind, String value, String expected) {
        String actual = TypeRules.expand(name, kind, value);
        check("印の変換（" + what + "）: " + value + " -> " + expected + "（実際: " + actual + "）",
                expected.equals(actual));
    }

    private static void check(String what, boolean ok) {
        checked++;
        if (!ok) {
            failures++;
            System.out.println("  NG   " + what);
        }
    }
}
