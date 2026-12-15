// Copyright 2026 Inoue Kazuhiro (instreest). SPDX-License-Identifier: Apache-2.0
package jche.analysis;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import jche.cache.CacheFormat;
import jche.cache.CallSite;
import jche.cache.CallSiteValues;
import jche.cache.ConstantFact;
import jche.cache.DependenciesRow;
import jche.cache.FieldAccessFact;
import jche.cache.FieldAssignFact;
import jche.cache.FieldDeclFact;
import jche.cache.FileAnalysis;
import jche.cache.FileRow;
import jche.cache.FunctionalImplFact;
import jche.cache.Guard;
import jche.cache.HintFact;
import jche.cache.MethodDeclFact;
import jche.cache.OverrideFact;
import jche.cache.ResolutionFailure;
import jche.cache.ReturnFact;
import jche.cache.SymbolTable;
import jche.cache.TypeFact;
import jche.cache.ValueNode;
import jche.util.FileHash;
import jche.util.Messages;

/**
 * 解析結果（{@link FileAnalysis}。ソースファイル 1 つ分の事実）を、キャッシュの 1 ブロックの行にする。
 *
 * <p>「事実をどの行にどう並べるか」（R・H・D・O・V・C/U・M・A・K・J の順、記号表・ガードの番号の振り方、I 行の依存と
 * 宣言の指紋、F 行の検査値）をここが決める。行の形式そのものは {@link CacheFormat} と各 record の {@code toRow} が決める。
 * ここを変えてブロックに書かれる内容が変われば、{@link CacheFormat#VERSION} を上げる。
 *
 * <p>状態を持たない関数だけを置く（入力は {@link FileAnalysis}、出力は行の並び）。書き出し・件数・進捗・連鎖の判定
 * （{@link BlockWriter}）と分けてあるのは、並べ方だけをファイルも解析も無しに確かめられるようにするため
 * （{@code test/unit} の BlockRowsCheck）。
 */
final class BlockRows {

    private BlockRows() {
    }

    /**
     * 1ファイル分のブロックの行（F 行から。ファイルに書くとおりの並び）。行の並びは {@link CacheFormat} のとおり。
     *
     * <p>ブロックはメモリ上で組む。記号表（S 行）は参照する行より前に置くが、記号の番号は
     * 参照する行を組みながら振るので先に書けないのと、F 行に書く検査値はブロックの残りの行が
     * 揃ってから決まるため。記号は行を書く順（R・D・O・C/U・M・A）に初めて現れた順に振る
     * （{@link SymbolTable}）。条件の表（G 行）も同じで、ガードの番号は C 行・U 行を組みながら、
     * 初めて使った順に振る（同じアトムの並びは同じ番号）。
     *
     * <p>new の証拠（{@link FileAnalysis#hints}）は行にせず、ここで呼び出し箇所に結びつけて C 行・U 行の
     * hints 列に書く（{@link #hintsByScope}）。
     */
    static List<String> of(FileAnalysis fa) {
        if (fa.callSites.size() != fa.callSiteValues.size()) {
            // 呼び出し箇所と値は同じ位置どうしで 1 行にする。数が違えば書き手の誤り
            throw new IllegalStateException(Messages.format("analysis.cache.valuesMismatch",
                    fa.relativePath, fa.callSites.size(), fa.callSiteValues.size()));
        }
        SymbolTable symbols = new SymbolTable();
        // 記号を参照する行を、記号を振る順（R・D・O・C/U・M・A）に先に組む。
        // 読み手（CallGraphBuilder）がメソッドを ID 化する順（R → D → O → C/U）もこれと同じ
        List<String> returns = new ArrayList<>(fa.returns.size());
        for (ReturnFact r : fa.returns) {
            returns.add(r.toRow(symbols));
        }
        List<String> declarations = new ArrayList<>(fa.declarations.size());
        for (MethodDeclFact d : fa.declarations) {
            declarations.add(d.toRow(symbols));
        }
        List<String> overrides = new ArrayList<>(fa.overrides.size());
        for (OverrideFact o : fa.overrides) {
            overrides.add(o.toRow(symbols));
        }
        // 呼び出し箇所（解決できたものも失敗したものも）はソース上の順のまま書く。
        // 読み手が import 推定の候補をエッジにしたとき、元の呼び出しの並びが保たれる。
        // 値（レシーバ・実引数・ガードの番号・new の証拠）は同じ位置の callSiteValues から作り、同じ行の末尾に書く
        Map<List<Guard.Atom>, Integer> guardIds = new HashMap<>();
        List<String> guards = new ArrayList<>();
        Map<String, String> hints = hintsByScope(fa);
        List<String> calls = new ArrayList<>(fa.callSites.size());
        for (int i = 0; i < fa.callSites.size(); i++) {
            CallSite site = fa.callSites.get(i);
            CallSiteValues v = fa.callSiteValues.get(i);
            int guard = guardIdOf(v.guard(), guardIds, guards);
            String hint = (site.caller() == null || v.recvKey().isEmpty())
                    ? "" : hints.getOrDefault(scopeOf(site.caller().key(), v.recvKey()), "");
            calls.add(site.toRow(symbols, new CallSiteValues.Row(v.recv(), v.args(), guard, hint)));
        }
        List<String> functionals = new ArrayList<>(fa.functionalImpls.size());
        for (FunctionalImplFact m : fa.functionalImpls) {
            functionals.add(m.toRow(symbols));
        }
        List<String> accesses = new ArrayList<>(fa.fieldAccesses.size());
        for (FieldAccessFact a : fa.fieldAccesses) {
            accesses.add(a.toRow(symbols));
        }

        List<String> body = new ArrayList<>();
        // I行はF行の直後に置く（差分更新で、ブロックを読み進める前に依存を判定するため）。
        // 依存・自分の宣言の指紋の 2 列
        body.add(new DependenciesRow(String.join(",", dependenciesOf(fa)), declarationsDigestOf(fa)).toRow());
        // 型解決に失敗した箇所（X 行）は I 行の直後。記録のための行で、読み手は判定に使わない
        for (ResolutionFailure x : fa.failures()) {
            body.add(x.toRow());
        }
        body.addAll(symbols.rows());
        // 値グラフ（N行）は番号順。参照する行（G・R・C/U・J 行）より前にあれば、読み手は 1 回で取り込める
        for (ValueNode n : fa.valueNodes) {
            body.add(n.toRow());
        }
        // 条件の表（G 行）は N 行の直後。subject はノードを指し、C 行・U 行はガードの番号で指す
        body.addAll(guards);
        // return は全部書く（追跡できないものも -1 として。読み手には U）。
        // 「追跡できない return が1つでもあれば戻り値は不定」という判定は読み手が行う。
        // D 行より前に置く（読み手はここでメソッドを ID 化する。以前の形式と同じ順にするため）
        body.addAll(returns);
        for (TypeFact t : fa.types) {
            body.add(t.toRow());
        }
        body.addAll(declarations);
        // O行はD行の直後。読み手は宣言をID化してから上書き関係を引くので、この順でなければならない
        body.addAll(overrides);
        for (FieldDeclFact v : fa.fieldDecls) {
            body.add(v.toRow());
        }
        body.addAll(calls);
        body.addAll(functionals);
        body.addAll(accesses);
        // K行は指紋の順に並べる。同じソースならいつ解析しても同じ並びになり、
        // 旧キャッシュとの突き合わせ（宣言の連鎖）が並び順に振り回されない
        body.addAll(sortedConstantRows(fa));
        // フィールドへの代入は、同じブロックの V 行（フィールド宣言）と組で判定する（読み手はブロックの終わりで渡す）
        for (FieldAssignFact j : fa.fieldAssigns) {
            body.add(j.toRow());
        }

        // 検査値は F 行（crc 列を空にした形）から始める。F 行の件数も守る（CacheFormat の「ブロックの検査値」）
        FileRow file = new FileRow(fa.relativePath, fa.size, fa.errors, fa.hash, fa.syntaxErrors,
                fa.unresolvedCount(), fa.resolutionState(), "").sealedWith(body);
        List<String> rows = new ArrayList<>(body.size() + 1);
        rows.add(file.toRow());
        rows.addAll(body);
        return rows;
    }

    /**
     * 解析に失敗したファイルの印のブロックの行（F 行と空の I 行だけ。F 行の直後は必ず I 行。内容ハッシュは空で、
     * 次の実行でも必ず解析し直す）。検査値は {@link #of} と同じ求め方
     */
    static List<String> failedMarker(String relativePath, long size) {
        List<String> body = List.of(DependenciesRow.EMPTY.toRow());
        return List.of(new FileRow(relativePath, size, 0, "", 0, 0, CacheFormat.RESOLUTION_FAILED, "")
                .sealedWith(body).toRow(), body.get(0));
    }

    /**
     * 条件（アトムの並び）のガード番号。無ければ -1。初めて出てきた並びなら番号を振り、G 行を足す
     * （番号は 0 から詰めて、初めて使った順。1 つのガードのアトムは同じ番号で続けて並ぶ）
     */
    private static int guardIdOf(List<Guard.Atom> atoms, Map<List<Guard.Atom>, Integer> ids, List<String> rows) {
        if (atoms.isEmpty()) {
            return -1;
        }
        Integer known = ids.get(atoms);
        if (known != null) {
            return known;
        }
        int id = ids.size();
        ids.put(atoms, id);
        for (Guard.Atom atom : atoms) {
            rows.add(atom.toRow(id));
        }
        return id;
    }

    /**
     * new の証拠を「呼び出し元＋変数のキー」（{@link #scopeOf}）でまとめ、型の FQN をカンマ区切りにしたもの。
     *
     * <p>以前は X 行として書き、読み手がキャッシュ全体から同じ鍵で集めていた。変数のキー（バインディングキー）は
     * そのファイルの宣言を指すので、結びつけは同じファイルの中で閉じる。1 つだけ違うのは、同じメソッドキーが
     * 2 つのファイルにある（同じクラスが重複している）場合で、以前は両方のファイルの証拠が混ざっていたが、
     * 今はそれぞれのファイルの証拠がそれぞれのファイルの呼び出し箇所にだけ付く（その方が正しい）
     */
    private static Map<String, String> hintsByScope(FileAnalysis fa) {
        if (fa.hints.isEmpty()) {
            return Map.of();
        }
        Map<String, Set<String>> types = new LinkedHashMap<>();
        for (HintFact h : fa.hints) {
            if (HintFact.KIND_NEW.equals(h.kind())) {
                types.computeIfAbsent(scopeOf(h.callerKey(), h.scopeKey()), k -> new LinkedHashSet<>())
                        .add(h.value());
            }
        }
        Map<String, String> joined = new HashMap<>();
        for (Map.Entry<String, Set<String>> e : types.entrySet()) {
            joined.put(e.getKey(), String.join(",", e.getValue()));
        }
        return joined;
    }

    /** 証拠を引く鍵（呼び出し元のメソッドキーと変数のキー） */
    private static String scopeOf(String callerKey, String variableKey) {
        return callerKey + '\u0000' + variableKey;
    }

    /** K行を指紋の順に並べたもの */
    private static List<String> sortedConstantRows(FileAnalysis fa) {
        List<ConstantFact> sorted = new ArrayList<>(fa.constants);
        sorted.sort(Comparator.comparing(ConstantFact::fingerprint));
        List<String> rows = new ArrayList<>(sorted.size());
        for (ConstantFact k : sorted) {
            rows.add(k.toRow());
        }
        return rows;
    }

    /**
     * 自分の宣言の指紋（I 行の指紋の列）。宣言の鍵と修飾子（{@link FileAnalysis#declarationKeys}）と、宣言している
     * 定数の値（K 行の指紋）を並べてハッシュにしたもの。どちらも無ければ空文字。
     *
     * 旧キャッシュの同じ列（{@link BlockWriter} の oldDeclarations）と突き合わせて、「宣言か定数の値が変わったか」だけを見る
     * （{@link ReanalysisCascade#WHEN_DECLARATIONS_CHANGED}）。中身をヒープに持たないよう、ファイルごとに
     * ハッシュ1つ（16文字）だけ覚える
     */
    static String declarationsDigestOf(FileAnalysis fa) {
        List<String> lines = new ArrayList<>(fa.declarationKeys.size() + fa.constants.size());
        lines.addAll(fa.declarationKeys);
        for (ConstantFact k : fa.constants) {
            lines.add("K " + k.fingerprint());
        }
        return digestOf(lines);
    }

    static String digestOf(List<String> fingerprints) {
        if (fingerprints.isEmpty()) {
            return "";
        }
        Collections.sort(fingerprints);
        StringBuilder sb = new StringBuilder();
        for (String f : fingerprints) {
            sb.append(f).append('\n');
        }
        return FileHash.ofText(sb.toString());
    }

    /**
     * I行の内容。バインディング解決で参照した型と import の型から、
     * 自分が宣言する型を除いたもの（自分の変更は F 行の同一性で検知できる）
     */
    private static List<String> dependenciesOf(FileAnalysis fa) {
        Set<String> own = new HashSet<>();
        for (TypeFact t : fa.types) {
            own.add(t.typeFqn());
        }
        TreeSet<String> deps = new TreeSet<>();
        for (String t : fa.referencedTypes) {
            if (!own.contains(t)) {
                deps.add(t);
            }
        }
        for (String t : fa.imports) {
            if (!own.contains(t)) {
                deps.add(t);
            }
        }
        return new ArrayList<>(deps);
    }
}
