// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import jche.cache.LibraryFact;
import jche.cache.TypeFact;
import jche.config.ProjectLayout;

/**
 * 差分更新の<b>「どのファイルを解析し直すか」を決める材料</b>: 変更・削除されたファイルが宣言していた型
 * （「変わった型」）とそのパッケージ、追加・変更・削除された jar のパッケージ、新しい型ができたパッケージ、
 * できた・無くなったパッケージ、中身の分からないパッケージ、部分型の索引（親型の連鎖）。
 *
 * <p>キャッシュの再解析の健全性（差分更新の結果が全件解析と一致すること。{@code test/incremental}）は、
 * 有効なブロックの I 行（依存する型・自分の宣言の指紋）を、ここが持つ集合と突き合わせる
 * {@link #touches}・{@link #collidesWithChangedPackage} の判定にかかっている。「I 行に載らない依存」を見落とすと、そのファイルは
 * 古い事実のまま再利用され、出力が静かに食い違う。載らない依存の一覧と、それをどの集合で拾うかは
 * {@link jche.cache.CacheFormat} の I 行の説明と docs/cache-design.md の「差分更新」にある。
 *
 * <p>判定は<b>型かパッケージの単位</b>で、名前の一部（単純名・エラーの引数に現れた名前）は照合しない。
 * 型解決に失敗していたブロックは、名前を照合せず、何かが変わった実行では必ず解析し直す
 * （{@link CacheUpdater#reanalyzeDependents}）。失敗がどれも足りない型の名前で説明できたブロック（{@link FailureExplainer}）
 * だけは、I 行に載ったその名前（型の単位）で当てる。新しい型による名前の隠蔽（JLS 6.4.1）は、その型ができたパッケージ
 * （自分のパッケージ・オンデマンド import のパッケージ）で当てる（{@link StaleRule#NEW_TYPE_HIDES_NAMES}）。名前を切って照合する規則は、
 * 何を区切りにするか・何を拾うかの入れ忘れがそのまま静かな取りこぼしになったので、やめた
 * （経緯は docs/cache-unification-qa.md の Q131）。
 *
 * <p>{@link CacheUpdater} がパス1〜4 で順に育てる（{@link #register}・{@link #endOfOldCache}・{@link #endOfSources}）。
 * 判定の結果は、当たった規則（{@link StaleRule}。規則・理由・確かめている検査の表）で返す。集計の内訳
 * （{@link ReanalysisReason}）は規則から決まる。
 *
 * <h2>持っているものは 2 種類</h2>
 * <ul>
 *   <li><b>基準</b>（{@link Inventory}）: 前回と今回の姿。前回宣言されていた型・前回と今回のソースのパッケージ・
 *       部分型の索引。<b>判定は読まない</b>。変化を導く材料で、育てる側（{@link #addDeclared}・{@link #register}・
 *       {@link #endOfSources}）だけが読む</li>
 *   <li><b>変化</b>（{@link Changes}）: 今回変わったもの。変わった型とそのパッケージ・新しい型ができたパッケージ・
 *       変わった jar のパッケージ・中身の分からないパッケージ・できた／無くなったパッケージ。<b>判定が読むのはこれだけ</b>
 *       （判定の関数は {@link Changes} のメソッドで、{@link Inventory} に触れない）</li>
 * </ul>
 * 以前は 13 個の集合が 1 つのクラスに並び、どれが判定の入力で、どれが入力を作るための途中の材料かを、使っている場所を
 * 追って読み分ける必要があった（判定に基準を混ぜると「前回あったかどうか」で答えが変わり、解析し直す順に依る）。
 */
final class StaleTypes {

    /** 基準（前回と今回の姿）。判定は読まない */
    private final Inventory inventory = new Inventory();
    /** 変化（今回変わったもの）。判定が読むのはこれだけ */
    private final Changes changes;

    StaleTypes(Set<String> libraryPackages) {
        this(libraryPackages, Set.of());
    }

    /**
     * @param libraryPackages 変わった jar のパッケージ（{@link LibraryDiff#changedPackages}）
     * @param libraryTypes    中身の変わった jar の型（{@link LibraryDiff#changedTypes}）
     */
    StaleTypes(Set<String> libraryPackages, Set<String> libraryTypes) {
        this.changes = new Changes(libraryPackages, libraryTypes);
    }

    // =====================================================================
    // 基準
    // =====================================================================

    /** 基準: 前回と今回の姿。変化（{@link Changes}）を導く材料で、判定の入力ではない */
    private static final class Inventory {
    /**
     * 前回宣言されていた型: パス1 の終わりの {@link Changes#types}（無効になったブロックが宣言していた型）と、有効なブロックが
     * 宣言していた型（{@link StaleTypes#declaredInValidBlock}）。パス2 で宣言された型がこれに無ければ新しい型。
     * {@link StaleTypes#endOfOldCache} を呼ぶまでは null（新しい型を数えない）
     */
        Set<String> declaredBefore;
        /** 有効なブロックが宣言していた型（パス1）。同じ名前のファイルの組として後からパス2 に回るファイルの型も、新しい型ではない */
        final Set<String> validTypes = new HashSet<>();
    /**
     * 部分型の索引（親型の連鎖）。親型 -> それを親に持つ型（H 行の親型の列。子が 1 つなら {@code String}、
     * 2 つ以上なら {@code List<String>}）。旧キャッシュのすべてのブロックと、今回解析した・引き継いだブロックの
     * H 行から作る（{@link StaleTypes#register}）。差分更新のときだけ作り、型 1 つあたり文字列 1 つと参照 1 つで持つ
     */
        final Map<String, Object> subtypes = new HashMap<>();
    /**
     * ソースのパッケージとその頭の部分。前回（旧キャッシュのすべてのブロックの H 行）と今回（有効なブロックと、今回
     * 解析した・引き継いだブロックの H 行）。片方にだけあるものは、できた・無くなったパッケージ。変わった jar の
     * パッケージとその頭の部分（{@link Changes#libraryPrefixes}）も、できた・無くなったかもしれないものとして扱う。
     * パッケージがあるかどうかで、JDT が解決できなかった名前（{@code org.missing.pkg.Type}）をどこまでパッケージ
     * として読むか（エラーと、回復した型の名前 {@code org.missing}・{@code org.missing.pkg}）が変わる
     * （経緯は docs/cache-unification-qa.md の Q80）
     */
        final Set<String> packagesBefore = new HashSet<>();
        final Set<String> packagesNow = new HashSet<>();

        /** 親型 -> 子の関係を部分型の索引に足す */
        void addSubtype(String parent, String child) {
            Object known = subtypes.get(parent);
            if (known == null) {
                subtypes.put(parent, child);
            } else if (known instanceof String one) {
                List<String> list = new ArrayList<>(2);
                list.add(one);
                list.add(child);
                subtypes.put(parent, list);
            } else {
                @SuppressWarnings("unchecked")
                List<String> list = (List<String>) known;
                list.add(child);
            }
        }

        /** 索引にある、{@code type} を親に持つ型を {@code out} に足す */
        void addSubtypesTo(String type, ArrayDeque<String> out) {
            Object children = subtypes.get(type);
            if (children instanceof String child) {
                out.add(child);
            } else if (children != null) {
                @SuppressWarnings("unchecked")
                List<String> list = (List<String>) children;
                out.addAll(list);
            }
        }

        /** 前回宣言されていなかった型か。パス1 を読み終える前（前回の型が分からないうち）は、新しい型を数えない */
        boolean isNew(String typeFqn) {
            return declaredBefore != null && !declaredBefore.contains(typeFqn);
        }
    }

    // =====================================================================
    // 変化
    // =====================================================================

    /**
     * 変化: 今回変わったもの。判定（{@link #ruleFor}・{@link #collisionRule}）はここだけを読む。
     * どの集合も増える一方で、減らない（{@link #changedSourcePackages} だけは {@link StaleTypes#endOfSources} で決め直す）
     */
    private static final class Changes {
        /** 変わった型（変更・削除されたファイルが宣言していた型と、解析し直して宣言が変わった型。部分型で閉じている） */
        final Set<String> types = new HashSet<>();
        /** 変わった型のパッケージ（無名パッケージは空文字） */
        final Set<String> packages = new HashSet<>();
    /**
     * 新しいトップレベルの型ができたパッケージ（無名パッケージは空文字）。同じパッケージの型は、そのパッケージの
     * ファイルのオンデマンド import と {@code java.lang} の型を隠す（JLS 6.4.1）ので、そのパッケージのブロックと、
     * そのパッケージをオンデマンド import するブロックを解析し直す（{@link #hidesNamesIn}）
     */
        final Set<String> newTopLevelPackages = new HashSet<>();
        /** 追加・変更・削除された jar のパッケージと、その頭の部分 */
        final Set<String> libraryPackages;
        final Set<String> libraryPrefixes = new HashSet<>();
        /**
         * 中身の変わった jar の型（FQN。入れ子の型の区切りは {@code .}）。依存 jar をクラスごとに比べられたときだけ入る
         * （{@link LibraryDiff#changedTypes}）。名前の増減は無い（あればパッケージが {@link #libraryPackages} に入る）ので、
         * 名前の隠蔽・型とパッケージの衝突は見ず、その型（か入れ子の型）を I 行に持つブロックだけに当てる
         * （{@link #touchesLibraryType}）
         */
        final Set<String> libraryTypes;
    /**
     * 中身（宣言する型）の分からないソースのパッケージ。解析に失敗したファイル（{@link BlockWriter#failed}）と、
     * 無効になった・消えたブロックのうち型を 1 つも宣言していなかったもの（解析に失敗したファイルの印のブロックを含む）の
     * パッケージ（置き場所のフォルダから求める。{@link StaleTypes#packageOfUnit}）。どの型が増えた・減った・変わったか分からないので、
     * 変わった jar のパッケージと同じ決まりで扱う（{@link StaleTypes#packageMatch}）。無名パッケージは
     * {@link LibraryFact#UNNAMED_PACKAGE}
     */
        final Set<String> opaquePackages = new HashSet<>();
        final Set<String> opaquePrefixes = new HashSet<>();
    /**
     * できた・無くなったパッケージ（{@link Inventory#packagesBefore} と {@link Inventory#packagesNow} の片方にだけあるもの）。
     * 今のパッケージがそろうパス3 の最初に {@link StaleTypes#endOfSources} で決める。それまでは空
     */
        final Set<String> changedSourcePackages = new HashSet<>();
    /**
     * {@link #changedSourcePackages} と {@link #libraryPrefixes} の親のパッケージ（{@link #collisionRule}）。
     * 前者は {@link StaleTypes#endOfSources} で、後者は作るときに決める
     */
        final Set<String> parentsOfChangedSource = new HashSet<>();
        final Set<String> parentsOfChangedLibrary = new HashSet<>();

        Changes(Set<String> libraryPackages, Set<String> libraryTypes) {
            this.libraryPackages = new HashSet<>(libraryPackages);
            this.libraryTypes = new HashSet<>(libraryTypes);
            for (String p : libraryPackages) {
                addPrefixes(p, libraryPrefixes);
            }
            addParents(libraryPrefixes, parentsOfChangedLibrary);
        }

        boolean isEmpty() {
            return types.isEmpty() && libraryPackages.isEmpty() && libraryTypes.isEmpty() && opaquePackages.isEmpty()
                    && changedSourcePackages.isEmpty();
        }

        boolean hasSourceChanges() {
            return !types.isEmpty() || !opaquePackages.isEmpty() || !changedSourcePackages.isEmpty();
        }

        /** {@link StaleTypes#collisionRule} の本体 */
        StaleRule collisionRule(String ownPackage) {
            if (ownPackage == null || ownPackage.isEmpty()) {
                return null;
            }
            if (parentsOfChangedSource.contains(ownPackage)) {
                return StaleRule.COLLIDES_WITH_SOURCE_PACKAGE;
            }
            return parentsOfChangedLibrary.contains(ownPackage) ? StaleRule.COLLIDES_WITH_LIBRARY_PACKAGE : null;
        }

        /** {@link StaleTypes#ruleFor} の本体。ソースの変化・中身の分からないパッケージ・変わった jar の順に見る */
        StaleRule ruleFor(String depsCsv, String ownPackage) {
            if (depsCsv.isEmpty() || isEmpty()) {
                return null;
            }
            StaleRule source = sourceRule(depsCsv, ownPackage);
            if (source != null) {
                return source;
            }
            StaleRule opaque = opaqueRule(depsCsv, ownPackage);
            return (opaque != null) ? opaque : libraryRule(depsCsv, ownPackage);
        }

        /** I 行がソースの変化（変わった型・パッケージ・名前を隠す新しい型）に触れるか。{@link #ruleFor} のソースの側 */
        private StaleRule sourceRule(String depsCsv, String ownPackage) {
            if (hidesNamesIn(ownPackage)) {
                return StaleRule.NEW_TYPE_HIDES_NAMES;
            }
            for (String d : depsCsv.split(",")) {
                if (d.isEmpty()) {
                    continue;
                }
                boolean onDemand = d.endsWith(".*");
                String p = onDemand ? d.substring(0, d.length() - 2) : d;
                if (types.contains(p)) {
                    return StaleRule.CHANGED_TYPE;
                }
                if (underChangedType(p)) {
                    return StaleRule.UNDER_CHANGED_TYPE;
                }
                // 型の名前（か頭の部分）ができた・無くなったパッケージと同じなら、型とパッケージの衝突（JLS 7.1）で
                // 解決が変わりうる（collisionRule の、使う側）
                if (changedSourcePackages.contains(p) || underPackages(p, changedSourcePackages)) {
                    return StaleRule.PACKAGE_APPEARED_OR_VANISHED;
                }
                if (onDemand && (packages.contains(p) || newTopLevelPackages.contains(p))) {
                    return StaleRule.ON_DEMAND_OF_CHANGED_PACKAGE;
                }
            }
            return null;
        }

    /**
     * 自分のパッケージに新しいトップレベルの型ができたか（JLS 6.4.1 の隠蔽で、このブロックのどの名前の解決先も
     * 変わりうる）。自分のパッケージが分からない（型を宣言していない）ブロックは、どのパッケージの新しい型にも
     * 隠されうるとみなす
     */
        private boolean hidesNamesIn(String ownPackage) {
            if (newTopLevelPackages.isEmpty()) {
                return false;
            }
            return ownPackage == null || newTopLevelPackages.contains(ownPackage);
        }

        /**
         * I 行が変わった jar のパッケージ（{@link StaleTypes#packageMatch}）か、中身の変わった jar の型
         * （{@link #touchesLibraryType}）に触れるか。当たらなければ null
         */
        StaleRule libraryRule(String depsCsv, String ownPackage) {
            PackageMatch m = packageMatch(depsCsv, ownPackage, libraryPackages, libraryPrefixes);
            if (m == null) {
                return touchesLibraryType(depsCsv) ? StaleRule.LIBRARY_CHANGED_TYPE : null;
            }
            return switch (m) {
                case OWN_PACKAGE -> StaleRule.LIBRARY_OWN_PACKAGE;
                case TYPE -> StaleRule.LIBRARY_TYPE;
                case ON_DEMAND -> StaleRule.LIBRARY_ON_DEMAND;
            };
        }

        /**
         * I 行が、中身の変わった jar の型（{@link #libraryTypes}）に触れるか。I 行の名前（オンデマンド import
         * {@code 名前.*} は {@code .*} を外した名前）が、その型そのものか、その型の入れ子の型（頭の部分がその型）なら触れている。
         * <ul>
         *   <li>jar の型の親型（{@code java.*} 以外）は、その型を名前にしたファイルの I 行に推移的に載っている
         *       （{@link BindingNames} の「型の頭」）ので、親の中身が変わったときも、子を使うファイルに当たる</li>
         *   <li>入れ子の型は外側の型のクラスファイルにも書かれる（InnerClasses 属性）が、外側の型の本体だけが変わったときは
         *       入れ子の型のクラスファイルは変わらない。入れ子の型を名前にするファイルは、外側の型から継承の探索・可視性の
         *       判定を受けるので、頭の部分でも当てる</li>
         *   <li>I 行にクラスファイルの名前のまま（{@code a.Outer$Inner}）残った型（{@link #underChangedType}）にも当たるよう、
         *       {@code $} は {@code .} と同じ区切りとして比べる</li>
         * </ul>
         * 名前の増減は無いので、自分のパッケージ・パッケージの頭の部分では当てない（{@link StaleTypes#packageMatch} との違い）
         */
        boolean touchesLibraryType(String depsCsv) {
            if (depsCsv.isEmpty() || libraryTypes.isEmpty()) {
                return false;
            }
            for (String d : depsCsv.split(",")) {
                if (d.isEmpty()) {
                    continue;
                }
                String name = d.endsWith(".*") ? d.substring(0, d.length() - 2) : d;
                if (name.indexOf('$') >= 0) {
                    name = name.replace('$', '.');
                }
                if (libraryTypes.contains(name)) {
                    return true;
                }
                for (int i = name.indexOf('.'); i > 0; i = name.indexOf('.', i + 1)) {
                    if (libraryTypes.contains(name.substring(0, i))) {
                        return true;
                    }
                }
            }
            return false;
        }

        /** I 行が中身の分からないパッケージに触れるか（{@link StaleTypes#packageMatch}）。当たらなければ null */
        StaleRule opaqueRule(String depsCsv, String ownPackage) {
            PackageMatch m = packageMatch(depsCsv, ownPackage, opaquePackages, opaquePrefixes);
            if (m == null) {
                return null;
            }
            return switch (m) {
                case OWN_PACKAGE -> StaleRule.OPAQUE_OWN_PACKAGE;
                case TYPE -> StaleRule.OPAQUE_TYPE;
                case ON_DEMAND -> StaleRule.OPAQUE_ON_DEMAND;
            };
        }

    /**
     * 名前の頭の部分（{@code a.b.C} の {@code a}・{@code a.b}。名前そのものは除く）のどれかが変わった型か。
     * パッケージ {@code a.b} と同じ名前の型 {@code a.b}（パッケージ {@code a} のクラス {@code b}）を足す・消すと、
     * {@code a.b.C} と書いたファイルの解決が変わる（JLS 6.5.2・7.1。経緯は docs/cache-unification-qa.md の Q87）。
     * 入れ子の型（{@code p.Outer.Inner} と変わった {@code p.Outer}）も当たる。入れ子の型はたいてい外側の型と
     * 一緒に変わった型になっている（同じファイル）ので、これで増えるのは外側の型だけが部分型の索引で変わった型に
     * なったときだけである（多すぎても解析し直すファイルが増えるだけ）。
     *
     * <p>{@code $} も区切りとみなす。jar のクラスが参照していたソースの入れ子の型を JDT が
     * 見つけられないと、クラスファイルの名前のまま（{@code app.Outer$Inner}）I 行に残る。あとで {@code app/Outer.java}
     * に {@code Inner} を足したら、そのファイルを解析し直さないと、全件解析では解決できる呼び出しが解決できないまま残る
     */
        private boolean underChangedType(String name) {
            for (int i = 1; i < name.length(); i++) {
                char c = name.charAt(i);
                if ((c == '.' || c == '$') && types.contains(name.substring(0, i))) {
                    return true;
                }
            }
            return false;
        }
    }

    /** 中身の分からない変化のあったパッケージへの当たり方（{@link StaleTypes#packageMatch} の 3 つの枝） */
    private enum PackageMatch { OWN_PACKAGE, TYPE, ON_DEMAND }

    /**
     * I 行が、中身の分からない変化のあったパッケージ（{@code pkgs}。変わった jar のパッケージか、解析に失敗したファイルの
     * パッケージ）に触れるか。どの型が増えた・減った・変わったか分からないので、次のどれかなら触れているとみなす
     * （上から {@link PackageMatch#TYPE}・{@link PackageMatch#ON_DEMAND}・{@link PackageMatch#OWN_PACKAGE}。見る順は自分のパッケージが先）。
     * <ul>
     *   <li>型（{@code a.b.C}・{@code a.b.C.Inner}）の頭の部分がそのパッケージ。点の無い型（無名パッケージの型）は、
     *       無名パッケージ（{@link LibraryFact#UNNAMED_PACKAGE}）がそこにあるとき。型の名前そのものがそのパッケージか
     *       その頭の部分（{@code prefixes}）のときも（型とパッケージの衝突。JLS 7.1）</li>
     *   <li>オンデマンド import（{@code p.*}）の {@code p} が、そのパッケージかその頭の部分（{@code prefixes}）か、
     *       頭の部分がそのパッケージ（{@code import static org.lib.K.*}・{@code import org.lib.Outer.*} の型
     *       {@code org.lib.K} のパッケージ {@code org.lib}。型のメンバーを持ち込む import も {@code 名前.*} の形で I 行に
     *       載るので、名前そのものではなく頭の部分で当てる）</li>
     *   <li>自分のパッケージがそこにある（同じパッケージを jar とソースに分けて置く・無名パッケージ。自分のパッケージが
     *       分からなければあるとみなす）。I 行に何かあれば当たる。そのパッケージの型が同じパッケージの型として、
     *       オンデマンド import・{@code java.lang} の型（JLS 6.4.1。経緯は docs/cache-unification-qa.md の Q54）だけでなく、
     *       完全修飾名の頭の区切り（{@code a.b.C} の {@code a}。JLS 6.5.2 で型が先に選ばれる）も隠しうる</li>
     * </ul>
     *
     * @return 当たり方。当たらなければ null
     */
    private static PackageMatch packageMatch(String depsCsv, String ownPackage, Set<String> pkgs,
                                             Set<String> prefixes) {
        if (depsCsv.isEmpty() || pkgs.isEmpty()) {
            return null;
        }
        if (ownPackage == null || pkgs.contains(ownPackage.isEmpty() ? LibraryFact.UNNAMED_PACKAGE : ownPackage)) {
            return PackageMatch.OWN_PACKAGE;
        }
        for (String d : depsCsv.split(",")) {
            if (d.isEmpty()) {
                continue;
            }
            if (d.endsWith(".*")) {
                String p = d.substring(0, d.length() - 2);
                if (prefixes.contains(p) || underPackages(p, pkgs)) {
                    return PackageMatch.ON_DEMAND;
                }
            } else if (underPackages(d, pkgs) || prefixes.contains(d)
                    || (d.indexOf('.') < 0 && pkgs.contains(LibraryFact.UNNAMED_PACKAGE))) {
                return PackageMatch.TYPE;
            }
        }
        return null;
    }

    // =====================================================================
    // 育てる（基準を読み、変化を増やす）
    // =====================================================================

    /**
     * パス2 を終えた（今のソースのパッケージがそろった）。できた・無くなったパッケージを決める。
     * パス3・パス4 で解析し直すファイルは中身が変わっていないので、パッケージも変わらない
     */
    void endOfSources() {
        changes.changedSourcePackages.clear();
        for (String p : inventory.packagesBefore) {
            if (!inventory.packagesNow.contains(p)) {
                changes.changedSourcePackages.add(p);
            }
        }
        for (String p : inventory.packagesNow) {
            if (!inventory.packagesBefore.contains(p)) {
                changes.changedSourcePackages.add(p);
            }
        }
        changes.parentsOfChangedSource.clear();
        addParents(changes.changedSourcePackages, changes.parentsOfChangedSource);
    }

    /**
     * 中身の分からないパッケージを加える（{@link Changes#opaquePackages}）。{@code pkg} は空文字なら無名パッケージ。
     * {@code null}（パッケージを求められない）なら無名パッケージとみなす（無名パッケージの型の名前には点が無いので、
     * 当たるのは点の無い名前だけ。多すぎても解析し直すファイルが増えるだけ）
     */
    void addOpaque(String pkg) {
        String p = (pkg == null || pkg.isEmpty()) ? LibraryFact.UNNAMED_PACKAGE : pkg;
        if (changes.opaquePackages.add(p)) {
            addPrefixes(p, changes.opaquePrefixes);
        }
    }

    /** 前回のソースにあった型のパッケージ（旧キャッシュの H 行） */
    void packageBefore(String pkg) {
        if (pkg != null && !pkg.isEmpty()) {
            addPrefixes(pkg, inventory.packagesBefore);
        }
    }

    /** 今のソースにある型のパッケージ（有効なブロックと、今回解析した・引き継いだブロックの H 行） */
    void packageNow(String pkg) {
        if (pkg != null && !pkg.isEmpty()) {
            addPrefixes(pkg, inventory.packagesNow);
        }
    }

    void add(String typeFqn, String pkg) {
        mark(typeFqn);
        changes.packages.add(pkg == null ? "" : pkg);
    }

    /**
     * 型を「変わった型」にし、索引にあるその部分型も（推移的に）変わった型にする。部分型は、親から継承したものが
     * 変わっているので、それを使う側の事実も変わりうる（クラスの説明「親型の連鎖」）
     */
    private void mark(String typeFqn) {
        ArrayDeque<String> work = new ArrayDeque<>();
        work.add(typeFqn);
        while (!work.isEmpty()) {
            String t = work.poll();
            if (changes.types.add(t)) {
                inventory.addSubtypesTo(t, work);
            }
        }
    }

    /**
     * H 行 1 つの親型の関係を部分型の索引に足す。親がすでに変わった型なら、この型も（その部分型も）変わった型に
     * する（親が変わった jar のパッケージの型なら、この型を宣言するファイルは親を I 行に持つので jar の変化で
     * 解析し直し、そのとき変わった型になる。{@link ReanalysisCascade#WHEN_DECLARATIONS_CHANGED}）。索引に足すのと
     * 変わった型を広げるのをどちらの向きでも行うので、変わった型はいつでも「索引に載った関係について部分型で
     * 閉じている」。H 行をどの順に読んでも、型をどの順に変わった型にしても、最後に同じ集合になる
     */
    void register(TypeFact t) {
        String child = t.typeFqn();
        for (String parent : t.superTypes()) {
            inventory.addSubtype(parent, child);
            if (changes.types.contains(parent)) {
                mark(child);
            }
        }
    }

    /** 有効なブロックが宣言していた型（パス1。{@link Inventory#declaredBefore} に数える） */
    void declaredInValidBlock(String typeFqn) {
        inventory.validTypes.add(typeFqn);
    }

    /** パス1 を読み終えた。ここまでの型を「前回宣言されていた型」として固定する */
    void endOfOldCache() {
        inventory.declaredBefore = new HashSet<>(changes.types);
        inventory.declaredBefore.addAll(inventory.validTypes);
    }

    /**
     * 変わった（または新しい）ファイルが宣言する型を加える。前回宣言されていなかったトップレベルの型なら、
     * そのパッケージを「新しい型ができたパッケージ」として覚える（クラスの説明「新しい型」）。
     * 入れ子の型（{@code Main.Inner}）は外側の型（前回もあった）を通してしか名前にならないので数えない
     */
    void addDeclared(String typeFqn, String pkg) {
        add(typeFqn, pkg);
        if (!inventory.isNew(typeFqn)) {
            return;
        }
        String p = (pkg == null) ? "" : pkg;
        String rest = p.isEmpty() ? typeFqn
                : typeFqn.startsWith(p + ".") ? typeFqn.substring(p.length() + 1) : null;
        if (rest != null && !rest.isEmpty() && rest.indexOf('.') < 0) {
            changes.newTopLevelPackages.add(p);
        }
    }

    // =====================================================================
    // 判定（変化だけを読む）
    // =====================================================================

    /**
     * 「変わった型」も「変わった jar のパッケージ」も「中身の分からないパッケージ」も「できた・無くなったパッケージ」も
     * 無い（＝どのブロックも再解析に回らない）。できた・無くなったパッケージは {@link #endOfSources} のあとで数える
     */
    boolean isEmpty() {
        return changes.isEmpty();
    }

    /** ソースの側の変化（変わった型・中身の分からないパッケージ・できた・無くなったパッケージ）があるか */
    boolean hasSourceChanges() {
        return changes.hasSourceChanges();
    }

    /**
     * これまでに加えた型と中身の分からないパッケージの数。連鎖の打ち切りに使う。
     * 1周しても増えていなければ、もう一周しても同じ結果になる（どちらも増える一方で減らない）
     */
    int mark() {
        return changes.types.size() + changes.opaquePackages.size();
    }

    /**
     * 自分のパッケージ（{@code ownPackage}）の中に、できた・無くなったパッケージ（とその頭の部分）か、変わった jar の
     * パッケージ（とその頭の部分）があるか。パッケージ {@code a} のトップレベルの型 {@code b} は、パッケージ
     * {@code a.b} と衝突する（JLS 7.1。JDT は型のファイルに「collides with a package」のエラーを出す）。JDT がパッケージが
     * あるかをソースフォルダのフォルダと jar から決めるので、このエラーは型のファイルをどのバッチで解析しても同じで、
     * 型のファイルを解析し直せば全件解析と同じになる（経緯は docs/cache-unification-qa.md の Q87 の逆向き）。
     * どの型が衝突するかは見ず、親のパッケージのファイルをすべて解析し直す（多すぎても解析し直すファイルが増えるだけ）。
     * 無名パッケージ（{@code ownPackage} が空文字）は見ない。JDT は無名パッケージの型とトップレベルのパッケージの衝突を
     * 報告しない
     *
     * @return 当たらなければ null。ソースのパッケージに当たれば {@link StaleRule#COLLIDES_WITH_SOURCE_PACKAGE}、
     *         jar のパッケージだけに当たれば {@link StaleRule#COLLIDES_WITH_LIBRARY_PACKAGE}
     */
    StaleRule collisionRule(String ownPackage) {
        return changes.collisionRule(ownPackage);
    }

    /** {@link #collisionRule} の集計の内訳（当たらなければ {@link ReanalysisReason#UNTOUCHED}） */
    ReanalysisReason collidesWithChangedPackage(String ownPackage) {
        return StaleRule.reasonOf(collisionRule(ownPackage));
    }

    /**
     * I行（依存する型のカンマ区切り）が、変わった型または変わった jar のパッケージに触れているか。
     * "pkg.*"（オンデマンド import）は、そのパッケージの型が1つでも変わっていれば触れているとみなす。
     * ソースの変更に触れていればそちらを理由として返す（集計の内訳のため）。
     *
     * <p>自分のパッケージ（{@code ownPackage}）か、オンデマンド import したパッケージに新しいトップレベルの型ができて
     * いれば、I 行に何かあるブロックは触れているとみなす（{@link StaleRule#NEW_TYPE_HIDES_NAMES}。同じパッケージの型はオンデマンド import と
     * {@code java.lang} の型を隠す。JLS 6.4.1）。どの名前が隠されるかは照合しない
     *
     * <p>自分のパッケージに変わった jar の型があれば（同じパッケージを jar とソースに分けて置く）、jar の型も
     * 同じパッケージの型として、オンデマンド import と {@code java.lang} の型を隠しうる（JLS 6.4.1）。jar のどの
     * 型が増えたかは分からないので、I 行に何かあれば触れているとみなす（経緯は docs/cache-unification-qa.md の Q54）
     *
     * <p>I 行の型の名前の頭の部分が変わった型なら（パッケージ {@code a.b} と同じ名前の型 {@code a.b} を足した）、
     * {@code a.b.C} の解決が変わるので触れているとみなす（{@link StaleRule#UNDER_CHANGED_TYPE}）
     *
     * <p>オンデマンド import（{@code p.*}）は、パッケージ {@code p} ができた・無くなったときも触れているとみなす。
     * JDT はパッケージ {@code a} がその下のパッケージ（{@code a.b}）だけでできていても {@code import a.*} を解決するので、
     * 最後の下のパッケージが無くなると import のエラーが出る（{@link #endOfSources}）
     *
     * <p>中身の分からないパッケージ（{@link Changes#opaquePackages}。解析に失敗したファイルのパッケージ）には、変わった jar の
     * パッケージと同じ決まりで触れる（{@link #packageMatch}）。理由はソースの変化にする
     *
     * @return 当たった規則（{@link StaleRule}）。いくつも当たるときは、ソースの変化・中身の分からないパッケージ・
     *         変わった jar の順で最初のもの（集計の内訳はソースが先）。当たらなければ null
     * @param ownPackage そのブロックが宣言する型のパッケージ。型を 1 つも宣言していない（{@code package-info.java}）
     *                   なら null で、そのときはどのパッケージのブロックでもありうるとみなす
     */
    StaleRule ruleFor(String depsCsv, String ownPackage) {
        return changes.ruleFor(depsCsv, ownPackage);
    }

    /** {@link #ruleFor} の集計の内訳（当たらなければ {@link ReanalysisReason#UNTOUCHED}） */
    ReanalysisReason touches(String depsCsv, String ownPackage) {
        return StaleRule.reasonOf(ruleFor(depsCsv, ownPackage));
    }

    /**
     * I 行が変わった jar のパッケージに触れるか。{@link #touches} の jar の側で、ソースの変化に触れるかとは
     * 別に見る（解析し直したときに連鎖させるかの判定に使う。{@link BlockWriter#libraryDriven}）
     */
    boolean touchesLibrary(String depsCsv, String ownPackage) {
        return changes.libraryRule(depsCsv, ownPackage) != null;
    }

    /**
     * 型が、変わった jar の型か、変わった jar のパッケージの型を<b>継承しているか</b>（H 行の親型・親クラスの連鎖・
     * jar の型の推移的な親型のどれかが当たるか。{@link BlockWriter#libraryDriven}）。
     *
     * <p>jar の変化で解析し直したファイルの型を使う側（その型だけを I 行に持つファイル）の事実が変わるのは、
     * その型の宣言が変わったとき（宣言の指紋。{@link ReanalysisCascade#WHEN_DECLARATIONS_CHANGED}）と、その型が jar の
     * 親から継承するものが変わったときだけである（経緯は docs/cache-unification-qa.md の Q84 の {@code Sub extends l1.Mid}、
     * {@code Mid extends l2.Top}）。継承するものが変わるなら、親を辿った先のどれかのクラスの形（親の一覧を含む）が
     * 変わっているか、クラスの名前が増えた・減ったパッケージにあるので、H 行の名前と照らせば分かる。
     * 本体の中でだけ jar の型を使っているファイルは当たらない。
     *
     * <p>自分のパッケージでは当てない（{@link #touchesLibrary} との違い）。同じパッケージに足された jar の型が宣言の
     * 名前を隠したなら、宣言の指紋が変わる
     */
    boolean inheritsChangedLibrary(TypeFact t) {
        if (changes.libraryPackages.isEmpty() && changes.libraryTypes.isEmpty()) {
            return false;
        }
        StringBuilder names = new StringBuilder();
        for (String s : t.superTypes()) {
            names.append(s).append(',');
        }
        for (String s : t.superclasses()) {
            names.append(s).append(',');
        }
        for (String pair : t.binarySupertypes()) {
            // 「jar の型>親型」。どちらの側も、この型から親を辿って着く jar の型
            names.append(pair.replace('>', ',')).append(',');
        }
        String csv = names.toString();
        return packageMatch(csv, NO_PACKAGE, changes.libraryPackages, changes.libraryPrefixes) != null
                || changes.touchesLibraryType(csv);
    }

    /** どのパッケージとも一致しない、自分のパッケージの代わり（{@link #inheritsChangedLibrary}） */
    private static final String NO_PACKAGE = "\u0000";

    /**
     * I 行が中身の分からないパッケージ（{@link Changes#opaquePackages}）に触れるか。触れていたブロックは、変わった jar に
     * 触れていたブロックと同じく、解析し直したら宣言する型を変わった型にする（{@link BlockWriter#jarDriven}）
     */
    boolean touchesOpaque(String depsCsv, String ownPackage) {
        return changes.opaqueRule(depsCsv, ownPackage) != null;
    }

    // =====================================================================
    // 名前の部品
    // =====================================================================

    /** FQN の点で区切った頭の部分（{@code org}・{@code org.acme}）と FQN そのものを足す */
    private static void addPrefixes(String typeFqn, Set<String> out) {
        for (int dot = typeFqn.indexOf('.'); dot > 0; dot = typeFqn.indexOf('.', dot + 1)) {
            out.add(typeFqn.substring(0, dot));
        }
        out.add(typeFqn);
    }

    /** パッケージの親（最後の点より前）を集める。点の無いもの（親が無名パッケージ）は入れない */
    private static void addParents(Set<String> packages, Set<String> out) {
        for (String p : packages) {
            int dot = p.lastIndexOf('.');
            if (dot > 0) {
                out.add(p.substring(0, dot));
            }
        }
    }

    /**
     * 名前の頭の部分（名前そのものは除く）のどれかが {@code pkgs} にあるか。型名なら、そのパッケージが
     * {@code pkgs} にあるか（名前だけではどこまでがパッケージか（内部クラスかどうか）分からないので、
     * "." で区切った前方部分を全部試す）
     */
    private static boolean underPackages(String name, Set<String> pkgs) {
        if (pkgs.isEmpty()) {
            return false;
        }
        for (int i = name.indexOf('.'); i > 0; i = name.indexOf('.', i + 1)) {
            if (pkgs.contains(name.substring(0, i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * ソースフォルダから見たコンパイル単位の名前（{@code a/b/C.java}。{@link ProjectLayout#unitNameOf}）から、
     * 置き場所のフォルダのパッケージ（{@code a.b}）を求める。フォルダの直下なら空文字（無名パッケージ）
     */
    static String packageOfUnit(String unitName) {
        int slash = unitName.lastIndexOf('/');
        return (slash <= 0) ? "" : unitName.substring(0, slash).replace('/', '.');
    }
}
