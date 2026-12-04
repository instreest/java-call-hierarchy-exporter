# `call-hierarchy.csv` を意味論の範疇ごとの列にする — Q&A

`call-hierarchy.csv` の列を「どこで／何を書いたか／どう届いたか／何が動くか」に分け、あわせて
this の実行時クラスを経路で持ち回って実装を絞るようにした判断を残す。
関連: [call-hierarchy-columns-qa.md](call-hierarchy-columns-qa.md)（`resolved-by` と `depth` を足したときの判断）、
[callee-label-qa.md](callee-label-qa.md)（クラス名.メソッド名の表記）、[note-tags-qa.md](note-tags-qa.md)（注記のタグ）、
[resolution-selection-design.md](resolution-selection-design.md)（解決と選択の層）、
[resolved-by-naming-qa.md](resolved-by-naming-qa.md)（仕様の用語に合わせた名前）。

## 結論

ヘッダーは次の 11 列（最後の `call-hierarchy` だけ可変長）。

```
caller,location,invoked-method,descriptor,invocation-mode,edge-kind,implementation,resolved-by,note,depth,call-hierarchy
```

| 範疇 | 列 | 何で決まるか |
|---|---|---|
| どこで | `caller`・`location` | ソースの位置（事実） |
| 何を書いたか | `invoked-method`・`descriptor`・`invocation-mode` | コンパイル時に決まる（JLS 15.12.3・13.1。事実） |
| どう届いたか | `edge-kind` | 書いた呼び出しそのものか、ツールが繋いだ辺か |
| 何が動くか | `implementation`・`resolved-by` | ツールの推定（JVMS 5.4.6 の選択を静的に近似したもの）と、その確度 |
| 補足 | `note` | ほかの列に無いこと（打ち切りの理由・候補の件数・繋いだ規則） |
| 木の中の位置 | `depth`・`call-hierarchy` | 起点からの経路 |

- 以前の `callee` 列は `implementation` に名前が変わった（中身は同じ）。「書いた呼び出し先」と「動く実装」が
  1 つの列に混ざって読めたのを、2 つの列に分けた
- 注記は `call-hierarchy` の末尾から固定列 `note` に移した。`call-hierarchy` の最後の列は必ずその行のノードになる
- 実装を絞る読み手に `DATAFLOW_THIS`（this の実行時クラスの持ち回り）を足した。**出力の列には実行時クラスを出さない**
- キャッシュの形式は `jche-cache-v48`（C 行の末尾にディスクリプタ、修飾子に `viainterface`・`methodref`・`ctorinvocation`）。v49 で static の呼び出しにも修飾する型を書く（Q2）。v50 で交差型の受け手・配列の `clone()`・シグネチャ多相のメソッドを javac に合わせた（Q2・Q3）

## Q&A — 列

### Q1. なぜ列を分けたのか

改修の影響調査では、1 行について 2 つの別の問いがある。「ソースのこの行は**何を**呼ぶと書いてあるか」
（インターフェースのメソッドか、親クラスのメソッドか、どのオーバーロードか）と、「実行時に**どれが**動くか」。
前者はコンパイル時に 1 つに決まる事実で、後者はツールの推定である。以前の列は後者（`callee`）しか持たず、
`dao.find()` と書いた行が `OrderDaoImpl.find` と出るので、書いてある呼び出しを知るにはソースを開く必要があった。
事実の列と推定の列を分ければ、推定が外れている行でも事実の列はそのまま信用できる。

### Q2. `invoked-method` のクラス名は何か。なぜ宣言したクラスではないのか

JLS 13.1 の「呼び出しを修飾する型」（qualifying type）で、クラスファイルのメソッド参照（JVMS 4.4.2）に書かれる型と同じ。
`dao.find()` なら変数 `dao` の型、`find()` / `this.find()` ならその呼び出しを書いたクラス（継承したメソッドでも）。
`ArrayList<String> list; list.add(x)` は `ArrayList.add`、`List<String> list; list.add(x)` は `List.add` になる。
宣言したクラスにすると、どちらも `Collection.add` や `List.add` に寄ってしまい、書いてあることと変わる。
CHA の候補もこの型の部分型から引いている（[resolution-selection-design.md](resolution-selection-design.md)）ので、
読み手が候補の範囲を確かめる手がかりにもなる。

**static のメソッド**も同じに書く。`Sub.util()` で親 `Base` の `util` を呼ぶと `Sub.util`（javac の invokestatic の所有型も
`Sub`）、インスタンスの式で書いた `leaf.util()` は式の型、単純名の `util()` は `util` をメンバに持つ最も内側の囲む型、
static インポートした呼び出しはインポート宣言に書いた型（`import static p.Sub.util;` なら `Sub`）になる。
静的に束縛されるので動くメソッドは変わらず、候補の範囲にも関わらない（キャッシュ形式 v49 で C 行の qualifier に
static の分も書くようにした。当初は宣言したクラスで出していた）。

1 つだけ javac と違う形がある。内部クラスから、外側のクラスが継承した static メソッドを単純名で呼ぶと、JLS 13.1 の
修飾する型は外側のクラスだが、javac は宣言したクラスを書く。ツールは仕様の側（外側のクラス）で出す
（`test/jls` はこの形を食い違いに数えない）。

`private` のメソッドとコンストラクタは継承されないので、修飾する型は宣言したクラスと必ず同じである。

**型変数・交差型の受け手**（`<X extends A & I>` の `x.m()`）は、消去した型（左端の境界 `A`）が `m` をメンバに持てば `A.m`、
持たなければ `m` を宣言した型（`I.m`）になる。javac は後者で受け手を `I` へキャストしてから `invokeinterface I.m` で呼ぶ。
当初は常に左端の境界で書いていて、`invokevirtual A.m` という存在しない参照を出していた（v50 で直した）。

**配列の `clone()`** だけは `int[].clone` のように配列の型で書く（javac のメソッド参照は `[I.clone`。JLS 10.7）。
配列で呼ぶ `toString()` や `getClass()` は、ほかの `Object` のメソッドと同じく `Object.toString`。
`Object` で宣言されたメソッドをインターフェースの変数で呼ぶ形（`shape.toString()`）は、javac と同じく `Object.toString`。

クラス名は `implementation` と同じ単純名（入れ子は `Outer.Inner`）。パッケージ違いの同名クラスは `caller` と `location` で見分ける。

### Q3. `descriptor` はなぜ `invoked-method` の隣で、`implementation` の隣ではないのか

ディスクリプタは「書いた呼び出し」の一部で、JVM が実装を探すときのキーだから（JVMS 5.4.6 は名前とディスクリプタで選ぶ）。
実装の宣言のディスクリプタとは食い違うことがある。

```java
interface Repo<T> { void save(T t); }          // 消去すると save(Object)
class UserRepo implements Repo<User> { public void save(User u) { … } }
repo.save(user);
```

この行は `invoked-method` が `Repo.save`、`descriptor` が `(Ljava/lang/Object;)V`、`implementation` が `UserRepo.save`。
クラスファイルでは `UserRepo` にブリッジメソッド `save(Object)` があり、JVM はそれを選んでから `save(User)` を呼ぶ。
ブリッジはソースに無いので行にしない（共変の戻り値も同じ）。`implementation` 側のディスクリプタが要るときは
`methods.csv` の `method` 列（引数型付き）を使う。

ディスクリプタは宣言の消去形から作る（`BindingNames#descriptorOf`）。型を解決できなかった行と、ラムダ式を書いた箇所の辺
（書いた呼び出しが無い）は空。コンストラクタは持たない（クラスファイルのコンストラクタには、外側のインスタンス・enum の
`name`/`ordinal`・取り込んだ変数が引数に足され、ソースからは決まらない。コンストラクタは行にもならない）。

**宣言のディスクリプタにならない形が 2 つある**（どちらもクラスファイルのメソッド参照に合わせた。v50）。

- 配列の `clone()` は `()Ljava/lang/Object;`。言語の上では戻り値が配列の型（JLS 10.7）だが、クラスファイルは
  `Object.clone` のディスクリプタで参照する。
- シグネチャ多相のメソッド（`MethodHandle.invokeExact` / `invoke`、`VarHandle` のアクセスメソッド。JLS 15.12.3、JVMS 2.9.3）は
  呼び出し箇所ごとに違う。引数は実引数の式の型（`null` は `java.lang.Void`）、戻り値は式文なら `V`、キャストの中なら
  キャストの型、ほかは宣言の戻り値の型。`mh.invokeExact(1, "a");` は `(ILjava/lang/String;)V` になる。
  同じ呼び出し先でも行ごとに違うので、読み手は呼び出し先ではなく辺に持つ（C 行の calleeMods の `sitedescriptor`）。

### Q4. `invocation-mode` はなぜバイトコードの命令名なのか

当初は JLS 15.12.3 の呼び出し方式（static / nonvirtual / super / interface / virtual）の語で出す案だった。
列名を「mode」とするなら値は命令であるべき、という指摘で命令名にした。命令名なら `javap -c` の出力とそのまま突き合わせられ、
仕様書を引かなくても意味が通じる。

| 値 | 書いた呼び出し |
|---|---|
| `invokestatic` | `static` のメソッド（`private static` も） |
| `invokespecial` | `super.m()`（`I.super.m()` も） |
| `invokevirtual` | クラスの型を通したインスタンスメソッド（`private` も） |
| `invokeinterface` | インターフェースの型を通したインスタンスメソッド（インターフェースの `private` も） |
| `invokedynamic` | メソッド参照・ラムダ式を書いた箇所の辺 |
| 空 | 型を解決できなかった行・`import` から型名を推定した行 |

### Q5. `private` のメソッドはなぜ `invokespecial` ではないのか

Java 11 以降の javac は、`private` のインスタンスメソッドを `invokevirtual`（インターフェースなら `invokeinterface`）で
呼ぶ（JEP 181 の nestmate。`Target.hasVirtualPrivateInvoke`）。Java 10 以前は `invokespecial` だった。
このツールは Java 25 で動き、解析対象もその世代を想定するので、**Java 25 の javac が出す形**に固定した。
ソースレベル（`source.level`）で出し分けることもできるが、同じソースの出力がコンパイラの版の設定で変わるより、
1 つに決まっているほうが読み手に説明しやすい。動くメソッドは命令に関係なく宣言そのもの（`resolved-by` は
`RESOLVED:STATIC_BOUND:PRIVATE`）。

### Q6. クラスファイルを読んでいないのに、命令とディスクリプタは正しいのか

ソースから言語仕様のとおりに導いている（修飾する型がインターフェースかどうかを C 行の修飾子 `viainterface` に、
ディスクリプタを C 行の末尾に、書き手が記録する）。正しさは `test/jls` が見る。同じソースを javac でコンパイルした
クラスファイルの invoke 命令と、C 行から導いた命令・ディスクリプタを、呼び出し 1 件ずつ突き合わせている
（`JlsCheck` の「命令とディスクリプタ」）。

javac と形が違うのは次のものだけで、どれも訳し方の都合である。
- `super::m` などのメソッド参照を、javac は合成メソッドに訳してその中から `invokespecial` で呼ぶ。
  ソースに書いてあるのはメソッド参照なので `invokedynamic` と書く
- 文字列連結・ボックス化・enum の `switch` など、javac が足す JDK への呼び出しは、もともと辺にしていない

jar からの被参照の行（`EXTERNAL_USAGE:*`）だけは、jar の `.class` を読んでいるので、そこに書いてある参照と命令そのものを出す
（古い javac でビルドした jar の `private` の呼び出しは `invokespecial` と出る）。

### Q7. `edge-kind` は何のための列か。`resolved-by` と何が違うのか

`resolved-by` は**確度と手法**（1 つに決まったか、どう決めたか）、`edge-kind` は**辺の種類**（JVM の 1 回の呼び出しか、
ツールが繋いだ辺か）で、別の軸である。`DIRECT` 以外の行は `invoked-method` と `implementation` が別のメソッドになり、
名前もディスクリプタも対応しない。

| 行 | `invoked-method` | `implementation` | `edge-kind` |
|---|---|---|---|
| `new Thread(task).start()` | `Thread.start` | `MyTask.run` | `CALLBACK` |
| `method.invoke(obj)` | `Method.invoke` | `Target.run` | `REFLECTION` |
| `Class.forName("x.Target")` | `Class.forName` | `Target.<clinit>` | `CLASS_INIT` |
| `r.run()`（渡ってきたラムダが分かった） | `Runnable.run` | ラムダを書いたメソッド | `LAMBDA` |
| `list.forEach(this::print)` の `this::print` | `Printer.print` | `Printer.print` | `LAMBDA` |

この列が無いと、`DIRECT` の行でだけ成り立つ読み方（「`descriptor` は実装を探すキー」）を、どの行にも当ててしまう。
`resolved-by` の `RESOLVED:CALLBACK`・`RESOLVED:REFLECTION` からも分かるが、候補が複数のとき（`CANDIDATE:CHA` など）は
手法のラベルが変わるので、辺の種類だけで絞れる列を別に持つ。

**却下: `IMPLICIT`**（拡張 `for` の `iterator()`・try-with-resources の `close()` など、ソースに式として書いていない呼び出し）。
コンパイラが足すだけで JVM の普通の呼び出しであり、`invoked-method` と `implementation` は対応する。辺の種類としては
`DIRECT` で、分けると「書いた呼び出しそのものが届く行」を選ぶフィルタが 2 値になる。足さないことにした。

### Q8. `location` はなぜ行番号を持たず、ソースフォルダまでなのか

行番号とファイル名は `caller`（スタックトレース形式）にあり、パッケージは `caller` の完全修飾名から分かる。
`caller` に無いのは「どのソースフォルダ（どのプロジェクト）のファイルか」だけなので、それを出す。
`project.root` からの相対パスで、パッケージのフォルダが始まる手前まで（`src/main/java`）。ワークスペースの他のプロジェクトは
`../app-batch/src` のように出るので、同じ完全修飾名のクラスが複数のプロジェクトにあっても見分けられる。
`project.root` そのものがソースフォルダなら `.`。1 セルなので Excel のフィルタでプロジェクト・モジュールごとに絞れる。

jar からの被参照の行は、**jar があるフォルダ**（同じく `project.root` からの相対パス。FatJar の中の jar は外側の jar の
フォルダ）。jar 名は従来どおり `call-hierarchy` の先頭の列。ツールは jar をクラスローダーではなくファイルとして
開いている（`ExternalUsageScanner#scanJar`）ので、場所はそのまま分かる。

### Q9. `note` はなぜ `depth` の左か

`call-hierarchy` が可変長なので、固定列はその左にしか置けない（[call-hierarchy-columns-qa.md](call-hierarchy-columns-qa.md) の Q1）。
`depth` と `call-hierarchy` は「木の中の位置」で一組なので離さず、その手前に置いた。`resolved-by` の右隣になるので、
確度と、その補足（候補の件数・レシーバの由来）が並ぶ。

以前は注記を階層の末尾に付けていた（行末で `grep` できる利点があった）。固定列にすると、Excel で列として
フィルタでき、`call-hierarchy` の最後の列が必ずその行のノードになる（末尾が注記かノードかを `[` で見分ける必要が無くなる）。
タグ（`[UNEXPANDED:*]` など）と文言は変えていないので、`grep '\[UNEXPANDED'` はそのまま使える。

### Q10. 型解決に失敗した行と、jar からの被参照の行はどう埋めるか

**分からない列は空にする**（推定で埋めない）。

| 行 | `location` | `invoked-method` | `descriptor`・`invocation-mode` | `edge-kind` | `implementation` | `note` |
|---|---|---|---|---|---|---|
| `UNRESOLVED:*` | ファイルのソースフォルダ | ソースに書いてあった名前 | 空 | 空 | 空 | 理由 |
| `RESOLVED:EXTERNAL_GUESS` | 同上 | 推定した `クラス名.メソッド名` | 空 | `DIRECT` | 推定した名前 | `[EXTERNAL] type guessed …` |
| `EXTERNAL_USAGE:*` | jar のフォルダ | `.class` の参照 | `.class` の値 | `DIRECT`（メソッド参照は `LAMBDA`） | 照合した自分のメソッド | `external-ref:*` |

型解決に失敗した行は、以前は `callee` 列に式を入れていた。「動く実装」の列に実装でないものが入るので、
式は `invoked-method`（書いてあること）に移し、`implementation` は空にした。`call-hierarchy` は従来どおり
`(unresolved),式`。

### Q11. 見送った列

- **実行時クラスの列**。「このメソッドを実行しているオブジェクトのクラス」を出す案。値が入るのは `new` まで追えた経路だけで、
  ほとんどの行は空（分からない）になり、空の意味（不明）が「該当なし」と読み違えられる。絞り込みの**材料**としては有用なので、
  出力はせず内部で持ち回ることにした（下の Q12〜）
- **`code` 列**（呼び出しの式そのもの）。ソースを読み直す必要があり（今は出力の段でソースを開かない）、キャッシュに入れると
  大きくなる。影響が出力の作りに及ぶので、別に検討する
- **`caller` の廃止**（`location` と重なるため）。`caller` は Eclipse のスタックトレースコンソールに貼って飛ぶための列で、
  代わりが無いので残した

## Q&A — this の実行時クラスの持ち回り

### Q12. 何を絞れるようになったか

継承したメソッドの中の、this への呼び出し（テンプレートメソッド）。

```java
abstract class AbstractDao { Object findById(long id) { return load(id); }  abstract Object load(long id); }
class UserDaoImpl  extends AbstractDao { Object load(long id) { … } }
class OrderDaoImpl extends AbstractDao { Object load(long id) { … } }

new UserDaoImpl().findById(1L);
```

`findById` の中の `load(id)` は、レシーバが this で、候補は `UserDaoImpl.load` と `OrderDaoImpl.load` の 2 つ。
以前はどの経路でも 2 つとも出していた（`CANDIDATE:CHA`。`own class (this)`）。しかしこの経路で `findById` を実行しているのは
`UserDaoImpl` のオブジェクトなので、動くのは `UserDaoImpl.load` だけである。経路を歩く側が「いまの段のメソッドを実行している
オブジェクトの実行時クラス」（`PathFrame#thisType`）を持ち回り、レシーバが this の呼び出しはその型から実装を選ぶ
（`CallResolver#resolveOnPath(int, DataflowContext, String)`。JVMS 5.4.6 の選択そのもの）。`resolved-by` は
`RESOLVED:DATAFLOW_THIS`。型が分からない経路では従来どおり候補を全部出す。

### Q13. 実行時クラスはいつ分かるとするか

**そのクラスそのもの**と言い切れるときだけ（`StreamingTreeWalker#thisTypeFor`）。

| 降り方 | 次の段の this の実行時クラス |
|---|---|
| `new X(...)` のコンストラクタ | X（匿名クラス・本体付きの enum 定数は、その匿名の型） |
| `this(...)` / `super(...)`（暗黙の `super()` も） | 今の段と同じ |
| レシーバが this の呼び出し（`m()` / `this.m()` / `super.m()`） | 今の段と同じ |
| ラムダの本体（作ったメソッドの段から降りる） | 今の段と同じ（JLS 15.27.2） |
| レシーバの値を `new` まで追えた呼び出し（その場の `new`・ファクトリの戻り値・引数・フィールド） | その `new` の型 |
| それ以外 | 不明 |

不明にするもの: static のメソッド、リフレクション、規則の呼び戻し、渡ってきたラムダ／メソッド参照、別のメソッドが実行する
ラムダ、内部クラスから外側のメソッドを呼ぶ形（レシーバは外側のオブジェクトで、内部クラスの this ではない）、
候補が複数のままの行（どの候補の型かは決まらない）。

### Q14. 「落とさない」決まりに反しないか。型の推定が外れたら実装を落とすのでは

外れうる材料は使わない。型の上限で絞っただけの解決（`DATAFLOW_DECLARED_TYPE`・`SINGLE_IMPL`）、DI の Bean 定義
（プロキシや部分型がありうる）、利用者の規則・拡張は「その型かその部分型」までしか言えないので、実装をそれで決めた行でも
実行時クラスは不明のままにする（`CallResolver#exactReceiverTypeOf`）。使うのは `new` された型だけで、`new X()` で作った
オブジェクトの実行時クラスは X 以外にありえない。抽象クラス・インターフェース・ソースに無い型も入れない。

絞るのは「レシーバが this で、呼び出しを書いたクラスのメンバを呼んでいる」呼び出しだけ（`CallResolver#callsOnSameObject`）。
`other.m()` や、内部クラスの中の `m()`（外側のメソッド）は、this の型では決まらないので絞らない。

### Q15. なぜ出力しないのに持ち回るのか

列にすると空の行が多く読み違いを招く（Q11）が、絞り込みの材料としては、いちばん根拠が強い（推定ではなく JVM と同じ選択になる）。
結果は `implementation` と `resolved-by`（`RESOLVED:DATAFLOW_THIS`）に現れ、実行ログの「データフローで具象クラスを特定」に
件数が出る。

### Q16. キャッシュと差分更新への影響は

this の実行時クラスは読み手（選択の層）だけの話で、キャッシュには入らない。使う事実は、コンストラクタの辺が `new` か
`this(...)`/`super(...)` か（C 行の修飾子 `ctorinvocation`）だけで、呼び出し箇所 1 つで決まる（ファイルの組み方に依らない）。
`dataflow.enabled=false` のときは値を追わないので、分かるのは `new` したコンストラクタの中と、同じメソッドの中の `new`
（`LOCAL_NEW`）から降りた経路だけになる。

## 実装の場所

| 何 | どこ |
|---|---|
| ディスクリプタ・修飾子の記録（書き手） | `BindingNames#descriptorOf`、`CallSiteRecorder#callModsOf`、`FactVisitor`、`ModifierTokens` |
| C 行の形式（v48〜v50） | `CallEdgeFact`、`CacheFormat` |
| 辺の印・メソッドごとのディスクリプタ（読み手） | `CallGraph#edgeFlagsOf`、`MethodTable#descriptor` |
| 書いた呼び出しの 3 列 | `jche.report.InvokedMethod` |
| `edge-kind` の語彙 | `jche.report.EdgeKind`、`StreamingTreeWalker#edgeKindOf` |
| this の実行時クラス | `PathFrame#thisType`、`StreamingTreeWalker#thisTypeFor`、`CallResolver#resolveOnPath`・`callsOnSameObject`・`exactReceiverTypeOf` |
| 行の組み立て | `CallHierarchyCsvWriter` |
| jar の命令・ディスクリプタ・フォルダ | `ClassFileRefs`、`ExternalUsageScanner` |
| 検査 | `test/regression/columns`（列と持ち回りの題材）、`test/jls`（javac の命令・ディスクリプタとの突き合わせ） |
