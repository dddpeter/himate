#!/bin/bash
# HiMate Linux deb 一键构建（Electron 外壳版）
#
# 与 build-deb.sh（Tauri 版）的区别只有最后一步打包器：前端构建、jar 打包、
# jlink 运行时、CDS 训练全部复用，产物结构一致，两者可并存对照。
#
# 产物: desktop/release/himate_<ver>_amd64.deb
# 用法: bash desktop/build-deb-electron.sh [--install]   (--install: 构建后 sudo dpkg -i)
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
mkdir -p desktop/resources
rm -rf desktop/resources/runtime
cp backend/target/himate-app.jar desktop/resources/himate-app.jar
MODULES=$("$JDK_HOME/bin/java" --list-modules | sed 's/@.*//' | paste -sd, -)
# 不能加 --strip-native-commands：会把 bin/java 启动器剥掉，壳靠 runtime/bin/java 拉起 sidecar
"$JDK_HOME/bin/jlink" --add-modules "$MODULES" --no-header-files --no-man-pages --compress zip-6 \
    --output desktop/resources/runtime

# CDS：jlink 运行时无预置 base 归档，先补 base 再训练应用归档（冷启动实测 2.88→2.30s）。
# 归档与 jar/JRE 绑定：每次发版重打必须重新训练；不匹配时运行期自动回退，不会启动失败
"$JDK_HOME/bin/java" -Xshare:dump 2>/dev/null || true
"desktop/resources/runtime/bin/java" -Xshare:dump > /dev/null 2>&1 || true
rm -f desktop/resources/himate.jsa
"desktop/resources/runtime/bin/java" -XX:ArchiveClassesAtExit=desktop/resources/himate.jsa \
    -Dspring.context.exit=onRefresh -jar desktop/resources/himate-app.jar \
    --server.port=18999 --himate.log.dir="$(mktemp -d)" \
    --himate.db.path="$(mktemp -d)/train.db" > /dev/null 2>&1 || {
    rm -f desktop/resources/himate.jsa
    echo "警告: CDS 归档训练失败，产物不带 himate.jsa（启动仍正常，仅无加速）"
}
test -f desktop/resources/himate.jsa && echo "CDS 归档: $(du -h desktop/resources/himate.jsa | cut -f1)"

# jlink/CDS 产物默认 0400/0444 只读，原样拷进打包 staging 后覆盖写即 EACCES。
# X 只补目录与既有可执行位，bin/java 不受影响
chmod -R u+rwX desktop/resources

# 图标权限加固：electron-builder 原样继承源文件权限。源图曾实测为 600，
# 装进 /usr/share/icons 后普通用户读不到 → 托盘/dock/应用墙图标全部空白。
chmod 644 desktop/build/icons/*.png 2>/dev/null || true

echo "==> [5/6] Electron 打包 (deb)"
cd desktop
# Electron 二进制约 100MB，走国内镜像；GitHub 直连在国内常卡死（本机实测）
export ELECTRON_MIRROR="${ELECTRON_MIRROR:-https://npmmirror.com/mirrors/electron/}"
npm install --no-audit --no-fund
npx electron-builder --linux deb
cd "$ROOT"

DEB=$(ls -t desktop/release/*.deb 2>/dev/null | head -1)
[ -n "$DEB" ] || { echo "未找到 deb 产物"; exit 1; }
echo "==> [6/6] 构建完成: $DEB ($(du -h "$DEB" | cut -f1))"

# 产物自检：图标文件必须以普通用户可读的权限打进去，否则装了也是空白图标
echo "==> 产物自检"
DEB_ICONS=$(dpkg-deb -c "$DEB" 2>/dev/null | grep -E 'apps/(himate|HiMate)\.png' || true)
if [ -z "$DEB_ICONS" ]; then
    echo "⚠ 警告: deb 内未找到 hicolor 图标，安装后应用墙/dock 将无图标"
else
    echo "$DEB_ICONS" | awk '{print "   " $1, $6}'
    BAD=$(echo "$DEB_ICONS" | awk '$1 !~ /^-rw.r..r../' || true)
    [ -z "$BAD" ] || { echo "⚠ 警告: 以下图标权限对普通用户不可读（应为 644）:"; echo "$BAD"; }
fi

if [ "${1:-}" = "--install" ]; then
    echo "==> 安装 (sudo dpkg -i)"
    sudo dpkg -i "$DEB"
    dpkg -s himate 2>/dev/null | grep -E "^(Status|Version):" || dpkg -l | grep -i himate
fi
