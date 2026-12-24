#!/usr/bin/env bash
# HiMate 桌面版一键发布：bump 四处 → 清理 → 构建 → 核验 → MSI → 安装 → 启动验证
#
# 用法（Git Bash，仓库根任意位置）：
#   bash desktop/release.sh                 # 版本自动 +1 patch
#   bash desktop/release.sh 0.2.58          # 指定版本号
#   bash desktop/release.sh --build-only    # 只构建到 MSI，不安装
#   bash desktop/release.sh --no-bump       # 不改版本号，按 tauri.conf 现值构建
#
# 前置：UAC 弹窗需人工点「是」（deploy-local.ps1）；GitHub 推送不在本脚本内（代理环境变量自备）。
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO"

BUILD_ONLY=0
DO_BUMP=1
VERSION=""
for arg in "$@"; do
  case "$arg" in
    --build-only) BUILD_ONLY=1 ;;
    --no-bump) DO_BUMP=0 ;;
    [0-9]*) VERSION="$arg" ;;
    *) echo "未知参数: $arg"; exit 1 ;;
  esac
done

step() { echo ""; echo "===== $1 ====="; }
die() { echo ""; echo "❌ 失败于: $1"; exit 1; }

CONF="desktop/src-tauri/tauri.conf.json"
CARGO="desktop/src-tauri/Cargo.toml"
PS1_FILE="desktop/deploy-local.ps1"
POM="backend/pom.xml"
ARCH="ARCHITECTURE.md"

# ==================== 1. 并发检查 ====================
step "1/9 并发检查（git status）"
DIRTY=$(git status --short | grep -vE '^\?\? tmp_' || true)
if [ -n "$DIRTY" ]; then
  echo "工作区有未提交改动（将打进包里）："
  echo "$DIRTY" | head -20
else
  echo "工作区干净（仅 tmp_ 垃圾不进包）"
fi

# ==================== 2. 版本号（五处同步） ====================
step "2/9 版本号（五处同步）"
CURRENT=$(grep -o '"version": "[^"]*"' "$CONF" | cut -d'"' -f4)
if [ "$DO_BUMP" = "1" ]; then
  VERSION="${VERSION:-$(echo "$CURRENT" | awk -F. '{$3+=1; print $1"."$2"."$3}')}"
  echo "升级: $CURRENT → $VERSION"
  sed -i "s/\"version\": \"$CURRENT\"/\"version\": \"$VERSION\"/" "$CONF"
  sed -i "0,/^version = \".*\"/s//version = \"$VERSION\"/" "$CARGO"
  sed -i "s/HiMate_${CURRENT}_x64_en-US\.msi/HiMate_${VERSION}_x64_en-US.msi/" "$PS1_FILE"
  sed -i "s|<version>$CURRENT</version>|<version>$VERSION</version>|" "$POM"
  sed -i "s/backend \`$CURRENT\`/backend \`$VERSION\`/" "$ARCH"
else
  VERSION="$CURRENT"
  echo "跳过 bump，按现值构建: $VERSION"
fi
# 断言五处一致（漏一处立刻死）
grep -q "\"version\": \"$VERSION\"" "$CONF" || die "tauri.conf 版本"
grep -q "^version = \"$VERSION\"" "$CARGO" || die "Cargo.toml 版本"
grep -q "HiMate_${VERSION}_x64_en-US\.msi" "$PS1_FILE" || die "deploy-local.ps1 \$msi 版本"
grep -q "<version>$VERSION</version>" "$POM" || die "pom 版本"
grep -q "backend \`$VERSION\`" "$ARCH" || die "ARCHITECTURE.md 版本"
echo "五处同步 ✓ → $VERSION"

MSI="desktop/src-tauri/target/release/bundle/msi/HiMate_${VERSION}_x64_en-US.msi"

# ==================== 3. 停运行实例 ====================
step "3/9 停运行实例（防 target 文件锁）"
for port in 8080 18089; do
  PID=$(netstat -ano -p tcp 2>/dev/null | grep ":$port.*LISTENING" | head -1 | awk '{print $NF}') || true
  if [ -n "$PID" ]; then
    taskkill //PID "$PID" //F >/dev/null 2>&1 && echo "stopped :$port (pid $PID)" || true
  fi
done
taskkill //IM himate.exe //F >/dev/null 2>&1 && echo "stopped himate.exe" || true
powershell -NoProfile -Command "Get-CimInstance Win32_Process | Where-Object { \$_.CommandLine -like '*himate-app.jar*' } | ForEach-Object { Stop-Process -Id \$_.ProcessId -Force }" >/dev/null 2>&1 || true
sleep 1

# ==================== 4. 清理 ====================
step "4/9 清理 jdt 残留 + 旧前端产物"
rm -rf backend/target/classes backend/target/test-classes backend/src/main/resources/static
echo cleaned

# ==================== 5. 前端 + fat jar ====================
step "5/9 前端构建"
cd frontend && npm run build > /tmp/release-fe.log 2>&1 || { tail -5 /tmp/release-fe.log; die "npm run build"; }
NEW_HASH=$(basename "$(ls dist/assets/index-*.js | head -1)" | sed 's/^index-//; s/\.js$//')
echo "新 bundle: index-$NEW_HASH"

step "6/9 fat jar"
cd "$REPO/backend"
rm -rf src/main/resources/static
mkdir -p src/main/resources/static
cp -r ../frontend/dist/. src/main/resources/static/
mvn -B -DskipTests package > /tmp/release-jar.log 2>&1 || { grep -E "ERROR" /tmp/release-jar.log | head -5; die "mvn package"; }
grep -q "BUILD SUCCESS" /tmp/release-jar.log || die "mvn package（无 BUILD SUCCESS）"

# ==================== 7. jar 核验（防空壳发出去） ====================
step "7/9 jar 核验"
JAR="target/himate-app.jar"
COUNT=$(unzip -l "$JAR" | grep -cE 'static/assets/index-.*\.js')
[ "$COUNT" = "1" ] || die "jar 内 index bundle 数量=$COUNT（期望 1，多则旧产物残留未清）"
JAR_HASH=$(unzip -p "$JAR" BOOT-INF/classes/static/index.html | grep -o 'index-[^"]*\.js' | head -1)
[ "$JAR_HASH" = "index-$NEW_HASH.js" ] || die "jar hash=$JAR_HASH 与 dist=index-$NEW_HASH.js 不一致"
# unzip 清单几千行，grep -q 提前退出会让 unzip 吃 SIGPIPE（141），pipefail 判管道失败——落盘一次再 grep
unzip -l "$JAR" > /tmp/release-jar-list.txt
grep -q 'controller/ProjectController.class' /tmp/release-jar-list.txt || die "ProjectController.class 缺失"
grep -q 'tools/StoragePathService.class' /tmp/release-jar-list.txt || die "StoragePathService.class 缺失（新功能未进包）"
echo "唯一 bundle $JAR_HASH ✓ 新类在 ✓"

# ==================== 8. jlink + MSI ====================
step "8/9 jlink runtime + MSI"
cp "$JAR" ../desktop/src-tauri/resources/himate-app.jar
MODULES=$(java --list-modules | sed 's/@.*//' | paste -sd, -)
rm -rf ../desktop/src-tauri/resources/runtime
jlink --add-modules "$MODULES" --no-header-files --no-man-pages --compress zip-6 \
  --output ../desktop/src-tauri/resources/runtime 2>/dev/null || die "jlink"
export PATH="$HOME/.cargo/bin:$PATH"
cd ../desktop
rm -f "$MSI"
npx tauri build --bundles msi > /tmp/release-msi.log 2>&1 || { tail -8 /tmp/release-msi.log; die "tauri build（勿用 tauri dev——会静默进 watch）"; }
[ -f "$REPO/$MSI" ] || die "MSI 未生成: $MSI"
echo "MSI ✓ $MSI ($(du -sh "$REPO/$MSI" | cut -f1))"

# ==================== 9. 安装 + 启动验证 ====================
if [ "$BUILD_ONLY" = "1" ]; then
  echo ""; echo "✔ --build-only：构建完成，跳过安装。MSI: $REPO/$MSI"; exit 0
fi

step "9/9 安装（UAC 弹窗请点「是」）"
powershell -NoProfile -ExecutionPolicy Bypass -File 'D:/code/himate/desktop/deploy-local.ps1' > /tmp/release-deploy.log 2>&1 || true
grep -q "INSTALL_EXIT=0" "$REPO/desktop/deploy-result.txt" || { cat "$REPO/desktop/deploy-result.txt"; die "安装退出码非 0"; }
grep "exe_version=$VERSION" "$REPO/desktop/deploy-result.txt" >/dev/null || die "安装后 exe 版本不是 $VERSION"
grep "restored desktop.env" "$REPO/desktop/deploy-result.txt" >/dev/null || die "desktop.env 未恢复"
echo "安装 ✓ exe_version=$VERSION"

# 启动 + 三重验证
powershell -NoProfile -Command "Start-Process 'D:\apps\himate\himate.exe'" >/dev/null  || true # 启动命令偶发非零（杀进程后的锁窗口）；Started 行断言是权威验证
echo "应用已启动，等待 Started 行（最长 60s）…"
LOG="$(cygpath -u "${USERPROFILE:-$HOME}")/.himate/logs/desktop-sidecar.log"
MARK=$(date +%s)
OK_STARTED=""
for i in $(seq 1 60); do
  sleep 1
  # 只认本轮启动之后的 Started（防读到上轮旧日志）
  LINE=$(tail -40 "$LOG" 2>/dev/null | grep "Started HiMateApplication" | tail -1 || true)
  if [ -n "$LINE" ]; then
    TS=$(echo "$LINE" | grep -oE '^[0-9]{2}:[0-9]{2}:[0-9]{2}' | awk -F: '{print $1*3600+$2*60+$3}')
    TODAY=$(( $(date +%H) * 3600 + 10#$(date +%M) * 60 + 10#$(date +%S) ))
    if [ $((TODAY - TS)) -lt 120 ]; then OK_STARTED="$LINE"; break; fi
  fi
done
[ -n "$OK_STARTED" ] || { tail -8 "$LOG"; die "60s 内未见本轮 Started 行"; }
echo "$OK_STARTED"
tail -60 "$LOG" | grep -q "SQLite 就绪" || die "未见 SQLite 就绪行"

PORT=$(echo "$OK_STARTED" >/dev/null; grep -a "Tomcat started on port" "$LOG" | tail -1 | grep -oE "port [0-9]+" | awk '{print $4}')
if [ -z "$PORT" ]; then PORT=18089; fi # 提取失败回退 sidecar 固定端口策略
PROBE=$(curl -s -o /dev/null -w "%{http_code}" "http://127.0.0.1:$PORT/api/v1/himate/runtime/ready")
[ "$PROBE" = "200" ] || die "探活 $PORT 返回 $PROBE（期望 200）"

echo ""
echo "✔✔ $VERSION 发布完成：安装 ✓ 启动 ✓ SQLite ✓ 探活 ✓"
echo "   推送（如需）：git push origin main && git push origin <tag>（SSH 走代理 127.0.0.1:7890）"
