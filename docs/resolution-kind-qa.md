# 解決結果の根拠を列挙にし、行の結論を 1 か所で決める — 実装時の QA 一覧

Issue なし（依頼: 認知的負債・技術的負債の調査で挙げた施策 4「解決結果に `Kind`（enum）を持たせ、ラベル文字列は
表示時だけ作る。注記・`resolved-by`・`InventoryReport` を 1 つの `Outcome` から導く。『解決済みの辺』の列挙を 1 つにする」）。
迷ったこと・困ったことと、その結論を Q&A の形で残す。

対応の要点:

- `Resolution` は根拠を文字列（`"CHA"`・`"STATIC_BOUND:PRIVATE"`）で持ち、段どうしの判定を `equals` / `startsWith` で
  行っていた（`src` 全体で 14 か所）。根拠を列挙 `Resolution.Kind` と添える語（`detail`）に分け、判定は種類で行う。
  綴り（`label()`）は出力に書くときにだけ作る（Q1・Q2）
- 1 行の結論（確定・候補のまま・ラムダが未特定・実装なし …）を `jche.report.Outcome` の 1 か所で判定し、
  `resolved-by` 列・注記・methods.csv の `unresolvedCause` はそこから言い方だけを選ぶ（Q3）
- 3 か所の判定が実際に食い違っていた 1 件を直した。ラムダまで特定できた呼び出しを methods.csv が
  `unresolvedCalls` に数えていた（Q4）。**出力が変わるのはこの 1 点だけ**で、期待値 9 ファイルを更新した
- 経路に依らない「解決済みの辺」を辿る場所は `CallResolver#forEachTarget` に寄せ、どの集合を辿るか
  （呼び出し先だけ／規則で呼び戻される側も）を `EdgeTargets` で名指しする（Q5・Q6）
- キャッシュに入る事実は変わらない（読み手だけの変更）ので `CacheFormat.VERSION` は上げていない

---

## Q1. 綴りを変えずに列挙にできるか

できる。添える語の無い種類は列挙子の名前がそのまま綴りになる（`CHA`・`SINGLE_IMPL`・`DATAFLOW_FIELD` …）。
添える語のある種類は 4 つ:

| 種類 | 綴り | 添える語 |
|---|---|---|
| `STATIC_BOUND` | `STATIC_BOUND:PRIVATE` など | 理由（`BindKind#resolutionOf`） |
| `NOT_OVERRIDABLE` | `NOT_OVERRIDABLE:FINAL_METHOD` など | 理由 |
| `GENERATED_IMPL` | `GENERATED_IMPL:Doma` など | フレームワーク名 |
| `PROVIDER` | 拡張の `label()` そのまま | 拡張のラベル |

`Resolution` のコンストラクタが「添える語を持つ種類なのに語が無い／その逆」を弾く。列挙子の名前を変えると出力が
変わるので、名前は変えない（`Kind` の説明に書いた）。回帰テストの call-hierarchy.csv は 1 文字も変わっていない。

## Q2. 拡張のラベルを独立した種類（`PROVIDER`）にしたのはなぜか

以前は拡張の返した文字列がそのままラベルになり、ツールのラベルと同じ土俵で比べられていた。拡張が
`plugin.mapping.label=CHA` や `DATAFLOW_X` を名乗ると、「CHA のままなら経路の宣言の型で絞る」「`DATAFLOW_` で始まれば
サーバーが推定として扱う」といった判定に、拡張の結果が意図せず乗る。`CallResolver#narrowByBound` の説明は
「拡張で集めた候補は利用者が与えた条件なので、経路の宣言の型で覆さない」と書いており、綴りが偶然一致したときだけ
その決まりが破れていた。種類を分けたので、拡張が何を名乗っても段の判定は変わらない（綴りは今までどおり出る）。
同梱の題材に、ツールのラベルと同じ綴りを名乗る拡張は無い。

## Q3. `Outcome` は何を決め、何を決めないか

決めるのは「この行を読み手に何と言うか」の 7 通り（`CANDIDATES`・`UNEXPANDED_CANDIDATES`・`LAMBDA_RESOLVED`・
`LAMBDA_UNDETERMINED`・`GENERATED_IMPL`・`NO_IMPL`・`RESOLVED`）で、材料は解決結果・「宣言された呼び出し先を
ラムダが実装しているか」・「候補の数が `expand.max.candidates` 以下か」の 3 つ。判定の順に意味がある
（特定できたラムダ → ラムダが未特定 → 生成される実装 → 実装なし）ので、順は `Outcome#of` にだけ書く。

決めないのは言い方。`resolved-by` 列は接頭辞と綴り、注記は列に無い情報（候補の件数とレシーバの由来・生成される
実装の FQN・繋いだ規則）、`unresolvedCause` はタグとレシーバの由来、と出すものが違うので、3 か所はそれぞれ
`switch (outcome)` を持つ。結論を足すと、言い方を足していない `switch` がコンパイルで落ちる（以前は「判定の順を
`noteFor` とそろえる」とコメントで頼んでいた）。

経路の上の事情（この経路では到達しない・循環・ソースが無い・深さの上限）は、解決結果とは独立で注記の前半に出る。
これは `Outcome` に入れていない（行の結論ではなく、その行から先へ降りるかどうかの事情）。

## Q4. methods.csv の `unresolvedCalls` が減ったのはなぜか（出力の変更）

`InventoryReport` は「宣言された呼び出し先をラムダが実装していて、候補が 1 件」なら `[UNEXPANDED:LAMBDA]` として
数えていた。階層の側（`resolvedBy`・`noteFor`）は、その前に「どのラムダが渡ってきたかまで分かった
（`DATAFLOW_LAMBDA`）」を見て確定として扱う。同じ呼び出しが call-hierarchy.csv では `RESOLVED:DATAFLOW_LAMBDA`
（注記なし）、methods.csv では「絞れなかった呼び出し」に数えられていた。README は `unresolvedCalls` を
「具象クラスを 1 つに絞れなかった呼び出しの件数」と説明しているので、数えていたほうが誤り。結論を 1 か所で
決めるようにした結果、数えなくなった。

期待値の差分は 9 ファイル（`whole`・`entry`・`jarchange`・`cacheblocks`・`workspace`・`stacktrace`）の methods.csv で、
変わった行すべてについて「変わったのは `unresolvedCalls` と `unresolvedCause` の 2 列だけ・件数は減る方向・
消えた理由は `LAMBDA` だけ・増えた理由は無い」ことを機械的に確かめてから更新した。call-hierarchy.csv は変わらない。

methods.csv は経路に依らない解決（`resolve`）で数えるので、経路で初めてラムダが特定できる呼び出しは今までどおり
`[UNEXPANDED:LAMBDA]` に数える（少なすぎる側には倒れない）。

## Q5. 「解決済みの辺」の辿り方を寄せたのはどこまでか

経路に依らない解決を辿る 5 か所（入次数・到達の判定・ワークスペースの範囲・転置索引・解析サーバーの呼び出し先の木）
を `CallResolver#forEachTarget(辺, EdgeTargets, 受け取り手)` に寄せた。それぞれが `resolve(e).targets()` と
`callbackTargets(e, null)` のループを自分で書いていて、「規則で呼び戻される側を数えるか」が場所ごとに違うことが
読み比べないと分からなかった。`EdgeTargets` の説明に、場所と集合の対応を表で書いた。辿る集合そのものは変えていない。

call-hierarchy.csv の行を作る `StreamingTreeWalker` は寄せていない。経路の情報を使い（`resolveOnPath`）、行ごとに
解決結果そのもの（種類・候補の数）と規則の本文が要るので、相手のメソッド ID だけを渡す口では足りない。

## Q6. 解析サーバーの木が規則で呼び戻される側を辿らないのは直さないのか

今回は直していない。CSV には `forEach` に渡したラムダの本体や `Thread#start()` → `run()` の行が出るが、IDE の木
（転置索引と呼び出し先の木）には出ない。そろえるのが正しい向きだと考えるが、木の行が増えて `test/server` の期待と
プラグインの表示が変わるので、読み手のモデルを直すこの変更とは分けた。`EdgeTargets` の説明に「望んでそうしている
わけではない」と書いた。直すときは `InboundIndex#build` と `CallTree#neighbours` の `RESOLVED` を
`RESOLVED_AND_CALLBACKS` に替える（呼び戻しの行には辺の番号ではなく規則が要るので、行の理由の出し方も決める）。

## Q7. メモのメモリは増えないか

エッジごとの解決結果のメモは「候補の配列への参照 + ラベルへの参照」だった。「候補の配列への参照 + 種類の番号
（1 バイト）+ 添える語への参照」になり、エッジあたり 1 バイト増える。添える語はほとんどの辺で無く、あるものは
共有する（理由は定数、フレームワーク名と拡張のラベルは `internDetail`）。段 1 のメモ（メソッドごと）は、配列 2 本を
`Resolution` の配列 1 本にした。
