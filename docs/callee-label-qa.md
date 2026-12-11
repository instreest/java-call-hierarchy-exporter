# `callee` 列の表記と `NO_IMPL` の注記 — Q&A

`call-hierarchy.csv` の `callee` 列を「クラス名.メソッド名」だけにし、
本体を持つ実装が無い呼び出し（`NO_IMPL`）の注記を出さなくした判断を残す。
関連: [prompt-B-detailed.md](prompt-B-detailed.md) 4.1（列の仕様）、
[doma-generated-impl-qa.md](doma-generated-impl-qa.md)（同じ「実装が無い」でも言い分ける場合）。

> **その後の変更**: `NO_IMPL` の注記は [note-tags-qa.md](note-tags-qa.md) で階層側に戻した。
> 注記に `[UNEXPANDED:*]` のタグが付き、`grep -v` で種類ごとに落とせるようになったため、
> 下の Q3 の前提（注記を全部同じ土俵で目で拾うので埋もれる）が無くなったのが理由。
> `callee` 列についての判断（Q1・Q2）は今も有効。
>
> **その後の変更**: 列は [call-hierarchy-semantic-columns-qa.md](call-hierarchy-semantic-columns-qa.md) で意味論の範疇ごとに組み替えた。
> ヘッダーは `caller,location,invoked-method,invocation-mode,edge-kind,implementation,resolved-by,note,depth,call-hierarchy`。
> `callee` 列は `implementation` に名前が変わり（中身は同じ）、注記は `call-hierarchy` の末尾から固定列 `note` に移った。
> 引数型を付けない判断は `implementation` 列にそのまま引き継いだ。オーバーロードを見分ける列（JVM のディスクリプタの `descriptor`）は一度足したが、長くなるので取りやめた。

## 結論

- `callee` は `クラス単純名.メソッド名`。完全修飾のパッケージも引数型も付けない
- 外部 jar からの被参照の行（`external-ref:*`）の `callee` も同じ表記に揃えた
- ~~`NO_IMPL`（本体を持つ実装がソース上に1つも無い）の注記 `実装なし（宣言のまま）: 理由` は
  `call-hierarchy.csv` に出さない~~ → 現在は `[UNEXPANDED:NO_IMPL] no implementation with a body in the source`
  として出す（[note-tags-qa.md](note-tags-qa.md)）
- 絞れなかった事実そのものは `methods.csv` の `unresolvedCalls` / `unresolvedCause` にも残る

### Q1. なぜ完全修飾と引数型をやめたのか

この列の用途は Excel のフィルタで「どの呼び出し先か」を選ぶこと。パッケージと引数型が付くと
1 つの呼び出し先がオーバーロードの数だけ選択肢に分かれ、列幅も広く、目で追う階層列
（`call-hierarchy`）とも表記が食い違っていた。フィルタで選ぶ単位は
「クラスとメソッド」でよい、というのが利用者の実感に合う。

### Q2. オーバーロードとパッケージ違いの同名クラスは見分けられなくなるのでは

`callee` だけでは見分けられなくなる。ただし行そのものは 1 呼び出し 1 行のままで、
`caller` 列に呼び出し箇所のファイルと行番号が出ているので、行が混ざったり消えたりはしない。
引数型まで込みで識別したいときは `methods.csv` の `method` 列（`Repo.save(java.util.List)` の形。
略名が衝突する組だけ完全修飾に戻す仕組みもそのまま）を使う。

### Q3. `NO_IMPL` の注記を消すのは「呼び出しを静かに落とす」ことにならないか

ならない。消えるのは注記だけで、**行は出したまま**（宣言のまま 1 行）。
インターフェースが多いプロジェクトではこの注記が何百行にも付き、
`[UNEXPANDED:CYCLE]`・深さ制限・`CHA候補N件` のような「読み手が次に動くための注記」が埋もれていた。
「実装がソースに無い」ことは `methods.csv` の `unresolvedCause` に残るので、
まとめて調べたいときはそちらを見る。

**現在**: この判断は取り消した。注記にタグが付いたことで
`grep -v '\[UNEXPANDED:NO_IMPL\]'` で落とせるようになり、「埋もれるから出さない」は
「出した上で読み手が選ぶ」で足りるようになった。`NO_IMPL` は
「ソースを読めた上で実装が見つからない」＝ `source.folders` の設定漏れかデッドコードの
疑いという、件数のわりに調べる価値が高い側でもある（[note-tags-qa.md](note-tags-qa.md) Q4）。

### Q4. 「実装はコンパイル時生成」の注記も消すのか

消さない。あれは「ソースに実装が無い」理由が分かっていて、
生成されるクラス名まで出せる（読み手が次に見る場所が決まる）注記なので残す。
