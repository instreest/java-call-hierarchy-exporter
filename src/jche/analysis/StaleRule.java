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
 * 表のすべての規則に例があることも見る）と、規則の説明の「確かめている検査」に挙げた {@code test/incremental} の節
 * （{@code bash test/incremental/run.sh --list} の番号と見出し）で確かめる。理由と検査は列挙子の説明に書く
 * （利用者に見せる文言ではないので、文字列の値にはしない）。
 *
 * <p>ここに無い規則（I 行と照らさないもの）は {@link CacheUpdater} が決める: 型解決に失敗していたブロックは、
 * 何かが変わった実行で必ず解析し直す（{@code CacheUpdater#reanalyzeDependents}。失敗がどれも足りない型の名前で
 * 説明できたブロックだけは、I 行のその名前にこの表の規則で当てる）。解析し直したファイルの宣言する型を
 * 変わった型にするか（連鎖）は {@link ReanalysisCascade}。
 */
enum StaleRule {

    // ---- ソースの変化（理由は BY_SOURCE）----

    /**
     * 自分のパッケージに新しいトップレベルの型ができた（自分のパッケージが分からないブロックは、どのパッケージでも）。
     *
     * <p><b>理由</b>: 同じパッケージの型は、オンデマンド import と java.lang の型を隠す（JLS 6.4.1）。どの名前が隠されるかは照合しない
     * （名前を切って照合する規則は入れ忘れが静かな取りこぼしになった）。
     *
     * <p><b>確かめている検査</b>: 節 2「同じパッケージの型が import と java.lang を隠す」・節 6「…宣言の型を隠す」・節 8「package-info.java の…」
     */
    NEW_TYPE_HIDES_NAMES(ReanalysisReason.BY_SOURCE),

    /**
     * I 行の型が変わった型（部分型の閉包を含む）。
     *
     * <p><b>理由</b>: 依存する型の宣言が変われば、それを使う側の事実（呼び出し先・定数・上書き）が変わりうる。親が変わった型の部分型も、継承したものが変わっているので変わった型にする。
     *
     * <p><b>確かめている検査</b>: 節 1「2段の定数…」「列挙定数の改名」・節 2「祖父母の型に…」（部分型の閉包）
     */
    CHANGED_TYPE(ReanalysisReason.BY_SOURCE),

    /**
     * I 行の型の名前の頭の部分（{@code .} か {@code $} の手前）が変わった型。
     *
     * <p><b>理由</b>: パッケージ a.b と同じ名前の型 a.b を足す・消すと、a.b.C の解決が変わる（JLS 6.5.2・7.1）。jar が参照していたソースの入れ子の型
     * （app.Outer$Inner）は、外側の型のファイルに足されたら解決できるようになる。
     *
     * <p><b>確かめている検査</b>: 節 7「jar のパッケージ a.b と同じ名前の型 a.b をソースに足す」・節 45「…（入れ子の型を後から足す）」
     */
    UNDER_CHANGED_TYPE(ReanalysisReason.BY_SOURCE),

    /**
     * I 行の型かオンデマンド import の名前（か頭の部分）が、できた・無くなったパッケージ。
     *
     * <p><b>理由</b>: パッケージがあるかどうかで、型とパッケージの衝突（JLS 7.1）と、import p.* が解決できるか（下のパッケージだけでできたパッケージ）が変わる。
     *
     * <p><b>確かめている検査</b>: 節 8「オンデマンド import したパッケージの唯一の下のパッケージを消す」・節 11「型と衝突していたパッケージを消す」
     */
    PACKAGE_APPEARED_OR_VANISHED(ReanalysisReason.BY_SOURCE),

    /**
     * オンデマンド import したパッケージの型が変わった（新しい型ができた場合を含む）。
     *
     * <p><b>理由</b>: import p.* は p のどの型を使っているかを I 行に残さない。p の型が 1 つでも変わっていれば触れているとみなす。
     *
     * <p><b>確かめている検査</b>: 節 6「…オンデマンド import のパッケージの変化が重なる」
     */
    ON_DEMAND_OF_CHANGED_PACKAGE(ReanalysisReason.BY_SOURCE),

    // ---- 中身の分からないパッケージ（解析に失敗したファイルのパッケージ。理由は BY_SOURCE）----

    /**
     * 自分のパッケージが中身の分からないパッケージ（自分のパッケージが分からないブロックも）。
     *
     * <p><b>理由</b>: 解析に失敗したファイルは、どの型が増えた・減った・変わったか分からない。同じパッケージの型はオンデマンド import・java.lang の型と、完全修飾名の頭の区切り
     * （JLS 6.5.2）を隠しうる。
     *
     * <p><b>確かめている検査</b>: 節 13「解析に失敗するファイルに足した型が完全修飾名の頭を隠す」・節 11「package-info.java に宣言した…」
     */
    OPAQUE_OWN_PACKAGE(ReanalysisReason.BY_SOURCE),

    /**
     * I 行の型が中身の分からないパッケージの型（名前がそのパッケージかその頭の部分と同じ場合を含む）。
     *
     * <p><b>理由</b>: 解析に失敗したファイルが宣言していたかもしれない型を使っている。
     *
     * <p><b>確かめている検査</b>: 節 13「解析に失敗するファイルのメソッドの戻り値の型を変える」「解析に失敗するファイルを消す」
     */
    OPAQUE_TYPE(ReanalysisReason.BY_SOURCE),

    /**
     * オンデマンド import が中身の分からないパッケージ（かその頭の部分・その型のメンバー）を指す。
     *
     * <p><b>理由</b>: 解析に失敗したファイルのパッケージを import p.* で持ち込んでいる。
     *
     * <p><b>確かめている検査</b>: 題材は無い（test/unit の StaleTypesCheck だけ。OPAQUE_TYPE と同じ関数の別の枝）
     */
    OPAQUE_ON_DEMAND(ReanalysisReason.BY_SOURCE),

    // ---- 変わった jar のパッケージ（理由は BY_LIBRARY）----

    /**
     * 自分のパッケージが変わった jar にもある（自分のパッケージが分からないブロックも）。
     *
     * <p><b>理由</b>: 同じパッケージを jar とソースに分けて置くと、jar の型も同じパッケージの型として名前を隠しうる（JLS 6.4.1・6.5.2）。jar のどの型が増えたかは分からない。
     *
     * <p><b>確かめている検査</b>: 節 12「jar が無名パッケージに java.lang の型を隠すクラスを足す」・節 13「jar が自分のパッケージに足した型が…」・
     * 節 8「package-info.java のオンデマンド import を jar が…」
     */
    LIBRARY_OWN_PACKAGE(ReanalysisReason.BY_LIBRARY),

    /**
     * I 行の型が変わった jar のパッケージの型（名前がそのパッケージかその頭の部分と同じ場合を含む）。
     *
     * <p><b>理由</b>: jar はパッケージの単位でしか変化が分からない。そのパッケージの型（入れ子の型・無名パッケージの型も）を使っていれば触れているとみなす。
     * 型の名前が jar のパッケージと同じなら衝突する（JLS 7.1）。
     *
     * <p><b>確かめている検査</b>: 節 6「jar の親の親…」・節 12「jar の無名パッケージのクラスにメソッドを足す」・節 37「jar を差し替える」
     */
    LIBRARY_TYPE(ReanalysisReason.BY_LIBRARY),

    /**
     * オンデマンド import が変わった jar のパッケージ（かその頭の部分・その型のメンバー）を指す。
     *
     * <p><b>理由</b>: import org.lib.*・import static org.lib.K.* は、使っている型・メンバーを I 行に残さない。パッケージの頭
     * （import org.*）は、jar がその下のパッケージを足す・消すと解決できるかが変わる。
     *
     * <p><b>確かめている検査</b>: 節 8「static オンデマンド import した jar の型に…」「…唯一の下のパッケージを持つ jar を消す」
     */
    LIBRARY_ON_DEMAND(ReanalysisReason.BY_LIBRARY),

    /**
     * I 行の型（かその頭の部分）が、中身の変わった jar の型。jar をクラスごとに比べられたときだけ当たる。
     *
     * <p><b>理由</b>: クラスの名前の増減が無い jar の変化（メソッドを足す・親を変える）は、その型（と入れ子の型・その型を親に持つ jar の型。
     * jar の親型は I 行に推移的に載る）を使うファイルの事実だけを変えうる。名前が増えた・減ったパッケージは上の 3 つの規則で当たる。
     *
     * <p><b>確かめている検査</b>: 節「依存 jar のクラスごとの差」「依存 jar の ABI の差」
     */
    LIBRARY_CHANGED_TYPE(ReanalysisReason.BY_LIBRARY),

    // ---- 型とパッケージの衝突（I 行を見ない。自分のパッケージだけで決まる）----

    /**
     * 自分のパッケージの直下に、できた・無くなったパッケージ（かその頭の部分）がある。
     *
     * <p><b>理由</b>: パッケージ a のトップレベルの型 b は、パッケージ a.b と衝突する（JLS 7.1。JDT は型のファイルにエラーを出す）。
     * どの型が衝突するかは見ず、親のパッケージのファイルをすべて解析し直す。
     *
     * <p><b>確かめている検査</b>: 節 11「型と衝突していたパッケージを消す」
     */
    COLLIDES_WITH_SOURCE_PACKAGE(ReanalysisReason.BY_SOURCE),

    /**
     * 自分のパッケージの直下に、変わった jar のパッケージ（かその頭の部分）がある。
     *
     * <p><b>理由</b>: 上と同じ衝突を、jar が足した・消したパッケージについて見る。
     *
     * <p><b>確かめている検査</b>: 節 12「型と同じ名前のパッケージを jar が足す」「型と同じ名前のパッケージを持つ jar を消す」
     */
    COLLIDES_WITH_LIBRARY_PACKAGE(ReanalysisReason.BY_LIBRARY);

    /** 集計の内訳（ソースの変化か、依存 jar の変化か） */
    final ReanalysisReason reason;

    StaleRule(ReanalysisReason reason) {
        this.reason = reason;
    }

    /** 規則（当たらなければ null）から集計の内訳へ */
    static ReanalysisReason reasonOf(StaleRule rule) {
        return (rule == null) ? ReanalysisReason.UNTOUCHED : rule.reason;
    }
}
