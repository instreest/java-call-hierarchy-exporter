#!/usr/bin/env bash
# 部品を単体で見る検査。本体を起動せず、題材のプロジェクトも解析しない。
#
#   bash test/unit/run.sh
#   JCHE_CP="build/classes:依存jar..." bash test/unit/run.sh   # コンパイル済みの classpath を使う
#   bash test/unit/run.sh StaleTypes                           # 名前に当たる検査だけ
#
# 見るもの（検査プログラムは対象と同じパッケージに置く。package-private の入口に触るため）:
#   jche/graph/MethodSelectionCheck.java    実装を探す順（親クラスの連鎖 → 最も特定的な親インターフェース）
#   jche/graph/TypeRulesCheck.java          ライブラリ呼び出し規則の算出の行（キーを * で受ける行）の読み方と印の変換
#   jche/analysis/StaleTypesCheck.java      差分更新で解析し直すブロックの判定
#   jche/analysis/BatchRecoveryCheck.java   一括パースの立て直し（JDT が止まったバッチをどう組み直すか。偽の解析で見る）
#   jche/analysis/BlockRowsCheck.java       キャッシュのブロックの書く形（BlockRows）と読む形（FileRow・forEachBlock）
#   jche/config/MavenPomCheck.java          pom.xml の読み取り（親の継承・BOM・${...}）と依存 jar の収集
#
# どれも、誤ると出力から呼び出しが静かに消える部分で、これまでは題材を解析して CSV を比べる検査
# （test/regression・test/incremental。数分かかる）でしか守られていなかった。ここでは決まり 1 つにつき 1 つの形を
# 手で組んで答えを当てるので、数秒で回り、落ちたときに「どの決まりを破ったか」が名前で出る。
# 題材を通した検査の代わりではない（事実を作る側・I 行に何を載せるかは見ない）。足しているのは早さと名指し。
#
# ツール本体（src/）と検査プログラムを javac でコンパイルし、jbang が用意した JDK 25 で動かす
# （test/pattern/run.sh と同じ経路）。
set -uo pipefail
cd "$(dirname "$0")"
# 文言の言語を固定する（既定は英語。固定しないと実行環境のロケールでログの文言が変わる）
export JCHE_LANG=en
ROOT=$(cd ../.. && pwd)
ONLY=${1:-}

if [ -n "${JCHE_CP:-}" ]; then
    CP="$JCHE_CP"
    JAVA_BIN=java
    JAVAC_BIN=javac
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
        || { echo "  NG   ツール本体のコンパイルに失敗しました"; echo "FAIL"; exit 1; }
    CP="build:$CP"
    JAVA_BIN="$JAVA_HOME_25/bin/java"
    JAVAC_BIN="$JAVA_HOME_25/bin/javac"
fi

rm -rf check
"$JAVAC_BIN" --release 17 -Xlint:all -Werror -Xdoclint:all,-missing -encoding UTF-8 \
    -cp "$CP" -d check $(find jche -name '*Check.java') \
    || { echo "  NG   検査プログラムのコンパイルに失敗しました"; echo "FAIL"; exit 1; }

fail=0
ran=0
for file in $(find jche -name '*Check.java' | sort); do
    class=${file%.java}
    class=${class//\//.}
    if [ -n "$ONLY" ] && [[ "$class" != *"$ONLY"* ]]; then
        continue
    fi
    ran=$((ran + 1))
    # 日本語のメッセージを出すので文字コードを固定する。本体の警告（見つからない親 POM など。わざと起こしている）が
    # ログに出るので、通ったときは検査の行だけを、落ちたときは全部を見せる
    if "$JAVA_BIN" -Dstdout.encoding=UTF-8 -cp "check:$CP" "$class" > check/out.log 2>&1; then
        grep -E '^  (OK|NG)   ' check/out.log
    else
        grep -v '^Picked up ' check/out.log | head -80
        echo "  NG   $class が失敗しました"
        fail=1
    fi
done
if [ $ran = 0 ]; then
    echo "  NG   「$ONLY」に当たる検査がありません"; fail=1
fi

if [ $fail = 0 ]; then
    echo "PASS"
else
    echo "FAIL"; exit 1
fi
