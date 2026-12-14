// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

/**
 * 差分更新で、中身の変わっていないブロックを解析し直す<b>規則の表</b>。{@link StaleTypes} の判定
 * （{@link StaleTypes#ruleFor}・{@link StaleTypes#collisionRule}）は、当たった規則をここの名前で返す。
 *
 * <p>規則 1 つは「旧キャッシュのブロック（I 行と、宣言する型のパッケージ）が、今回の変化のどれに、どう当たるか」。
 * どれも、当たるのに解析し直さなければ、そのファイルは古い事実のまま再利用され、差分更新の結果が全件解析と静かに
 * 食い違う。逆に、当たらないのに解析し直しても、解析し直すファイルが増えるだけで結果は変わらない（多すぎる側は安全）。
 * 規則を足す・緩めるときは、この表に 1 行足し、{@code test/unit} の {@code StaleTypesCheck}（当たる例と当たらない例。
 * 表のすべての規則に例があることも見る）と、{@link #checkedBy} に挙げた {@code test/incremental} の節で確かめる。
 *
 * <p>ここに無い規則（I 行と照らさないもの）は {@link CacheUpdater} が決める: 型解決に失敗していたブロックは、
 * 何かが変わった実行で必ず解析し直す（{@code CacheUpdater#reanalyzeDependents}）。型階層の指紋が変わったら残りを
 * すべて解析し直す（{@code CacheUpdater#analyzeAllIfHierarchyChanged}）。解析し直したファイルの宣言する型を
 * 変わった型にするか（連鎖）は {@link ReanalysisCascade}。
 */
enum StaleRule {

    // ---- ソースの変化（理由は BY_SOURCE）----

    /** 自分のパッケージに新しいトップレベルの型ができた（自分のパッケージが分からないブロックは、どのパッケージでも） */
    NEW_TYPE_HIDES_NAMES(ReanalysisReason.BY_SOURCE,
            "同じパッケージの型は、オンデマンド import と java.lang の型を隠す（JLS 6.4.1）。どの名前が隠されるかは"
                    + "照合しない（名前を切って照合する規則は入れ忘れが静かな取りこぼしになった）",
            "節 2「同じパッケージの型が import と java.lang を隠す」・節 6「…宣言の型を隠す」・節 8「package-info.java の…」"),

    /** I 行の型が変わった型（部分型の閉包を含む） */
    CHANGED_TYPE(ReanalysisReason.BY_SOURCE,
            "依存する型の宣言が変われば、それを使う側の事実（呼び出し先・定数・上書き）が変わりうる。親が変わった型の"
                    + "部分型も、継承したものが変わっているので変わった型にする",
            "節 1「2段の定数…」「列挙定数の改名」・節 2「祖父母の型に…」（部分型の閉包）"),

    /** I 行の型の名前の頭の部分（{@code .} か {@code $} の手前）が変わった型 */
    UNDER_CHANGED_TYPE(ReanalysisReason.BY_SOURCE,
            "パッケージ a.b と同じ名前の型 a.b を足す・消すと、a.b.C の解決が変わる（JLS 6.5.2・7.1）。jar が参照していた"
                    + "ソースの入れ子の型（app.Outer$Inner）は、外側の型のファイルに足されたら解決できるようになる",
            "節 7「jar のパッケージ a.b と同じ名前の型 a.b をソースに足す」・節 45「…（入れ子の型を後から足す）」"),

    /** I 行の型かオンデマンド import の名前（か頭の部分）が、できた・無くなったパッケージ */
    PACKAGE_APPEARED_OR_VANISHED(ReanalysisReason.BY_SOURCE,
            "パッケージがあるかどうかで、型とパッケージの衝突（JLS 7.1）と、import p.* が解決できるか"
                    + "（下のパッケージだけでできたパッケージ）が変わる",
            "節 8「オンデマンド import したパッケージの唯一の下のパッケージを消す」・節 11「型と衝突していたパッケージを消す」"),

    /** オンデマンド import したパッケージの型が変わった（新しい型ができた場合を含む） */
    ON_DEMAND_OF_CHANGED_PACKAGE(ReanalysisReason.BY_SOURCE,
            "import p.* は p のどの型を使っているかを I 行に残さない。p の型が 1 つでも変わっていれば触れているとみなす",
            "節 6「…オンデマンド import のパッケージの変化が重なる」"),

    // ---- 中身の分からないパッケージ（解析に失敗したファイルのパッケージ。理由は BY_SOURCE）----

    /** 自分のパッケージが中身の分からないパッケージ（自分のパッケージが分からないブロックも） */
    OPAQUE_OWN_PACKAGE(ReanalysisReason.BY_SOURCE,
            "解析に失敗したファイルは、どの型が増えた・減った・変わったか分からない。同じパッケージの型は"
                    + "オンデマンド import・java.lang の型と、完全修飾名の頭の区切り（JLS 6.5.2）を隠しうる",
            "節 13「解析に失敗するファイルに足した型が完全修飾名の頭を隠す」・節 11「package-info.java に宣言した…」"),

    /** I 行の型が中身の分からないパッケージの型（名前がそのパッケージかその頭の部分と同じ場合を含む） */
    OPAQUE_TYPE(ReanalysisReason.BY_SOURCE,
            "解析に失敗したファイルが宣言していたかもしれない型を使っている",
            "節 13「解析に失敗するファイルのメソッドの戻り値の型を変える」「解析に失敗するファイルを消す」"),

    /** オンデマンド import が中身の分からないパッケージ（かその頭の部分・その型のメンバー）を指す */
    OPAQUE_ON_DEMAND(ReanalysisReason.BY_SOURCE,
            "解析に失敗したファイルのパッケージを import p.* で持ち込んでいる",
            "題材は無い（test/unit の StaleTypesCheck だけ。OPAQUE_TYPE と同じ関数の別の枝）"),

    // ---- 変わった jar のパッケージ（理由は BY_LIBRARY）----

    /** 自分のパッケージが変わった jar にもある（自分のパッケージが分からないブロックも） */
    LIBRARY_OWN_PACKAGE(ReanalysisReason.BY_LIBRARY,
            "同じパッケージを jar とソースに分けて置くと、jar の型も同じパッケージの型として名前を隠しうる"
                    + "（JLS 6.4.1・6.5.2）。jar のどの型が増えたかは分からない",
            "節 12「jar が無名パッケージに java.lang の型を隠すクラスを足す」・節 13「jar が自分のパッケージに足した型が…」"
                    + "・節 8「package-info.java のオンデマンド import を jar が…」"),

    /** I 行の型が変わった jar のパッケージの型（名前がそのパッケージかその頭の部分と同じ場合を含む） */
    LIBRARY_TYPE(ReanalysisReason.BY_LIBRARY,
            "jar はパッケージの単位でしか変化が分からない。そのパッケージの型（入れ子の型・無名パッケージの型も）を"
                    + "使っていれば触れているとみなす。型の名前が jar のパッケージと同じなら衝突する（JLS 7.1）",
            "節 6「jar の親の親…」・節 12「jar の無名パッケージのクラスにメソッドを足す」・節 37「jar を差し替える」"),

    /** オンデマンド import が変わった jar のパッケージ（かその頭の部分・その型のメンバー）を指す */
    LIBRARY_ON_DEMAND(ReanalysisReason.BY_LIBRARY,
            "import org.lib.*・import static org.lib.K.* は、使っている型・メンバーを I 行に残さない。"
                    + "パッケージの頭（import org.*）は、jar がその下のパッケージを足す・消すと解決できるかが変わる",
            "節 8「static オンデマンド import した jar の型に…」「…唯一の下のパッケージを持つ jar を消す」"),

    // ---- 型とパッケージの衝突（I 行を見ない。自分のパッケージだけで決まる）----

    /** 自分のパッケージの直下に、できた・無くなったパッケージ（かその頭の部分）がある */
    COLLIDES_WITH_SOURCE_PACKAGE(ReanalysisReason.BY_SOURCE,
            "パッケージ a のトップレベルの型 b は、パッケージ a.b と衝突する（JLS 7.1。JDT は型のファイルにエラーを出す）。"
                    + "どの型が衝突するかは見ず、親のパッケージのファイルをすべて解析し直す",
            "節 11「型と衝突していたパッケージを消す」"),

    /** 自分のパッケージの直下に、変わった jar のパッケージ（かその頭の部分）がある */
    COLLIDES_WITH_LIBRARY_PACKAGE(ReanalysisReason.BY_LIBRARY,
            "上と同じ衝突を、jar が足した・消したパッケージについて見る",
            "節 12「型と同じ名前のパッケージを jar が足す」「型と同じ名前のパッケージを持つ jar を消す」");

    /** 集計の内訳（ソースの変化か、依存 jar の変化か） */
    final ReanalysisReason reason;
    /** なぜ解析し直すか（当たるのに解析し直さないと、何が食い違うか） */
    final String why;
    /** 確かめている {@code test/incremental} の節（{@code bash test/incremental/run.sh --list} の番号と見出し） */
    final String checkedBy;

    StaleRule(ReanalysisReason reason, String why, String checkedBy) {
        this.reason = reason;
        this.why = why;
        this.checkedBy = checkedBy;
    }

    /** 規則（当たらなければ null）から集計の内訳へ */
    static ReanalysisReason reasonOf(StaleRule rule) {
        return (rule == null) ? ReanalysisReason.UNTOUCHED : rule.reason;
    }
}
