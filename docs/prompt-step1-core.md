# 再現プロンプト ステップ 1 — Java 呼び出し階層エクスポータの中核を作る

あなたは、この文書だけを仕様として、Java プロジェクトのメソッド呼び出し階層を CSV に書き出すコマンドラインツールの**最初の版**を実装する。
元になった実装（以下「参照実装」）のソースは見られない。付録 C の期待値は参照実装の実際の出力であり、あなたの実装の出力はそれとバイト単位で一致しなければならない。

## 0. この文書の読み方

- **全体の位置づけ**: このツールは複数のステップに分けて作る。この文書はステップ 1（中核）の完全な仕様で、後続ステップは別の文書で指示する。ステップ 1 の出力形式と層の分け方は、後続ステップがそのまま土台にする。
- **構成**: §1〜§2 目的と判断の原則 / §3 範囲 / §4 技術的な前提 / §5〜§9 仕様 / §10 作る順番 / §11 受け入れ検査 / §12 完了の定義 / 付録 A〜C 検査データ（そのままファイルにする）/ 付録 D 期待値の読み解き / 付録 E 検査データのハッシュ。
- **規範の語**: 「〜する」は必須。「〜してよい」は任意。「〜しない」は禁止。「参考」「例」と書いた箇所は規範ではない。
- **要件番号**: `[CFG-1]` のような番号は要件の識別子。コードのコメント・テスト名・最終報告で引用する。後続ステップの指示もこの番号で参照する。
- **固定の文字列**: 等幅で書いた英語の列名・ラベル・注記・ログの文言は出力の契約。1 文字も変えない（大文字小文字・空白・括弧を含む）。
- **仕様と期待値が食い違って見えたとき**: 期待値（付録 C）が正。期待値は書き換えず、実装を合わせ、食い違いを最終報告に書く。
- **質問はできない前提で進める**: この文書で決まらないことは §2 の原則で決め、決めた内容を最終報告に列挙する。
- **理由の欄**: 「理由:」は、その規則を後で崩さないための背景。実装の判断に迷ったときの手がかりにする。

## 1. 作るもの

改修の影響調査をする開発者が、「このメソッドはどこから呼ばれ、どこへ届くか」を**漏れなく**調べるためのツール。Eclipse を起動せず、通常の Java アプリとして動く。

```
設定ファイル ──▶ [解析] ソースを Eclipse JDT のコンパイラで型解決つきで読み、ファイルごとの「事実」を作る
                 [選択] 事実からメソッドの呼び出しグラフを組み、各呼び出しで実際に動く本体（の候補）を決める
                 [出力] 起点のメソッドから深さ優先で辿りながら CSV を 1 行ずつ書く
        ──▶ call-hierarchy.csv  起点からの経路。1 行 = 1 つの呼び出し（Excel で開いてフィルタする）
            methods.csv         ソース上の全メソッドの一覧と呼ばれ方
            run.log             実行ログ
```

`call-hierarchy.csv` の行の例（付録 C より）:

```
caller,callee,resolved-by,depth,call-hierarchy
at shop.Main.main(Main.java:23),Main.run,RESOLVED:NO_OVERRIDE,1,Main.main,Main.run
at shop.Main.run(Main.java:29),BaseDao.find,CANDIDATE:CHA,2,Main.main,Main.run,BaseDao.find,[CANDIDATE:CHA] 2 candidates: field
```

## 2. 判断の原則

仕様に書かれていない場面は、次の順で判断する。

- **[P1] 呼び出しを静かに落とさない。** 解決できない・絞れない・打ち切った呼び出しは、必ず「そうなった」と分かる形（行・注記・WARN）で出力に残す。例外を握りつぶして何も出さずに続行しない。このツールでいちばん悪い不具合は、出力に出ず、エラーにもならない欠けである。
- **[P2] 誤って絞らない。** 「候補が多すぎる」は許されるが、「実際に動く実装が候補から消える」は許されない。根拠が無いときは候補の広いほうを選び、絞れなかったことを出力に書く。
- **[P3] 決定的にする。** 同じ入力からは、バイト単位で同じ CSV が出る。ハッシュ表の反復順・ファイル列挙の順・実行日時に依らせない。スレッドは使わない。
- **[P4] 事実と判断を分ける。** 解析の層が作るのは「ソースファイル 1 つぶんの事実」だけで、その内容はファイルの中身と型解決の結果だけで決まる（設定値にも、どのファイルと一緒に解析したかにも依らない）。除外・上限・候補の選び方・文言といった判断は、事実を読む側で行う。理由: 後続ステップでこの境界にファイル単位のキャッシュと差分更新を入れる。
- **[P5] 木を組み立てずに流す。** 呼び出し階層をメモリ上の木にしない。深さ優先で辿りながら 1 行ずつ書き、保持するのは現在の経路だけにする。理由: 実際のプロジェクトでは出力が数百万行になる。
- **[P6] 出力の語彙は契約。** 列名・`resolved-by` の値・注記のタグは英語で固定する。利用者は Excel のフィルタやスクリプトでこの文字列に依存する。

## 3. ステップ 1 の範囲

### 3.1 含むもの（最低限の機能）

ステップ 1 に入れる基準は、(a) 無いと普通の Java コードで呼び出しが静かに落ちる、(b) 後続ステップが前提にする出力の契約である、(c) 後から安く足せない骨格である、のどれかに当たること。

| # | 機能 | 最初から要る理由 |
|---|---|---|
| F1 | 設定ファイルの読み込みと検証（§6） | すべての入力の入口。黙って既定値に倒れると欠けに気づけない |
| F2 | JDT による型解決つきの解析（依存 jar・JDK を含む。§7.1） | 呼び出し先の特定はコンパイラと同じ型解決でしか正しくできない |
| F3 | 型・メソッド宣言の事実。暗黙のコンストラクタと `<clinit>` の合成（§7.2〜§7.3） | 無いと `new` の先やフィールド初期化子の中の呼び出しが落ちる |
| F4 | 呼び出し辺: メソッド呼び出し・`new`・`this(...)`／`super(...)`・暗黙の `super()`・`super.m()`・メソッド参照・enum 定数・初期化子（§7.4） | どれか 1 つでも欠けると、その構文の先が丸ごと落ちる |
| F5 | ラムダ: 本体を 1 つのノードにし、「関数型の実装がある」事実を残す（§7.5、§7.7） | 本体の呼び出しを落とさず、ラムダが入りうる呼び出しを誤って 1 件に確定しないため |
| F6 | 型階層と上書きの事実（ジェネリクスで鍵が食い違う上書きを含む。§7.2、§7.6） | 仮想呼び出しの候補の土台 |
| F7 | 選択: 静的束縛の分類、JVM と同じ順での実装探索、型階層からの候補（CHA）と修飾する型による絞り込み（§8） | 「実際に動く本体」を決める中核 |
| F8 | 走査と `call-hierarchy.csv`: 起点（全体／エントリ）、経路単位の循環検出、深さ・行数の上限、除外パッケージの素通し、コンストラクタを行にしない、候補の展開上限（§9.3〜§9.5） | 出力の契約そのもの |
| F9 | 型解決に失敗した呼び出しの行（§9.6） | [P1] |
| F10 | `methods.csv`（14 列。§9.7） | 階層に出なかったメソッドと絞れなかった呼び出しを一覧できる唯一の場所 |
| F11 | `run.log`・WARN・終了コード（§9.8） | 欠けの可能性を利用者に知らせる |
| F12 | 回帰テスト（§11、付録） | 以後のステップで出力を壊さないための土台 |

### 3.2 含まないもの（後続ステップ。ステップ 1 では実装しない）

次のものは作らない。名前の付いた列・ラベル・設定キー・ファイルを先回りして用意することもしない。

- **取りこぼしの補完**: 構文が暗黙に呼ぶメソッド（拡張 for 文の `iterator()`・`hasNext()`・`next()`、try-with-resources の `close()`、レコードパターンのアクセサ）、レコードの暗黙のアクセサの宣言、コンパクトなソースファイル（JEP 512）の暗黙のクラス、型解決に失敗した呼び出しの import からの推定、実装探索の精密化（パッケージアクセスのメソッドの上書き、親クラスから継承した実装が型引数を置き換えた親インターフェースを実装する形、enum の final メソッド、static メソッドの継承）、構文エラーで本体を読めなかったファイルを区別する警告、`warnings.txt`。
- **設定の拡張**: 行の継続、パターンの途中の `*`、`source.level`、Eclipse の `.classpath`・マルチモジュール・ビルドファイル（Maven／Gradle）からの自動検出、複数の設定ファイルの一括実行。
- **精度（候補を絞る）**: 同じメソッドの中で `new` した型による絞り込み、値の追跡（ファクトリの戻り値・引数・フィールド・宣言の型・ラムダの受け渡し）、リフレクション、ライブラリ呼び出し規則（呼び戻し・フレームワークの入口・型の対応）、DI コンテナ（Spring）、利用者の拡張、アノテーション処理で生成される実装。
- **規模**: ファイル単位のキャッシュと差分更新、プリミティブ配列によるグラフ、一時ファイル。
- **その他**: 条件分岐による経路の打ち切り、外部 jar からの被参照の走査、対話式 CLI とランチャー、サーバーモードと IDE プラグイン、複数プロジェクトの結合、表示言語の切り替え。

これらが無いことによる既知の欠け（拡張 for 文が呼ぶ利用者定義の `iterator()` が出ない等）は、ステップ 1 では許容する。

### 3.3 後続ステップのために残す継ぎ目

- **[S1]** 事実は「文字列・数・列挙だけを持つ、ファイル単位の不変データ」にする（JDT の型を持たせない）。後でそのまま直列化する。
- **[S2]** 選択は「辺 → (呼び出し先の並び, ラベル)」を返す 1 つの入口に集める（§8.5）。後でこの中に段を挿す。
- **[S3]** 走査は「現在の経路」を明示的なデータとして持つ（§9.4）。後で経路ごとの情報を載せる。
- **[S4]** ログの文言は 1 か所の表に集める。CSV に書く語彙（ラベル・注記）はそれとは別の定数にする。
- **[S5]** 辺には、ステップ 1 で使い切らないものも含めて §7.4 の属性（行・呼び出し先の修飾子・レシーバの由来・修飾する型）をすべて持たせる。

## 4. 技術的な前提

- **[ENV-1]** Java 25 で書き、Java 25 で動かす。理由: JDT は実行中の JVM のクラスライブラリを解析対象の JDK として使うので、実行 JDK が変わると解析結果が変わる。
- **[ENV-2]** 依存は `org.eclipse.jdt:org.eclipse.jdt.core:3.46.0`（とその推移的な依存）だけ。ほかのライブラリは足さない。
- **[ENV-3]** エントリポイントは `src/jche/CallHierarchyExporter.java`（パッケージ `jche`、`main` メソッド）。このファイルに JBang の指示行を置く。

  ```java
  //DEPS org.eclipse.jdt:org.eclipse.jdt.core:3.46.0
  //JAVA 25
  //SOURCES *.java **/*.java
  ```

  `jbang src/jche/CallHierarchyExporter.java <設定ファイル>` でも、コンパイル済みのクラスと JDT の jar をクラスパスに置いた `java -cp ... jche.CallHierarchyExporter <設定ファイル>` でも動く。引数は設定ファイルのパス 1 つ。
- **[ENV-4]** パッケージは次の構成を推奨する（名前は変えてよいが、[ENV-5] の依存方向は守る）。

  | パッケージ | 役割 |
  |---|---|
  | `jche` | エントリ（配線だけ） |
  | `jche.config` | 設定ファイル・パターン |
  | `jche.analysis` | JDT に触る唯一の層。ソースファイル → 事実 |
  | `jche.facts` | 事実のデータ型（record） |
  | `jche.graph` | 事実 → メソッド表・型階層・選択 |
  | `jche.report` | 走査・CSV |
  | `jche.util` | ログ・文言の表 |

- **[ENV-5]** `org.eclipse.jdt.*` を import してよいのは解析の層（`jche.analysis`）だけ。グラフ・出力の層は事実のデータ型だけを読む。事実のデータ型は解析の層にも設定にも依存しない。
- **[ENV-6]** コメントと Javadoc は日本語で、「何をしているか」より「なぜそうするか」を書く。識別子・ログ・CSV は英語。
- **[ENV-7]** 1 つのクラスに全部を書かない。目安として 1 ファイル 500 行以内。

## 5. 名前とデータモデル

### 5.1 名前の作り方

- **[NAME-1] 型名（typeFqn）**: `ITypeBinding` の消去（`getErasure()`。null ならそのまま）から、(1) `getQualifiedName()`。メンバー型は `.` 区切りになる（`shop.notify.Notifier.Mail`）。(2) 空なら（匿名クラス・ローカルクラス）`getBinaryName()`（`shop.task.Tasks$1`、`p.Outer$1Local`）。(3) それも空なら `getKey()` の空白類を `_` に置き換えたもの。どれも取れない型は名前なしとし、それを要する宣言は記録せず、呼び出しなら未解決（§7.8）に倒す。
- **[NAME-2] パッケージ**: 型の `getPackage().getName()`。無名パッケージは空文字列。
- **[NAME-3] メソッドキー**: `<typeFqn>#<名前>(<引数>)`。必ず `IMethodBinding.getMethodDeclaration()`（型引数を具体化する前の宣言）から作る。名前はコンストラクタなら `<init>`。引数は、各引数型の消去の名前を `,` で繋ぐ（空白なし）。配列は要素型の名前に次元ぶんの `[]`。プリミティブは `int` などそのまま。型変数は上限の消去（上限が無ければ `java.lang.Object`）。可変長引数は配列。
  例: `shop.Main#main(java.lang.String[])`、`shop.Main#<init>(shop.dao.Dao)`、`shop.repo.Repo#save(java.lang.Object,int)`（`void save(T item, int copies)`）。
- **[NAME-4] シグネチャ**: キーの `#` より後ろ（`save(java.lang.Object,int)`）。
- **[NAME-5] 解決できなかった型**: `isRecovered()` が真で、鍵（`getKey()`）がパッケージを持たない `L<識別子>;` の形の型は、`?.<識別子>` と名付ける。親型として記録するときは、回復した型すべてに `?.` を付ける。理由: `?` は Java の名前に使えないので、無名パッケージにある本物の型と衝突して誤った親子関係を作ることがない。
- **[NAME-6] 表示用の名前**（グラフ・出力の層で作る）:
  - **単純型名**: typeFqn からパッケージ名と区切りの `.` を除いたもの（`Notifier.Mail`、`Tasks$1`）。
  - **短いラベル**: `<単純型名>.<表示メソッド名>`。表示メソッド名は、コンストラクタなら単純型名の最後の `.` より後ろ（`Main.Main`、`Notifier.Mail.Mail`、`Tasks$1.Tasks$1`）、それ以外はメソッド名そのまま（`Main.<clinit>` を含む）。
  - **スタックトレース形式**: `at <パッケージ>.<単純型名の . を $ に置き換えたもの>.<メソッド名>(<ファイル名>:<行>)`。メソッド名は実名（`<init>`・`<clinit>`）。ファイル名は、そのメソッドを宣言したソースファイルの名前（フォルダなし）。無名パッケージなら `<パッケージ>.` を付けない。ラムダのノード（§7.5）は、型にラムダのノードの型、メソッド名に「囲むメソッド」（[LAM-3]）の実名を使う。
    例: `at shop.task.Tasks$Cleanup.exec(Tasks.java:6)`、`at shop.Main.<init>(Main.java:15)`、匿名クラスのフィールド初期化子に書いたラムダの中なら `at shop.view.Panel$1.<init>(Panel.java:10)`。
  - **完全なシグネチャ**（ログ用）: `<typeFqn>.<表示メソッド名>(<キーの引数>)`。例: `shop.notify.Notifier.send(java.lang.String)`。

### 5.2 データモデル

- **[MODEL-1] メソッドのノード**は 3 種類ある。
  - (a) ソースに宣言のあるメソッド
  - (b) 合成した宣言: 暗黙のコンストラクタ・`<clinit>`・ラムダのノード（§7.3、§7.5）
  - (c) 外部メソッド: 辺の呼び出し先としてだけ現れ、ソースに宣言が無いもの（JDK・jar のメソッド）

  メソッド表は「(a)(b) のすべて」と「辺の呼び出し先のすべて」の和集合で、キーで一意。各ノードは次を持つ。

  | 属性 | 内容 |
  |---|---|
  | キー・パッケージ・typeFqn・名前・引数 | [NAME-1]〜[NAME-3] |
  | hasSource | (a)(b) は真、(c) は偽 |
  | hasBody | (a) は本体の有無、(b) は真、(c) は**真**（ソースが無いので、本体があるものとして扱う） |
  | 修飾子 | `public` `protected` `private` `static` `final` `abstract` `default` の集合。(c) は辺に記録した呼び出し先の修飾子（[EDGE-6]）から取る |
  | 種別 | コンストラクタか／`<clinit>` か／ラムダのノードか／匿名クラスのメソッドか |
  | 宣言の位置 | ファイル（project.root からの相対パス。区切りは `/`）・宣言行・ファイルの中での宣言の通し番号（(a)(b) だけ） |

- **[MODEL-2] 辺（解決できた呼び出し）**: 呼び出し元のキー・呼び出し先（キーと、その部分であるパッケージ・typeFqn・名前・引数）・行・呼び出し先の修飾子・レシーバの由来・修飾する型（空のことがある）。呼び出し先を部分ごとに持つのは、外部メソッドのノード（[MODEL-1](c)）が辺からしか作れず、キーの文字列からはパッケージと型名の境目を復元できないから。
- **[MODEL-3] 未解決の呼び出し**: 呼び出し元のキー（分からなければ無し）・行・表示名・理由（`BINDING_FAILED` か `CALLER_UNRESOLVED`）。
- **[MODEL-4] 型の事実**: typeFqn・種別（`I` `A` `C`）・親型の並び・親クラスの連鎖・jar の型の親子の組（§7.2）。
- **[MODEL-5] 上書きの事実**: メソッドのキー → 上書きしている親の宣言のキーの並び（§7.6）。
- **[MODEL-6] 関数型の実装の事実**: ラムダ・メソッド参照が実装している抽象メソッドのキー（§7.7）。
- **[MODEL-7] ファイル単位の事実**: 相対パス・コンパイルエラーの有無と、そのファイルから得た [MODEL-1](a)(b)〜[MODEL-6] を**記録した順のまま**持つ。

## 6. 設定ファイル

- **[CFG-1] 形式**: UTF-8 のテキスト（先頭の BOM は読み飛ばす）を行単位で読む。前後の空白を除いた行が空、または `#` か `!` で始まれば無視する。それ以外の行は最初の `=` で `キー=値` に分け、どちらも前後の空白を除く。キーは `[A-Za-z][A-Za-z0-9._-]*`。値の中の `\` はただの文字（エスケープではない）。同じキーが複数あれば後ろが勝つ（後ろの値が空なら、[CFG-4] のとおり書かれていないのと同じになる）。`java.util.Properties` では読まない。理由: `Properties` は `\` と `:` を特別扱いするので、Windows のパスをそのまま書けない。
- **[CFG-2]** `=` の無い行・キーが形式に合わない行は、行番号を付けてエラーにする。読み飛ばさない（[P1]）。
- **[CFG-3]** リストの値は `,` で区切り、各要素の前後の空白を除き、空の要素は捨てる。
- **[CFG-4]** キーは次のとおり。値が空のキーは、書かれていないのと同じに扱う（既定値になる）。例外は 2 つで、必須の `project.root` と `output.encoding` は、空ならエラーにする。

  | キー | 既定 | 意味 |
  |---|---|---|
  | `project.root` | （必須） | 解析対象プロジェクトのフォルダ。相対パスは**設定ファイルのあるフォルダ**から解決する（その外を指してよい） |
  | `source.folders` | 自動 | ソースフォルダのリスト。project.root からの相対パスで、project.root の配下に限る。並び順が「ソースフォルダの番号」になる。空なら project.root の `src/main/java` があればそれ、無ければ `src` |
  | `library.folders` | 自動 | 依存 jar を置いたフォルダのリスト（project.root からの相対パスか絶対パス）。各フォルダの直下の `*.jar` をファイル名順にクラスパスへ入れる。空なら project.root の `lib` に jar があればそれ、無ければ jar なし |
  | `source.encoding` | `UTF-8` | ソースの文字コード（Java の charset 名） |
  | `entry.packages` | 空 | 起点にするメソッドのパターンのリスト（[PAT-1]）。空なら全体モード（§9.3） |
  | `exclude.packages` | 空 | 行にしない呼び出し先のパターンのリスト（[PAT-1]、[WALK-4]） |
  | `max.depth` | `50` | 起点からの深さの上限。0 以下なら 512 |
  | `max.rows` | `5000000` | 行数の上限。0 以下なら無制限（[WALK-7]） |
  | `expand.max.candidates` | `3` | 候補が複数の呼び出しで、候補ごとに先へ降りる候補数の上限（[WALK-3]）。0 以下でもそのまま比較に使う（候補が複数の呼び出しはすべて展開しない） |
  | `output.folder` | `.` | 出力先。相対パスは設定ファイルのあるフォルダから解決する。この下に実行ごとのフォルダを作る（[OUT-1]） |
  | `output.encoding` | `UTF-8-BOM` | CSV の文字コード。`UTF-8-BOM`（大文字小文字は区別しない）は BOM 付きの UTF-8。それ以外は Java の charset 名（`UTF-8`、`MS932` など） |

  エラーにするもの（[CFG-6]）: `project.root` が無い・フォルダでない／数値のキーの値が整数として読めない／文字コード名を Java が知らない／相対パスが `..` で起点（`source.folders`・`library.folders` は project.root、`output.folder` は設定ファイルのフォルダ）の外へ出る／`source.folders` の要素が絶対パスで project.root の配下でない／使えるソースフォルダが 1 つも残らない。エラーが複数あるとき、全部を出しても最初の 1 件で止めてもよい。
  エラーにしないもの: フォルダでない `source.folders` の要素（存在しない、またはファイル）と、存在しない `library.folders` の要素は、`[WARN] The folder in source.folders was not found: <絶対パス>`（`library.folders` なら `The folder in library.folders was not found: <絶対パス>`）を出し、その要素を飛ばして続ける。この WARN も `run.log` に残し、[LOG-2] の `Output folder:` の行と `Source folders:` の行の間に出す。`library.folders` の要素がファイルだったときの動作は決めない（jar を 0 件として続ければよい）。

- **[CFG-5]** 未知のキーは無視する。理由: 後続ステップのキーが書かれた設定ファイルもそのまま読めるようにする。
- **[CFG-6]** 設定のエラーは、標準エラーに `[ERROR] ` で始まる 1 行以上のメッセージ（どのキー・どの行かが分かるもの）を出し、出力フォルダを作らずに終了コード 1 で終わる。
- **[PAT-1] パターン**（`entry.packages`・`exclude.packages` の要素）は 4 つの形だけを受け付ける。照合するのはメソッドの「パッケージ・typeFqn・名前」。

  | 形 | 当たるメソッド |
  |---|---|
  | `pkg.*` | パッケージが `pkg` に等しい（サブパッケージは含まない。そのパッケージの入れ子の型・匿名クラスのメソッドは含む） |
  | `pkg.**` | パッケージが `pkg` に等しいか、`pkg.` で始まる |
  | `pkg.Type` | typeFqn が完全に一致する（入れ子の型は `pkg.Outer.Inner` と書く。その型の入れ子の型・匿名クラスは含まない） |
  | `pkg.Type#method` | typeFqn が完全に一致し、名前が一致する（オーバーロードはすべて。コンストラクタは `<init>`、static 初期化子は `<clinit>`） |

  上の形以外の位置に `*` があるパターンは設定エラーにする（ステップ 1 では未対応。黙って当たらないパターンにしない）。

## 7. 解析: ソースから事実を作る

### 7.1 JDT の使い方

- **[JDT-1]** 対象ファイルは、ソースフォルダを設定の順に、各フォルダの配下の `*.java` を再帰的に集め、フォルダごとに相対パス（`/` 区切り）の文字列順に並べたもの。`module-info.java` は対象にしない。
- **[JDT-2]** パーサは次のように作る。1 回の `createASTs` に渡すファイルは 100 件まで（[JDT-1] の順に区切る）とし、区切りごとに新しいパーサを作る。

  ```java
  Map<String, String> options = JavaCore.getOptions();
  JavaCore.setComplianceOptions(JavaCore.latestSupportedJavaVersion(), options);

  ASTParser parser = ASTParser.newParser(AST.getJLSLatest());
  parser.setKind(ASTParser.K_COMPILATION_UNIT);
  parser.setCompilerOptions(options);
  parser.setResolveBindings(true);
  parser.setBindingsRecovery(true);
  // 第 1 引数: 依存 jar の絶対パス、第 2 引数: ソースフォルダの絶対パス、第 3 引数: ソースフォルダごとの文字コード名、
  // 第 4 引数: 実行中の JVM のクラスライブラリを JDK として使う
  parser.setEnvironment(jarPaths, sourceFolderPaths, sourceFolderEncodings, true);
  parser.createASTs(filePaths, fileEncodings, new String[0], new FileASTRequestor() {
      @Override
      public void acceptAST(String sourceFilePath, CompilationUnit cu) { /* [JDT-3] */ }
  }, null);
  ```

  パーサの設定はこれだけにする。特に `setStatementsRecovery(true)` は呼ばない。帰結: 構文エラーを含むメソッド本体を JDT は空の本体として返すので、その本体の中の呼び出しは（エラーの前後を含めて）事実にならない。宣言と、同じファイルのほかのメソッドは通常どおり読める。そのファイルは [JDT-6] の WARN に出るので、欠けがあることは利用者に見える。
- **[JDT-3] 事実を集める時点**: `acceptAST` では AST を預かるだけにし、受け取った数がその回に渡したファイルの数に達した `acceptAST` の中で、預かった分の事実を [JDT-1] の順にまとめて集める（JDT が返す順は渡した順とは限らないので、「最後のファイルか」ではなく数で判定する）。理由: 途中で集めると、バインディングへの問い合わせが同じ回のまだ解決していないファイルの型に及んで JDT の内部状態を乱す。`createASTs` から戻った後では、ソースから読んだ型への問い合わせが働かない。
- **[JDT-4]** `createASTs` が例外（`RuntimeException`・`StackOverflowError`・`AssertionError`）で終わった、または渡したファイルを全部は返さずに戻ったときは、その回のファイルを 1 件ずつ別々の `createASTs` で解析し直す。1 件だけでも失敗するファイルは「解析に失敗したファイル」として WARN に相対パスを出し、そのファイルの事実なしで続ける（[P1]）。それ以外の `Error`（メモリ不足など）は捕まえない。
- **[JDT-5]** バインディング（`ITypeBinding`・`IMethodBinding`）を `createASTs` の外へ持ち出さない。事実は文字列にしてから渡す（[S1]）。
- **[JDT-6]** `cu.getProblems()` に `isError()` のものが 1 件でもあるファイルは「コンパイルエラーのあるファイル」として数える。解析は止めない（JDT は回復して AST を返す）。
- **[JDT-7]** バインディングが null になる箇所は必ずある（依存 jar の不足・エラーのあるソース）。null を理由に黙って読み飛ばさず、§7.8 の未解決にする。
- **[JDT-8]** 上書き・部分シグネチャの判定は JDT に任せる（`IMethodBinding.overrides`・`isSubsignature`）。名前や引数の文字列比較で自作しない。
- **[JDT-9]** 型の宣言は AST のノードが種類ごとに別である: `TypeDeclaration`（クラス・インターフェース）・`EnumDeclaration`・`RecordDeclaration`・`AnnotationTypeDeclaration`・`AnonymousClassDeclaration`。どれも §7.2〜§7.4 の「型」として同じに扱う。1 つでも素通りすると、その型のメンバーの呼び出しが落ち、その型が候補から抜ける。

### 7.2 型の事実

型の宣言ノード（[JDT-9]）ごとに、バインディングが取れれば次を記録する。

- **[TYPE-1] 種別**: インターフェース（アノテーション型を含む。`isInterface()`）なら `I`、そうでなく `abstract` なら `A`、それ以外は `C`。
- **[TYPE-2] 親型の並び**と **jar の型の親子の組**: 次の手続きで集める。名前はすべて消去した型の [NAME-1]（[NAME-5] を適用）。

  ```
  collect(type, viaJar, depth):          # 最初は collect(その型, なし, 0)。seen はその型ごとに 1 つ
    for parent in [type の親クラス] + type の直接のインターフェース（宣言順）:
      n = parent の名前
      if n が取れない or n == "java.lang.Object": continue
      if viaJar がある: 「viaJar > n」を jar の型の親子の組に足す
      if n が seen に既にある: continue
      seen に n を足す
      if viaJar が無い or parent がソースの型: 親型の並びに n を足す          # ソースの型: isFromSource()
      if parent がソースの型でない and 回復した型でない and depth < 32:      # 回復した型: isRecovered()
        collect(parent, n, depth + 1)
  ```

  つまり親型の並びには、直接の親型すべてと、jar の型を経由して届くソースの型が入る。ソースの型の先は辿らない（その型自身の事実が持つ）。理由: `class Foo extends LibBase` で jar の `LibBase` がソースのインターフェース `Handler` を実装しているとき、`Foo` を `Handler` の実装として数えるため。
- **[TYPE-3] 親クラスの連鎖**: 直接の親クラスから上へ、名前を順に並べる。ソースの型に当たったらそれを入れて止める。`java.lang.Object` は入れずに止める。名前が取れない親に当たっても止める。上限は 32 個。回復した型（`isRecovered()`）は特別扱いしない: `?.` 付きの名前（[NAME-5]）で入れ、その親クラスへ進む（ふつうは `java.lang.Object` なので、そこで終わる）。

### 7.3 メソッド宣言の事実

- **[DECL-1]** `MethodDeclaration` ごとに宣言を記録する: キー、宣言行（メソッド名の行）、本体の有無（`getBody() != null`）、修飾子（バインディングの `getModifiers()` から。インターフェースのメソッドの暗黙の修飾子も入る）。バインディングが取れない宣言（同じシグネチャを 2 度書いたときの 2 つめなど）は記録できないので、その中の呼び出しは呼び出し元が不明になる（§7.8）。アノテーション型の要素（`AnnotationTypeMemberDeclaration`。`String value();`）は宣言にしない。
- **[DECL-2] 暗黙のコンストラクタ**: 型に入った時点で、その型の本体にコンストラクタの宣言が 1 つも無く、型がインターフェース（アノテーション型を含む）でなければ合成する。型のバインディングの `getDeclaredMethods()` のうち `isConstructor()` のものをそれぞれ宣言にする（通常のクラスと enum は引数なし、record は成分を引数に取るもの、匿名クラスは選ばれた親のコンストラクタと同じ引数のもの）。1 つも取れなければ `<typeFqn>#<init>()` を作る。宣言行は型の宣言行、本体あり。理由: 合成しないと `new B()` の先が「ソースの無い外部メソッド」になり、フィールド初期化子の呼び出しの持ち主も無くなる。
- **[DECL-3] 型の宣言行**: 名前のある型は型名の行。匿名クラスは本体（`AnonymousClassDeclaration`）の開始行。
- **[DECL-4] `<clinit>`**: 型の本体を訪問していて、次のどれかに**初めて**当たった時点で、その型に 1 回だけ合成する: (1) static フィールドの宣言（`FieldDeclaration`。初期化子が無くても、初期化子が定数でも合成する。static かは [EDGE-2] と同じく、先頭の `VariableDeclarationFragment` の `resolveBinding()` の修飾子で見る。取れなければ宣言に書かれた修飾子で見る）、(2) static 初期化ブロック、(3) enum 定数。キーは `<typeFqn>#<clinit>()`、宣言行は型の宣言行、本体あり、`static`。どれも持たない型には作らない。呼び出しがあるかどうかでは決めない。
  例: `static int created;` だけを持つクラス、定数 `int K = 1;` を持つインターフェースにも `<clinit>` ができる（辺は無いので、全体モードでは行を出さない起点になる）。定数の無い enum にはできない。理由: static な初期化を持たない大多数の型にまで `<clinit>` を作るとノイズになるので、すべての型には作らない。作る条件は、初期化子の中身（呼び出しの有無）ではなく宣言の形だけで決める。ログのメソッド数と起点の数がこれで決まる（付録 D.4）。
- **[DECL-5]** 宣言には、ファイルの中で記録した順の通し番号を振る（同じ行の宣言の順序付けに使う。[ORDER-1]）。

### 7.4 呼び出し辺

- **[EDGE-1] 辺にする構文**は次のとおり。呼び出し先のバインディングが null なら §7.8 の未解決にする。

  | 構文（AST ノード） | 呼び出し先 | 行 | 補足 |
  |---|---|---|---|
  | `x.m()`・`m()`（`MethodInvocation`） | `resolveMethodBinding()` | メソッド名の**末尾**の位置の行 | 修飾する型（[EDGE-7]）とレシーバの由来（[EDGE-8]）を記録 |
  | `super.m()`・`X.super.m()`（`SuperMethodInvocation`） | `resolveMethodBinding()` | メソッド名の末尾の位置の行 | 修飾子に `super` を足す。レシーバの由来は THIS |
  | `new T(...)`（`ClassInstanceCreation`。匿名クラスの生成を含む） | `resolveConstructorBinding()` | ノードの開始行 | |
  | `this(...)`（`ConstructorInvocation`） | `resolveConstructorBinding()` | 開始行 | |
  | `super(...)`（`SuperConstructorInvocation`） | `resolveConstructorBinding()` | 開始行 | |
  | enum 定数（`EnumConstantDeclaration`） | `resolveConstructorBinding()` | 開始行 | 引数が無くてもコンストラクタ呼び出し。呼び出し元は `<clinit>`。本体を持つ定数（`A { ... }`）の呼び出し先は、その匿名クラスのコンストラクタ（`resolveConstructorBinding()` がそれを返すので、特別な処理は要らない） |
  | `expr::m`（`ExpressionMethodReference`） | `resolveMethodBinding()` | 開始行 | 参照を「囲むメソッドからの呼び出し」として記録する。§7.7 も記録 |
  | `Type::m`（`TypeMethodReference`） | `resolveMethodBinding()` | 開始行 | 同上。レシーバの由来は TYPE |
  | `super::m`（`SuperMethodReference`） | `resolveMethodBinding()` | 開始行 | 同上。修飾子に `super` を足す。レシーバの由来は THIS |
  | `Type::new`（`CreationReference`） | `resolveMethodBinding()` | 開始行 | 同上。配列の生成（`int[]::new`）でバインディングが null のときは、辺も未解決も記録しない（§7.7 の事実は記録する） |
  | ラムダ式（`LambdaExpression`） | ラムダのノード | 開始行 | 「生成の辺」（§7.5） |
  | 書かれていない `super()` | [EDGE-5] | [EDGE-5] | |

  「開始行」は `getStartPosition()` の位置の行。enum 定数は、前に Javadoc やアノテーションが付いていればその先頭の行になる。
  行の理由: JVM のスタックトレースと同じ行にする。複数行にまたがる連鎖 `a\n.b()\n.c()` の各呼び出しは、それぞれの名前の行になる。
  明示的に書いた `super(...)` は、親が `java.lang.Object` でも辺にする（[EDGE-5] の除外は、書かれていない `super()` だけのもの）。

- **[EDGE-2] 呼び出し元**は、囲んでいる宣言のスタックで決める。
  - メソッド・コンストラクタの宣言の中 → そのメソッド。
  - ラムダの本体の中 → そのラムダのノード（合成できたとき。§7.5）。
  - インスタンスフィールドの初期化子・インスタンス初期化ブロックの中 → その型の「`this(...)` で委譲していないコンストラクタ」**すべて**（明示的なコンストラクタが無ければ暗黙のコンストラクタ）。辺はそれぞれに 1 本ずつ記録する。理由: コンパイラは初期化子をそれらのコンストラクタすべてに複製する。
  - static フィールドの初期化子・static 初期化ブロック・enum 定数 → その型の `<clinit>`。フィールドが static かは変数のバインディングで見る（インターフェースのフィールドは書かなくても static）。
  - 匿名クラス・ローカルクラスのメソッドは、囲むメソッドの宣言の中に入れ子で現れる。内側の宣言を抜けたら、外側の呼び出し元に戻す。
  - 上のどれでも決まらない（囲むメソッドの宣言のバインディングが取れない、囲む型の名前が取れない、インスタンスの初期化子なのに対象のコンストラクタが 1 つも無い）→ 呼び出し元が不明（§7.8）。
  - コンストラクタが `this(...)` で委譲しているかは、本体の最上位の文を順に見て、最初に見つかった `ConstructorInvocation`／`SuperConstructorInvocation` で決める（先頭の文だけを見ない。Java 25 では明示的なコンストラクタ呼び出しの前に文を書ける）。
- **[EDGE-3] 順序**: 1 つの呼び出し元の辺は、**記録した順**で持つ。記録の順は AST を前順（親のノードを子より先）に訪問した順で、行番号では並べ替えない。帰結: `a.b().c()` は `c` の辺が `b` より先、`f(g())` は `f` が先、`new Tasks().runAll()` は `runAll` が先でコンストラクタが後。フィールド初期化子の辺とコンストラクタ本体の辺の前後は、メンバーを書いた順で決まる。
- **[EDGE-4]** 1 つの式が複数の呼び出し元に属するとき（[EDGE-2] の初期化子）、辺・未解決は呼び出し元ごとに 1 件ずつ記録する。
- **[EDGE-5] 書かれていない `super()`**（JLS 8.8.7）も辺にする。
  - 対象: 本体を持ち、明示的なコンストラクタ呼び出し（`this(...)`・`super(...)`）を含まないコンストラクタ（宣言を訪問した時点で記録。行はコンストラクタ名の行）と、暗黙のコンストラクタ（合成した時点で記録。行は型の宣言行）。
  - 親クラスが `java.lang.Object`・`java.lang.Enum`・`java.lang.Record` のときは記録しない。
  - 呼び出し先（匿名クラス以外）: 親クラスの引数なしのコンストラクタが `public` か `protected` ならそれだけ。そうでなければ、引数なしのコンストラクタ（あれば）と、可変長引数 1 つだけのコンストラクタすべて。
  - 呼び出し先（匿名クラスの暗黙のコンストラクタ）: 親クラスのコンストラクタのうち、引数の数が同じで、型引数を置き換えてから消去した引数の並びが自分の引数と一致するもの（ジェネリックなコンストラクタは数が同じなら含める）。1 つも当たらなければ、引数の数が同じものすべて。
  - 候補が複数ならすべてに辺を張る（[P2]。引数なしのものを先に、ほかは `getDeclaredMethods()` の順）。1 つも無ければ張らない。親クラスが取れないとき（`getSuperclass()` が null）・候補が無いとき（回復した型の親クラスは `getDeclaredMethods()` が空なので、ここに入る）・候補のキーを作れないときは、辺も未解決も記録しない。レシーバの由来は TYPE、修飾する型は空。
  - バインディングが取れないコンストラクタの宣言（[DECL-1]）については、書かれていない `super()` を記録しない。
  - 親クラスのコンストラクタは、親クラスのバインディングの `getDeclaredMethods()` から引く（ソースに書かれていない既定のコンストラクタも含まれる）。
- **[EDGE-6] 呼び出し先の修飾子**: 呼び出し先の `getMethodDeclaration()` の修飾子（[MODEL-1] の 7 語）。宣言しているクラスが `final` なら `finalclass` を足す。`super` 経由（[EDGE-1]）なら `super` を足す。
- **[EDGE-7] 修飾する型**（JLS 13.1 の qualifying type）: 仮想呼び出しの候補を数え始める型として記録する。
  - `式.m()`・`式::m` → 式の静的な型の消去（交差型なら最初の上限）。`Type::m` → その型。
  - 修飾の無い `m()` → 呼び出しを囲む型（匿名クラスを含む）を内側から順に見て、呼び出し先を宣言した型の部分型（同じ型を含む）である最初のもの。
  - `super.m()`・`super::m` → 囲むいちばん内側の型（匿名クラスを含む）の親クラス。`X.super.m()` → X がインターフェースなら X、クラスなら X の親クラス。
  - 次のときは空にする: 呼び出し先がコンストラクタ・`static`・`private`／呼び出し先を宣言した型が `java.lang.Object`／求めた型が配列・プリミティブ・null 型／求めた型が呼び出し先を宣言した型と同じ。
- **[EDGE-8] レシーバの由来**: 候補を絞れなかったときに「どこを調べればよいか」を注記に出すための分類。`MethodInvocation`・`ExpressionMethodReference` はレシーバの式から次の表で決める。それ以外は [EDGE-1] の補足のとおりで、書いていないもの（`new`・`this(...)`・`super(...)`・enum 定数・`Type::new`・生成の辺・書かれていない `super()`）は TYPE。

  | レシーバの式 | 由来 | 出力の文言（[NOTE-2]） |
  |---|---|---|
  | 無い（`m()`）、または修飾の無い `this` | THIS | `own class (this)` |
  | メソッド呼び出し（`MethodInvocation`） | RETURN | `return value (factory method etc.)` |
  | `new ...` | LOCAL | `local variable` |
  | フィールドアクセス（`FieldAccess`。`this.f`・`make().f`） | FIELD | `field` |
  | 名前（単純名・修飾名）で、型を指す | TYPE | `type name (unbound method reference)` |
  | 名前で、フィールドを指す | FIELD | `field` |
  | 名前で、引数を指す | PARAM | `parameter (passed in from outside the method)` |
  | 名前で、その他の変数を指す | LOCAL | `local variable` |
  | 上のどれでもない（括弧・キャスト・`Outer.this`・配列要素・`super.f`（`SuperFieldAccess`）・`super.m()` の戻り値（`SuperMethodInvocation`）・条件式・リテラル・バインディングの取れない名前など） | OTHER | `receiver unknown` |

  表は AST ノードの種類で引く。「フィールドを指しているか」「メソッドの戻り値か」という意味では引かない（`super.f.m()` は FIELD ではなく OTHER、`super.g().m()` は RETURN ではなく OTHER）。`a.f.m()` のように名前だけで書いたレシーバは修飾名（`QualifiedName`）なので「名前で、フィールドを指す」に当たる。

### 7.5 ラムダ

- **[LAM-1]** ラムダ式ごとに、本体を表す**ラムダのノード**を合成する。条件は、(1) 現在の呼び出し元が分かっている、(2) ラムダの型（`resolveTypeBinding()`）の関数型メソッド（`getFunctionalInterfaceMethod()`）からキーを作れる、(3) 名前に使う「囲むメソッド」（[LAM-3]）が決まる、のすべて。
- **[LAM-2]** 合成できたら: ラムダのノードを宣言として記録し（型は「囲むメソッド」（[LAM-3]）を宣言した型、引数は関数型メソッドの宣言（`getMethodDeclaration()`）から [NAME-3] の規則で作ったもの、宣言行はラムダの開始行、本体あり、`private`。宣言の通し番号（[DECL-5]）はラムダ式を訪問した時点、つまり本体の中の宣言より前に振る）、現在の呼び出し元それぞれからラムダのノードへ**生成の辺**を 1 本記録する（行はラムダの開始行、レシーバの由来は TYPE）。ラムダの本体の中の呼び出しは、ラムダのノードを呼び出し元にする。入れ子のラムダは、外側のラムダのノードから内側のラムダのノードへの生成の辺になる。理由: ラムダがどこで実行されるか追えなくても、生成の辺を辿れば本体の呼び出しが階層に出る。
- **[LAM-3] 囲むメソッド**: ラムダのノードの型と名前は、ラムダの「囲むメソッド」から決める。囲むメソッドは、ラムダから AST の親を順に辿って次のように決める。**型の境界で止まる**（外側のメソッドまでは辿らない）。

  ```
  enclosingOf(lambda):
    staticContext = false
    for n in lambda の親、その親、…:
      n が MethodDeclaration        → return そのメソッド（バインディングが取れなければ「決まらない」）
      n が Initializer              → staticContext = その初期化ブロックが static か
      n が EnumConstantDeclaration  → staticContext = true
      n が FieldDeclaration         → staticContext = そのフィールドが static か（バインディングで見る）
      n が型の宣言（[JDT-9]。匿名クラスを含む）
                                    → return その型の、staticContext なら <clinit>、そうでなければ <init>
                                      （型の名前が取れなければ「決まらない」）
    return 決まらない
  ```

  - ラムダのノードの型（typeFqn・パッケージ）は、囲むメソッドを宣言した型。
  - 名前は `lambda$<囲むメソッドの名前>$<番号>`。`<init>` は `new`、`<clinit>` は `static` と書く。番号は型ごとに 0 から、ラムダの本体を読み終えた順（入れ子は内側が先）に振る。この名前そのものは出力に現れない（キーの一意性のためだけにある）。
  - スタックトレース形式（[NAME-6]）では、型にラムダのノードの型、メソッド名に囲むメソッドの実名（`<init>`・`<clinit>` を含む）を使う。
  - 例: メソッド `render()` の中の匿名クラス `new Object() { final Runnable r = () -> log(); }` のラムダは、囲むメソッドが匿名クラス `Panel$1` の `<init>`（`render` ではない）。ノードは `shop.view.Panel$1#lambda$new$0()`、スタックトレース形式は `at shop.view.Panel$1.<init>(…)`。同じ匿名クラスのメソッドの中に書いたラムダなら、囲むメソッドはそのメソッド。ローカルクラスのフィールド初期化子も同じ規則で、そのローカルクラスの `<init>` になる。
- **[LAM-4]** 合成できないラムダは、ノードを作らず、ラムダ式そのものについては生成の辺も未解決も記録せず、本体の中の呼び出しを外側の呼び出し元のものとして記録する（[P1]。外側の呼び出し元が不明なら、本体の呼び出しはそれぞれ [UNR-2] になる）。

### 7.6 上書きの事実

- **[OVR-1]** ソースのメソッド M（コンストラクタ・`static`・`private` を除く）ごとに、M を宣言した型の推移的な親型（型引数を具体化したまま、親クラス・インターフェースを幅優先で）それぞれが宣言するメソッド S のうち、名前と引数の数が同じで `M.overrides(S)` が真のものを調べる。**S のシグネチャ（[NAME-4]）が M と違うときだけ**、「M は S のキーを上書きする」と記録する。シグネチャが同じ上書きは、キーの照合で引けるので記録しない。
  例: `class UserRepo implements Repo<User>` の `save(User)` は `shop.repo.Repo#save(java.lang.Object)` を上書きする（キーの引数が `shop.repo.User` と `java.lang.Object` で食い違う）。理由: これが無いと、型引数を具体化した実装が候補から抜け、「実装なし」や別の実装 1 件に誤って確定する（[P2]）。

### 7.7 関数型の実装の事実

- **[FN-1]** ラムダ式と 4 種類のメソッド参照（[EDGE-1]）ごとに、その式の型の関数型メソッド（SAM）が取れれば、次のキーを「関数型の実装がある」として記録する。合成できなかったラムダ（[LAM-4]）でも記録する。
  - SAM のキー。
  - その関数型インターフェース（交差型なら各上限）と推移的な親インターフェースが宣言する、`static` でも `private` でもなく、SAM と名前・引数の数が同じメソッドのうち、`sam.isSubsignature(それ)` か `それ.isSubsignature(sam)` が真のもののキー。

  理由: インターフェース型の変数への呼び出しは、ソース上の実装クラスが 1 つしか無くても、実際にはラムダが入っているかもしれない。その呼び出しを「確定」と書かないために使う（[ROW-3]）。

### 7.8 未解決の呼び出し

- **[UNR-1]** [EDGE-1] の構文で呼び出し先のバインディングが null、またはキーを作れないとき、辺の代わりに未解決の呼び出しを記録する（理由は `BINDING_FAILED`）。表示名は、メソッド呼び出し・メソッド参照ならメソッド名、コンストラクタに関するものは `<init>`。呼び出し元が複数なら呼び出し元ごとに 1 件。
- **[UNR-2]** 呼び出し元が不明（[EDGE-2]）な位置の [EDGE-1] の構文は、呼び出し先が解決できてもできなくても、未解決の呼び出しを呼び出し元なしで 1 件記録する（理由は `CALLER_UNRESOLVED`。`BINDING_FAILED` より優先する）。ラムダ式（生成の辺）と書かれていない `super()` は対象にしない。
- **[UNR-3]** 未解決の呼び出しはグラフの辺にしない（入次数・出次数に数えない）。出力では §9.6 の行になる。

## 8. グラフと選択: 事実から「動く本体」を決める

### 8.1 グラフ

- **[GRAPH-1]** 全ファイルの事実（[JDT-1] の順）からメソッド表（[MODEL-1]）を作る。同じキーの宣言が複数あれば、最初のものを採る。
- **[GRAPH-2]** 辺は呼び出し元ごとに、記録した順のまま持つ（[EDGE-3]）。
- **[GRAPH-3] 型階層**: 型の事実から次の表を作る。リストは 3 つとも文字列の昇順（`String.compareTo`）に並べ、重複を除く（`directSupertypes` も昇順にする。`implements` に書いた順は使わない）。
  - `directSubtypes[親]`: 型 T の親型の並びの各要素について T を足す。jar の型の親子の組 `子>親` について `子` を足す。
  - `directSupertypes[T]`: ソースの型 T の親型の並び。
  - `jarSupertypes[子]`: jar の型の親子の組の `親`。
  - 「ソースの型」とは、型の事実がある型のこと。
- **[GRAPH-4] 型階層への問い合わせ**（順序も仕様）:

  ```
  transitiveSubtypes(T):                       # T の推移的な部分型のうちソースの型。順序は候補の順になる
    out = []; seen = {}; stack = [T]
    while stack が空でない:
      cur = stack から取り出す（後入れ先出し）
      for sub in directSubtypes[cur]（昇順）:
        if sub が seen に無い:
          seen に足す
          if sub がソースの型: out に足す
          stack に積む
    return out

  classChain(T):                               # T、親クラス、その親…（java.lang.Object は含まない）
    T から始め、型の事実の「親クラスの連鎖」を繋いでいく（連鎖の最後がソースの型なら、その型の連鎖に続ける）

  superinterfaces(T):                          # classChain 以外の親型。近い順
    seen = classChain(T) の集合; queue = []
    for c in classChain(T): for s in directSupertypes[c]: seen に無ければ足して queue の末尾へ
    queue の先頭から順に取り出して結果に足し、その directSupertypes を同じ規則で queue の末尾へ

  isSubtypeOf(T, A):                           # T == A、または directSupertypes と jarSupertypes を辿って A に届く

  mostSpecific(types):                         # 並びの中に自分の真の部分型があるものを除く（全部消えるなら除かない）
  ```

  例: `Notifier` の直接の部分型が `Channel`・`Mail`・`Push`・`Sms`、`Sms` の部分型が `Alert` のとき、`transitiveSubtypes(Notifier)` は `[Channel, Mail, Push, Sms, Alert]`（全体を名前順に並べ直さない）。

### 8.2 束縛の分類

- **[SEL-1]** 辺ごとに、呼び出し先の名前と [EDGE-6] の修飾子から、次の表を**上から順に**当てて分類する。

  | 条件 | ラベル | 呼び出し先 |
  |---|---|---|
  | 名前が `<init>` | `STATIC_BOUND:CTOR` | 宣言のまま 1 件 |
  | 修飾子に `super` | `STATIC_BOUND:SUPER` | [SEL-2] の 1 件 |
  | `private` | `STATIC_BOUND:PRIVATE` | 宣言のまま 1 件 |
  | `static` | `STATIC_BOUND:STATIC` | 宣言のまま 1 件 |
  | `final` | `NOT_OVERRIDABLE:FINAL_METHOD` | 宣言のまま 1 件 |
  | `finalclass` | `NOT_OVERRIDABLE:FINAL_CLASS` | 宣言のまま 1 件 |
  | 上のどれでもない（仮想呼び出し） | [SEL-5] | [SEL-5] |

  生成の辺（呼び出し先がラムダのノード）は `private` なので `STATIC_BOUND:PRIVATE` の 1 件になる。理由（分類の軸）: 宣言した型が具象クラスであることは根拠にならない（`Base b = new Derived(); b.m()` で動くのは `Derived.m`）。正しい軸は、仮想呼び出しかどうかと、上書きできるかどうか。
- **[SEL-2]** `super` 経由の呼び出し先は、`implementationOf(修飾する型（空なら呼び出し先を宣言した型）, 呼び出し先)`（[SEL-3]）。見つからなければ宣言のまま。

### 8.3 実装の探索

- **[SEL-3]** `implementationOf(T, callee)` は、「型 T のインスタンスに対して callee を呼んだときに動く本体」を JVM と同じ順（JVMS 5.4.6）で探す。callee のキーを K、シグネチャを S とする。

  ```
  implementationOf(T, callee):
    # 1. 親クラスの連鎖。クラスのメソッドは、インターフェースの default より常に先
    for (i, C) in classChain(T) を先頭から:
      d = declIn(C, callee)
      if d があり、d.hasBody で、(i == 0 or d が private でない): return d
    # 2. 親インターフェース。最も特定的な宣言のうち本体を持つもの
    found = []
    for I in superinterfaces(T):
      d = declIn(I, callee)
      if d があり、private でも static でもない: found に (I, d) を足す
    if found が空: return なし
    specific = mostSpecific(found の I の並び)
    fallback = なし
    for (I, d) in found（順に）:
      if I が specific に無い or d.hasBody でない: continue
      if d.hasSource: return d
      if fallback が無い: fallback = d
    return fallback

  declIn(C, callee):
    # (a) 上書きの事実: callee のキー K を上書きすると記録されたメソッドのうち、C が宣言し、本体を持つもの
    # (b) 無ければ、キーが「C#S」のメソッド（メソッド表にあれば。外部メソッドでもよい）
  ```

  理由: 親型を区別せずに幅優先で混ぜて辿ると、親インターフェースの default や jar のメソッドがクラスのメソッドより先に当たり、実際に動く実装が呼び出しの先から消える。各段で (a) を (b) より先に見るのは、キーの照合だけだと、型引数を具体化して上書きした実装を飛ばして親の実装に当たってしまうから。

### 8.4 仮想呼び出しの候補

- **[SEL-4] 使える修飾する型**: 辺の修飾する型 Q（[EDGE-7]）が、ソースの型であり、かつ `isSubtypeOf(Q, 呼び出し先を宣言した型)` のときだけ使う。それ以外（空・jar の型・部分型でない）は使わない。
- **[SEL-5]** 仮想呼び出しの候補は次の並びで作る（重複は先に出たほうを残す）。**並べ替えない**。

  ```
  使える修飾する型 Q があるとき:
    候補 = [implementationOf(Q, callee)] + [implementationOf(sub, callee) for sub in transitiveSubtypes(Q)]
  無いとき（D = callee を宣言した型）:
    候補 = [callee（callee.hasBody のときだけ）] + [implementationOf(sub, callee) for sub in transitiveSubtypes(D)]
  （どちらも「なし」は除く）

  候補が 0 件: 呼び出し先 = [callee]、ラベル NO_IMPL
  候補が 1 件: 呼び出し先 = その 1 件。それが callee 自身ならラベル NO_OVERRIDE、違えば SINGLE_IMPL
  候補が 2 件以上: 呼び出し先 = 候補すべて、ラベル CHA
  ```

  帰結と理由:
  - 候補の数は「部分型の数」ではなく「実際に動く本体の数」。部分型が多くても、上書きが 1 つなら 1 件。
  - 外部メソッドは hasBody が真（[MODEL-1]）なので、jar のインターフェースのメソッド（`java.lang.Runnable#run()` など）への呼び出しは、宣言そのものが候補に入る。「jar の中にも実装がありうる」ことを候補に残すため（[P2]）。
  - 修飾する型で絞るのは、受け手の実行時の型がその部分型に限られるから（`DbDao db; db.find()` で `MemDao` の実装は動かない）。
  - `java.lang.Object` は親型として記録しない（[TYPE-2]）ので、`Object` 型のレシーバへの `toString()` が全クラスの上書きに広がることはない。
  - `superinterfaces` は jar の型の先を辿らない（[GRAPH-4]）。そのため、jar のクラスを継承したソースのクラスの中から、その jar のクラスが実装する jar のインターフェースの default メソッドを修飾なしで呼ぶと（`class MyList extends AbstractList<String>` の中の `stream()`）、候補が 0 件になり、`UNEXPANDED:NO_IMPL` と `[EXTERNAL]` の付いた行になる。行は出るので欠けではない。ステップ 1 ではこのままにする。
- **[SEL-6]** 選択の結果は経路に依らず、同じ辺には常に同じ結果を返す。メモ化してよい。
- **[SEL-7]** `hasFunctionalImpl(m)`: m のキーが、関数型の実装の事実（[FN-1]）のキーの集合に入っているか。

### 8.5 選択の入口と、そこから導く値

- **[SEL-8]** 外から使う入口は `resolve(辺) → (呼び出し先の並び, ラベル)` の 1 つにする（[S2]）。
- **[SEL-9] 入次数**（inDegree）: すべての辺について、`resolve` の呼び出し先それぞれに 1 を足した数。自分自身への呼び出しも、後述の展開の上限で降りなかった候補も、ラムダのノード・匿名クラスのメソッド・コンストラクタからの辺も数える。
- **[SEL-10] 出次数**（outDegree）: そのメソッドを呼び出し元とする辺の数（候補が複数の辺も 1。生成の辺・外部や除外対象への辺も数える）。
- **[SEL-11] 到達可能**（reachable）: 起点（§9.3）の集合から、すべての辺の `resolve` の呼び出し先を辿って届くメソッド（起点自身を含む）。深さ・行数・展開の上限や除外は見ない。

## 9. 出力

### 9.1 出力フォルダとファイル

- **[OUT-1]** 出力先は `<output.folder>/<yyyyMMdd-HHmmss>_<プロジェクト名>/`。日時は解析を始めたローカル時刻、プロジェクト名は project.root の最後のパス要素（取れなければ `project`）。同じ名前のフォルダが既にあれば `_2`、`_3`…を付ける。
- **[OUT-2]** そこに `call-hierarchy.csv`・`methods.csv`・`run.log` と、使った設定ファイルの複製（元のファイル名のまま）を書く。
- **[CSV-1]** CSV は `output.encoding` の文字コードで書く。`UTF-8-BOM` ならファイルの先頭に BOM（`EF BB BF`）を書く。その文字コードで表せない文字は置換して続ける（例外で止めない）。
- **[CSV-2]** 区切りは `,`。行末は実行環境の改行で、最後の行の後ろにも付ける。セルの値に `,`・タブ・`"`・改行（LF・CR）のどれかが含まれるときだけ、`"` で囲み、中の `"` を `""` にする。null は空文字列。
- **[CSV-3]** CSV のセルの語彙（ラベル・注記）は英語で固定する（[P6]）。

### 9.2 並び順

- **[ORDER-1] 宣言の順**（同じファイルの宣言どうし）: 宣言行 → ファイルの中の宣言の通し番号（[DECL-5]）→ キーの文字列順。
- **[ORDER-2] 起点の順**: ソースフォルダの番号 → typeFqn の文字列順 → [ORDER-1]。
- **[ORDER-3] `methods.csv` の行の順**: ソースフォルダの番号 → ファイルの相対パスの文字列順 → [ORDER-1]。
- 文字列順はすべて `String.compareTo`（ロケールに依らない）。

### 9.3 起点

- **[ROOT-1] 全体モード**（`entry.packages` が空）: ソースに宣言があり（hasSource）、本体を持ち（hasBody）、入次数が 0 のメソッドすべて。コンストラクタ・暗黙のコンストラクタ・`<clinit>`・匿名クラスのメソッドも対象になる。入次数は [SEL-9] の値なので、自分自身や互いにだけ呼び合っているメソッド群は、ほかの誰からも呼ばれていなくても起点にならない（`call-hierarchy.csv` には出ず、`methods.csv` の `reachable` が 0 になることで分かる）。
- **[ROOT-2] エントリモード**: ソースに宣言があり、ラムダのノードでなく、`entry.packages` のどれかのパターンに当たるメソッドすべて（本体の有無・入次数は問わない。型のパターンならその型のコンストラクタも入る）。
- **[ROOT-3]** 起点が `exclude.packages` に当たっても起点にする（除外は呼び出し先にだけ効く）。

### 9.4 走査

- **[WALK-1]** 起点を [ORDER-2] の順に 1 つずつ、次の手続きで深さ優先に辿り、行を出すたびにすぐ書く（[P5]）。`maxDepth` は `max.depth`（0 以下なら 512）。

  ```
  状態: path[]（深さごとの枠）、hidden（経路から見えなくなった祖先のスタック）、rows（書いた行数）、
        silent（行を書かずに続けて通ったノードの数）、nesting（素通しの入れ子の深さ）
  枠 = { real: その段の本物のメソッド, shown: 表示に使うメソッド, line: 呼び出しの行, resolvedBy, note }

  walk(roots):
    for root in roots:
      path[0] = 枠(real = root, shown = root)
      descend(0)
      if rowLimitReached(): break

  descend(d):
    if d >= maxDepth: return
    for e in path[d].real を呼び出し元とする辺（記録した順）:
      if rowLimitReached(): return
      (targets, label) = resolve(e)
      n = targets の数
      multi  = n > 1
      within = n <= expand.max.candidates
      expand = (not multi) or within
      written = within なら n、そうでなければ min(n, 20)
      if multi and not within: 「展開しなかった呼び出し」として (e, e の宣言上の呼び出し先, n) を覚える     # [LOG-4]
      for t in targets の先頭から written 件:
        if rowLimitReached(): return
        # (1) ラムダの本体は段にせず、今の段の直下に畳む
        if expand and (not multi) and t がラムダのノード and not onPath(t, d):
          passThrough(d, real = t, shown = path[d].shown)
          continue
        # (2) 除外対象は行にせず、その先だけ辿る
        if t が exclude.packages に当たる:
          t に「除外された」印を付ける                                                         # [MCSV-3]
          if not onPath(t, d): passThrough(d, real = t, shown = t)
          continue
        # (3) 通常の呼び出し先
        cycle = onPath(t, d)
        path[d+1] = 枠(real = t, shown = t, line = e の行, resolvedBy = [ROW-3], note = [NOTE-1])
        if t がコンストラクタでない: 行を書く（[ROW-1]）; t に「階層に出た」印を付ける; rows += 1; silent = 0
        else: silent += 1
        if expand and not cycle: descend(d + 1)

  passThrough(d, real, shown):                # 深さを増やさずに、path[d] を差し替えて降りる
    if d + nesting >= 512: 一度だけ WARN を出して return
    silent += 1
    saved = path[d]
    path[d] = 枠(real, shown, line = saved.line, resolvedBy = saved.resolvedBy, note = saved.note)
    hidden に saved.real を積む; nesting += 1
    descend(d)
    nesting -= 1; hidden から降ろす; path[d] = saved

  onPath(m, d): m が path[0..d] のどれかの real である、または hidden に入っている

  rowLimitReached(): max.rows > 0 and (rows >= max.rows or silent >= max.rows)     # 初めて真になったとき一度だけ WARN（[LOG-5]）
  ```

- **[WALK-2] 循環**は「現在の経路に同じメソッドが既にあるか」だけで判定する。全体で 1 つの訪問済み集合は持たない。理由: 別の経路から同じメソッドに届く呼び出し（ダイヤモンド形）を潰さず、経路ごとに独立して出す。循環した呼び出しは行にはする（注記付き）が、その先へは降りない。
- **[WALK-3] 候補の展開**: 候補が複数の呼び出しは候補を 1 件ずつ行にする。候補の数が `expand.max.candidates` 以下なら候補ごとにその先へも降り、超えたら先頭 20 件までを行にするだけで降りない。理由: 降りると行数が「候補数の深さ乗」で増える。
- **[WALK-4] 除外対象の素通し**: `exclude.packages` に当たる呼び出し先は行にしないが、その中の呼び出しは辿る。そのとき、素通しした段の表示は除外されたメソッドに置き換わる（深さ 1 以上の段。期待値の `Main.main,Audit.write,Main.onAudit`）。起点の段（深さ 0）を素通ししても、行の先頭の起点のセルは起点のまま（[ROW-2]）。理由: 除外したライブラリやログ出力の向こうにある自分のコードへの呼び戻しを落とさない。
- **[WALK-5] コンストラクタ**は行にしないが、経路には積む。コンストラクタの中の呼び出しの行には、コンストラクタが `call-hierarchy` の列に現れる（期待値の `Main.main,Main.Main,Settings.label`）。理由: 知りたいのは「`new` したこと」より「その先で何を呼ぶか」。
- **[WALK-6] ラムダの畳み込み**: 生成の辺の先（ラムダのノード）は行にも段にもせず、本体の呼び出しを、ラムダを書いたメソッドの直下に出す。その行の caller の列は「ラムダを囲むメソッドの名前 + ラムダの中の行」になる（[NAME-6]）。入れ子のラムダも同じ規則で再帰的に畳まれる。
- **[WALK-7] 行数の上限**: `rows`（書いた行数）か `silent`（行を書かずに続けて通ったコンストラクタ・素通し・畳み込みの数。行を書くたびに 0 に戻す）が `max.rows` に達したら、残りの起点を含めて走査全体を止める。理由（silent）: 行を出さない部分木を延々と辿り続けて終わらなくなるのを防ぐ。
- **[WALK-8]** 深さの上限に達したコンストラクタの段の先は、注記を付ける行が無いまま切れる（参照実装と同じ。期待値のエントリモードで確認できる）。

### 9.5 `call-hierarchy.csv` の行

- **[ROW-1]** ヘッダは `caller,callee,resolved-by,depth,call-hierarchy`。深さ k（1 以上）の枠の行は次のセルを順に並べる。

  | セル | 内容 |
  |---|---|
  | caller | `path[k-1].real` と `path[k].line` から作るスタックトレース形式（[NAME-6]）。表示用の shown ではなく本物のメソッドから作る |
  | callee | `path[k].shown` の短いラベル |
  | resolved-by | [ROW-3] |
  | depth | k |
  | call-hierarchy | 起点の短いラベル、続けて `path[1..k].shown` の短いラベルを 1 つずつ別のセルに、最後に注記（あるときだけ） |

- **[ROW-2]** `call-hierarchy` は可変長で、必ず最後の列群にする。その先頭のセルは常に起点（`walk` の `root`）のラベルで、`path[0]` が素通しで差し替わっていても変えない。depth は `call-hierarchy` のセル数から起点と注記を除いた数に等しい。
- **[ROW-3] resolved-by** は次の順に決める（上から最初に当たるもの）。

  | 条件 | 値 |
  |---|---|
  | 呼び出し先が複数で、数が `expand.max.candidates` 以下 | `CANDIDATE:<ラベル>`（ステップ 1 では `CANDIDATE:CHA`） |
  | 呼び出し先が複数で、数がそれを超える | `UNEXPANDED:<ラベル>`（`UNEXPANDED:CHA`） |
  | 辺の宣言上の呼び出し先が `hasFunctionalImpl` | `UNEXPANDED:LAMBDA`（先へは降りる） |
  | ラベルが `NO_IMPL` | `UNEXPANDED:NO_IMPL` |
  | それ以外 | `RESOLVED:<ラベル>` |

  ステップ 1 で現れる値の全体: `RESOLVED:STATIC_BOUND:SUPER`・`RESOLVED:STATIC_BOUND:PRIVATE`・`RESOLVED:STATIC_BOUND:STATIC`・`RESOLVED:NOT_OVERRIDABLE:FINAL_METHOD`・`RESOLVED:NOT_OVERRIDABLE:FINAL_CLASS`・`RESOLVED:NO_OVERRIDE`・`RESOLVED:SINGLE_IMPL`・`CANDIDATE:CHA`・`UNEXPANDED:CHA`・`UNEXPANDED:LAMBDA`・`UNEXPANDED:NO_IMPL`・`UNRESOLVED:BINDING_FAILED`・`UNRESOLVED:CALLER_UNRESOLVED`。
- **[NOTE-1] 注記**は 2 つの部分からなり、両方あれば ` / `（前後に空白 1 つ）で繋ぐ。どちらも無ければ注記のセルを書かない。

  前半（上から最初に当たる 1 つ）:

  | 条件 | 文言 |
  |---|---|
  | 循環（`cycle`） | `[UNEXPANDED:CYCLE] returns to a method already on this path` |
  | 呼び出し先にソースが無い（hasSource が偽） | `[EXTERNAL] no source to follow` |
  | 行の深さが `maxDepth` に等しい | `[UNEXPANDED:DEPTH] depth limit (<maxDepth>) reached` |

  後半（[ROW-3] と同じ順で、上から最初に当たる 1 つ）:

  | 条件 | 文言 |
  |---|---|
  | 呼び出し先が複数 | [NOTE-2] |
  | 辺の宣言上の呼び出し先が `hasFunctionalImpl` | `[UNEXPANDED:LAMBDA] implemented by a lambda/method reference (which one runs is undetermined)` |
  | ラベルが `NO_IMPL` | `[UNEXPANDED:NO_IMPL] no implementation with a body in the source` |

- **[NOTE-2]** 候補が複数のときの後半は、n を候補の数、written を [WALK-1] の値、k を先頭 written 件のうち `exclude.packages` に当たる数として、次を繋いだもの。
  - `[CANDIDATE:CHA] `（n が `expand.max.candidates` 以下）または `[UNEXPANDED:CHA] `
  - `<n> candidates: <レシーバの由来の文言（[EDGE-8]）>`
  - n > written のとき ` (only the first <written> are written as rows)`
  - k > 0 のとき ` (<k> excluded by exclude.packages and not written as rows)`

  例: `[CANDIDATE:CHA] 2 candidates: parameter (passed in from outside the method) (1 excluded by exclude.packages and not written as rows)`。理由: 候補の数と行の数が合わないとき、消えたのか元から無いのかを読み手が区別できるようにする。

### 9.6 型解決に失敗した呼び出しの行

- **[UROW-1]** 走査の行をすべて書いた後に、未解決の呼び出し（§7.8）を 1 件 1 行で `call-hierarchy.csv` に追記する。起点のモードや上限に関わらず、プロジェクト全体の分を書く（行数の上限に達していても書く）。
- **[UROW-2]** 並びは、ソースフォルダの番号 → ファイルの相対パスの文字列順 → ファイルの中で記録した順。
- **[UROW-3]** 行の形は `<caller>,<表示名>,UNRESOLVED:<理由>,1,(unresolved),<表示名>,<説明>`。
  - caller: 呼び出し元が分かればそのスタックトレース形式（ラムダの中なら [NAME-6] の規則）。不明なら `<ファイルの相対パス>:<行>`。
  - 説明: `BINDING_FAILED` は `type resolution failed (missing classpath / dynamic call / etc.)`、`CALLER_UNRESOLVED` は `caller unresolved (type resolution of the enclosing method or type failed)`。

### 9.7 `methods.csv`

- **[MCSV-1]** ヘッダは `method,declaringType,typeKind,file,line,hasBody,inDegree,outDegree,role,reachable,unresolvedCalls,unresolvedCause,inHierarchy,absentCause`。
- **[MCSV-2]** 行にするのは、ソースに宣言のあるメソッド（[MODEL-1] の (a)(b)）のうち、コンストラクタ・`<clinit>`・ラムダのノード・匿名クラスのメソッドを**除いた**もの。ローカルクラス・入れ子の型のメソッドは行にする。並びは [ORDER-3]。理由: 「ほかから呼び出せる、名前のある定義」の一覧にする。除いたものも `call-hierarchy.csv` には出る。
- **[MCSV-3]** 列は次のとおり。真偽は `1`／`0`。

  | 列 | 内容 |
  |---|---|
  | `method` | `<短いラベル>(<引数の短い名前を , で繋いだもの>)`。引数の短い名前は、キーの引数型の最後の `.` より後ろ（配列の `[]` は残す）。例: `Main.main(String[])`、`Repo.save(Object,int)`。メソッド表の全体（外部メソッド・コンストラクタ・合成した宣言を含む。`methods.csv` に載るものだけではない）の中に `<typeFqn>.<表示メソッド名>(<引数の短い名前>)` が同じになる別のメソッドがあるときは、それらだけ引数をキーのままの完全な型名で書く |
  | `declaringType` | typeFqn |
  | `typeKind` | その型の種別（[TYPE-1]） |
  | `file` | 宣言のあるファイル（project.root からの相対パス。`/` 区切り） |
  | `line` | 宣言行 |
  | `hasBody` | 本体の有無 |
  | `inDegree` | [SEL-9] |
  | `outDegree` | [SEL-10] |
  | `role` | 入次数も出次数も 0 なら `ISOLATED`、入次数だけ 0 なら `ENTRY_CANDIDATE`、出次数だけ 0 なら `LEAF`、それ以外は `NORMAL` |
  | `reachable` | [SEL-11] |
  | `unresolvedCalls` | そのメソッドを呼び出し元とする辺のうち、[MCSV-4] の条件に当たる数 |
  | `unresolvedCause` | [MCSV-4] の理由を、辺の順に、重複を除いて `;` で繋いだもの |
  | `inHierarchy` | 走査で、呼び出し先として 1 行でも書かれたか（[WALK-1] の「階層に出た」印。起点であるだけでは 0） |
  | `absentCause` | `inHierarchy` が 0 のときだけ。走査で「除外された」印が付いていれば `[EXCLUDED] excluded by exclude.packages`、そうでなければ `[NOT_REACHED] no caller row was emitted`。`inHierarchy` が 1 なら空 |

- **[MCSV-4] 絞れなかった呼び出し**: 辺 e が、(1) 呼び出し先が複数、(2) ラベルが `NO_IMPL`、(3) 宣言上の呼び出し先が `hasFunctionalImpl`、のどれかに当たれば 1 件と数える。理由の文言は次の順に決める。
  - (3) に当たり (1) に当たらない → `[UNEXPANDED:LAMBDA] implemented by a lambda/method reference`
  - そうでなく (2) に当たる → `[UNEXPANDED:NO_IMPL] no implementation with a body in the source`
  - そうでなければ（(1) に当たる）→ `[CANDIDATE:CHA] <レシーバの由来の文言>`（候補の数が `expand.max.candidates` 以下）または `[UNEXPANDED:CHA] <レシーバの由来の文言>`

  判定は `call-hierarchy.csv` と同じ `resolve` を使う。理由: 同じ「絞れなかった」を一覧と階層で別の名前にすると、片方で見つけた呼び出しをもう片方で追えなくなる。

### 9.8 ログ・終了コード

- **[LOG-1]** ログは同じ行を標準出力と `run.log`（UTF-8）の両方に書く。警告の行は `[WARN] ` で始める。行頭に経過時間などの接頭辞を付けてよい。
- **[LOG-2]** 次の行を、この文言で、この順に出す（`<...>` は値）。[CFG-4] の WARN は `Output folder:` と `Source folders:` の間、[LOG-3] の WARN は `Java files:` と `Collected:` の間、[LOG-4]・[LOG-5] の WARN は `Entry points:` と `methods=` の間に入る。`Output folder:` は実行ごとのフォルダ（[OUT-1]）。`Source folders:` の並びの書式は問わない。

  ```
  Config: <設定ファイルの絶対パス>
  Project root: <絶対パス>
  Output folder: <絶対パス>
  Source folders: <絶対パスの並び>
  Dependency jars: <数>
  Java files: <数>
  Collected: <型の数> types / <メソッドの数> methods / <辺の数> edges
  Entry points: <起点の数>
  methods=<n> entryCandidates=<n> isolated=<n> leaves=<n> unreached=<n> notInHierarchyCsv=<n> withUnresolvedCalls=<n> (<n> constructors and <n> lambda / static initializer / anonymous class methods are not written)
  Method list: <methods.csv の絶対パス>
  Call hierarchy: <call-hierarchy.csv の絶対パス> (<行数> rows)
  Done (<ミリ秒> ms)
  ```

  型の数はソースの型の数、メソッドの数はメソッド表の大きさ（外部メソッド・合成した宣言を含む）、辺の数は全ファイルの辺の合計（未解決は含まない）。`methods=` の行は `methods.csv` の集計（行数、`role` ごとの数、`reachable` が 0 の数、`inHierarchy` が 0 の数、`unresolvedCalls` が 1 以上の数、[MCSV-2] で除いたコンストラクタの数とそれ以外の数）。`Call hierarchy:` の行数は、走査の行と §9.6 の行の合計（ヘッダを除く）。
- **[LOG-3]** 解析の後に、該当があれば次の WARN を出す。

  ```
  [WARN] * <n> file(s) have compile errors (the analysis ran on sources that do not build).
  [WARN]    - <ファイルの相対パス>            （ファイルごとに 1 行。[JDT-1] の順）
  [WARN] * <n> file(s) could not be analyzed.
  [WARN]    - <ファイルの相対パス>
  [WARN] * <n> call(s) could not have their types resolved.
  ```

  3 つめの n は未解決の呼び出しの数。
- **[LOG-4]** 走査の後に、展開しなかった呼び出し（[WALK-1]）があれば、呼び出し箇所（辺）の数 s、宣言上の呼び出し先の種類の数 m、`expand.max.candidates` の値 k で次を出す。続けて、呼び出し先ごとに 1 行（完全なシグネチャ、その呼び出し先で見た最大の候補数、呼び出し箇所の数）を出す。明細の行には `[WARN] ` を付けず、空白 6 つで字下げする。

  ```
  [WARN] <s> call site(s) to <m> method(s) have more than <k> runtime class candidates (expand.max.candidates), so the candidates are listed but not expanded. Raise expand.max.candidates to expand them
        <完全なシグネチャ> (<候補数> candidates, <呼び出し箇所の数> call site(s))
  ```

  候補が 20 件を超えて行にしなかったものが初めて出たときは、一度だけ次を出す。

  ```
  [WARN] Some calls have more than 20 CHA candidates. The rest are not written as rows (the note shows the count): <完全なシグネチャ>
  ```

- **[LOG-5]** 行数の上限で止まったとき（[WALK-1] の `rowLimitReached`）は一度だけ WARN を出す。文言は、止まった原因で分ける。書いた行数が達した（`rows >= max.rows`）なら `[WARN] The row limit (<max.rows>) was reached, so the output stops here`、そうでなく行を書かずに通ったノードの数が達した（`silent >= max.rows`）なら `[WARN] The walk passed <max.rows> constructor calls and excluded methods (exclude.packages) in a row without writing a row, so the output stops here. This uses the same limit as max.rows`。素通しの入れ子が上限に達したとき（[WALK-1] の `passThrough`）は一度だけ `[WARN] Skipping excluded packages hit the depth cap (512), so nothing below it is followed` を出す。エントリモードで起点が 0 件のときは、`Entry points: 0` の次の行に `  * Check the entry.packages setting (package names, wildcards)`（先頭に空白 2 つ。`[WARN] ` は付けない）を出す。
- **[LOG-6] 終了コード**: 正常終了は 0（WARN があっても 0）。設定のエラー・入出力のエラー・想定外の例外は、`[ERROR] ` で始まるメッセージを標準エラーに出して 1。引数が 1 つでないときは使い方を出して 1。

## 10. 作る順番

各段階の「確認」が通ってから次へ進む。途中の確認用の出力手段（事実やグラフのテキストダンプなど）は作ってよい。

| 段階 | 作るもの | 確認 |
|---|---|---|
| M1 | 骨組み: エントリ・設定（§6）・出力フォルダ・ログ。付録 A・B・C のファイルをそのまま作成 | 付録 E のハッシュが一致。不正な設定で終了コード 1。正しい設定でヘッダだけの CSV が 2 つできる |
| M2 | 解析（§7）とメソッド表 | 付録の設定で `Collected: 30 types / 89 methods / 78 edges`、WARN が「2 file(s) have compile errors」「2 call(s) could not have their types resolved」 |
| M3 | 型階層と選択（§8）、起点（§9.3） | `Entry points: 21`（whole）と `Entry points: 4`（entry） |
| M4 | 走査と `call-hierarchy.csv`（§9.4〜§9.6） | whole の `call-hierarchy.csv` が期待値と一致 |
| M5 | `methods.csv`（§9.7） | whole の `methods.csv` が期待値と一致 |
| M6 | 上限・エントリモード・BOM・ログの残り | §11 の検査がすべて通る |
| M7 | 仕上げ: README、コメント、最終報告（§12） | — |

M2 の 89 の内訳（参考）: `methods.csv` に載る 52 + コンストラクタ 24（明示 5、暗黙 19）+ ラムダのノード 3・`<clinit>` 3・匿名クラスのメソッド 1 + 外部メソッド 6。

## 11. 受け入れ検査

- **[TEST-1]** 付録 A のファイルを `test/demo/` の下に、付録 B を `test/regression/<ケース名>/jche.properties` に、付録 C を `test/regression/<ケース名>/expected/` に、**内容を 1 文字も変えずに**置く（付録 A は行番号が期待値に現れるので、空行も含めてそのまま。コンパイルエラーも直さない）。ファイルは UTF-8・改行 LF・末尾に改行 1 つ。この文書をファイルとして読めるなら、書き写さずにスクリプトで切り出す（切り出し方は付録の冒頭）。どちらの方法でも、付録 E のハッシュで一致を確かめる。
- **[TEST-2]** `bash test/regression/run.sh` の 1 コマンドで全検査を実行し、すべて通れば終了コード 0、1 つでも失敗すれば差分を表示して 1 にする。ツールの起動コマンドは環境変数 `JCHE_CMD` で差し替えられるようにし、未指定なら `jbang src/jche/CallHierarchyExporter.java` を使う。`JCHE_CMD` は空白で区切った語の並びとして扱い、設定ファイルのパスを末尾に付けて実行する（bash なら `$JCHE_CMD "<設定ファイル>"`。`JCHE_CMD="java -cp <クラスパス> jche.CallHierarchyExporter"` のように、オプション付きのコマンドを渡せる）。
- **[TEST-3]** 検査は次のとおり。各ケースは、実行前にそのケースの出力フォルダ（`out/`）を消し、実行後に `out/` の下にできた唯一のフォルダを見る。CSV の比較は、行末の CR を除いたうえでバイト単位で行う。

  | ケース | 設定 | 検査すること |
  |---|---|---|
  | whole | 付録 B.1 | `call-hierarchy.csv`・`methods.csv` が `expected/` と一致。`run.log` に `Collected: 30 types / 89 methods / 78 edges`、`Entry points: 21`、`* 2 file(s) have compile errors`、`* 2 call(s) could not have their types resolved`、`1 call site(s) to 1 method(s) have more than 3 runtime class candidates` が含まれる。設定ファイルの複製がある。終了コード 0 |
  | entry | 付録 B.2 | 2 つの CSV が `expected/` と一致。`run.log` に `Entry points: 4`、`2 call site(s) to 1 method(s) have more than 1 runtime class candidates` が含まれる |
  | rows | whole の設定に `max.rows=5` の行を足したもの | `call-hierarchy.csv` が「whole の期待値の先頭 6 行（ヘッダ + 5 行）+ 末尾 2 行（未解決の 2 行）」に一致。`run.log` に `The row limit (5) was reached` と `(7 rows)` が含まれる |
  | bom | whole の設定から `output.encoding` の行を除いたもの | 2 つの CSV の先頭 3 バイトが `EF BB BF` で、それを除いた残りが whole の期待値と一致 |
  | twice | whole をもう一度実行 | 2 回の CSV がバイト単位で同じ（[P3]） |
  | badconfig | `=` の無い行を含む設定／`project.root` の無い設定 | どちらも終了コード 1、標準エラーに `[ERROR]`、出力フォルダができない |

  rows・bom・badconfig の設定ファイルは、スクリプトが実行時に whole の設定から作ってよい（相対パスの基準が変わらないよう、同じフォルダに一時的に置く）。
- **[TEST-4]** 期待値を書き換えて検査を通さない。検査を省いたり無効にしたりして通さない。出力が期待値と合わないときは、付録 D で該当する規則を特定して実装を直す。
- **[TEST-5]** 検査が生成するフォルダ（`out/` など）とビルドの生成物は `.gitignore` に入れる。

## 12. 完了の定義と最終報告

次をすべて満たしたら完了。

1. §11 の検査がすべて通る（実際に実行して確認する。実行できなかった検査があれば、理由とともにそう報告する）。
2. §3.2 の機能を実装していない。
3. [ENV-5] の依存方向が守られている（グラフ・出力の層に `org.eclipse.jdt` の import が無い）。
4. `README.md`（日本語）に、必要なもの（JDK 25、JBang か JDT の jar）・実行方法・検査の実行方法・出力ファイルの説明を短く書いてある。

最終報告には次を書く。

- 作成したファイルの一覧と、各パッケージの役割。
- 検査の結果（コマンドと、通った／通らなかったケース）。
- この文書で決まらず自分で決めたこと、仕様と期待値の食い違いとして見つけたこと。
- 実行環境がこの文書の前提（JDK 25、JDT 3.46.0）と違った場合は、その違い。

## よくある間違い

実装を始める前と、検査が合わないときに読み返す。

- 候補（[SEL-5]）や辺（[EDGE-3]）を、名前順・行番号順に並べ替える。
- コンストラクタを行に出す、または経路から抜く（[WALK-5]）。
- 循環の検出に、全体で 1 つの訪問済み集合を使う（[WALK-2]）。
- 除外対象の先を辿らない、または除外対象を起点から外す（[WALK-4]、[ROOT-3]）。
- ラムダの本体の呼び出しを、囲むメソッドの辺にする（生成の辺 1 本にし、本体の辺はラムダのノードに持たせる。[LAM-2]）。出次数が変わる。
- enum・record・アノテーション型・匿名クラスの宣言を素通りする（[JDT-9]）。
- `getMethodDeclaration()` を通さずにキーを作る（型引数を具体化したキーになり、宣言と呼び出しが繋がらない。[NAME-3]）。
- 暗黙のコンストラクタを、使われたときだけ合成する（常に合成する。[DECL-2]）。`<clinit>` を、すべての型に合成する、または中に呼び出しがあるときだけ合成する（static フィールドの宣言・static 初期化ブロック・enum 定数のどれかがあれば合成する。[DECL-4]）。
- 匿名クラス・ローカルクラスのフィールド初期化子に書いたラムダを、外側のメソッドのものにする（その型の `<init>` のもの。[LAM-3]）。caller の列が変わる。
- レシーバの由来を意味で決める（`super.f.m()` を FIELD にする等。AST ノードの種類で決める。[EDGE-8]）。注記の文言が変わる。
- 外部メソッドを「本体なし」として扱う（[MODEL-1]）。jar のインターフェースの宣言が候補から消える。
- `java.util.Properties` で設定を読む（[CFG-1]）。
- バインディングが null の呼び出しを読み飛ばす（[JDT-7]）。
- 期待値のほうを直す（[TEST-4]）。

---

# 付録

付録 A〜C と付録 E の各ブロックは、1 つのファイルの内容そのもの。見出し `### ` に続くバッククォートの中がファイルのパス（作るリポジトリのルートから）で、その直後のコードブロックの中身（開始の ``` の次の行から、終了の ``` の前の行まで）がファイルの全内容になる。各行の末尾は LF で、最後の行の後ろにも LF が 1 つ付く。行末の空白・タブは無い。

この文書をファイルとして読めるなら、次のように機械的に切り出す（例は、この文書を `PROMPT.md` として保存し、作るリポジトリのルートで実行する場合）。

```python
import pathlib, re

text = pathlib.Path("PROMPT.md").read_text(encoding="utf-8")
for m in re.finditer(r"^### `([^`\n]+)`\n\n```[a-z]*\n(.*?\n)```\n", text, re.S | re.M):
    path = pathlib.Path(m.group(1))
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(m.group(2).encode("utf-8"))
```

切り出したら `sha256sum -c test/regression/SHA256SUMS`（付録 E）で一致を確かめる。

## 付録 A. 検査用プロジェクト（`test/demo/`）

ステップ 1 の規則を 1 つずつ踏むように作った、16 ファイルの小さな Java プロジェクト。期待値に行番号が現れるので、空行を含めて 1 文字も変えない。

`Main.java` と `Tasks.java` は、**わざと**コンパイルエラーを含む（型 `Gateway` とメソッド `undefinedHook()` はどこにも無い）。型解決に失敗した呼び出しの検査に使うので、直さない。依存 jar は無い（`test/demo/lib` は作らない）。

### `test/demo/src/shop/Clock.java`

```java
package shop;

public interface Clock {
    long now();
}
```

### `test/demo/src/shop/Main.java`

```java
package shop;

import shop.dao.Dao;
import shop.dao.DbDao;
import shop.dao.MemDao;
import shop.log.Audit;
import shop.notify.Notifier;
import shop.repo.Repo;
import shop.repo.User;
import shop.task.Tasks;

public class Main {
    private static final int LIMIT = Settings.limit();
    private final Dao dao;
    private final String label = Settings.label();

    public Main(Dao dao) {
        this.dao = dao;
    }

    public static void main(String[] args) {
        Main m = new Main(args.length > 0 ? new DbDao() : new MemDao());
        m.run("a");
        Audit.record(m);
    }

    void run(String id) {
        check(id);
        dao.find(id);
        dao.findOrEmpty(id);
        new Tasks().runAll();
        Audit.record(this);
    }

    private void check(String id) {
        if (id.isEmpty()) {
            check(id + LIMIT);
        }
    }

    public void onAudit() {
        Settings.label();
    }

    String direct(DbDao db) {
        return db.find("x");
    }

    void store(Repo<User> repo, User user) {
        repo.save(user);
        repo.save(user, 2);
    }

    void broadcast(Notifier n, org.w3c.dom.Node node) {
        n.send(node
                .getNodeName());
    }

    long stamp(Clock clock) {
        return clock.now();
    }

    void broken() {
        Gateway g = null;
        g.submit(label);
    }
}
```

### `test/demo/src/shop/Settings.java`

```java
package shop;

public final class Settings {
    private Settings() {
    }

    static int limit() {
        return 3;
    }

    static String label() {
        return "shop";
    }
}
```

### `test/demo/src/shop/dao/BaseDao.java`

```java
package shop.dao;

public abstract class BaseDao implements Dao {
    private int reads;

    protected BaseDao() {
        init();
    }

    void init() {
        reads = 0;
    }

    @Override
    public String find(String id) {
        reads++;
        return load(id);
    }

    protected abstract String load(String id);
}
```

### `test/demo/src/shop/dao/Dao.java`

```java
package shop.dao;

public interface Dao {
    String find(String id);

    default String findOrEmpty(String id) {
        String found = find(id);
        return found == null ? "" : found;
    }
}
```

### `test/demo/src/shop/dao/DbDao.java`

```java
package shop.dao;

public class DbDao extends BaseDao {
    @Override
    protected String load(String id) {
        return query(id, 1);
    }

    private String query(String id, int retry) {
        return retry > 0 ? query(id, retry - 1) : id;
    }
}
```

### `test/demo/src/shop/dao/MemDao.java`

```java
package shop.dao;

public class MemDao extends BaseDao {
    private final StringBuilder log = new StringBuilder();

    public MemDao() {
        this("mem");
    }

    MemDao(String name) {
        super();
        touch();
    }

    final void touch() {
    }

    @Override
    public String find(String id) {
        touch();
        return super.find(id);
    }

    @Override
    protected String load(String id) {
        return id;
    }
}
```

### `test/demo/src/shop/log/Audit.java`

```java
package shop.log;

import shop.Main;

public class Audit {
    public static void record(Main main) {
        write(main);
    }

    static void write(Main main) {
        main.onAudit();
    }

    public static void reset(Main main) {
        main.onAudit();
    }
}
```

### `test/demo/src/shop/notify/Notifier.java`

```java
package shop.notify;

public interface Notifier {
    void send(String message);

    class Mail implements Notifier {
        public void send(String message) {
            Format.plain(message);
        }
    }

    class Sms implements Notifier {
        public void send(String message) {
            Format.plain(message);
        }
    }

    class Alert extends Sms {
        @Override
        public void send(String message) {
            super.send(message);
        }
    }

    class Push implements Notifier {
        public void send(String message) {
        }
    }

    enum Channel implements Notifier {
        LOG, NONE;

        public void send(String message) {
            Format.plain(name());
        }
    }

    class Format {
        static String plain(String s) {
            return s.trim();
        }
    }
}
```

### `test/demo/src/shop/repo/Repo.java`

```java
package shop.repo;

public interface Repo<T> {
    void save(T item);

    void save(T item, int copies);
}
```

### `test/demo/src/shop/repo/User.java`

```java
package shop.repo;

public class User {
}
```

### `test/demo/src/shop/repo/UserRepo.java`

```java
package shop.repo;

public class UserRepo implements Repo<User> {
    @Override
    public void save(User item) {
        save(item, 1);
    }

    @Override
    public void save(User item, int copies) {
    }
}
```

### `test/demo/src/shop/task/Hook.java`

```java
package shop.task;

public interface Hook {
    void fire();
}
```

### `test/demo/src/shop/task/Task.java`

```java
package shop.task;

public interface Task {
    void exec();
}
```

### `test/demo/src/shop/task/Tasks.java`

```java
package shop.task;

public class Tasks {
    static class Cleanup implements Task {
        public void exec() {
            Tasks.sweep();
        }
    }

    static class Ticker implements Runnable {
        public void run() {
            sweep();
        }
    }

    public void runAll() {
        Hook hook = new Hook() {
            public void fire() {
                step("hook");
            }
        };
        hook.fire();
        Task later = () -> {
            step("lambda");
            Task inner = () -> flush();
            undefinedHook();
        };
        run(later);
        run(this::flush);
        run(new Cleanup());
        tick(new Ticker());
    }

    void run(Task task) {
        task.exec();
    }

    void tick(Runnable r) {
        r.run();
    }

    void step(String name) {
    }

    void flush() {
    }

    static void sweep() {
    }
}
```

### `test/demo/src/shop/view/Panel.java`

```java
package shop.view;

import java.util.function.ToIntFunction;

public class Panel extends Frame {
    static int created;

    void render() {
        Object probe = new Object() {
            final Runnable deferred = () -> log("deferred");
        };
        super.shape.area();
        pick().area();
        Shape local = pick();
        local.area();
        ToIntFunction<Shape> unbound = Shape::area;
        new Dot().area();
    }

    Shape pick() {
        return shape;
    }

    void log(String message) {
    }
}

class Frame {
    Shape shape = new Dot();
}

interface Shape {
    int area();
}

final class Dot implements Shape {
    public int area() {
        return 1;
    }
}

class Box implements Shape {
    public int area() {
        return 4;
    }
}
```

## 付録 B. 設定ファイル

`project.root=../../demo` は、設定ファイルのあるフォルダ（`test/regression/<ケース名>/`）から見た `test/demo`。出力は `test/regression/<ケース名>/out/` の下にできる。

### `test/regression/whole/jche.properties`

```properties
# 全体モード: entry.packages を書かないので、誰からも呼ばれていないメソッドがすべて起点になる
project.root=../../demo
source.folders=src
exclude.packages=java.**,javax.**,shop.log.*
output.encoding=UTF-8
output.folder=out
```

### `test/regression/entry/jche.properties`

```properties
# エントリモード: 起点をパターンで指定し、深さと候補の展開を絞る
project.root=../../demo
source.folders=src
entry.packages=shop.Main#main,shop.repo.UserRepo
exclude.packages=java.**,javax.**
max.depth=3
expand.max.candidates=1
output.encoding=UTF-8
output.folder=out
```

## 付録 C. 期待値

参照実装が付録 A・B に対して実際に出力した CSV（`output.encoding=UTF-8` なので BOM は無い）。ヘッダを含む行数は、whole の `call-hierarchy.csv` が 87 行、whole の `methods.csv` が 53 行、entry の `call-hierarchy.csv` が 29 行、entry の `methods.csv` が 53 行。

### `test/regression/whole/expected/call-hierarchy.csv`

```csv
caller,callee,resolved-by,depth,call-hierarchy
at shop.Main.<clinit>(Main.java:13),Settings.limit,RESOLVED:STATIC_BOUND:STATIC,1,Main.<clinit>,Settings.limit
at shop.Main.<init>(Main.java:15),Settings.label,RESOLVED:STATIC_BOUND:STATIC,2,Main.main,Main.Main,Settings.label
at shop.dao.BaseDao.<init>(BaseDao.java:7),BaseDao.init,RESOLVED:NO_OVERRIDE,3,Main.main,DbDao.DbDao,BaseDao.BaseDao,BaseDao.init
at shop.dao.BaseDao.<init>(BaseDao.java:7),BaseDao.init,RESOLVED:NO_OVERRIDE,4,Main.main,MemDao.MemDao,MemDao.MemDao,BaseDao.BaseDao,BaseDao.init
at shop.dao.MemDao.<init>(MemDao.java:12),MemDao.touch,RESOLVED:NOT_OVERRIDABLE:FINAL_METHOD,3,Main.main,MemDao.MemDao,MemDao.MemDao,MemDao.touch
at shop.Main.main(Main.java:23),Main.run,RESOLVED:NO_OVERRIDE,1,Main.main,Main.run
at shop.Main.run(Main.java:28),Main.check,RESOLVED:STATIC_BOUND:PRIVATE,2,Main.main,Main.run,Main.check
at shop.Main.check(Main.java:37),Main.check,RESOLVED:STATIC_BOUND:PRIVATE,3,Main.main,Main.run,Main.check,Main.check,[UNEXPANDED:CYCLE] returns to a method already on this path
at shop.Main.run(Main.java:29),BaseDao.find,CANDIDATE:CHA,2,Main.main,Main.run,BaseDao.find,[CANDIDATE:CHA] 2 candidates: field
at shop.dao.BaseDao.find(BaseDao.java:17),DbDao.load,CANDIDATE:CHA,3,Main.main,Main.run,BaseDao.find,DbDao.load,[CANDIDATE:CHA] 2 candidates: own class (this)
at shop.dao.DbDao.load(DbDao.java:6),DbDao.query,RESOLVED:STATIC_BOUND:PRIVATE,4,Main.main,Main.run,BaseDao.find,DbDao.load,DbDao.query
at shop.dao.DbDao.query(DbDao.java:10),DbDao.query,RESOLVED:STATIC_BOUND:PRIVATE,5,Main.main,Main.run,BaseDao.find,DbDao.load,DbDao.query,DbDao.query,[UNEXPANDED:CYCLE] returns to a method already on this path
at shop.dao.BaseDao.find(BaseDao.java:17),MemDao.load,CANDIDATE:CHA,3,Main.main,Main.run,BaseDao.find,MemDao.load,[CANDIDATE:CHA] 2 candidates: own class (this)
at shop.Main.run(Main.java:29),MemDao.find,CANDIDATE:CHA,2,Main.main,Main.run,MemDao.find,[CANDIDATE:CHA] 2 candidates: field
at shop.dao.MemDao.find(MemDao.java:20),MemDao.touch,RESOLVED:NOT_OVERRIDABLE:FINAL_METHOD,3,Main.main,Main.run,MemDao.find,MemDao.touch
at shop.dao.MemDao.find(MemDao.java:21),BaseDao.find,RESOLVED:STATIC_BOUND:SUPER,3,Main.main,Main.run,MemDao.find,BaseDao.find
at shop.dao.BaseDao.find(BaseDao.java:17),DbDao.load,CANDIDATE:CHA,4,Main.main,Main.run,MemDao.find,BaseDao.find,DbDao.load,[CANDIDATE:CHA] 2 candidates: own class (this)
at shop.dao.DbDao.load(DbDao.java:6),DbDao.query,RESOLVED:STATIC_BOUND:PRIVATE,5,Main.main,Main.run,MemDao.find,BaseDao.find,DbDao.load,DbDao.query
at shop.dao.DbDao.query(DbDao.java:10),DbDao.query,RESOLVED:STATIC_BOUND:PRIVATE,6,Main.main,Main.run,MemDao.find,BaseDao.find,DbDao.load,DbDao.query,DbDao.query,[UNEXPANDED:CYCLE] returns to a method already on this path
at shop.dao.BaseDao.find(BaseDao.java:17),MemDao.load,CANDIDATE:CHA,4,Main.main,Main.run,MemDao.find,BaseDao.find,MemDao.load,[CANDIDATE:CHA] 2 candidates: own class (this)
at shop.Main.run(Main.java:30),Dao.findOrEmpty,RESOLVED:NO_OVERRIDE,2,Main.main,Main.run,Dao.findOrEmpty
at shop.dao.Dao.findOrEmpty(Dao.java:7),BaseDao.find,CANDIDATE:CHA,3,Main.main,Main.run,Dao.findOrEmpty,BaseDao.find,[CANDIDATE:CHA] 2 candidates: own class (this)
at shop.dao.BaseDao.find(BaseDao.java:17),DbDao.load,CANDIDATE:CHA,4,Main.main,Main.run,Dao.findOrEmpty,BaseDao.find,DbDao.load,[CANDIDATE:CHA] 2 candidates: own class (this)
at shop.dao.DbDao.load(DbDao.java:6),DbDao.query,RESOLVED:STATIC_BOUND:PRIVATE,5,Main.main,Main.run,Dao.findOrEmpty,BaseDao.find,DbDao.load,DbDao.query
at shop.dao.DbDao.query(DbDao.java:10),DbDao.query,RESOLVED:STATIC_BOUND:PRIVATE,6,Main.main,Main.run,Dao.findOrEmpty,BaseDao.find,DbDao.load,DbDao.query,DbDao.query,[UNEXPANDED:CYCLE] returns to a method already on this path
at shop.dao.BaseDao.find(BaseDao.java:17),MemDao.load,CANDIDATE:CHA,4,Main.main,Main.run,Dao.findOrEmpty,BaseDao.find,MemDao.load,[CANDIDATE:CHA] 2 candidates: own class (this)
at shop.dao.Dao.findOrEmpty(Dao.java:7),MemDao.find,CANDIDATE:CHA,3,Main.main,Main.run,Dao.findOrEmpty,MemDao.find,[CANDIDATE:CHA] 2 candidates: own class (this)
at shop.dao.MemDao.find(MemDao.java:20),MemDao.touch,RESOLVED:NOT_OVERRIDABLE:FINAL_METHOD,4,Main.main,Main.run,Dao.findOrEmpty,MemDao.find,MemDao.touch
at shop.dao.MemDao.find(MemDao.java:21),BaseDao.find,RESOLVED:STATIC_BOUND:SUPER,4,Main.main,Main.run,Dao.findOrEmpty,MemDao.find,BaseDao.find
at shop.dao.BaseDao.find(BaseDao.java:17),DbDao.load,CANDIDATE:CHA,5,Main.main,Main.run,Dao.findOrEmpty,MemDao.find,BaseDao.find,DbDao.load,[CANDIDATE:CHA] 2 candidates: own class (this)
at shop.dao.DbDao.load(DbDao.java:6),DbDao.query,RESOLVED:STATIC_BOUND:PRIVATE,6,Main.main,Main.run,Dao.findOrEmpty,MemDao.find,BaseDao.find,DbDao.load,DbDao.query
at shop.dao.DbDao.query(DbDao.java:10),DbDao.query,RESOLVED:STATIC_BOUND:PRIVATE,7,Main.main,Main.run,Dao.findOrEmpty,MemDao.find,BaseDao.find,DbDao.load,DbDao.query,DbDao.query,[UNEXPANDED:CYCLE] returns to a method already on this path
at shop.dao.BaseDao.find(BaseDao.java:17),MemDao.load,CANDIDATE:CHA,5,Main.main,Main.run,Dao.findOrEmpty,MemDao.find,BaseDao.find,MemDao.load,[CANDIDATE:CHA] 2 candidates: own class (this)
at shop.Main.run(Main.java:31),Tasks.runAll,RESOLVED:NO_OVERRIDE,2,Main.main,Main.run,Tasks.runAll
at shop.task.Tasks.runAll(Tasks.java:22),Tasks$1.fire,RESOLVED:SINGLE_IMPL,3,Main.main,Main.run,Tasks.runAll,Tasks$1.fire
at shop.task.Tasks$1.fire(Tasks.java:19),Tasks.step,RESOLVED:NO_OVERRIDE,4,Main.main,Main.run,Tasks.runAll,Tasks$1.fire,Tasks.step
at shop.task.Tasks.runAll(Tasks.java:24),Tasks.step,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.step
at shop.task.Tasks.runAll(Tasks.java:25),Tasks.flush,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.flush
at shop.task.Tasks.runAll(Tasks.java:28),Tasks.run,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.run
at shop.task.Tasks.run(Tasks.java:35),Tasks.Cleanup.exec,UNEXPANDED:LAMBDA,4,Main.main,Main.run,Tasks.runAll,Tasks.run,Tasks.Cleanup.exec,[UNEXPANDED:LAMBDA] implemented by a lambda/method reference (which one runs is undetermined)
at shop.task.Tasks$Cleanup.exec(Tasks.java:6),Tasks.sweep,RESOLVED:STATIC_BOUND:STATIC,5,Main.main,Main.run,Tasks.runAll,Tasks.run,Tasks.Cleanup.exec,Tasks.sweep
at shop.task.Tasks.runAll(Tasks.java:29),Tasks.run,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.run
at shop.task.Tasks.run(Tasks.java:35),Tasks.Cleanup.exec,UNEXPANDED:LAMBDA,4,Main.main,Main.run,Tasks.runAll,Tasks.run,Tasks.Cleanup.exec,[UNEXPANDED:LAMBDA] implemented by a lambda/method reference (which one runs is undetermined)
at shop.task.Tasks$Cleanup.exec(Tasks.java:6),Tasks.sweep,RESOLVED:STATIC_BOUND:STATIC,5,Main.main,Main.run,Tasks.runAll,Tasks.run,Tasks.Cleanup.exec,Tasks.sweep
at shop.task.Tasks.runAll(Tasks.java:29),Tasks.flush,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.flush
at shop.task.Tasks.runAll(Tasks.java:30),Tasks.run,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.run
at shop.task.Tasks.run(Tasks.java:35),Tasks.Cleanup.exec,UNEXPANDED:LAMBDA,4,Main.main,Main.run,Tasks.runAll,Tasks.run,Tasks.Cleanup.exec,[UNEXPANDED:LAMBDA] implemented by a lambda/method reference (which one runs is undetermined)
at shop.task.Tasks$Cleanup.exec(Tasks.java:6),Tasks.sweep,RESOLVED:STATIC_BOUND:STATIC,5,Main.main,Main.run,Tasks.runAll,Tasks.run,Tasks.Cleanup.exec,Tasks.sweep
at shop.task.Tasks.runAll(Tasks.java:31),Tasks.tick,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.tick
at shop.task.Tasks.tick(Tasks.java:39),Tasks.Ticker.run,CANDIDATE:CHA,4,Main.main,Main.run,Tasks.runAll,Tasks.tick,Tasks.Ticker.run,[CANDIDATE:CHA] 2 candidates: parameter (passed in from outside the method) (1 excluded by exclude.packages and not written as rows)
at shop.task.Tasks$Ticker.run(Tasks.java:12),Tasks.sweep,RESOLVED:STATIC_BOUND:STATIC,5,Main.main,Main.run,Tasks.runAll,Tasks.tick,Tasks.Ticker.run,Tasks.sweep
at shop.log.Audit.write(Audit.java:11),Main.onAudit,RESOLVED:NO_OVERRIDE,2,Main.main,Audit.write,Main.onAudit
at shop.Main.onAudit(Main.java:42),Settings.label,RESOLVED:STATIC_BOUND:STATIC,3,Main.main,Audit.write,Main.onAudit,Settings.label
at shop.log.Audit.write(Audit.java:11),Main.onAudit,RESOLVED:NO_OVERRIDE,1,Main.main,Main.onAudit
at shop.Main.onAudit(Main.java:42),Settings.label,RESOLVED:STATIC_BOUND:STATIC,2,Main.main,Main.onAudit,Settings.label
at shop.Main.direct(Main.java:46),BaseDao.find,RESOLVED:NO_OVERRIDE,1,Main.direct,BaseDao.find
at shop.dao.BaseDao.find(BaseDao.java:17),DbDao.load,CANDIDATE:CHA,2,Main.direct,BaseDao.find,DbDao.load,[CANDIDATE:CHA] 2 candidates: own class (this)
at shop.dao.DbDao.load(DbDao.java:6),DbDao.query,RESOLVED:STATIC_BOUND:PRIVATE,3,Main.direct,BaseDao.find,DbDao.load,DbDao.query
at shop.dao.DbDao.query(DbDao.java:10),DbDao.query,RESOLVED:STATIC_BOUND:PRIVATE,4,Main.direct,BaseDao.find,DbDao.load,DbDao.query,DbDao.query,[UNEXPANDED:CYCLE] returns to a method already on this path
at shop.dao.BaseDao.find(BaseDao.java:17),MemDao.load,CANDIDATE:CHA,2,Main.direct,BaseDao.find,MemDao.load,[CANDIDATE:CHA] 2 candidates: own class (this)
at shop.Main.store(Main.java:50),UserRepo.save,RESOLVED:SINGLE_IMPL,1,Main.store,UserRepo.save
at shop.repo.UserRepo.save(UserRepo.java:6),UserRepo.save,RESOLVED:NO_OVERRIDE,2,Main.store,UserRepo.save,UserRepo.save
at shop.Main.store(Main.java:51),UserRepo.save,RESOLVED:SINGLE_IMPL,1,Main.store,UserRepo.save
at shop.Main.broadcast(Main.java:55),Notifier.Channel.send,UNEXPANDED:CHA,1,Main.broadcast,Notifier.Channel.send,[UNEXPANDED:CHA] 5 candidates: parameter (passed in from outside the method)
at shop.Main.broadcast(Main.java:55),Notifier.Mail.send,UNEXPANDED:CHA,1,Main.broadcast,Notifier.Mail.send,[UNEXPANDED:CHA] 5 candidates: parameter (passed in from outside the method)
at shop.Main.broadcast(Main.java:55),Notifier.Push.send,UNEXPANDED:CHA,1,Main.broadcast,Notifier.Push.send,[UNEXPANDED:CHA] 5 candidates: parameter (passed in from outside the method)
at shop.Main.broadcast(Main.java:55),Notifier.Sms.send,UNEXPANDED:CHA,1,Main.broadcast,Notifier.Sms.send,[UNEXPANDED:CHA] 5 candidates: parameter (passed in from outside the method)
at shop.Main.broadcast(Main.java:55),Notifier.Alert.send,UNEXPANDED:CHA,1,Main.broadcast,Notifier.Alert.send,[UNEXPANDED:CHA] 5 candidates: parameter (passed in from outside the method)
at shop.Main.broadcast(Main.java:56),Node.getNodeName,RESOLVED:NO_OVERRIDE,1,Main.broadcast,Node.getNodeName,[EXTERNAL] no source to follow
at shop.Main.stamp(Main.java:60),Clock.now,UNEXPANDED:NO_IMPL,1,Main.stamp,Clock.now,[UNEXPANDED:NO_IMPL] no implementation with a body in the source
at shop.log.Audit.reset(Audit.java:15),Main.onAudit,RESOLVED:NO_OVERRIDE,1,Audit.reset,Main.onAudit
at shop.Main.onAudit(Main.java:42),Settings.label,RESOLVED:STATIC_BOUND:STATIC,2,Audit.reset,Main.onAudit,Settings.label
at shop.view.Panel$1.<init>(Panel.java:10),Panel.log,RESOLVED:NO_OVERRIDE,2,Panel.render,Panel$1.Panel$1,Panel.log
at shop.view.Panel.render(Panel.java:12),Box.area,CANDIDATE:CHA,1,Panel.render,Box.area,[CANDIDATE:CHA] 2 candidates: receiver unknown
at shop.view.Panel.render(Panel.java:12),Dot.area,CANDIDATE:CHA,1,Panel.render,Dot.area,[CANDIDATE:CHA] 2 candidates: receiver unknown
at shop.view.Panel.render(Panel.java:13),Box.area,CANDIDATE:CHA,1,Panel.render,Box.area,[CANDIDATE:CHA] 2 candidates: return value (factory method etc.)
at shop.view.Panel.render(Panel.java:13),Dot.area,CANDIDATE:CHA,1,Panel.render,Dot.area,[CANDIDATE:CHA] 2 candidates: return value (factory method etc.)
at shop.view.Panel.render(Panel.java:13),Panel.pick,RESOLVED:NO_OVERRIDE,1,Panel.render,Panel.pick
at shop.view.Panel.render(Panel.java:14),Panel.pick,RESOLVED:NO_OVERRIDE,1,Panel.render,Panel.pick
at shop.view.Panel.render(Panel.java:15),Box.area,CANDIDATE:CHA,1,Panel.render,Box.area,[CANDIDATE:CHA] 2 candidates: local variable
at shop.view.Panel.render(Panel.java:15),Dot.area,CANDIDATE:CHA,1,Panel.render,Dot.area,[CANDIDATE:CHA] 2 candidates: local variable
at shop.view.Panel.render(Panel.java:16),Box.area,CANDIDATE:CHA,1,Panel.render,Box.area,[CANDIDATE:CHA] 2 candidates: type name (unbound method reference)
at shop.view.Panel.render(Panel.java:16),Dot.area,CANDIDATE:CHA,1,Panel.render,Dot.area,[CANDIDATE:CHA] 2 candidates: type name (unbound method reference)
at shop.view.Panel.render(Panel.java:17),Dot.area,RESOLVED:NOT_OVERRIDABLE:FINAL_CLASS,1,Panel.render,Dot.area
at shop.Main.broken(Main.java:65),submit,UNRESOLVED:BINDING_FAILED,1,(unresolved),submit,type resolution failed (missing classpath / dynamic call / etc.)
at shop.task.Tasks.runAll(Tasks.java:26),undefinedHook,UNRESOLVED:BINDING_FAILED,1,(unresolved),undefinedHook,type resolution failed (missing classpath / dynamic call / etc.)
```

### `test/regression/whole/expected/methods.csv`

```csv
method,declaringType,typeKind,file,line,hasBody,inDegree,outDegree,role,reachable,unresolvedCalls,unresolvedCause,inHierarchy,absentCause
Clock.now(),shop.Clock,I,src/shop/Clock.java,4,0,1,0,LEAF,1,0,,1,
Main.main(String[]),shop.Main,C,src/shop/Main.java,21,1,0,5,ENTRY_CANDIDATE,1,0,,0,[NOT_REACHED] no caller row was emitted
Main.run(String),shop.Main,C,src/shop/Main.java,27,1,1,6,NORMAL,1,1,[CANDIDATE:CHA] field,1,
Main.check(String),shop.Main,C,src/shop/Main.java,35,1,2,2,NORMAL,1,0,,1,
Main.onAudit(),shop.Main,C,src/shop/Main.java,41,1,2,1,NORMAL,1,0,,1,
Main.direct(DbDao),shop.Main,C,src/shop/Main.java,45,1,0,1,ENTRY_CANDIDATE,1,0,,0,[NOT_REACHED] no caller row was emitted
"Main.store(Repo,User)",shop.Main,C,src/shop/Main.java,49,1,0,2,ENTRY_CANDIDATE,1,0,,0,[NOT_REACHED] no caller row was emitted
"Main.broadcast(Notifier,Node)",shop.Main,C,src/shop/Main.java,54,1,0,2,ENTRY_CANDIDATE,1,1,[UNEXPANDED:CHA] parameter (passed in from outside the method),0,[NOT_REACHED] no caller row was emitted
Main.stamp(Clock),shop.Main,C,src/shop/Main.java,59,1,0,1,ENTRY_CANDIDATE,1,1,[UNEXPANDED:NO_IMPL] no implementation with a body in the source,0,[NOT_REACHED] no caller row was emitted
Main.broken(),shop.Main,C,src/shop/Main.java,63,1,0,0,ISOLATED,1,0,,0,[NOT_REACHED] no caller row was emitted
Settings.limit(),shop.Settings,C,src/shop/Settings.java,7,1,1,0,LEAF,1,0,,1,
Settings.label(),shop.Settings,C,src/shop/Settings.java,11,1,2,0,LEAF,1,0,,1,
BaseDao.init(),shop.dao.BaseDao,A,src/shop/dao/BaseDao.java,10,1,1,0,LEAF,1,0,,1,
BaseDao.find(String),shop.dao.BaseDao,A,src/shop/dao/BaseDao.java,15,1,4,1,NORMAL,1,1,[CANDIDATE:CHA] own class (this),1,
BaseDao.load(String),shop.dao.BaseDao,A,src/shop/dao/BaseDao.java,20,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
Dao.find(String),shop.dao.Dao,I,src/shop/dao/Dao.java,4,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
Dao.findOrEmpty(String),shop.dao.Dao,I,src/shop/dao/Dao.java,6,1,1,1,NORMAL,1,1,[CANDIDATE:CHA] own class (this),1,
DbDao.load(String),shop.dao.DbDao,C,src/shop/dao/DbDao.java,5,1,1,1,NORMAL,1,0,,1,
"DbDao.query(String,int)",shop.dao.DbDao,C,src/shop/dao/DbDao.java,9,1,2,1,NORMAL,1,0,,1,
MemDao.touch(),shop.dao.MemDao,C,src/shop/dao/MemDao.java,15,1,2,0,LEAF,1,0,,1,
MemDao.find(String),shop.dao.MemDao,C,src/shop/dao/MemDao.java,19,1,2,2,NORMAL,1,0,,1,
MemDao.load(String),shop.dao.MemDao,C,src/shop/dao/MemDao.java,25,1,1,0,LEAF,1,0,,1,
Audit.record(Main),shop.log.Audit,C,src/shop/log/Audit.java,6,1,2,1,NORMAL,1,0,,0,[EXCLUDED] excluded by exclude.packages
Audit.write(Main),shop.log.Audit,C,src/shop/log/Audit.java,10,1,1,1,NORMAL,1,0,,0,[EXCLUDED] excluded by exclude.packages
Audit.reset(Main),shop.log.Audit,C,src/shop/log/Audit.java,14,1,0,1,ENTRY_CANDIDATE,1,0,,0,[NOT_REACHED] no caller row was emitted
Notifier.send(String),shop.notify.Notifier,I,src/shop/notify/Notifier.java,4,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
Notifier.Mail.send(String),shop.notify.Notifier.Mail,C,src/shop/notify/Notifier.java,7,1,1,1,NORMAL,1,0,,1,
Notifier.Sms.send(String),shop.notify.Notifier.Sms,C,src/shop/notify/Notifier.java,13,1,2,1,NORMAL,1,0,,1,
Notifier.Alert.send(String),shop.notify.Notifier.Alert,C,src/shop/notify/Notifier.java,20,1,1,1,NORMAL,1,0,,1,
Notifier.Push.send(String),shop.notify.Notifier.Push,C,src/shop/notify/Notifier.java,26,1,1,0,LEAF,1,0,,1,
Notifier.Channel.send(String),shop.notify.Notifier.Channel,C,src/shop/notify/Notifier.java,33,1,1,2,NORMAL,1,0,,1,
Notifier.Format.plain(String),shop.notify.Notifier.Format,C,src/shop/notify/Notifier.java,39,1,3,1,NORMAL,1,0,,0,[NOT_REACHED] no caller row was emitted
Repo.save(Object),shop.repo.Repo,I,src/shop/repo/Repo.java,4,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
"Repo.save(Object,int)",shop.repo.Repo,I,src/shop/repo/Repo.java,6,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
UserRepo.save(User),shop.repo.UserRepo,C,src/shop/repo/UserRepo.java,5,1,1,1,NORMAL,1,0,,1,
"UserRepo.save(User,int)",shop.repo.UserRepo,C,src/shop/repo/UserRepo.java,10,1,2,0,LEAF,1,0,,1,
Hook.fire(),shop.task.Hook,I,src/shop/task/Hook.java,4,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
Task.exec(),shop.task.Task,I,src/shop/task/Task.java,4,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
Tasks.Cleanup.exec(),shop.task.Tasks.Cleanup,C,src/shop/task/Tasks.java,5,1,1,1,NORMAL,1,0,,1,
Tasks.Ticker.run(),shop.task.Tasks.Ticker,C,src/shop/task/Tasks.java,11,1,1,1,NORMAL,1,0,,1,
Tasks.runAll(),shop.task.Tasks,C,src/shop/task/Tasks.java,16,1,1,10,NORMAL,1,0,,1,
Tasks.run(Task),shop.task.Tasks,C,src/shop/task/Tasks.java,34,1,3,1,NORMAL,1,1,[UNEXPANDED:LAMBDA] implemented by a lambda/method reference,1,
Tasks.tick(Runnable),shop.task.Tasks,C,src/shop/task/Tasks.java,38,1,1,1,NORMAL,1,1,[CANDIDATE:CHA] parameter (passed in from outside the method),1,
Tasks.step(String),shop.task.Tasks,C,src/shop/task/Tasks.java,42,1,2,0,LEAF,1,0,,1,
Tasks.flush(),shop.task.Tasks,C,src/shop/task/Tasks.java,45,1,2,0,LEAF,1,0,,1,
Tasks.sweep(),shop.task.Tasks,C,src/shop/task/Tasks.java,48,1,2,0,LEAF,1,0,,1,
Panel.render(),shop.view.Panel,C,src/shop/view/Panel.java,8,1,0,9,ENTRY_CANDIDATE,1,4,[CANDIDATE:CHA] receiver unknown;[CANDIDATE:CHA] return value (factory method etc.);[CANDIDATE:CHA] local variable;[CANDIDATE:CHA] type name (unbound method reference),0,[NOT_REACHED] no caller row was emitted
Panel.pick(),shop.view.Panel,C,src/shop/view/Panel.java,20,1,2,0,LEAF,1,0,,1,
Panel.log(String),shop.view.Panel,C,src/shop/view/Panel.java,24,1,1,0,LEAF,1,0,,1,
Shape.area(),shop.view.Shape,I,src/shop/view/Panel.java,33,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
Dot.area(),shop.view.Dot,C,src/shop/view/Panel.java,37,1,5,0,LEAF,1,0,,1,
Box.area(),shop.view.Box,C,src/shop/view/Panel.java,43,1,4,0,LEAF,1,0,,1,
```

### `test/regression/entry/expected/call-hierarchy.csv`

```csv
caller,callee,resolved-by,depth,call-hierarchy
at shop.Main.<init>(Main.java:15),Settings.label,RESOLVED:STATIC_BOUND:STATIC,2,Main.main,Main.Main,Settings.label
at shop.dao.BaseDao.<init>(BaseDao.java:7),BaseDao.init,RESOLVED:NO_OVERRIDE,3,Main.main,DbDao.DbDao,BaseDao.BaseDao,BaseDao.init,[UNEXPANDED:DEPTH] depth limit (3) reached
at shop.dao.MemDao.<init>(MemDao.java:12),MemDao.touch,RESOLVED:NOT_OVERRIDABLE:FINAL_METHOD,3,Main.main,MemDao.MemDao,MemDao.MemDao,MemDao.touch,[UNEXPANDED:DEPTH] depth limit (3) reached
at shop.Main.main(Main.java:23),Main.run,RESOLVED:NO_OVERRIDE,1,Main.main,Main.run
at shop.Main.run(Main.java:28),Main.check,RESOLVED:STATIC_BOUND:PRIVATE,2,Main.main,Main.run,Main.check
at shop.Main.check(Main.java:37),Main.check,RESOLVED:STATIC_BOUND:PRIVATE,3,Main.main,Main.run,Main.check,Main.check,[UNEXPANDED:CYCLE] returns to a method already on this path
at shop.Main.run(Main.java:29),BaseDao.find,UNEXPANDED:CHA,2,Main.main,Main.run,BaseDao.find,[UNEXPANDED:CHA] 2 candidates: field
at shop.Main.run(Main.java:29),MemDao.find,UNEXPANDED:CHA,2,Main.main,Main.run,MemDao.find,[UNEXPANDED:CHA] 2 candidates: field
at shop.Main.run(Main.java:30),Dao.findOrEmpty,RESOLVED:NO_OVERRIDE,2,Main.main,Main.run,Dao.findOrEmpty
at shop.dao.Dao.findOrEmpty(Dao.java:7),BaseDao.find,UNEXPANDED:CHA,3,Main.main,Main.run,Dao.findOrEmpty,BaseDao.find,[UNEXPANDED:DEPTH] depth limit (3) reached / [UNEXPANDED:CHA] 2 candidates: own class (this)
at shop.dao.Dao.findOrEmpty(Dao.java:7),MemDao.find,UNEXPANDED:CHA,3,Main.main,Main.run,Dao.findOrEmpty,MemDao.find,[UNEXPANDED:DEPTH] depth limit (3) reached / [UNEXPANDED:CHA] 2 candidates: own class (this)
at shop.Main.run(Main.java:31),Tasks.runAll,RESOLVED:NO_OVERRIDE,2,Main.main,Main.run,Tasks.runAll
at shop.task.Tasks.runAll(Tasks.java:22),Tasks$1.fire,RESOLVED:SINGLE_IMPL,3,Main.main,Main.run,Tasks.runAll,Tasks$1.fire,[UNEXPANDED:DEPTH] depth limit (3) reached
at shop.task.Tasks.runAll(Tasks.java:24),Tasks.step,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.step,[UNEXPANDED:DEPTH] depth limit (3) reached
at shop.task.Tasks.runAll(Tasks.java:25),Tasks.flush,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.flush,[UNEXPANDED:DEPTH] depth limit (3) reached
at shop.task.Tasks.runAll(Tasks.java:28),Tasks.run,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.run,[UNEXPANDED:DEPTH] depth limit (3) reached
at shop.task.Tasks.runAll(Tasks.java:29),Tasks.run,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.run,[UNEXPANDED:DEPTH] depth limit (3) reached
at shop.task.Tasks.runAll(Tasks.java:29),Tasks.flush,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.flush,[UNEXPANDED:DEPTH] depth limit (3) reached
at shop.task.Tasks.runAll(Tasks.java:30),Tasks.run,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.run,[UNEXPANDED:DEPTH] depth limit (3) reached
at shop.task.Tasks.runAll(Tasks.java:31),Tasks.tick,RESOLVED:NO_OVERRIDE,3,Main.main,Main.run,Tasks.runAll,Tasks.tick,[UNEXPANDED:DEPTH] depth limit (3) reached
at shop.Main.run(Main.java:32),Audit.record,RESOLVED:STATIC_BOUND:STATIC,2,Main.main,Main.run,Audit.record
at shop.log.Audit.record(Audit.java:7),Audit.write,RESOLVED:STATIC_BOUND:STATIC,3,Main.main,Main.run,Audit.record,Audit.write,[UNEXPANDED:DEPTH] depth limit (3) reached
at shop.Main.main(Main.java:24),Audit.record,RESOLVED:STATIC_BOUND:STATIC,1,Main.main,Audit.record
at shop.log.Audit.record(Audit.java:7),Audit.write,RESOLVED:STATIC_BOUND:STATIC,2,Main.main,Audit.record,Audit.write
at shop.log.Audit.write(Audit.java:11),Main.onAudit,RESOLVED:NO_OVERRIDE,3,Main.main,Audit.record,Audit.write,Main.onAudit,[UNEXPANDED:DEPTH] depth limit (3) reached
at shop.repo.UserRepo.save(UserRepo.java:6),UserRepo.save,RESOLVED:NO_OVERRIDE,1,UserRepo.save,UserRepo.save
at shop.Main.broken(Main.java:65),submit,UNRESOLVED:BINDING_FAILED,1,(unresolved),submit,type resolution failed (missing classpath / dynamic call / etc.)
at shop.task.Tasks.runAll(Tasks.java:26),undefinedHook,UNRESOLVED:BINDING_FAILED,1,(unresolved),undefinedHook,type resolution failed (missing classpath / dynamic call / etc.)
```

### `test/regression/entry/expected/methods.csv`

```csv
method,declaringType,typeKind,file,line,hasBody,inDegree,outDegree,role,reachable,unresolvedCalls,unresolvedCause,inHierarchy,absentCause
Clock.now(),shop.Clock,I,src/shop/Clock.java,4,0,1,0,LEAF,0,0,,0,[NOT_REACHED] no caller row was emitted
Main.main(String[]),shop.Main,C,src/shop/Main.java,21,1,0,5,ENTRY_CANDIDATE,1,0,,0,[NOT_REACHED] no caller row was emitted
Main.run(String),shop.Main,C,src/shop/Main.java,27,1,1,6,NORMAL,1,1,[UNEXPANDED:CHA] field,1,
Main.check(String),shop.Main,C,src/shop/Main.java,35,1,2,2,NORMAL,1,0,,1,
Main.onAudit(),shop.Main,C,src/shop/Main.java,41,1,2,1,NORMAL,1,0,,1,
Main.direct(DbDao),shop.Main,C,src/shop/Main.java,45,1,0,1,ENTRY_CANDIDATE,0,0,,0,[NOT_REACHED] no caller row was emitted
"Main.store(Repo,User)",shop.Main,C,src/shop/Main.java,49,1,0,2,ENTRY_CANDIDATE,0,0,,0,[NOT_REACHED] no caller row was emitted
"Main.broadcast(Notifier,Node)",shop.Main,C,src/shop/Main.java,54,1,0,2,ENTRY_CANDIDATE,0,1,[UNEXPANDED:CHA] parameter (passed in from outside the method),0,[NOT_REACHED] no caller row was emitted
Main.stamp(Clock),shop.Main,C,src/shop/Main.java,59,1,0,1,ENTRY_CANDIDATE,0,1,[UNEXPANDED:NO_IMPL] no implementation with a body in the source,0,[NOT_REACHED] no caller row was emitted
Main.broken(),shop.Main,C,src/shop/Main.java,63,1,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
Settings.limit(),shop.Settings,C,src/shop/Settings.java,7,1,1,0,LEAF,0,0,,0,[NOT_REACHED] no caller row was emitted
Settings.label(),shop.Settings,C,src/shop/Settings.java,11,1,2,0,LEAF,1,0,,1,
BaseDao.init(),shop.dao.BaseDao,A,src/shop/dao/BaseDao.java,10,1,1,0,LEAF,1,0,,1,
BaseDao.find(String),shop.dao.BaseDao,A,src/shop/dao/BaseDao.java,15,1,4,1,NORMAL,1,1,[UNEXPANDED:CHA] own class (this),1,
BaseDao.load(String),shop.dao.BaseDao,A,src/shop/dao/BaseDao.java,20,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
Dao.find(String),shop.dao.Dao,I,src/shop/dao/Dao.java,4,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
Dao.findOrEmpty(String),shop.dao.Dao,I,src/shop/dao/Dao.java,6,1,1,1,NORMAL,1,1,[UNEXPANDED:CHA] own class (this),1,
DbDao.load(String),shop.dao.DbDao,C,src/shop/dao/DbDao.java,5,1,1,1,NORMAL,1,0,,0,[NOT_REACHED] no caller row was emitted
"DbDao.query(String,int)",shop.dao.DbDao,C,src/shop/dao/DbDao.java,9,1,2,1,NORMAL,1,0,,0,[NOT_REACHED] no caller row was emitted
MemDao.touch(),shop.dao.MemDao,C,src/shop/dao/MemDao.java,15,1,2,0,LEAF,1,0,,1,
MemDao.find(String),shop.dao.MemDao,C,src/shop/dao/MemDao.java,19,1,2,2,NORMAL,1,0,,1,
MemDao.load(String),shop.dao.MemDao,C,src/shop/dao/MemDao.java,25,1,1,0,LEAF,1,0,,0,[NOT_REACHED] no caller row was emitted
Audit.record(Main),shop.log.Audit,C,src/shop/log/Audit.java,6,1,2,1,NORMAL,1,0,,1,
Audit.write(Main),shop.log.Audit,C,src/shop/log/Audit.java,10,1,1,1,NORMAL,1,0,,1,
Audit.reset(Main),shop.log.Audit,C,src/shop/log/Audit.java,14,1,0,1,ENTRY_CANDIDATE,0,0,,0,[NOT_REACHED] no caller row was emitted
Notifier.send(String),shop.notify.Notifier,I,src/shop/notify/Notifier.java,4,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
Notifier.Mail.send(String),shop.notify.Notifier.Mail,C,src/shop/notify/Notifier.java,7,1,1,1,NORMAL,0,0,,0,[NOT_REACHED] no caller row was emitted
Notifier.Sms.send(String),shop.notify.Notifier.Sms,C,src/shop/notify/Notifier.java,13,1,2,1,NORMAL,0,0,,0,[NOT_REACHED] no caller row was emitted
Notifier.Alert.send(String),shop.notify.Notifier.Alert,C,src/shop/notify/Notifier.java,20,1,1,1,NORMAL,0,0,,0,[NOT_REACHED] no caller row was emitted
Notifier.Push.send(String),shop.notify.Notifier.Push,C,src/shop/notify/Notifier.java,26,1,1,0,LEAF,0,0,,0,[NOT_REACHED] no caller row was emitted
Notifier.Channel.send(String),shop.notify.Notifier.Channel,C,src/shop/notify/Notifier.java,33,1,1,2,NORMAL,0,0,,0,[NOT_REACHED] no caller row was emitted
Notifier.Format.plain(String),shop.notify.Notifier.Format,C,src/shop/notify/Notifier.java,39,1,3,1,NORMAL,0,0,,0,[NOT_REACHED] no caller row was emitted
Repo.save(Object),shop.repo.Repo,I,src/shop/repo/Repo.java,4,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
"Repo.save(Object,int)",shop.repo.Repo,I,src/shop/repo/Repo.java,6,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
UserRepo.save(User),shop.repo.UserRepo,C,src/shop/repo/UserRepo.java,5,1,1,1,NORMAL,1,0,,0,[NOT_REACHED] no caller row was emitted
"UserRepo.save(User,int)",shop.repo.UserRepo,C,src/shop/repo/UserRepo.java,10,1,2,0,LEAF,1,0,,1,
Hook.fire(),shop.task.Hook,I,src/shop/task/Hook.java,4,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
Task.exec(),shop.task.Task,I,src/shop/task/Task.java,4,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
Tasks.Cleanup.exec(),shop.task.Tasks.Cleanup,C,src/shop/task/Tasks.java,5,1,1,1,NORMAL,1,0,,0,[NOT_REACHED] no caller row was emitted
Tasks.Ticker.run(),shop.task.Tasks.Ticker,C,src/shop/task/Tasks.java,11,1,1,1,NORMAL,1,0,,0,[NOT_REACHED] no caller row was emitted
Tasks.runAll(),shop.task.Tasks,C,src/shop/task/Tasks.java,16,1,1,10,NORMAL,1,0,,1,
Tasks.run(Task),shop.task.Tasks,C,src/shop/task/Tasks.java,34,1,3,1,NORMAL,1,1,[UNEXPANDED:LAMBDA] implemented by a lambda/method reference,1,
Tasks.tick(Runnable),shop.task.Tasks,C,src/shop/task/Tasks.java,38,1,1,1,NORMAL,1,1,[UNEXPANDED:CHA] parameter (passed in from outside the method),1,
Tasks.step(String),shop.task.Tasks,C,src/shop/task/Tasks.java,42,1,2,0,LEAF,1,0,,1,
Tasks.flush(),shop.task.Tasks,C,src/shop/task/Tasks.java,45,1,2,0,LEAF,1,0,,1,
Tasks.sweep(),shop.task.Tasks,C,src/shop/task/Tasks.java,48,1,2,0,LEAF,1,0,,0,[NOT_REACHED] no caller row was emitted
Panel.render(),shop.view.Panel,C,src/shop/view/Panel.java,8,1,0,9,ENTRY_CANDIDATE,0,4,[UNEXPANDED:CHA] receiver unknown;[UNEXPANDED:CHA] return value (factory method etc.);[UNEXPANDED:CHA] local variable;[UNEXPANDED:CHA] type name (unbound method reference),0,[NOT_REACHED] no caller row was emitted
Panel.pick(),shop.view.Panel,C,src/shop/view/Panel.java,20,1,2,0,LEAF,0,0,,0,[NOT_REACHED] no caller row was emitted
Panel.log(String),shop.view.Panel,C,src/shop/view/Panel.java,24,1,1,0,LEAF,0,0,,0,[NOT_REACHED] no caller row was emitted
Shape.area(),shop.view.Shape,I,src/shop/view/Panel.java,33,0,0,0,ISOLATED,0,0,,0,[NOT_REACHED] no caller row was emitted
Dot.area(),shop.view.Dot,C,src/shop/view/Panel.java,37,1,5,0,LEAF,0,0,,0,[NOT_REACHED] no caller row was emitted
Box.area(),shop.view.Box,C,src/shop/view/Panel.java,43,1,4,0,LEAF,0,0,,0,[NOT_REACHED] no caller row was emitted
```

## 付録 D. 期待値の読み解き

出力が期待値と合わないとき、合わない行からここを引いて、該当する規則を特定する。`W<n>` は whole の `call-hierarchy.csv` の n 行目、`E<n>` は entry の `call-hierarchy.csv` の n 行目（どちらもヘッダが 1 行目）。この付録は期待値の説明であり、新しい規則は含まない。

### D.1 whole の `call-hierarchy.csv`

| 行 | 何が起きているか | 規則 |
|---|---|---|
| W2 | static フィールドの初期化子 `LIMIT = Settings.limit()` の呼び出し元は `Main.<clinit>`。`<clinit>` は誰からも呼ばれないので起点になり、起点の順では `shop.Main` の先頭（宣言行が型の行） | [EDGE-2] [DECL-4] [ROOT-1] [ORDER-2] |
| W3 | `main` の最初の辺は `new Main(...)`。コンストラクタは行にならないが、経路 `Main.main,Main.Main,…` には載る。インスタンスフィールドの初期化子 `label = Settings.label()`（15 行目）はコンストラクタの辺で、caller は `Main.<init>` | [EDGE-2] [EDGE-3] [WALK-5] [NAME-6] |
| W4 | `new DbDao()`。`DbDao` にコンストラクタの宣言は無いので暗黙のコンストラクタを合成し、そこから書かれていない `super()` で `BaseDao()` へ繋ぐ。`init()` は部分型が 2 つあっても上書きが無いので候補 1 件（`NO_OVERRIDE`） | [DECL-2] [EDGE-5] [SEL-5] |
| W5〜W6 | `new MemDao()` → `this("mem")` → `MemDao(String)` → 明示的な `super()`。フィールド初期化子 `new StringBuilder()` は、委譲していない `MemDao(String)` だけの辺で、`java.**` の除外で行にならない。`touch()` は `final` | [EDGE-1] [EDGE-2] [WALK-4] [SEL-1] |
| W7 | `m.run("a")`。`Main.run` を上書きする型は無い | [SEL-5] |
| W8〜W9 | `check` は `private`。自分自身を呼ぶ 37 行目は、行にはなるが注記を付けて止まる。36 行目の `id.isEmpty()`（`java.lang.String`）は除外で行にならない | [SEL-1] [WALK-2] [WALK-4] |
| W10〜W21 | `dao.find(id)`。宣言は本体の無い `Dao#find`。候補は `BaseDao.find`（`BaseDao` と `DbDao` が同じ本体に行き着くので 1 件にまとまる）と `MemDao.find`。2 件 ≤ 3 なので `CANDIDATE:CHA` で、候補ごとに先へ降りる。レシーバ `dao` はフィールド | [GRAPH-4] [SEL-3] [SEL-5] [WALK-3] [EDGE-8] [NOTE-2] |
| W11, W14 | `BaseDao.find` の中の `load(id)`（抽象メソッド）。候補は `DbDao.load`・`MemDao.load`。レシーバなしなので `own class (this)` | [SEL-5] [EDGE-8] |
| W12〜W13 | `DbDao.query` は `private` で自己再帰 | [SEL-1] [WALK-2] |
| W17 | `super.find(id)` は `STATIC_BOUND:SUPER` で `BaseDao.find` の 1 件 | [EDGE-1] [SEL-2] |
| W18〜W21 | `BaseDao.find` の下が、W11〜W14 と別の経路なのでもう一度出る（訪問済みで潰さない） | [WALK-2] |
| W22〜W34 | `dao.findOrEmpty(id)`。`default` メソッドを上書きする型が無いので `NO_OVERRIDE`。その中の `find(id)` は W10 と同じ候補で、由来は `own class (this)` | [SEL-3] [SEL-5] |
| W35 | `new Tasks().runAll()`。`runAll` の辺が `new Tasks()` の辺より先（前順）。`new Tasks()` は行にならない | [EDGE-3] [WALK-5] |
| W36〜W37 | `hook.fire()`。実装は匿名クラス `Tasks$1` の 1 件（`SINGLE_IMPL`）。匿名クラスの中の `step("hook")` の caller は `Tasks$1.fire` | [JDT-9] [NAME-1] [SEL-5] |
| W38 | ラムダ `later` の本体の `step("lambda")`（24 行目）。ラムダは行にも段にもならず、`Tasks.runAll` の直下に出る。caller は「囲むメソッド + ラムダの中の行」 | [LAM-2] [LAM-3] [WALK-6] |
| W39 | 入れ子のラムダ `inner` の本体の `flush()`（25 行目）も同じく畳まれる。26 行目の `undefinedHook()` は W87 | [LAM-2] [WALK-6] |
| W40〜W42 | `run(later)` → `task.exec()`。実装クラスは `Cleanup` の 1 つだが、`Task` を実装するラムダ・メソッド参照がソースにあるので `UNEXPANDED:LAMBDA`（先へは降りる）。入れ子の型は、caller では `Tasks$Cleanup`、ラベルでは `Tasks.Cleanup` | [FN-1] [ROW-3] [NOTE-1] [NAME-6] |
| W43〜W46 | `run(this::flush)`。`run` の辺が先で、メソッド参照の辺（W46。囲むメソッドから `Tasks.flush` への呼び出し）が後 | [EDGE-1] [EDGE-3] |
| W47〜W49 | `run(new Cleanup())`。`new Cleanup()` は行にならない | [WALK-5] |
| W50〜W52 | `tick(new Ticker())` → `r.run()`。宣言は JDK の `java.lang.Runnable#run()`。候補は「宣言そのもの（外部メソッドは本体ありとして扱う）」と `Ticker.run` の 2 件。前者は `java.**` の除外で行にならず、注記に `(1 excluded …)` が付く | [MODEL-1] [SEL-5] [NOTE-2] |
| W53〜W54 | `run` の中の `Audit.record(this)`。`shop.log.*` の除外で `Audit.record`・`Audit.write` は行にならないが、その先の `Main.onAudit` は出る。経路のセルは `Main.run` が `Audit.write` に置き換わり、caller は本物の呼び出し元 `Audit.write` | [WALK-4] [ROW-1] |
| W55〜W56 | `main` の中の `Audit.record(m)`。起点の段での素通しなので、先頭のセルは `Main.main` のまま、depth は 1 | [WALK-4] [ROW-2] |
| W57〜W61 | `direct` の `db.find("x")`。`db` の型 `DbDao` で候補を数え始めるので `MemDao.find` が入らず 1 件（`NO_OVERRIDE`）。その先の `load(id)` は経路に依らず 2 件のまま | [EDGE-7] [SEL-4] [SEL-6] |
| W62〜W64 | `repo.save(user)`。宣言は `Repo#save(java.lang.Object)`、実装は `UserRepo#save(shop.repo.User)`。キーの引数が違うが上書きの事実で繋がる（`SINGLE_IMPL`）。W63 の `save(item, 1)` はラベルが同じ `UserRepo.save` でも別のメソッドなので循環ではない（循環はキーで判定する） | [NAME-3] [OVR-1] [SEL-3] [WALK-2] |
| W65〜W69 | `n.send(...)`。候補 5 件 > 3 なので `UNEXPANDED:CHA`。行にするだけで先へ降りない。順は `Channel, Mail, Push, Sms, Alert`（名前順の全体整列ではない）。enum も実装型。式は 2 行にまたがるが、行は `send` の名前のある 55 | [GRAPH-4] [WALK-3] [JDT-9] [EDGE-1] |
| W70 | `node.getNodeName()`（56 行目）。外側の `send` の辺より後。JDK のメソッドで除外対象でもないので、行になり `[EXTERNAL]` が付く | [EDGE-3] [NOTE-1] |
| W71 | `clock.now()`。本体のある実装がソースに無い | [SEL-5] [ROW-3] |
| W72〜W73 | `Audit.reset` は除外対象だが起点になる | [ROOT-3] |
| W74 | `Panel.render` の `new Object() { … }`。匿名クラスのコンストラクタ `Panel$1.Panel$1` は行にならず、経路に載る。そのフィールド初期化子に書いたラムダは、囲むメソッドが匿名クラスの `<init>`（外側の `render` ではない）なので、本体の `log("deferred")` の caller は `Panel$1.<init>` と 10 行目になる | [LAM-3] [NAME-6] [EDGE-2] [WALK-5] [WALK-6] |
| W75〜W76 | `super.shape.area()`。宣言は本体の無い `Shape#area`、候補は `Box.area`・`Dot.area`。レシーバ `super.shape` は `SuperFieldAccess` なので、由来は FIELD ではなく OTHER（`receiver unknown`） | [EDGE-8] [SEL-5] [NOTE-2] |
| W77〜W79 | `pick().area()`。`area` の辺が先（由来は RETURN）で、`pick` の辺が後 | [EDGE-3] [EDGE-8] |
| W80〜W82 | `Shape local = pick(); local.area()`。由来は LOCAL | [EDGE-8] |
| W83〜W84 | `Shape::area`。メソッド参照は、囲むメソッド `render` からの呼び出しとして出る。由来は TYPE | [EDGE-1] [EDGE-8] |
| W85 | `new Dot().area()`。宣言は `Dot#area`。メソッドは `final` でないが、`Dot` が `final` クラスなので `NOT_OVERRIDABLE:FINAL_CLASS`。`new Dot()` は行にならない | [EDGE-6] [SEL-1] [WALK-5] |
| W86〜W87 | 型解決に失敗した呼び出し。`g.submit(label)`（型 `Gateway` が無い）と、ラムダの中の `undefinedHook()`（caller は囲むメソッド `runAll` と 26 行目）。走査の行の後ろに、ファイルの順で出る | [UNR-1] [UROW-1] [UROW-2] [UROW-3] |

行が無いことも期待値である。

- コンストラクタの行（`Main.Main` などが callee の行）は 1 つも無い（[WALK-5]）。
- `java.**`・`javax.**` の呼び出し先（`isEmpty`・`trim`・`name`・`StringBuilder` の生成）の行は無い（[WALK-4]）。
- `Notifier.Format.plain` の行は無い。`send` の候補を展開していないため（[WALK-3]）。
- 起点のうち `Main.broken`・`Settings.<init>`・`Audit.<init>`・`Notifier` の入れ子の型の暗黙のコンストラクタと `Channel.<clinit>`・`User.<init>`・`UserRepo.<init>`・`Box.<init>`・`Panel.<init>`・`Panel.<clinit>` は、辺が無いか、先がコンストラクタだけなので行を出さない。
- `Panel.<clinit>` は、初期化子の無い `static int created;` だけから合成される（辺は 1 本も無い）。行には現れないが、ログの `Collected:` のメソッド数と `Entry points:` に数えられる（[DECL-4]）。

### D.2 whole の `methods.csv`

| 行（method の列） | 何が起きているか | 規則 |
|---|---|---|
| 全体 | コンストラクタ・`<clinit>`・ラムダのノード・匿名クラスのメソッド（`Tasks$1.fire`）は載らない。並びはファイルの相対パス順（`src/shop/Clock.java` → `src/shop/Main.java` → … → `src/shop/dao/…` → … → `src/shop/view/Panel.java`。大文字が小文字より先）。1 つのファイルに型が複数あっても（`Panel.java`）、行は型ごとではなく宣言行の順 | [MCSV-2] [ORDER-3] |
| `"Main.store(Repo,User)"` | `,` を含むセルは `"` で囲む | [CSV-2] |
| `Main.main(String[])` | 出次数 5（`new Main`・`new DbDao`・`new MemDao`・`run`・`record`）。起点であるだけなので `inHierarchy` は 0 | [SEL-10] [MCSV-3] |
| `Main.run(String)` | 出次数 6。絞れなかった呼び出しは `dao.find` の 1 件（`dao.findOrEmpty` は 1 件に決まる） | [MCSV-4] |
| `BaseDao.find(String)` | 入次数 4: `Main.run:29` の候補、`MemDao.find:21` の `super`、`Dao.findOrEmpty:7` の候補、`Main.direct:46` | [SEL-9] |
| `BaseDao.load(String)`・`Dao.find(String)` | 入次数 0。呼び出しは候補の実装のほうに数える。本体が無いので起点にもならず、`reachable` も 0 | [SEL-9] [SEL-11] [ROOT-1] |
| `Clock.now()` | 入次数 1。実装が無い（`NO_IMPL`）ときの呼び出し先は宣言そのもの | [SEL-5] |
| `Audit.record(Main)`・`Audit.write(Main)` | 走査で除外されたので `[EXCLUDED]` | [MCSV-3] |
| `Notifier.Sms.send(String)` | 入次数 2: `n.send` の候補と、`Alert.send` の `super.send` | [SEL-9] |
| `Notifier.Format.plain(String)` | `reachable` は 1（上限を見ない）だが、行は出ていないので `[NOT_REACHED]` | [SEL-11] [MCSV-3] |
| `Tasks.runAll()` | 出次数 10: `new Hook(){}`・`hook.fire`・ラムダの生成・`run`・`run`・`this::flush`・`run`・`new Cleanup`・`tick`・`new Ticker`。ラムダの本体の呼び出しは数えない | [SEL-10] [LAM-2] |
| `Tasks.run(Task)` | `unresolvedCause` の文言は階層の注記より短い | [MCSV-4] |
| `Tasks.step(String)`・`Tasks.flush()` | 入次数 2。匿名クラスのメソッド・ラムダのノードからの辺も数える | [SEL-9] |
| `Panel.render()` | 出次数 9。絞れなかった呼び出しは 4 件で、理由は辺の順に `;` で並ぶ（レシーバの由来が 4 種類） | [SEL-10] [MCSV-4] |
| `Shape.area()` | 入次数も出次数も 0 で `ISOLATED`。呼び出しは候補の `Box.area`・`Dot.area` のほうに数える | [SEL-9] [MCSV-3] |
| `Dot.area()` | 入次数 5: 候補として 4 回と、`new Dot().area()` | [SEL-9] |

### D.3 entry の出力（`max.depth=3`、`expand.max.candidates=1`、`shop.log.*` を除外しない）

| 行 | 何が起きているか | 規則 |
|---|---|---|
| 起点 | `Main.main`、`UserRepo.<init>`（型のパターンは暗黙のコンストラクタにも当たる）、`UserRepo.save(User)`、`UserRepo.save(User,int)` の 4 件。この順 | [ROOT-2] [PAT-1] [ORDER-2] |
| E3, E4 | 深さが 3 に等しい行に `[UNEXPANDED:DEPTH]` が付く | [NOTE-1] |
| （無い行） | whole の W5 に当たる行（`MemDao() → MemDao(String) → BaseDao()` の下の `init()`）が無い。深さ 3 の段がコンストラクタで行にならず、その先に降りないため | [WALK-8] |
| E7 | 深さ 3 でも、循環の注記が深さの注記より優先される | [NOTE-1] |
| E8〜E9 | 候補 2 件 > 1 なので `UNEXPANDED:CHA`。先へ降りない | [WALK-3] [ROW-3] |
| E11〜E12 | 注記の前半と後半を ` / ` で繋ぐ | [NOTE-1] |
| E15〜E16 | ラムダの本体の行は、畳まれた先でも深さ 3 | [WALK-6] |
| E22〜E26 | この設定では `shop.log.*` を除外していないので、`Audit.record`・`Audit.write` が行になる | [WALK-4] |
| E27 | 起点 `UserRepo.save(User)` の行。`UserRepo.<init>` と `UserRepo.save(User,int)` は行を出さない | [ROOT-2] |
| E28〜E29 | 型解決に失敗した呼び出しは、起点から届かない場所（`Main.broken`）の分も出る | [UROW-1] |
| `methods.csv` | 1〜9 列目は whole と同じ。`reachable` は 4 つの起点から数え直す。`unresolvedCause` は `[CANDIDATE:CHA]` が `[UNEXPANDED:CHA]` に変わる | [SEL-11] [MCSV-4] |

### D.4 ログの数字

| ログ | 内訳 |
|---|---|
| `Collected: 30 types / 89 methods / 78 edges` | 型 30 = 最上位の型 20（`Panel.java` に 5 つ）+ 入れ子の型 8（`Notifier` の 6、`Tasks` の 2）+ 匿名クラス 2。メソッド 89 の内訳は §10 |
| `Entry points: 21`（whole） | `Main.<clinit>`・`main`・`direct`・`store`・`broadcast`・`stamp`・`broken`、`Settings.<init>`、`Audit.<init>`・`Audit.reset`、`Notifier.Alert.<init>`・`Notifier.Channel.<clinit>`・`Notifier.Format.<init>`・`Notifier.Mail.<init>`・`Notifier.Push.<init>`、`User.<init>`、`UserRepo.<init>`、`Box.<init>`、`Panel.<init>`・`Panel.<clinit>`・`Panel.render` |
| `methods=52 entryCandidates=7 isolated=9 leaves=15 unreached=8 notInHierarchyCsv=19 withUnresolvedCalls=8 (24 constructors and 7 lambda / static initializer / anonymous class methods are not written)`（whole） | `methods.csv` の集計。entry では `unreached=27 notInHierarchyCsv=35` で、ほかは同じ |
| `[WARN] 1 call site(s) to 1 method(s) have more than 3 …`（whole） | `Main.broadcast` の `n.send`。続く行は `shop.notify.Notifier.send(java.lang.String) (5 candidates, 1 call site(s))` |
| `[WARN] 2 call site(s) to 1 method(s) have more than 1 …`（entry） | `Main.run:29` と `Dao.findOrEmpty:7`。どちらも宣言上の呼び出し先は `Dao#find`。続く行は `shop.dao.Dao.find(java.lang.String) (2 candidates, 2 call site(s))` |

## 付録 E. 検査データのハッシュ

付録 A〜C の 22 ファイルの SHA-256。作るリポジトリのルートで `sha256sum -c test/regression/SHA256SUMS` を実行すると照合できる（`sha256sum` が無い環境では同等の手段で確かめる）。一致しないファイルは、切り出し・書き写しをやり直す。

### `test/regression/SHA256SUMS`

```text
392b6fd64381f2721914bd1a748cc1fdb3c9270abf05e4dec23dc8b9770fa74f  test/demo/src/shop/Clock.java
4ea6c92ba44c17db709cf738763f88d0bca6dfe72e2a27f86e2bcffda74b206f  test/demo/src/shop/Main.java
80e4ad9daa5b2abce2ac98b8d5421bf8357d044c316dc6e389cc7a19d643d62f  test/demo/src/shop/Settings.java
de12374038560a025e6fd407f1d6f43376fe93e6d20662a86e1ccdb7fd59a114  test/demo/src/shop/dao/BaseDao.java
bd14e260c7ad8f931177a913962bd1ddb5f364d395add5b4a50c75a93973a462  test/demo/src/shop/dao/Dao.java
410f866c725fecfe5bca73a87236cc5776733bb7a6e5f786bfc7795056310b56  test/demo/src/shop/dao/DbDao.java
edc2f9e087b766a605c56f60b2d6397d4f017429fb88c30082f349952f9dc5cb  test/demo/src/shop/dao/MemDao.java
d06dbf95542ab04a5965c4efa82825b2354e0979c4e0e6aa28abab43f6d587c9  test/demo/src/shop/log/Audit.java
daf65d47c201569855b71f90f11e6fbd0d7d372d416987942c9240d5c88ff862  test/demo/src/shop/notify/Notifier.java
135c80a5e785af819670193b11075ad51a702d02609640303ee0367524ad61ae  test/demo/src/shop/repo/Repo.java
5dd4e77f8ad4e202b5e9fdc8ce2d6c76be5515813091d724ff62a1efef92cb8a  test/demo/src/shop/repo/User.java
fc879417e9d4a699c46400c2e89f640637defdbb424f0c5288822b06f418aa02  test/demo/src/shop/repo/UserRepo.java
59e2f7b623f33b9ecb54e23ecaeda620b29ed1509ad02cf09b2d3b411796ed46  test/demo/src/shop/task/Hook.java
83106732953629cc710dfa8903d8543c7e907c49c198f53f6e52e2a47636224c  test/demo/src/shop/task/Task.java
051e17d11e4bea17e0df4603435aef80d89dc1f8e9d5eee210d94ae2435b9282  test/demo/src/shop/task/Tasks.java
0a47a155ee5e1b25ed1cbf2bfd7f48b642fc1c138810203eeaab289245668dc5  test/demo/src/shop/view/Panel.java
26694a0c38e93e6d5411e7595c06e043388e2506b2de9c10da485591a3c69060  test/regression/whole/jche.properties
f326168d66ddf26d5e65288c7c4b3a6c2aba38604bbca83fc45e8fc5048711b8  test/regression/entry/jche.properties
8a76f549a74fe098aa27a148dc54e9638fccadda0388f94dc75c7e78943f3313  test/regression/whole/expected/call-hierarchy.csv
65600837a564f69f716535251c2a61a3c91a9d7fc1ccae4d14f41bb2a7ab9472  test/regression/whole/expected/methods.csv
23e896e9a678bee25e9bec3d510d604278f6db54c6b4de079878a4fb713cb1c3  test/regression/entry/expected/call-hierarchy.csv
f38139b3514ad380fb96a679dccabee062a9c0966e19269c10141100d1f894d2  test/regression/entry/expected/methods.csv
```

## 最後に

- 着手は §10 の M1 から。付録のファイルを切り出してハッシュを確かめ、骨組みを動かす。
- 各段階で実際にビルドして実行し、「確認」が通ってから次へ進む。一度に全部を書いてから初めて動かす、という進め方はしない。
- 出力が期待値と合わないときは、合わない行 → 付録 D → 該当する規則 → 実装、の順に見る。期待値と検査データは直さない。
- この文書に無いことは §2 の原則で決め、決めたことを最終報告に書く。§3.2 の機能は足さない。
- 終える前に §12 の「完了の定義」を 1 つずつ確かめ、最終報告を書く。
