#!/usr/bin/env bash
# himate 后端分级测试入口（2026-12-09 定规则，规则文档见 himate-frontend 技能门禁节）。
#
# 三级规则：
#   ① 编码中：只跑改动类的测试（单类实测 14s）—— mvn test -Dtest=XxxTest
#   ② commit 前：bash backend/devtest.sh —— git diff 自动推导受影响测试（30-60s 级）
#   ③ 发版前：build-deb.sh 内置全量兜底（唯一必须全绿的时点）
#
# 用法:
#   bash backend/devtest.sh          # 按 git diff（工作区+未推送提交）推导受影响测试，只跑这些
#   bash backend/devtest.sh --all    # 手动全量（一般不用，build-deb 已兜底）
#   bash backend/devtest.sh --dry    # 只打印推导出的测试，不执行
set -euo pipefail
# 进入仓库根：git diff 路径过滤必须以仓库根为基准（脚本若在 backend/ 下跑，路径前缀带 backend/）
ROOT="$(git rev-parse --show-toplevel)"
cd "$ROOT/backend"

# msys/Windows bash 的 PATH 里 C:\Windows\System32\sort（Windows 原生 sort.com）会劫持 GNU sort，
# 把 -u 当成文件名报「系统找不到指定的文件」。显式偏好 /usr/bin/sort（GNU，Linux 与 msys 都在此提供）；
# 该路径缺失时才回退 PATH 里的 sort（Linux 标准布局必命中，仅防 busybox 类异常环境）。
SORT_BIN=/usr/bin/sort
[ -x "$SORT_BIN" ] || SORT_BIN=sort

# JDK21 前置（himate 后端编译运行环境）
if [[ -d /data/devsoft/jdk-21-latest/bin ]]; then
  export PATH="/data/devsoft/jdk-21-latest/bin:$PATH"
fi

TMPARG="-DargLine=-Djava.io.tmpdir=$(pwd)/target"

# 从 git diff 推导受影响测试：
#   主代码 src/main/java/a/b/C.java  → 包级通配 a.b.*Test（连带同包协作者）
#   测代码 src/test/java/a/b/C.java  → 直接类 FQCN a.b.C
derive() {
  # 仓库根视角收集改动文件（工作区 + 未推送提交），awk 映射为 surefire -Dtest 模式：
  #   src/main/java/a/b/C.java → a.b.*Test（连带同包协作者）
  #   src/test/java/a/b/C.java → FQCN 直接类
  {
    git diff --name-only HEAD -- src/main/java src/test/java || true
    git diff --name-only origin/main...HEAD -- src/main/java src/test/java || true
  } | "$SORT_BIN" -u | awk '
    { sub(/^backend\//, "") }
    /^src\/main\/java\//  {
      sub(/^src\/main\/java\//, ""); sub(/\.java$/, ""); sub(/\/[^/]*$/, ""); gsub(/\//, ".")
      if ($0 != "") print $0 ".*Test"
    }
    /^src\/test\/java\//  {
      sub(/^src\/test\/java\//, ""); sub(/\.java$/, ""); gsub(/\//, ".")
      if ($0 != "") print $0
    }
  ' | "$SORT_BIN" -u | paste -sd, -
}

run_mvn() {
  rm -f target/surefire-reports/*.txt 2>/dev/null || true
  if mvn test "$@"; then
    echo "== 汇总 =="
    grep -h "Tests run:" target/surefire-reports/*.txt | tail -5 || true
  else
    echo "❌ 测试失败（按三道门禁，不得报完成）"
    exit 1
  fi
}

MODE="${1:-diff}"

if [[ "$MODE" == "--all" ]]; then
  echo "== 全量（888 例，约 5 分钟）=="
  run_mvn "$TMPARG"
  exit 0
fi

TESTS="$(derive)"
if [[ -z "$TESTS" ]]; then
  echo "没有检测到改动的主/测代码；要全量用 --all"
  exit 0
fi

NPKG=$(echo "$TESTS" | tr ',' '\n' | grep -c "\*Test$" || true)
if (( NPKG >= 8 )); then
  echo "改动跨 ${NPKG} 个包，定向不划算，自动升级全量"
  # $0 是调用时的相对路径而 cwd 已切到 backend/，必须用仓库根绝对路径
  exec bash "$ROOT/backend/devtest.sh" --all
fi

if [[ "$MODE" == "--dry" ]]; then
  echo "将执行: mvn test -Dtest=\"${TESTS}\" $TMPARG"
  exit 0
fi

echo "== 受影响测试（${NPKG} 个包模式 + 直接类）: ${TESTS} =="
run_mvn "$TMPARG" -Dtest="$TESTS" -Dsurefire.failIfNoSpecifiedTests=false -DfailIfNoTests=false
