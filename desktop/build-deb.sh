#!/bin/bash
# HiMate Linux deb 一键构建（对齐 .github/workflows/desktop.yml Linux 矩阵）
# 产物: desktop/src-tauri/target/release/bundle/deb/himate_<ver>_amd64.deb
# 用法: bash desktop/build-deb.sh [--install]   (--install: 构建后 sudo dpkg -i)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

# jenv shim 是脚本不是软链，readlink 解析不出真 JDK——优先 jenv javahome
JDK_HOME="$(jenv javahome 2>/dev/null || true)"
if [ -z "$JDK_HOME" ]; then
    JAVA_BIN="$(readlink -f "$(which java)")"
    JDK_HOME="$(dirname "$(dirname "$JAVA_BIN")")"
fi
export PATH="$JDK_HOME/bin:$PATH"
echo "==> JDK: $("$JDK_HOME/bin/java" -version 2>&1 | head -1)"

echo "==> [1/6] 构建前端"
cd frontend
npm ci --no-audit --no-fund
npm run build
cd "$ROOT"

echo "==> [2/6] 前端产物拷入后端静态资源"
rm -rf backend/src/main/resources/static
mkdir -p backend/src/main/resources/static
cp -r frontend/dist/. backend/src/main/resources/static/

echo "==> [3/6] 打包后端 jar"
mvn -B -DskipTests -f backend/pom.xml package
test -f backend/target/himate-app.jar || { echo "未找到 backend/target/himate-app.jar"; exit 1; }

echo "==> [4/6] 组装桌面资源 (jar + jlink 运行时)"
mkdir -p desktop/src-tauri/resources
rm -rf desktop/src-tauri/resources/runtime
cp backend/target/himate-app.jar desktop/src-tauri/resources/himate-app.jar
MODULES=$("$JDK_HOME/bin/java" --list-modules | sed 's/@.*//' | paste -sd, -)
# 不能加 --strip-native-commands：会把 bin/java 启动器剥掉，壳靠 runtime/bin/java 拉起 sidecar
"$JDK_HOME/bin/jlink" --add-modules "$MODULES" --no-header-files --no-man-pages --compress zip-6 \
    --output desktop/src-tauri/resources/runtime

# CDS：jlink 运行时无预置 base 归档，先补 base 再训练应用归档（冷启动实测 2.88→2.30s）。
# 归档与 jar/JRE 绑定：每次发版重打必须重新训练；不匹配时运行期自动回退，不会启动失败
"$JDK_HOME/bin/java" -Xshare:dump 2>/dev/null || true   # JDK_HOME 若已有 base 归档则跳过
# 应用归档必须由随包分发的 jlink runtime 训练（同 JVM 同字节码）；该 runtime 无预置 base
# 归档，先对它补齐（写进打包源目录，随包分发后全新机器也有）
"desktop/src-tauri/resources/runtime/bin/java" -Xshare:dump > /dev/null 2>&1 || true
rm -f desktop/src-tauri/resources/himate.jsa
"desktop/src-tauri/resources/runtime/bin/java" -XX:ArchiveClassesAtExit=desktop/src-tauri/resources/himate.jsa \
    -Dspring.context.exit=onRefresh -jar desktop/src-tauri/resources/himate-app.jar \
    --server.port=18999 --himate.log.dir="$(mktemp -d)" \
    --himate.db.path="$(mktemp -d)/train.db" > /dev/null 2>&1 || {
    rm -f desktop/src-tauri/resources/himate.jsa
    echo "警告: CDS 归档训练失败，产物不带 himate.jsa（启动仍正常，仅无加速）"
}
test -f desktop/src-tauri/resources/himate.jsa && echo "CDS 归档: $(du -h desktop/src-tauri/resources/himate.jsa | cut -f1)"

# 根治：jlink/CDS 产物默认 0400/0444 只读，原样拷进 tauri staging 后覆盖写即 EACCES
# （cargo check 在 target/debug/resources 已踩过）。X 只补目录与既有可执行位，bin/java 不受影响
chmod -R u+rwX desktop/src-tauri/resources

# 兜底：本次修复之前构建残留的 staging 副本（继承旧只读位）仍需清掉
rm -rf desktop/src-tauri/target/release/resources
echo "==> [5/6] Tauri 构建 (deb)"
cd desktop
npm ci --no-audit --no-fund
npx tauri build --bundles deb
cd "$ROOT"

DEB=$(ls -t desktop/src-tauri/target/release/bundle/deb/*.deb 2>/dev/null | head -1)
[ -n "$DEB" ] || { echo "未找到 deb 产物"; exit 1; }
echo "==> [6/6] 构建完成: $DEB ($(du -h "$DEB" | cut -f1))"

if [ "${1:-}" = "--install" ]; then
    echo "==> 安装 (sudo dpkg -i)"
    sudo dpkg -i "$DEB"
    dpkg -s himate 2>/dev/null | grep -E "^(Status|Version):" || dpkg -l | grep -i himate
fi
