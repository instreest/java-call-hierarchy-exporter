# インスタンス解析条件を外から与える（プラグイン）

ソースを読むだけでは具象クラスが決まらない呼び出しを、外から与えた条件で 1 件に絞る仕組み。
設計上の判断と実装時に迷った点は
[instance-analysis-plugin-qa.md](instance-analysis-plugin-qa.md) にある。

> **対応表を並べるだけで済むなら、拡張を読み込ませる必要はありません。**
> ライブラリ呼び出し規則に 1 行書けば同じことができます
> （[library-call-rules.md の「C. 具象クラスを1件に絞る」](library-call-rules.md#c-具象クラスを1件に絞る)）。
>
> ```
> jp.co.xxx.dao.UserDao            => jp.co.xxx.dao.UserDaoImpl   # DI で注入されるフィールド
> jp.co.xxx.DaoFactory#get("USER") => jp.co.xxx.dao.UserDaoImpl   # ファクトリのキー
> ```
>
> ここで説明するのは、同梱の拡張（対応表）で条件を与える方法です。**自分で Java を書いた拡張は読み込めません**
> （以前の `plugin.folders` は廃止しました。[2 節](#2-自分で書いた拡張は読み込めない)）。

DI コンテナで注入されるフィールドや、キーで実装を切り替えるファクトリメソッドは、ソースを読むだけでは
具象クラスが決まりません。既定ではインターフェースの実装を全部候補に挙げる（CHA）ため、
呼び出し階層が実装の数だけ枝分かれします。解決の条件を外から与えると、1 件に絞れます。

Spring の `@Autowired` などは注釈から自動で解決するので、設定は要りません
（[spring-di-qa.md](spring-di-qa.md)）。ここで扱うのは、**注釈からは分からない**もの
── XML や独自形式の DI 設定ファイル、キーで実装を切り替えるファクトリ、社内フレームワークの仕掛けです。
拡張は Spring の判定より先に効くので、自動の解決を上書きすることもできます。

拡張が動くのは**グラフを組み立てるとき 1 回だけ**です。ソースを読み直さないので、
拡張を足しても外しても**キャッシュは捨てられません**（ライブラリ呼び出し規則と同じ性質）。

判断の材料（証拠＝`Hint`）は、ツールがデータフローから読んで拡張へ渡します。
ファクトリに渡されたキーを拾うための設定は要りません。

| `kind` | いつ付くか | `value` の例 |
| --- | --- | --- |
| `FACTORY` | レシーバがファクトリの戻り値のとき | `jp.co.xxx.DaoFactory#get` |
| `FACTORY_KEY` | 文字列を渡しているとき（コンパイル時定数は値まで評価） | `USER_DAO` |
| `FACTORY_CONST` | 列挙定数を渡しているとき | `jp.co.app.Kind.USER` |
| `FACTORY_CLASS` | `Class` リテラルを渡しているとき | `jp.co.xxx.dao.UserDao` |

## 1. 対応表を書くだけで済ませる（同梱の実装を使う）

多くの場合、条件は「この宣言型（またはこの証拠）のときは、この具象クラス」という対応表に落ちます。
その形なら Java を書く必要はありません。

```properties
# config/jche.properties
resolver.candidate.providers=jche.builtin.TypeMappingProvider
plugin.mapping.files=mapping.properties
```

```properties
# config/mapping.properties（UTF-8）
# 宣言型 -> 具象型（DI 設定から機械的に書き出せる形）
jp.co.xxx.dao.UserDao = jp.co.xxx.dao.UserDaoImpl
# 証拠 -> 具象型（区切りは @。properties では : と = が区切り文字なので使えない）
FACTORY_KEY@USER_DAO = jp.co.xxx.dao.UserDaoImpl
FACTORY_CLASS@jp.co.xxx.dao.UserDao = jp.co.xxx.dao.UserDaoImpl
```

## 2. 自分で書いた拡張は読み込めない

以前は `plugin.folders` のフォルダに置いた `.java` を実行時にコンパイルして（`.class` / `.jar` はそのまま）読み込み、
`jche.extension.TypeCandidateProvider` を実装した自前の拡張を動かせました。**この仕組みは廃止しました。**
フォルダに思ってもみないコードが紛れ込むと、解析を動かす環境（ビルド環境）でそれが動いてしまうからです。
読み込むのはツールに同梱の実装（`jche.builtin.*`）だけで、条件は設定ファイル（対応表・ライブラリ呼び出し規則）で与えます
（経緯は [plugin-folders-removal-qa.md](plugin-folders-removal-qa.md)）。

- 設定ファイルに値のある `plugin.folders` が残っていると、**読まなかったことを警告します**（`warnings.txt` に載ります）。
  そのフォルダの拡張を `resolver.candidate.providers` に書いていれば、読み込みの失敗も警告に出ます。
  解析は止まらず、拡張で絞っていた呼び出しは CHA の候補に戻ります（呼び出しは落ちません）。行を消してください
- 空欄の `plugin.folders=`（以前のひな形の写し）は、何も言わずに読み飛ばします
- 自前の拡張で書いていた条件のうち、**キーや宣言型を並べられるもの**は対応表（1 節）か
  [ライブラリ呼び出し規則](library-call-rules.md#c-具象クラスを1件に絞る)に書き直せます
- **キーからクラス名を算出する規則**は、ライブラリ呼び出し規則の
  [算出の行](library-call-rules.md#キーから型名を組み立てる算出の行)で書けます（`Factory#get("*") => jp.co.app.impl.{Key}Service`）
- **独自形式の DI 設定ファイルを読む**ことはできません。対応表やライブラリ呼び出し規則の行を**ツールの外で生成して**
  置きます（たとえば DI 設定ファイルから対応表を書き出すスクリプト）

同梱の拡張について:

- 具象クラスを拡張が決めた行は、`call-hierarchy.csv` の `resolved-by` 列が `RESOLVED:<ラベル>`（同梱の実装なら `MAPPING`）になります
- 対応表の右辺の型名は **単純名でもかまいません**（`UserDaoImpl`）。解析対象で 1 件に定まるときだけ使い、複数の型に当たるときは使わずに警告に出します
- **拡張はキャッシュに何も書きません。** 足しても外しても全件解析し直しにはなりません
- 対応表のどの行が引かれたかは、解析の最後に実行ログへ出ます（下記「効いているかを確かめる」）
- **ソースを読みながら独自の証拠を拾う差し込み口はありません。** 解析器が読み取るもの自体を
  増やしたいときは、ツールのソース（`jche.graph.FactoryCalls`）に手を入れます
  （理由は [instance-analysis-plugin-qa.md の Q28](instance-analysis-plugin-qa.md)）

## 3. 例: 文字列連結でクラス名を組み立てるファクトリ

次のように、キーからクラス名を**算出**するファクトリは、対応表かライブラリ呼び出し規則の算出の行に向く典型です。
文字列の連結や加工は静的解析では追えないため（[static-analysis-limits.md](static-analysis-limits.md)）、
既定では候補が実装の数だけ並びます。

```java
// 解析対象のプロジェクト側
public final class ServiceFactory {

    private static final Map<String, Service> POOL = new HashMap<>();

    public static Service get(String key) {
        String fqn = "jp.co.app.impl." + capitalize(key) + "Service";
        Service cached = POOL.get(fqn);
        if (cached != null) {
            return cached;
        }
        Service created = (Service) Class.forName(fqn).getDeclaredConstructor().newInstance();
        POOL.put(fqn, created);
        return created;
    }
}
```

```java
public void run() {
    Service s = ServiceFactory.get("user");
    s.execute();

    ServiceFactory.get("order").execute();
}
```

拡張なしで解析すると、`execute()` の呼び出しは絞れず、その先（`UserService.audit` など）へも降りません。

```csv
at jp.co.app.Main.run(Main.java:6),OrderService.execute,Main.run,OrderService.execute,[UNEXPANDED:CHA] 2 candidates: local variable
at jp.co.app.Main.run(Main.java:6),UserService.execute,Main.run,UserService.execute,[UNEXPANDED:CHA] 2 candidates: local variable
at jp.co.app.Main.run(Main.java:8),OrderService.execute,Main.run,OrderService.execute,[UNEXPANDED:CHA] 2 candidates: return value (factory method etc.)
at jp.co.app.Main.run(Main.java:8),UserService.execute,Main.run,UserService.execute,[UNEXPANDED:CHA] 2 candidates: return value (factory method etc.)
```

どちらの手段でも、**キーの採取はツールがやります**。`get("user")` の実引数はデータフローの
値グラフに載っているので、その戻り値を受けている変数（変数に受けずにそのまま呼ぶ形なら式そのもの）
から辿れます。**算出後の FQN ではなく、呼び出し箇所に書かれている生のキー**が証拠になるので、
解析器が文字列演算を再現する必要はありません。

### 3a. 対応表に書く

キーを対応表に並べます。

```properties
# jche.properties
resolver.candidate.providers=jche.builtin.TypeMappingProvider
plugin.mapping.files=mapping.properties
```

```properties
# mapping.properties
FACTORY_KEY@user  = jp.co.app.impl.UserService
FACTORY_KEY@order = jp.co.app.impl.OrderService
```

```csv
at jp.co.app.Main.run(Main.java:6),UserService.execute,RESOLVED:MAPPING,1,Main.run,UserService.execute
at jp.co.app.impl.UserService.execute(UserService.java:8),UserService.audit,Main.run,UserService.execute,UserService.audit
at jp.co.app.Main.run(Main.java:8),OrderService.execute,RESOLVED:MAPPING,1,Main.run,OrderService.execute
at jp.co.app.impl.OrderService.execute(OrderService.java:8),OrderService.settle,Main.run,OrderService.execute,OrderService.settle
```

1件に確定し、そこから先（`audit` / `settle`）へも降りるようになります。

### 拡張に渡る証拠（`Hint`）

拡張が受け取る証拠には、次の 4 つがツールから自動で入ります
（レシーバがファクトリメソッドの戻り値だった場合）。対応表の左辺（`FACTORY_KEY@user` など）はこれと突き合わせます。

| `kind` | `value` | 例 |
|---|---|---|
| `Hint.KIND_FACTORY`（`"FACTORY"`） | ファクトリのメソッド（`型FQN#メソッド名`）。実装が親クラスにあるときは**ソースに書いた型**と**宣言元の型**の両方が入る | `jp.co.app.ChildFactory#pick` と `jp.co.app.BaseFactory#pick` |
| `Hint.KIND_FACTORY_KEY`（`"FACTORY_KEY"`） | 渡された文字列のキー（定数は値まで評価済み） | `user` |
| `Hint.KIND_FACTORY_CONST`（`"FACTORY_CONST"`） | 渡された列挙定数 | `jp.co.app.Kind.USER` |
| `Hint.KIND_FACTORY_CLASS`（`"FACTORY_CLASS"`） | 渡された `Class` リテラル（値は型の FQN） | `jp.co.app.UserDao` |

同一メソッド内で `new` された型（`NEW`）も同じリストに並びます（本体が解決に使う組み込みの証拠）。

どの形をキーとして読むかを決めているのは `jche.graph.FactoryCalls#readsOf` の 1 か所だけです。
解析対象の書き方に合わせて増やしたいときは、そこに足します（[Q28](instance-analysis-plugin-qa.md)）。

キーが**呼び出し元から引数で渡ってくる**形は、経路が分かって初めて値が決まります。その場合、
拡張は**経路ごとにもう一度尋ねられ**、そのときの証拠には経路から分かったキーが入ります。

```java
void run()            { helper("USER_DAO"); }        // ← 呼び出し元では決まっている
void helper(String k) { Factory.get(k).find(); }     // ← run から辿った経路では届く
```

ただし、**既に 1 件に絞れている呼び出しではやり直しません**（先に決めた答えを経路ごとに覆さないため）。

### 3b. キーが多すぎて並べたくないとき

算出規則（`"jp.co.app.impl." + capitalize(key) + "Service"`）そのものを、ライブラリ呼び出し規則の 1 行で書けます。
対応表（同梱の拡張）ではなく `call.rules.files` の表に書きます。

```properties
# jche.properties
call.rules.files=call-rules.txt
```

```
# call-rules.txt
jp.co.app.ServiceFactory#get("*") => jp.co.app.impl.{Key}Service
```

```csv
at jp.co.app.Main.run(Main.java:6),UserService.execute,RESOLVED:CALL_RULE,1,Main.run,UserService.execute
at jp.co.app.Main.run(Main.java:8),OrderService.execute,RESOLVED:CALL_RULE,1,Main.run,OrderService.execute
```

書ける印と決まりごとは
[library-call-rules.md の「キーから型名を組み立てる（算出の行）」](library-call-rules.md#キーから型名を組み立てる算出の行)にあります。
以前はこの規則を自前の拡張に Java で書いていましたが、自前の拡張は読み込めなくなりました
（[2 節](#2-自分で書いた拡張は読み込めない)）。

### 3c. 書くときの注意

- **右辺の FQN は具象クラスでかまいません。** そのメソッドを自分では宣言せず親から継承している型
  （`class ReportService extends AbstractService {}`）を書いても、本体を持つ親の宣言まで辿って
  解決します。`call-hierarchy.csv` には実際に動く実装（この例では `AbstractService.execute`）が出ます
- **候補を1件も採用できないときは警告が出ます。** その型にも親にもそのシグネチャの本体が無い場合
  （FQN の打ち間違い、解析対象外の型、シグネチャ違い）です。候補を落として CHA に戻るだけなので
  呼び出しは漏れませんが、対応表が効いていないことに気づけるよう実行ログに1回出します
- **キーを定数で渡している場合**（`get(Keys.USER)`）、コンパイル時定数なら**値まで評価されたもの**が
  `FACTORY_KEY` に入ります（`static final String USER = "user"` なら `user`）。列挙定数は評価できないので、
  `FACTORY_CONST` に**定数の FQN**（`jp.co.app.Kind.USER`）が入ります
- **`Class` リテラルを渡している場合**（`getDao(UserDao.class)`）は `FACTORY_CLASS` に**型の FQN**が入ります
- **同じ変数に複数のファクトリから代入されると、その変数を使う呼び出しには証拠が複数付きます。**
  右辺に複数の型を書いた（または複数の証拠が当たった）呼び出しは「絞れていない」扱いになり、候補の数が
  `expand.max.candidates`（既定 3）以下なら `[CANDIDATE:CHA] N candidates` として候補ごとに展開され、
  超えると `[UNEXPANDED:CHA] N candidates` になってその先へは降りません
- `resolver.candidate.providers` に複数書いた場合は、**先に候補を返した拡張が勝ちます**

---

## 効いているかを確かめる

対応表もライブラリ呼び出し規則と同じで、左辺を間違えても実行時は「引かれない」だけで出力は黙って元のままです。
同梱の `TypeMappingProvider` は、解析の最後にどの行が引かれたかを実行ログに出します。

```
[plugin] TypeMappingProvider: 対応表の適用 4/5 行
[WARN] 対応表で一度も引かれなかった行が 1 件あります。左辺の綴り違いか、その呼び出しが先の段（実装が1つ・その場で new 等）で既に絞れている可能性があります:
    FACTORY_KEY@NO_SUCH_KEY
```

引かれなかった原因は 2 つあり、どちらかは機械的に決められないので両方を挙げています。

| 原因 | どうするか |
|---|---|
| 左辺の綴り違い（証拠の種別・キー・宣言型の FQN） | 直す。証拠のキーは `plugin.factory.hint.kind` の値と `@` でつないだ形（既定 `FACTORY_KEY@<キー>`） |
| その呼び出しが[段1・段2](static-analysis-limits.md#9-解決の段具象クラスをどの順に決めるか)で既に絞れていて、拡張まで来ていない | そのままでよい。対応表を書く前から 1 件に絞れていたということ |

キャッシュを再利用した実行でも拡張は必ず動くので、報告の件数は実行のたびに同じ意味になります。
