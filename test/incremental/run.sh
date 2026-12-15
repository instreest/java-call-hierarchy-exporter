#!/usr/bin/env bash
# キャッシュの健全性の検査。「ソースを書き換えたあとの差分更新の結果」と「キャッシュを消してからの
# 全件解析の結果」が一致すること、および壊れた・古いキャッシュを再利用しないことを見る。
#
#   bash test/incremental/run.sh
#   JCHE_CP="build/classes:依存jar..." bash test/incremental/run.sh   # コンパイル済みの classpath を使う
#   bash test/incremental/run.sh --shard 2/4                        # 節を 4 つに割った 2 つ目だけ（CI が並列に回す。下記）
#   bash test/incremental/run.sh --list                             # 節の番号・見出しと、その中のケースの一覧（何も動かさない）
#   bash test/incremental/run.sh --only '祖父母の型'                 # 見出しかケースの名前が正規表現に当たる節だけ
#   bash test/incremental/run.sh --section 3,17                     # 番号で選んだ節だけ
#   bash test/incremental/run.sh --jobs 4                           # 節を 4 つに割って手元で並列に回す（--shard 1/4 … 4/4）
#
# 期待出力（expected*/）は持たない。同じソースに対する 2 通りの解析が一致するかだけを見るので、
# 期待値の更新が要らず、「差分更新だけ結果が違う」という取りこぼしをそのまま検出できる。
#
# 見るもの:
#   1) call-hierarchy.csv / methods.csv が一致すること
#   2) キャッシュファイル（analysis-cache.tsv）の中身が一致すること
#      （ブロックの並びは差分更新で変わるので、ブロックをパスの順に並べ替えて比較。ブロックの中の行の
#      並びは保つ。記号・ノードの番号はブロックの中だけで通じるので、行を全部並べ替えると比較にならない）。
#      CSV に出ない事実（注釈の値など）の取りこぼしはここで捕まる
#   3) 書き換えで事実が実際に変わっていること（何も変わらない編集だと 1) 2) が素通りしてしまう）
#   5) 定数の値が変わっていない書き換えでは、連鎖して余計に解析し直さないこと
#   6) 事実の作り方が変わったとき（文字コード）と、キャッシュが壊れているときは、
#      中途半端に再利用せず全件解析し直すこと。1 ブロックだけが壊れていれば、全件ではなくそのファイル（と、
#      そのファイルの型を使うファイル）だけを解析し直すこと
#   7) 中断した前回の実行が残した一時ファイルから、解析済みのぶんを引き継ぐこと
#      （検査値の合わないブロックは引き継がず、そのファイルだけを解析し直すこと）
#   8) 以前の形式が残した dataflow-cache.tsv を消すこと
#   9) 同じ行に並ぶ宣言（1 行に書いたメソッド、同じ行のラムダ）の前後が、ID の振られ方（キャッシュ上の
#      ブロックの並び）によらず、ファイルの中の宣言の順番になること
#  10) 何も変わっていなければキャッシュを書き直さないこと（ファイルそのもの＝inode と更新時刻が変わらない）。
#      書き手の書くとおりの形でない（CRLF に変換された）キャッシュは、再利用しつつ書き直して形を戻すこと
#  11) どの実行のあとも、キャッシュのフォルダに一時ファイル（*.tmp・*.partial。依存の索引・エッジの記録・
#      型解決に失敗した呼び出しの行を含む）が残らないこと。前の実行が残したもの（SIGKILL・停電）は、次の実行の
#      最初に消すこと。強制終了（SIGTERM）のときは JVM の終了フックが消すこと。どちらでも、中断からの引き継ぎに
#      使うキャッシュ本体の一時ファイル（analysis-cache.tsv.tmp）は消さずに引き継ぐこと
#  12) JDT に一緒に渡すファイル（バッチ）の組み方に事実が依らないこと（JDT が途中で止まったあとの経路・名前の違う
#      ファイルの型・jar が参照するソースの入れ子の型・ソースのモジュールの import。CallEdgeExtractor#analyzeBatch）
#   4) キャッシュの行が壊れていないこと（行頭が既知の種別で、F 行の次は必ず I 行。ブロックの中の行が
#      決まった順に並ぶこと。記号（S 行）とノード（N 行）の番号がブロックの中で 0 から詰まっていて、
#      参照がブロックに収まること）
#
# 解析対象は src/ を work/ に複製したもので、書き換えるのは複製だけ（作業ツリーは汚さない）。
# ツール本体は javac でコンパイルし、jbang が用意した JDK 25 と JDT の jar で動かす
# （test/dataflow/run.sh・test/conditions/run.sh と同じ経路）。
#
# 節と分割実行（--shard K/N）:
#   ケースは節に分かれている（`if section "見出し"; then … fi` で囲んだ範囲。見出しは下の # --- の区切りに合わせてあり、
#   長い区切りは途中で割っている）。節の中のケースは前のケースの結果を使うことがある（解析し直した件数を比べる、
#   同じ題材の jar を使う）が、節どうしは独立で、どの節も work/・.cache・out を作り直してから始める。
#   --shard K/N を付けると、節を現れる順に 1 から数えて (番号 - 1) % N == K - 1 の節だけを動かす。1 ケースが本体の
#   起動 3 回（全件解析 → 差分更新 → 全件解析）で 100 件を超えるので、直列だと 9 分近くかかる。CI はこれで 4 つの
#   ジョブに分けて並列に回す（.github/workflows/smoke.yml の incremental ジョブ）。節の中の順・比較は 1 本で回すときと
#   同じで、変わるのは「どの節を動かすか」だけ。どの節を動かし、どの節を飛ばしたかは「-- 節 n:」の行に出すので、
#   全シャードの出力を合わせれば全部の節が 1 回ずつ動いたことを追える。
#   節をまたいで使う関数（jfile・jsrc・lib_jar・integrity_run など）と、節のあとでも参照する変数は囲みの外に置く
#   （囲みの中で定義すると、その節を飛ばしたシャードで未定義になる）。節を足すときはこの決まりに従う。
#
# 1 つの節だけを回す（--only / --section / --list）:
#   失敗を調べるとき・ケースを足すときに、全部（直列で 9 分ほど）を回さずに済ませるための口。選ぶ単位は節で、節の中は
#   いつもと同じ順で全部動かす（節の中のケースは前のケースの結果を使うことがあるので、ケース 1 つだけは切り出さない）。
#   --only は正規表現（grep -E）を節の見出しと、その節の中のケースの名前（case_of などの最初の引数）に当てる。
#   ケースの名前はこのファイルの文面から拾う（--list で見える）。関数の中で組み立てる名前（"… （$1）" など）は
#   拾えないので、その節は見出しか --section の番号で選ぶ。失敗した実行の最後に、失敗した節の番号と回し直すコマンドを出す。
#
# 作業フォルダ（runs/）:
#   題材（src/・tools/・jarorder/・jche.properties）を runs/<実行の名前>/ に複製し、その中で動かす。作業ファイル
#   （work/・.cache/・out/・*.tsv・各ケースの作業フォルダ）はすべてそこにでき、test/incremental 直下は汚さない。
#   実行の名前は all（全部）・shard-K-of-N・only のどれかで、環境変数 JCHE_INC_RUN で変えられる。名前が違えば
#   同時に回せる（--jobs はこれを使う）。実行の最初に同じ名前のフォルダを消して作り直し、終わっても残す（調べるため）。
#   case_of のケースが失敗したら、次のケースが消す前に、その時点の作業ファイルを runs/<名前>/failed/<節の中の通し番号>/ に
#   複製する（work/・.cache/・out/・out.log・inc.log・base.tsv・inc.tsv・full.tsv）。
set -uo pipefail
cd "$(dirname "$0")"
# 文言の言語を固定する（既定は英語。固定しないと実行環境のロケールでログの文言が変わる）
export JCHE_LANG=en
ROOT=$(cd ../.. && pwd)
fail=0

HERE=$PWD
SELF=$HERE/run.sh
usage() {
    echo "使い方: bash test/incremental/run.sh [--shard K/N | --jobs N | --only 正規表現 | --section 番号[,番号…] | --list]"
    exit 2
}

# 節の番号・見出しと、その中のケースの名前を、このファイルの文面から拾う。1 行に「番号<TAB>S<TAB>見出し」か
# 「番号<TAB>C<TAB>ケースの名前」。節は `if section "見出し"; then` の行、ケースは `…case… "名前"` で始まる行
# （case_of・batch_case・shape_case など。行頭の字下げは可）。関数の中で組み立てる名前は拾えない
section_index() {
    awk '
        function quoted(line,    s, i) {
            s = substr(line, index(line, "\"") + 1)
            i = match(s, /"([ ;\\]|$)/)
            return (i > 0) ? substr(s, 1, i - 1) : s
        }
        /^if section "/ { n++; inside = 1; print n "\tS\t" quoted($0); next }
        /^fi   # -- / { inside = 0; next }
        inside && /^[ \t]*[a-z_]*case[a-z_]*[ \t]+"/ { print n "\tC\t" quoted($0) }
    ' "$SELF"
}

SHARD_K=1; SHARD_N=1; JOBS=0; ONLY=; SECTION_LIST=; MODE=all
case "${1:-}" in
    "") ;;
    --shard)
        if [[ ! "${2:-}" =~ ^([1-9][0-9]*)/([1-9][0-9]*)$ ]] || [ "${BASH_REMATCH[1]}" -gt "${BASH_REMATCH[2]}" ]; then
            echo "--shard K/N は 1 <= K <= N で指定します"; usage
        fi
        SHARD_K=${BASH_REMATCH[1]}; SHARD_N=${BASH_REMATCH[2]}; MODE=shard ;;
    --jobs)
        if [[ ! "${2:-}" =~ ^[1-9][0-9]*$ ]]; then echo "--jobs N は 1 以上の数で指定します"; usage; fi
        JOBS=$2; MODE=jobs ;;
    --only)
        if [ -z "${2:-}" ]; then echo "--only には正規表現を指定します"; usage; fi
        ONLY=$2; MODE=only ;;
    --section)
        if [[ ! "${2:-}" =~ ^[1-9][0-9]*(,[1-9][0-9]*)*$ ]]; then echo "--section には節の番号をカンマ区切りで指定します"; usage; fi
        SECTION_LIST=$2; MODE=only ;;
    --list)
        section_index | awk -F'\t' '$2 == "S" { printf "節 %s: %s\n", $1, $3 } $2 == "C" { printf "        %s\n", $3 }'
        exit 0 ;;
    *) usage ;;
esac
[ $# -le 2 ] || usage

# --only / --section で動かす節の番号（前後を空白で囲んだ並び）。空なら絞らない
SELECTED=
if [ -n "$ONLY" ]; then
    SELECTED=" $(section_index | awk -F'\t' -v re="$ONLY" '$3 ~ re { print $1 }' | sort -un | paste -sd' ') "
    if [ "$SELECTED" = "  " ]; then
        echo "--only '$ONLY' に当たる節・ケースがありません（一覧は --list）"; exit 2
    fi
elif [ -n "$SECTION_LIST" ]; then
    SELECTED=" ${SECTION_LIST//,/ } "
    TOTAL_SECTIONS=$(section_index | awk -F'\t' '$2 == "S"' | wc -l)
    for n in $SELECTED; do
        if [ "$n" -gt "$TOTAL_SECTIONS" ]; then echo "--section $n: 節は $TOTAL_SECTIONS 個です（一覧は --list）"; exit 2; fi
    done
fi

SECTION_NO=0; SECTIONS_RUN=0
# 失敗した節の番号と見出し。fail は 0 / 1 の旗なので、節の始めにいったん 0 に戻して節の中の失敗を見分け、
# 節の終わり（次の section の呼び出しか、ファイルの末尾）で元の値と合わせる。fail を読むのはファイルの末尾だけ
FAILED_SECTIONS=(); CUR_SECTION=; FAIL_BEFORE_SECTION=0
close_section() {
    if [ -n "$CUR_SECTION" ] && [ $fail != 0 ]; then
        FAILED_SECTIONS+=("$CUR_SECTION")
    fi
    [ $FAIL_BEFORE_SECTION = 0 ] || fail=1
    CUR_SECTION=
}
section() {   # $1=見出し。この節をこの実行で動かすなら 0 を返す（if section "見出し"; then … fi で囲む）
    close_section
    SECTION_NO=$((SECTION_NO + 1))
    if [ -n "$SELECTED" ]; then
        # 選ばなかった節は 1 行も出さない（49 行の「飛ばす」に、動かした節の結果が埋もれる）
        case "$SELECTED" in *" $SECTION_NO "*) ;; *) return 1 ;; esac
    elif [ $(( (SECTION_NO - 1) % SHARD_N )) != $((SHARD_K - 1)) ]; then
        echo "-- 節 $SECTION_NO: $1（シャード $SHARD_K/$SHARD_N では飛ばす）"
        return 1
    fi
    SECTIONS_RUN=$((SECTIONS_RUN + 1))
    CUR_SECTION="$SECTION_NO: $1"; FAIL_BEFORE_SECTION=$fail; fail=0
    echo "-- 節 $SECTION_NO: $1"
    return 0
}

if [ -n "${JCHE_CP:-}" ]; then
    CP="$JCHE_CP"
    JAVA_BIN=java
    JAVAC_BIN=javac
    JAR_BIN=jar
else
    JBANG="bash $ROOT/jbangw/jbang"
    CP=$($JBANG info classpath "$ROOT/src/jche/CallHierarchyExporter.java" | tr ':' '\n' | grep -v '/cache/jars/' | paste -sd:)
    JAVA_HOME_25=$($JBANG jdk home 25)
    if [ -z "$CP" ] || [ -z "$JAVA_HOME_25" ]; then
        echo "  NG   jbang から JDT の classpath または JDK 25 を取得できませんでした"; echo "FAIL"; exit 1
    fi
    rm -rf build
    "$JAVA_HOME_25/bin/javac" --release 17 -Xlint:all -Werror -Xdoclint:all,-missing -encoding UTF-8 \
        -cp "$CP" -d build $(find "$ROOT/src" -name '*.java') \
        || { echo "  NG   コンパイルに失敗しました"; echo "FAIL"; exit 1; }
    CP="build:$CP"
    JAVA_BIN="$JAVA_HOME_25/bin/java"
    JAVAC_BIN="$JAVA_HOME_25/bin/javac"
    JAR_BIN="$JAVA_HOME_25/bin/jar"
fi
# このあと作業フォルダ（runs/<名前>/）へ移るので、classpath の相対パス（build・JCHE_CP に書いた相対パス）を
# このフォルダ（test/incremental）起点の絶対パスにしておく
CP=$(tr ':' '\n' <<< "$CP" | sed -e "/^\//! s#^#$HERE/#" | paste -sd:)

# --jobs N: 節を N 個に割って並列に回す（CI の 4 ジョブと同じ割り方を 1 台で）。コンパイルはここまでの 1 回だけで、
# 子には classpath と JDK を渡す。作業フォルダは shard-K-of-N ごとに別なので、互いに触らない
if [ "$MODE" = jobs ]; then
    mkdir -p runs
    case "$JAVA_BIN" in */*) PATH="$(dirname "$JAVA_BIN"):$PATH"; export PATH ;; esac
    pids=()
    for ((k = 1; k <= JOBS; k++)); do
        JCHE_CP="$CP" bash "$SELF" --shard "$k/$JOBS" > "runs/shard-$k-of-$JOBS.log" 2>&1 &
        pids+=($!)
    done
    jobs_fail=0
    for ((k = 1; k <= JOBS; k++)); do
        if wait "${pids[$((k - 1))]}"; then verdict=PASS; else verdict=FAIL; jobs_fail=1; fi
        echo "== シャード $k/$JOBS: $verdict（全文は test/incremental/runs/shard-$k-of-$JOBS.log）"
        # 通ったシャードは節の行だけ、落ちたシャードは NG とその続き・失敗した節の案内も出す
        if [ $verdict = PASS ]; then
            grep -E '^-- 節 [0-9]+: ' "runs/shard-$k-of-$JOBS.log" | grep -v '飛ばす）$'
        else
            grep -E -A6 '^  NG |^-- 失敗した節' "runs/shard-$k-of-$JOBS.log" | head -80
        fi
    done
    if [ $jobs_fail = 0 ]; then echo "PASS"; else echo "FAIL"; exit 1; fi
    exit 0
fi

# 作業フォルダへ移る。題材は複製（cp -r はシンボリックリンクをたどらないので、リンクでは work/ に中身が入らない）
case "$MODE" in
    shard) RUN_NAME=shard-$SHARD_K-of-$SHARD_N ;;
    only) RUN_NAME=only ;;
    *) RUN_NAME=all ;;
esac
RUN_NAME=${JCHE_INC_RUN:-$RUN_NAME}
if [[ ! "$RUN_NAME" =~ ^[A-Za-z0-9._-]+$ ]]; then echo "JCHE_INC_RUN は英数字と . _ - で指定します: $RUN_NAME"; exit 2; fi
RUN_DIR=$HERE/runs/$RUN_NAME
rm -rf "$RUN_DIR" && mkdir -p "$RUN_DIR" && cp -r src tools jarorder jche.properties "$RUN_DIR"/ && cd "$RUN_DIR" \
    || { echo "  NG   作業フォルダ $RUN_DIR を用意できませんでした"; echo "FAIL"; exit 1; }
echo "-- 作業フォルダ: test/incremental/runs/$RUN_NAME"

CACHE=.cache/*/analysis-cache.tsv

CONFIG=jche.properties

run() {   # 解析を1回走らせ、出力フォルダを OUT に、解析し直した件数を PARSED に、キャッシュの複製を $1 に置く
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$CP" jche.CallHierarchyExporter "$CONFIG" \
        > out.log 2>&1
    if [ $? != 0 ]; then
        echo "  NG   解析に失敗しました"; tail -5 out.log; fail=1; return 1
    fi
    OUT=$(ls -d out/*/ 2>/dev/null | sort | tail -1 | sed 's#/$##')
    # 「ソース解析: 再利用=N 新規解析=M（…） 失敗=F」の N と M。日本語に依存しないよう、
    # 「=数字」が3つ以上あって数字で終わる最初の行から取る（test/regression/run.sh と同じ探し方）
    local summary
    summary=$(LC_ALL=C grep -a -E -m1 '=[0-9]+.*=[0-9]+.*=[0-9]+[[:space:]]*$' out.log)
    REUSED=$(LC_ALL=C sed -E 's/^[^=]*=([0-9]+).*$/\1/' <<< "$summary")
    PARSED=$(LC_ALL=C sed -E 's/^[^=]*=[0-9]+[^=]*=([0-9]+).*$/\1/' <<< "$summary")
    cp $CACHE "$1"
    # 実行の中で使う一時ファイル（キャッシュ本体の .tmp・引き継ぎの .partial・依存の索引 *.deps-*.tmp・
    # エッジの記録 *.edges-*.tmp・型解決に失敗した呼び出しの行 *.unresolved-*.tmp）は、終われば残らない
    local left
    left=$(find .cache -name '*.tmp' -o -name '*.partial' 2>/dev/null)
    if [ -n "$left" ]; then
        echo "  NG   実行のあとに一時ファイルが残っています: $left"; fail=1
    fi
}

# ブロックの中の番号の不変条件。記号（S 行）とノード（N 行）とガード（G 行）の番号がブロックごとに 0 から
# 詰まっていて、記号の参照（D・O・R・C 行は 0 以上、U・M・A 行の呼び出し元は -1 も可）とノードの参照
# （N 行のレシーバ・実引数は自分より前のノード、R 行と J 行の値・C 行と U 行のレシーバと実引数は
# ブロックのノード。値は -1 も可）とガードの参照（C・U 行の guard はブロックのガードか -1）が
# ブロックの範囲に収まること。番号がブロック内ローカルなので、ここが崩れると差分更新でブロックを
# 書き写した瞬間に参照がずれる。
# G 行はさらに、書き手の決まりどおりであること:
#   - 番号は今のガードの続き（同じ番号）か次のガード（1 つ大きい番号）だけ
#   - subject はブロックのノードで、種別が引数（A）か定数（V）（-1 は条件の調査のメモリ上だけで、書かない）
#   - op は EQ / NE / IN / NI だけで、値の数は EQ・NE が 1 つ、IN・NI が 1 つ以上（列は 5 + 値の数）
#   - ガード番号は C・U 行が初めて使う順に振られていて（まだ使っていない番号を飛ばして指さない）、
#     ブロックのガードはどれも使われている
check_refs() {   # $1=キャッシュの複製  $2=ラベル
    local bad
    bad=$(awk -F'\t' '
        function nodeok(v, n) { return v ~ /^[0-9]+$/ && v + 0 < n }
        function endblock() {
            if (inb && used != guards) print NR": 使われていない G 行のガードがあります（使用 "used" / "guards"）"
            inb = 0
        }
        function symok(v, none) { return (none && v == "-1") || (v ~ /^[0-9]+$/ && v + 0 < syms) }
        function argsok(a, n,    k, i, as, kv) {
            if (a == "") return 1
            k = split(a, as, ",")
            for (i = 1; i <= k; i++) {
                if (split(as[i], kv, "=") != 2 || !nodeok(kv[2], n)) return 0
            }
            return 1
        }
        NR == 1 { next }
        { kind = substr($0, 1, 1) }
        kind == "F" || kind == "Z" { endblock(); inb = (kind == "F"); syms = 0; nodes = 0; guards = 0; used = 0; delete nk; next }
        kind == "S" {
            if ($2 != syms) { print NR": S 行の番号が連番ではありません（期待 "syms"）: "$0 }
            syms++
            next
        }
        kind == "N" {
            if ($2 != nodes) { print NR": N 行の番号が連番ではありません（期待 "nodes"）: "$0 }
            if ($5 != -1 && !nodeok($5, nodes)) { print NR": N 行の recv がブロックの範囲外です: "$0 }
            if (!argsok($6, nodes)) { print NR": N 行の実引数がブロックの範囲外です: "$0 }
            nk[$2] = $3
            nodes++
            next
        }
        kind == "G" {
            if ($2 == guards) { guards++ }
            else if ($2 != guards - 1 || guards == 0) { print NR": G 行の番号が詰まっていません（期待 "guards - 1" か "guards"）: "$0 }
            if (!nodeok($4, nodes)) { print NR": G 行の subject がブロックのノードではありません: "$0 }
            else if (nk[$4] != "A" && nk[$4] != "V") { print NR": G 行の subject が A か V のノードではありません（"nk[$4]"）: "$0 }
            if ($3 !~ /^(EQ|NE|IN|NI)$/) { print NR": G 行の op が EQ / NE / IN / NI ではありません: "$0 }
            else if ((($3 == "EQ" || $3 == "NE") && NF != 6) || NF < 6) { print NR": G 行の op と値の数が合いません: "$0 }
            next
        }
        kind == "D" || kind == "O" || kind == "R" {
            if (!symok($2, 0)) { print NR": "kind" 行の記号が範囲外です: "$0 }
        }
        kind == "R" {
            if ($3 != -1 && !nodeok($3, nodes)) { print NR": R 行の値がブロックの範囲外です: "$0 }
        }
        kind == "J" {
            if ($5 != -1 && !nodeok($5, nodes)) { print NR": J 行の値がブロックの範囲外です: "$0 }
        }
        kind == "C" {
            if (!symok($2, 0) || !symok($3, 0)) { print NR": C 行の記号が範囲外です: "$0 }
        }
        kind == "U" || kind == "M" || kind == "A" {
            if (!symok($3, 1)) { print NR": "kind" 行の呼び出し元の記号が範囲外です: "$0 }
        }
        kind == "C" || kind == "U" {
            if ($9 != -1 && !nodeok($9, nodes)) { print NR": "kind" 行の recv がブロックの範囲外です: "$0 }
            if (!argsok($10, nodes)) { print NR": "kind" 行の実引数がブロックの範囲外です: "$0 }
            if ($11 != -1 && !nodeok($11, guards)) { print NR": "kind" 行の guard がブロックの範囲外です: "$0 }
            else if ($11 != -1 && $11 + 0 > used) { print NR": "kind" 行の guard が初めて使う順になっていません（次は "used"）: "$0 }
            else if ($11 != -1 && $11 + 0 == used) { used++ }
            if (NF != 12) { print NR": "kind" 行の列の数が 12 ではありません: "$0 }
        }
        END { endblock() }' "$1")
    if [ -z "$bad" ]; then
        echo "  OK   $2 記号と値グラフの番号・参照が壊れていない"
    else
        echo "  NG   $2 記号か値グラフの番号・参照が壊れています"; echo "$bad" | head -5; fail=1
    fi
}

# 値グラフが文字列を上限なしで持っていること（長い SQL がそのまま、タブ・改行は符号化されて入っている）
check_unbounded_values() {   # $1=キャッシュの複製  $2=ラベル
    local long
    # 64 文字を超える値を持つ N 行（Awkward.longLiteral の SQL）。符号化されているのでタブ・改行は \t \n
    long=$(awk -F'\t' 'substr($0,1,1)=="N" && $3=="L" && length($4) > 64' "$1" | wc -l)
    if [ "$long" -ge 1 ] && grep -q 'ORDER BY id DESC' "$1"; then
        echo "  OK   $2 64 文字超の文字列を値グラフが保持（$long 件）"
    else
        echo "  NG   $2 64 文字超の文字列が値グラフにありません（$long 件）"; fail=1
    fi
    # 符号化されたタブ・改行が入っていること（生のタブ・改行なら行が割れている）
    if grep -q 'SELECT id, name, kind, created_at\\n\\tFROM orders' "$1"; then
        echo "  OK   $2 タブ・改行が符号化されて 1 行に収まっている"
    else
        echo "  NG   $2 タブ・改行の符号化が期待と違います"
        grep -o 'SELECT id[^\t]*' "$1" | head -2; fail=1
    fi
}

# new の証拠（C 行の hints 列）が載っていて、呼び出しの絞り込みに効いていること。題材の Client.local
# （Dao local = new AlphaDao(); local.select();）の 1 件。書き手がファイルの中で呼び出し元と変数を結びつけて
# 書くので、差分更新で解析し直したブロックでも書き写したブロックでも同じに載っていなければならない。
# これが無いと、上の「差分更新 == 全件解析」の比較が hints 列について素通りする
check_hints() {   # $1=キャッシュの複製  $2=出力フォルダ  $3=ラベル
    local n
    n=$(awk -F'\t' 'substr($0, 1, 1) == "C" && $12 == "inc.AlphaDao"' "$1" | wc -l)
    if [ "$n" -ge 1 ] && awk -F, 'index($1, "at inc.Client.local(") == 1 && $2 == "AlphaDao.select" \
            && $3 == "RESOLVED:LOCAL_NEW" { found = 1 } END { exit !found }' "$2/call-hierarchy.csv"; then
        echo "  OK   $3 new の証拠（hints）が C 行に載り、LOCAL_NEW に絞れている"
    else
        echo "  NG   $3 new の証拠（hints）が載っていないか、絞り込みに効いていません（C 行 $n 件）"; fail=1
    fi
}

# 差分更新でブロックの並びが変わるので、ブロックを F 行のパスの順に並べ替えてから比べる。
# ブロックの中の行の並びは保つ（記号・ノードの番号はブロックの中だけで通じるので、
# 行を全部並べ替えると、同じ行が別のブロックでは別のものを指していても一致してしまう）。
# ヘッダ・L 行・T 行はブロックより前、最終行は最後に置く
blocks_sorted() {   # $1=キャッシュ  $2=外す行種別（grep -E の文字クラス。空なら外さない）
    awk -F'\t' -v OFS='\t' -v drop="$2" '
        NR == 1 { printf "0\t\t%08d\t%s\n", NR, $0; next }
        substr($0, 1, 1) == "F" { path = $2; n = 0 }
        substr($0, 1, 1) == "Z" { printf "2\t\t%08d\t%s\n", 0, $0; next }
        drop != "" && substr($0, 1, 1) ~ ("^[" drop "]$") { next }
        path == "" { printf "0\t\t%08d\t%s\n", NR, $0; next }
        { printf "1\t%s\t%08d\t%s\n", path, n++, $0 }
    ' "$1" | LC_ALL=C sort -t "$(printf '\t')" -k1,1 -k2,2 -k3,3 | cut -f4-
}
normalized() { blocks_sorted "$1" ""; }

# F 行のエラー数（と、それで決まる解決状態・それらを含む検査値）を伏せたもの。依存 jar に無いクラスで JDT が打ち切る題材では、見つからない
# クラスのエラーが 1 回の JDT の呼び出しで最初に出会ったファイルにだけ付くので、エラー数はバッチの組み方で移る
# （docs/cache-unification-qa.md の Q129 の (b)）。型解決に失敗していたブロックは差分更新で必ず解析し直す（Q131）ので、
# 全件解析と別の組で解析したそれらのブロックのエラー数は一致しない。事実（ほかの行）は一致しなければならない
normalized_noerr() {
    awk -F'\t' -v OFS='\t' 'substr($0, 1, 1) == "F" { $4 = "?"; $8 = "?"; $9 = "?" } { print }' "$1" > "$1.noerr"
    blocks_sorted "$1.noerr" ""
}

# F 行（サイズ・エラー数・内容ハッシュ・検査値）と T 行（ソース一覧の指紋）を除いた「事実」だけ。
# どちらもファイルを書き換えれば中身に関わらず必ず変わるので、
# 「事実が変わったか」を見るときはこちらで比べる（ブロックの区切りと並べ替えには F 行のパスを使う）
normalized_facts() { blocks_sorted "$1" "FT"; }

# 行頭が既知の種別で、F 行の直後が必ず I 行であること。
# 値に紛れ込んだタブ・改行で行が割れると、ここで引っかかる。
# ブロックの中の行の並び（CacheFormat の「行の種別と列」の順。読み手がこの並びに依存している）:
#   F, I, X*, S*, N*, G*, R*, H*, D*, O*, V*, C と U（ソース上の順で混ざる）, M*, A*, K*, J*
# ある種別の行が、それより後ろに並ぶべき種別の行より後に出てこないこと。L・T 行はブロックより前、Z 行は最後
check_rows() {   # $1=キャッシュ  $2=ラベル
    local bad
    bad=$(awk 'BEGIN { split("F I X S N G R H D O V C M A K J", order, " ")
                       for (i in order) rank[order[i]] = i + 0   # 添字は文字列なので数に直す
                       rank["U"] = rank["C"] }
               NR == 1 { next }
               { kind = substr($0, 1, 1) }
               { if (index("TLFIXSNGRHDOVCUMAKJZ", kind) == 0) { print NR": 未知の行種別: "$0; next } }
               prev == "F" && kind != "I" { print NR": F 行の次が I 行ではありません: "$0 }
               ended { print NR": Z 行（最終行）の後に行があります: "$0 }
               kind == "Z" { ended = 1 }
               kind == "L" || kind == "T" { if (inBlock) print NR": "kind" 行がブロックの中にあります: "$0 }
               kind == "F" { inBlock = 1; last = rank["F"] }
               inBlock && kind in rank && kind != "F" {
                   if (rank[kind] < last) print NR": "kind" 行がブロックの中で並ぶべき位置より後にあります: "$0
                   else last = rank[kind]
               }
               { prev = kind }' "$1")
    if [ -z "$bad" ]; then
        echo "  OK   $2 キャッシュの行が壊れていない"
    else
        echo "  NG   $2 キャッシュの行が壊れています"; echo "$bad" | head -5; fail=1
    fi
}

# 1 ケース: 書き換え -> 差分更新 -> キャッシュを消して全件解析 -> 一致を見る
# $4（省略可）は最初の解析の前に行う用意（題材に無いファイルを work/ に足す）
# 失敗したら、次のケースが消す前に作業ファイルを failed/<節の中の通し番号>/ に残す。fail は 0 / 1 の旗なので、
# ケースの始めにいったん 0 に戻してこのケースの失敗を見分け、終わりに元の値と合わせる
CASE_NO=0
case_of() {   # $1=ラベル  $2=書き換えるコマンド  $3=事実（F行以外）が変わるべきか(yes/no)  $4=用意するコマンド
    local before=$fail keep
    fail=0
    CASE_NO=$((CASE_NO + 1))
    case_body "$@"
    if [ $fail != 0 ]; then
        # フォルダの名前は節の中の通し番号だけにする（ケースの名前は日本語で、フォルダの名前にすると扱いにくい）
        keep=failed/$(printf '%03d' $CASE_NO)
        rm -rf "$keep" && mkdir -p "$keep"
        echo "$1" > "$keep/case.txt"
        cp -r work .cache out out.log inc.log base.tsv inc.tsv full.tsv "$keep"/ 2> /dev/null
        echo "  ->   失敗したケースの作業ファイル: test/incremental/runs/$RUN_NAME/$keep（ケースの名前は case.txt）"
    fi
    [ $before = 0 ] || fail=1
}
case_body() {
    echo "== $1 =="
    rm -rf work .cache out out.log inc.log base.tsv inc.tsv full.tsv
    mkdir -p work && cp -r src work/src
    if [ -n "${4:-}" ]; then eval "$4"; fi
    run base.tsv || return
    local base_csv=$OUT

    eval "$2"
    run inc.tsv || return
    local inc_csv=$OUT
    INC_PARSED=$PARSED
    cp out.log inc.log   # 差分更新のログ（全件解析の run が out.log を上書きするので、ケースの後で見るために残す）
    check_rows inc.tsv "$1 差分更新"

    rm -rf .cache
    run full.tsv || return
    local full_csv=$OUT
    check_rows full.tsv "$1 全件解析"

    for f in call-hierarchy.csv methods.csv; do
        if diff --strip-trailing-cr -q "$inc_csv/$f" "$full_csv/$f" > /dev/null; then
            echo "  OK   $1 $f（差分更新 == 全件解析）"
        else
            echo "  NG   $1 $f が差分更新と全件解析で違います"
            diff --strip-trailing-cr "$inc_csv/$f" "$full_csv/$f" | head -10; fail=1
        fi
    done

    if diff -q <(normalized inc.tsv) <(normalized full.tsv) > /dev/null; then
        echo "  OK   $1 キャッシュ（差分更新 == 全件解析）"
    else
        echo "  NG   $1 キャッシュが差分更新と全件解析で違います"
        diff <(normalized inc.tsv) <(normalized full.tsv) | head -10; fail=1
    fi
    check_refs inc.tsv "$1 差分更新"
    check_unbounded_values inc.tsv "$1 差分更新"
    check_hints inc.tsv "$inc_csv" "$1 差分更新"

    # 書き換えが効いていることの確認。何も変わらない編集だと上の比較が素通りしてしまう
    if diff -q <(normalized_facts base.tsv) <(normalized_facts full.tsv) > /dev/null; then
        if [ "$3" = no ]; then
            echo "  OK   $1 事実は変わらない"
        else
            echo "  NG   $1 書き換えが事実に効いていません（検査が素通りします）"; fail=1
        fi
    else
        if [ "$3" = yes ]; then
            echo "  OK   $1 書き換えが事実に効いている"
        else
            echo "  NG   $1 変わらないはずの書き換えで事実が変わりました"
            diff <(normalized_facts base.tsv) <(normalized_facts full.tsv) | head -5; fail=1
        fi
    fi
    # 差分更新の側が、書き換え前の事実のままになっていないこと（古い値を引きずっていない）
    if [ "$3" = yes ] && diff -q <(normalized_facts base.tsv) <(normalized_facts inc.tsv) > /dev/null; then
        echo "  NG   $1 差分更新が書き換え前のキャッシュのままです"; fail=1
    fi
}

if section "2 段の定数・注釈の既定値・列挙定数・同じ行に並ぶ宣言"; then
# 2 段の定数。Base だけを書き換える。Client / Branch は Base を参照する型として持っていないが、
# Names / Switches 経由で値が焼き込まれているので、連鎖して解析し直されなければ古い結果が残る
case_of "2段の定数（具象クラスと条件分岐）" \
    "sed -i -e 's/inc.AlphaDao/inc.BetaDao/' -e 's/MODE = \"ALPHA\"/MODE = \"BETA\"/' work/src/inc/Base.java" yes
changed_parsed=$INC_PARSED

# 注釈のメンバの既定値。@Tag とだけ書いた側の H 行に焼き込まれる。CSV には出ないのでキャッシュで見る
case_of "注釈の既定値" \
    "sed -i 's/default \"alpha\"/default \"beta\"/' work/src/inc/Tag.java" yes

# 列挙定数の改名。値ではなく型として依存に載るので、もともと追随できているはずの経路
case_of "列挙定数の改名" \
    "sed -i 's/    FULL,/    HEAVY,/' work/src/inc/Mode.java && sed -i -e 's/Mode.FULL/Mode.HEAVY/' -e 's/case FULL ->/case HEAVY ->/' work/src/inc/Dispatch.java" yes

# 更新時刻もサイズも変えずに中身だけ変える（ALPHA -> OMEGA は同じ長さ）。
# 同一性を「更新時刻とサイズ」で見ていると、変更に気づかず古い結果を再利用してしまう。
# バージョン管理が更新時刻を復元する設定や、同じ長さの書き換えの再現
case_of "更新時刻もサイズも同じで中身だけ変更" \
    "cp -p work/src/inc/Base.java keep.tmp \
     && sed -i 's/MODE = \"ALPHA\"/MODE = \"OMEGA\"/' work/src/inc/Base.java \
     && touch -r keep.tmp work/src/inc/Base.java && rm -f keep.tmp" yes

# 定数の値は変えずコメントだけ足す。Names / Switches は解析し直されるが、値が変わっていないので
# その先（Client / Branch）へは連鎖しない。連鎖が空振りしても結果が変わらないことを固定する
case_of "定数を宣言するファイルのコメントだけ変更" \
    "printf '\n// comment only\n' >> work/src/inc/Base.java" no
unchanged_parsed=$INC_PARSED

# 値が変わったときだけ連鎖することの確認（値を見ずに連鎖させると、ここで件数が並ぶ）
if [ -n "$changed_parsed" ] && [ -n "$unchanged_parsed" ] \
        && [ "$unchanged_parsed" -lt "$changed_parsed" ]; then
    echo "  OK   定数の値が変わらない書き換えでは解析し直す件数が少ない（$unchanged_parsed < $changed_parsed）"
else
    echo "  NG   定数の値が変わらないのに、変わったときと同じだけ解析し直しています（$unchanged_parsed / $changed_parsed）"
    fail=1
fi

# 同じ行に並ぶ宣言の前後。1 行に書いた 2 つのメソッド（OneLine）と、1 行に書いたメソッドとその中の 2 つの
# ラムダ（OneLineLambdas。entry.packages で起点にしている）は、どちらも戻り値の出所（R 行）を持つ側が
# 宣言（D 行）より先に ID 化される。呼び出し側（OneLineUser）だけを書き換えると、そのブロックがキャッシュの
# 先頭へ移り、R 行を持たない側（OneLine.a・OneLineLambdas.pair）が先に ID 化される。同着を ID で決めていると、
# methods.csv と call-hierarchy.csv（起点の並び）が全件解析と差分更新とで食い違う
# （docs/deterministic-row-order-qa.md の Q14）
case_of "同じ行に並ぶ宣言（呼び出し側だけを解析し直す）" \
    "printf '\n// comment only\n' >> work/src/inc/OneLineUser.java" no

# 並びそのものも見る（上の比較は「どちらの実行でも同じ」までしか見ない）。同じ行の宣言はファイルの中の
# 宣言の順番で並ぶ。メソッドどうしはソースの並び、メソッドとその中のラムダは外側が先
if [ -n "${OUT:-}" ] && [ -f "$OUT/methods.csv" ]; then
    same_line_methods=$(grep -o '^OneLine\.[ab]()' "$OUT/methods.csv" | paste -sd' ')
    if [ "$same_line_methods" = "OneLine.a() OneLine.b()" ]; then
        echo "  OK   同じ行のメソッドは methods.csv でソースの並び（$same_line_methods）"
    else
        echo "  NG   同じ行のメソッドの並びが期待と違います（$same_line_methods）"; fail=1
    fi
    # ラムダの合成メソッドは CSV に出さず、起点にもしない。同じ行の 2 つのラムダの本体の呼び出しは、
    # 作ったメソッド pair の直下に、ソースの並び（ready → make）で出る
    same_line_roots=$(sed -nE 's/^[^,]*,[^,]*,[^,]*,[0-9]+,(OneLineLambdas\.[A-Za-z$0-9]+),.*/\1/p' \
        "$OUT/call-hierarchy.csv" | uniq | paste -sd' ')
    same_line_callees=$(sed -nE 's/^[^,]*,(OneLineLambdas\.(ready|make)),[^,]*,1,OneLineLambdas\.pair,.*/\1/p' \
        "$OUT/call-hierarchy.csv" | paste -sd' ')
    if [ "$same_line_roots" = 'OneLineLambdas.pair' ] \
            && [ "$same_line_callees" = 'OneLineLambdas.ready OneLineLambdas.make' ]; then
        echo "  OK   同じ行のラムダは起点にならず、本体の呼び出しは作ったメソッドの直下にソースの並びで出る（$same_line_callees）"
    else
        echo "  NG   同じ行のラムダの起点・呼び出しの並びが期待と違います（起点: $same_line_roots / 呼び出し: $same_line_callees）"; fail=1
    fi
fi
fi   # -- 2 段の定数・注釈の既定値・列挙定数・同じ行に並ぶ宣言

# --- 別のファイルの変化が I 行に載らない依存 ---------------------------------
# 次のケースは、書き換えたファイルを I 行に持たないファイルの事実が、全件解析では変わるもの。
# 差分更新がそのファイルを解析し直さないと、古い事実（未解決・欠けた上書き・欠けた M 行・別のクラスへの
# 解決・コンパイルエラーの数）のまま残る（docs/cache-unification-qa.md の Q42〜Q46・Q50）。
# 題材は work/ にだけ足す（test/incremental/src は他のケースと共有しているので触らない）

jfile() {   # $1=work/src からの相対パス。本文は標準入力
    mkdir -p "work/src/$(dirname "$1")"
    cat > "work/src/$1"
}

if section "I 行に載らない依存（無かった型・祖父母の型・ラムダの目標・隠蔽・宣言にだけ書いた型）"; then
# 無かった型のソースを後から足す。JDT は無い型の名前にバインディングを返さないので、参照していた側の
# I 行には載らない（コンパイルエラーか BINDING_FAILED として残る）。git stash / checkout で消えて戻る場合も同じ
setup_missing_type() {
    jfile miss/Caller.java <<'EOF'
package miss;
public class Caller {
    // 型の名前だけの static 呼び出し。new Foo() や Foo 型の変数なら、JDT が型を miss.Foo として
    // 復元するので I 行に載る（その形は今でも追随できる）。名前だけの形は何も残らない
    public void call() { Foo.run(); }
}
EOF
}
edit_missing_type() {
    jfile miss/Foo.java <<'EOF'
package miss;
public class Foo {
    public static void run() { new Foo().go(); }
    public void go() { }
}
EOF
}
case_of "無かった型のソースを後から足す" edit_missing_type yes setup_missing_type

# 既存のファイルを書き換えて、無かった型を宣言する（新しいファイルが増えなくても型は増える）
setup_missing_type_in_file() {
    jfile miss2/Caller.java <<'EOF'
package miss2;
public class Caller {
    public void call() { Extra.work(); }
}
EOF
    jfile miss2/Holder.java <<'EOF'
package miss2;
public class Holder { }
EOF
}
edit_missing_type_in_file() {
    printf '\nclass Extra { static void work() { } }\n' >> work/src/miss2/Holder.java
}
case_of "既存のファイルに無かった型を足す" edit_missing_type_in_file yes setup_missing_type_in_file

# 祖父母の型に抽象メソッドを足す。D の I 行は親の E だけで、F は載らない。E は F に依存するので解析し直すが、
# 定数が変わらなければ E の型は連鎖しないので、D の上書き（O 行 D#m(String) -> F#m(Object)）が欠けたまま残る
setup_super_chain() {
    jfile sup/F.java <<'EOF'
package sup;
public abstract class F<T> { }
EOF
    jfile sup/E.java <<'EOF'
package sup;
public abstract class E extends F<String> { }
EOF
    jfile sup/D.java <<'EOF'
package sup;
public class D extends E {
    public void m(String s) { System.out.println(s); }
}
EOF
    jfile sup/U.java <<'EOF'
package sup;
public class U {
    void go(F<String> f) { f.toString(); }
}
EOF
}
edit_super_chain() {
    jfile sup/F.java <<'EOF'
package sup;
public abstract class F<T> {
    public abstract void m(T t);
}
EOF
    sed -i 's/f.toString();/f.m("x");/' work/src/sup/U.java
}
case_of "祖父母の型に抽象メソッドを足す（上書きの事実）" edit_super_chain yes setup_super_chain

# 祖父母の型にオーバーロードを足す。A の new B().m(1) は B#m(long) から C#m(int) に変わる
setup_super_overload() {
    jfile ovl/C.java <<'EOF'
package ovl;
public class C { }
EOF
    jfile ovl/B.java <<'EOF'
package ovl;
public class B extends C {
    public void m(long x) { }
}
EOF
    jfile ovl/A.java <<'EOF'
package ovl;
public class A {
    void a() { new B().m(1); }
}
EOF
}
edit_super_overload() {
    jfile ovl/C.java <<'EOF'
package ovl;
public class C {
    public void m(int x) { }
}
EOF
}
case_of "祖父母の型にオーバーロードを足す" edit_super_overload yes setup_super_overload

# ラムダの目標の関数型インターフェースの親を変える。T の I 行には SAM を宣言した Opener は載るが、
# 目標の Door は載らない。Door が Closer も継承すると、ラムダは Closer#act() の実装にもなる（M 行が増える）
setup_lambda_target() {
    jfile lam/Opener.java <<'EOF'
package lam;
interface Opener { void act(); }
EOF
    jfile lam/Closer.java <<'EOF'
package lam;
interface Closer { void act(); }
EOF
    jfile lam/Door.java <<'EOF'
package lam;
interface Door extends Opener { }
EOF
    jfile lam/T.java <<'EOF'
package lam;
public class T {
    public static void main(String[] args) {
        Door d = () -> System.out.println("x");
        close((Closer) (Object) d);
    }
    static void close(Closer c) { c.act(); }
}
EOF
}
edit_lambda_target() {
    sed -i 's/extends Opener { }/extends Opener, Closer { }/' work/src/lam/Door.java
}
case_of "ラムダの目標の型の親を変える" edit_lambda_target yes setup_lambda_target

# 同じパッケージに型を足して、オンデマンド import（shq.*）と java.lang の型を隠す（JLS 6.4.1）。
# Main の I 行は shq.Helper と java.lang.Math で、足した shp.Helper・shp.Math にはどちらも触れない
setup_shadow() {
    jfile shq/Helper.java <<'EOF'
package shq;
public class Helper {
    public static void work() { }
}
EOF
    jfile shp/Main.java <<'EOF'
package shp;
import shq.*;
public class Main {
    void go() {
        Helper.work();
        Math.abs(1);
    }
}
EOF
}
edit_shadow() {
    jfile shp/Helper.java <<'EOF'
package shp;
public class Helper {
    public static void work() { }
}
EOF
    jfile shp/Math.java <<'EOF'
package shp;
class Math {
    static int abs(int x) { return x; }
}
EOF
}
case_of "同じパッケージの型が import と java.lang を隠す" edit_shadow yes setup_shadow

# 宣言にだけ書いた型（戻り値・throws・ローカル変数の型）を消す。呼び出しも値も無いので I 行に載らず、
# 全件解析ではコンパイルエラーになるのに、差分更新ではエラー 0 のまま残る（warnings.txt の件数が食い違う）
setup_decl_only() {
    jfile dec/Dao.java <<'EOF'
package dec;
public interface Dao { }
EOF
    jfile dec/DecEx.java <<'EOF'
package dec;
public class DecEx extends Exception { }
EOF
    jfile dec/Chain.java <<'EOF'
package dec;
public class Chain {
    public static Dao c1() { return null; }
    static void t() throws DecEx { }
    static void local() { Dao d = null; }
}
EOF
}
edit_decl_only() {
    rm -f work/src/dec/Dao.java work/src/dec/DecEx.java
}
case_of "宣言にだけ書いた型を消す" edit_decl_only yes setup_decl_only
fi   # -- I 行に載らない依存（無かった型・祖父母の型・ラムダの目標・隠蔽・宣言にだけ書いた型）

if section "I 行に載らない依存（部分型のパスの並び・式の型や型引数にだけ現れる型・フィールドの隠蔽）"; then
# 親型の連鎖は処理の順に依らない。部分型（D・A）のパスが親（E・I2）より前に並ぶので、同じ周回で親より先に
# 解析し直される。そのときに「親が変わった型か」を見ると、まだ親が変わった型に入っていないので連鎖せず、
# 部分型の利用者（U）が古いまま残る（docs/cache-unification-qa.md の Q44）。今は、変わった型の部分型を H 行から作る
# 索引で推移的に変わった型にするので、解析の順に依らない（Q77）
setup_order_class() {
    jfile ordc/F.java <<'EOF'
package ordc;
public abstract class F<T> { }
EOF
    jfile ordc/E.java <<'EOF'
package ordc;
public class E extends F<String> { }
EOF
    jfile ordc/D.java <<'EOF'
package ordc;
public class D extends E {
    public void m(long x) { System.out.println(x); }
    public F<String> self() { return this; }
}
EOF
    jfile ordc/U.java <<'EOF'
package ordc;
public class U {
    void go(D d) { d.m(1); }
}
EOF
}
edit_order_class() {
    jfile ordc/F.java <<'EOF'
package ordc;
public abstract class F<T> {
    public void m(int x) { System.out.println(x); }
}
EOF
}
case_of "部分型のパスが親より前に並ぶ（クラス）" edit_order_class yes setup_order_class

setup_order_iface() {
    jfile ordi/I1.java <<'EOF'
package ordi;
public interface I1 { }
EOF
    jfile ordi/I2.java <<'EOF'
package ordi;
public interface I2 extends I1 { }
EOF
    jfile ordi/A.java <<'EOF'
package ordi;
public class A implements I2 {
    public I1 self() { return this; }
}
EOF
    jfile ordi/U.java <<'EOF'
package ordi;
public class U {
    void go(A a) { a.m2(); }
}
EOF
}
edit_order_iface() {
    jfile ordi/I1.java <<'EOF'
package ordi;
public interface I1 {
    default void m2() { System.out.println(1); }
}
EOF
}
case_of "部分型のパスが親より前に並ぶ（インターフェース）" edit_order_iface yes setup_order_iface

# 式の型にだけ現れる型にメンバーを足す。U の a.getB().x() は、x が無いうちは解決できない（BINDING_FAILED と
# コンパイルエラー）。ソースに B の名前は無いので、解決できなかった呼び出しの受け手の型（B）を I 行に載せて
# おかないと、B に x を足しても U を解析し直さない（docs/cache-unification-qa.md の Q50）
setup_expr_member() {
    jfile exm/B.java <<'EOF'
package exm;
public class B { }
EOF
    jfile exm/A.java <<'EOF'
package exm;
public class A {
    public B b;
    public B getB() { return b; }
}
EOF
    jfile exm/U.java <<'EOF'
package exm;
public class U {
    void go(A a) { a.getB().x(); }
    int count(A a) { return a.getB().count + a.b.count; }
}
EOF
}
edit_expr_member() {
    jfile exm/B.java <<'EOF'
package exm;
public class B {
    public int count;
    public void x() { System.out.println(1); }
}
EOF
}
case_of "式の型にだけ現れる型にメソッドとフィールドを足す" edit_expr_member yes setup_expr_member

# 親の型引数にだけ現れる型（D extends E<Foo> の Foo）にメソッドを足す。d.get() の型は Foo だが、U のソースにも
# E の宣言にも Foo の名前は無い
setup_type_arg_member() {
    jfile tam/E.java <<'EOF'
package tam;
public class E<T> {
    T v;
    public T get() { return v; }
}
EOF
    jfile tam/D.java <<'EOF'
package tam;
public class D extends E<Foo> { }
EOF
    jfile tam/Foo.java <<'EOF'
package tam;
public class Foo { }
EOF
    jfile tam/U.java <<'EOF'
package tam;
public class U {
    void go(D d) { d.get().x(); }
}
EOF
}
edit_type_arg_member() {
    jfile tam/Foo.java <<'EOF'
package tam;
public class Foo {
    public void x() { System.out.println(1); }
}
EOF
}
case_of "親の型引数にだけ現れる型にメソッドを足す" edit_type_arg_member yes setup_type_arg_member

# 型変数の上限の親にメソッドを足す。Box<?> の b.get() の型は捕捉された型変数で、その上限（Mid）で探す。
# Box は Mid を参照しているので解析し直すが、Mid の部分型ではないので連鎖しない。解決できなかった呼び出しの
# 受け手の型を、型変数なら上限の消去で I 行に載せる
setup_bound_member() {
    jfile bnd/Base.java <<'EOF'
package bnd;
public class Base { }
EOF
    jfile bnd/Mid.java <<'EOF'
package bnd;
public class Mid extends Base { }
EOF
    jfile bnd/Box.java <<'EOF'
package bnd;
public class Box<T extends Mid> {
    T v;
    public T get() { return v; }
}
EOF
    jfile bnd/User.java <<'EOF'
package bnd;
public class User {
    void go(Box<?> b) { b.get().n(); }
}
EOF
}
edit_bound_member() {
    jfile bnd/Base.java <<'EOF'
package bnd;
public class Base {
    public void n() { System.out.println(1); }
}
EOF
}
case_of "型変数の上限の親にメソッドを足す" edit_bound_member yes setup_bound_member

# 実引数の式の型の親を変える。a.m(b.getC()) の C は U のソースに無い。C が I を実装すると、選ばれるメソッドが
# A#m(Object) から A#m(I) に変わる（JLS 15.12.2）。解決できた呼び出しでも、受け手と実引数の式の型を I 行に載せる
setup_arg_type() {
    jfile arg/C.java <<'EOF'
package arg;
public class C { }
EOF
    jfile arg/I.java <<'EOF'
package arg;
public interface I { }
EOF
    jfile arg/A.java <<'EOF'
package arg;
public class A {
    public void m(Object o) { System.out.println(1); }
    public void m(I i) { System.out.println(2); }
}
EOF
    jfile arg/B.java <<'EOF'
package arg;
public class B {
    public C getC() { return null; }
}
EOF
    jfile arg/U.java <<'EOF'
package arg;
public class U {
    void go(A a, B b) { a.m(b.getC()); }
}
EOF
}
edit_arg_type() {
    sed -i 's/public class C { }/public class C implements I { }/' work/src/arg/C.java
}
case_of "実引数の式の型の親を変える（オーバーロードの選択が変わる）" edit_arg_type yes setup_arg_type

# 式の型に、親のフィールドを隠すフィールドを足す。a.getB().count は P#count から B#count に変わる（A 行）
setup_field_hide() {
    jfile fhd/P.java <<'EOF'
package fhd;
public class P {
    public int count;
}
EOF
    jfile fhd/B.java <<'EOF'
package fhd;
public class B extends P { }
EOF
    jfile fhd/A.java <<'EOF'
package fhd;
public class A {
    public B getB() { return null; }
}
EOF
    jfile fhd/U.java <<'EOF'
package fhd;
public class U {
    int go(A a) { return a.getB().count; }
}
EOF
}
edit_field_hide() {
    sed -i 's/public class B extends P { }/public class B extends P { public int count; }/' work/src/fhd/B.java
}
case_of "式の型に親のフィールドを隠すフィールドを足す" edit_field_hide yes setup_field_hide
fi   # -- I 行に載らない依存（部分型のパスの並び・式の型や型引数にだけ現れる型・フィールドの隠蔽）

if section "I 行に載らない依存（新しい型と型階層・Doma・親の付け替え）"; then
# 型解決に失敗しているブロック（Fail・Caller2）は、何かが変わった実行では名前を照合せず必ず解析し直す。
# 新しいトップレベルの型（Foo2）ができたパッケージ（ntn）のブロックは、I 行に何かあれば解析し直す（名前の隠蔽。
# どの名前が隠されるかは見ない）。入れ子の型を足して型階層（H 行）が変わっても、全件解析には切り替えない
# （docs/cache-unification-qa.md の Q145。以前は安全網として残りをすべて解析し直していた。Q131）
setup_new_type_names() {
    jfile ntn/Fail.java <<'EOF'
package ntn;
import org.missing.Lib;
public class Fail {
    void f(Lib l) { l.go(); }
}
EOF
    jfile ntn/Caller2.java <<'EOF'
package ntn;
public class Caller2 {
    void call() { Foo2.run(); }
}
EOF
    jfile ntn/Main.java <<'EOF'
package ntn;
public class Main {
    void run() { System.out.println(1); }
}
EOF
}
edit_new_type_anon() {
    jfile ntn/Main.java <<'EOF'
package ntn;
public class Main {
    static class Inner { }
    void run() {
        Runnable r = new Runnable() { public void run() { System.out.println(2); } };
        r.run();
    }
}
EOF
}
case_of "無名クラス・入れ子の型を足す（型階層が変わっても全件にしない）" \
    edit_new_type_anon yes setup_new_type_names
if [ "$INC_PARSED" = 3 ]; then
    echo "  OK   解析し直したのは書き換えた Main と、失敗している Fail・Caller2 の 3 件（新規解析=$INC_PARSED）"
else
    echo "  NG   入れ子の型を足しただけで、ほかのブロックも解析し直しています（新規解析=$INC_PARSED。期待は 3）"; fail=1
fi
edit_new_type_anon_only() {
    jfile ntn/Main.java <<'EOF'
package ntn;
public class Main {
    void run() {
        Runnable r = new Runnable() { public void run() { System.out.println(2); } };
        r.run();
    }
}
EOF
}
case_of "無名クラスだけを足す（階層に数えないので、書き換えたファイルと失敗しているブロックだけ）" \
    edit_new_type_anon_only yes setup_new_type_names
if [ "$INC_PARSED" = 3 ]; then
    echo "  OK   解析し直したのは書き換えた Main と、失敗している Fail・Caller2 の 3 件（新規解析=$INC_PARSED）"
else
    echo "  NG   無名クラスを足しただけで、ほかのブロックも解析し直しています（新規解析=$INC_PARSED。期待は 3）"; fail=1
fi
edit_new_type_named() {
    jfile ntn/Foo2.java <<'EOF'
package ntn;
public class Foo2 {
    public static void run() { }
}
EOF
}
case_of "無かった型を足す（同じパッケージのブロックと失敗しているブロックを解析し直す）" \
    edit_new_type_named yes setup_new_type_names
if [ "$INC_PARSED" = 4 ]; then
    echo "  OK   解析し直したのは足した Foo2 と、同じパッケージの Main と、失敗している Fail・Caller2 の 4 件（新規解析=$INC_PARSED）"
else
    echo "  NG   新しい型のパッケージの外のブロックも解析し直しています（新規解析=$INC_PARSED。期待は 4）"; fail=1
fi

# Doma のように、生成される実装（UserDaoImpl）をソースが名指さないフレームワークでは、生成物が無くても
# コンパイルエラーにならない。@Dao のインターフェースだけのプロジェクトで、エラー数が 0 で、差分更新が
# 全件にならず、呼び出しは「実装は生成される（Doma）」の注記で出ること（docs/cache-unification-qa.md の Q131）
setup_doma() {
    jfile org/seasar/doma/Dao.java <<'EOF'
package org.seasar.doma;
public @interface Dao { }
EOF
    jfile dm/UserDao.java <<'EOF'
package dm;
@org.seasar.doma.Dao
public interface UserDao {
    Object select(long id);
}
EOF
    jfile dm/UserService.java <<'EOF'
package dm;
public class UserService {
    private final UserDao dao;
    public UserService(UserDao dao) { this.dao = dao; }
    public Object find(long id) { return dao.select(id); }
}
EOF
}
edit_doma() {
    jfile dm/UserService.java <<'EOF'
package dm;
public class UserService {
    private final UserDao dao;
    public UserService(UserDao dao) { this.dao = dao; }
    public Object find(long id) { return dao.select(id); }
    public Object first() { return dao.select(1L); }
}
EOF
}
case_of "Doma の @Dao だけ（実装が無くてもエラー 0。差分更新は全件にならない）" edit_doma yes setup_doma
doma_errors=$(awk -F'\t' '$1 == "F" && ($2 == "src/dm/UserDao.java" || $2 == "src/dm/UserService.java") { s += $4 } END { print s + 0 }' inc.tsv)
if [ "$doma_errors" = 0 ]; then
    echo "  OK   @Dao のインターフェースと利用者にコンパイルエラーが無い（実装が無くてもエラーにならない）"
else
    echo "  NG   @Dao のプロジェクトにコンパイルエラーがあります（$doma_errors 件）"; fail=1
fi
if [ "$INC_PARSED" = 1 ]; then
    echo "  OK   解析し直したのは書き換えた UserService の 1 件だけ（全件にならない。新規解析=$INC_PARSED）"
else
    echo "  NG   @Dao のプロジェクトで書き換えた 1 件以外も解析し直しています（新規解析=$INC_PARSED）"; fail=1
fi
# 起点（entry.packages）ではないので call-hierarchy.csv には出ない。methods.csv の unresolvedCause 列で見る
if grep -q "^UserService.first(),dm.UserService,.*implementation is generated at compile time (Doma)" \
        "$(ls -d out/*/ | sort | tail -1)methods.csv"; then
    echo "  OK   @Dao の呼び出しは「実装は生成される（Doma）」の注記で出る"
else
    echo "  NG   @Dao の呼び出しに「実装は生成される（Doma）」の注記がありません"; fail=1
fi

# 親を付け替える（型階層が変わる）。全件解析には切り替えず、付け替えた型とその部分型を使うファイルだけを解析し直す
# （docs/cache-unification-qa.md の Q145）。C の親を P から Q に変えると、C・C の部分型 D・それらを使う UseC・UseD の
# 呼び出し先（c.m() は P#m から Q#m へ）が変わる。P・Q だけを使う UseP は解析し直さない
setup_hierarchy_net() {
    jfile hn/P.java <<'EOF'
package hn;
public class P { public void m() { } }
EOF
    jfile hn/Q.java <<'EOF'
package hn;
public class Q { public void m() { } }
EOF
    jfile hn/C.java <<'EOF'
package hn;
public class C extends P { }
EOF
    jfile hn/D.java <<'EOF'
package hn;
public class D extends C { }
EOF
    jfile hn/UseC.java <<'EOF'
package hn;
public class UseC { void go(C c) { c.m(); } }
EOF
    jfile hn/UseD.java <<'EOF'
package hn;
public class UseD { void go(D d) { d.m(); } }
EOF
    jfile hn/UseP.java <<'EOF'
package hn;
public class UseP { void go(P p, Q q) { p.m(); q.m(); } }
EOF
}
edit_hierarchy_net() {
    sed -i 's/public class C extends P/public class C extends Q/' work/src/hn/C.java
}
case_of "親を付け替える（型階層が変わっても全件にしない）" edit_hierarchy_net yes setup_hierarchy_net
if [ "$INC_PARSED" = 4 ]; then
    echo "  OK   解析し直したのは付け替えた C と、部分型の D、それらを使う UseC・UseD の 4 件（新規解析=$INC_PARSED）"
else
    echo "  NG   親を付け替えたときの解析し直しが 4 件ではありません（新規解析=$INC_PARSED）"; fail=1
fi

# 中間のインターフェースを足す（I を J の子にする）。I を実装する型とその利用者だけを解析し直す
setup_hierarchy_iface() {
    jfile hi/J.java <<'EOF'
package hi;
public interface J { default void j() { } }
EOF
    jfile hi/I.java <<'EOF'
package hi;
public interface I { void i(); }
EOF
    jfile hi/Impl.java <<'EOF'
package hi;
public class Impl implements I { public void i() { } }
EOF
    jfile hi/UseImpl.java <<'EOF'
package hi;
public class UseImpl {
    void take(J j) { j.j(); }
    void take(Object o) { }
    void go(Impl x) { take(x); }
}
EOF
    jfile hi/UseJ.java <<'EOF'
package hi;
public class UseJ { void go(J j) { j.j(); } }
EOF
}
edit_hierarchy_iface() {
    sed -i 's/public interface I {/public interface I extends J {/' work/src/hi/I.java
}
case_of "インターフェースに親を足す（選ばれるオーバーロードが変わる）" edit_hierarchy_iface yes setup_hierarchy_iface
if [ "$INC_PARSED" = 3 ]; then
    echo "  OK   解析し直したのは親を足した I と、実装する Impl、Impl を使う UseImpl の 3 件（新規解析=$INC_PARSED）"
else
    echo "  NG   インターフェースに親を足したときの解析し直しが 3 件ではありません（新規解析=$INC_PARSED）"; fail=1
fi
fi   # -- I 行に載らない依存（新しい型と型階層・Doma・親の付け替え）

if section "I 行に載らない依存（依存 jar が無いときのバッチ・選ばれなかったオーバーロード・親型の本体）"; then
# 依存 jar が無いときの事実がバッチの組み方に依らない（docs/cache-unification-qa.md の Q79）。JDT は、無いパッケージの
# 名前を回復するために作った型を、同じバッチの中で使い回す。型の文脈で org.missing.pkg.Type と書いた A1Type が同じ
# バッチで先に解析されると、式の中の org.missing.pkg.Type.staticCall()（B2Expr）は「org.missing.pkg.Type cannot be
# resolved to a type」になり、名前 org.missing に回復した型 org.missing が付く。B2Expr だけを解析し直す差分更新では
# 「org.missing cannot be resolved」で、回復した型も無い。以前は B2Expr の I 行（依存する型と解決できなかった名前）が
# 全件解析と食い違った（全件解析は全ファイルを 1 つのバッチで、パスの順に解析する）
setup_batch_nojar() {
    jfile bat/A1Type.java <<'EOF'
package bat;
public class A1Type {
    Object k = org.missing.pkg.Type.class;
    org.missing.pkg.Type field;
    void f(org.missing.pkg.Type t) { t.run(); }
    org.missing.other.Ret g() { return null; }
}
EOF
    jfile bat/B2Expr.java <<'EOF'
package bat;
public class B2Expr {
    void go() {
        org.missing.pkg.Type.staticCall();
        Object o = org.missing.pkg.Type.FIELD;
        System.out.println(org.missing.other.Ret.X);
    }
}
EOF
    jfile bat/C3User.java <<'EOF'
package bat;
public class C3User {
    void go(A1Type a) { a.g(); new B2Expr().go(); org.missing.pkg.Type.staticCall(); }
}
EOF
}
case_of "依存 jar が無いとき、式に完全修飾名を書いたファイルだけを解析し直す（バッチの組み方）" \
    "printf '\n// c\n' >> work/src/bat/B2Expr.java" no setup_batch_nojar
case_of "依存 jar が無いとき、型解決に失敗したファイルの 2 つを解析し直す（バッチの組み方）" \
    "printf '\n// c\n' >> work/src/bat/B2Expr.java; printf '\n// c\n' >> work/src/bat/C3User.java" no setup_batch_nojar

# 完全修飾名の途中のパッケージ（org.missing）に型ができる・無くなる。JDT がどこまでをパッケージとして読むかが変わり、
# 回復した型の名前（I 行の依存する型と、A1Type の org.missing.pkg.Type.class のノードの値）が org.missing から
# org.missing.pkg に変わる。解決できなかった名前（書かれた名前 org.missing.pkg.Type）は変わらず、足した型の名前（Foo）にも
# 当たらないので、以前は解析し直さずに古い名前が残った（docs/cache-unification-qa.md の Q80）
edit_batch_package() {
    jfile org/missing/Foo.java <<'EOF'
package org.missing;
public class Foo { }
EOF
}
case_of "依存 jar が無いとき、完全修飾名の途中のパッケージに型を足す" edit_batch_package yes setup_batch_nojar
case_of "依存 jar が無いとき、完全修飾名の途中のパッケージの型を消す" "rm -r work/src/org" yes \
    "setup_batch_nojar; edit_batch_package"

# 選ばれなかったオーバーロードの引数の型を消す。どの候補が選ばれるか（曖昧か）は、選ばれなかった候補の引数の型にも依る
# （x.m(null) は m(Y) と m(Z) で曖昧だが、Z を消すと m(Y) に決まる）。利用者のソースにも、選ばれた呼び出し先の鍵にも Z は
# 無い。以前は候補を宣言した型の形（Q44）が変わって連鎖していたので、形をやめたら候補の引数の型を I 行に数える
# （docs/cache-unification-qa.md の Q78）。new・継承したメソッド・単純名・static import・super.m()・super(...) の
# 探し方がそれぞれ違うので、利用者を別々のファイルにする（どれか 1 つでも解析し直さなければ全件解析と違う）
setup_overload() {
    for t in Y Z Y2 Z2 Y3 Z3 Y4 Z4 Y5 Z5; do
        printf 'package ovl;\npublic class %s { }\n' $t | jfile ovl/$t.java
    done
    printf 'package ovl;\npublic class C1 {\n    public C1(Y y) { }\n    public C1(Z z) { }\n}\n' | jfile ovl/C1.java
    printf 'package ovl;\npublic class S {\n    public void m(Z z) { }\n}\n' | jfile ovl/S.java
    printf 'package ovl;\npublic class X extends S {\n    public void m(Y y) { }\n}\n' | jfile ovl/X.java
    printf 'package ovl;\npublic class S2 {\n    public void q(Y2 y) { }\n    public void q(Z2 z) { }\n}\n' | jfile ovl/S2.java
    printf 'package ovl;\npublic class St {\n    public static void s(Y3 y) { }\n    public static void s(Z3 z) { }\n}\n' \
        | jfile ovl/St.java
    printf 'package ovl;\npublic class S3 {\n    public void r(Y4 y) { }\n    public void r(Z4 z) { }\n}\n' | jfile ovl/S3.java
    printf 'package ovl;\npublic class S5 {\n    public S5(Y5 y) { }\n    public S5(Z5 z) { }\n}\n' | jfile ovl/S5.java
    printf 'package ovu;\npublic class U1 {\n    void go() { new ovl.C1(null); }\n}\n' | jfile ovu/U1.java
    printf 'package ovu;\npublic class U2 {\n    void go(ovl.X x) { x.m(null); }\n}\n' | jfile ovu/U2.java
    printf 'package ovu;\nimport static ovl.St.s;\npublic class U3 {\n    void go() { s(null); }\n}\n' | jfile ovu/U3.java
    printf 'package ovu;\npublic class V extends ovl.S2 {\n    void go() { q(null); }\n}\n' | jfile ovu/V.java
    printf 'package ovu;\npublic class W extends ovl.S3 {\n    void go() { super.r(null); }\n}\n' | jfile ovu/W.java
    printf 'package ovu;\npublic class W2 extends ovl.S5 {\n    W2() { super(null); }\n}\n' | jfile ovu/W2.java
    # ラムダを渡す呼び出し。候補の関数型インターフェース Fn の形が変わると、どちらの k が選ばれるか（曖昧か）が変わる
    printf 'package ovl;\npublic interface Fn { void apply(); }\n' | jfile ovl/Fn.java
    printf 'package ovl;\npublic class K {\n    public void k(Runnable r) { }\n    public void k(Fn f) { }\n}\n' | jfile ovl/K.java
    printf 'package ovu;\npublic class L {\n    void go(ovl.K k) { k.k(() -> { }); }\n}\n' | jfile ovu/L.java
}
case_of "選ばれなかったオーバーロードの引数の型を消す（new・継承・単純名・static import・super）" \
    "rm work/src/ovl/Z.java work/src/ovl/Z2.java work/src/ovl/Z3.java work/src/ovl/Z4.java work/src/ovl/Z5.java" \
    yes setup_overload
case_of "ラムダを渡す呼び出しの、選ばれなかった候補の関数型インターフェースの形を変える" \
    "printf 'package ovl;\npublic interface Fn { void apply(int x); }\n' > work/src/ovl/Fn.java" yes setup_overload

# 親型の本体だけを変える。部分型 Sub も変わった型になり、Sub だけを参照する User（s.n() の n は Sub の宣言）も
# 解析し直す（何が変わったかは見ない）。以前は型の形の指紋で絞り、User を再利用していた（件数を 2 と見ていた）が、
# 絞り方で取りこぼしが続いたのでやめた。差分更新が全件解析と同じであることだけを見る
# （docs/cache-unification-qa.md の Q44・Q77）
setup_body_only() {
    jfile bod/Base.java <<'EOF'
package bod;
public class Base {
    public void m() { System.out.println(1); }
}
EOF
    jfile bod/Sub.java <<'EOF'
package bod;
public class Sub extends Base {
    public void n() { m(); }
}
EOF
    jfile bod/User.java <<'EOF'
package bod;
public class User {
    void go(Sub s) { s.n(); }
}
EOF
}
edit_body_only() {
    sed -i 's/println(1)/println(2)/' work/src/bod/Base.java
}
case_of "親型のメソッドの本体だけを変える" edit_body_only yes setup_body_only
fi   # -- I 行に載らない依存（依存 jar が無いときのバッチ・選ばれなかったオーバーロード・親型の本体）

# --- 型の形をやめたあとのレビューで見つかった取りこぼし（docs/cache-unification-qa.md の Q83〜Q87）--------
# どれも 1cba882 では「差分更新と全件解析が違う」で落ちる

if section "型の形をやめたあとの取りこぼし（宣言の型の隠蔽・jar の親の親・jar とソースの変化の重なり）"; then
# 中身の変わっていないファイルの宣言が変わる。p.X は import q.* の Foo を宣言に使っていたが、同じパッケージに足した
# p.Foo に隠される（JLS 6.4.1）。X は新しい p.Foo の単純名を I 行に持つので解析し直すが、中身は変わっていないので、
# 以前は定数の値が変わったときにしか X の型を変わった型にせず、X だけを使う r.U（q.Foo を渡す x.m(f)・x.f.run()・
# x.get().run()）を解析し直さなかった。今は自分の宣言の指紋（宣言の鍵と修飾子と定数の値。I 行の 3 列目）が
# 前回と違えば変わった型にする（Q83）。戻り値の型は H・D・V 行に無い（D 行はアノテーションの付いたメソッドにだけ
# 戻り値の型を書く）ので、行から作る指紋では拾えない
setup_shadow_decl() {
    printf 'package q;\npublic class Foo { public void run() { } }\n' | jfile q/Foo.java
    jfile p/X.java <<'EOF'
package p;
import q.*;
public class X {
    public Foo f;
    public void m(Foo foo) { System.out.println("foo"); }
    public void m(Object o) { System.out.println("obj"); }
    public Foo get() { return null; }
}
EOF
    printf 'package r;\npublic class U1 { void go(p.X x, q.Foo f) { x.m(f); } }\n' | jfile r/U1.java
    printf 'package r;\npublic class U2 { void go(p.X x) { x.f.run(); } }\n' | jfile r/U2.java
    printf 'package r;\npublic class U3 { void go(p.X x) { x.get().run(); } }\n' | jfile r/U3.java
}
case_of "同じパッケージに足した型が、中身の変わっていないファイルの宣言の型を隠す（引数・フィールド・戻り値）" \
    "printf 'package p;\npublic class Foo { public void run() { System.out.println(); } }\n' > work/src/p/Foo.java" \
    yes setup_shadow_decl

# jar の型の親（別の jar の型）にメソッドを足す。l1.Mid（l1.jar）の親 l2.Top（l2.jar）に m(String) を足すと、
# app.U の s.m("x") の解決先が変わる。
#   jar2a: ソースの app.Sub extends l1.Mid。Sub の H 行には直接の親 l1.Mid しか無く、l2 のパッケージに当たらない。
#          Sub は l2.Top を I 行に持つので jar の変化で解析し直すが、以前は中身が変わっていなければ Sub の型を
#          変わった型にしなかったので、Sub だけを使う U を解析し直さなかった。今は jar の変化で解析し直したファイルの型は
#          変わった型にする（Q84）
#   jar2b: U が jar の型 l1.Mid を直接使う。以前は U の I 行に l1.Mid しか無く、l2 のパッケージに当たらなかった。
#          今は jar の型の推移的な親型も I 行に数える（Q86）
make_chain_jars() {   # $1 = l2.Top の本体。l1.jar は最初の 1 回だけ作る（変わるのは l2.jar だけ）
    rm -rf jarchain && mkdir -p jarchain/src/l1 jarchain/src/l2 jarchain/c1 jarchain/c2 work/lib
    printf 'package l2;\npublic class Top { %s }\n' "$1" > jarchain/src/l2/Top.java
    printf 'package l1;\npublic class Mid extends l2.Top { public void m(Object o) { } }\n' > jarchain/src/l1/Mid.java
    "$JAVAC_BIN" -d jarchain/c2 jarchain/src/l2/Top.java \
        && ( cd jarchain/c2 && "$JAR_BIN" cf ../../work/lib/l2.jar l2 ) \
        || { echo "  NG   jar を作れませんでした"; fail=1; }
    if [ ! -f work/lib/l1.jar ]; then
        "$JAVAC_BIN" -cp jarchain/c2 -d jarchain/c1 jarchain/src/l1/Mid.java \
            && ( cd jarchain/c1 && "$JAR_BIN" cf ../../work/lib/l1.jar l1 ) \
            || { echo "  NG   jar を作れませんでした"; fail=1; }
    fi
    rm -rf jarchain
}
setup_jar_chain_sub() {
    make_chain_jars ''
    printf 'package app;\npublic class Sub extends l1.Mid { }\n' | jfile app/Sub.java
    printf 'package app;\npublic class U { public void go(Sub s) { s.m("x"); } }\n' | jfile app/U.java
}
setup_jar_chain_direct() {
    make_chain_jars ''
    printf 'package app;\npublic class U { public void go(l1.Mid s) { s.m("x"); } }\n' | jfile app/U.java
}
# jar の中身の更新時刻が同じ秒に収まっても指紋（中のクラスの一覧と内容）で変化を見るので、待たない
case_of "jar の親の親（別の jar）にメソッドを足す（ソースの部分型を使うファイル）" \
    "make_chain_jars 'public void m(String s) { }'" yes setup_jar_chain_sub
case_of "jar の型の親（別の jar）にメソッドを足す（jar の型を使うファイル）" \
    "make_chain_jars 'public void m(String s) { }'" yes setup_jar_chain_direct

# jar の変化とソースの変化の両方に触れるファイル。Sub は I 行に l2.Top（jar）と、同じ実行で変わった
# ソースの型（app.T・パッケージ util・コンパイルエラーのあるファイルの app.X）の両方を持つ。以前は選ばれた理由が
# ソースの側になり、jar の変化による連鎖（Q84）が付かず、Sub だけを使う U を解析し直さなかった。今は選ばれた
# 理由に依らず、旧キャッシュで変わった jar に触れていたファイルの型を変わった型にする（Q89）。
# Sub が m(Object) を上書きしているので、U の呼び出しは Sub.m に結び付き、U の I 行は jar に触れない
setup_jar_chain_and_source() {
    make_chain_jars ''
    printf 'package app;\npublic class T { }\n' | jfile app/T.java
    printf 'package app;\npublic class Sub extends l1.Mid { T t; public void m(Object o) { } }\n' | jfile app/Sub.java
    printf 'package app;\npublic class U { public void go(Sub s) { s.m("x"); } }\n' | jfile app/U.java
}
setup_jar_chain_and_star() {
    make_chain_jars ''
    printf 'package util;\npublic class Other { }\n' | jfile util/Other.java
    printf 'package app;\nimport util.*;\npublic class Sub extends l1.Mid { public void m(Object o) { } }\n' | jfile app/Sub.java
    printf 'package app;\npublic class U { public void go(Sub s) { s.m("x"); } }\n' | jfile app/U.java
}
setup_jar_chain_and_error() {
    make_chain_jars ''
    printf 'package app;\npublic class X { public static void x() { } zz.Missing broken; }\n' | jfile app/X.java
    printf 'package app;\npublic class Sub extends l1.Mid { public void m(Object o) { X.x(); } }\n' | jfile app/Sub.java
    printf 'package app;\npublic class U { public void go(Sub s) { s.m("x"); } }\n' | jfile app/U.java
}
case_of "jar の親の親の変化と、同じファイルが使うソースの型の変化が重なる" \
    "make_chain_jars 'public void m(String s) { }' && printf '\n// comment only\n' >> work/src/app/T.java" \
    yes setup_jar_chain_and_source
case_of "jar の親の親の変化と、同じファイルのオンデマンド import のパッケージの変化が重なる" \
    "make_chain_jars 'public void m(String s) { }' && printf '\n// comment only\n' >> work/src/util/Other.java" \
    yes setup_jar_chain_and_star
case_of "jar の親の親の変化だけ（同じファイルがコンパイルエラーのあるファイルを使う）" \
    "make_chain_jars 'public void m(String s) { }'" yes setup_jar_chain_and_error
fi   # -- 型の形をやめたあとの取りこぼし（宣言の型の隠蔽・jar の親の親・jar とソースの変化の重なり）

if section "型の形をやめたあとの取りこぼし（型引数にだけ現れる型・jar のパッケージと同じ名前の型）"; then
# 型引数にだけ現れる型の親を変える。Foo extends Bar をやめると、U1〜U4 の解決が変わる。どのファイルのソースにも
# Foo は無い（式の型の型引数 List<Foo>・Box<Foo> と、ArrayList<Foo> の add(int, E) の E）。以前は式の型を消去で
# 数えていたので List・Box しか I 行に無く、java.* の型が宣言する候補（ArrayList の add）は見ていなかった。
# 今は式と型の節の型の型引数も数え、呼び出しの候補は型引数を付けたまま辿る（java.* の型の候補は、型引数を
# 置き換えた java.* でない引数の型だけ）（Q85）
setup_type_args() {
    printf 'package tya;\npublic class Bar { }\n' | jfile tya/Bar.java
    printf 'package tya;\npublic class Foo extends Bar { }\n' | jfile tya/Foo.java
    printf 'package tya;\npublic class A {\n    public java.util.List<Foo> foos() { return null; }\n    public Box<Foo> box() { return null; }\n}\n' \
        | jfile tya/A.java
    jfile tya/X.java <<'EOF'
package tya;
public class X {
    public void m(java.util.Collection<? extends Bar> c) { System.out.println("coll"); }
    public void m(Object o) { System.out.println("obj"); }
}
EOF
    jfile tya/Box.java <<'EOF'
package tya;
public class Box<T> {
    public void put(T t) { System.out.println("t"); }
    public void put(Bar b) { System.out.println("bar"); }
}
EOF
    jfile tya/S.java <<'EOF'
package tya;
public class S extends java.util.ArrayList<Foo> {
    public void add(int i, Bar b) { System.out.println("bar"); }
}
EOF
    printf 'package tyu;\npublic class U1 { void go(tya.X x, tya.A a) { x.m(a.foos()); } }\n' | jfile tyu/U1.java
    printf 'package tyu;\npublic class U2 { void go(tya.A a) { a.box().put(null); } }\n' | jfile tyu/U2.java
    printf 'package tyu;\npublic class U3 { void go(tya.A a) { for (tya.Bar b : a.foos()) { System.out.println(b); } } }\n' \
        | jfile tyu/U3.java
    printf 'package tyu;\npublic class U4 { void go(tya.S s) { s.add(0, null); } }\n' | jfile tyu/U4.java
}
case_of "型引数にだけ現れる型の親を変える（式の型の型引数・型引数を置き換えた候補・java.* の型の候補）" \
    "sed -i 's/ extends Bar//' work/src/tya/Foo.java" yes setup_type_args

# jar のパッケージ a.b と同じ名前の型 a.b（パッケージ a のクラス b）をソースに足す。u.U の a.b.C.m() は jar の a.b.C の
# 呼び出しからエラーに変わる（JLS 6.5.2・7.1）。U の I 行には a.b.C があるが、足した型 a.b は I 行のどの型とも
# 一致しなかった。今は I 行の型の名前の頭の部分が変わった型でも触れているとみなす（Q87）。
# a.b.C がソースにあると、パッケージ a.b のファイル自身のエラー（「パッケージが型と衝突する」）は同じバッチで先に a.b を
# 解析したときにしか出ない（JDT の振る舞い。解析し直しても出ない）ので、題材は jar に置く
setup_pkg_type() {
    rm -rf jarpkg && mkdir -p jarpkg/src/a/b jarpkg/classes work/lib
    printf 'package a.b;\npublic class C { public static void m() { } }\n' > jarpkg/src/a/b/C.java
    "$JAVAC_BIN" -d jarpkg/classes jarpkg/src/a/b/C.java \
        && ( cd jarpkg/classes && "$JAR_BIN" cf ../../work/lib/ab.jar a ) \
        || { echo "  NG   jar を作れませんでした"; fail=1; }
    rm -rf jarpkg
    printf 'package a;\npublic class A0 { }\n' | jfile a/A0.java
    printf 'package u;\npublic class U { void go() { a.b.C.m(); } }\n' | jfile u/U.java
}
case_of "jar のパッケージ a.b と同じ名前の型 a.b をソースに足す" \
    "printf 'package a;\npublic class b { }\n' > work/src/a/b.java" yes setup_pkg_type
fi   # -- 型の形をやめたあとの取りこぼし（型引数にだけ現れる型・jar のパッケージと同じ名前の型）

# --- 8 回目のレビューで見つかった、パッケージ・jar・解析の失敗の取りこぼし ----------------------------
# どれも 40b235e では「差分更新と全件解析が違う」で落ちる（docs/cache-unification-qa.md の Q90〜）

# jarsrc/<名前>/ のソースを work/lib/<名前>.jar にする。$2 はコンパイルのクラスパス（jar に入れない）
lib_jar() {   # $1=jar の名前  [$2=クラスパス]
    rm -rf jarbuild && mkdir -p jarbuild work/lib
    "$JAVAC_BIN" -nowarn -d jarbuild ${2:+-cp "$2"} $(find "jarsrc/$1" -name '*.java') \
        && ( cd jarbuild && "$JAR_BIN" cf "../work/lib/$1.jar" . ) \
        || { echo "  NG   jar $1 を作れませんでした"; fail=1; }
    rm -rf jarbuild
}
jsrc() {   # $1=jarsrc からの相対パス。本文は標準入力
    mkdir -p "jarsrc/$(dirname "$1")"
    cat > "jarsrc/$1"
}

if section "パッケージ・jar・解析の失敗の取りこぼし（static import・入れ子の型・唯一の下のパッケージ・package-info）"; then
# jar の型のメンバーを持ち込む import（import static org.lib.K.*）。I 行には org.lib.K.* と載るが、変わった jar の
# パッケージ org.lib とは名前が一致しないので、K が foo(String) を足しても X を解析し直さず、a.A.foo(Object) の
# 呼び出しのまま残った（全件解析は K.foo(String) を選ぶ）
setup_static_jar() {
    rm -rf jarsrc
    printf 'package org.lib;\npublic class K {\n    public static void bar() { }\n}\n' | jsrc sk/org/lib/K.java
    lib_jar sk
    printf 'package a;\npublic class A { public static void foo(Object o) { } }\n' | jfile a/A.java
    printf 'package p;\nimport static a.A.*;\nimport static org.lib.K.*;\npublic class X { void go() { foo("x"); } }\n' \
        | jfile p/X.java
}
edit_static_jar() {
    printf 'package org.lib;\npublic class K {\n    public static void bar() { }\n    public static void foo(String s) { }\n}\n' \
        | jsrc sk/org/lib/K.java
    lib_jar sk
}
case_of "static オンデマンド import した jar の型にオーバーロードを足す" edit_static_jar yes setup_static_jar

# 入れ子の型のオンデマンド import（import org.lib.Outer.*）。jar の Outer が入れ子の型 Helper を足すと、import q.* の
# q.Helper と曖昧になる（全件解析はエラー）のに、X を解析し直さなかった
setup_nested_jar() {
    rm -rf jarsrc
    printf 'package org.lib;\npublic class Outer {\n}\n' | jsrc nj/org/lib/Outer.java
    lib_jar nj
    printf 'package q;\npublic class Helper { public void run() { } }\n' | jfile q/Helper.java
    printf 'package p;\nimport q.*;\nimport org.lib.Outer.*;\npublic class X { void go(Helper h) { h.run(); } }\n' \
        | jfile p/X.java
}
edit_nested_jar() {
    printf 'package org.lib;\npublic class Outer {\n    public static class Helper { public void run() { } }\n}\n' \
        | jsrc nj/org/lib/Outer.java
    lib_jar nj
}
case_of "入れ子の型をオンデマンド import した jar の型に入れ子の型を足す" edit_nested_jar yes setup_nested_jar

# import static org.lib.K.* の K（sk2.jar）の親 org.other.Base（別の sk1.jar）が foo(String) を足す。変わった jar は
# sk1 だけで、X の I 行には K も Base も無かった（今は import が名指す型とその jar の親型を I 行に数える）
setup_static_jar_parent() {
    rm -rf jarsrc
    printf 'package org.other;\npublic class Base {\n}\n' | jsrc sk1/org/other/Base.java
    lib_jar sk1
    printf 'package org.lib;\npublic class K extends org.other.Base {\n    public static void bar() { }\n}\n' \
        | jsrc sk2/org/lib/K.java
    lib_jar sk2 work/lib/sk1.jar
    printf 'package a;\npublic class A { public static void foo(Object o) { } }\n' | jfile a/A.java
    printf 'package p;\nimport static a.A.*;\nimport static org.lib.K.*;\npublic class X { void go() { foo("x"); } }\n' \
        | jfile p/X.java
}
edit_static_jar_parent() {
    printf 'package org.other;\npublic class Base {\n    public static void foo(String s) { }\n}\n' \
        | jsrc sk1/org/other/Base.java
    lib_jar sk1
}
case_of "static オンデマンド import した jar の型の親（別の jar）にオーバーロードを足す" \
    edit_static_jar_parent yes setup_static_jar_parent

# import a.* のパッケージ a が下のパッケージ a.b だけでできている。a.b が無くなると、全件解析は「import a を解決できない」の
# エラーを出すのに、I 行の a.* はどの変わった型・パッケージにも当たらなかった（できた・無くなったパッケージも見る）
setup_subpackage_only() {
    printf 'package a.b;\npublic class C { public static void k() { } }\n' | jfile a/b/C.java
    printf 'package u;\nimport a.*;\npublic class U { void go() { } }\n' | jfile u/U.java
}
case_of "オンデマンド import したパッケージの唯一の下のパッケージを消す" "rm -rf work/src/a" yes setup_subpackage_only

setup_subpackage_only_jar() {
    rm -rf jarsrc
    printf 'package a.b;\npublic class C { public static void k() { } }\n' | jsrc spj/a/b/C.java
    lib_jar spj
    printf 'package u;\nimport a.*;\npublic class U { void go() { } }\n' | jfile u/U.java
}
case_of "オンデマンド import したパッケージの唯一の下のパッケージを持つ jar を消す" "rm -f work/lib/spj.jar" yes \
    setup_subpackage_only_jar

# package-info.java は H 行を持たないので自分のパッケージが分からず、同じパッケージに足した型による名前の隠蔽
# （import q.* の q.Ann を p.Ann が隠す）を見ていなかった。自分のパッケージが分からなければ、どのパッケージでもありうる
# とみなす
setup_package_info() {
    printf 'package q;\nimport java.lang.annotation.*;\n@Target(ElementType.PACKAGE)\npublic @interface Ann { }\n' \
        | jfile q/Ann.java
    printf '@Ann\npackage p;\nimport q.*;\n' | jfile p/package-info.java
    printf 'package p;\npublic class A { public void m() { } }\n' | jfile p/A.java
}
case_of "package-info.java のオンデマンド import を同じパッケージに足した型が隠す" \
    "printf 'package p;\npublic class Ann { public static void z() { } }\n' > work/src/p/Ann.java" yes setup_package_info

setup_package_info_jar() {
    rm -rf jarsrc
    printf 'package org.lib;\npublic class K { public static void bar() { } }\n' | jsrc pij/org/lib/K.java
    lib_jar pij
    setup_package_info
}
edit_package_info_jar() {
    printf 'package p;\npublic class Ann { public static void z() { } }\n' | jsrc pij/p/Ann.java
    lib_jar pij
}
case_of "package-info.java のオンデマンド import を jar が同じパッケージに足した型が隠す" \
    edit_package_info_jar yes setup_package_info_jar
fi   # -- パッケージ・jar・解析の失敗の取りこぼし（static import・入れ子の型・唯一の下のパッケージ・package-info）

# --- Issue #171: JDT（java.util.zip.ZipFile）が受け付けない壊れ方の jar ---------------------------------------
# ZipDirectory（ファイルのバイトから読む目次）は ZipFile の検査の一部（圧縮方式・暗号化の印・終わりの記録のコメント長・
# 項目のコメントの UTF-8）をしないので、JDT が「読めない」としてクラスパスから外した jar に普通の指紋を作っていた。
# 「依存 jar を読めません」の警告が出ず、同じ目次（名前・大きさ・CRC）の正しい jar に直しても指紋が変わらず、差分更新は
# BINDING_FAILED とコンパイルエラーのまま残った。今は指紋を作る前に ZipFile で開いて閉じ、開けなければ読めない jar の
# 道（警告・空の指紋＝毎回変わった扱い）に乗せる（docs/cache-dependency-jars-qa.md の Q22）
if section "Issue #171: JDT が受け付けない壊れ方の jar"; then
break_jar() {   # $1=元の jar  $2=書き出す jar  $3=壊し方（method / encrypted / comment / entcomment）。目次の名前・大きさ・CRC は変えない
    python3 - "$1" "$2" "$3" <<'PY'
import struct, sys
src, dst, kind = sys.argv[1], sys.argv[2], sys.argv[3]
b = bytearray(open(src, 'rb').read())
end = b.rfind(b'PK\x05\x06')
cenlen = struct.unpack_from('<I', b, end + 12)[0]
cenpos = end - cenlen
def each_entry():
    pos = cenpos
    while pos < end:
        assert b[pos:pos + 4] == b'PK\x01\x02'
        n, e, c = struct.unpack_from('<HHH', b, pos + 28)
        yield pos, struct.unpack_from('<I', b, pos + 42)[0], n, e, c
        pos += 46 + n + e + c
if kind == 'method':        # 圧縮方式を bzip2（12）にする（目次と各項目の頭の両方）
    for pos, loc, n, e, c in each_entry():
        struct.pack_into('<H', b, pos + 10, 12)
        struct.pack_into('<H', b, loc + 8, 12)
elif kind == 'encrypted':   # 暗号化の印（汎用フラグの bit 0）を立てる
    for pos, loc, n, e, c in each_entry():
        struct.pack_into('<H', b, pos + 8, struct.unpack_from('<H', b, pos + 8)[0] | 1)
        struct.pack_into('<H', b, loc + 6, struct.unpack_from('<H', b, loc + 6)[0] | 1)
elif kind == 'comment':     # 終わりの記録のコメント長を、ファイルの終わりを越える値にする
    struct.pack_into('<H', b, end + 20, 0xFFFF)
elif kind == 'entcomment':  # 最初の項目のコメントを UTF-8 でないバイトにする（目次に 1 バイト挿す）
    pos, loc, n, e, c = next(each_entry())
    struct.pack_into('<H', b, pos + 32, c + 1)
    b[pos + 46 + n + e + c: pos + 46 + n + e + c] = b'\xff'
    struct.pack_into('<I', b, b.rfind(b'PK\x05\x06') + 12, cenlen + 1)
else:
    raise SystemExit('unknown kind ' + kind)
open(dst, 'wb').write(b)
PY
}
setup_broken_jar() {   # $1=壊し方
    rm -rf jarsrc
    printf 'package org.lib;\npublic class K { public static void bar() { } }\n' | jsrc bj/org/lib/K.java
    lib_jar bj
    cp work/lib/bj.jar good-bj.jar
    break_jar good-bj.jar work/lib/bj.jar "$1"
    printf 'package p;\npublic class X { void go() { org.lib.K.bar(); } }\n' | jfile p/X.java
}
edit_broken_jar() {   # 壊れた jar で解析した実行（out.log）に「依存 jar を読めません」の警告が出ていること。そのうえで正しい jar に直す
    if grep -q "Cannot read a dependency jar" out.log; then
        echo "  OK   JDT の読めない jar を「依存 jar を読めません」と警告する"
    else
        echo "  NG   JDT の読めない jar に警告が出ていません（ZipDirectory が読めるものとして扱っている）"; fail=1
    fi
    cp good-bj.jar work/lib/bj.jar
}
for kind in method encrypted comment entcomment; do
    case_of "JDT の読めない jar（$kind）を、同じ目次の正しい jar に直す" edit_broken_jar yes "setup_broken_jar $kind"
done
rm -f good-bj.jar
fi   # -- Issue #171: JDT が受け付けない壊れ方の jar

# --- Issue #179: 解決できない型が絡む結果は JDT の処理順（createASTs に渡した順）で変わる -------------------------
# 全件解析はソースの一覧の順に渡すが、パス3・4 の一覧は旧キャッシュのブロックの順（差分更新のたびに動く）だったので、
# 差分更新だけが全件解析と食い違った。今はどのパスの一覧も渡す前にソースの一覧の順に並べる（CacheUpdater#analyzeInBatches。
# docs/cache-unification-qa.md の Q137）
# 症状 1: 戻り値の型が無いパッケージを参照するメソッドの有無。JDT は Helper を先に解決すると run の宣言のバインディングを
# 捨て（BINDING_FAILED）、User を先に解決すると残す（RESOLVED）。User を先に書き換えてブロックを先頭に動かしてから l1 を消す
if section "Issue #179: 解析し直す順に依らない"; then
setup_order_return() {
    printf 'package l1.q;\npublic class Base2<T> { }\n' | jfile l1/q/Base2.java
    printf 'package b;\npublic interface Helper { default l1.q.Base2<String> run(Object p0) { return null; } }\n' \
        | jfile b/Helper.java
    printf 'package d;\npublic class User { void c4(b.Helper r) { r.run(null); } }\n' | jfile d/User.java
}
edit_order_return() {
    printf '// touched\n' >> work/src/d/User.java
    run mid.tsv || return
    rm -rf work/src/l1
}
case_of "戻り値の型が無いパッケージを参照するメソッドの有無が、解析し直す順に依らない" edit_order_return yes setup_order_return
# 症状 2: 無い型を引数に持つ候補（Base.run(Util2)）と、適用できる継承した候補（Helper3.run(int)）のどちらを選ぶか。
# Base か Shape を先に解決すると Base.run（Task2 はコンパイルエラー）、Task2 を先に解決すると Helper3.run。
# Task2 を先に書き換えてブロックを先頭に動かしてから Base を書き換える
setup_order_overload() {
    printf 'package l1.q;\npublic class Helper3 { public int run(int p0) { return 0; } }\n' | jfile l1/q/Helper3.java
    printf 'package a;\npublic class Base extends l1.q.Helper3 { public int run(a.Util2 p0) { return 0; } }\n' | jfile a/Base.java
    printf 'package a.x;\npublic class Shape extends a.Base { }\n' | jfile a/x/Shape.java
    printf 'package d;\npublic class Task2 { void c1(a.x.Shape r) { r.run(0); } }\n' | jfile d/Task2.java
}
edit_order_overload() {
    printf '// touched\n' >> work/src/d/Task2.java
    run mid.tsv || return
    printf '// touched\n' >> work/src/a/Base.java
}
case_of "無い型を引数に持つ候補と継承した候補のどちらを選ぶかが、解析し直す順に依らない" edit_order_overload no setup_order_overload
fi   # -- Issue #179: 解析し直す順に依らない

# --- Issue #180: 差分更新の取りこぼし（軽いもの） ---------------------------------------------------------------
# 1. package-info.java に宣言したクラス（JLS 7.4.1 は推奨しないだけで、書ける）の解析が失敗しても（1 万段の呼び出しで JDT が
#    溢れる）、そのパッケージが中身の分からないパッケージにならなかった（CacheUpdater#declaresNoType がファイル名だけで
#    「型を宣言しない」と決めていた）。get() の戻り値を変えても・ファイルを消しても、U を再利用して U.go → A.run のままだった
if section "Issue #180: 差分更新の取りこぼし（package-info のクラス・壊れたブロックの H 行・型引数の上限・型と衝突するパッケージ）"; then
setup_pkginfo_class() {
    {
        printf 'package p;\nclass Helper {\n    static A get() { return new A(); }\n    String chain() {\n        return new StringBuilder()'
        for ((i = 0; i < 10000; i++)); do printf '.append(%d)' "$i"; done
        printf '.toString();\n    }\n}\n'
    } | jfile p/package-info.java
    printf 'package p;\npublic class A { public void run() { } }\n' | jfile p/A.java
    printf 'package p;\npublic class B { public void run() { } }\n' | jfile p/B.java
    printf 'package p;\npublic class U { public void go() { Helper.get().run(); } }\n' | jfile p/U.java
}
check_pkginfo_failed() {   # 題材が効いていること: package-info.java の解析が失敗している（印のブロック）
    if grep -q "Analysis failed (skipped): src/p/package-info.java" out.log; then
        echo "  OK   package-info.java の解析が失敗している（題材が効いている）"
    else
        echo "  NG   package-info.java の解析が失敗していません（題材が効いていない）"; fail=1
    fi
}
edit_pkginfo_class() {
    check_pkginfo_failed
    sed -i 's/static A get() { return new A(); }/static B get() { return new B(); }/' work/src/p/package-info.java
}
case_of "package-info.java に宣言した、解析に失敗するクラスの戻り値を変える" edit_pkginfo_class yes setup_pkginfo_class
edit_pkginfo_delete() {
    check_pkginfo_failed
    rm work/src/p/package-info.java
}
case_of "package-info.java に宣言した、解析に失敗するクラスを消す" edit_pkginfo_delete yes setup_pkginfo_class

# 2. 同じ実行で消したファイルの、壊れたブロック（検査値が合わない）の H 行を信じていた。H 行が p.Base → p.Basx と化けていると
#    本当の型 p.Base が変わった型にならず、U を再利用して Base.run を解決済みのまま残した（全件解析は U のコンパイルエラー）。
#    今は壊れたブロックのパッケージを常に中身の分からないパッケージにする
setup_corrupt_deleted() {
    printf 'package p;\npublic class Base { public void run() { } }\n' | jfile p/Base.java
    # パッケージ p が無くならないように（無くなったパッケージに触れるファイルは別の規則で解析し直す）
    printf 'package p;\npublic class Other { }\n' | jfile p/Other.java
    printf 'package q;\npublic class U { public void go() { new p.Base().run(); } }\n' | jfile q/U.java
}
edit_corrupt_deleted() {
    sed -i 's/^H\tp\.Base\t/H\tp.Basx\t/' $(ls .cache/*/analysis-cache.tsv)
    rm work/src/p/Base.java
}
case_of "同じ実行で消したファイルの壊れたブロックの H 行を信じない" edit_corrupt_deleted yes setup_corrupt_deleted

# 3. 引数・戻り値・throws に現れないメソッドの型引数の上限（<T extends Comparable<? super Foo>> void m()）が I 行に載らなかった。
#    x.<Bar>m() の上限が合うかは Foo の親（型引数まで）に依る。Foo の親の型引数を変えると全件解析では U に上限の不一致の
#    エラーが出るが、差分更新は U を再利用した。ジェネリックなコンストラクタ（new <Bar>X()）も同じ
setup_method_type_param() {
    printf 'package p;\npublic class Base<T> { }\n' | jfile p/Base.java
    printf 'package p;\npublic class Foo extends Base<String> { }\n' | jfile p/Foo.java
    printf 'package p;\npublic class Bar implements Comparable<Base<String>> { public int compareTo(Base<String> o) { return 0; } }\n' \
        | jfile p/Bar.java
    printf 'package p;\npublic class X {\n    public <T extends Comparable<? super Foo>> void m() { }\n    public <T extends Comparable<? super Foo>> X() { }\n}\n' \
        | jfile p/X.java
    printf 'package q;\npublic class U { void go(p.X x) { x.<p.Bar>m(); }\n    void make() { new <p.Bar>p.X(); } }\n' | jfile q/U.java
}
case_of "メソッドの型引数の上限にだけ現れる型の親の型引数を変える" \
    "sed -i 's/Base<String>/Base<Integer>/' work/src/p/Foo.java" yes setup_method_type_param

# 型 a.b と衝突していたパッケージ a.b が無くなる（Q87 の逆向き）。型のファイル a/b.java の「パッケージと衝突する」エラーは
# JDT がフォルダを見て出すのでバッチに依らないのに、a/b.java は I 行が何にも当たらず、エラーのまま残った。
# 衝突していたパッケージのファイル（a/b/C.java）は JDT が型を落とすので H 行が無い。パッケージがあるかは置き場所の
# フォルダでも数える
setup_collision_vanish() {
    printf 'package a;\npublic class b { public static void m() { } }\n' | jfile a/b.java
    printf 'package u;\npublic class U { void go() { a.b.m(); } }\n' | jfile u/U.java
    printf 'package a.b;\npublic class C { public static void k() { } }\n' | jfile a/b/C.java
}
case_of "型と衝突していたパッケージを消す" "rm -rf work/src/a/b" yes setup_collision_vanish
fi   # -- Issue #180: 差分更新の取りこぼし（package-info のクラス・壊れたブロックの H 行・型引数の上限・型と衝突するパッケージ）

if section "Issue #180: 差分更新の取りこぼし（型と同じ名前のパッケージの jar・jar の無名パッケージ）"; then
# jar がパッケージ a.b を足す・消す。ソースの型 a.b のファイルの衝突のエラーが出る・消える
setup_collision_jar() {
    rm -rf jarsrc
    printf 'package z;\npublic class Z { }\n' | jsrc cz/z/Z.java
    lib_jar cz
    printf 'package a;\npublic class b { public static void m() { } }\n' | jfile a/b.java
    printf 'package app;\npublic class U { public void go() { a.b.m(); } }\n' | jfile app/U.java
}
edit_collision_jar() {
    printf 'package a.b;\npublic class Y { public static void k() { } }\n' | jsrc cab/a/b/Y.java
    lib_jar cab
}
case_of "型と同じ名前のパッケージを jar が足す" edit_collision_jar yes setup_collision_jar
setup_collision_jar_removed() {
    setup_collision_jar
    edit_collision_jar
}
case_of "型と同じ名前のパッケージを持つ jar を消す" "rm -f work/lib/cab.jar" yes setup_collision_jar_removed

# jar の無名パッケージ（デフォルトパッケージ）のクラス。L 行のパッケージに入らなかったので、変えても・足しても・
# 消しても、それを使う無名パッケージのソースを解析し直さなかった
setup_unnamed_jar() {
    rm -rf jarsrc
    printf 'public class Base { }\n' | jsrc unj/Base.java
    lib_jar unj
    printf 'public class Sub extends Base { public void m(Object o) { System.out.println(o); } }\n' | jfile Sub.java
    printf 'public class UseSub { public void go(Sub s) { s.m("x"); } }\n' | jfile UseSub.java
}
edit_unnamed_jar() {
    printf 'public class Base { public void m(String s) { } }\n' | jsrc unj/Base.java
    lib_jar unj
}
case_of "jar の無名パッケージのクラスにメソッドを足す" edit_unnamed_jar yes setup_unnamed_jar
case_of "jar の無名パッケージのクラスを消す" "rm -f work/lib/unj.jar" yes setup_unnamed_jar
setup_unnamed_shadow() {
    rm -rf jarsrc
    printf 'package z;\npublic class Z { }\n' | jsrc uns/z/Z.java
    lib_jar uns
    printf 'public class UseMath { public int go() { return Math.abs(1); } }\n' | jfile UseMath.java
}
edit_unnamed_shadow() {
    printf 'public class Math { public static int abs(int i) { return i; } }\n' | jsrc uns/Math.java
    lib_jar uns
}
case_of "jar が無名パッケージに java.lang の型を隠すクラスを足す" edit_unnamed_shadow yes setup_unnamed_shadow
rm -rf jarsrc
fi   # -- Issue #180: 差分更新の取りこぼし（型と同じ名前のパッケージの jar・jar の無名パッケージ）

if section "Issue #180: 差分更新の取りこぼし（解析に失敗するファイルの型・完全修飾名の頭の隠蔽）"; then
# 解析に失敗するファイル（JDT のスタックが溢れる深い式。Q62）の型。ブロックを書かないので H 行が無く、書き換えても・
# 消しても、その型を使うファイルを解析し直さなかった。今は印のブロックを書き、そのパッケージを中身の分からない
# パッケージ（変わった jar のパッケージと同じ扱い）にする
deep_base() {   # $1=Base に足すメソッド
    mkdir -p work/src/fl
    {
        printf 'package fl;\npublic class Base {\n    %s\n    String chain() {\n        return new StringBuilder()' "$1"
        for ((i = 0; i < 10000; i++)); do printf '.append(1)'; done
        printf '.toString();\n    }\n}\n'
    } > work/src/fl/Base.java
}
setup_failing() {
    printf 'package fl;\npublic class A { public void run() { } }\n' | jfile fl/A.java
    printf 'package fl;\npublic class B { public void run() { } }\n' | jfile fl/B.java
    printf 'package flu;\npublic class U { public void go(fl.Base b) { b.get().run(); } }\n' | jfile flu/U.java
    deep_base 'public A get() { return new A(); }'
}
case_of "解析に失敗するファイルのメソッドの戻り値の型を変える" \
    "deep_base 'public B get() { return new B(); }'" yes setup_failing
case_of "解析に失敗するファイルを消す" "rm -f work/src/fl/Base.java" yes setup_failing

# レビューでの追加。解析に失敗するファイルに 2 つ目のトップレベルの型を足すと、同じパッケージのファイルが解決できなかった
# 点のある名前（Base2.Inner。頭の区切りが同じパッケージの型の単純名）が解ける。以前は点の無い名前だけを同じパッケージの型の
# 候補として見ていた（StaleTypes#namesUnderOpaque）
deep_base_after() {   # $1=Base の後ろに足すトップレベルの型
    mkdir -p work/src/fl
    {
        printf 'package fl;\npublic class Base {\n    String chain() {\n        return new StringBuilder()'
        for ((i = 0; i < 10000; i++)); do printf '.append(1)'; done
        printf '.toString();\n    }\n}\n%s\n' "$1"
    } > work/src/fl/Base.java
}
setup_failing_nested() {
    printf 'package fl;\npublic interface I { Base2.Inner get(); }\n' | jfile fl/I.java
    printf 'package fl;\npublic class Impl { void go(I i) { i.get().run(); } }\n' | jfile fl/Impl.java
    deep_base_after ''
}
case_of "解析に失敗するファイルに足した型の入れ子の型を、同じパッケージのファイルが点のある名前で使う" \
    "deep_base_after 'class Base2 { static class Inner { void run() { } } }'" yes setup_failing_nested

# レビューでの追加。自分のパッケージにできた型 a は、完全修飾名 a.b.C の頭の a を隠す（JLS 6.5.2 で型が先）。自分の
# パッケージが変わった jar・中身の分からないパッケージにあるとき、以前はオンデマンド import と java.lang の型だけを見ていて、
# I 行がそれらを持たないインターフェースを解析し直さなかった（StaleTypes#touchesPackages）。jar の側は Q54 の続き
setup_qualified_head() {   # $1=U を置くパッケージ（空なら無名パッケージ）
    printf 'package a.b;\npublic class C { public static void k() { } }\n' | jfile a/b/C.java
    if [ -n "$1" ]; then
        printf 'package %s;\npublic interface U { default void go() { a.b.C.k(); } }\n' "$1" | jfile "$1/U.java"
    else
        printf 'public interface U { default void go() { a.b.C.k(); } }\n' | jfile U.java
    fi
}
setup_qualified_head_jar() {   # $1=U を置くパッケージ（空なら無名パッケージ）
    rm -rf jarsrc
    printf 'package z;\npublic class Z { }\n' | jsrc qh/z/Z.java
    lib_jar qh
    setup_qualified_head "$1"
}
edit_qualified_head_jar() {   # $1=jar に型 a を足すパッケージ（空なら無名パッケージ）
    if [ -n "$1" ]; then
        printf 'package %s;\npublic class a { }\n' "$1" | jsrc "qh/$1/a.java"
    else
        printf 'public class a { }\n' | jsrc qh/a.java
    fi
    lib_jar qh
}
case_of "jar が自分のパッケージに足した型が完全修飾名の頭を隠す" "edit_qualified_head_jar qp" yes \
    "setup_qualified_head_jar qp"
case_of "jar が無名パッケージに足した型が完全修飾名の頭を隠す" "edit_qualified_head_jar ''" yes \
    "setup_qualified_head_jar ''"
rm -rf jarsrc
setup_qualified_head_failing() {
    setup_qualified_head fl
    deep_base_after ''
}
case_of "解析に失敗するファイルに足した型が完全修飾名の頭を隠す" "deep_base_after 'class a { }'" yes \
    setup_qualified_head_failing
fi   # -- Issue #180: 差分更新の取りこぼし（解析に失敗するファイルの型・完全修飾名の頭の隠蔽）

# --- 3 回目のレビューで見つかった、I 行と型の形に載っていなかった依存 ---------------------
# どれも 52453ae では「差分更新と全件解析が違う」で落ちる（docs/cache-unification-qa.md の Q51〜Q54）。
# 型の形はやめた（Q77）が、同じ書き換えで差分更新が全件解析と同じであることを見続ける

if section "I 行と型の形に載っていなかった依存（可変長引数・拡張 for・switch・検査例外・アノテーション・可視性・jar・sealed）"; then
# 祖父母の型のメソッドを可変長引数にする。m(int[]) と m(int...) はキーが同じなので、型の形にも入っていなかった。
# U の d.m(1, 2) は D#m(long) の BINDING_FAILED から F#m(int[]) への呼び出しに変わる（JLS 15.12.2.4）
setup_varargs() {
    jfile vag/F.java <<'EOF'
package vag;
public class F {
    public void m(int[] a) { System.out.println(a); }
}
EOF
    jfile vag/D.java <<'EOF'
package vag;
public class D extends F {
    public void m(long x) { System.out.println(x); }
}
EOF
    jfile vag/U.java <<'EOF'
package vag;
public class U {
    public void go(D d) { d.m(1, 2); }
}
EOF
}
edit_varargs() { sed -i 's/int\[\] a/int... a/' work/src/vag/F.java; }
case_of "祖父母の型のメソッドを可変長引数にする" edit_varargs yes setup_varargs

# 拡張 for 文の式の型（a.getRepo() の Repo）を Iterable にする。Repo の名前は U のソースに無い。
# 全件解析では iterator() / hasNext() / next() の暗黙の呼び出しが増え、エラーが消える（JLS 14.14.2）
setup_foreach_type() {
    jfile fex/Repo.java <<'EOF'
package fex;
public class Repo { }
EOF
    jfile fex/A.java <<'EOF'
package fex;
public class A {
    public Repo getRepo() { return new Repo(); }
}
EOF
    jfile fex/U.java <<'EOF'
package fex;
public class U {
    public void go(A a) {
        for (Object s : a.getRepo()) { System.out.println(s); }
    }
}
EOF
}
edit_foreach_type() {
    jfile fex/Repo.java <<'EOF'
package fex;
public class Repo implements Iterable<Object> {
    public java.util.Iterator<Object> iterator() { return java.util.List.<Object>of().iterator(); }
}
EOF
}
case_of "拡張 for 文の式の型を Iterable にする" edit_foreach_type yes setup_foreach_type

# switch のセレクタの列挙型に定数を足す。s.kind() の型 Kind は U のソースに無い。case C のエラーが消える
setup_switch_enum() {
    jfile swe/Kind.java <<'EOF'
package swe;
public enum Kind { A, B }
EOF
    jfile swe/Src.java <<'EOF'
package swe;
public class Src { public Kind kind() { return Kind.A; } }
EOF
    jfile swe/U.java <<'EOF'
package swe;
public class U {
    public void go(Src s) {
        switch (s.kind()) { case C: System.out.println(1); break; default: System.out.println(2); }
    }
}
EOF
}
edit_switch_enum() { sed -i 's/A, B/A, B, C/' work/src/swe/Kind.java; }
case_of "switch のセレクタの列挙型に定数を足す" edit_switch_enum yes setup_switch_enum

# 呼び出し先の throws の型・throw する式の型を検査例外にする。どちらも U のソースに名前が無い。
# 全件解析では U に「例外を処理していない」エラーが出る（JLS 11.2）
setup_checked() {
    jfile chk/MyEx.java <<'EOF'
package chk;
public class MyEx extends RuntimeException { }
EOF
    jfile chk/D.java <<'EOF'
package chk;
public class D {
    public void m() throws MyEx { System.out.println(1); }
    public MyEx make() { return new MyEx(); }
}
EOF
    jfile chk/U.java <<'EOF'
package chk;
public class U {
    public void go(D d) { d.m(); }
    public void th(D d) { throw d.make(); }
}
EOF
}
edit_checked() { sed -i 's/extends RuntimeException/extends Exception/' work/src/chk/MyEx.java; }
case_of "例外の型を検査例外にする（throws と throw）" edit_checked yes setup_checked

# 引数・ローカル変数に付けたアノテーションの型を消す。アノテーションの型の名前は Name の節なので、
# 型の名前の節（SimpleType）では拾えていなかった
setup_ann_use() {
    jfile anu/Ann.java <<'EOF'
package anu;
public @interface Ann { }
EOF
    jfile anu/Loc.java <<'EOF'
package anu;
public @interface Loc { }
EOF
    jfile anu/U.java <<'EOF'
package anu;
public class U {
    public void m(@Ann String s) { System.out.println(s); }
}
EOF
    jfile anu/V.java <<'EOF'
package anu;
public class V {
    public void m() { @Loc String s = "x"; System.out.println(s); }
}
EOF
}
edit_ann_use() { rm work/src/anu/Ann.java work/src/anu/Loc.java; }
case_of "引数・ローカル変数のアノテーションの型を消す" edit_ann_use yes setup_ann_use

# 見えなかった型を public にする。完全修飾名で参照していた U は「The type vis.Hidden is not visible」で
# 型解決に失敗していて、I 行には vis.Hidden が無い。新しい型ではないので、新しい型の名前との突き合わせにも
# 当たらなかった。変わった型の名前と突き合わせる（Q53）
setup_visibility() {
    jfile vis/Hidden.java <<'EOF'
package vis;
class Hidden { public static void run() { System.out.println(1); } }
EOF
    jfile vis/Pub.java <<'EOF'
package vis;
public class Pub { }
EOF
    jfile vit/U.java <<'EOF'
package vit;
public class U {
    public void go() { vis.Hidden.run(); }
}
EOF
    jfile vit/U2.java <<'EOF'
package vit;
import vis.Hidden;
public class U2 {
    public void go() { Hidden.run(); }
}
EOF
}
edit_visibility() { sed -i 's/^class Hidden/public class Hidden/' work/src/vis/Hidden.java; }
case_of "見えなかった型を public にする（完全修飾名と import）" edit_visibility yes setup_visibility

# 同じパッケージの型を jar に足す。jsp.Main の Helper は import jsq.* の jsq.Helper だったが、jar の
# jsp.Helper（同じパッケージ）に隠される（JLS 6.4.1）。jar の型は新しい型として数えられないので、
# 自分のパッケージが変わった jar のパッケージなら、オンデマンド import を持つブロックを解析し直す（Q54）
setup_jar_split() {
    mkdir -p work/lib
    jfile jsq/Helper.java <<'EOF'
package jsq;
public class Helper { public static void work() { System.out.println(1); } }
EOF
    jfile jsp/Main.java <<'EOF'
package jsp;
import jsq.*;
public class Main {
    void go() { Helper.work(); }
}
EOF
}
edit_jar_split() {
    rm -rf jarsplit && mkdir -p jarsplit/src/jsp jarsplit/classes
    cat > jarsplit/src/jsp/Helper.java <<'EOF'
package jsp;
public class Helper { public static void work() { } }
EOF
    "$JAVAC_BIN" -d jarsplit/classes jarsplit/src/jsp/Helper.java \
        && ( cd jarsplit/classes && "$JAR_BIN" cf ../../work/lib/split.jar jsp ) \
        || { echo "  NG   jar を作れませんでした"; fail=1; }
    rm -rf jarsplit
}
case_of "同じパッケージの型を jar に足す（import q.* を隠す）" edit_jar_split yes setup_jar_split

# sealed の permits に部分型を足す。U の switch は A1・A2・B で網羅的だったが、A が A3 も許すと網羅的でなくなる
# （JLS 14.11.1.1）。A.java を書き換えるので A とその部分型（A1・A2）は変わった型になり、それらを case に書いた U を解析し直す
setup_sealed() {
    jfile sld/S.java <<'EOF'
package sld;
public sealed interface S permits A, B { }
EOF
    jfile sld/A.java <<'EOF'
package sld;
public sealed interface A extends S permits A1, A2 { }
EOF
    jfile sld/A1.java <<'EOF'
package sld;
public record A1() implements A { }
EOF
    jfile sld/A2.java <<'EOF'
package sld;
public record A2() implements A { }
EOF
    jfile sld/B.java <<'EOF'
package sld;
public record B() implements S { }
EOF
    jfile sld/U.java <<'EOF'
package sld;
public class U {
    public int go(S s) {
        return switch (s) { case A1 a -> 1; case A2 a -> 2; case B b -> 3; };
    }
}
EOF
}
edit_sealed() {
    sed -i 's/permits A1, A2/permits A1, A2, A3/' work/src/sld/A.java
    jfile sld/A3.java <<'EOF'
package sld;
public record A3() implements A { }
EOF
}
case_of "sealed の permits に部分型を足す（switch の網羅性）" edit_sealed yes setup_sealed
fi   # -- I 行と型の形に載っていなかった依存（可変長引数・拡張 for・switch・検査例外・アノテーション・可視性・jar・sealed）

# --- 親型の私的メンバー（docs/cache-unification-qa.md の Q51・Q77）--------------------------------
# 親型に足した私的メンバーのうち、親の親のメンバーと名前の当たるものは、部分型から親のメンバーを隠す・継承を止めるので、
# 部分型 C だけを参照する X の解決が変わる（X は P を参照していない）。以前は型の形にこれらの私的メンバーだけを入れて
# 連鎖させていた。今は P が変われば部分型 C も変わった型になるので、何を足しても X を解析し直す。
# 題材: G <- P <- C（別ファイル）、X は別のパッケージ
if section "親型の私的メンバー（親の親のメンバーを隠す）"; then
setup_private_base() {
    jfile prv/G.java <<'EOF'
package prv;
public class G {
    public int f;
    public static class Inner { public static void run() { System.out.println("gi"); } }
    public void m() { System.out.println("gm"); }
    public static void s(long x) { System.out.println("gs"); }
}
EOF
    jfile prv/P.java <<'EOF'
package prv;
public class P extends G {
    public P() { }
}
EOF
    jfile prv/C.java <<'EOF'
package prv;
public class C extends P { }
EOF
}
private_add() {   # $1=P のコンストラクタの次に足す行
    sed -i "s/^    public P() { }/    public P() { }\n    $1/" work/src/prv/P.java
}

# (a) 私的フィールドが親のフィールドを隠す（JLS 8.3）。X の c.f は G.f からエラーに変わる
setup_private_field() {
    setup_private_base
    jfile prw/X.java <<'EOF'
package prw;
public class X { public int go(prv.C c) { System.out.println(c.f); return c.f; } }
EOF
}
case_of "親に、親の親のフィールドと同じ名前の私的フィールドを足す（隠蔽）" \
    "private_add 'private int f;'" yes setup_private_field

# (b) 私的な入れ子の型が親の入れ子の型を隠す（JLS 8.5）。X の C.Inner.run() は G.Inner からエラーに変わる
setup_private_type() {
    setup_private_base
    jfile prw/X.java <<'EOF'
package prw;
public class X { public void go() { prv.C.Inner.run(); } }
EOF
}
case_of "親に、親の親の入れ子の型と同じ名前の私的な入れ子の型を足す（隠蔽）" \
    "private_add 'private static class Inner { static void run() { } }'" yes setup_private_type

# (c) 私的メソッドが親の同じシグネチャのメソッドの継承を止める（JLS 8.4.8。P はエラー）。
# (d) 私的な static メソッドと、static import した名前
setup_private_method() {
    setup_private_base
    jfile prw/X.java <<'EOF'
package prw;
import static prv.C.s;
public class X { public void go(prv.C c) { c.m(); s(1); } }
EOF
}
case_of "親に、親の親のメソッドと同じ名前の私的メソッド・static メソッドを足す" \
    "private_add 'private void m() { }\n    private static void s(int x) { }'" yes setup_private_method

# 型解決に失敗している利用者。JDT はエラーを回復するとき、見えない私的メンバーにもバインディングを返すので、
# X の c.helper2() は BINDING_FAILED から P#helper2 への呼び出しに変わる。以前は型の形に入らない（名前が当たらない）
# ので、型解決に失敗したファイルに参照した型の親（P）を依存として持たせていた。今は P の部分型 C が変わった型になる
setup_private_failing() {
    setup_private_base
    jfile prw/X.java <<'EOF'
package prw;
public class X { public int go(prv.C c) { c.helper2(); return c.extra; } }
EOF
}
case_of "型解決に失敗している利用者の、参照した型の親に私的メンバーを足す" \
    "private_add 'private int extra;\n    private void helper2() { }'" yes setup_private_failing

# (e)(f) 名前の当たらない私的メンバー（フィールド・メソッド・入れ子の型・static・コンストラクタ）を足しても、
# 外側のクラスのメンバーへの解決（JLS 6.4.1・15.12.1）、部分型の同じ名前のメソッド（上書きにも隠蔽にも
# ならない）、同じファイルの入れ子のクラスからの私的メンバーの参照は、全件解析と同じになる。
# 以前は C だけを参照する Outer・Z へは連鎖しないこと（解析し直すのは P・C・W の 3 件）も見ていたが、今は C も
# 変わった型になるので 5 件を解析し直す（Q77）。差分更新が全件解析と同じであることだけを見る
setup_private_unrelated() {
    jfile prz/P.java <<'EOF'
package prz;
public class P {
    public P() { }
    private int secret() { return 1; }
    public static class Peer { public int peek(P p) { return p.secret(); } }
}
EOF
    jfile prz/C.java <<'EOF'
package prz;
public class C extends P { }
EOF
    jfile prw/Outer.java <<'EOF'
package prw;
public class Outer {
    int f = 1;
    void m() { System.out.println("om"); }
    static class Inner { static void run() { System.out.println("oi"); } }
    class Y extends prz.C {
        int go() { m(); Inner.run(); return f; }
    }
    void anon() { new prz.C() { void h() { m(); Inner.run(); System.out.println(f); } }.h(); }
}
EOF
    jfile prw/Z.java <<'EOF'
package prw;
public class Z extends prz.C {
    public void h() { System.out.println("zh"); }
    static void h2() { System.out.println("zh2"); }
    void h4() { System.out.println("zh4"); }
    public static void use(Z z) { z.h(); h2(); z.h4(); }
}
EOF
    jfile prw/W.java <<'EOF'
package prw;
public class W { public void go() { new prz.C(); new Z().h(); Z.use(null); new prz.P.Peer().peek(null); } }
EOF
}
edit_private_unrelated() {
    sed -i 's/^    public P() { }/    public P() { }\n    private int f;\n    private void m() { }\n    private static class Inner { static void run() { } }\n    private void h() { }\n    private void h2() { }\n    private static void h4() { }\n    private P(int x) { }/' work/src/prz/P.java
    sed -i 's/return 1;/return Integer.parseInt("2");/' work/src/prz/P.java
}
case_of "名前の当たらない私的メンバーを親に足す" edit_private_unrelated yes setup_private_unrelated

# (g)(h) 私的なインターフェースのメソッド（Java 9）。親インターフェースの default メソッドと同じシグネチャなら
# 継承を止める（JLS 9.4.1）。実装するのはレコードと列挙型（暗黙の私的メンバーを持つ）
setup_private_iface() {
    jfile pri/I1.java <<'EOF'
package pri;
public interface I1 { default void m() { System.out.println("i1"); } }
EOF
    jfile pri/I2.java <<'EOF'
package pri;
public interface I2 extends I1 { }
EOF
    jfile pri/K.java <<'EOF'
package pri;
public record K(int a) implements I2 { }
EOF
    jfile pri/E.java <<'EOF'
package pri;
public enum E implements I2 { A }
EOF
    jfile prw/X.java <<'EOF'
package prw;
public class X { public void go(pri.K k) { k.m(); pri.E.A.m(); System.out.println(k.a()); } }
EOF
}
edit_private_iface() {   # $1=足す私的メソッドの名前
    sed -i "s/^public interface I2 extends I1 { }/public interface I2 extends I1 { private void $1() { } }/" \
        work/src/pri/I2.java
}
case_of "親インターフェースの default メソッドと同じ名前の私的メソッドを足す（レコード・列挙型）" \
    "edit_private_iface m" yes setup_private_iface
# 名前の当たらない私的メソッド。以前は実装する型の利用者（X）へは連鎖しないこと（I2・K・E の 3 件）も見ていた（Q77）
case_of "名前の当たらない私的なインターフェースのメソッドを足す" "edit_private_iface helper" yes setup_private_iface
fi   # -- 親型の私的メンバー（親の親のメンバーを隠す）

if section "親型の私的メンバー（java.* の親型の上を隠す）"; then
# 私的メンバーが隠すのは、java.* の親型のさらに上のメンバーでもよい（docs/cache-unification-qa.md の Q65）。
# Registry extends HashMap の私的な入れ子の型 Entry は、HashMap ではなく Map が宣言する Map.Entry を隠す（JLS 8.5）。
# 部分型 Client の単純名 Entry は、継承した Map.Entry から同じパッケージの pjd.Entry に変わる。Client は Registry を
# 参照していない（NamedRegistry を通してしか届かない）。01eb510 は最初の java.* の親型（HashMap）のメンバーの
# 名前しか数えず、この Entry を型の形から外していたので、差分更新だけ Map.Entry#getKey のまま残った。今は Registry の
# 部分型（NamedRegistry・Client）がどれも変わった型になる（Q77）
setup_jdk_hide() {   # $1=Registry に最初から置く行（空なら置かない）
    jfile pjd/Registry.java <<EOF
package pjd;
public class Registry extends java.util.HashMap<String, Object> {
$1
}
EOF
    jfile pjd/NamedRegistry.java <<'EOF'
package pjd;
public class NamedRegistry extends Registry { }
EOF
    jfile pjd/Entry.java <<'EOF'
package pjd;
public class Entry {
    public Object getKey() { return audit(); }
    static Object audit() { return null; }
}
EOF
    jfile pjd/Client.java <<'EOF'
package pjd;
public class Client extends NamedRegistry {
    public static void main(String[] args) {
        Object o = args;
        ((Entry) o).getKey();
    }
}
EOF
}
case_of "java.* の親型の上（Map.Entry）を隠す私的な入れ子の型を足す" \
    "sed -i 's/^\$/    private static final class Entry { }/' work/src/pjd/Registry.java" yes "setup_jdk_hide ''"
case_of "java.* の親型の上（Map.Entry）を隠していた私的な入れ子の型を消す" \
    "sed -i '/private static final class Entry/d' work/src/pjd/Registry.java" yes \
    "setup_jdk_hide '    private static final class Entry { }'"

# 同じく、HashMap の親の AbstractMap が宣言する AbstractMap.SimpleEntry を隠す（HashMap 自身は宣言していない）
setup_jdk_hide_simple() {
    jfile pjs/Base.java <<'EOF'
package pjs;
public class Base extends java.util.HashMap<String, Object> {
}
EOF
    jfile pjs/Mid.java <<'EOF'
package pjs;
public class Mid extends Base { }
EOF
    jfile pjs/SimpleEntry.java <<'EOF'
package pjs;
public class SimpleEntry {
    public SimpleEntry(Object k, Object v) { }
    public Object getKey() { return mark(); }
    static Object mark() { return null; }
}
EOF
    jfile pjs/Client.java <<'EOF'
package pjs;
public class Client extends Mid {
    public static void main(String[] args) {
        new SimpleEntry("k", "v").getKey();
    }
}
EOF
}
case_of "java.* の親型の上（AbstractMap.SimpleEntry）を隠す私的な入れ子の型を足す" \
    "sed -i 's/^}$/    private static class SimpleEntry { }\n}/' work/src/pjs/Base.java" yes setup_jdk_hide_simple
fi   # -- 親型の私的メンバー（java.* の親型の上を隠す）

# --- 別のファイルからのフィールドへの書き込み（J 行は書いた側のブロックに載る） ------------------------
# private でないフィールドには、別のファイルの型（子クラスのコンストラクタなど）からも書ける。その J 行は書いた側の
# ブロックにあり、宣言した側（V 行）のブロックとは別。読み手（jche.graph.FieldFacts）はブロックをまたいで集めて、
# ソースが引数でない値を入れるフィールドを DI の段 5 で唯一の Bean に絞らない（docs/spring-di-qa.md の Q15）。
# 書き手のファイルを足す・書き換える・消すと、宣言した側のブロックは再利用のまま結論だけが変わる。全件解析と同じになること。
# inc.Main から ow.Svc.go を呼んで、call-hierarchy.csv にも結論（SPRING_DI か CHA か）が出るようにする
if section "別のファイルからのフィールドへの書き込み"; then
setup_other_writer() {
    sed -i 's/new Awkward().separators();/new Awkward().separators();\n        ow.Svc.entry();/' work/src/inc/Main.java
    jfile ow/Service.java <<'EOF'
package ow;

public @interface Service {
}
EOF
    jfile ow/Repository.java <<'EOF'
package ow;

public @interface Repository {
}
EOF
    jfile ow/Autowired.java <<'EOF'
package ow;

public @interface Autowired {
}
EOF
    jfile ow/Dao.java <<'EOF'
package ow;

public interface Dao {
    void find();
}
EOF
    jfile ow/DaoA.java <<'EOF'
package ow;

public class DaoA implements Dao {
    public void find() {
    }
}
EOF
    jfile ow/DaoB.java <<'EOF'
package ow;

@Repository
public class DaoB implements Dao {
    public void find() {
    }
}
EOF
    jfile ow/Svc.java <<'EOF'
package ow;

@Service
public class Svc {
    @Autowired
    protected Dao dao;

    public void go() {
        dao.find();
    }

    public static void entry() {
        new Svc().go();
    }
}
EOF
}
write_other_writer() {
    jfile ow/Sub.java <<'EOF'
package ow;

@Service
public class Sub extends Svc {
    public Sub() {
        this.dao = new DaoA();
    }
}
EOF
}
# $1=期待（cha=DaoA と DaoB の両方が出る / di=段 5 で DaoB に絞る）  $2=ラベル
other_writer_outcome() {
    local rows
    rows=$(grep -a '^at ow\.Svc\.go(' "$OUT/call-hierarchy.csv")
    if [ "$1" = cha ] && grep -q ',DaoA\.find,' <<< "$rows" && grep -q ',DaoB\.find,' <<< "$rows"; then
        echo "  OK   $2: Svc.go の dao.find() は DaoA・DaoB の両方が出る（よその書き込みを集めた）"
    elif [ "$1" = di ] && grep -q ',DaoB\.find,RESOLVED:SPRING_DI,' <<< "$rows" && ! grep -q ',DaoA\.find,' <<< "$rows"; then
        echo "  OK   $2: Svc.go の dao.find() は段 5 で DaoB に絞る（よその書き込みが無い）"
    else
        echo "  NG   $2: Svc.go の dao.find() の結論が期待（$1）と違います"; echo "$rows" | head -3; fail=1
    fi
}
case_of "別のファイルの子クラスが private でないフィールドに new を書く（書き手のファイルを足す）" \
    write_other_writer yes setup_other_writer
other_writer_outcome cha "書き手のファイルを足した"
case_of "別のファイルの子クラスが private でないフィールドに new を書く（書き込みを消す）" \
    "sed -i 's/this.dao = new DaoA();/super.go();/' work/src/ow/Sub.java" yes "setup_other_writer; write_other_writer"
other_writer_outcome di "書き込みを消した"
case_of "別のファイルの子クラスが private でないフィールドに new を書く（書き手のファイルを消す）" \
    "rm work/src/ow/Sub.java" yes "setup_other_writer; write_other_writer"
other_writer_outcome di "書き手のファイルを消した"
fi   # -- 別のファイルからのフィールドへの書き込み

# --- 親クラスの連鎖（H 行の 7 列目）を変える --------------------------------------
# 実装は親クラスの連鎖を根まで見てから親インターフェースを見て探す（JLS 8.4.8・JVMS 5.4.6。MethodSelection#implementationOf）。
# 連鎖は H 行が「ソース上の型に当たるまで」だけ持ち、その先はその型自身の H 行から続けるので、中間のクラス（Mid）が
# 親をやめても、変わらない子（Impl）の H 行は書き直さなくてよい。差分更新と全件解析で同じ実装に行くことを見る
if section "親クラスの連鎖（H 行の 7 列目）"; then
setup_class_chain() {
    sed -i 's/new Awkward().separators();/new Awkward().separators();\n        cc.Use.go();/' work/src/inc/Main.java
    jfile cc/Base.java <<'EOF'
package cc;

public class Base {
    public void m() {
    }
}
EOF
    jfile cc/Mid.java <<'EOF'
package cc;

public class Mid extends Base {
}
EOF
    jfile cc/Api.java <<'EOF'
package cc;

public interface Api {
    default void m() {
    }
}
EOF
    jfile cc/Impl.java <<'EOF'
package cc;

public class Impl extends Mid implements Api {
}
EOF
    jfile cc/Use.java <<'EOF'
package cc;

public class Use {
    public static void go() {
        new Impl().m();
        viaApi(new Impl());
    }

    public static void viaApi(Api a) {
        a.m();
    }
}
EOF
}
# $1=期待する実装（Base.m / Api.m）  $2=ラベル
class_chain_outcome() {
    local rows
    rows=$(grep -a '^at cc\.Use\.viaApi(' "$OUT/call-hierarchy.csv")
    if grep -q ",$1," <<< "$rows"; then
        echo "  OK   $2: Api の型で呼んだ m() は Impl で動く $1 に届く"
    else
        echo "  NG   $2: Api の型で呼んだ m() が $1 に届きません"; echo "$rows" | head -3; fail=1
    fi
}
case_of "親クラスの連鎖を変える（中間のクラスが親をやめる）" \
    "sed -i 's/public class Mid extends Base {/public class Mid {/' work/src/cc/Mid.java" yes setup_class_chain
class_chain_outcome Api.m "中間のクラスが親をやめた"
case_of "親クラスの連鎖を変える（中間のクラスが親を持つ）" \
    "sed -i 's/public class Mid {/public class Mid extends Base {/' work/src/cc/Mid.java" yes \
    "setup_class_chain; sed -i 's/public class Mid extends Base {/public class Mid {/' work/src/cc/Mid.java"
class_chain_outcome Base.m "中間のクラスが親を持った"
fi   # -- 親クラスの連鎖（H 行の 7 列目）

# --- 継承した実装（H 行の 8 列目）を変える ------------------------------------------
# class UserRepo extends Mid implements Repo<User> で、親クラスから継承した save(User) が Repo<User>.save(T) を
# 実装する関係は UserRepo の H 行が持つ（OverrideFacts#inheritedImplementationsOf）。UserRepo.java が変わらなくても、
# 親の親（Base）や親インターフェースの親（Saver）だけを書き換えれば関係が変わる。変わった型の部分型が変わった型に
# なる決まりで UserRepo.java を解析し直し、差分更新と全件解析で同じ実装に行くことを見る
if section "継承した実装（H 行の 8 列目）"; then
setup_inherited_impl() {
    sed -i 's/new Awkward().separators();/new Awkward().separators();\n        ii.Use.go();/' work/src/inc/Main.java
    jfile ii/User.java <<'EOF'
package ii;

public class User {
}
EOF
    jfile ii/Saver.java <<'EOF'
package ii;

public interface Saver<T> {
    void save(T t);
}
EOF
    jfile ii/Repo.java <<'EOF'
package ii;

public interface Repo<T> extends Saver<T> {
}
EOF
    jfile ii/Root.java <<'EOF'
package ii;

public class Root {
    public void save(User u) {
    }

    public void flush(User u) {
    }
}
EOF
    jfile ii/Base.java <<'EOF'
package ii;

public class Base extends Root {
    public void save(User u) {
    }
}
EOF
    jfile ii/Mid.java <<'EOF'
package ii;

public class Mid extends Base {
}
EOF
    jfile ii/UserRepo.java <<'EOF'
package ii;

public class UserRepo extends Mid implements Repo<User> {
}
EOF
    jfile ii/Use.java <<'EOF'
package ii;

public class Use {
    public static void go() {
        viaRepo(new UserRepo());
    }

    public static void viaRepo(Repo<User> r) {
        r.save(new User());
        r.flush(new User());
    }
}
EOF
    # Use.java は Saver に flush を足すまでコンパイルできないので、足す前は r.flush の行を外す
    sed -i '/r.flush/d' work/src/ii/Use.java
}
# $1=呼び出し先（Root.save など）  $2=ラベル
inherited_impl_outcome() {
    if grep -a '^at ii\.Use\.viaRepo(' "$OUT/call-hierarchy.csv" | grep -q ",$1,"; then
        echo "  OK   $2: Repo<User> の型で呼んだメソッドが UserRepo で動く $1 に届く"
    else
        echo "  NG   $2: Repo<User> の型で呼んだメソッドが $1 に届きません"
        grep -a '^at ii\.Use\.viaRepo(' "$OUT/call-hierarchy.csv" | head -3; fail=1
    fi
}
case_of "継承した実装を変える（親の親が上書きをやめる）" \
    "sed -i '/public void save(User u) {/,/^    }/d' work/src/ii/Base.java" yes setup_inherited_impl
inherited_impl_outcome Root.save "親の親（Base）が save をやめた"
case_of "継承した実装を変える（親インターフェースの親にメソッドを足す）" \
    "sed -i 's/void save(T t);/void save(T t);\n\n    void flush(T t);/' work/src/ii/Saver.java; sed -i 's/r.save(new User());/r.save(new User());\n        r.flush(new User());/' work/src/ii/Use.java" \
    yes setup_inherited_impl
inherited_impl_outcome Root.flush "親インターフェースの親（Saver）に flush を足した"
fi   # -- 継承した実装（H 行の 8 列目）

# --- try-with-resources の close() の呼び出し先（C 行）が親クラスの宣言に依る ---------------
# 資源の型 Res のメンバの close() は親クラスの連鎖から先に引く（ImplicitCalls#findNoArgMethod。JLS 8.4.8）。
# 中間のクラス Mid に close() を足すと、Use.java は変わらなくても C 行の呼び出し先が Base#close から Mid#close に
# 変わる。Res が変わった型の部分型になるので Use.java を解析し直し、差分更新と全件解析で同じになることを見る
if section "try-with-resources の close() の呼び出し先"; then
setup_twr_chain() {
    sed -i 's/new Awkward().separators();/new Awkward().separators();\n        tw.Use.go();/' work/src/inc/Main.java
    jfile tw/Base.java <<'EOF'
package tw;

public class Base {
    public void close() {
    }
}
EOF
    jfile tw/Mid.java <<'EOF'
package tw;

public class Mid extends Base {
}
EOF
    jfile tw/Res.java <<'EOF'
package tw;

public class Res extends Mid implements AutoCloseable {
}
EOF
    jfile tw/Use.java <<'EOF'
package tw;

public class Use {
    public static void go() {
        try (Res r = new Res()) {
            r.hashCode();
        }
    }
}
EOF
}
case_of "try-with-resources の close() の宣言を中間のクラスに足す" \
    "sed -i 's/public class Mid extends Base {/public class Mid extends Base {\n    public void close() {\n    }/' work/src/tw/Mid.java" \
    yes setup_twr_chain
if grep -a '^at tw\.Use\.go(' "$OUT/call-hierarchy.csv" | grep -q ',Mid\.close,'; then
    echo "  OK   中間のクラスに足した close() に try-with-resources から届く"
else
    echo "  NG   中間のクラスに足した close() に try-with-resources から届きません"
    grep -a '^at tw\.Use\.go(' "$OUT/call-hierarchy.csv" | head -3; fail=1
fi
fi   # -- try-with-resources の close() の呼び出し先

# --- 暗黙の super()・継承したメソッドの突き合わせ・sealed の家族・アノテーション型・サロゲートの定数 ---------
# 暗黙の super()（既定のコンストラクタと、this(...) も super(...) も書かないコンストラクタ）は AST に節が無い。
# 書いた super() と同じく、呼び出し先の throws の型と、候補（親のコンストラクタすべて）の引数の型を I 行に数える
# （TypeContextTracker#recordImplicitSuper）。S1 は既定のコンストラクタ、S2 は super() を書かないコンストラクタ
if section "暗黙の super()・継承したメソッドの突き合わせ"; then
setup_isuper_throws() {
    jfile isl/MyEx.java <<'EOF'
package isl;
public class MyEx extends RuntimeException { }
EOF
    jfile isl/Res.java <<'EOF'
package isl;
public class Res { public Res() throws MyEx { } }
EOF
    jfile isa/S1.java <<'EOF'
package isa;
public class S1 extends isl.Res { }
EOF
    jfile isa/S2.java <<'EOF'
package isa;
public class S2 extends isl.Res { public S2() { } }
EOF
}
case_of "暗黙の super() の呼び出し先の throws の例外を検査例外にする" \
    "sed -i 's/extends RuntimeException/extends Exception/' work/src/isl/MyEx.java" yes setup_isuper_throws

# 同じことを jar で。tl1.Res（tl1.jar）の throws の tl2.MyEx（tl2.jar）を検査例外にする。S1・S2 の I 行に tl2 の型が
# 無ければ、tl2.jar の変化で解析し直さない
make_throws_jars() {   # $1 = tl2.MyEx の親。tl1.jar は最初の 1 回だけ作る（変わるのは tl2.jar だけ）
    rm -rf jarthr && mkdir -p jarthr/src/tl1 jarthr/src/tl2 jarthr/c1 jarthr/c2 work/lib
    printf 'package tl2;\npublic class MyEx extends %s { }\n' "$1" > jarthr/src/tl2/MyEx.java
    printf 'package tl1;\npublic class Res { public Res() throws tl2.MyEx { } }\n' > jarthr/src/tl1/Res.java
    "$JAVAC_BIN" -d jarthr/c2 jarthr/src/tl2/MyEx.java \
        && ( cd jarthr/c2 && "$JAR_BIN" cf ../../work/lib/tl2.jar tl2 ) \
        || { echo "  NG   jar を作れませんでした"; fail=1; }
    if [ ! -f work/lib/tl1.jar ]; then
        "$JAVAC_BIN" -cp jarthr/c2 -d jarthr/c1 jarthr/src/tl1/Res.java \
            && ( cd jarthr/c1 && "$JAR_BIN" cf ../../work/lib/tl1.jar tl1 ) \
            || { echo "  NG   jar を作れませんでした"; fail=1; }
    fi
    rm -rf jarthr
}
setup_isuper_throws_jar() {
    make_throws_jars RuntimeException
    printf 'package isa;\npublic class S1 extends tl1.Res { }\n' | jfile isa/S1.java
    printf 'package isa;\npublic class S2 extends tl1.Res { public S2() { } }\n' | jfile isa/S2.java
}
case_of "暗黙の super() の呼び出し先（jar）の throws の例外（別の jar）を検査例外にする" \
    "make_throws_jars Exception" yes setup_isuper_throws_jar

# 暗黙の super() が曖昧になる。Base(Foo...) と Base(Bar...) は Foo が Bar の部分型なら Base(Foo...) が最も特殊だが、
# Foo の親から Bar を外すと曖昧（JLS 15.12.2.5）。Sub・Sub2 は Foo をどこにも書いていない
setup_isuper_ambiguous() {
    jfile isb/Bar.java <<'EOF'
package isb;
public class Bar { }
EOF
    jfile isb/Foo.java <<'EOF'
package isb;
public class Foo extends Bar { }
EOF
    jfile isb/Base.java <<'EOF'
package isb;
public class Base {
    public Base(Foo... f) { System.out.println("foo"); }
    public Base(Bar... b) { System.out.println("bar"); }
}
EOF
    jfile isc/Sub.java <<'EOF'
package isc;
public class Sub extends isb.Base { }
EOF
    jfile isc/Sub2.java <<'EOF'
package isc;
public class Sub2 extends isb.Base {
    public Sub2(int x) { System.out.println(x); }
}
EOF
}
case_of "暗黙の super() の候補の引数の型の親を変える（曖昧になる）" \
    "sed -i 's/ extends Bar//' work/src/isb/Foo.java" yes setup_isuper_ambiguous

# 継承したメソッドどうしの突き合わせ（JLS 8.4.8.3・8.4.8.4・9.4.1.3）。R が継承する GP.get()（Bar を返す）が
# I1.get()（Foo を返す）を実装できるかは Bar が Foo の部分型かで決まるが、R は Bar も Foo も書いていない。
# 継承するメソッドの戻り値と throws の型を I 行に数える（BindingNames#noteInheritedSignatures）
setup_inherit_return() {
    jfile ihr/Foo.java <<'EOF'
package ihr;
public class Foo { }
EOF
    jfile ihr/Bar.java <<'EOF'
package ihr;
public class Bar extends Foo { }
EOF
    jfile ihr/I1.java <<'EOF'
package ihr;
public interface I1 { Foo get(); }
EOF
    jfile ihr/GP.java <<'EOF'
package ihr;
public class GP { public Bar get() { return null; } }
EOF
    jfile ihs/R.java <<'EOF'
package ihs;
public class R extends ihr.GP implements ihr.I1 { }
EOF
}
case_of "継承したメソッドの戻り値の型の親を変える（親クラスのメソッドがインターフェースのメソッドを実装できなくなる）" \
    "sed -i 's/ extends Foo//' work/src/ihr/Bar.java" yes setup_inherit_return
setup_inherit_throws() {
    jfile iht/E1.java <<'EOF'
package iht;
public class E1 extends Exception { }
EOF
    jfile iht/E2.java <<'EOF'
package iht;
public class E2 extends E1 { }
EOF
    jfile iht/I1.java <<'EOF'
package iht;
public interface I1 { void run() throws E1; }
EOF
    jfile iht/GP.java <<'EOF'
package iht;
public class GP { public void run() throws E2 { } }
EOF
    jfile ihu/R.java <<'EOF'
package ihu;
public class R extends iht.GP implements iht.I1 { }
EOF
}
case_of "継承したメソッドの throws の型の親を変える" \
    "sed -i 's/ extends E1/ extends Exception/' work/src/iht/E2.java" yes setup_inherit_throws
# 関数型インターフェースの関数型（JLS 9.9）も継承したメソッドで決まる。R extends A, B は、Bar が Foo の部分型に
# なると関数型を持ち、x.k(() -> null) は k(Supplier<Foo>) から k(R) に変わる（呼び出しが変わる）。U は R を候補の
# 引数の型として数えているが、R の関数型は R の宣言の指紋に入れて、変われば R を変わった型にする
setup_inherit_function() {
    jfile ihf/Foo.java <<'EOF'
package ihf;
public class Foo { }
EOF
    jfile ihf/Bar.java <<'EOF'
package ihf;
public class Bar { }
EOF
    jfile ihf/A.java <<'EOF'
package ihf;
public interface A { Bar get(); }
EOF
    jfile ihf/B.java <<'EOF'
package ihf;
public interface B { Foo get(); }
EOF
    jfile ihf/R.java <<'EOF'
package ihf;
public interface R extends A, B { }
EOF
    jfile ihg/X.java <<'EOF'
package ihg;
public class X {
    public void k(ihf.R r) { System.out.println("r"); }
    public void k(java.util.function.Supplier<ihf.Foo> s) { System.out.println("s"); }
}
EOF
    jfile ihg/U.java <<'EOF'
package ihg;
public class U {
    void m(X x) { x.k(() -> null); }
}
EOF
}
case_of "継承したメソッドの戻り値の型の親を変える（関数型インターフェースになり、選ばれる候補が変わる）" \
    "sed -i 's/public class Bar /public class Bar extends Foo /' work/src/ihf/Bar.java" yes setup_inherit_function
fi   # -- 暗黙の super()・継承したメソッドの突き合わせ

if section "sealed の家族・アノテーション型・サロゲートの定数"; then
# sealed な型を使うファイルの事実（switch の網羅性・キャストと instanceof が成り立つか。JLS 14.11.1.1・5.1.6.1）は、
# 許した部分型の宣言に依るが、使う側（V・U）はそれらを書いていない。書いているのは sealed な型のファイル（permits）
# なので、sealed な型を宣言するファイルは解析し直したら連鎖させる（FileAnalysis#cascadesWhenReanalysed）
setup_sealed_generic() {
    jfile sgs/S.java <<'EOF'
package sgs;
public sealed interface S<T> permits A, B { }
EOF
    jfile sgs/A.java <<'EOF'
package sgs;
public final class A implements S<String> { }
EOF
    jfile sgs/B.java <<'EOF'
package sgs;
public final class B<T> implements S<T> { public void run() { System.out.println(); } }
EOF
    jfile sgr/V.java <<'EOF'
package sgr;
public class V {
    int go(sgs.S<Integer> x) {
        return switch (x) { case sgs.B<Integer> b -> { b.run(); yield 1; } };
    }
}
EOF
}
case_of "sealed の許した部分型の親の型引数を変える（switch が網羅的でなくなる）" \
    "sed -i 's/public final class A implements S<String>/public final class A<T> implements S<T>/' work/src/sgs/A.java" \
    yes setup_sealed_generic
setup_sealed_cast() {
    jfile scs/S.java <<'EOF'
package scs;
public sealed interface S permits A { }
EOF
    jfile scs/A.java <<'EOF'
package scs;
public final class A implements S { }
EOF
    jfile scs/K.java <<'EOF'
package scs;
public interface K { void run(); }
EOF
    jfile scr/V.java <<'EOF'
package scr;
public class V {
    void go(scs.S x) { if (x instanceof scs.K k) k.run(); }
}
EOF
}
case_of "sealed の許した部分型にインターフェースを足す（instanceof が成り立つようになる）" \
    "sed -i 's/public final class A implements S { }/public final class A implements S, K { public void run() { } }/' work/src/scs/A.java" \
    yes setup_sealed_cast
setup_sealed_nested() {
    jfile sns/S.java <<'EOF'
package sns;
public sealed interface S permits A, B { }
EOF
    jfile sns/X.java <<'EOF'
package sns;
public interface X { }
EOF
    jfile sns/A.java <<'EOF'
package sns;
public final class A implements S, X { }
EOF
    jfile sns/B.java <<'EOF'
package sns;
public sealed interface B extends S permits B1, B2 { }
EOF
    jfile sns/B1.java <<'EOF'
package sns;
public final class B1 implements B, X { }
EOF
    jfile sns/B2.java <<'EOF'
package sns;
public final class B2 implements B, X { }
EOF
    jfile snu/U.java <<'EOF'
package snu;
public class U {
    int go(sns.S s) {
        return switch (s) { case sns.X x -> { System.out.println(); yield 1; } };
    }
}
EOF
}
case_of "入れ子の sealed の許した部分型から親を外す（switch が網羅的でなくなる）" \
    "sed -i 's/implements B, X/implements B/' work/src/sns/B2.java" yes setup_sealed_nested

# アノテーションを使うファイルの事実（付けられる場所・繰り返せるか。JLS 9.6.4.1・9.6.3・9.7.5）は、注釈型の
# メタ注釈の解決先と @Repeatable の入れ物の型に依るが、使う側（V）はそれらを書いていない。アノテーション型を
# 宣言するファイルは解析し直したら連鎖させる（FileAnalysis#cascadesWhenReanalysed）
setup_repeatable() {
    jfile rpq/Cont.java <<'EOF'
package rpq;
import java.lang.annotation.*;
@Retention(RetentionPolicy.RUNTIME)
public @interface Cont { A[] value(); }
EOF
    jfile rpq/A.java <<'EOF'
package rpq;
import java.lang.annotation.*;
@Retention(RetentionPolicy.RUNTIME)
@Repeatable(Cont.class)
public @interface A { String value(); }
EOF
    jfile rpr/V.java <<'EOF'
package rpr;
import rpq.A;
@A("x") @A("y")
public class V { public void m() { System.out.println(); } }
EOF
}
case_of "@Repeatable の入れ物の型の value の型を変える" \
    "sed -i 's/A\\[\\] value();/String[] value();/' work/src/rpq/Cont.java" yes setup_repeatable
setup_repeatable_shadow() {
    jfile rsq/Cont.java <<'EOF'
package rsq;
public @interface Cont { rsp.A[] value(); }
EOF
    jfile rsp/A.java <<'EOF'
package rsp;
import java.lang.annotation.Repeatable;
import rsq.*;
@Repeatable(Cont.class)
public @interface A { String value(); }
EOF
    jfile rsr/V.java <<'EOF'
package rsr;
@rsp.A("x") @rsp.A("y")
public class V { public void m() { System.out.println(); } }
EOF
}
case_of "@Repeatable の入れ物の型を同じパッケージの型が隠す" \
    "printf 'package rsp;\npublic @interface Cont { String[] value(); }\n' | jfile rsp/Cont.java" yes setup_repeatable_shadow
setup_target_shadow() {
    jfile tsp/An.java <<'EOF'
package tsp;
import java.lang.annotation.*;
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface An { }
EOF
    jfile tsu/Use.java <<'EOF'
package tsu;
@tsp.An
public class Use { }
EOF
}
case_of "@Target の ElementType を同じパッケージの型が隠す" \
    "printf 'package tsp;\npublic enum ElementType { RUNTIME, TYPE }\n' | jfile tsp/ElementType.java" yes setup_target_shadow
# java.* のアノテーションの型（@Target・@Override）を同じパッケージの型が隠す（JLS 6.4.1）。アノテーションの型は
# java.* のものも I 行に数える。Bean の @Target(TYPE_USE) が効かなくなると、@Bean はメソッドに付き（D 行）、
# Svc.run の dao.find() の結論が変わる（DaoB に絞っていたものが DaoA・DaoB の両方になる）
setup_java_ann_shadow() {
    jfile jap/Bean.java <<'EOF'
package jap;
import java.lang.annotation.*;
@Target(ElementType.TYPE_USE)
public @interface Bean { }
EOF
    jfile jap/Service.java <<'EOF'
package jap;
public @interface Service { }
EOF
    jfile jap/Autowired.java <<'EOF'
package jap;
public @interface Autowired { }
EOF
    jfile jap/A.java <<'EOF'
package jap;
public class A {
    @Override public String toString() { return ""; }
}
EOF
    jfile jad/Dao.java <<'EOF'
package jad;
public interface Dao { void find(); }
EOF
    jfile jad/DaoA.java <<'EOF'
package jad;
public class DaoA implements Dao { public void find() { } }
EOF
    jfile jad/DaoB.java <<'EOF'
package jad;
@jap.Service
public class DaoB implements Dao { public void find() { } }
EOF
    jfile jac/Cfg.java <<'EOF'
package jac;
import jap.Bean;
import jad.*;
public class Cfg {
    @Bean public Dao dao() { return new DaoA(); }
}
EOF
    jfile jas/Svc.java <<'EOF'
package jas;
import jad.Dao;
@jap.Service
public class Svc {
    @jap.Autowired Dao dao;
    public void run() { dao.find(); }
}
EOF
}
edit_java_ann_shadow() {
    printf 'package jap;\npublic @interface Target { java.lang.annotation.ElementType[] value(); }\n' | jfile jap/Target.java
    printf 'package jap;\npublic @interface Override { }\n' | jfile jap/Override.java
}
case_of "java.* のアノテーションの型（@Target・@Override）を同じパッケージの型が隠す" \
    edit_java_ann_shadow yes setup_java_ann_shadow

# 対になっていないサロゲートだけが違う定数。自分の宣言の指紋（K 行の指紋のハッシュ）と、64 文字を超える値の K 行の
# ハッシュが UTF-8 を経ると、対になっていないサロゲートが '?' になって同じハッシュになり、連鎖が止まっていた
# （短い値は C の a() と b() のどちらを [UNREACHABLE] にするかが入れ替わる）
setup_surrogate_constant() {   # $1 = 値の前に付ける文字列（長い値のとき）
    printf 'package sgc;\npublic class P { public static final String S = "%s\\uD800"; }\n' "$1" | jfile sgc/P.java
    printf 'package sgc;\npublic class X { public static final String S = P.S; }\n' | jfile sgc/X.java
    jfile sgc/C.java <<EOF
package sgc;
public class C {
    void a() { System.out.println("a"); }
    void b() { System.out.println("b"); }
    void go() { if (X.S.equals("$1\\uD801")) a(); else b(); }
    String v() { return X.S; }
}
EOF
}
case_of "対になっていないサロゲートだけが違う定数に変える（2 段の定数）" \
    "sed -i 's/uD800/uD801/' work/src/sgc/P.java" yes "setup_surrogate_constant ''"
case_of "対になっていないサロゲートだけが違う定数に変える（64 文字を超える値）" \
    "sed -i 's/uD800/uD801/' work/src/sgc/P.java" yes \
    "setup_surrogate_constant aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
fi   # -- sealed の家族・アノテーション型・サロゲートの定数

# --- 型の頭・暗黙の呼び出しの結果・内部クラスの囲む型・深い入れ子・関数型・候補の throws -----------------
# どれも、使う側（U など）のソースに名前が無い型の親を変える。書き手は、名前にした型の頭（親型の型引数・型引数の
# 上限・関数型）と、型引数（非 static の入れ子の型は囲む型の型引数も）と、暗黙の呼び出しの結果の型と候補の
# シグネチャ（引数・戻り値・throws）の型を I 行に数える（BindingNames#noteHeaderTypes・#noteReachedType・
# #noteCandidates、FactVisitor#recordImplicit）。Foo の親から Bar を外すと、U1 の x.m(bag) は m(Object) に変わり
# （X.m(Collection) の先の Z.coll() への辺が Z.obj() に変わる）、U2〜U4 は代入できなくなってコンパイルエラーになる
if section "型の頭・暗黙の呼び出しの結果・囲む型・深い入れ子・関数型（jar も）"; then
setup_header_args() {
    jfile hda/Bar.java <<'EOF'
package hda;
public class Bar { public void run() { } }
EOF
    jfile hda/Foo.java <<'EOF'
package hda;
public class Foo extends Bar { }
EOF
    jfile hda/Z.java <<'EOF'
package hda;
public class Z { public static void coll() { } public static void obj() { } }
EOF
    jfile hda/X.java <<'EOF'
package hda;
public class X {
    public void m(java.util.Collection<? extends Bar> c) { Z.coll(); }
    public void m(Object o) { Z.obj(); }
}
EOF
    jfile hda/Bag.java <<'EOF'
package hda;
public class Bag extends java.util.ArrayList<Foo> { }
EOF
    jfile hda/Iter.java <<'EOF'
package hda;
public class Iter implements java.util.Iterator<Foo> {
    public boolean hasNext() { return false; }
    public Foo next() { return null; }
}
EOF
    jfile hda/Coll.java <<'EOF'
package hda;
public class Coll implements Iterable<Foo> { public Iter iterator() { return new Iter(); } }
EOF
    jfile hda/Rec.java <<'EOF'
package hda;
public record Rec(Foo f) { }
EOF
    jfile hdu/U1.java <<'EOF'
package hdu;
public class U1 { void go(hda.X x, hda.Bag bag) { x.m(bag); } }
EOF
    jfile hdu/U2.java <<'EOF'
package hdu;
import hda.Bar;
public class U2 { void go(hda.Bag bag) { for (Bar b : bag) { b.run(); } } }
EOF
    jfile hdu/U3.java <<'EOF'
package hdu;
import hda.Bar;
public class U3 { void go(hda.Coll c) { for (Bar b : c) { b.run(); } } }
EOF
    jfile hdu/U4.java <<'EOF'
package hdu;
import hda.Bar;
public class U4 { void go(Object o) { if (o instanceof hda.Rec(Bar b)) { b.run(); } } }
EOF
}
case_of "親型の型引数・拡張 for の要素・レコードの成分にだけ現れる型の親を変える" \
    "sed -i 's/ extends Bar//' work/src/hda/Foo.java" yes setup_header_args

# 型引数の上限（Box<T extends Foo>。Box<? extends Bar> の捕捉の上限は glb(Bar, Foo)）と、内部クラスの囲む型の
# 型引数（Outer<Foo>.Mid.Deep。JDT は Foo を Deep ではなく囲む型 Outer<Foo> に置く。直近の Mid も型引数を持たない）
setup_header_bound_inner() {
    jfile hdb/Bar.java <<'EOF'
package hdb;
public class Bar { public void run() { } }
EOF
    jfile hdb/Foo.java <<'EOF'
package hdb;
public class Foo extends Bar { }
EOF
    jfile hdb/Z.java <<'EOF'
package hdb;
public class Z { public static void box() { } public static void deep() { } public static void obj() { } }
EOF
    jfile hdb/Box.java <<'EOF'
package hdb;
public class Box<T extends Foo> { }
EOF
    jfile hdb/Outer.java <<'EOF'
package hdb;
public class Outer<T> {
    public class Mid {
        public class Deep implements Iterable<T> {
            public java.util.Iterator<T> iterator() { return null; }
        }
    }
}
EOF
    jfile hdb/A.java <<'EOF'
package hdb;
public class A { public static Outer<Foo>.Mid.Deep deep() { return null; } }
EOF
    jfile hdb/X.java <<'EOF'
package hdb;
public class X {
    public void m(Box<? extends Bar> c) { Z.box(); }
    public void m(Outer<? extends Bar>.Mid.Deep c) { Z.deep(); }
    public void m(Object o) { Z.obj(); }
}
EOF
    jfile hdv/U1.java <<'EOF'
package hdv;
public class U1 { void go(hdb.X x, hdb.Box<?> b) { x.m(b); } }
EOF
    jfile hdv/U2.java <<'EOF'
package hdv;
public class U2 { void go(hdb.X x) { x.m(hdb.A.deep()); } }
EOF
    jfile hdv/U3.java <<'EOF'
package hdv;
public class U3 { void go() { for (hdb.Bar b : hdb.A.deep()) { b.run(); } } }
EOF
}
case_of "型引数の上限・内部クラスの囲む型の型引数にだけ現れる型の親を変える" \
    "sed -i 's/ extends Bar//' work/src/hdb/Foo.java" yes setup_header_bound_inner

# 深い入れ子の型引数。以前は 8 段で打ち切っていたので、? extends を 5 段重ねた奥の Foo が抜けた（U1）。さらに
# 深いところで先に出会った List<Foo> の型引数を「辿り終えた」と覚えてしまい、同じファイルの浅い a.foos() の
# List<Foo> の Foo まで抜けていた（U2。2 つの文を入れ替えると抜けない）
setup_deep_args() {
    jfile hdd/Bar.java <<'EOF'
package hdd;
public class Bar { }
EOF
    jfile hdd/Foo.java <<'EOF'
package hdd;
public class Foo extends Bar { }
EOF
    jfile hdd/Z.java <<'EOF'
package hdd;
public class Z { public static void deep() { } public static void coll() { } public static void obj() { } }
EOF
    jfile hdd/A.java <<'EOF'
package hdd;
import java.util.List;
public class A {
    public List<? extends List<? extends List<? extends List<? extends List<? extends Foo>>>>> deep() { return null; }
    public List<? extends List<? extends List<? extends List<? extends List<Foo>>>>> deep2() { return null; }
    public List<Foo> foos() { return null; }
}
EOF
    jfile hdd/X.java <<'EOF'
package hdd;
import java.util.List;
public class X {
    public void m(List<? extends List<? extends List<? extends List<? extends List<? extends Bar>>>>> c) { Z.deep(); }
    public void m(java.util.Collection<? extends Bar> c) { Z.coll(); }
    public void m(Object o) { Z.obj(); }
}
EOF
    jfile hde/U1.java <<'EOF'
package hde;
public class U1 { void go(hdd.X x, hdd.A a) { x.m(a.deep()); } }
EOF
    jfile hde/U2.java <<'EOF'
package hde;
public class U2 { void go(hdd.X x, hdd.A a) { Object o = a.deep2(); x.m(a.foos()); } }
EOF
}
case_of "深く入れ子になった型引数にだけ現れる型の親を変える" \
    "sed -i 's/ extends Bar//' work/src/hdd/Foo.java" yes setup_deep_args

# 候補の関数型インターフェースの関数型（JLS 9.9）。U1 の Ex.exec((Foo f) -> null) は、FnA の戻り値 Bar が FnB の
# 戻り値 Baz の部分型なら exec(FnA)、逆なら exec(FnB)（JLS 15.12.2.5）。U2 の Ex.exec(Util::take) は、Baz が Foo の
# 部分型になると Fn4・Fn5 のどちらにも合って曖昧になる。U1・U2 は Bar・Baz を書いていない
setup_function_types() {
    jfile hdf/Foo.java <<'EOF'
package hdf;
public class Foo { }
EOF
    jfile hdf/Baz.java <<'EOF'
package hdf;
public interface Baz { }
EOF
    jfile hdf/Bar.java <<'EOF'
package hdf;
public interface Bar extends Baz { }
EOF
    jfile hdf/Qux.java <<'EOF'
package hdf;
public class Qux { }
EOF
    jfile hdf/FnA.java <<'EOF'
package hdf;
public interface FnA { Bar run(Foo f); }
EOF
    jfile hdf/FnB.java <<'EOF'
package hdf;
public interface FnB { Baz run(Foo f); }
EOF
    jfile hdf/Fn4.java <<'EOF'
package hdf;
public interface Fn4 { void run(Foo f); }
EOF
    jfile hdf/Fn5.java <<'EOF'
package hdf;
public interface Fn5 { void run(Qux q); }
EOF
    jfile hdf/Log.java <<'EOF'
package hdf;
public class Log { public static void a() { } public static void b() { } public static void four() { } public static void five() { } }
EOF
    jfile hdf/Ex.java <<'EOF'
package hdf;
public class Ex {
    public static void exec(FnA f) { Log.a(); }
    public static void exec(FnB f) { Log.b(); }
    public static void exec(Fn4 f) { Log.four(); }
    public static void exec(Fn5 f) { Log.five(); }
}
EOF
    jfile hdf/Util.java <<'EOF'
package hdf;
public class Util { public static void take(Foo f) { } }
EOF
    jfile hdg/U1.java <<'EOF'
package hdg;
import hdf.Foo;
public class U1 { void go() { hdf.Ex.exec((Foo f) -> null); } }
EOF
    jfile hdg/U2.java <<'EOF'
package hdg;
public class U2 { void go() { hdf.Ex.exec(hdf.Util::take); } }
EOF
}
edit_function_types() {
    sed -i 's/ extends Baz//' work/src/hdf/Bar.java
    sed -i 's/public interface Baz /public interface Baz extends Bar /' work/src/hdf/Baz.java
    sed -i 's/public class Qux /public class Qux extends Foo /' work/src/hdf/Qux.java
}
case_of "候補の関数型インターフェースの関数型の型の親を変える（選ばれる候補が変わる・曖昧になる）" \
    edit_function_types yes setup_function_types

# 同じことを jar で。親型の型引数（hj1.Mid extends ArrayList<hj2.Elem>）と関数型（hj1.FnA の戻り値 hj2.Bar）の
# 型が別の jar（hj2.jar）にあり、hj2.jar だけが変わる。U の I 行に hj2 の型が無ければ、hj2.jar の変化で解析し直さない
make_header_jars() {   # $1 = hj2 の版（old・new）。hj3.jar と hj1.jar は最初の 1 回だけ作る（変わるのは hj2.jar だけ）
    rm -rf jarhdr && mkdir -p jarhdr/src/hj1 jarhdr/src/hj2 jarhdr/src/hj3 jarhdr/c1 jarhdr/c2 jarhdr/c3 work/lib
    printf 'package hj3;\npublic class Base { public void foo() { } }\n' > jarhdr/src/hj3/Base.java
    if [ "$1" = old ]; then
        printf 'package hj2;\npublic class Elem extends hj3.Base { }\n' > jarhdr/src/hj2/Elem.java
        printf 'package hj2;\npublic interface Baz { }\n' > jarhdr/src/hj2/Baz.java
        printf 'package hj2;\npublic interface Bar extends Baz { }\n' > jarhdr/src/hj2/Bar.java
    else
        printf 'package hj2;\npublic class Elem { }\n' > jarhdr/src/hj2/Elem.java
        printf 'package hj2;\npublic interface Baz extends Bar { }\n' > jarhdr/src/hj2/Baz.java
        printf 'package hj2;\npublic interface Bar { }\n' > jarhdr/src/hj2/Bar.java
    fi
    printf 'package hj1;\npublic class Mid extends java.util.ArrayList<hj2.Elem> { }\n' > jarhdr/src/hj1/Mid.java
    printf 'package hj1;\npublic interface FnA { hj2.Bar run(String s); }\n' > jarhdr/src/hj1/FnA.java
    printf 'package hj1;\npublic interface FnB { hj2.Baz run(String s); }\n' > jarhdr/src/hj1/FnB.java
    if [ ! -f work/lib/hj3.jar ]; then
        "$JAVAC_BIN" -d jarhdr/c3 jarhdr/src/hj3/*.java \
            && ( cd jarhdr/c3 && "$JAR_BIN" cf ../../work/lib/hj3.jar hj3 ) \
            || { echo "  NG   jar を作れませんでした"; fail=1; }
    fi
    "$JAVAC_BIN" -cp work/lib/hj3.jar -d jarhdr/c2 jarhdr/src/hj2/*.java \
        && ( cd jarhdr/c2 && "$JAR_BIN" cf ../../work/lib/hj2.jar hj2 ) \
        || { echo "  NG   jar を作れませんでした"; fail=1; }
    if [ ! -f work/lib/hj1.jar ]; then
        "$JAVAC_BIN" -cp work/lib/hj2.jar:work/lib/hj3.jar -d jarhdr/c1 jarhdr/src/hj1/*.java \
            && ( cd jarhdr/c1 && "$JAR_BIN" cf ../../work/lib/hj1.jar hj1 ) \
            || { echo "  NG   jar を作れませんでした"; fail=1; }
    fi
    rm -rf jarhdr
}
setup_header_jars() {
    make_header_jars old
    jfile hdj/U1.java <<'EOF'
package hdj;
public class U1 { void go(hj1.Mid mid) { for (hj3.Base b : mid) { b.foo(); } } }
EOF
    jfile hdj/Log.java <<'EOF'
package hdj;
public class Log { public static void a() { } public static void b() { } }
EOF
    jfile hdj/Ex.java <<'EOF'
package hdj;
public class Ex {
    public static void exec(hj1.FnA f) { Log.a(); }
    public static void exec(hj1.FnB f) { Log.b(); }
}
EOF
    jfile hdj/U2.java <<'EOF'
package hdj;
public class U2 { void go() { Ex.exec((String s) -> null); } }
EOF
}
case_of "jar の型の親型の型引数・関数型の型（別の jar）の親を変える" \
    "make_header_jars new" yes setup_header_jars
fi   # -- 型の頭・暗黙の呼び出しの結果・囲む型・深い入れ子・関数型（jar も）

if section "候補の throws・単純名から作られた無い型・後ろのファイルの型・注釈の型のエラー"; then
# 候補の throws。U1 の r.close() は、R が I1・I2 から継承した close() の throws の共通部分（JLS 15.12.2.5）を投げる。
# JDT の選んだバインディングの throws はその共通部分（E1・E2 が無関係なら空）なので、E1・E2 は載らなかった。E2 の親を
# E1 にすると共通部分が E2 になり、例外を処理していないエラーになる。U2 は try-with-resources の暗黙の close() で同じ。
# U3 の暗黙の close() は、親の親のクラスから継承した GGP.close()（throws E2。JLS 8.4.8）だが、ツールは先に見つかる
# I3.close()（throws Exception）を選んでいた。E2 の親を E3 から外すと、U3 の catch (E3) は E2 を捕まえなくなる。
# R・R3 は close() のほかに抽象メソッドを持つ（関数型インターフェースでない）ので、宣言の指紋に入れた関数型では届かない
setup_candidate_throws() {
    jfile hdt/E1.java <<'EOF'
package hdt;
public class E1 extends Exception { }
EOF
    jfile hdt/E3.java <<'EOF'
package hdt;
public class E3 extends Exception { }
EOF
    jfile hdt/E2.java <<'EOF'
package hdt;
public class E2 extends E3 { }
EOF
    jfile hdt/I1.java <<'EOF'
package hdt;
public interface I1 extends AutoCloseable { void close() throws E1; }
EOF
    jfile hdt/I2.java <<'EOF'
package hdt;
public interface I2 extends AutoCloseable { void close() throws E2; }
EOF
    jfile hdt/R.java <<'EOF'
package hdt;
public interface R extends I1, I2 { void other(); }
EOF
    jfile hdt/I3.java <<'EOF'
package hdt;
public interface I3 extends AutoCloseable { void close() throws Exception; }
EOF
    jfile hdt/GGP.java <<'EOF'
package hdt;
public class GGP { public void close() throws E2 { } }
EOF
    jfile hdt/GP.java <<'EOF'
package hdt;
public class GP extends GGP { }
EOF
    jfile hdt/R3.java <<'EOF'
package hdt;
public class R3 extends GP implements I3 { }
EOF
    jfile hdw/U1.java <<'EOF'
package hdw;
public class U1 { void go(hdt.R r) { r.close(); } }
EOF
    jfile hdw/U2.java <<'EOF'
package hdw;
public class U2 { void go(hdt.R r0) { try (hdt.R r = r0) { r.other(); } } }
EOF
    jfile hdw/U3.java <<'EOF'
package hdw;
public class U3 {
    void go() {
        try (hdt.R3 r = new hdt.R3()) {
            System.out.println(r);
        } catch (hdt.E3 e) {
            System.out.println(e);
        }
    }
}
EOF
}
case_of "候補の throws の例外の親を変える（継承した抽象メソッドの throws の共通部分・親の親のクラスの close()）" \
    "sed -i 's/ extends E3/ extends E1/' work/src/hdt/E2.java" yes setup_candidate_throws

# 依存 jar が無いとき、単純名から作られた無い型の名前（Template）。JDT はこの型を、同じバッチで最初にその名前の解決に
# 失敗したファイルのパッケージに作り、オンデマンド import で同じ名前を引いたあとのファイルもその型に当てる。
# 全件解析では rcv/other/A.java が先に並ぶので B.go の引数は rcv.other.Template、差分更新で B だけを解析し直すと
# rcv.web.Template になり、U に残った古い鍵 go(rcv.other.Template) が B の宣言に当たらず、U.run -> B.go -> C.helper が
# 切れていた。鍵（LTemplate;）は変わらないので、宣言の指紋では連鎖しない。今は鍵から単純名 Template にする。
# rcb/d/Node.java は同じことを、失敗したファイル（rcb/b/Base.java）のパッケージの側から見る
# （docs/cache-unification-qa.md の「単純名から作られた無い型の名前」）
setup_missing_simple_names() {
    jfile rcv/other/A.java <<'EOF'
package rcv.other;
import org.lib.*;
public class A { private final Object t = new Template(); }
EOF
    jfile rcv/web/B.java <<'EOF'
package rcv.web;
import org.lib.*;
import rcv.other.*;
public class B { public void go(Template x) { C.helper(); } }
EOF
    jfile rcv/web/C.java <<'EOF'
package rcv.web;
public class C { static void helper() { System.out.println("h"); } }
EOF
    jfile rcv/x/U.java <<'EOF'
package rcv.x;
public class U { void run(rcv.web.B b) { b.go(null); } }
EOF
    jfile rcb/b/Base.java <<'EOF'
package rcb.b;
public class Base { public void loc(Box s) { } }
EOF
    jfile rcb/d/Node.java <<'EOF'
package rcb.d;
import rcb.b.*;
public class Node { public void loc(Box s) { rcb.e.Leaf.hit(); } }
EOF
    jfile rcb/e/Leaf.java <<'EOF'
package rcb.e;
public class Leaf { public static void hit() { } }
EOF
    jfile rcb/c/U.java <<'EOF'
package rcb.c;
public class U { void go(rcb.d.Node n) { n.loc(null); } }
EOF
}
case_of "依存 jar が無いとき、単純名から作られた無い型の名前がバッチの組み方に依らない（オンデマンド import）" \
    "printf '\n// c\n' >> work/src/rcv/other/A.java && printf '\n// c\n' >> work/src/rcb/b/Base.java" \
    no setup_missing_simple_names

# 同じく、単純名から作られた無い型の名前が、無名パッケージにある本物の型の名前と重ならないこと。名前付きのパッケージの
# rdp/B.java は無名パッケージの Template を参照できない（JLS 7.5）ので、extends Template は無い型。無い型を単純名
# Template と書くと、読み手は B を本物の Template の部分型とみなし、DefUser.use の t.run() の候補に B.run を足して
# 展開をやめ（UNEXPANDED:CHA）、B.run が起点から外れて B.run -> C.helper の行が出力から消えた（起点を絞らない設定で）。
# 今は無い型を ?.Template と書く
setup_missing_simple_default_package() {
    jfile Template.java <<'EOF'
public class Template { public void run() { System.out.println("real"); } }
EOF
    jfile DefUser.java <<'EOF'
public class DefUser { void use(Template t) { t.run(); } }
EOF
    jfile rdp/B.java <<'EOF'
package rdp;
import org.lib.*;
public class B extends Template {
    public void go(Template x) { x.run(); }
    public void run() { C.helper(); }
}
EOF
    jfile rdp/C.java <<'EOF'
package rdp;
public class C { static void helper() { System.out.println("h"); } }
EOF
}
case_of "依存 jar が無いとき、単純名から作られた無い型の名前が無名パッケージの本物の型と重ならない" \
    "printf '\n// c\n' >> work/src/rdp/C.java" no setup_missing_simple_default_package
# この設定は起点を inc の型に絞っているので、呼び出し階層ではなく methods.csv の次数で見る（inDegree は 7 列目、
# outDegree は 8 列目）。DefUser.use の t.run() の候補は本物の Template.run だけで、B.run を呼ぶものは無い
if grep -q -a '^B\.run(),rdp\.B,C,src/rdp/B\.java,5,1,0,1,' "$OUT/methods.csv" \
        && grep -q -a '^DefUser\.use(Template),DefUser,C,src/DefUser\.java,1,1,0,1,' "$OUT/methods.csv"; then
    echo "  OK   無い型 Template を無名パッケージの Template の部分型とみなさない（B.run を呼ぶものが無い）"
else
    echo "  NG   無い型 Template を無名パッケージの Template と取り違えています"
    grep -a -E '^(DefUser\.use|B\.run)' "$OUT/methods.csv" | head -5; fail=1
fi

# 同じく、単純名に $ や補助文字（U+1D4B3）を含む無い型（Tem$plate・Tem𝒳plate）。単純名の判定が $ を弾き（入れ子の型の
# 2 進の名前を除くつもり）、UTF-16 の 1 文字ずつ調べてサロゲートの半分で弾いていたので、これらの名前だけは
# getQualifiedName()（バッチで最初に解決に失敗したファイルのパッケージが付く）に戻り、差分更新で B の鍵が変わって
# U.run -> B.go -> C.helper が切れた。全件解析だけでも、別パッケージの Api.go(Tem$plate) と Impl.go(Tem$plate) の引数が
# rcd.api.Tem$plate と rcd.impl.Tem$plate に分かれ、Impl.go が Api.go の実装にならなかった（Issue #178）。
# 今は $ を弾かず、識別子をコードポイントで調べる（JDT は無い入れ子の型を LOuter/Inner; と鍵にするので、パッケージの無い
# 回復した鍵の $ は単純名から来たものに限られる）
setup_missing_dollar_names() {
    jfile rcd/other/A.java <<'EOF'
package rcd.other;
import org.lib.*;
public class A { private final Object t = new Tem$plate(); private final Object u = new Tem𝒳plate(); }
EOF
    jfile rcd/web/B.java <<'EOF'
package rcd.web;
import org.lib.*;
import rcd.other.*;
public class B { public void go(Tem$plate x) { C.helper(); } public void go2(Tem𝒳plate x) { C.helper(); } }
EOF
    jfile rcd/web/C.java <<'EOF'
package rcd.web;
public class C { static void helper() { System.out.println("h"); } }
EOF
    jfile rcd/x/U.java <<'EOF'
package rcd.x;
public class U { void run(rcd.web.B b) { b.go(null); b.go2(null); } }
EOF
    jfile rcd/api/Api.java <<'EOF'
package rcd.api;
import org.lib.*;
public interface Api { void go(Tem$plate t); }
EOF
    jfile rcd/impl/Impl.java <<'EOF'
package rcd.impl;
import org.lib.*;
public class Impl implements rcd.api.Api { public void go(Tem$plate t) { Hit.hit(); } }
EOF
    jfile rcd/impl/Hit.java <<'EOF'
package rcd.impl;
public class Hit { public static void hit() { } }
EOF
    jfile rcd/use/U2.java <<'EOF'
package rcd.use;
public class U2 { void run(rcd.api.Api a) { a.go(null); } }
EOF
}
case_of "依存 jar が無いとき、\$ や補助文字を含む単純名から作られた無い型の名前がバッチの組み方に依らない" \
    "printf '\n// c\n' >> work/src/rcd/other/A.java" no setup_missing_dollar_names
# 全件解析でも、別パッケージの Api.go(Tem$plate) と Impl.go(Tem$plate) の引数の型が同じ名前（?.Tem$plate）になり、
# Impl.go が Api.go の実装として U2.run から呼ばれる（inDegree は 7 列目）
if grep -q -a -E '^Impl\.go\([^)]*\),rcd\.impl\.Impl,C,src/rcd/impl/Impl\.java,3,1,1,1,' "$OUT/methods.csv"; then
    echo "  OK   \$ を含む無い型（Tem\$plate）の引数の型が別パッケージの宣言と実装で同じ名前になる（Impl.go が呼ばれる）"
else
    echo "  NG   \$ を含む無い型（Tem\$plate）の引数の型が別パッケージの宣言と実装で食い違っています"
    grep -a -E '^(Api|Impl)\.go' "$OUT/methods.csv" | head -5; fail=1
fi

# 同じく、無い入れ子の型（Template.Inner。Template は解決できない）が、無名パッケージにある本物の Template.Inner と重ならない
# こと。JDT は鍵を LTemplate/Inner; にし名前を Template.Inner にするので、単純名の判定（鍵が L<識別子>; の形）には当たらず、
# 無い完全修飾名（Lorg/missing/Lib;）とも鍵では区別できない。H 行に書く親の型（親型・親クラスの連鎖）が回復した型なら ?. を
# 付けて書く（Issue #178）。付けないと、rdn/B は本物の Template.Inner の部分型とみなされ、DefUser2.use の t.run() の候補に B.run が
# 混ざって展開をやめ（UNEXPANDED:CHA）、本物の Template.Inner.run の先（Real.x）が階層から落ちる
setup_missing_nested_default_package() {
    jfile Template.java <<'EOF'
public class Template { public static class Inner { public void run() { Real.x(); } } }
EOF
    jfile Real.java <<'EOF'
public class Real { public static void x() { } }
EOF
    jfile DefUser2.java <<'EOF'
public class DefUser2 { void use(Template.Inner t) { t.run(); } }
EOF
    jfile rdn/B.java <<'EOF'
package rdn;
import org.lib.*;
public class B extends Template.Inner {
    public void run() { C.helper(); }
}
EOF
    jfile rdn/C.java <<'EOF'
package rdn;
public class C { static void helper() { System.out.println("h"); } }
EOF
}
case_of "依存 jar が無いとき、無い入れ子の型（Template.Inner）が無名パッケージの本物の入れ子の型と重ならない" \
    "printf '\n// c\n' >> work/src/rdn/C.java" no setup_missing_nested_default_package
if grep -q -a '^B\.run(),rdn\.B,C,src/rdn/B\.java,4,1,0,1,' "$OUT/methods.csv" \
        && grep -q -a '^Template\.Inner\.run(),Template\.Inner,C,src/Template\.java,1,1,1,1,' "$OUT/methods.csv" \
        && grep -q -a -P '^H\trdn\.B\tC\t\?\.Template\.Inner\t' full.tsv; then
    echo "  OK   無い入れ子の型 Template.Inner を無名パッケージの本物の Template.Inner の部分型とみなさない（H 行は ?.Template.Inner）"
else
    echo "  NG   無い入れ子の型 Template.Inner を無名パッケージの本物の Template.Inner と取り違えています"
    grep -a -E '^(DefUser2\.use|B\.run|Template\.Inner\.run)' "$OUT/methods.csv" | head -5
    grep -a -P '^H\trdn\.B\t' full.tsv | head -2; fail=1
fi

# jar のクラス（qm.Api）が参照しているクラス（qm.Missing）が無いとき。事実を集めるときのバインディングへの問い合わせ
# （拡張 for 文・try-with-resources の暗黙の呼び出しの宣言・呼び出しの候補）が、同じバッチの後ろのファイル（ear/B.java）の
# メソッドを先に解決させると、JDT はそのメソッドを引数の無いまま残し、B の番で例外になった。全件解析だけバッチの残りを
# 1 ファイルずつ解析し、別のファイル（ear/D.java）の入れ子でない型 Helper が見えない C の呼び出しが
# UNRESOLVED:BINDING_FAILED になっていた（差分更新は C と D を同じバッチで解析するので解決できる）。
# 今は事実をバッチの全ファイルを JDT が解決し終えてから集める（docs/cache-unification-qa.md の「後ろのファイルの型を
# 先に解決させない」）
make_missing_class_jar() {
    rm -rf mcjar && mkdir -p mcjar/src/qm mcjar/c work/lib
    printf 'package qm;\npublic interface Missing { int X = 1; }\n' > mcjar/src/qm/Missing.java
    printf 'package qm;\npublic class Api {\n    public static final String NAME = "n";\n    public Missing[] probs() { return null; }\n    public static Missing[] all() { return null; }\n}\n' \
        > mcjar/src/qm/Api.java
    "$JAVAC_BIN" -d mcjar/c mcjar/src/qm/*.java && rm mcjar/c/qm/Missing.class \
        && ( cd mcjar/c && "$JAR_BIN" cf ../../work/lib/qm.jar qm ) \
        || { echo "  NG   jar を作れませんでした"; fail=1; }
    rm -rf mcjar
}
setup_early_resolution() {
    make_missing_class_jar
    jfile ear/A.java <<'EOF'
package ear;
public class A {
    public void a(B b) throws Exception {
        for (Object o : b) { System.out.println(o); }
        try (B r = b) { r.run(); }
    }
}
EOF
    jfile ear/B.java <<'EOF'
package ear;
import qm.Missing;
public class B implements Iterable<Object>, AutoCloseable {
    public java.util.Iterator<Object> iterator() { return null; }
    public void close() { }
    public void run() { }
    static void w(qm.Api a, Missing m) { }
}
EOF
    jfile ear/C.java <<'EOF'
package ear;
public class C { public void c() { new Helper().go(); } }
EOF
    jfile ear/D.java <<'EOF'
package ear;
public class D { }
record Helper() { public void go() { } }
EOF
}
case_of "jar のクラスが参照するクラスが無いとき、後ろのファイルの型を先に解決させない（バッチが落ちない）" \
    "printf '\n// c\n' >> work/src/ear/C.java && printf '\n// c\n' >> work/src/ear/D.java" \
    no setup_early_resolution

# 注釈の既定値を読むと、JDT は注釈の型のメンバーを先に解決する。同じバッチの後ろに注釈の型のファイルがあると、その番で
# もう一度解決され、同じエラーが 2 回（引数を持つメンバーでは「Duplicate parameter」も）数えられていた。全件解析では
# 使う側（ann/a/A.java・ann/p/A0.java）が先に並び、差分更新では注釈の型だけを解析し直すので、F 行のエラーの数が違った
setup_annotation_errors() {
    jfile ann/a/A.java <<'EOF'
package ann.a;
public class A { @ann.z.Ann public void m() { } }
EOF
    jfile ann/z/Ann.java <<'EOF'
package ann.z;
public @interface Ann { String value(int x) default "v"; }
EOF
    jfile ann/p/A0.java <<'EOF'
package ann.p;
@Ann2 public interface A0 { void f(); }
EOF
    jfile ann/p/Ann2.java <<'EOF'
package ann.p;
public @interface Ann2 { Foo[] value() default {}; }
EOF
    jfile ann/p/Foo.java <<'EOF'
package ann.p;
public class Foo { }
EOF
}
case_of "注釈の型のエラーを、使う側が同じバッチの前に並ぶかどうかに依らず 1 回だけ数える" \
    "printf '\n// c\n' >> work/src/ann/z/Ann.java && printf '\n// c\n' >> work/src/ann/p/Ann2.java" \
    no setup_annotation_errors

# 注釈の既定値の式（qm.Api.NAME）が、jar のクラスの参照する無いクラス（qm.Missing。注釈の型のファイルの import が
# 解決に失敗している）に当たる。以前は既定値をまとめて読み（getAllMemberValuePairs）、JDT の打ち切りが抜けて、
# 使う側 Z のファイルの解析ごと失敗していた。全件解析では注釈の型 B が先に解決されるので失敗せず、差分更新で Z だけを
# 解析し直すと失敗し、Z の呼び出し（Z.z -> Z.h）が消えていた。今は既定値をメンバーごとに読み、読めないものは飛ばす
setup_annotation_default_abort() {
    make_missing_class_jar
    jfile anb/B.java <<'EOF'
package anb;
import qm.Missing;
public @interface B { String value() default "svc"; String k() default qm.Api.NAME; }
EOF
    jfile anb/Z.java <<'EOF'
package anb;
@B class Z { void z() { h(); } void h() { } }
EOF
}
case_of "注釈の既定値が jar の無いクラスに当たっても、使う側のファイルの解析を失敗させない" \
    "printf '\n// c\n' >> work/src/anb/Z.java" no setup_annotation_default_abort
fi   # -- 候補の throws・単純名から作られた無い型・後ろのファイルの型・注釈の型のエラー

# --- 何も変わっていなければ書き直さない -----------------------------------
# 解析するファイルが無く、依存 jar・ソース一覧も同じで、どのブロックも有効なら、書き直しても同じバイト列に
# なるので旧キャッシュをそのまま残す（ファイルを作り直さない＝inode も更新時刻も変わらない）。
# 書き手の書くとおりの形でない（CRLF に変換された）キャッシュは、ブロックを再利用しつつ書き直して形を戻す
# （ブロックをバイトのまま写さず、行に戻して '\n' で書き直す経路）
unchanged_case() {
    echo "== 何も変わっていなければキャッシュを書き直さない =="
    rm -rf work .cache out out.log inc.log base.tsv inc.tsv full.tsv
    mkdir -p work && cp -r src work/src
    run base.tsv || return
    local before after
    before=$(stat -c %i:%Y "$(ls $CACHE)")
    sleep 1.1   # 書き直していれば更新時刻が変わるように、秒をまたぐ
    run inc.tsv || return
    after=$(stat -c %i:%Y "$(ls $CACHE)")
    if [ "$before" = "$after" ] && cmp -s base.tsv inc.tsv; then
        echo "  OK   キャッシュのファイルはそのまま（inode:更新時刻 $after、中身も同じ）"
    else
        echo "  NG   何も変わっていないのにキャッシュを書き直しています（$before -> $after）"; fail=1
    fi
    if [ "$PARSED" = 0 ] && [ "$REUSED" = "$TOTAL_FILES" ]; then
        echo "  OK   全件を再利用として数える（再利用=$REUSED）"
    else
        echo "  NG   再利用・新規解析の件数が書き直したときと違います（新規解析=$PARSED 再利用=$REUSED / $TOTAL_FILES 件）"; fail=1
    fi
    if grep -q -F -- "[cache] Nothing changed" out.log; then
        echo "  OK   そのまま使うことをログに出す"
    else
        echo "  NG   そのまま使うことがログに出ていません"; fail=1
    fi

    # CRLF に変換されたキャッシュ（git の改行変換を通ったなど）。そのままは残さず、書き直して '\n' に戻す
    sed -i 's/$/\r/' "$(ls $CACHE)"
    run crlf.tsv || return
    if cmp -s base.tsv crlf.tsv && [ "$PARSED" = 0 ] && [ "$REUSED" = "$TOTAL_FILES" ]; then
        echo "  OK   CRLF のキャッシュは全件再利用し、'\n' で書き直す（元のキャッシュと同じバイト列）"
    else
        echo "  NG   CRLF のキャッシュの扱いが期待と違います（新規解析=$PARSED 再利用=$REUSED）"
        cmp base.tsv crlf.tsv | head -2; fail=1
    fi
    if grep -q -F -- "[cache] Nothing changed" out.log; then
        echo "  NG   CRLF のキャッシュを書き直さずに残しています"; fail=1
    fi
    # F 行（ブロックの先頭）だけが CRLF。ブロックの範囲は F 行から始まるので、F 行の CR もそのブロックの形の崩れ
    # として見ること（前のブロックのものとして数えると、最後のブロックが CR ごとバイトのまま写される）
    sed -i '/^F\t/s/$/\r/' "$(ls $CACHE)"
    run crlf.tsv || return
    if cmp -s base.tsv crlf.tsv && [ "$PARSED" = 0 ]; then
        echo "  OK   F 行だけ CRLF のキャッシュも '\n' で書き直す（元のキャッシュと同じバイト列）"
    else
        echo "  NG   F 行だけ CRLF のキャッシュの扱いが期待と違います（新規解析=$PARSED）"
        cmp base.tsv crlf.tsv | head -2; fail=1
    fi

    # CRLF のまま 1 ファイルだけ変える。書き直すブロック（行に戻す経路）とそのまま写すブロックが混ざらないこと、
    # 全件解析と一致すること
    sed -i 's/$/\r/' "$(ls $CACHE)"
    printf '\n// comment only\n' >> work/src/inc/OneLineUser.java
    run inc.tsv || return
    local inc_csv=$OUT
    check_rows inc.tsv "CRLF のキャッシュから差分更新"
    if grep -q $'\r' inc.tsv; then
        echo "  NG   CRLF のキャッシュから差分更新 CR が残っています"; fail=1
    fi
    rm -rf .cache
    run full.tsv || return
    for f in call-hierarchy.csv methods.csv; do
        if diff --strip-trailing-cr -q "$inc_csv/$f" "$OUT/$f" > /dev/null; then
            echo "  OK   CRLF のキャッシュから差分更新 $f（差分更新 == 全件解析）"
        else
            echo "  NG   CRLF のキャッシュから差分更新 $f が全件解析と違います"
            diff --strip-trailing-cr "$inc_csv/$f" "$OUT/$f" | head -10; fail=1
        fi
    done
    if diff -q <(normalized inc.tsv) <(normalized full.tsv) > /dev/null; then
        echo "  OK   CRLF のキャッシュから差分更新 キャッシュ（差分更新 == 全件解析）"
    else
        echo "  NG   CRLF のキャッシュから差分更新 キャッシュが全件解析と違います"
        diff <(normalized inc.tsv) <(normalized full.tsv) | head -10; fail=1
    fi

    # 1 ファイルだけ変えれば書き直す（そのまま残す判定が効きすぎていないこと）
    before=$(stat -c %i:%Y "$(ls $CACHE)")
    sleep 1.1
    printf '\n// comment only\n' >> work/src/inc/OneLineUser.java
    run inc.tsv || return
    after=$(stat -c %i:%Y "$(ls $CACHE)")
    if [ "$before" != "$after" ] && [ "$PARSED" -ge 1 ]; then
        echo "  OK   1 ファイル変えれば書き直す（新規解析=$PARSED）"
    else
        echo "  NG   1 ファイル変えたのに書き直していません（新規解析=$PARSED、$before -> $after）"; fail=1
    fi
    rm -f crlf.tsv
}

# --- キャッシュを捨てる条件 ---------------------------------------------
# 事実の作り方が変わった（文字コード）／キャッシュが壊れている場合は、中途半端に再利用すると
# 呼び出しが静かに欠ける。丸ごと捨てて全件解析し直すこと
discard_case() {   # $1=ラベル  $2=壊す・変えるコマンド  $3=ログに出るはずの文字列  $4=出力が基準と一致すべきか(yes/no)
    echo "== $1 =="
    rm -rf work .cache out out.log inc.log base.tsv inc.tsv full.tsv case.properties
    mkdir -p work && cp -r src work/src
    cp jche.properties case.properties
    CONFIG=case.properties
    run base.tsv || { CONFIG=jche.properties; return; }
    local base_csv=$OUT

    eval "$2"
    run inc.tsv || { CONFIG=jche.properties; return; }
    CONFIG=jche.properties

    if grep -q -F -- "$3" out.log; then
        echo "  OK   $1 破棄したことをログに出す"
    else
        echo "  NG   $1 破棄したことがログに出ていません（「$3」）"; sed -n 1,10p out.log; fail=1
    fi
    if [ "$REUSED" = 0 ]; then
        echo "  OK   $1 再利用せず全件解析した"
    else
        echo "  NG   $1 壊れた・古いキャッシュを再利用しています（再利用=$REUSED）"; fail=1
    fi
    if [ "$4" = yes ]; then
        if diff --strip-trailing-cr -q "$base_csv/call-hierarchy.csv" "$OUT/call-hierarchy.csv" > /dev/null; then
            echo "  OK   $1 出力は壊れる前と同じ"
        else
            echo "  NG   $1 出力が壊れる前と違います"
            diff --strip-trailing-cr "$base_csv/call-hierarchy.csv" "$OUT/call-hierarchy.csv" | head -10; fail=1
        fi
    fi
}

if section "キャッシュを捨てる条件"; then
# ソースの文字コードはキャッシュの鍵に入っている。source.encoding が空欄なら pom.xml から
# 決まるので、.java を1行も触らずに解釈が変わることがある
discard_case "文字コードの変更" \
    "printf 'source.encoding=MS932\n' >> case.properties" \
    "[cache]" no

# 途中で切れたキャッシュ。切れた場所より前のブロックは「サイズも内容ハッシュも一致する」ように
# 見えるので、印が無いことで気づけなければ、そのファイルの呼び出しが静かに欠ける
discard_case "途中で切れたキャッシュ" \
    "head -n -3 \$(ls .cache/*/analysis-cache.tsv) > cut.tmp && mv cut.tmp \$(ls .cache/*/analysis-cache.tsv)" \
    "[cache]" yes

# 文字が壊れたキャッシュ。解析ごと失敗させず、破棄して全件解析に倒すこと
discard_case "文字が壊れたキャッシュ" \
    "printf '\\xff\\xfe bad\\n' >> \$(ls .cache/*/analysis-cache.tsv)" \
    "[cache]" yes

# 形式の版が古いキャッシュ。列の並びが変わっているので、再利用すると「エラー」ではなく
# 「静かに違う結果」になる（実際に、C 行の列を変えたのに版を上げ忘れたことがある。
# そのときは recvKey を recvKind として読んでいた）。版だけを書き換えて、捨てることを見る
discard_case "形式の版が古いキャッシュ" \
    "sed -i '1s/^jche-cache-v[0-9]*/jche-cache-v1/' \$(ls .cache/*/analysis-cache.tsv)" \
    "[cache]" yes

# 解析に使った JDT の版が違うキャッシュ。バインディングの解決・JLS の解釈・条件式のテキストは JDT の版で
# 変わりうるので、鍵（ヘッダ行の jdt=）が違えば捨てる。以前は鍵に入っておらず、JDT を上げても再利用していた
discard_case "JDT の版が違うキャッシュ" \
    "sed -i -E '1s/\tjdt=[^\t]*/\tjdt=0.0.0/' \$(ls .cache/*/analysis-cache.tsv)" \
    "[cache]" yes
fi   # -- キャッシュを捨てる条件

# --- 1 ブロックだけが壊れたキャッシュ ------------------------------------
# 各ブロックは F 行に検査値（crc）を持つ。行の形を保ったまま中身だけが変わった（書き換え・化け）ブロックは、
# 検査値が合わないので、ソースが変わったブロックと同じく、そのファイル（と、そのファイルの型を使うファイル）を
# 解析し直す（ほかのブロックは再利用する）。検査値が無ければ
# 壊れた中身がそのまま出力に出る
TOTAL_FILES=$(ls src/inc/*.java | wc -l)

# C 行 1 行の、呼び出し箇所の行番号の最後の 1 文字だけを別の数字にする（行の形は保つ）。壊したブロックの
# パスを出力する。$2=first なら最初に C 行を持つブロック、middle なら最初でも最後でもないブロックのうち
# C 行を持つものの真ん中（中断した実行の一時ファイルは最後のブロックが書きかけなので、それ以外を壊す）
damage_call_row() {   # $1=キャッシュ（か一時ファイル）  $2=first|middle
    python3 - "$1" "$2" <<'PY'
import sys
p, where = sys.argv[1], sys.argv[2]
lines = open(p, encoding='utf-8').read().split('\n')
blocks = []                     # [パス, 最初の C 行の位置]
for i, line in enumerate(lines):
    if line.startswith('F\t'):
        blocks.append([line.split('\t')[1], None])
    elif blocks and blocks[-1][1] is None and line.startswith('C\t'):
        blocks[-1][1] = i
if where == 'middle':
    candidates = [b for b in blocks[1:-1] if b[1] is not None]
    target = candidates[len(candidates) // 2] if candidates else None
else:
    target = next((b for b in blocks if b[1] is not None), None)
if target is None:
    sys.exit(0)
i = target[1]
cols = lines[i].split('\t')
cols[3] = cols[3][:-1] + str((int(cols[3][-1]) + 1) % 10)
lines[i] = '\t'.join(cols)
open(p, 'w', encoding='utf-8').write('\n'.join(lines))
print(target[0])
PY
}

damaged_block_case() {
    echo "== ブロックの中身が壊れていたら、そのファイル（と依存するファイル）だけ解析し直す =="
    rm -rf work .cache out out.log inc.log base.tsv inc.tsv full.tsv
    mkdir -p work && cp -r src work/src
    run base.tsv || return
    local damaged
    damaged=$(damage_call_row "$(ls $CACHE)" first)
    if [ -z "$damaged" ]; then
        echo "  NG   C 行が見つからず、壊せませんでした"; fail=1; return
    fi
    run inc.tsv || return
    local inc_csv=$OUT
    check_rows inc.tsv "壊れたブロック 差分更新"
    check_refs inc.tsv "壊れたブロック 差分更新"
    if [ "$PARSED" -ge 1 ] && [ "$PARSED" -lt "$TOTAL_FILES" ] && [ "$REUSED" -ge 1 ]; then
        echo "  OK   壊れたブロック（$damaged）を含む $PARSED / $TOTAL_FILES 件だけを解析し直した"
    else
        echo "  NG   壊れたブロックの扱いが期待と違います（新規解析=$PARSED 再利用=$REUSED / $TOTAL_FILES 件）"; fail=1
    fi
    if grep -q -F -- "failed the integrity check" out.log; then
        echo "  OK   壊れたブロック 検査値が合わないことをログに出す"
    else
        echo "  NG   壊れたブロック 検査値が合わないことがログに出ていません"; fail=1
    fi
    # 壊れたブロックは解析し直せば済み、利用者が対処することは無い（Log.info）。案内は作らない
    if [ -f "$inc_csv/warnings.txt" ]; then
        echo "  NG   壊れたブロック 解析し直しただけで warnings.txt ができています"; head -5 "$inc_csv/warnings.txt"; fail=1
    else
        echo "  OK   壊れたブロック warnings.txt は作らない（利用者が対処することではない）"
    fi
    rm -rf .cache
    run full.tsv || return
    for f in call-hierarchy.csv methods.csv; do
        if diff --strip-trailing-cr -q "$inc_csv/$f" "$OUT/$f" > /dev/null; then
            echo "  OK   壊れたブロック $f（解析し直し == 全件解析）"
        else
            echo "  NG   壊れたブロック $f が全件解析と違います"
            diff --strip-trailing-cr "$inc_csv/$f" "$OUT/$f" | head -10; fail=1
        fi
    done
    if diff -q <(normalized inc.tsv) <(normalized full.tsv) > /dev/null; then
        echo "  OK   壊れたブロック キャッシュ（解析し直し == 全件解析）"
    else
        echo "  NG   壊れたブロック キャッシュが全件解析と違います"
        diff <(normalized inc.tsv) <(normalized full.tsv) | head -10; fail=1
    fi
}
if section "1 ブロックだけが壊れたキャッシュ・何も変わっていなければ書き直さない"; then
damaged_block_case
unchanged_case
fi   # -- 1 ブロックだけが壊れたキャッシュ・何も変わっていなければ書き直さない

# --- 以前の形式が残したファイル ------------------------------------------
# キャッシュが 2 ファイルだった版の dataflow-cache.tsv（と一時ファイル）は、もう読まないので消す。
# 利用者が対処することではないので、確認してほしいことの案内（warnings.txt）は作らない。
# 残っていてもキャッシュの再利用には影響しない
legacy_files_case() {
    echo "== 以前の形式が残した dataflow-cache.tsv を消す =="
    rm -rf work .cache out out.log base.tsv inc.tsv
    mkdir -p work && cp -r src work/src
    run base.tsv || return
    local dir f
    dir=$(dirname "$(ls $CACHE)")
    for f in dataflow-cache.tsv dataflow-cache.tsv.tmp dataflow-cache.tsv.partial; do
        printf 'jche-dataflow-v7\tsource=17\n' > "$dir/$f"
    done
    run inc.tsv || return
    if ls "$dir"/dataflow-cache.tsv* > /dev/null 2>&1; then
        echo "  NG   以前の形式のファイルが残っています: $(ls "$dir")"; fail=1
    else
        echo "  OK   以前の形式のファイル（dataflow-cache.tsv と一時ファイル）を消した"
    fi
    if grep -q -F -- "[cache] Deleted dataflow-cache.tsv" out.log; then
        echo "  OK   消したことをログに出す"
    else
        echo "  NG   消したことがログに出ていません"; fail=1
    fi
    if [ -f "$OUT/warnings.txt" ]; then
        echo "  NG   消しただけで warnings.txt ができています"; head -5 "$OUT/warnings.txt"; fail=1
    else
        echo "  OK   warnings.txt は作らない（利用者が対処することではない）"
    fi
    if [ "$PARSED" = 0 ] && [ "$REUSED" = "$TOTAL_FILES" ]; then
        echo "  OK   キャッシュはそのまま再利用した（$REUSED 件）"
    else
        echo "  NG   以前の形式のファイルがあるだけで解析し直しています（新規解析=$PARSED 再利用=$REUSED）"; fail=1
    fi
}
if section "以前の形式が残したファイル"; then
legacy_files_case
fi   # -- 以前の形式が残したファイル

# --- 中断した実行からの引き継ぎ -----------------------------------------
# フェーズ1の途中で実行が終わると一時ファイル（.tmp）だけが残る。次の実行は、これから解析する
# ファイルのぶんをパースし直さずに書き写す。正しさの理屈は変えないので、結果は引き継ぎ無しと一致する
# 中断した実行が残す一時ファイルを作る。完成したキャッシュを .tmp へ移し、末尾を削って
# 「最後のブロックが書き終わっていない」状態にする（実際の中断と同じ形）
make_partial() {
    local cache
    cache=$(ls .cache/*/analysis-cache.tsv)
    head -n -3 "$cache" > "$cache.tmp"
    rm -f "$cache"
}

salvage_case() {   # $1=ラベル  $2=引き継ぐ前に行う書き換え（空なら何もしない）  $3=引き継げるはずか(yes/no)
                   # $4=引き継ぎありの実行のログに出るはずの文字列（省略可）
    echo "== $1 =="
    rm -rf work .cache out out.log inc.log base.tsv inc.tsv full.tsv case.properties
    mkdir -p work && cp -r src work/src
    run base.tsv || return          # まず完成したキャッシュを作る
    make_partial
    [ -n "$2" ] && eval "$2"

    run inc.tsv || return           # 引き継ぎありの実行
    local inc_csv=$OUT
    SALVAGE_PARSED=$PARSED
    check_rows inc.tsv "$1 引き継ぎ"
    check_refs inc.tsv "$1 引き継ぎ"
    # ログは次の実行（引き継ぎ無し）で上書きされるので、ここで見る
    if [ -n "${4:-}" ]; then
        if grep -q -F -- "$4" out.log; then
            echo "  OK   $1 ログに「$4」が出る"
        else
            echo "  NG   $1 ログに「$4」が出ていません"; fail=1
        fi
    fi

    if [ "$3" = yes ]; then
        if [ "$PARSED" -lt "$TOTAL_FILES" ]; then
            echo "  OK   $1 解析し直したのは $PARSED / $TOTAL_FILES 件（引き継ぎが効いている）"
        else
            echo "  NG   $1 引き継げていません（$PARSED / $TOTAL_FILES 件を解析し直した）"; fail=1
        fi
    else
        if [ "$PARSED" = "$TOTAL_FILES" ]; then
            echo "  OK   $1 引き継がず $PARSED / $TOTAL_FILES 件を解析し直した"
        else
            echo "  NG   $1 引き継いではいけない状態で引き継いでいます（$PARSED / $TOTAL_FILES 件）"; fail=1
        fi
    fi
    if ls .cache/*/*.partial > /dev/null 2>&1 || ls .cache/*/*.tmp > /dev/null 2>&1; then
        echo "  NG   $1 一時ファイルが残っています: $(ls .cache/*/)"; fail=1
    else
        echo "  OK   $1 一時ファイルが残らない"
    fi

    rm -rf .cache
    run full.tsv || return          # 同じソースを引き継ぎ無しで
    for f in call-hierarchy.csv methods.csv; do
        if diff --strip-trailing-cr -q "$inc_csv/$f" "$OUT/$f" > /dev/null; then
            echo "  OK   $1 $f（引き継ぎ == 引き継ぎ無し）"
        else
            echo "  NG   $1 $f が引き継ぎの有無で違います"
            diff --strip-trailing-cr "$inc_csv/$f" "$OUT/$f" | head -10; fail=1
        fi
    done
    if diff -q <(normalized inc.tsv) <(normalized full.tsv) > /dev/null; then
        echo "  OK   $1 キャッシュ（引き継ぎ == 引き継ぎ無し）"
    else
        echo "  NG   $1 キャッシュが引き継ぎの有無で違います"
        diff <(normalized inc.tsv) <(normalized full.tsv) | head -10; fail=1
    fi
}

if section "中断した実行からの引き継ぎ"; then
salvage_case "中断した実行からの引き継ぎ" "" yes
plain_salvage_parsed=$SALVAGE_PARSED

# 一時ファイルの途中のブロックが壊れていたら（行の形を保ったまま中身が変わった）、そのブロックだけを
# 引き継がずに解析し直す。旧キャッシュのパス1 と同じく検査値で見る。検査値を見ていないと、
# 壊れた行がそのまま新しいキャッシュと出力に書き写される（下の「引き継ぎ無し」との比較で捕まる）
salvage_case "一時ファイルの途中のブロックが壊れていたら、そのファイルだけ解析し直す" \
    "DAMAGED=\$(damage_call_row \$(ls .cache/*/analysis-cache.tsv.tmp) middle)" yes "failed the integrity check"
if [ -z "${DAMAGED:-}" ]; then
    echo "  NG   一時ファイルの途中に C 行を持つブロックが無く、壊せませんでした"; fail=1
elif [ -n "$plain_salvage_parsed" ] && [ "$SALVAGE_PARSED" = $((plain_salvage_parsed + 1)) ]; then
    echo "  OK   壊れたブロック（$DAMAGED）のファイルだけが増えて $SALVAGE_PARSED 件を解析し直した"
else
    echo "  NG   解析し直した件数が期待と違います（$SALVAGE_PARSED 件。壊さなければ $plain_salvage_parsed 件）"; fail=1
fi

# 更新時刻だけが変わっても引き継ぐ（git のチェックアウトや CI のワークスペース作り直しの再現）。
# 同一性に更新時刻を入れていると、ここで引き継げなくなる
salvage_case "更新時刻だけ変わっても引き継ぐ" \
    "find work/src -type f -exec touch {} +" yes

# 中断してからソースが1つでも変われば引き継がない。
# 引き継ぐブロックは他のファイルの内容にも依存する（呼び出し先・親型・定数の値はバインディング解決の
# 結果）ので、そのファイル自身が変わっていなくてもブロックは古くなる。
# ここでは Base.java の定数を変える（2段先の Client.java に値が焼き込まれている）
salvage_case "中断後にソースが変わったら引き継がない" \
    "sed -i 's/inc.AlphaDao/inc.BetaDao/' work/src/inc/Base.java" no

# 中断のあとで形式の版が上がった（ツールを更新した）。一時ファイルのヘッダを見ていないと、
# 旧形式の行を新しいキャッシュへそのまま書き写してしまう
salvage_case "一時ファイルの版が古ければ引き継がない" \
    "sed -i '1s/^jche-cache-v[0-9]*/jche-cache-v1/' \$(ls .cache/*/analysis-cache.tsv.tmp)" no
fi   # -- 中断した実行からの引き継ぎ

# --- 前の実行が残した一時ファイル ----------------------------------------
# 終了フックも動かない終わり方（SIGKILL・停電）では、依存の索引・エッジの記録・型解決に失敗した呼び出しの行が
# キャッシュのフォルダに残る。次の実行の最初に消すこと（GitHub Actions はフォルダを丸ごと保存するので、
# 残すと保存するキャッシュが無駄に大きくなる）。解析し直せば済み、利用者が対処することではないので
# warnings.txt は作らない。キャッシュ本体の一時ファイル（analysis-cache.tsv.tmp）は中断からの引き継ぎに
# 使うので、消さずに引き継ぐこと（ほかの一時ファイルと取り違えて消していないこと）
LEFTOVERS="analysis-cache.tsv.deps-1.tmp analysis-cache.tsv.edges-1.tmp analysis-cache.tsv.unresolved-2.tmp"
plant_leftovers() {   # $1=キャッシュのフォルダ
    local f
    for f in $LEFTOVERS; do
        printf 'left by a killed run\n' > "$1/$f"
    done
}
check_leftovers_gone() {   # $1=キャッシュのフォルダ  $2=ラベル
    local f left=""
    for f in $LEFTOVERS; do
        [ -e "$1/$f" ] && left="$left $f"
    done
    if [ -z "$left" ]; then
        echo "  OK   $2 前の実行が残した一時ファイル（依存の索引・エッジの記録・型解決に失敗した呼び出しの行）を消した"
    else
        echo "  NG   $2 前の実行が残した一時ファイルが残っています:$left"; fail=1
    fi
    if [ -n "${OUT:-}" ] && [ -f "$OUT/warnings.txt" ]; then
        echo "  NG   $2 一時ファイルを消しただけで warnings.txt ができています"; head -5 "$OUT/warnings.txt"; fail=1
    else
        echo "  OK   $2 warnings.txt は作らない（利用者が対処することではない）"
    fi
}

leftover_temp_case() {
    echo "== 前の実行が残した一時ファイルを消す =="
    rm -rf work .cache out out.log base.tsv inc.tsv
    mkdir -p work && cp -r src work/src
    run base.tsv || return
    local dir
    dir=$(dirname "$(ls $CACHE)")

    # 中断した実行が残すキャッシュ本体の一時ファイル（引き継ぐ）と、消すべき一時ファイルを一緒に置く
    make_partial
    plant_leftovers "$dir"
    run inc.tsv || return   # run は、実行のあとに *.tmp が 1 つでも残っていれば NG にする
    check_leftovers_gone "$dir" "引き継ぎのある実行"
    if [ "$PARSED" -lt "$TOTAL_FILES" ]; then
        echo "  OK   analysis-cache.tsv.tmp は消さずに引き継いだ（解析し直したのは $PARSED / $TOTAL_FILES 件）"
    else
        echo "  NG   analysis-cache.tsv.tmp を引き継いでいません（$PARSED / $TOTAL_FILES 件を解析し直した）"; fail=1
    fi

    # 何も変わっていない実行（キャッシュを書き直さずに終わる経路）でも消す
    plant_leftovers "$dir"
    run inc.tsv || return
    check_leftovers_gone "$dir" "何も変わっていない実行"
    if grep -q -F -- "[cache] Nothing changed" out.log; then
        echo "  OK   何も変わっていない実行 一時ファイルがあってもキャッシュはそのまま使う"
    else
        echo "  NG   何も変わっていない実行 一時ファイルがあるだけでキャッシュを書き直しています"; fail=1
    fi
}
if section "前の実行が残した一時ファイル"; then
leftover_temp_case
fi   # -- 前の実行が残した一時ファイル

# --- 強制終了（SIGTERM）でも一時ファイルが残らない ---------------------------
# Ctrl+C・kill・GitHub Actions の中止や時間切れ・IDE が解析サーバーを止めたとき（SIGINT / SIGTERM）は
# finally が動かない。JVM の終了フック（jche.cache.TempFiles）が、依存の索引・エッジの記録・型解決に失敗した
# 呼び出しの行を消すこと。キャッシュ本体の一時ファイル（analysis-cache.tsv.tmp）は次の実行が引き継ぐので消さないこと。
#
# ログの「Phase 2/3」を待つのではなく、一時ファイルそのものができたのを見てから止める（止めた時点で消すべき
# ファイルがあったことが確かになる）。10 ミリ秒おきに見る。
#   フェーズ2・3 … test/demo を初めて解析し、エッジの記録か型解決に失敗した呼び出しの行ができたら止める。
#                  test/demo は小さく、グラフの構築から出力までが 0.1 秒ほどで終わるので、止める前に終わって
#                  しまったら、このツール自身のソース（依存 jar なしで読むので型解決に失敗した呼び出しが多く、
#                  出力に数秒かかる）でやり直す
#   フェーズ1   … 解析済みの test/demo のファイルを 1 つ変えて解析し、依存の索引とキャッシュ本体の一時ファイルが
#                  そろったら（パス2 の解析中）止める
# 止める前に解析が終わってしまったときだけ、理由を出して飛ばす（NG にはしない）
KW=killwork
kill_config() {   # $1=解析するプロジェクト（src を持つフォルダ）
    cat > $KW/kill.properties <<EOF
project.root=$1
source.folders=src
library.folders=
library.build.tool=none
source.encoding=UTF-8
cache.enabled=true
cache.folder=./cache
dataflow.enabled=true
output.encoding=UTF-8
output.folder=./out
EOF
}
kill_left() {   # 消すべき一時ファイル（依存の索引・エッジの記録・型解決に失敗した呼び出しの行）
    find $KW/cache \( -name '*.deps-*.tmp' -o -name '*.edges-*.tmp' -o -name '*.unresolved-*.tmp' \) 2>/dev/null
}
seen_graph_temps() {   # フェーズ2・3 の一時ファイル（エッジの記録・型解決に失敗した呼び出しの行）がある
    [ -n "$(find $KW/cache \( -name '*.edges-*.tmp' -o -name '*.unresolved-*.tmp' \) 2>/dev/null)" ]
}
seen_phase1_temps() {   # 依存の索引とキャッシュ本体の一時ファイルがそろっている（パス1 を終えて、パス2 以降にいる）
    [ -n "$(find $KW/cache -name '*.deps-*.tmp' 2>/dev/null)" ] \
        && [ -n "$(find $KW/cache -name 'analysis-cache.tsv.tmp' 2>/dev/null)" ]
}
# 解析を裏で始め、$1（条件の関数）が成り立ったら SIGTERM を送る。KILL_STATUS に終了コードを入れる
# （SIGTERM で終われば 143。0 なら止める前に終わった）
kill_when() {
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$CP" jche.CallHierarchyExporter $KW/kill.properties \
        > $KW/kill.log 2>&1 &
    local pid=$! i
    for ((i = 0; i < 12000; i++)); do   # 最大 2 分
        if "$1"; then
            kill -TERM "$pid" 2>/dev/null
            break
        fi
        kill -0 "$pid" 2>/dev/null || break
        sleep 0.01
    done
    wait "$pid"
    KILL_STATUS=$?
}
kill_run_plain() {   # 止めずに最後まで解析する -> KILL_STATUS
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$CP" jche.CallHierarchyExporter $KW/kill.properties \
        > $KW/kill.log 2>&1
    KILL_STATUS=$?
}
check_killed() {   # $1=ラベル。止めたあとに消すべき一時ファイルが残っていないこと
    local left
    left=$(kill_left)
    if [ -z "$left" ]; then
        echo "  OK   $1 SIGTERM で止めても一時ファイルが残らない（終了フックが消した）"
    else
        echo "  NG   $1 SIGTERM で止めたあとに一時ファイルが残っています: $left"; fail=1
    fi
}

kill_case() {
    echo "== 強制終了（SIGTERM）でも一時ファイルが残らない =="
    local label project killed=""
    # フェーズ2・3。止める前に終わってしまったら、大きいプロジェクトで 1 回だけやり直す
    for project in "$ROOT/test/demo" "$ROOT"; do
        if [ "$project" = "$ROOT" ]; then label="フェーズ2・3（このツールのソース）"; else label="フェーズ2・3（demo）"; fi
        rm -rf $KW && mkdir -p $KW
        kill_config "$project"
        kill_when seen_graph_temps
        if [ "$KILL_STATUS" = 143 ]; then
            killed=1
            check_killed "$label"
            break
        elif [ "$KILL_STATUS" = 0 ]; then
            echo "  --   $label 一時ファイルを見て止める前に解析が終わりました"
        else
            echo "  NG   $label 解析が失敗しました（終了コード $KILL_STATUS）"; tail -5 $KW/kill.log; fail=1
            killed=failed
            break
        fi
    done
    if [ -z "$killed" ]; then
        echo "  SKIP フェーズ2・3 どちらのプロジェクトでも止める前に解析が終わったため、終了フックを確かめられませんでした"
    fi

    # フェーズ1。解析済みのキャッシュがあり、1 ファイル変えた実行を、依存の索引があるあいだに止める
    label="フェーズ1（demo）"
    rm -rf $KW && mkdir -p $KW
    cp -r "$ROOT/test/demo/src" $KW/src
    kill_config "$PWD/$KW"
    kill_run_plain
    if [ "$KILL_STATUS" != 0 ]; then
        echo "  NG   $label 最初の解析が失敗しました（終了コード $KILL_STATUS）"; tail -5 $KW/kill.log; fail=1; return
    fi
    printf '\n// changed\n' >> $KW/src/fx/dao/UserDaoImpl.java
    kill_when seen_phase1_temps
    if [ "$KILL_STATUS" = 0 ]; then
        echo "  SKIP $label 依存の索引を見て止める前に解析が終わったため、終了フックを確かめられませんでした"
        rm -rf $KW
        return
    elif [ "$KILL_STATUS" != 143 ]; then
        echo "  NG   $label 解析が失敗しました（終了コード $KILL_STATUS）"; tail -5 $KW/kill.log; fail=1; return
    fi
    check_killed "$label"
    # キャッシュ本体の一時ファイルは引き継ぎに使うので、終了フックは消さない。ただし、止める合図が届く前に
    # フェーズ1 を終えていれば（集計の行がログにある）、一時ファイルは本物のキャッシュに置き換わっている
    if [ -n "$(find $KW/cache -name 'analysis-cache.tsv.tmp')" ]; then
        echo "  OK   $label 中断からの引き継ぎに使う analysis-cache.tsv.tmp は消さない"
    elif LC_ALL=C grep -a -q -E '=[0-9]+.*=[0-9]+.*=[0-9]+[[:space:]]*$' $KW/kill.log; then
        echo "  --   $label 止める合図が届く前にフェーズ1 を終えていました（analysis-cache.tsv.tmp は本物に置き換わった）"
    else
        echo "  NG   $label 終了フックが analysis-cache.tsv.tmp（中断からの引き継ぎに使う）まで消しています"; fail=1
    fi
    # 次の実行は引き継いで最後まで進み、何も残さない
    kill_run_plain
    if [ "$KILL_STATUS" = 0 ] && [ -z "$(find $KW/cache -name '*.tmp' -o -name '*.partial')" ]; then
        echo "  OK   $label 次の実行は最後まで進み、一時ファイルを残さない"
    else
        echo "  NG   $label 止めたあとの実行が失敗したか、一時ファイルが残っています（終了コード $KILL_STATUS）: $(ls $KW/cache/*/)"
        fail=1
    fi
    rm -rf $KW
}
if section "強制終了（SIGTERM）でも一時ファイルが残らない"; then
kill_case
fi   # -- 強制終了（SIGTERM）でも一時ファイルが残らない

# --- 依存 jar の並び順 -------------------------------------------------
# jar の集合が同じでも、クラスパス上の並びが変われば同名クラスの解決先が変わる（先勝ち）。
# 並び順を見ていないと、追加も変更も削除も 0 件になって全ファイルが再利用され、
# 古い解決結果がそのまま残る（#104）。
#
# jarorder/libsrc/a と b は同じ dup.Shared を別のシグネチャで持つ。解析対象は run(1) を呼ぶので、
# run(int) を持つ b が勝てば run(int)、a が勝てば run(long) に解決される。
jar_order_case() {   # $1=題材のフォルダ（src/ と libsrc/a・libsrc/b を持つ）  [$2=ラベルに足す言葉]
    local label="依存 jar の並び順${2:+（$2）}"
    echo "== $label =="
    rm -rf jarwork .cache out out.log inc.tsv full.tsv jarorder.properties
    mkdir -p jarwork
    cp -r "$1/src" jarwork/src
    # 標準エラーはいったんファイルへ（JAVA_TOOL_OPTIONS の通知が混ざるため）。
    # 失敗したときだけ、その通知を除いて中身を出す
    for v in a b; do
        if ! "$JAVAC_BIN" -d "jarwork/classes-$v" $(find "$1/libsrc/$v" -name '*.java') 2> jarwork/tool.log; then
            echo "  NG   検査用 jar のコンパイルに失敗しました"
            grep -v JAVA_TOOL_OPTIONS jarwork/tool.log | head -5; fail=1; return
        fi
        mkdir -p "jarwork/lib$v"
        if ! ( cd "jarwork/classes-$v" && "$JAR_BIN" cf "../lib$v/dup-$v.jar" . ) 2> jarwork/tool.log; then
            echo "  NG   検査用 jar を作れませんでした"
            grep -v JAVA_TOOL_OPTIONS jarwork/tool.log | head -5; fail=1; return
        fi
    done

    CONFIG=jarorder.properties
    order_config() {   # $1=library.folders の並び
        cat > jarorder.properties <<EOF
project.root=./jarwork
source.folders=src
library.folders=$1
library.build.tool=none
source.encoding=UTF-8
entry.packages=${ORDER_ENTRY-app.Main}
exclude.packages=java.**,javax.**
cache.enabled=true
cache.folder=./.cache
dataflow.enabled=true
branch.pruning.enabled=true
output.encoding=UTF-8
output.folder=./out
EOF
    }

    order_config "liba,libb"
    run base.tsv || { CONFIG=jche.properties; return; }

    order_config "libb,liba"            # 並びだけを入れ替える（jar の中身は同じ）
    run inc.tsv || { CONFIG=jche.properties; return; }
    local inc_csv=$OUT
    check_rows inc.tsv "$label 差分更新"
    if [ "$PARSED" -ge 1 ]; then
        echo "  OK   $label 入れ替えを検知して解析し直した"
    else
        echo "  NG   $label 入れ替えを検知していません（新規解析=$PARSED）"; fail=1
    fi

    rm -rf .cache
    run full.tsv || { CONFIG=jche.properties; return; }
    for f in call-hierarchy.csv methods.csv; do
        if diff --strip-trailing-cr -q "$inc_csv/$f" "$OUT/$f" > /dev/null; then
            echo "  OK   $label $f（差分更新 == 全件解析）"
        else
            echo "  NG   $label $f が差分更新と全件解析で違います"
            diff --strip-trailing-cr "$inc_csv/$f" "$OUT/$f" | head -10; fail=1
        fi
    done
    # 入れ替えで解決先が実際に変わっていること（変わらなければ検査が素通りする）
    if diff -q <(normalized_facts base.tsv) <(normalized_facts full.tsv) > /dev/null; then
        echo "  NG   $label 入れ替えで解決先が変わっていません（検査が素通りします）"; fail=1
    else
        echo "  OK   $label 入れ替えで解決先が変わっている"
    fi

    # 並びを変えずにもう一度。並び順の判定が効きすぎて毎回解析し直していないこと
    run again.tsv || { CONFIG=jche.properties; return; }
    CONFIG=jche.properties
    if [ "$PARSED" = 0 ]; then
        echo "  OK   $label 変えなければ解析し直さない"
    else
        echo "  NG   $label 変えていないのに解析し直しています（新規解析=$PARSED）"; fail=1
    fi
    rm -f again.tsv
}

if section "依存 jar の並び順"; then
jar_order_case jarorder

# jar の無名パッケージ（デフォルトパッケージ）のクラスの並び。以前は L 行のパッケージに無名パッケージが入らず、
# 並びを入れ替えても検知しなかった（LibraryFact#UNNAMED_PACKAGE）
rm -rf jarorder-unnamed && mkdir -p jarorder-unnamed/src jarorder-unnamed/libsrc/a jarorder-unnamed/libsrc/b
printf 'public class UseBase {\n    public void go() {\n        new Base().m("x");\n    }\n}\n' \
    > jarorder-unnamed/src/UseBase.java
printf 'public class Base {\n    public void m(Object o) {\n    }\n}\n' > jarorder-unnamed/libsrc/a/Base.java
printf 'public class Base {\n    public void m(Object o) {\n    }\n\n    public void m(String s) {\n    }\n}\n' \
    > jarorder-unnamed/libsrc/b/Base.java
ORDER_ENTRY= jar_order_case jarorder-unnamed "無名パッケージ"
rm -rf jarorder-unnamed
fi   # -- 依存 jar の並び順

# --- キャッシュの健全性（同じフォルダを使う実行・解析のあいだの書き換え・ソースフォルダの並び・同じクラスが 2 つ） ---
# 作業フォルダは integrity/。検査用の小さなプログラム（tools/）もここにコンパイルする
IW=integrity
rm -rf $IW && mkdir -p $IW
if ! "$JAVAC_BIN" --release 17 -encoding UTF-8 -cp "$CP" -d $IW/tools \
        tools/*.java tools/jche/analysis/*.java 2> $IW/javac.log; then
    echo "  NG   検査用のプログラム（tools/）のコンパイルに失敗しました"; grep -v JAVA_TOOL_OPTIONS $IW/javac.log | head -5
    echo "FAIL"; exit 1
fi
TOOLS_CP="$IW/tools:$CP"

integrity_config() {   # $1=設定ファイル  $2=project.root  $3=source.folders  $4=キャッシュのフォルダ  $5=出力フォルダ
    cat > "$1" <<EOF
project.root=$2
source.folders=$3
library.folders=
library.build.tool=none
source.encoding=UTF-8
source.level=17
exclude.packages=java.**,javax.**
cache.enabled=true
cache.folder=$4
dataflow.enabled=true
output.encoding=UTF-8
output.folder=$5
EOF
}
# 解析を 1 回。終了コードを IRC に、出力フォルダを IOUT に、集計の再利用・新規解析の件数を IREUSED・IPARSED に入れる
integrity_run() {   # $1=設定ファイル  $2=ログ  （環境変数はそのまま渡る）
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$CP" jche.CallHierarchyExporter "$1" > "$2" 2>&1
    IRC=$?
    IOUT=$(ls -d "$(dirname "$1")"/out-"$(basename "$1" .properties)"/*/ 2>/dev/null | sort | tail -1 | sed 's#/$##')
    local summary
    summary=$(LC_ALL=C grep -a -E -m1 '=[0-9]+.*=[0-9]+.*=[0-9]+[[:space:]]*$' "$2")
    IREUSED=$(LC_ALL=C sed -E 's/^[^=]*=([0-9]+).*$/\1/' <<< "$summary")
    IPARSED=$(LC_ALL=C sed -E 's/^[^=]*=[0-9]+[^=]*=([0-9]+).*$/\1/' <<< "$summary")
}
# 設定ファイル（$1）と同じフォルダに、出力フォルダ out-<設定ファイル名>/ とキャッシュ cache/ を使う設定を書く
integrity_cfg() {   # $1=設定ファイル  $2=project.root  $3=source.folders  [$4=キャッシュのフォルダ]
    local d
    d=$(cd "$(dirname "$1")" && pwd)
    integrity_config "$1" "$2" "$3" "${4:-$d/cache}" "$d/out-$(basename "$1" .properties)"
}
same_csv() {   # $1=ラベル  $2=出力フォルダ  $3=比べる出力フォルダ
    local f
    for f in call-hierarchy.csv methods.csv; do
        if [ -s "$2/$f" ] && diff --strip-trailing-cr -q "$2/$f" "$3/$f" > /dev/null; then
            echo "  OK   $1 $f（全件解析と同じ）"
        else
            echo "  NG   $1 $f が全件解析と違います（または空）"
            diff --strip-trailing-cr "$2/$f" "$3/$f" 2>&1 | head -10; fail=1
        fi
    done
}
wait_for_file() {   # $1=ファイル。最大 60 秒待つ。できれば 0
    local i
    for ((i = 0; i < 600; i++)); do
        [ -e "$1" ] && return 0
        sleep 0.1
    done
    return 1
}

# 同じキャッシュのフォルダを使う実行（CLI と Eclipse・VS Code のプラグインの解析サーバー、同じフォルダを使う CI の
# ジョブ）は、フォルダの錠（jche.cache.CacheLock）で 1 つずつにする。以前は錠が無く、片方がもう片方の書きかけの
# 一時ファイル（analysis-cache.tsv.tmp）を引き継ぎに奪って本物に差し替え、呼び出しの 1 本も無い CSV を「成功」として
# 出すことがあった（docs/cache-unification-qa.md の Q56）
lock_case() {
    echo "== 同じキャッシュのフォルダを使う実行は 1 つずつ（錠） =="
    local d=$IW/lock
    rm -rf $d && mkdir -p $d && cp -r src $d/src
    integrity_cfg $d/a.properties "$PWD/$d" src
    integrity_cfg $d/b.properties "$PWD/$d" src "$PWD/$d/cache"
    integrity_cfg $d/full.properties "$PWD/$d" src "$PWD/$d/fullcache"
    integrity_run $d/a.properties $d/a0.log
    [ "$IRC" = 0 ] || { echo "  NG   最初の解析に失敗しました"; tail -5 $d/a0.log; fail=1; return; }
    local cache
    cache=$(ls $d/cache/*/analysis-cache.tsv)

    # (1) 待つ上限を過ぎたら、何を待っていたかを言って失敗する（錠なしで進めない）
    "$JAVA_BIN" -cp "$TOOLS_CP" LockHolder "$cache" 15000 $d/held1 > $d/holder1.log 2>&1 &
    local holder=$!
    wait_for_file $d/held1 || { echo "  NG   錠を持つ役のプログラムが錠を取れません"; cat $d/holder1.log; fail=1; return; }
    printf '\n// changed 1\n' >> $d/src/inc/Log.java
    JCHE_CACHE_LOCK_WAIT_SECONDS=1 integrity_run $d/a.properties $d/a1.log
    if [ "$IRC" != 0 ] && grep -q -F "kept using the cache folder" $d/a1.log \
            && [ -n "$IOUT" ] && grep -q -F "The run failed" "$IOUT/warnings.txt" 2>/dev/null; then
        echo "  OK   錠を持たれたまま待つ上限を過ぎたら、理由を言って失敗する（warnings.txt の「The run failed」）"
    else
        echo "  NG   錠を持たれているのに、待たずに進んだか、失敗の理由が出ていません（終了コード $IRC）"
        grep -a -E 'WARN|ERROR|cache\]' $d/a1.log | head -5; fail=1
    fi
    kill $holder 2>/dev/null; wait $holder 2>/dev/null

    # (2) ほかの実行が錠を放すまで待ち、放されたら最後まで進む
    "$JAVA_BIN" -cp "$TOOLS_CP" LockHolder "$cache" 3000 $d/held2 > $d/holder2.log 2>&1 &
    holder=$!
    wait_for_file $d/held2 || { echo "  NG   錠を持つ役のプログラムが錠を取れません"; cat $d/holder2.log; fail=1; return; }
    integrity_run $d/a.properties $d/a2.log
    wait $holder 2>/dev/null
    local waited_out=$IOUT
    if [ "$IRC" = 0 ] && grep -q -F "waiting until it finishes" $d/a2.log; then
        echo "  OK   ほかの実行が錠を持っているあいだは待ち、放されたら最後まで進む"
    else
        echo "  NG   錠を待っていません（終了コード $IRC）"; grep -a -E 'WARN|ERROR|cache\]' $d/a2.log | head -5; fail=1
    fi
    integrity_run $d/full.properties $d/full2.log
    same_csv "錠を待った実行" "$waited_out" "$IOUT"

    # (3) 2 つの実行を同時に始める（どちらも書き直す）。どちらも成功し、どちらの出力も全件解析と同じ
    printf '\n// changed 3\n' >> $d/src/inc/Log.java
    printf '\n// changed 3\n' >> $d/src/inc/Client.java
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$CP" jche.CallHierarchyExporter $d/a.properties > $d/a3.log 2>&1 &
    local pa=$!
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$CP" jche.CallHierarchyExporter $d/b.properties > $d/b3.log 2>&1 &
    local pb=$!
    wait $pa; local ra=$?
    wait $pb; local rb=$?
    rm -rf $d/fullcache
    integrity_run $d/full.properties $d/full3.log
    local full_out=$IOUT
    if [ "$ra" = 0 ] && [ "$rb" = 0 ]; then
        echo "  OK   同時に始めた 2 つの実行がどちらも成功する"
    else
        echo "  NG   同時に始めた実行が失敗しました（$ra / $rb）"; tail -n 3 $d/a3.log $d/b3.log; fail=1
    fi
    same_csv "同時に始めた実行 1" "$(ls -d $d/out-a/*/ | sort | tail -1 | sed 's#/$##')" "$full_out"
    same_csv "同時に始めた実行 2" "$(ls -d $d/out-b/*/ | sort | tail -1 | sed 's#/$##')" "$full_out"
    # 残ったキャッシュは壊れておらず、そのまま再利用できる
    integrity_run $d/a.properties $d/a4.log
    if [ "$IRC" = 0 ] && [ "$IPARSED" = 0 ] && ! grep -q -F "failed the integrity check" $d/a4.log; then
        echo "  OK   同時に始めた実行のあとのキャッシュは壊れておらず、全件再利用できる"
    else
        echo "  NG   同時に始めた実行のあとのキャッシュを再利用できません（新規解析=$IPARSED）"; fail=1
    fi
    same_csv "同時に始めた実行のあとの再利用" "$IOUT" "$full_out"
    local left
    left=$(find $d/cache -name '*.tmp' -o -name '*.partial')
    if [ -z "$left" ]; then
        echo "  OK   一時ファイルが残らない（錠のファイル analysis-cache.tsv.lock だけが残る）"
    else
        echo "  NG   一時ファイルが残っています: $left"; fail=1
    fi

    # (4) グラフの構築は、書き終えていない・別の版のキャッシュから組まない（黙って空の CSV を出さない）
    if "$JAVA_BIN" -cp "$TOOLS_CP" GraphCheck "$(ls $d/cache/*/analysis-cache.tsv)" $d/graph > $d/graph.log 2>&1; then
        grep -a -E '^  (OK|NG)' $d/graph.log
    else
        grep -a -E '^  (OK|NG)|Exception' $d/graph.log | head -10
        echo "  NG   グラフの構築が、書き終えていないキャッシュを受け付けました（test/incremental/$d/graph.log）"; fail=1
    fi
}
if section "同じキャッシュのフォルダを使う実行は 1 つずつ（錠）"; then
lock_case
fi   # -- 同じキャッシュのフォルダを使う実行は 1 つずつ（錠）

# 解析のあいだに書き換えたソース。F 行の内容ハッシュは解析の前（パス1）に取るので、JDT が読む前に書き換えられると、
# 前の中身のハッシュと後の中身の事実が組になって残る。そのあとで元に戻すと、ハッシュが一致して古い事実を
# 再利用し続けていた（docs/cache-unification-qa.md の Q57）。書き換えは jche.analysis.EditDuringRunCheck が
# 決まった時点（そのファイルを含むバッチを JDT に渡す直前）で行う
edit_project() {   # $1=フォルダ
    mkdir -p "$1/src/e"
    cat > "$1/src/e/Main.java" <<'EOF'
package e;

public class Main {
    public static void main(String[] args) {
        new Worker().work();
    }
}
EOF
    cat > "$1/src/e/Worker.java" <<'EOF'
package e;

public class Worker {
    void work() {
        Helper.one();
    }
}
EOF
    cat > "$1/src/e/Helper.java" <<'EOF'
package e;

public class Helper {
    static void one() {
    }

    static void two() {
    }
}
EOF
}
edit_during_run_case() {   # $1=ラベル  $2=書き換えるファイル（src/e/ の名前）  $3=書き換えた後の中身
    echo "== 解析のあいだに書き換えたソース（$1） =="
    local d=$IW/edit
    rm -rf $d && mkdir -p $d && edit_project $d
    integrity_cfg $d/c.properties "$PWD/$d" src
    integrity_cfg $d/full.properties "$PWD/$d" src "$PWD/$d/fullcache"
    integrity_run $d/c.properties $d/c0.log
    [ "$IRC" = 0 ] || { echo "  NG   最初の解析に失敗しました"; tail -5 $d/c0.log; fail=1; return; }
    # Worker を変える（この実行で解析する）。解析の直前に $2 を $3 に書き換え、実行のあとで元に戻す
    sed -i 's/Helper.one();/Helper.one();\n        Helper.one();/' $d/src/e/Worker.java
    cp $d/src/e/$2 $d/before.java
    printf '%s\n' "$3" > $d/during.java
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$TOOLS_CP" jche.analysis.EditDuringRunCheck $d/c.properties \
        src/e/Worker.java $d/src/e/$2 $d/during.java > $d/c1.log 2>&1
    local rc=$?
    cp $d/before.java $d/src/e/$2
    if [ "$rc" != 0 ]; then
        echo "  NG   書き換えを挟んだ解析が失敗しました（終了コード $rc）"; grep -a -E 'NG|ERROR' $d/c1.log | head -5; fail=1; return
    fi
    if grep -q -F "changed while the analysis was running" $d/c1.log; then
        echo "  OK   解析のあいだに書き換えられたことをログに出す"
    else
        echo "  NG   解析のあいだに書き換えられたことがログに出ていません"; fail=1
    fi
    # 元に戻したソースで差分更新 -> 全件解析と同じであること（書き換えた中身の事実を再利用しない）
    integrity_run $d/c.properties $d/c2.log
    local inc_out=$IOUT
    if [ "$IRC" = 0 ] && [ "${IPARSED:-0}" -ge 1 ]; then
        echo "  OK   書き換えられたファイルを次の実行で解析し直した（新規解析=$IPARSED）"
    else
        echo "  NG   書き換えられたファイルを次の実行で解析し直していません（新規解析=${IPARSED:-?}）"; fail=1
    fi
    integrity_run $d/full.properties $d/full.log
    same_csv "解析のあいだに書き換えたソース（$1）" "$inc_out" "$IOUT"
    if diff -q <(normalized "$(ls $d/cache/*/analysis-cache.tsv)") \
               <(normalized "$(ls $d/fullcache/*/analysis-cache.tsv)") > /dev/null; then
        echo "  OK   解析のあいだに書き換えたソース（$1） キャッシュ（差分更新 == 全件解析）"
    else
        echo "  NG   解析のあいだに書き換えたソース（$1） キャッシュが全件解析と違います"
        diff <(normalized "$(ls $d/cache/*/analysis-cache.tsv)") \
             <(normalized "$(ls $d/fullcache/*/analysis-cache.tsv)") | head -10; fail=1
    fi
}
if section "解析のあいだに書き換えたソース・消して戻す・足して消す"; then
# 解析するファイルそのものを、JDT が読む前に書き換える（呼び出し先を Helper.two に）
edit_during_run_case "解析するファイル" Worker.java "$(printf 'package e;\n\npublic class Worker {\n    void work() {\n        Helper.two();\n    }\n}')"
# 解析するファイルが参照するファイル（再利用するブロック）を書き換える。JDT はソースパスから書き換え後の中身を読む
edit_during_run_case "参照されるファイル" Helper.java "$(printf 'package e;\n\npublic class Helper {\n    static void oneRenamed() {\n    }\n}')"

# 解析のあいだにソースを消して戻す・足して消す。一覧を作ったときのファイルの大きさと更新時刻だけを見ていたので、
# (1) 消したファイルは「次の実行ではソースに無いので解析し直される」として見逃し、同じ中身で戻すと、消えていたあいだに
# 解析したファイル（Worker。Helper が無いのでエラー）のブロックを再利用し続けた。(2) 一覧に無かったファイル
# （Worker と同じパッケージの Util。オンデマンド import の q.Util を隠す）を足して解析のあとで消すと、Worker は
# 消えた e.Util を呼ぶブロックのまま再利用され続け、q.Util.x の呼び出しが出なかった。今は、ソースが消えた・増えたら
# この実行で解析したファイルのブロックの内容ハッシュも空にする（CacheUpdater#invalidateChangedDuringRun）
edit_during_run_set_case() {   # $1=ラベル  $2=delete|add
    echo "== 解析のあいだにソースを$1 =="
    local d=$IW/editset
    rm -rf $d && mkdir -p $d && edit_project $d
    mkdir -p $d/src/q
    printf 'package q;\n\npublic class Util {\n    public static void x() {\n    }\n}\n' > $d/src/q/Util.java
    sed -i 's/^package e;$/package e;\n\nimport q.*;/; s/Helper.one();/Helper.one();\n        Util.x();/' $d/src/e/Worker.java
    integrity_cfg $d/c.properties "$PWD/$d" src
    integrity_cfg $d/full.properties "$PWD/$d" src "$PWD/$d/fullcache"
    integrity_run $d/c.properties $d/c0.log
    sed -i 's/Helper.one();/Helper.one();\n        Helper.one();/' $d/src/e/Worker.java
    local rc
    if [ "$2" = delete ]; then
        "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$TOOLS_CP" jche.analysis.EditDuringRunCheck $d/c.properties \
            src/e/Worker.java $d/src/e/Helper.java - > $d/c1.log 2>&1
        rc=$?
        mv $d/src/e/Helper.java.away $d/src/e/Helper.java
    else
        printf 'package e;\n\npublic class Util {\n    public static void x() {\n    }\n}\n' > $d/during.java
        "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$TOOLS_CP" jche.analysis.EditDuringRunCheck $d/c.properties \
            src/e/Worker.java $d/src/e/Util.java $d/during.java > $d/c1.log 2>&1
        rc=$?
        rm -f $d/src/e/Util.java
    fi
    if [ "$rc" != 0 ]; then
        echo "  NG   ソースを$1解析が失敗しました（終了コード $rc）"; grep -a -E 'NG|ERROR' $d/c1.log | head -5; fail=1; return
    fi
    if grep -q -F "changed while the analysis was running" $d/c1.log; then
        echo "  OK   解析のあいだにソースが消えた・増えたことをログに出す"
    else
        echo "  NG   解析のあいだにソースが消えた・増えたことがログに出ていません"; fail=1
    fi
    integrity_run $d/c.properties $d/c2.log
    local inc_out=$IOUT
    integrity_run $d/full.properties $d/full.log
    same_csv "解析のあいだにソースを$1" "$inc_out" "$IOUT"
    if diff -q <(normalized "$(ls $d/cache/*/analysis-cache.tsv)") \
               <(normalized "$(ls $d/fullcache/*/analysis-cache.tsv)") > /dev/null; then
        echo "  OK   解析のあいだにソースを$1 キャッシュ（差分更新 == 全件解析）"
    else
        echo "  NG   解析のあいだにソースを$1 キャッシュが全件解析と違います"
        diff <(normalized "$(ls $d/cache/*/analysis-cache.tsv)") \
             <(normalized "$(ls $d/fullcache/*/analysis-cache.tsv)") | head -10; fail=1
    fi
}
edit_during_run_set_case "消して戻す" delete
edit_during_run_set_case "足して消す" add
fi   # -- 解析のあいだに書き換えたソース・消して戻す・足して消す

# 同じクラスが 2 つのソースフォルダにある。JDT は同じバッチの 2 つ目に「型が重複している」エラーを出してその型を
# 捨て、別々のバッチならどちらも読む。差分更新が片方だけを解析すると全件解析と事実が違っていた（Q61）。
# ソースフォルダの並びを入れ替えると、どちらのファイルがエラーになるかも変わる（Q58）
dup_project() {   # $1=フォルダ
    mkdir -p "$1/s1/p" "$1/s2/p"
    cat > "$1/s1/p/Main.java" <<'EOF'
package p;

public class Main {
    public static void main(String[] args) {
        new Dup().a();
        new Dup().b();
    }

    static void x() {
    }

    static void y() {
    }
}
EOF
    cat > "$1/s1/p/Dup.java" <<'EOF'
package p;

public class Dup {
    public void a() {
        Main.x();
    }
}
EOF
    cat > "$1/s2/p/Dup.java" <<'EOF'
package p;

public class Dup {
    public void b() {
        Main.y();
    }
}
EOF
}
dup_case() {
    echo "== 同じクラスが 2 つのソースフォルダにある =="
    local d=$IW/dup
    rm -rf $d && mkdir -p $d && dup_project $d
    integrity_cfg $d/c.properties "$PWD/$d" s1,s2
    integrity_cfg $d/full.properties "$PWD/$d" s1,s2 "$PWD/$d/fullcache"
    integrity_run $d/c.properties $d/c0.log
    [ "$IRC" = 0 ] || { echo "  NG   最初の解析に失敗しました"; tail -5 $d/c0.log; fail=1; return; }
    printf '\n// changed\n' >> $d/s2/p/Dup.java
    integrity_run $d/c.properties $d/c1.log
    local inc_out=$IOUT
    integrity_run $d/full.properties $d/full.log
    same_csv "片方だけを書き換えた差分更新" "$inc_out" "$IOUT"
    if diff -q <(normalized "$(ls $d/cache/*/analysis-cache.tsv)") \
               <(normalized "$(ls $d/fullcache/*/analysis-cache.tsv)") > /dev/null; then
        echo "  OK   片方だけを書き換えた差分更新 キャッシュ（差分更新 == 全件解析）"
    else
        echo "  NG   片方だけを書き換えた差分更新 キャッシュが全件解析と違います"
        diff <(normalized "$(ls $d/cache/*/analysis-cache.tsv)") \
             <(normalized "$(ls $d/fullcache/*/analysis-cache.tsv)") | head -10; fail=1
    fi
    # 重複を黙って通さない（2 つ目のファイルはコンパイルエラーとして warnings.txt に載る。全件解析でも差分更新でも）
    if grep -q -F -- "- s2/p/Dup.java" "$inc_out/warnings.txt" 2>/dev/null \
            && grep -q -F -- "- s2/p/Dup.java" "$IOUT/warnings.txt" 2>/dev/null; then
        echo "  OK   重複した型のファイルが warnings.txt に載る（差分更新でも全件解析でも）"
    else
        echo "  NG   重複した型のファイルが warnings.txt に載っていません"; fail=1
    fi
    echo "== ソースフォルダの並びを入れ替える =="
    integrity_cfg $d/c.properties "$PWD/$d" s2,s1
    integrity_cfg $d/full.properties "$PWD/$d" s2,s1 "$PWD/$d/fullcache2"
    integrity_run $d/c.properties $d/c2.log
    inc_out=$IOUT
    if [ "$IRC" = 0 ] && [ "$IREUSED" = 0 ] && grep -q -F "source folder order" $d/c2.log; then
        echo "  OK   並びを入れ替えたらキャッシュを再利用しない"
    else
        echo "  NG   並びを入れ替えたのにキャッシュを再利用しています（再利用=${IREUSED:-?}）"; fail=1
    fi
    integrity_run $d/full.properties $d/full2.log
    same_csv "ソースフォルダの並びを入れ替えた実行" "$inc_out" "$IOUT"
    # 入れ替えで解決先が実際に変わっていること（変わらなければ検査が素通りする）
    if diff -q "$inc_out/call-hierarchy.csv" "$(ls -d $d/out-c/*/ | sort | head -1)call-hierarchy.csv" > /dev/null; then
        echo "  NG   並びを入れ替えても出力が変わっていません（検査が素通りします）"; fail=1
    else
        echo "  OK   並びを入れ替えると出力が変わる"
    fi
}
if section "同じクラスが 2 つのソースフォルダにある"; then
dup_case
fi   # -- 同じクラスが 2 つのソースフォルダにある

# 差分更新と全件解析で、CSV・warnings.txt・キャッシュ（ブロックの並べ替え後）が同じこと
same_all() {   # $1=ラベル  $2=差分更新の出力フォルダ  $3=全件解析の出力フォルダ  $4=差分更新のキャッシュのフォルダ  $5=全件解析のキャッシュのフォルダ
               # $6=errors-move なら F 行のエラー数を伏せて比べる（normalized_noerr）
    local norm=normalized
    [ "${6:-}" = errors-move ] && norm=normalized_noerr
    same_csv "$1" "$2" "$3"
    if diff -q <(cat "$2/warnings.txt" 2>/dev/null) <(cat "$3/warnings.txt" 2>/dev/null) > /dev/null; then
        echo "  OK   $1 warnings.txt（全件解析と同じ）"
    else
        echo "  NG   $1 warnings.txt が全件解析と違います"
        diff <(cat "$2/warnings.txt" 2>/dev/null) <(cat "$3/warnings.txt" 2>/dev/null) | head -10; fail=1
    fi
    if diff -q <($norm "$(ls $4/*/analysis-cache.tsv)") <($norm "$(ls $5/*/analysis-cache.tsv)") > /dev/null; then
        echo "  OK   $1 キャッシュ（差分更新 == 全件解析）"
    else
        echo "  NG   $1 キャッシュが全件解析と違います"
        diff <($norm "$(ls $4/*/analysis-cache.tsv)") <($norm "$(ls $5/*/analysis-cache.tsv)") | head -10
        fail=1
    fi
}

# --- クラスパスとソースの形（シンボリックリンク・クラスフォルダの .java・jmod・同じ名前のエントリ・1 件ずつ指定した
#     クラスフォルダ・解析のあいだの依存 jar の書き換え）---------------------------------------------------------
# JDT はソースパスとクラスパスのフォルダをリンクをたどって読み、クラスフォルダの .java もソースとして読み、jmod は
# classes/ の下をパッケージとして読み、同じ名前の jar のエントリは目次の後ろのものを使う。一覧と指紋（L 行）がこれと
# 食い違うと、変化を検知できずに差分更新だけが古い事実を再利用していた（docs/cache-unification-qa.md）。
# 題材は $IW/shape/p に作り、設定の source.folders と足す行はケースごとに渡す
SHAPE=$IW/shape
shape_cfg() {   # $1=設定ファイル  $2=source.folders  $3=キャッシュのフォルダ  $4=足す行（改行区切り。省略可）
    local d
    d=$(cd "$(dirname "$1")" && pwd)
    cat > "$1" <<EOF
project.root=$d/p
source.folders=$2
library.build.tool=none
source.encoding=UTF-8
source.level=17
exclude.packages=java.**,javax.**
cache.enabled=true
cache.folder=$3
dataflow.enabled=true
output.encoding=UTF-8
output.folder=$d/out-$(basename "$1" .properties)
${4:-}
EOF
}
# 1 ケース: 題材を作る -> 解析 -> 書き換え -> 差分更新 -> キャッシュなしの全件解析 -> 一致と、書き換えが効いていることを見る。
# 用意と書き換えの関数は $SHAPE の中で動く。最初の解析の結果は SHAPE_BASE_OUT・SHAPE_BASE_PARSED に残す
shape_case() {   # $1=ラベル  $2=用意する関数  $3=書き換える関数  $4=source.folders  $5=足す設定の行
    echo "== $1 =="
    local d=$SHAPE inc_out
    SHAPE_BASE_OUT="" SHAPE_BASE_PARSED=""
    rm -rf $d && mkdir -p $d/p
    ( cd $d && $2 ) > $d/setup.log 2>&1 || { echo "  NG   $1 題材を作れませんでした"; tail -5 $d/setup.log; fail=1; return; }
    shape_cfg $d/c.properties "$4" "$PWD/$d/cache" "${5:-}"
    shape_cfg $d/full.properties "$4" "$PWD/$d/fullcache" "${5:-}"
    integrity_run $d/c.properties $d/c0.log
    [ "$IRC" = 0 ] || { echo "  NG   $1 最初の解析に失敗しました"; tail -5 $d/c0.log; fail=1; return; }
    SHAPE_BASE_OUT=$IOUT SHAPE_BASE_PARSED=$IPARSED
    cp $d/cache/*/analysis-cache.tsv $d/base.tsv
    ( cd $d && $3 ) >> $d/setup.log 2>&1 || { echo "  NG   $1 書き換えに失敗しました"; tail -5 $d/setup.log; fail=1; return; }
    integrity_run $d/c.properties $d/c1.log
    [ "$IRC" = 0 ] || { echo "  NG   $1 差分更新に失敗しました"; tail -5 $d/c1.log; fail=1; return; }
    inc_out=$IOUT
    integrity_run $d/full.properties $d/full.log
    [ "$IRC" = 0 ] || { echo "  NG   $1 全件解析に失敗しました"; tail -5 $d/full.log; fail=1; return; }
    same_all "$1" "$inc_out" "$IOUT" $d/cache $d/fullcache
    if diff -q <(normalized_facts $d/base.tsv) <(normalized_facts "$(ls $d/fullcache/*/analysis-cache.tsv)") \
            > /dev/null; then
        echo "  NG   $1 書き換えが事実に効いていません（検査が素通りします）"; fail=1
    else
        echo "  OK   $1 書き換えが事実に効いている"
    fi
}
# シンボリックリンクを作れる環境か（Windows の Git Bash は権限が無いと複製になる）
can_symlink() {
    local t=$IW/symlink-probe
    rm -rf $t && mkdir -p $t/a && ln -s a $t/b 2> /dev/null && [ -L $t/b ]
    local rc=$?
    rm -rf $t
    return $rc
}
shape_src() {   # $1=ソースフォルダ（p からの相対）  標準入力=クラス（1 行目の package から置き場所を決める）
    local body pkg name
    body=$(cat)
    pkg=$(sed -n 's/^package \([a-z.]*\);.*/\1/p' <<< "$body" | head -1)
    name=$(sed -n 's/.*public class \([A-Za-z0-9]*\).*/\1/p' <<< "$body" | head -1)
    mkdir -p "p/$1/${pkg//.//}"
    printf '%s\n' "$body" > "p/$1/${pkg//.//}/$name.java"
}
shape_javac() {   # $1=コンパイル先  $2...=ソース
    local out=$1
    shift
    mkdir -p "$out" && "$JAVAC_BIN" -nowarn -encoding UTF-8 -d "$out" "$@"
}
# Maven のリアクター。b が a に依存し、b の bp.U が解析対象でない gen.G を使う（a/target/classes に置く）
shape_reactor() {
    local parent='<parent><groupId>g</groupId><artifactId>root</artifactId><version>1</version></parent>'
    mkdir -p p/a/target p/b
    printf '<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>root</artifactId><version>1</version><packaging>pom</packaging><modules><module>a</module><module>b</module></modules></project>\n' > p/pom.xml
    printf '<project><modelVersion>4.0.0</modelVersion>%s<artifactId>a</artifactId></project>\n' "$parent" > p/a/pom.xml
    printf '<project><modelVersion>4.0.0</modelVersion>%s<artifactId>b</artifactId><dependencies><dependency><groupId>g</groupId><artifactId>a</artifactId><version>1</version></dependency></dependencies></project>\n' "$parent" > p/b/pom.xml
    printf 'package ap;\npublic class A { }\n' | shape_src a/src/main/java
    printf 'package bp;\npublic class U {\n    public void go() {\n        new gen.G().m("x");\n    }\n}\n' | shape_src b/src/main/java
}
shape_gen() {   # $1=gen.G の本体  $2=コンパイル先
    mkdir -p gsrc/gen && printf 'package gen;\npublic class G { %s }\n' "$1" > gsrc/gen/G.java && shape_javac "$2" gsrc/gen/G.java
}
REACTOR_FOLDERS=a/src/main/java,b/src/main/java
REACTOR_CFG=library.build.tool=maven

# ソースフォルダそのものがリンク（src -> real）。以前は 1 件も一覧に入らず、何も解析しなかった
setup_src_link() {
    mkdir -p p/real
    printf 'package app;\npublic class U {\n    public void go(V v) {\n        v.m("x");\n    }\n}\n' | shape_src real
    printf 'package app;\npublic class V {\n    public void m(Object o) {\n        w();\n    }\n    void w() {\n    }\n}\n' | shape_src real
    ln -s real p/src
}
edit_src_link() {
    printf 'package app;\npublic class V {\n    public void m(Object o) {\n        w();\n    }\n    public void m(String s) {\n    }\n    void w() {\n    }\n}\n' | shape_src real
}
# ソースフォルダの中のパッケージのフォルダがリンク（src/shared -> ../shared-src/shared）
setup_pkg_link() {
    printf 'package shared;\npublic class S {\n    public void m(Object o) {\n    }\n}\n' | shape_src shared-src
    printf 'package app;\npublic class U {\n    public void go(shared.S s) {\n        s.m("x");\n    }\n}\n' | shape_src src
    ln -s ../shared-src/shared p/src/shared
}
edit_pkg_link() {
    printf 'package shared;\npublic class S {\n    public void n(Object o) {\n    }\n}\n' | shape_src shared-src
}
# 祖先を指すリンク（src/app/loop -> ..）。輪の先へは入らない（同じファイルを 2 度数えない・止まらない）
setup_loop_link() {
    setup_src_link_plain
    ln -s .. p/src/app/loop
}
setup_src_link_plain() {
    printf 'package app;\npublic class U {\n    public void go(V v) {\n        v.m("x");\n    }\n}\n' | shape_src src
    printf 'package app;\npublic class V {\n    public void m(Object o) {\n    }\n}\n' | shape_src src
}
edit_loop_link() {
    printf 'package app;\npublic class V {\n    public void m(Object o) {\n    }\n    public void m(String s) {\n    }\n}\n' | shape_src src
}
# クラスフォルダ（兄弟モジュールの target/classes）そのものがリンク
setup_cls_link() {
    shape_reactor
    shape_gen 'public void m(Object o) { }' elsewhere/cls
    ln -s "$PWD/elsewhere/cls" p/a/target/classes
}
edit_cls_link() {
    shape_gen 'public void n(Object o) { }' elsewhere/cls
}
# クラスフォルダの中のパッケージのフォルダがリンク
setup_cls_pkg_link() {
    shape_reactor
    mkdir -p p/a/target/classes
    shape_gen 'public void m(Object o) { }' elsewhere/cls
    ln -s "$PWD/elsewhere/cls/gen" p/a/target/classes/gen
}
edit_cls_pkg_link() {
    shape_gen 'public void m(Object o) { } public void m(String s) { }' elsewhere/cls
}
# クラスフォルダの .java だけのクラス（JDT はソースとして読む）
setup_cls_source() {
    shape_reactor
    mkdir -p p/a/target/classes/gen
    printf 'package gen;\npublic class G { public void m(Object o) { } }\n' > p/a/target/classes/gen/G.java
}
edit_cls_source() {
    printf 'package gen;\npublic class G { public void n(Object o) { } }\n' > p/a/target/classes/gen/G.java
}
# 同じ名前の .class と .java があり、JDT は更新時刻の新しい方を読む。中身を変えずに .java を新しくする
setup_cls_newer() {
    shape_reactor
    shape_gen 'public void n(Object o) { }' p/a/target/classes
    printf 'package gen;\npublic class G { public void m(Object o) { } }\n' > p/a/target/classes/gen/G.java
    touch -t 202001010000 p/a/target/classes/gen/G.java
}
edit_cls_newer() {
    touch p/a/target/classes/gen/G.java
}
# jmod（library.jars）。クラスは classes/ の下にある
shape_jmod() {   # $1=l.D の本体
    rm -rf msrc mcls p/lib/l.jmod && mkdir -p msrc/l p/lib
    printf 'module lmod { exports l; }\n' > msrc/module-info.java
    printf 'package l;\npublic class D { %s }\n' "$1" > msrc/l/D.java
    shape_javac mcls msrc/module-info.java msrc/l/D.java && "$JMOD_BIN" create --class-path mcls p/lib/l.jmod
}
setup_jmod() {
    shape_jmod 'public void m(Object o) { }'
    printf 'package app;\npublic class U {\n    public void go(l.D d) {\n        d.m("x");\n    }\n}\n' | shape_src src
}
edit_jmod() {
    shape_jmod 'public void n(Object o) { }'
}
# 同じ名前のエントリが 2 つある jar。JDK と JDT は目次の後ろのものを使う。書き換えは 2 つの順を入れ替えるだけ
shape_dup_jar() {   # $1=先に置くクラスのフォルダ  $2=後に置くクラスのフォルダ
    python3 - "$1/l/A.class" "$2/l/A.class" p/lib/l.jar <<'PY'
import sys, warnings, zipfile
warnings.simplefilter('ignore')
first, second, jar = sys.argv[1:4]
with zipfile.ZipFile(jar, 'w') as z:
    z.write(first, 'l/A.class')
    z.write(second, 'l/A.class')
PY
}
setup_dup_entry() {
    mkdir -p jm/l jn/l p/lib
    printf 'package l;\npublic class A { public void m(Object o) { } }\n' > jm/l/A.java
    printf 'package l;\npublic class A { public void n(Object o) { } }\n' > jn/l/A.java
    shape_javac cm jm/l/A.java && shape_javac cn jn/l/A.java && shape_dup_jar cm cn
    printf 'package app;\npublic class U {\n    public void go(l.A a) {\n        a.m("x");\n    }\n}\n' | shape_src src
}
edit_dup_entry() {
    shape_dup_jar cn cm
}
# library.jars に書いたクラスフォルダ・.classpath の kind="lib" のクラスフォルダ。以前は jar を集めたフォルダとして
# 展開し、中に jar が無いので何も渡していなかった（呼び出しがどれも型解決に失敗した）
setup_cls_entry() {
    mkdir -p jb/l
    printf 'package l;\npublic class A { public void m(String s) { } }\n' > jb/l/A.java
    shape_javac p/cls jb/l/A.java
    printf 'package app;\npublic class U {\n    public void go() {\n        new l.A().m("x");\n    }\n}\n' | shape_src src
}
setup_cls_dotclasspath() {
    setup_cls_entry
    printf '<?xml version="1.0" encoding="UTF-8"?>\n<classpath>\n\t<classpathentry kind="src" path="src"/>\n\t<classpathentry kind="lib" path="cls"/>\n</classpath>\n' > p/.classpath
}
edit_cls_entry() {
    printf 'package l;\npublic class A { public void m(Object o) { } }\n' > jb/l/A.java
    shape_javac p/cls jb/l/A.java
}
cls_entry_resolved() {   # $1=ラベル。最初の解析で、クラスフォルダの型の呼び出しが解決できていて、警告が無いこと
    if grep -q -F 'A.m,RESOLVED' "$SHAPE_BASE_OUT/call-hierarchy.csv" 2> /dev/null \
            && [ ! -f "$SHAPE_BASE_OUT/warnings.txt" ]; then
        echo "  OK   $1 クラスフォルダの型を解決できる（warnings.txt も無い）"
    else
        echo "  NG   $1 クラスフォルダの型を解決できていない（または warnings.txt がある）"
        head -3 "$SHAPE_BASE_OUT/call-hierarchy.csv" 2> /dev/null; head -12 "$SHAPE_BASE_OUT/warnings.txt" 2> /dev/null
        fail=1
    fi
}

if section "クラスパスとソースの形（シンボリックリンク）"; then
if can_symlink; then
    shape_case "ソースフォルダそのものがシンボリックリンク" setup_src_link edit_src_link src
    if [ "${SHAPE_BASE_PARSED:-0}" = 2 ]; then
        echo "  OK   リンクの先のソースを一覧に入れて解析した（新規解析=2）"
    else
        echo "  NG   リンクの先のソースを解析していません（新規解析=${SHAPE_BASE_PARSED:-?}）"; fail=1
    fi
    shape_case "ソースフォルダの中のパッケージのフォルダがシンボリックリンク" setup_pkg_link edit_pkg_link src
    shape_case "ソースフォルダの中に祖先を指すシンボリックリンク" setup_loop_link edit_loop_link src
    if [ "${SHAPE_BASE_PARSED:-0}" = 2 ]; then
        echo "  OK   輪になったリンクの先を 2 度数えない（新規解析=2）"
    else
        echo "  NG   輪になったリンクの扱いが期待と違います（新規解析=${SHAPE_BASE_PARSED:-?}）"; fail=1
    fi
    shape_case "クラスフォルダそのものがシンボリックリンク" setup_cls_link edit_cls_link "$REACTOR_FOLDERS" "$REACTOR_CFG"
    shape_case "クラスフォルダの中のパッケージのフォルダがシンボリックリンク" setup_cls_pkg_link edit_cls_pkg_link \
        "$REACTOR_FOLDERS" "$REACTOR_CFG"
else
    echo "== シンボリックリンクのケース（シンボリックリンクを作れない環境なので見ない） =="
fi
fi   # -- クラスパスとソースの形（シンボリックリンク）
if section "クラスパスとソースの形（クラスフォルダの .java・jmod・同じ名前のエントリ・1 件ずつ指定したクラスフォルダ）"; then
shape_case "クラスフォルダの .java だけのクラスを書き換える" setup_cls_source edit_cls_source \
    "$REACTOR_FOLDERS" "$REACTOR_CFG"
shape_case "クラスフォルダの同じ名前の .class と .java の新しさが入れ替わる" setup_cls_newer edit_cls_newer \
    "$REACTOR_FOLDERS" "$REACTOR_CFG"
JMOD_BIN="$(dirname "$(command -v "$JAVAC_BIN")")/jmod"
if [ -x "$JMOD_BIN" ]; then
    shape_case "library.jars の jmod の中身を変える" setup_jmod edit_jmod src "library.jars=$PWD/$SHAPE/p/lib/l.jmod"
else
    echo "== library.jars の jmod（jmod コマンドが無いので見ない） =="
fi
shape_case "jar の同じ名前の 2 つのエントリの順を入れ替える" setup_dup_entry edit_dup_entry src "library.folders=lib"
shape_case "library.jars のクラスフォルダ" setup_cls_entry edit_cls_entry src "library.jars=$PWD/$SHAPE/p/cls"
cls_entry_resolved "library.jars のクラスフォルダ"
shape_case ".classpath の kind=\"lib\" のクラスフォルダ" setup_cls_dotclasspath edit_cls_entry ""
cls_entry_resolved ".classpath の kind=\"lib\" のクラスフォルダ"
fi   # -- クラスパスとソースの形（クラスフォルダの .java・jmod・同じ名前のエントリ・1 件ずつ指定したクラスフォルダ）

# 解析のあいだに依存 jar・クラスフォルダを書き換え、終わったあとで同じ中身に戻す（兄弟モジュールの clean ビルドなど）。
# 指紋（L 行）はパス0 で取るので戻した中身と一致し、書き換えた中身で解析したブロックを再利用し続けていた。
# 書き換えは jche.analysis.ClasspathSwapDuringRunCheck が最初のバッチを JDT に渡す直前に行う（最初の実行・キャッシュ無し）
classpath_swap_case() {   # $1=ラベル  $2=用意する関数  $3=書き換えるファイル（$SHAPE からの相対）  $4=書き換えた後の中身（- なら消す）
                          # $5=source.folders  $6=足す設定の行
    echo "== 解析のあいだに書き換えて戻した依存 jar・クラスフォルダ（$1） =="
    local d=$SHAPE inc_out rc
    rm -rf $d && mkdir -p $d/p
    ( cd $d && $2 ) > $d/setup.log 2>&1 || { echo "  NG   題材を作れませんでした"; tail -5 $d/setup.log; fail=1; return; }
    shape_cfg $d/c.properties "$5" "$PWD/$d/cache" "${6:-}"
    shape_cfg $d/full.properties "$5" "$PWD/$d/fullcache" "${6:-}"
    cp "$d/$3" $d/original.bin
    local replacement=-
    [ "$4" = - ] || replacement=$PWD/$d/$4
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$TOOLS_CP" jche.analysis.ClasspathSwapDuringRunCheck $d/c.properties \
        "$PWD/$d/$3" "$replacement" > $d/c0.log 2>&1
    rc=$?
    cp $d/original.bin "$d/$3"
    if [ "$rc" != 0 ]; then
        echo "  NG   書き換えを挟んだ解析が失敗しました（終了コード $rc）"; grep -a -E 'NG|ERROR' $d/c0.log | head -5; fail=1; return
    fi
    if grep -q -F "changed while the analysis was running" $d/c0.log; then
        echo "  OK   $1 解析のあいだに書き換えられたことをログに出す"
    else
        echo "  NG   $1 解析のあいだに書き換えられたことがログに出ていません"; fail=1
    fi
    integrity_run $d/c.properties $d/c1.log
    inc_out=$IOUT
    if [ "$IRC" = 0 ] && [ "${IPARSED:-0}" -ge 1 ]; then
        echo "  OK   $1 次の実行で解析し直した（新規解析=$IPARSED）"
    else
        echo "  NG   $1 次の実行で解析し直していません（新規解析=${IPARSED:-?}）"; fail=1
    fi
    integrity_run $d/full.properties $d/full.log
    same_all "解析のあいだに書き換えて戻した依存 jar・クラスフォルダ（$1）" "$inc_out" "$IOUT" $d/cache $d/fullcache
}
setup_swap_jar() {
    mkdir -p ja/la jb/la p/lib
    printf 'package la;\npublic class L { public void m(Object o) { } public void m(String s) { } }\n' > ja/la/L.java
    printf 'package la;\npublic class Other { }\n' > jb/la/Other.java
    shape_javac ca ja/la/L.java && shape_javac cb jb/la/Other.java \
        && ( cd ca && "$JAR_BIN" cf ../p/lib/l.jar la ) && ( cd cb && "$JAR_BIN" cf ../temp.jar la )
    printf 'package app;\npublic class C1 {\n    void go() {\n        new la.L().m("x");\n    }\n}\n' | shape_src src
    printf 'package app;\npublic class C2 {\n    void go() {\n        new la.L().m("y");\n    }\n}\n' | shape_src src
}
setup_swap_cls() {
    shape_reactor
    shape_gen 'public void m(Object o) { } public void m(String s) { }' p/a/target/classes
}
if section "解析のあいだの依存 jar・クラスフォルダの書き換え"; then
classpath_swap_case "jar を差し替える" setup_swap_jar p/lib/l.jar temp.jar src "library.folders=lib"
classpath_swap_case "クラスフォルダのクラスを消す" setup_swap_cls p/a/target/classes/gen/G.class - \
    "$REACTOR_FOLDERS" "$REACTOR_CFG"
# パス0 で読めなかった jar（書きかけ・zip でない）が、解析のあいだに読める中身になり、JDT がそれを読む。読めなかった jar は
# L 行にパッケージが無いので、あとで元の読めない中身に戻っても（消えても）、それを使うファイルを解析し直す手がかりが無い。
# 以前は読めなかったものの見かけを覚えず、書き終えたときに見比べていなかったので、読めた中身で解析したブロックが残り続けた
setup_swap_unreadable() {
    mkdir -p ja/la p/lib
    printf 'package la;\npublic class L { public void m(Object o) { } public void m(String s) { } }\n' > ja/la/L.java
    shape_javac ca ja/la/L.java && ( cd ca && "$JAR_BIN" cf ../temp.jar la )
    printf 'this is not a zip file (still being written)\n' > p/lib/l.jar
    printf 'package app;\npublic class C1 {\n    void go() {\n        new la.L().m("x");\n    }\n}\n' | shape_src src
    printf 'package app;\npublic class C2 {\n    void go() {\n        new la.L().m("y");\n    }\n}\n' | shape_src src
}
classpath_swap_case "パス0 で読めなかった jar が読める中身になる" setup_swap_unreadable p/lib/l.jar temp.jar src \
    "library.folders=lib"
fi   # -- 解析のあいだの依存 jar・クラスフォルダの書き換え

# 同じプロセスの中で JDK が jar の前の目次を見せ続け、ガベージコレクションでも解き放てない（何かが開いたまま持っている）
# とき、次の解析でも気づいて警告すること（jche.analysis.StaleSharedViewCheck）。以前は 1 回目で覚える指紋を今の中身の
# ものに置き換えていたので、2 回目は確かめずに前の目次で解析し直していた
if section "解き放てない前の目次"; then
echo "== 解き放てない前の目次（同じプロセスで 2 回走査する） =="
rm -rf $SHAPE && mkdir -p $SHAPE/j1/q $SHAPE/j2/q
printf 'package q;\npublic class L { public void m(Object o) { } }\n' > $SHAPE/j1/q/L.java
printf 'package q;\npublic class L { public void m(Object o) { } public void m(String s) { } }\n' > $SHAPE/j2/q/L.java
if shape_javac $SHAPE/c1 $SHAPE/j1/q/L.java && shape_javac $SHAPE/c2 $SHAPE/j2/q/L.java \
        && ( cd $SHAPE/c1 && "$JAR_BIN" cf ../l.jar q ) && ( cd $SHAPE/c2 && "$JAR_BIN" cf ../l2.jar q ); then
    if "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$TOOLS_CP" jche.analysis.StaleSharedViewCheck $SHAPE/l.jar $SHAPE/l2.jar \
            > $SHAPE/stale.log 2>&1; then
        grep -a '^OK' $SHAPE/stale.log | sed 's/^/  /'
    else
        echo "  NG   解き放てない前の目次の扱いが期待と違います"; grep -a -E '^(OK|NG)|Exception' $SHAPE/stale.log | sed 's/^/  /'
        fail=1
    fi
else
    echo "  NG   題材の jar を作れませんでした"; fail=1
fi
fi   # -- 解き放てない前の目次

# アノテーションの付いた package-info.java が 2 つのソースフォルダにある。JDT はアノテーションの付いたパッケージ宣言に
# package-info という型を作るので、同じバッチの 2 つ目は「型が重複している」エラーになり、別々のバッチならエラーにならない。
# 01eb510 は package-info.java を同じ名前の組にせず、片方だけを書き換えた差分更新では warnings.txt（コンパイルエラーの
# ファイルの一覧）が全件解析と食い違った（docs/cache-unification-qa.md の Q66）。どちらを書き換えても同じであること
pkginfo_case() {
    local d=$IW/pkginfo which inc_out
    for which in s2 s1; do
        echo "== アノテーションの付いた package-info.java が 2 つのソースフォルダにある（$which を書き換える） =="
        rm -rf $d && mkdir -p $d/s1/p $d/s2/p
        printf '@Deprecated\npackage p;\n' > $d/s1/p/package-info.java
        printf '@Deprecated\npackage p;\n' > $d/s2/p/package-info.java
        printf 'package p;\n\npublic class A {\n    static void x() {\n    }\n\n    public static void main(String[] args) {\n        x();\n    }\n}\n' \
            > $d/s1/p/A.java
        integrity_cfg $d/c.properties "$PWD/$d" s1,s2
        integrity_cfg $d/full.properties "$PWD/$d" s1,s2 "$PWD/$d/fullcache"
        integrity_run $d/c.properties $d/c0.log
        [ "$IRC" = 0 ] || { echo "  NG   最初の解析に失敗しました"; tail -5 $d/c0.log; fail=1; return; }
        printf '// touched\n' >> $d/$which/p/package-info.java
        integrity_run $d/c.properties $d/c1.log
        inc_out=$IOUT
        integrity_run $d/full.properties $d/full.log
        same_all "package-info.java（$which を書き換えた差分更新）" "$inc_out" "$IOUT" $d/cache $d/fullcache
        if grep -q -F -- "- s2/p/package-info.java" "$inc_out/warnings.txt" 2>/dev/null; then
            echo "  OK   後ろのフォルダの package-info.java が、差分更新でも重複した型として warnings.txt に載る"
        else
            echo "  NG   後ろのフォルダの package-info.java が warnings.txt に載っていません（題材が効いていない）"; fail=1
        fi
    done
}
if section "アノテーションの付いた package-info.java が 2 つのソースフォルダにある"; then
pkginfo_case
fi   # -- アノテーションの付いた package-info.java が 2 つのソースフォルダにある

# 同じ名前のファイルの組の片方を消す・そのフォルダを source.folders から外す。組が同じバッチにいたあいだ、後ろのほうには
# 「型が重複している」エラーが付いている。f491e2e は組を今のソースの一覧からしか作らず、消えたほうと組にならないので、
# 残ったほうのブロック（エラー付き）を再利用し、全件解析（エラーなし）と warnings.txt・キャッシュが食い違った
# （docs/cache-unification-qa.md の Q71）。消えたファイルの名前は旧キャッシュのヘッダ行のフォルダの一覧で求める
# （外したフォルダは今の設定に無い）。アノテーションの付いた package-info.java と、同じ名前の普通のクラスの両方で見る
pair_delete_case() {
    local d=$IW/pairdel kind route inc_out
    for kind in pkginfo dup; do
        for route in delete unlist; do
            echo "== 同じ名前のファイルの組の片方を消す（$kind・$route） =="
            rm -rf $d && mkdir -p $d/s1/p $d/s2/p
            if [ $kind = pkginfo ]; then
                printf '@Deprecated\npackage p;\n' > $d/s1/p/package-info.java
                printf '@Deprecated\npackage p;\n' > $d/s2/p/package-info.java
            else
                printf 'package p;\n\npublic class Dup {\n    void a() {\n        A.x();\n    }\n}\n' > $d/s1/p/Dup.java
                printf 'package p;\n\npublic class Dup {\n    void b() {\n        A.x();\n    }\n}\n' > $d/s2/p/Dup.java
            fi
            printf 'package p;\n\npublic class A {\n    static void x() {\n    }\n\n    public static void main(String[] args) {\n        x();\n    }\n}\n' \
                > $d/s2/p/A.java
            integrity_cfg $d/c.properties "$PWD/$d" s1,s2
            integrity_run $d/c.properties $d/c0.log
            [ "$IRC" = 0 ] || { echo "  NG   最初の解析に失敗しました"; tail -5 $d/c0.log; fail=1; return; }
            if [ $kind = pkginfo ] && ! grep -q -F -- "- s2/p/package-info.java" "$IOUT/warnings.txt" 2>/dev/null; then
                echo "  NG   組がそろっているあいだ、後ろの package-info.java に重複のエラーが付いていません（題材が効いていない）"; fail=1
            fi
            if [ $route = delete ]; then
                rm $d/s1/p/*.java
                integrity_cfg $d/c.properties "$PWD/$d" s1,s2
                integrity_cfg $d/full.properties "$PWD/$d" s1,s2 "$PWD/$d/fullcache"
            else
                integrity_cfg $d/c.properties "$PWD/$d" s2
                integrity_cfg $d/full.properties "$PWD/$d" s2 "$PWD/$d/fullcache"
            fi
            integrity_run $d/c.properties $d/c1.log
            inc_out=$IOUT
            integrity_run $d/full.properties $d/full.log
            same_all "組の片方を消した差分更新（$kind・$route）" "$inc_out" "$IOUT" $d/cache $d/fullcache
            if grep -q -F -- "s2/p/" "$inc_out/warnings.txt" 2>/dev/null; then
                echo "  NG   残ったほうに前のエラーが残っています（$kind・$route）"; grep -F -- "s2/p/" "$inc_out/warnings.txt" | head -3; fail=1
            else
                echo "  OK   残ったほうのファイルは、もうエラーとして載らない（$kind・$route）"
            fi
        done
    done
}
if section "同じ名前のファイルの組の片方を消す・外す"; then
pair_delete_case
fi   # -- 同じ名前のファイルの組の片方を消す・外す

# ソースフォルダを足す・外す。ヘッダ行のソースフォルダの一覧は、両方にあるフォルダの並びが同じで入れ子が無ければ
# 旧キャッシュを使い続けてよい（足したフォルダのファイルは足したファイル、外したフォルダのファイルは消したファイル）。
# 01eb510 は一覧のハッシュを鍵にしていたので、同じ project.root・同じキャッシュのフォルダで source.folders だけが
# 違う 2 つの設定（src と src,test）を交互に動かすと、毎回全件解析していた（docs/cache-unification-qa.md の Q67）。
# 題材は、足すフォルダ s2 に s1 と同じ名前のファイル（p/Dup.java。先に並べると解決先が変わる）と、s1 の型を使う
# ファイルを置く。入れ子のフォルダを足したときは使い続けない（コンパイル単位の名前が変わる）
folders_case() {
    local d=$IW/folders step folders inc_out
    rm -rf $d && mkdir -p $d/s1/p $d/s2/p $d/s2/q
    cat > $d/s1/p/Main.java <<'EOF'
package p;

public class Main {
    public static void main(String[] args) {
        new Dup().a();
        new Dup().b();
        Helper.h();
    }

    static void x() {
    }

    static void y() {
    }
}
EOF
    printf 'package p;\n\npublic class Dup {\n    public void a() {\n        Main.x();\n    }\n}\n' > $d/s1/p/Dup.java
    printf 'package p;\n\npublic class Helper {\n    static void h() {\n    }\n}\n' > $d/s1/p/Helper.java
    printf 'package p;\n\npublic class Dup {\n    public void a() {\n        Main.y();\n    }\n\n    public void b() {\n        Main.y();\n    }\n}\n' \
        > $d/s2/p/Dup.java
    printf 'package q;\n\npublic class T {\n    void t() {\n        p.Main.main(null);\n    }\n}\n' > $d/s2/q/T.java
    integrity_cfg $d/c.properties "$PWD/$d" s1
    integrity_run $d/c.properties $d/c0.log
    [ "$IRC" = 0 ] || { echo "  NG   最初の解析に失敗しました"; tail -5 $d/c0.log; fail=1; return; }
    local first_out=$IOUT
    step=0
    for folders in s2,s1 s1 s1,s2; do
        step=$((step + 1))
        echo "== ソースフォルダを足す・外す（$folders） =="
        integrity_cfg $d/c.properties "$PWD/$d" $folders
        integrity_run $d/c.properties $d/c$step.log
        inc_out=$IOUT
        if [ "$IRC" = 0 ] && [ "${IREUSED:-0}" -ge 1 ] && grep -q -F "Source folders were added or removed" $d/c$step.log; then
            echo "  OK   並びの変わらないフォルダの追加・削除では、キャッシュを使い続ける（再利用=$IREUSED 新規解析=$IPARSED）"
        else
            echo "  NG   フォルダを足した・外しただけなのにキャッシュを使っていません（再利用=${IREUSED:-?}）"; fail=1
        fi
        rm -rf $d/fullcache
        integrity_cfg $d/full.properties "$PWD/$d" $folders "$PWD/$d/fullcache"
        integrity_run $d/full.properties $d/full$step.log
        same_all "ソースフォルダを $folders にした差分更新" "$inc_out" "$IOUT" $d/cache $d/fullcache
    done
    # 先に並べた s2 の Dup に解決先が変わっていること（変わらなければ、足したフォルダの扱いを見ていない）
    if diff -q "$first_out/call-hierarchy.csv" "$(ls -d $d/out-c/*/ | sort | sed -n 2p)call-hierarchy.csv" > /dev/null; then
        echo "  NG   s2 を先に足しても出力が変わっていません（検査が素通りします）"; fail=1
    else
        echo "  OK   s2 を先に足すと出力が変わる"
    fi

    echo "== 入れ子のソースフォルダを足す =="
    mkdir -p $d/s1/gen/r
    printf 'package r;\n\npublic class G {\n    void g() {\n        p.Main.main(null);\n    }\n}\n' > $d/s1/gen/r/G.java
    integrity_cfg $d/c.properties "$PWD/$d" s1,s1/gen
    integrity_run $d/c.properties $d/c9.log
    inc_out=$IOUT
    if [ "$IRC" = 0 ] && [ "$IREUSED" = 0 ] && grep -q -F "source folder order" $d/c9.log; then
        echo "  OK   入れ子のフォルダを足したらキャッシュを使い続けない（破棄したことをログに出す）"
    else
        echo "  NG   入れ子のフォルダを足したのに、キャッシュを使い続けたか、破棄したことがログに出ていません（再利用=${IREUSED:-?}）"
        fail=1
    fi
    rm -rf $d/fullcache
    integrity_cfg $d/full.properties "$PWD/$d" s1,s1/gen "$PWD/$d/fullcache"
    integrity_run $d/full.properties $d/full9.log
    same_all "入れ子のソースフォルダを足した実行" "$inc_out" "$IOUT" $d/cache $d/fullcache
}
if section "ソースフォルダを足す・外す"; then
folders_case
fi   # -- ソースフォルダを足す・外す

# ソースフォルダを足したら、JDT がその実行のクラスパス・ソースパスを受け付けなくなった（Linux で名前に \ を含むフォルダ。
# JDT は \ もパスの区切りとして読むので、そのフォルダが見つからない）。全件解析ではどのファイルも解析できない。
# f491e2e はフォルダを足しただけとして旧キャッシュのブロックを使い続け、差分更新だけが前の設定の結果を出した
# （docs/cache-unification-qa.md の Q73）。今は JDT が受け付けないなら旧キャッシュを使わない
env_rejected_case() {
    local d=$IW/envrej inc_out
    case "$(uname -s)" in
        Linux*) ;;
        *) echo "== ソースフォルダを足したら JDT が受け付けない（Linux でだけ見る。名前に \\ を含むフォルダを作れない） =="; return ;;
    esac
    echo "== ソースフォルダを足したら JDT が受け付けない（名前に \\ を含むフォルダ） =="
    rm -rf $d && mkdir -p $d/s1/p "$d/b\\x/q"
    printf 'package p;\n\npublic class A {\n    public static void main(String[] args) {\n        q.C.c();\n    }\n}\n' > $d/s1/p/A.java
    printf 'package q;\n\npublic class C {\n    public static void c() {\n    }\n}\n' > "$d/b\\x/q/C.java"
    integrity_cfg $d/c.properties "$PWD/$d" s1
    integrity_run $d/c.properties $d/c0.log
    [ "$IRC" = 0 ] || { echo "  NG   最初の解析に失敗しました"; tail -5 $d/c0.log; fail=1; return; }
    # 設定ファイルの値の \ はそのまま読む（jche.config.ConfigFile。properties のように \\ と重ねない）
    integrity_cfg $d/c.properties "$PWD/$d" 's1,b\x'
    integrity_cfg $d/full.properties "$PWD/$d" 's1,b\x' "$PWD/$d/fullcache"
    integrity_run $d/c.properties $d/c1.log
    inc_out=$IOUT
    if [ "${IREUSED:-1}" = 0 ] && grep -q -F "does not accept the class path" $d/c1.log; then
        echo "  OK   JDT が受け付けないなら旧キャッシュを使わない（ログに理由を出す）"
    else
        echo "  NG   JDT が受け付けないのに旧キャッシュを使いました（再利用=${IREUSED:-?}）"
        grep -a -E 'cache\]|WARN' $d/c1.log | head -5; fail=1
    fi
    integrity_run $d/full.properties $d/full.log
    if grep -q -F "invalid environment settings" $d/full.log; then
        echo "  OK   全件解析でも JDT が受け付けない（題材が効いている）"
    else
        echo "  NG   全件解析で JDT が受け付けています（題材が効いていない）"; fail=1
    fi
    same_all "JDT が受け付けない設定の差分更新" "$inc_out" "$IOUT" $d/cache $d/fullcache
}
if section "JDT が受け付けない設定・名前に \\ を含むフォルダ"; then
env_rejected_case

# 名前に \ を含むフォルダ（Linux・macOS では \ は名前の中のただの文字）を、入れ子のフォルダ x/y と同じキーにしない。
# f491e2e（形式 v39）までの書き手はパスの \ を / に置き換えてキー（F 行・T 行・ヘッダ行のソースフォルダ）にしていたので、
# x/y を x\y という名前に変えても「ソースフォルダもファイルも変わっていない」と読み、旧キャッシュのブロックを使い続けた
# （JDT は x\y を受け付けないので、全件解析ではどのファイルも解析できない。上の env_rejected_case の確かめ（Q73）も、
# フォルダが変わっていないと読むので走らない）。中断した実行の一時ファイル（.partial）からの引き継ぎも同じで、
# ヘッダ行とソース一覧が同じに見えて、当時のブロックを書き写した（docs/cache-unification-qa.md の Q75）
backslash_folder_case() {
    local d=$IW/bsfold inc_out mode c
    case "$(uname -s)" in
        Linux*) ;;
        *) echo "== 入れ子のフォルダを名前に \\ を含むフォルダに変える（Linux でだけ見る。名前に \\ を含むフォルダを作れない） =="; return ;;
    esac
    for mode in cache partial; do
        echo "== 入れ子のフォルダ x/y を、名前に \\ を含むフォルダ x\\y に変える（$mode） =="
        rm -rf $d && mkdir -p $d/s1/p $d/x/y/q
        printf 'package p;\n\npublic class A {\n    public static void main(String[] args) {\n        q.C.c();\n    }\n}\n' > $d/s1/p/A.java
        printf 'package q;\n\npublic class C {\n    public static void c() {\n    }\n}\n' > $d/x/y/q/C.java
        integrity_cfg $d/c.properties "$PWD/$d" s1,x/y
        integrity_run $d/c.properties $d/c0.log
        [ "$IRC" = 0 ] || { echo "  NG   最初の解析に失敗しました"; tail -5 $d/c0.log; fail=1; return; }
        if [ $mode = partial ]; then
            # 書き終えたキャッシュを、中断した実行が残した一時ファイルにする（次の実行はこれを引き継ぎに使う。
            # 旧キャッシュは無いので、どのファイルも「これから解析する」ファイルになる）
            c=$(ls $d/cache/*/analysis-cache.tsv)
            mv "$c" "$c.tmp"
        fi
        mv $d/x/y "$d/x\\y"
        rmdir $d/x
        # 設定ファイルの値の \ はそのまま読む（jche.config.ConfigFile。properties のように \\ と重ねない）
        integrity_cfg $d/c.properties "$PWD/$d" 's1,x\y'
        integrity_cfg $d/full.properties "$PWD/$d" 's1,x\y' "$PWD/$d/fullcache"
        integrity_run $d/c.properties $d/c1.log
        inc_out=$IOUT
        if [ $mode = cache ]; then
            if [ "${IREUSED:-1}" = 0 ] && grep -q -F "does not accept the class path" $d/c1.log; then
                echo "  OK   フォルダが変わったと読み、JDT が受け付けないので旧キャッシュを使わない"
            else
                echo "  NG   x\\y を x/y と同じフォルダと読んで旧キャッシュを使いました（再利用=${IREUSED:-?}）"
                grep -a -E 'cache\]|WARN' $d/c1.log | head -5; fail=1
            fi
        else
            if ! grep -q -F "Carried over the results" $d/c1.log; then
                echo "  OK   中断した実行の一時ファイルから引き継がない（ヘッダ行のソースフォルダが違う）"
            else
                echo "  NG   x\\y を x/y と同じフォルダと読んで、中断した実行のブロックを引き継ぎました"
                grep -a -E 'cache\]' $d/c1.log | head -5; fail=1
            fi
        fi
        integrity_run $d/full.properties $d/full.log
        if grep -q -F "invalid environment settings" $d/full.log; then
            echo "  OK   全件解析では JDT が受け付けない（題材が効いている）"
        else
            echo "  NG   全件解析で JDT が受け付けています（題材が効いていない）"; fail=1
        fi
        same_all "x/y を x\\y に変えた実行（$mode）" "$inc_out" "$IOUT" $d/cache $d/fullcache
    done
}
backslash_folder_case
fi   # -- JDT が受け付けない設定・名前に \\ を含むフォルダ

# 受け手（キャッシュへ書く側）の中でスタックが溢れたファイルも、そのファイルの失敗として数え、ほかのファイルの
# 解析を続ける。01eb510 は受け手の StackOverflowError を一括パースのファイルごとには捕まえず、そのファイルは
# 受け取ったとも失敗したとも数えられずに消え、1 ファイルずつの解析の経路では例外が外へ抜けた
# （docs/cache-unification-qa.md の Q69。jche.analysis.SinkOverflowCheck）
sink_overflow_case() {
    echo "== 受け手の中でスタックが溢れたファイルも失敗として数える =="
    local d=$IW/sink
    rm -rf $d && mkdir -p $d/src/p $d/deep/p
    printf 'package p;\n\npublic class A {\n    void a() {\n        B.b();\n    }\n}\n' > $d/src/p/A.java
    printf 'package p;\n\npublic class B {\n    static void b() {\n    }\n}\n' > $d/src/p/B.java
    printf 'package p;\n\npublic class C {\n    void c() {\n        B.b();\n    }\n}\n' > $d/src/p/C.java
    {
        printf 'package p;\n\npublic class Deep {\n    String chain() {\n        return new StringBuilder()'
        for ((i = 0; i < 10000; i++)); do printf '.append(%d)' "$i"; done
        printf '.toString();\n    }\n}\n'
    } > $d/deep/p/Deep.java
    integrity_cfg $d/c1.properties "$PWD/$d" src
    integrity_cfg $d/c2.properties "$PWD/$d" deep,src
    local rc
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$TOOLS_CP" jche.analysis.SinkOverflowCheck $d/c1.properties \
        src/p/B.java > $d/c1.log 2>&1
    rc=$?
    grep -a -E '^  (OK|NG)' $d/c1.log
    [ "$rc" = 0 ] || { echo "  NG   一括パースの受け手で溢れたファイルの扱いが期待と違います（test/incremental/$d/c1.log）"; fail=1; }
    # 受け手が文言の無い例外を投げたときも、失敗の理由に例外の名前を添える（JDT の打ち切り AbortCompilation も文言を
    # 持たず、warnings.txt の行が「()」だけになっていた）
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -Dcheck.blank=src/p/C.java -cp "$TOOLS_CP" jche.analysis.SinkOverflowCheck \
        $d/c1.properties src/p/B.java > $d/c3.log 2>&1
    rc=$?
    grep -a -E '^  (OK|NG)' $d/c3.log
    [ "$rc" = 0 ] || { echo "  NG   文言の無い例外で失敗したファイルの理由が期待と違います（test/incremental/$d/c3.log）"; fail=1; }
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$TOOLS_CP" jche.analysis.SinkOverflowCheck $d/c2.properties \
        src/p/B.java deep/p/Deep.java > $d/c2.log 2>&1
    rc=$?
    grep -a -E '^  (OK|NG)' $d/c2.log
    [ "$rc" = 0 ] || { echo "  NG   一括パースが溢れたあとに解析し直す経路の受け手で溢れたファイルの扱いが期待と違います（test/incremental/$d/c2.log）"; fail=1; }
    # 深い式のファイルがバッチの先頭にあると、どのファイルも渡さないうちに溢れる。最初の組（深いファイル）だけで試すと
    # また溢れるので、そのファイルを脇に置き、残りは 1 つのバッチで続ける（半分には分けない）
    if grep -q -F "ran out of stack in a batch" $d/c2.log && ! grep -q -F "two smaller batches" $d/c2.log \
            && grep -q -F "deep/p/Deep.java is set aside" $d/c2.log; then
        echo "  OK   深い式のファイルで一括パースが溢れ、最初のファイルだけで確かめて、そのファイルを脇に置いて解析し直す経路を通った"
    else
        echo "  NG   一括パースが溢れず、溢れたあとの経路を通っていません（題材が効いていない）"; fail=1
    fi
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$TOOLS_CP" jche.analysis.SinkOverflowCheck $d/c1.properties \
        src/p/B.java --alone > $d/c3a.log 2>&1
    rc=$?
    grep -a -E '^  (OK|NG)' $d/c3a.log
    [ "$rc" = 0 ] || { echo "  NG   1 ファイルずつの解析の受け手で溢れたファイルの扱いが期待と違います（test/incremental/$d/c3a.log）"; fail=1; }
    # 型の宣言を深く入れ子にしたファイルは、JDT がどのファイルも渡さないうち（型の束縛を作るところ）に溢れさせる。
    # それをバッチの最後に置く。どのファイルで溢れたかは分からないので、最初のファイルだけで試し（溢れない）、
    # 関係の無いそのファイルを脇に置かずに、バッチを半分ずつに分けて解析し直す。以前は前から 1 つずつ関係の無いファイル（src/p/A.java …）を単独にしてバッチ全体を解析し直し、
    # 案内もそのファイルの名前を挙げていた（docs/cache-unification-qa.md の「後ろのファイルの型を先に解決させない」）
    mkdir -p $d/nest/p
    {
        printf 'package p;\n\npublic class Nest {'
        for ((i = 0; i < 20000; i++)); do printf ' static class N%d {' "$i"; done
        for ((i = 0; i < 20000; i++)); do printf ' }'; done
        printf ' }\n'
    } > $d/nest/p/Nest.java
    integrity_cfg $d/c4.properties "$PWD/$d" src,nest
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$TOOLS_CP" jche.analysis.SinkOverflowCheck $d/c4.properties \
        src/p/B.java nest/p/Nest.java > $d/c4.log 2>&1
    rc=$?
    grep -a -E '^  (OK|NG)' $d/c4.log
    [ "$rc" = 0 ] || { echo "  NG   どのファイルも渡さないうちに溢れたあとの受け手の扱いが期待と違います（test/incremental/$d/c4.log）"; fail=1; }
    if grep -q -F "before any file was finished" $d/c4.log && grep -q -F "two smaller batches" $d/c4.log \
            && ! grep -q -E "before returning src/|src/p/[A-Za-z]+\.java is set aside" $d/c4.log; then
        echo "  OK   どのファイルも渡さないうちに溢れたら、関係の無いファイルを単独にせず、バッチを半分ずつに分けて解析し直した"
    else
        echo "  NG   どのファイルも渡さないうちに溢れたときに、関係の無いファイルを単独にしています（test/incremental/$d/c4.log）"
        grep -a -F "ran out of stack" $d/c4.log | head -3; fail=1
    fi
    # 深い式のファイルがバッチの最後にあると、JDT はほかのファイルを渡したあとで溢れる。渡したファイルの事実はまだ集めて
    # いない（バッチの全ファイルを解決し終えてから集める）ので、それだけで 1 つのバッチとして解析し直し、深いファイルは
    # 脇に置いて最後に 1 つだけで解析する（失敗になる）。どのファイルも 1 回だけ数えられる
    integrity_cfg $d/c5.properties "$PWD/$d" src,deep
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$TOOLS_CP" jche.analysis.SinkOverflowCheck $d/c5.properties \
        src/p/B.java deep/p/Deep.java > $d/c5.log 2>&1
    rc=$?
    grep -a -E '^  (OK|NG)' $d/c5.log
    [ "$rc" = 0 ] || { echo "  NG   溢れる前に受け取ったファイルがあるときの受け手の扱いが期待と違います（test/incremental/$d/c5.log）"; fail=1; }
    if grep -q -F "ran out of stack in a batch before returning deep/p/Deep.java" $d/c5.log \
            && grep -q -F "finished before deep/p/Deep.java are analyzed again as a batch of their own" $d/c5.log \
            && grep -q -F "deep/p/Deep.java is set aside" $d/c5.log; then
        echo "  OK   溢れる前に受け取ったファイルはそれだけで解析し直し、溢れたファイルを脇に置いた"
    else
        echo "  NG   溢れる前に受け取ったファイルがあるときの経路を通っていません（test/incremental/$d/c5.log）"
        grep -a -F "Java parser" $d/c5.log | head -5; fail=1
    fi
}
if section "受け手の中でスタックが溢れたファイル"; then
sink_overflow_case
fi   # -- 受け手の中でスタックが溢れたファイル

# ---- JDT に一緒に渡すファイル（バッチ）の組み方に事実を依らせない ----
# JDT は、同じ createASTs に渡したファイルの型はどれも見つけるが、渡していない型はソースパスから
# 「パッケージのフォルダ／型の名前.java」で探す。この探し方で見つからない型は、宣言したファイルが同じバッチにいる
# ときだけ見つかるので、全件解析（100 件ずつ）と差分更新（変わったファイルだけ）とで事実が食い違っていた。
# 題材は $IW/batch/p にその場で作り、書き換えのあとの差分更新と、キャッシュを消した全件解析を比べる
# （CSV・warnings.txt・キャッシュ。jche.analysis.CallEdgeExtractor#analyzeBatch）
batch_config() {   # $1=設定ファイル  $2=project.root  $3=source.folders  $4=キャッシュのフォルダ  $5=source.level
    local d
    d=$(cd "$(dirname "$1")" && pwd)
    cat > "$1" <<EOF
project.root=$2
source.folders=$3
library.folders=
library.build.tool=none
source.encoding=UTF-8
source.level=$5
exclude.packages=java.**,javax.**
cache.enabled=true
cache.folder=$4
dataflow.enabled=true
output.encoding=UTF-8
output.folder=$d/out-$(basename "$1" .properties)
EOF
}
bfile() {   # $1=ファイル。本文は標準入力
    mkdir -p "$(dirname "$1")" && cat > "$1"
}
deep_file() {   # $1=ファイル  $2=パッケージ（空なら既定のパッケージ）。呼び出しを 1 万段つないだ式（Q62。JDT のスタックが溢れる）
    mkdir -p "$(dirname "$1")"
    {
        [ -n "$2" ] && printf 'package %s;\n' "$2"
        printf 'public class ADeep {\n    String chain() {\n        return new StringBuilder()'
        for ((i = 0; i < 10000; i++)); do printf '.append(%d)' "$i"; done
        printf '.toString();\n    }\n}\n'
    } > "$1"
}
# $1=ラベル  $2=用意する関数  $3=書き換える関数（どちらも題材のフォルダを受け取る）  $4=source.folders  $5=source.level
# $6=差分更新のログに出るはずの文字列（題材が効いていることの確かめ。空なら見ない）
# $7=errors-move なら、キャッシュの比較で F 行のエラー数を伏せる（normalized_noerr。Q129 の (b)）
batch_case() {
    echo "== $1 =="
    local d=$IW/batch
    rm -rf $d && mkdir -p $d/p
    "$2" $d/p
    batch_config $d/c.properties "$PWD/$d/p" "${4:-src}" "$PWD/$d/cache" "${5:-17}"
    batch_config $d/full.properties "$PWD/$d/p" "${4:-src}" "$PWD/$d/fullcache" "${5:-17}"
    integrity_run $d/c.properties $d/c0.log
    [ "$IRC" = 0 ] || { echo "  NG   最初の解析に失敗しました"; tail -5 $d/c0.log; fail=1; return; }
    "$3" $d/p
    integrity_run $d/c.properties $d/c1.log
    [ "$IRC" = 0 ] || { echo "  NG   差分更新に失敗しました"; tail -5 $d/c1.log; fail=1; return; }
    local inc_out=$IOUT
    if [ -n "${6:-}" ]; then
        if grep -q -F "$6" $d/c1.log $d/c0.log; then
            echo "  OK   $1 題材が効いている（ログに「$6」）"
        else
            echo "  NG   $1 題材が効いていません（ログに「$6」が無い）"; fail=1
        fi
    fi
    integrity_run $d/full.properties $d/full.log
    [ "$IRC" = 0 ] || { echo "  NG   全件解析に失敗しました"; tail -5 $d/full.log; fail=1; return; }
    same_all "$1" "$inc_out" "$IOUT" $d/cache $d/fullcache "${7:-}"
}

# 依存 jar に無いクラス（q.Missing）を、ソースパスから読んだ型（B・other.O）のシグネチャが参照している。JDT は A の
# 解析の途中で B のシグネチャを読み、見つからないクラスで解析をまるごと打ち切る（例外を出さずに、A と後ろの
# ファイルを返さない）。B が同じバッチにいれば打ち切らない。以前は何も言わずに残りを 1 ファイルずつ読み直し、A は
# 型の解決の無い事実になり、同じバッチの C は D.java の record Helper を見失っていた。今は止まったファイルを脇に置いて
# 残りを 1 つのバッチで続け、脇に置いたファイルは同じフォルダのファイルと import しているファイルを添えて解析し直す。
# 見つからないクラスは B と O で別にする（同じクラスだと、JDT がそれを知らせるのがバッチで最初に出会ったファイル
# だけになり、ここで見たいこととは別の理由で食い違う）
bc_setup_abort() {
    mkdir -p $1/jsrc/q $1/jcls $1/lib
    printf 'package q;\npublic interface Missing { int X = 1; }\n' > $1/jsrc/q/Missing.java
    printf 'package q;\npublic class Api { public Missing[] probs() { return null; } }\n' > $1/jsrc/q/Api.java
    printf 'package q;\npublic interface Missing2 { int X = 1; }\n' > $1/jsrc/q/Missing2.java
    printf 'package q;\npublic class Api2 { public Missing2[] probs() { return null; } }\n' > $1/jsrc/q/Api2.java
    "$JAVAC_BIN" -d $1/jcls $1/jsrc/q/*.java && rm $1/jcls/q/Missing.class $1/jcls/q/Missing2.class \
        && ( cd $1/jcls && "$JAR_BIN" cf ../lib/q.jar q ) || { echo "  NG   jar を作れませんでした"; fail=1; }
    rm -rf $1/jsrc $1/jcls
    printf 'package app;\npublic class A { Object o = new B() { }; }\n' | bfile $1/src/app/A.java
    printf 'package app;\nimport q.Missing;\npublic class B { public B() { } static void w(q.Api a, Missing m) { } }\n' \
        | bfile $1/src/app/B.java
    printf 'package app;\npublic class C { public void c() { new Helper().go(); } }\n' | bfile $1/src/app/C.java
    printf 'package app;\npublic class D { }\nrecord Helper() { public void go() { } }\n' | bfile $1/src/app/D.java
    printf 'package app;\nimport other.O;\npublic class E { Object o = new O() { }; public void e() { new C().c(); } }\n' \
        | bfile $1/src/app/E.java
    printf 'package other;\nimport q.Missing2;\npublic class O { public O() { } public static void w(q.Api2 a, Missing2 m) { } }\n' \
        | bfile $1/src/other/O.java
}
bc_edit_abort() {
    local f
    for f in A C D E; do printf '\n// changed\n' >> $1/src/app/$f.java; done
}
if section "バッチの組み方（打ち切り・スタックの溢れ・名前の違うファイルで宣言した型）"; then
batch_case "依存 jar に無いクラスで JDT が打ち切る（例外なし）" bc_setup_abort bc_edit_abort src 17 \
    "stopped in a batch without an error" errors-move

# JDT が例外で止まったとき（深い式でスタックが溢れる。Q62）に残りのファイルを読む経路が、バッチと同じ読み方であること。
# 以前は残りを 1 ファイルずつ Files.readString で読み直していて、source.encoding で読めないバイトがあるとファイルごと
# 失敗し、UTF-8 の BOM を構文エラーにし、既定のパッケージのファイルの名前を I 行に入れていた（バッチは JDT が読み、
# 読めないバイトは置き換え、BOM は捨て、ファイル名は拾わない）。深い式のファイルを足した差分更新は、残りのファイルを
# 再利用するので、全件解析とだけ違っていた
bc_setup_reader() {
    mkdir -p $1/src/p
    printf 'package p;\n// comment: @@\npublic class Bad { public void b() { new User().done(); } }\n' > $1/src/p/Bad.java
    python3 -c "import sys; p=sys.argv[1]; b=open(p,'rb').read().replace(b'@@', b'\xff\xfe'); open(p,'wb').write(b)" \
        $1/src/p/Bad.java
    printf '\xef\xbb\xbfpackage p;\npublic class Bom { public void b() { new User().done(); } }\n' > $1/src/p/Bom.java
    printf 'package p;\npublic class User { void u() { new Bad().b(); new Bom().b(); } void done() { } }\n' \
        | bfile $1/src/p/User.java
    printf 'public class Right { public void r() { } }\n' | bfile $1/src/Wrong.java
    printf 'public class UsesRight { void u() { new Right().r(); } }\n' | bfile $1/src/UsesRight.java
}
bc_edit_reader() { deep_file $1/src/ADeep.java ""; }
batch_case "スタックが溢れたあとの残りのファイルの読み方（読めないバイト・BOM・既定のパッケージ）" \
    bc_setup_reader bc_edit_reader src 17 "ran out of stack in a batch"

# 同じクラスが 2 つのソースフォルダにある組（SameUnitFiles。Q61）は、JDT が途中で止まったあとも一緒に解析する。
# 以前は残りを 1 ファイルずつ解析して組を分け、2 つ目の Dup の「型が重複している」エラーが消えていた
bc_setup_pair() {
    printf 'package p;\npublic class Dup { public void a() { } }\n' | bfile $1/src1/p/Dup.java
    printf 'package p;\npublic class Dup { public void b() { } }\n' | bfile $1/src2/p/Dup.java
    printf 'package q;\npublic class User { void u() { new p.Dup().a(); new p.Dup().b(); } }\n' | bfile $1/src2/q/User.java
}
bc_edit_pair() { deep_file $1/src1/a/ADeep.java a; }
batch_case "スタックが溢れたあとも、同じ名前のファイルの組を分けない" bc_setup_pair bc_edit_pair src1,src2 17 \
    "ran out of stack in a batch"

# 名前の違うファイルで宣言したトップレベルの型（Result.java の record Ok・Patterns.java の record の後ろの class Sink・
# Bases.java の record の後ろの class Base）。JDT はこの型をパッケージのファイルを Java 8 の文法で読み直して探すので、
# record・sealed の宣言とそれより後ろの型を見落とし、宣言したファイルが同じバッチにいるときだけ見つかった。
# q.QUser は見つからないと f.toString() をエラーなしで Object.toString に結び付け、Base.toString の呼び出しが
# 黙って消えた。今はそのようなファイルをどのバッチにも添える
bc_setup_secondary() {
    printf 'package p;\npublic sealed interface Result permits Ok, Err { }\nrecord Ok(String value) implements Result { String shout() { return value.toUpperCase(); } }\nrecord Err(String message) implements Result { }\n' \
        | bfile $1/src/p/Result.java
    printf 'package p;\npublic class Patterns { }\nrecord Point(int x, int y) { }\nclass Sink { static void readX() { } }\n' \
        | bfile $1/src/p/Patterns.java
    printf 'package p;\npublic class Bases { }\nrecord R() { }\nclass Base { @Override public String toString() { return "b"; } public void b() { } }\n' \
        | bfile $1/src/p/Bases.java
    printf 'package p;\npublic class Foo extends Base { }\n' | bfile $1/src/p/Foo.java
    printf 'package p;\npublic class User { String make() { return new Ok("x").shout(); } void go() { Sink.readX(); } }\n' \
        | bfile $1/src/p/User.java
    printf 'package q;\npublic class QUser { void go(p.Foo f) { f.toString(); f.b(); } }\n' | bfile $1/src/q/QUser.java
}
bc_edit_secondary() {
    printf '\n// changed\n' >> $1/src/p/User.java
    printf '\n// changed\n' >> $1/src/q/QUser.java
}
batch_case "名前の違うファイルで宣言した record と、その後ろの型" bc_setup_secondary bc_edit_secondary src 17 \
    "declare a top-level type whose name differs from the file name"

# 同じことが、全件解析のバッチ（100 件ずつ）の切れ目でも起きる。宣言したファイル（AaPatterns.java）と使うファイル
# （ZUser.java）のあいだに 100 のファイルを置くと、全件解析では別々のバッチになり、Sink.readX を解決できなかった。
# 両方を書き換えた差分更新は同じバッチで解析するので解決していた
bc_setup_secondary_far() {
    printf 'package a;\npublic class AaPatterns { }\nrecord Point(int x, int y) { }\nclass Sink { static void readX() { } }\n' \
        | bfile $1/src/a/AaPatterns.java
    local i
    for ((i = 100; i < 200; i++)); do
        printf 'package a;\npublic class F%d { }\n' $i | bfile $1/src/a/F$i.java
    done
    printf 'package a;\npublic class ZUser { void go() { Sink.readX(); } }\n' | bfile $1/src/a/ZUser.java
}
bc_edit_secondary_far() {
    printf '\n// changed\n' >> $1/src/a/AaPatterns.java
    printf '\n// changed\n' >> $1/src/a/ZUser.java
}
batch_case "名前の違うファイルで宣言した型（全件解析のバッチの切れ目）" bc_setup_secondary_far bc_edit_secondary_far src 17
fi   # -- バッチの組み方（打ち切り・スタックの溢れ・名前の違うファイルで宣言した型）

if section "バッチの組み方（jar が参照する入れ子の型・モジュールの import・打ち切りの原因と件数）"; then
# jar のクラスがソースの入れ子の型（app.Outer.Inner）を参照している。JDT はクラスファイルの名前（app/Outer$Inner）で
# 型を探し、ソースパスからは見つけられない（app.Outer を読んでいれば、その入れ子の型として見つかる）。以前は Outer.java が
# 同じバッチにいるときだけ見つかり、U の呼び出しが BINDING_FAILED になり、ビルドの通るソースがコンパイルエラーと
# 報告された。今は $ のまま残った名前を見て、宣言するファイルを添えて解析し直す
bc_setup_member() {
    mkdir -p $1/jsrc/app $1/jsrc/lib $1/jcls $1/lib
    printf 'package app;\npublic class Outer { public static class Inner { public void hi() { } } }\n' > $1/jsrc/app/Outer.java
    printf 'package lib;\npublic class L { public app.Outer.Inner make() { return null; } }\n' > $1/jsrc/lib/L.java
    printf 'package lib;\npublic class L2 extends app.Outer.Inner { }\n' > $1/jsrc/lib/L2.java
    "$JAVAC_BIN" -d $1/jcls $1/jsrc/app/Outer.java $1/jsrc/lib/*.java && rm -r $1/jcls/app \
        && ( cd $1/jcls && "$JAR_BIN" cf ../lib/l.jar lib ) || { echo "  NG   jar を作れませんでした"; fail=1; }
    rm -rf $1/jsrc $1/jcls
    printf 'package app;\npublic class Outer { public static class Inner { public void hi() { } } }\n' | bfile $1/src/app/Outer.java
    printf 'package u;\npublic class U { void u() { new lib.L().make().hi(); new lib.L2().hi(); } }\n' | bfile $1/src/u/U.java
}
bc_edit_member_user() { printf '\n// changed\n' >> $1/src/u/U.java; }
bc_edit_member_decl() {
    printf 'package app;\npublic class Outer { public static class Inner { public void hi() { } public void ho() { } } }\n' \
        > $1/src/app/Outer.java
}
batch_case "jar のクラスが参照するソースの入れ子の型（使う側を書き換える）" bc_setup_member bc_edit_member_user
batch_case "jar のクラスが参照するソースの入れ子の型（宣言する側を書き換える）" bc_setup_member bc_edit_member_decl

# ソースのモジュールの import（JEP 511）。JDT はソースの module-info.java を、それが同じバッチにいるときだけ知っているので、
# import module app; がエラーになるかどうかがバッチの組み方で決まった。module-info.java を書き換えても、import する
# ファイルは解析し直されなかった。今は module-info.java をほかのファイルと同じバッチに入れない
bc_setup_module() {
    printf 'module app { }\n' | bfile $1/src/module-info.java
    printf 'package app;\npublic class V { public void run() { } }\n' | bfile $1/src/app/V.java
    printf 'package app;\nimport module app;\npublic class W { public void go(V v) { v.run(); } }\n' | bfile $1/src/app/W.java
}
bc_edit_module_user() { printf '\n// changed\n' >> $1/src/app/W.java; }
bc_edit_module_rename() { printf 'module app2 { }\n' > $1/src/module-info.java; }
batch_case "ソースのモジュールの import（使う側を書き換える）" bc_setup_module bc_edit_module_user src 25
batch_case "ソースのモジュールの import（モジュールの名前を変える）" bc_setup_module bc_edit_module_rename src 25

# jar のクラスが参照するソースの入れ子の型を、あとから足す（レビューでの追加）。はじめ app/Outer.java に Inner が無いので、
# U の事実には見つからなかった名前が app.Outer$Inner のまま残る（Outer.java を添えても同じ）。Outer.java に Inner を足したら
# U を解析し直さないと、全件解析では解決できる呼び出しが BINDING_FAILED のまま残る。I 行の名前の「$」の前の部分
# （app.Outer）も変わった型として当てる（CacheUpdater の underChangedType・hasSegment）
bc_setup_member_later() {
    bc_setup_member $1
    printf 'package app;\npublic class Outer { }\n' > $1/src/app/Outer.java
}
bc_edit_member_later() {
    printf 'package app;\npublic class Outer { public static class Inner { public void hi() { } } }\n' > $1/src/app/Outer.java
}
batch_case "jar のクラスが参照するソースの入れ子の型（入れ子の型を後から足す）" bc_setup_member_later bc_edit_member_later

# 打ち切りの原因の型を完全修飾名で書いた（other.O・other.B。同じフォルダにも import にも無い）（レビューでの追加）。
# JDT が止まったファイルに名前を書いた型のファイルは、import に無くても添えて解析し直すので、全件解析と同じになる
bc_setup_abort_fqn() {
    bc_setup_abort $1
    printf 'package app;\npublic class E { Object o = new other.O() { }; void e() { other.O.w(null, null); } }\n' \
        > $1/src/app/E.java
}
bc_edit_abort_fqn() { printf '\n// changed\n' >> $1/src/app/E.java; }
batch_case "依存 jar に無いクラスで JDT が打ち切る（原因の型を完全修飾名で書いた）" bc_setup_abort_fqn bc_edit_abort_fqn src 17 \
    "stopped in a batch without an error" errors-move

# 同じ原因で多くのファイルが止まるとき（レビューでの追加）。30 のファイルがどれも、依存 jar に無いクラスを参照する other.B の
# static メソッドを呼ぶ。30 のファイルだけを書き換えた差分更新では B が同じバッチにいないので、添えなければファイルごとに
# JDT が止まり、残りを 30 回解析し直していた（1000 ファイルの題材で全件解析が 4 倍遅くなった）。止まったファイルに関わる
# ファイル（B）はバッチの残りにも添えるので、止まるのは 1 回だけで、結果は全件解析と同じ
bc_setup_abort_many() {
    bc_setup_abort $1
    rm -f $1/src/app/*.java
    local i
    for ((i = 10; i < 40; i++)); do
        printf 'package app;\nimport other.O;\npublic class F%d { void f() { O.w(null, null); } }\n' $i | bfile $1/src/app/F$i.java
    done
}
bc_edit_abort_many() {
    local f
    for f in $1/src/app/F*.java; do printf '\n// changed\n' >> $f; done
}
batch_case "依存 jar に無いクラスで多くのファイルが止まる" bc_setup_abort_many bc_edit_abort_many src 17 \
    "stopped in a batch without an error" errors-move
stops=$(grep -c -F "stopped in a batch without an error" $IW/batch/c1.log)
if [ "$stops" = 1 ]; then
    echo "  OK   止まったのは 1 回だけ（止まったファイルに関わるファイルをバッチの残りにも添える）"
else
    echo "  NG   JDT が $stops 回止まりました（1 回のはず。止まったファイルに関わるファイルをバッチの残りに添えていない）"; fail=1
fi

# jar のクラスが参照するソースの入れ子の型の解析し直しが、同じ名前のファイルの組を分けない（Issue #181 の 1）。
# src1/p/X.java と src2/p/X.java は組（src1 が勝つ）。src2 の X の副次の型 Y が jar の lib.L.make()（戻り値 app.Outer.Inner）を
# 呼ぶので、Y のファイルは Outer.java を添えて解析し直す。以前はそのファイルだけを解析し直し、組のもう片方（src1/p/X.java）は
# 添えるファイルとして後ろに付いたので、src2 の X が勝ち、CSV・warnings.txt・キャッシュが全件解析と違った
bc_setup_member_pair() {
    bc_setup_member $1
    rm -f $1/src/u/U.java
    printf 'package p;\npublic class X { public void a() { } }\n' | bfile $1/src1/p/X.java
    printf 'package p;\npublic class X { public void b() { } }\nclass Y { void y() { new lib.L().make().hi(); } }\n' \
        | bfile $1/src2/p/X.java
    printf 'package q;\npublic class User { void u() { new p.X().a(); new p.X().b(); } }\n' | bfile $1/src/q/User.java
}
bc_edit_member_pair() { printf '\n// changed\n' >> $1/src2/p/X.java; }
batch_case "jar のクラスが参照するソースの入れ子の型の解析し直しでも、同じ名前のファイルの組を分けない" \
    bc_setup_member_pair bc_edit_member_pair src1,src2,src
fi   # -- バッチの組み方（jar が参照する入れ子の型・モジュールの import・打ち切りの原因と件数）

if section "バッチの組み方（溢れの責めの所在・名前でたどれない経路）"; then
# どのファイルも返さないうちに溢れたバッチ（Issue #181 の 2）。zz/Z.java は入れ子のメンバークラスを 2 万持ち、JDT が型を組む
# ところで溢れる。app/A.java は、同じバッチに app/B.java が無いと依存 jar に無いクラスで JDT が打ち切る形（Q112）。A だけを
# 書き換えた差分更新は、以前は A を関わるファイル無しで 1 つだけで試して打ち切らせ、Z のスタックの溢れを理由に A を失敗にし、
# A.a -> C.c が出力から消えた。今は 1 つだけで試すときも解析するときも A に関わるファイル（B）を添え、例外なしに止まったなら
# バッチの例外（Z のもの）を理由にしない
bc_setup_overflow_blame() {
    bc_setup_abort $1
    rm -f $1/src/app/*.java $1/src/other/*.java
    printf 'package app;\npublic class A { Object o = new B() { }; void a() { new C().c(); } }\n' | bfile $1/src/app/A.java
    printf 'package app;\nimport q.Missing;\npublic class B { public B() { } static void w(q.Api a, Missing m) { } }\n' \
        | bfile $1/src/app/B.java
    printf 'package app;\npublic class C { public void c() { } }\n' | bfile $1/src/app/C.java
    mkdir -p $1/src/zz
    {
        printf 'package zz;\npublic class Z {'
        for ((i = 0; i < 20000; i++)); do printf ' static class N%d {' "$i"; done
        for ((i = 0; i < 20000; i++)); do printf ' }'; done
        printf ' }\n'
    } > $1/src/zz/Z.java
}
bc_edit_overflow_blame() { printf '\n// changed\n' >> $1/src/app/A.java; }
batch_case "どのファイルも返さないうちに溢れたバッチで、別のファイルのスタックの溢れを理由に失敗にしない" \
    bc_setup_overflow_blame bc_edit_overflow_blame src 17 "ran out of stack in a batch" errors-move
if grep -q "^at app.A.a(A.java:2),C.c," "$IOUT/call-hierarchy.csv" 2>/dev/null \
        && ! grep -q -F "Analysis failed (skipped): src/app/A.java" "$IOUT/warnings.txt" 2>/dev/null; then
    echo "  OK   A は解析され、A.a -> C.c が出力に出る（全件解析）"
else
    echo "  NG   A が失敗になったか、A.a -> C.c が出力に無い（全件解析）"; fail=1
fi

# 添えるファイル（名前の違うファイルで宣言した型のファイル）は、バッチのファイルから名前でたどって届くものだけを添える
# （Issue #172。docs/cache-unification-qa.md の Q142）。名前でたどれない経路（jar の lib.M.make() の戻り値がソースの app.T で、
# T のメソッドの戻り値が Other.java の record S）で届くものは、事実に現れた型（app.T）から届く先を広げて添え直す。
# U だけを書き換えた差分更新でも S.go() を解決し、全件解析と同じになること
bc_setup_context_via_jar() {
    mkdir -p $1/jsrc/app $1/jsrc/lib $1/jcls $1/lib
    printf 'package app;\npublic class T { }\n' > $1/jsrc/app/T.java
    printf 'package lib;\npublic class M { public app.T make() { return null; } }\n' > $1/jsrc/lib/M.java
    "$JAVAC_BIN" -d $1/jcls $1/jsrc/app/T.java $1/jsrc/lib/M.java && rm -r $1/jcls/app \
        && ( cd $1/jcls && "$JAR_BIN" cf ../lib/m.jar lib ) || { echo "  NG   jar を作れませんでした"; fail=1; }
    rm -rf $1/jsrc $1/jcls
    printf 'package app;\npublic class T { public S s() { return null; } }\n' | bfile $1/src/app/T.java
    printf 'package app;\npublic class Other { }\nrecord S() { public void go() { } }\n' | bfile $1/src/app/Other.java
    printf 'package app;\npublic class U { void u() { new lib.M().make().s().go(); } }\n' | bfile $1/src/app/U.java
}
bc_edit_context_via_jar() { printf '\n// changed\n' >> $1/src/app/U.java; }
batch_case "名前でたどれない経路（jar のシグネチャ）で届く、名前の違うファイルで宣言した型" \
    bc_setup_context_via_jar bc_edit_context_via_jar
if grep -q -F "U.u(U.java:2),S.go" "$IOUT/call-hierarchy.csv" 2>/dev/null; then
    echo "  OK   U.u -> S.go を解決した（全件解析）"
else
    echo "  NG   U.u -> S.go を解決していません（題材が効いていない）"; fail=1
fi
fi   # -- バッチの組み方（溢れの責めの所在・名前でたどれない経路）

# 打ち切りの原因の型（third.B）を、止まったファイル（E）が書いた名前の型（other.Q）のシグネチャを通してしか使っていない
# ときは、関わるファイル（同じフォルダ・名前を書いた型のファイル）を添えても JDT が打ち切る。そのファイルは型の解決の
# 無い事実として黙って書かず、失敗として数えて、warnings.txt に理由とともに載せる（全件解析で E と B が同じバッチに
# いれば打ち切らないので、ここは全件解析と違いうる。受け入れた限界）
abort_limit_case() {
    echo "== JDT の打ち切りの原因の型を、名前を書いた型のシグネチャを通してしか使っていない（受け入れた限界） =="
    local d=$IW/batch
    rm -rf $d && mkdir -p $d/p
    bc_setup_abort $d/p
    printf 'package app;\npublic class E { void e() { other.Q.b().w(null, null); } }\n' > $d/p/src/app/E.java
    printf 'package other;\npublic class Q { public static third.B b() { return null; } }\n' | bfile $d/p/src/other/Q.java
    printf 'package third;\nimport q.Missing;\npublic class B { public static void w(q.Api a, Missing m) { } }\n' \
        | bfile $d/p/src/third/B.java
    batch_config $d/c.properties "$PWD/$d/p" src "$PWD/$d/cache" 17
    integrity_run $d/c.properties $d/c0.log
    [ "$IRC" = 0 ] || { echo "  NG   最初の解析に失敗しました"; tail -5 $d/c0.log; fail=1; return; }
    printf '\n// changed\n' >> $d/p/src/app/E.java
    integrity_run $d/c.properties $d/c1.log
    [ "$IRC" = 0 ] || { echo "  NG   差分更新に失敗しました"; tail -5 $d/c1.log; fail=1; return; }
    if grep -q -F "src/app/E.java" "$IOUT/warnings.txt" 2>/dev/null \
            && grep -q -F "the Java parser stopped analyzing this file" "$IOUT/warnings.txt"; then
        echo "  OK   打ち切ったファイルを失敗として warnings.txt に理由とともに載せる"
    else
        echo "  NG   打ち切ったファイルが warnings.txt に失敗として載っていません"; fail=1
    fi
    # 失敗したファイルには印のブロック（内容ハッシュが空の F 行と空の I 行）だけを書く（次の実行で解析し直す）。
    # 内容ハッシュのある F 行は、型の解決の無い事実を解析できたものとして書いたことになる
    if awk -F'\t' '$1 == "F" && $2 == "src/app/E.java" && $5 != ""' "$(ls $d/cache/*/analysis-cache.tsv)" | grep -q .; then
        echo "  NG   打ち切ったファイルのブロックを書きました（型の解決の無い事実）"; fail=1
    else
        echo "  OK   打ち切ったファイルには失敗の印のブロックだけを書く（次の実行で解析し直す）"
    fi
}
if section "打ち切りのあとの印のブロック"; then
abort_limit_case
fi   # -- 打ち切りのあとの印のブロック

# --- 依存 jar をクラスごとに比べる（依存 jar の型索引。jche.analysis.LibraryDiff の「クラスごとに比べる」） ---
# 依存 jar が変わったとき、前回の実行が残した型索引（library-index.tsv）と今回のクラスの一覧を比べ、中身の変わった型を
# 名前にするファイルと、クラスの名前が増えた・減ったパッケージに触れるファイルだけを解析し直す。どのケースも
# 全件解析と同じになること（case_of）に加えて、解析し直した件数を見る（狭まっていること・狭めすぎていないこと）。
# jar: org.lib.a.A・org.lib.a.A2・org.lib.b.B・org.lib.c.Base・org.lib.c.Sub（Base の子）・org.lib.d.Outer（と Inner）
# ソース: それぞれを 1 つずつ使う cj.UseA・UseA2・UseB・UseSub・UseInner と、Sub を継ぐ cj.Mine・それを使う cj.UseMine
setup_class_jar() {
    rm -rf jarsrc
    printf 'package org.lib.a;\npublic class A {\n    public static void foo(Object o) { }\n}\n' | jsrc cj/org/lib/a/A.java
    printf 'package org.lib.a;\npublic class A2 {\n    public static void bar() { }\n}\n' | jsrc cj/org/lib/a/A2.java
    printf 'package org.lib.b;\npublic class B {\n    public static void baz(Object o) { }\n}\n' | jsrc cj/org/lib/b/B.java
    printf 'package org.lib.c;\npublic class Base {\n    public void m(Object o) { }\n}\n' | jsrc cj/org/lib/c/Base.java
    printf 'package org.lib.c;\npublic class Sub extends Base {\n}\n' | jsrc cj/org/lib/c/Sub.java
    printf 'package org.lib.d;\npublic class Outer {\n    public static void n(Object o) { }\n    public static class Inner extends Outer {\n    }\n}\n' \
        | jsrc cj/org/lib/d/Outer.java
    lib_jar cj
    printf 'package cj;\npublic class UseA { void go() { org.lib.a.A.foo("x"); } }\n' | jfile cj/UseA.java
    printf 'package cj;\npublic class UseA2 { void go() { org.lib.a.A2.bar(); } }\n' | jfile cj/UseA2.java
    printf 'package cj;\npublic class UseB { void go() { org.lib.b.B.baz("x"); } }\n' | jfile cj/UseB.java
    printf 'package cj;\npublic class UseSub { void go() { new org.lib.c.Sub().m("x"); } }\n' | jfile cj/UseSub.java
    printf 'package cj;\npublic class UseInner { void go() { org.lib.d.Outer.Inner.n("x"); } }\n' | jfile cj/UseInner.java
    printf 'package cj;\npublic class Mine extends org.lib.c.Sub { }\n' | jfile cj/Mine.java
    printf 'package cj;\npublic class UseMine { void go(Mine m) { m.m("x"); } }\n' | jfile cj/UseMine.java
}
class_jar_parsed() {   # $1=期待する新規解析の件数  $2=説明
    if [ "$INC_PARSED" = "$1" ]; then
        echo "  OK   $2（新規解析=$INC_PARSED）"
    else
        echo "  NG   $2 のはずが、新規解析=$INC_PARSED です（期待は $1）"; grep -a -F "[cache]" inc.log | head -3; fail=1
    fi
}
class_jar_index() {   # 型索引がキャッシュの隣に残っていること
    if ls .cache/*/library-index.tsv > /dev/null 2>&1; then
        echo "  OK   $1 依存 jar の型索引（library-index.tsv）が残っている"
    else
        echo "  NG   $1 依存 jar の型索引（library-index.tsv）がありません"; fail=1
    fi
}

if section "依存 jar をクラスごとに比べる（型索引）"; then
# case_of の 3 つ目の引数はどれも yes（jar を作り直すと L 行の指紋が変わるので、ブロックの事実が変わらないケースでも
# キャッシュは書き換え前と違う。ブロックが変わらないことは、解析し直した件数と全件解析との一致で見る）
# jar のクラス 1 つにオーバーロードを足す。同じ jar のほかのクラス（同じパッケージの A2 も）を使うファイルは解析し直さない
edit_cj_overload() {
    printf 'package org.lib.a;\npublic class A {\n    public static void foo(Object o) { }\n    public static void foo(String s) { }\n}\n' \
        | jsrc cj/org/lib/a/A.java
    lib_jar cj
}
case_of "jar のクラス 1 つにオーバーロードを足す" edit_cj_overload yes setup_class_jar
class_jar_parsed 1 "解析し直したのは、変わったクラス A を使う UseA だけ"
class_jar_index "jar のクラス 1 つにオーバーロードを足す"

# メソッドの本体だけを変える。クラスファイルの大きさと CRC は変わるが、形の指紋（本体を除いた中身のハッシュ。
# jche.analysis.ClassShape）は変わらないので、そのクラスを使うファイルも解析し直さない
edit_cj_body() {
    printf 'package org.lib.b;\npublic class B {\n    public static void baz(Object o) { System.out.println(o); }\n}\n' \
        | jsrc cj/org/lib/b/B.java
    lib_jar cj
}
case_of "jar のクラス 1 つの本体だけを変える" edit_cj_body yes setup_class_jar
class_jar_parsed 0 "形の変わったクラスが無いので、どのファイルも解析し直さない"

# 本体にラムダを足す。コンパイラが private なメソッド（lambda$baz$0）を足すので形が変わったことになる（多めに当てる側）
edit_cj_lambda() {
    printf 'package org.lib.b;\npublic class B {\n    public static void baz(Object o) { Runnable r = () -> { }; r.run(); }\n}\n' \
        | jsrc cj/org/lib/b/B.java
    lib_jar cj
}
case_of "jar のクラス 1 つの本体にラムダを足す" edit_cj_lambda yes setup_class_jar
class_jar_parsed 1 "合成メソッドが増えて形が変わった B を使う UseB だけを解析し直した"

# 定数の値だけを変える（宣言の並びも記述子も同じ。値は使う側に焼き込まれるので、解析し直さないと古い値が残る）
setup_class_jar_const() {
    setup_class_jar
    printf 'package org.lib.b;\npublic class B {\n    public static final String MODE = "ALPHA";\n    public static void baz(Object o) { }\n}\n' \
        | jsrc cj/org/lib/b/B.java
    lib_jar cj
    printf 'package cj;\npublic class UseB { static final String M = org.lib.b.B.MODE; void go() { org.lib.b.B.baz(M); } }\n' | jfile cj/UseB.java
}
edit_cj_const() {
    printf 'package org.lib.b;\npublic class B {\n    public static final String MODE = "OMEGA";\n    public static void baz(Object o) { }\n}\n' \
        | jsrc cj/org/lib/b/B.java
    lib_jar cj
}
case_of "jar の定数の値だけを変える" edit_cj_const yes setup_class_jar_const
class_jar_parsed 1 "定数の値が変わった B を使う UseB だけを解析し直した"

# throws だけを変える（記述子は同じ。Exceptions 属性が変わる）
edit_cj_throws() {
    printf 'package org.lib.b;\npublic class B {\n    public static void baz(Object o) throws java.io.IOException { }\n}\n' \
        | jsrc cj/org/lib/b/B.java
    lib_jar cj
}
case_of "jar のメソッドの throws だけを変える" edit_cj_throws yes setup_class_jar
class_jar_parsed 1 "throws が変わった B を使う UseB だけを解析し直した"

# 変わっていない jar の索引は、前回の型索引から写す（クラスを読み直さない）。写した索引でも次の実行で比べられること。
# 何も変えずに 1 回（どの jar も写す）、jar を 1 つだけ変えてもう 1 回（変わっていない co.jar は写す）
setup_class_jar_two() {
    setup_class_jar
    printf 'package org.other;\npublic class O {\n    public static void o() { }\n}\n' | jsrc co/org/other/O.java
    lib_jar co
    printf 'package cj;\npublic class UseO { void go() { org.other.O.o(); } }\n' | jfile cj/UseO.java
}
edit_cj_copied() {
    run mid.tsv || return
    class_jar_shapes "何も変えない実行のあと" 8
    edit_cj_body
    run mid.tsv || return
    class_jar_shapes "本体だけを変えた実行のあと" 8
    rm -f mid.tsv
    edit_cj_overload
}
class_jar_shapes() {   # $1=ラベル  $2=形の指紋の付いた E 行の件数
    local n
    n=$(awk -F'\t' '$1 == "E" && $4 != ""' .cache/*/library-index.tsv | wc -l | tr -d ' ')
    if [ "$n" = "$2" ]; then
        echo "  OK   $1 型索引のどのクラスにも形の指紋がある（$n 件）"
    else
        echo "  NG   $1 型索引の形の指紋の付いた行が $n 件です（期待は $2）"; fail=1
    fi
}
case_of "前回の型索引から写した索引で比べる" edit_cj_copied yes setup_class_jar_two
class_jar_parsed 1 "写した索引と比べて、解析し直したのは変わったクラス A を使う UseA だけ"
class_jar_shapes "前回の型索引から写した索引で比べる" 8

# jar の中の親（Base）にオーバーロードを足す。子（Sub）のクラスファイルは変わらないが、Sub を名前にするファイルの
# I 行には親の Base も載っているので当たる。Sub を継ぐソースの型（Mine）は解析し直すと変わった型になり、UseMine に連鎖する
edit_cj_parent() {
    printf 'package org.lib.c;\npublic class Base {\n    public void m(Object o) { }\n    public void m(String s) { }\n}\n' \
        | jsrc cj/org/lib/c/Base.java
    lib_jar cj
}
case_of "jar の親のクラスにオーバーロードを足す（子のクラスは変わらない）" edit_cj_parent yes setup_class_jar
class_jar_parsed 3 "解析し直したのは、親が変わった Sub を使う UseSub・Mine と、Mine を使う UseMine"

# 外側の型（Outer）だけにオーバーロードを足す。入れ子の型（Outer.Inner）を名前にするファイルにも当たる
edit_cj_outer() {
    printf 'package org.lib.d;\npublic class Outer {\n    public static void n(Object o) { }\n    public static void n(String s) { }\n    public static class Inner extends Outer {\n    }\n}\n' \
        | jsrc cj/org/lib/d/Outer.java
    lib_jar cj
}
case_of "jar の外側の型にオーバーロードを足す（入れ子の型を使うファイル）" edit_cj_outer yes setup_class_jar
class_jar_parsed 1 "解析し直したのは、Outer.Inner を使う UseInner だけ"

# jar にクラスを足す。名前が増えたパッケージ（org.lib.a）は、今までどおりパッケージの単位で当てる
edit_cj_add() {
    printf 'package org.lib.a;\npublic class A3 {\n}\n' | jsrc cj/org/lib/a/A3.java
    lib_jar cj
}
case_of "jar にクラスを足す（パッケージの単位で当てる）" edit_cj_add yes setup_class_jar
class_jar_parsed 2 "解析し直したのは、クラスが増えたパッケージ org.lib.a を使う UseA・UseA2"

# jar からクラスを消す。使っていたファイルは型解決に失敗するようになる
edit_cj_remove() {
    rm jarsrc/cj/org/lib/a/A2.java
    lib_jar cj
}
case_of "jar からクラスを消す（パッケージの単位で当てる）" edit_cj_remove yes setup_class_jar
class_jar_parsed 2 "解析し直したのは、クラスが減ったパッケージ org.lib.a を使う UseA・UseA2"

# jar のファイル名が変わる版上げ（削除と追加になる）。前回・今回のクラスの表どうしを比べるので、同じように狭まる
edit_cj_rename() {
    printf 'package org.lib.a;\npublic class A {\n    public static void foo(Object o) { }\n    public static void foo(String s) { }\n}\n' \
        | jsrc cj/org/lib/a/A.java
    lib_jar cj
    mv work/lib/cj.jar work/lib/cj-1.1.jar
}
case_of "jar のファイル名が変わる版上げ" edit_cj_rename yes setup_class_jar
class_jar_parsed 1 "jar の名前が変わっても、解析し直したのは変わったクラス A を使う UseA だけ"

# 中身の同じ jar を別の名前に変えただけ（クラスは 1 つも変わっていない）
edit_cj_rename_only() {
    mv work/lib/cj.jar work/lib/cj-renamed.jar
}
case_of "jar のファイル名だけを変える" edit_cj_rename_only yes setup_class_jar
class_jar_parsed 0 "クラスが 1 つも変わっていないので、どのファイルも解析し直さない"

# 型索引が無い（前の版のキャッシュ・消された）ときは、今までどおり jar のパッケージすべてを当てる
edit_cj_no_index() {
    rm -f .cache/*/library-index.tsv
    edit_cj_overload
}
case_of "型索引が無いときはパッケージの単位に戻る" edit_cj_no_index yes setup_class_jar
class_jar_parsed 7 "型索引が無いので、jar を使うファイルをすべて解析し直した"
class_jar_index "型索引が無かった実行のあとにも"

# 型索引が壊れている（途中で切れている）ときも同じ
edit_cj_broken_index() {
    local index
    index=$(ls .cache/*/library-index.tsv)
    head -c $(( $(wc -c < "$index") / 2 )) "$index" > "$index.cut" && mv "$index.cut" "$index"
    edit_cj_overload
}
case_of "型索引が途中で切れているときはパッケージの単位に戻る" edit_cj_broken_index yes setup_class_jar
class_jar_parsed 7 "型索引が読めないので、jar を使うファイルをすべて解析し直した"

# 型索引が別の中身の jar のもの（旧キャッシュの L 行の指紋と合わない）なら使わない。
# 索引だけを書き換え後の jar のものにすり替える（前回と今回が同じに見えて、何も解析し直さないと取りこぼす）
edit_cj_foreign_index() {
    local index
    index=$(ls .cache/*/library-index.tsv)
    edit_cj_overload
    # 今回の jar の一覧（大きさと CRC）から索引の E 行の値を作り直すのは手間なので、いちど別のキャッシュで解析して作らせる
    rm -rf foreign && mkdir -p foreign/p/src/x foreign/p/lib
    cp work/lib/cj.jar foreign/p/lib/cj.jar
    printf 'package x;\npublic class X { }\n' > foreign/p/src/x/X.java
    sed -e "s#^project.root=.*#project.root=./p#" -e "s#^entry.packages=.*#entry.packages=x.X#" jche.properties > foreign/jche.properties
    "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "$CP" jche.CallHierarchyExporter foreign/jche.properties > foreign/out.log 2>&1 \
        || { echo "  NG   すり替える索引を作れませんでした"; tail -3 foreign/out.log; fail=1; }
    cp foreign/.cache/*/library-index.tsv "$index"
    rm -rf foreign
}
case_of "型索引が旧キャッシュの jar と合わないときは使わない" edit_cj_foreign_index yes setup_class_jar
class_jar_parsed 7 "指紋の合わない索引は使わず、jar を使うファイルをすべて解析し直した"

# 同じパッケージが 2 つの jar にあるとき（どちらのクラスが使われるかは並びで決まる）は、パッケージの単位で当てる。
# 先に並ぶ jar（ca）に同じ名前のクラス org.lib.a.A を足すと、A の解決先が変わる
edit_cj_shadow() {
    printf 'package org.lib.a;\npublic class A {\n    public static void foo(String s) { }\n}\n' | jsrc ca/org/lib/a/A.java
    lib_jar ca
}
case_of "同じ名前のクラスを持つ jar を足す（2 つの jar にあるパッケージ）" edit_cj_shadow yes setup_class_jar
class_jar_parsed 2 "解析し直したのは、2 つの jar にあるパッケージ org.lib.a を使う UseA・UseA2"

# 無名クラスの本体だけが変わる（B$1）。形は変わらないので解析し直さない
setup_class_jar_anon() {
    setup_class_jar
    printf 'package org.lib.b;\npublic class B {\n    public static void baz(Object o) { new Object() { public String toString() { return "a"; } }.toString(); }\n}\n' \
        | jsrc cj/org/lib/b/B.java
    lib_jar cj
}
edit_cj_anon() {
    printf 'package org.lib.b;\npublic class B {\n    public static void baz(Object o) { new Object() { public String toString() { return "b"; } }.toString(); }\n}\n' \
        | jsrc cj/org/lib/b/B.java
    lib_jar cj
}
case_of "jar の無名クラスだけが変わる" edit_cj_anon yes setup_class_jar_anon
class_jar_parsed 0 "無名クラスの形も変わっていないので、どのファイルも解析し直さない"

# 無名クラスの形が変わる（メソッドが増える）。ほかのファイルからは名前にできないので、囲む型を変わった型として当てる
edit_cj_anon_shape() {
    printf 'package org.lib.b;\npublic class B {\n    public static void baz(Object o) { new Object() { public String toString() { return "a"; } public int hashCode() { return 1; } }.toString(); }\n}\n' \
        | jsrc cj/org/lib/b/B.java
    lib_jar cj
}
case_of "jar の無名クラスの形が変わる" edit_cj_anon_shape yes setup_class_jar_anon
class_jar_parsed 1 "解析し直したのは、無名クラスを囲む B を使う UseB だけ"

# --- 変わった jar に触れていたファイルからの連鎖（BlockWriter#libraryDriven）---
# jar の変化で解析し直したファイルの型は、変わった jar の型を継承しているときだけ変わった型にする。
# cj.Holder は A を本体の中でだけ使い、cj.UseHolder は Holder だけを使う。cj.Field は A を宣言（フィールドの型）に使い、
# cj.UseField は Field のフィールド越しに A のメソッドを呼ぶ（UseField の I 行には式の型として A も載る）
setup_class_jar_users() {
    setup_class_jar
    printf 'package cj;\npublic class Holder { public void run() { org.lib.a.A.foo("x"); } }\n' | jfile cj/Holder.java
    printf 'package cj;\npublic class UseHolder { void go(Holder h) { h.run(); } }\n' | jfile cj/UseHolder.java
    printf 'package cj;\npublic class Field { public org.lib.a.A a; }\n' | jfile cj/Field.java
    printf 'package cj;\npublic class UseField { void go(Field f) { f.a.foo("x"); } }\n' | jfile cj/UseField.java
    printf 'package cj;\npublic class UseFieldOnly { Field f; }\n' | jfile cj/UseFieldOnly.java
}
case_of "jar の型を本体でだけ使うファイルからは連鎖しない" edit_cj_overload yes setup_class_jar_users
class_jar_parsed 4 "解析し直したのは A を使う UseA・Holder・Field・UseField だけ（Holder・Field だけを使うファイルは再利用）"

# 無名クラスだけが変わった jar の型を継承している。囲む型（Anon）は継承していないので、Anon だけを使う UseAnon は再利用する
setup_class_jar_anon_user() {
    setup_class_jar
    printf 'package cj;\npublic class Anon { public Object make() { return new org.lib.c.Base() { }; } }\n' | jfile cj/Anon.java
    printf 'package cj;\npublic class UseAnon { void go(Anon a) { a.make(); } }\n' | jfile cj/UseAnon.java
}
case_of "無名クラスだけが変わった jar の型を継承する" edit_cj_parent yes setup_class_jar_anon_user
class_jar_parsed 4 "解析し直したのは UseSub・Mine・UseMine と、無名クラスが Base を継ぐ Anon だけ"

# ソースの型を 2 段はさんで jar の型を継承する（Mine2 extends Mine extends jar の Sub extends Base）。
# Mine が変わった型になると、部分型の Mine2 も変わった型になり、Mine2 だけを使う UseMine2 に届く
setup_class_jar_deep() {
    setup_class_jar
    printf 'package cj;\npublic class Mine2 extends Mine { public void m(Object o) { } }\n' | jfile cj/Mine2.java
    printf 'package cj;\npublic class UseMine2 { void go(Mine2 m) { m.m("x"); } }\n' | jfile cj/UseMine2.java
}
case_of "ソースの型をはさんで jar の親を継承する型を使うファイル" edit_cj_parent yes setup_class_jar_deep
class_jar_parsed 5 "解析し直したのは UseSub・Mine・UseMine・Mine2・UseMine2"

# jar の型を親に持つ型のファイルで、その jar からクラスを消す（型解決に失敗するようになる）。必ず連鎖させる
edit_cj_remove_base() {
    rm jarsrc/cj/org/lib/c/Base.java jarsrc/cj/org/lib/c/Sub.java
    lib_jar cj
}
case_of "継承していた jar の型が無くなる" edit_cj_remove_base yes setup_class_jar
class_jar_parsed 3 "解析し直したのは、Sub を使う UseSub・Mine と、Mine を使う UseMine"
fi   # -- 依存 jar をクラスごとに比べる（型索引）

# --- 型解決の状態の記録（F 行の解決状態と X 行。jche.cache.FileAnalysis#resolutionFailed・jche.cache.ResolutionFailure） ---
# 書き手は、型解決に失敗したか（エラーがある・バインディングが無いか回復したものだった箇所がある・U 行に BINDING_FAILED が
# ある）を F 行の解決状態（OK / FAILED / NAMED）に書き、失敗した箇所を X 行（種別・名前・最初の行・箇所数・説明）に書く。
# 差分更新は FAILED のブロックを何かが変わった実行で解析し直す（名前は照合しない）。NAMED（どの失敗も足りない型の
# 名前で説明できた）のブロックは I 行の名前で当てる（下の「名前で特定できた失敗」の節）。
state_of() {   # $1=キャッシュの複製  $2=F 行のパス。解決状態（F 行の 8 列目）を出す
    awk -F'\t' -v p="$2" '$1 == "F" && $2 == p { print $8 }' "$1"
}
failures_of() {   # $1=キャッシュの複製  $2=F 行のパス。そのブロックの X 行を「種別:名前:最初の行:箇所数」で出す
    awk -F'\t' -v p="$2" '$1 == "F" { on = ($2 == p) } on && $1 == "X" { print $2 ":" $3 ":" $4 ":" $5 }' "$1"
}
expect_state() {   # $1=キャッシュの複製  $2=F 行のパス  $3=期待する解決状態  $4=説明
    local got
    got=$(state_of "$1" "$2")
    if [ "$got" = "$3" ]; then
        echo "  OK   $4（解決状態=$got）"
    else
        echo "  NG   $4 のはずが、解決状態=$got です（期待は $3）"; fail=1
    fi
}
expect_failure() {   # $1=キャッシュの複製  $2=F 行のパス  $3=期待する X 行（種別:名前:最初の行:箇所数）
    if failures_of "$1" "$2" | grep -q -x -F "$3"; then
        echo "  OK   $2 の X 行に $3 がある"
    else
        echo "  NG   $2 の X 行に $3 がありません: $(failures_of "$1" "$2" | paste -sd' ')"; fail=1
    fi
}
expect_no_failures() {   # $1=キャッシュの複製  $2=F 行のパス  $3=説明
    if [ -z "$(failures_of "$1" "$2")" ]; then
        echo "  OK   $3"
    else
        echo "  NG   $3 のはずが、X 行があります: $(failures_of "$1" "$2" | paste -sd' ')"; fail=1
    fi
}

if section "型解決の状態の記録（F 行の解決状態と X 行）"; then
# 無い型を import して使うファイル。失敗した箇所が種別ごとに X 行に載る。あとから型のソースを足すと、失敗していた
# ファイルを解析し直して OK に変わり、X 行が消える（X 行も全件解析と同じ）
setup_state_missing() {
    jfile st/Uses.java <<'JAVA'
package st;
import st.gone.Missing;
public class Uses {
    Missing held;
    void go() {
        Missing m = new Missing();
        m.run();
        Missing.start();
        int n = Gone.COUNT;
    }
    void again(Missing other) {
        other.run();
    }
}
JAVA
    printf 'package st;\npublic class Clean { void ok() { new Clean().ok(); } }\n' | jfile st/Clean.java
}
edit_state_missing() {
    printf 'package st.gone;\npublic class Missing {\n    public void run() { }\n    public static void start() { }\n}\n' \
        | jfile st/gone/Missing.java
    printf 'package st;\npublic class Gone { static final int COUNT = 1; }\n' | jfile st/Gone.java
}
case_of "無い型を使うファイル（あとから型を足す）" edit_state_missing yes setup_state_missing
expect_state base.tsv src/st/Uses.java NAMED "無い型を import して使うファイルは、名前で特定できた失敗"
expect_state base.tsv src/st/Clean.java OK "エラーの無いファイルは成功"
expect_failure base.tsv src/st/Uses.java "IMPORT:st.gone.Missing:2:1"
expect_failure base.tsv src/st/Uses.java "TYPE:Missing:4:4"
expect_failure base.tsv src/st/Uses.java "CALL:run:7:2"
expect_failure base.tsv src/st/Uses.java "NAME:Missing:8:1"
expect_failure base.tsv src/st/Uses.java "NAME:Gone.COUNT:9:1"
expect_no_failures base.tsv src/st/Clean.java "エラーの無いファイルには X 行が無い"
expect_state inc.tsv src/st/Uses.java OK "型を足したあとの差分更新で成功に変わる"
expect_no_failures inc.tsv src/st/Uses.java "型を足したあとは X 行が消える"

# 関係の無いファイルを書き換えたとき。失敗がどれも足りない型の名前（失敗した単一型 import と、先頭が解決できない
# 修飾された名前）で説明できるファイルは NAMED で、解析し直さない（下の「名前で特定できた失敗」の節）
edit_state_unrelated() {
    printf 'package st;\npublic class Clean { void ok() { new Clean().ok(); new Clean().ok(); } }\n' | jfile st/Clean.java
}
case_of "失敗しているファイルと関係の無い書き換え" edit_state_unrelated yes setup_state_missing
expect_state inc.tsv src/st/Uses.java NAMED "関係の無い書き換えのあとも、名前で特定できた失敗のまま"
expect_failure inc.tsv src/st/Uses.java "TYPE:Missing:4:4"
if [ "$INC_PARSED" = 1 ]; then
    echo "  OK   解析し直したのは、書き換えた Clean の 1 件（新規解析=$INC_PARSED）"
else
    echo "  NG   解析し直した件数が違います（新規解析=$INC_PARSED。期待は 1）"; fail=1
fi

# 説明できない失敗（オンデマンド import 頼みの無い型）のあるファイルは FAILED で、関係の無い書き換えでも解析し直す
# （名前は照合しない）。X 行は全件解析と同じまま
setup_state_unknown() {
    setup_state_missing
    printf 'package st;\nimport st.gone.Missing;\nimport st.wild.*;\npublic class Wide {\n    Missing held;\n    Wild other;\n}\n' \
        | jfile st/Wide.java
}
case_of "説明できない失敗のあるファイルと関係の無い書き換え" edit_state_unrelated yes setup_state_unknown
expect_state inc.tsv src/st/Wide.java FAILED "関係の無い書き換えのあとも失敗のまま"
expect_failure inc.tsv src/st/Wide.java "TYPE:Wild:6:1"
if [ "$INC_PARSED" = 2 ]; then
    echo "  OK   解析し直したのは、書き換えた Clean と失敗している Wide の 2 件（新規解析=$INC_PARSED）"
else
    echo "  NG   解析し直した件数が違います（新規解析=$INC_PARSED。期待は 2）"; fail=1
fi

# 無い型の名前を自分では書いていないファイル。ほかのファイルの宣言の戻り値の型が無いとき、その値のフィールドを読む側は
# 型の名前を書いていないが、フィールドのバインディングが無いので失敗にする（X 行は式の中の名前 NAME）
setup_state_silent() {
    printf 'package sl;\npublic class Maker {\n    public static sl.gone.Thing make() { return null; }\n}\n' | jfile sl/Maker.java
    printf 'package sl;\npublic class Reader {\n    Object read() { return Maker.make().value; }\n}\n' | jfile sl/Reader.java
}
edit_state_silent() {
    printf 'package sl.gone;\npublic class Thing {\n    public Object value;\n}\n' | jfile sl/gone/Thing.java
}
case_of "無い型の名前を書いていないファイル（無い型の値のフィールドを読む）" edit_state_silent yes setup_state_silent
expect_state base.tsv src/sl/Maker.java NAMED "無い型を完全修飾名で戻り値に書いたファイルは、名前で特定できた失敗"
expect_state base.tsv src/sl/Reader.java FAILED "無い型の値のフィールドを読むファイルは失敗（足りない型を自分では名指していない）"
expect_failure base.tsv src/sl/Reader.java "NAME:value:3:1"
expect_state inc.tsv src/sl/Reader.java OK "型を足したあとの差分更新で成功に変わる"
fi   # -- 型解決の状態の記録（F 行の解決状態と X 行）

# --- 名前で特定できた失敗（F 行の解決状態 NAMED。jche.analysis.FailureExplainer・docs/unresolved-names-qa.md） ---
# 失敗がどれも「失敗した単一型 import」か「完全修飾名」で説明できるファイルは、何かが変わった実行で必ず解析し直す代わりに、
# I 行の名前で当てる。足りない型ができたとき・同じ単純名の型が自分のパッケージやオンデマンド import のパッケージや親型に
# できたとき・ほかのファイルの宣言の型が解決できるようになったときに、解析し直して全件解析と同じになることを見る。
# 足りない型のパッケージ（gone.lib・far.pkg）は題材のパッケージ nm の下に置かない（下に置くと、パッケージができたときに
# 型とパッケージの衝突の決まりで nm のファイルをすべて解析し直すので、名前で当たったのかが件数から分からない）。
named_parsed() {   # $1=期待する新規解析の件数  $2=説明
    if [ "$INC_PARSED" = "$1" ]; then
        echo "  OK   $2（新規解析=$INC_PARSED）"
    else
        echo "  NG   $2 のはずが、新規解析=$INC_PARSED です（期待は $1）"; grep -a -F "[cache]" inc.log | head -3; fail=1
    fi
}
expect_explained() {   # $1=キャッシュの複製  $2=F 行のパス  $3=期待する X 行（種別:名前:説明）
    if awk -F'\t' -v p="$2" '$1 == "F" { on = ($2 == p) } on && $1 == "X" { print $2 ":" $3 ":" $6 }' "$1" | grep -q -x -F "$3"; then
        echo "  OK   $2 の X 行に $3 がある"
    else
        echo "  NG   $2 の X 行に $3 がありません"; fail=1
    fi
}
# 題材: 無い型を単一型 import と完全修飾名で使う Uses と、関係の無い Clean
setup_named() {
    jfile nm/Uses.java <<'JAVA'
package nm;
import java.util.ArrayList;
import java.util.List;
import gone.lib.Lib;
import gone.lib.Outer.Inner;
public class Uses {
    Lib held;
    Inner inner;
    List<Lib> all = new ArrayList<>();
    void go(Lib p) {
        held.run();
        Lib.start();
        new Lib().run();
        p.field.touch();
        p.next().next().run();
        all.forEach(x -> x.run());
        all.get(0).run();
        p.each(y -> y.run());
        int n = Lib.COUNT;
        far.pkg.Other.go();
        far.pkg.Other other = null;
    }
}
JAVA
    printf 'package nm;\npublic class Clean { void ok() { new Clean().ok(); } }\n' | jfile nm/Clean.java
}
named_lib() {   # 足りない型 gone.lib.Lib のソース。本文は Uses が使うメンバーをすべて持つ
    jfile gone/lib/Lib.java <<'JAVA'
package gone.lib;
public class Lib {
    public static final int COUNT = 1;
    public Lib field;
    public void run() { }
    public void touch() { }
    public Lib next() { return this; }
    public static void start() { }
    public void each(java.util.function.Consumer<Lib> c) { c.accept(this); }
}
JAVA
}

if section "名前で特定できた失敗（F 行の解決状態 NAMED）"; then
edit_named_unrelated() {
    printf 'package nm;\npublic class Clean { void ok() { new Clean().ok(); new Clean().ok(); } }\n' | jfile nm/Clean.java
}
case_of "名前で特定できた失敗と関係の無い書き換え" edit_named_unrelated yes setup_named
expect_state base.tsv src/nm/Uses.java NAMED "単一型 import と完全修飾名だけで失敗を説明できるファイル"
expect_explained base.tsv src/nm/Uses.java "IMPORT:gone.lib.Lib:NAMED"
expect_explained base.tsv src/nm/Uses.java "TYPE:Lib:NAMED"
expect_explained base.tsv src/nm/Uses.java "NAME:far.pkg.Other:NAMED"
expect_explained base.tsv src/nm/Uses.java "NAME:y:NAMED"
named_parsed 1 "解析し直したのは書き換えた Clean だけ"
expect_state inc.tsv src/nm/Uses.java NAMED "関係の無い書き換えのあとも NAMED のまま"

# import していた足りない型をソースに足す。import に書いた名前（I 行）に当たる
case_of "import していた足りない型を足す" named_lib yes setup_named
named_parsed 2 "解析し直したのは、足した Lib と、それを import していた Uses"

# 入れ子の型の import（import gone.lib.Outer.Inner）の外側の型ごと足す。名前の頭の部分で当たる
edit_named_nested() {
    printf 'package gone.lib;\npublic class Outer {\n    public static class Inner { }\n}\n' | jfile gone/lib/Outer.java
}
case_of "import していた足りない入れ子の型を足す" edit_named_nested yes setup_named
named_parsed 2 "解析し直したのは、足した Outer と、その入れ子の型を import していた Uses"

# 式の中に完全修飾名で書いた足りない型を足す。書いてあった名前を I 行に足してあるので当たる
setup_named_fqn() {
    printf 'package nm;\npublic class Far {\n    void go() { far.pkg.Other.go(); }\n}\n' | jfile nm/Far.java
    printf 'package nm;\npublic class Clean { void ok() { new Clean().ok(); } }\n' | jfile nm/Clean.java
}
edit_named_fqn() {
    printf 'package far.pkg;\npublic class Other {\n    public static void go() { }\n}\n' | jfile far/pkg/Other.java
}
case_of "式の中に完全修飾名で書いた足りない型を足す" edit_named_fqn yes setup_named_fqn
expect_state base.tsv src/nm/Far.java NAMED "式の中の完全修飾名だけが失敗しているファイル"
named_parsed 2 "解析し直したのは、足した Other と、それを完全修飾名で書いていた Far"
expect_state inc.tsv src/nm/Far.java OK "型を足したあとは成功に変わる"

# import が失敗していると、JDT は同じパッケージの同じ単純名の型に解決する。同じパッケージに型を足したら解析し直す
edit_named_same_package() {
    printf 'package nm;\npublic class Lib {\n    public void run() { }\n}\n' | jfile nm/Lib.java
}
case_of "import が失敗している単純名と同じ名前の型を、同じパッケージに足す" edit_named_same_package yes setup_named

# オンデマンド import のパッケージに同じ単純名の型を足す
setup_named_on_demand() {
    printf 'package nm.pool;\npublic class Present { }\n' | jfile nm/pool/Present.java
    printf 'package nm;\nimport gone.lib.Lib;\nimport nm.pool.*;\npublic class Wide {\n    Present here;\n    void go(Lib p) { p.run(); }\n}\n' \
        | jfile nm/Wide.java
}
edit_named_on_demand() {
    printf 'package nm.pool;\npublic class Lib {\n    public void run() { }\n}\n' | jfile nm/pool/Lib.java
}
case_of "import が失敗している単純名と同じ名前の型を、オンデマンド import のパッケージに足す" \
    edit_named_on_demand yes setup_named_on_demand
expect_state base.tsv src/nm/Wide.java NAMED "解決できるオンデマンド import があっても、失敗が単一型 import だけなら NAMED"

# 親型に同じ単純名のメンバーの型を足す（継承したメンバーの型は単一型 import を隠す。JLS 6.4.1）。親型は I 行にある
setup_named_inherited() {
    printf 'package nm;\npublic class Base { }\n' | jfile nm/Base.java
    printf 'package nm;\nimport gone.lib.Lib;\npublic class Child extends Base {\n    void go(Lib p) { p.run(); }\n}\n' | jfile nm/Child.java
}
edit_named_inherited() {
    printf 'package nm;\npublic class Base {\n    public static class Lib {\n        public void run() { }\n    }\n}\n' | jfile nm/Base.java
}
case_of "import が失敗している単純名と同じ名前のメンバーの型を、親型に足す" edit_named_inherited yes setup_named_inherited
expect_state base.tsv src/nm/Child.java NAMED "親型がすべて解決できているファイル"
expect_state inc.tsv src/nm/Child.java NAMED "import は失敗のまま（使う箇所は親型のメンバーの型に解決する）"

# 足りない型のパッケージだけができる（型は無いまま）。JDT のエラーの引数（org.missing から org.missing.Lib へ）が変わる
edit_named_package_only() {
    printf 'package gone.lib;\npublic class Unrelated { }\n' | jfile gone/lib/Unrelated.java
}
case_of "足りない型のパッケージだけができる" edit_named_package_only yes setup_named
expect_state inc.tsv src/nm/Uses.java NAMED "型は無いままなので NAMED のまま"

# ほかのファイルの宣言から来た、同じ単純名の別の無い型。Holder の Lib は one.lib.Lib、User の Lib は two.lib.Lib で、
# JDT はどちらも同じ回復した型（鍵 LLib;）にする。one.lib.Lib を足すと Holder の宣言が変わり、User まで連鎖する
setup_named_collision() {
    printf 'package nm;\nimport one.lib.Lib;\npublic class Holder {\n    public Lib made;\n}\n' | jfile nm/Holder.java
    printf 'package nm;\nimport two.lib.Lib;\npublic class User {\n    void go(Holder h, Lib mine) { h.made.run(); mine.run(); }\n}\n' \
        | jfile nm/User.java
}
edit_named_collision() {
    printf 'package one.lib;\npublic class Lib {\n    public void run() { }\n}\n' | jfile one/lib/Lib.java
}
case_of "ほかのファイルの宣言の、同じ単純名の別の無い型を足す" edit_named_collision yes setup_named_collision

# 親型が無いファイルは、失敗した箇所がどれも説明できても FAILED（親型のメンバーが import を隠しうる）
setup_named_missing_parent() {
    printf 'package nm;\nimport gone.lib.Lib;\nimport gone.lib.Parent;\npublic class Heir extends Parent {\n    void go(Lib p) { p.run(); }\n}\n' \
        | jfile nm/Heir.java
    printf 'package nm;\npublic class Clean { void ok() { new Clean().ok(); } }\n' | jfile nm/Clean.java
}
case_of "親型が無いファイルと関係の無い書き換え" edit_named_unrelated yes setup_named_missing_parent
expect_state base.tsv src/nm/Heir.java FAILED "親型が無いファイルは FAILED"
named_parsed 2 "解析し直したのは、書き換えた Clean と失敗している Heir"

# ある型に無いメソッドの呼び出しが混ざるファイルは FAILED（足りないのが何かを名前から言えない）
setup_named_mixed() {
    printf 'package nm;\nimport gone.lib.Lib;\npublic class Mixed {\n    void go(Lib p, String s) { p.run(); s.nothing(); }\n}\n' | jfile nm/Mixed.java
    printf 'package nm;\npublic class Clean { void ok() { new Clean().ok(); } }\n' | jfile nm/Clean.java
}
case_of "説明できない失敗が混ざるファイルと関係の無い書き換え" edit_named_unrelated yes setup_named_mixed
expect_state base.tsv src/nm/Mixed.java FAILED "ある型に無いメソッドの呼び出しがあるファイルは FAILED"
expect_explained base.tsv src/nm/Mixed.java "CALL:nothing:UNKNOWN"
expect_explained base.tsv src/nm/Mixed.java "CALL:run:NAMED"
named_parsed 2 "解析し直したのは、書き換えた Clean と失敗している Mixed"
fi   # -- 名前で特定できた失敗（F 行の解決状態 NAMED）

if section "名前で特定できた失敗と依存 jar"; then
# 足りない型を jar で足す。関係の無いパッケージのクラスだけを足した jar では解析し直さない
setup_named_jar() {
    setup_named
    rm -rf jarsrc
    printf 'package org.other;\npublic class Thing { }\n' | jsrc nj/org/other/Thing.java
    lib_jar nj
}
edit_named_jar_unrelated() {
    printf 'package org.other;\npublic class More { }\n' | jsrc nj/org/other/More.java
    lib_jar nj
}
case_of "関係の無いパッケージのクラスを jar に足す" edit_named_jar_unrelated yes setup_named_jar
named_parsed 0 "名前で特定できた失敗のファイルは解析し直さない"
expect_state inc.tsv src/nm/Uses.java NAMED "NAMED のまま"

edit_named_jar_lib() {
    mkdir -p jarsrc/nj/gone/lib
    cat > jarsrc/nj/gone/lib/Lib.java <<'JAVA'
package gone.lib;
public class Lib {
    public static final int COUNT = 1;
    public Lib field;
    public void run() { }
    public void touch() { }
    public Lib next() { return this; }
    public static void start() { }
    public void each(java.util.function.Consumer<Lib> c) { c.accept(this); }
}
JAVA
    lib_jar nj
}
case_of "import していた足りない型を jar に足す" edit_named_jar_lib yes setup_named_jar
named_parsed 1 "解析し直したのは、その型を import していた Uses"

# jar が 1 つも無い状態から、足りない型の入った jar を置く
setup_named_no_jar() {
    setup_named
    rm -rf jarsrc
}
case_of "jar が無い状態から、足りない型の入った jar を置く" edit_named_jar_lib yes setup_named_no_jar
named_parsed 1 "解析し直したのは、その型を import していた Uses"

# jar のクラスの親が無い（mid.Mid の親 top.Top の jar を置かない）。JDT は「親型が無い」エラーを、一緒に解析したファイルの
# 最初の 1 つにしか出さないので、エラーには頼らず、宣言する型の親型を自分で辿って FAILED にする
setup_named_broken_parent() {
    rm -rf jarsrc
    printf 'package top;\npublic class Top {\n    public static class Lib { }\n}\n' | jsrc nt/top/Top.java
    lib_jar nt
    printf 'package mid;\npublic class Mid extends top.Top { }\n' | jsrc nm2/mid/Mid.java
    lib_jar nm2 work/lib/nt.jar
    rm work/lib/nt.jar
    printf 'package nm;\nimport gone.lib.Lib;\npublic class First extends mid.Mid {\n    void go(Lib p) { p.run(); }\n}\n' | jfile nm/First.java
    printf 'package nm;\nimport gone.lib.Lib;\npublic class Second extends mid.Mid {\n    void go(Lib p) { p.run(); }\n}\n' | jfile nm/Second.java
    printf 'package nm;\npublic class Clean { void ok() { new Clean().ok(); } }\n' | jfile nm/Clean.java
}
edit_named_broken_unrelated() {
    printf 'package nm;\npublic class Clean { void ok() { new Clean().ok(); new Clean().ok(); } }\n' | jfile nm/Clean.java
}
case_of "親型の親が jar に無いファイルと関係の無い書き換え" edit_named_broken_unrelated yes setup_named_broken_parent
expect_state base.tsv src/nm/First.java FAILED "親型を辿りきれないファイルは FAILED"
expect_state base.tsv src/nm/Second.java FAILED "エラーの付かなかった 2 つ目のファイルも FAILED"
named_parsed 3 "解析し直したのは、書き換えた Clean と失敗している 2 件"
fi   # -- 名前で特定できた失敗と依存 jar

close_section
if [ -n "$SELECTED" ]; then
    echo "-- 節 $SECTION_NO 個のうち $SECTIONS_RUN 個を動かした（選んだ節:$SELECTED）"
else
    echo "-- 節 $SECTION_NO 個のうち $SECTIONS_RUN 個を動かした（シャード $SHARD_K/$SHARD_N）"
fi
if [ ${#FAILED_SECTIONS[@]} -gt 0 ]; then
    echo "-- 失敗した節（作業ファイルは test/incremental/runs/$RUN_NAME）:"
    failed_numbers=
    for s in "${FAILED_SECTIONS[@]}"; do
        echo "     節 $s"
        failed_numbers="$failed_numbers${failed_numbers:+,}${s%%:*}"
    done
    echo "   回し直す: bash test/incremental/run.sh --section $failed_numbers"
fi
if [ $fail = 0 ]; then echo "PASS"; else echo "FAIL"; exit 1; fi
