#!/bin/bash
# HiMate Windows 一键构建（Electron 外壳版，NSIS setup.exe）
#
# 前端构建、jar 打包、jlink 运行时、CDS 训练与 build-deb-electron.sh 完全一致，
# 只有最后一步打包器不同（msi 已退役，MSI 装的旧版不会被本脚本自动卸载）。
#
# 产物: desktop/release/HiMate Setup <ver>.exe
# 用法: bash desktop/build-win-electron.sh [--install] [--skip-build]
#   --install     构建后静默安装到 HIMATE_INSTALL_DIR（默认 D:\apps\himate，不存在则用安装器默认目录）
#   --skip-build  跳过前端/jar/jlink，直接用已组装的 desktop/resources 打包（换壳样式时省时间）
# 环境变量:
#   JAVA_HOME            指定 JDK（否则 jenv javahome，再否则跟随 PATH 上的 java）
#   HIMATE_INSTALL_DIR   安装目录（路径不能含空格：NSIS 的 /D= 参数不能带引号）
#   HIMATE_PROXY         GitHub 拉不动时填 http://127.0.0.1:7890（NSIS/Electron 二进制下载走它）
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

INSTALL=0
SKIP_BUILD=0
for arg in "$@"; do
    case "$arg" in
        --install) INSTALL=1 ;;
        --skip-build) SKIP_BUILD=1 ;;
        *) echo "未知参数: $arg"; exit 1 ;;
    esac
done

if [ "$SKIP_BUILD" = 0 ]; then
    JDK_HOME="${JAVA_HOME:-$(jenv javahome 2>/dev/null || true)}"
    if [ -z "$JDK_HOME" ]; then
        JDK_HOME="$(dirname "$(dirname "$(readlink -f "$(which java)")")")"
    fi
    JDK_HOME="$(cygpath -u "$JDK_HOME")"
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

    # CDS 归档与 jar/JRE 绑定：每次发版重打必须重新训练；不匹配时运行期自动回退，不会启动失败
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

    # jlink/CDS 产物默认只读，覆盖写即 EACCES；X 只补目录与既有可执行位
    chmod -R u+rwX desktop/resources
else
    test -f desktop/resources/himate-app.jar -a -d desktop/resources/runtime || {
        echo "desktop/resources 未组装，不能用 --skip-build"; exit 1; }
fi

VERSION="$(sed -n 's/.*"version": *"\([^"]*\)".*/\1/p' desktop/package.json | head -1)"
START_TS="$(date +%s)"

echo "==> [5/6] Electron 打包 (nsis exe)"
cd desktop
# Electron 二进制约 100MB，走国内镜像；GitHub 直连在国内常卡死（本机实测）
export ELECTRON_MIRROR="${ELECTRON_MIRROR:-https://npmmirror.com/mirrors/electron/}"
if [ -n "${HIMATE_PROXY:-}" ]; then
    export HTTP_PROXY="$HIMATE_PROXY" HTTPS_PROXY="$HIMATE_PROXY"
fi
npm install --no-audit --no-fund
npx electron-builder --win nsis
cd "$ROOT"

SETUP_EXE=$(ls -t desktop/release/*.exe 2>/dev/null | head -1)
[ -n "$SETUP_EXE" ] || { echo "未找到 exe 产物"; exit 1; }
echo "==> [6/6] 构建完成: $SETUP_EXE ($(du -h "$SETUP_EXE" | cut -f1))"
echo "==> 装机: bash desktop/build-win-electron.sh --install --skip-build"

[ "$INSTALL" = 1 ] || exit 0

echo "==> 安装 (静默 NSIS)"
if MSYS_NO_PATHCONV=1 reg query "HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall" 2>/dev/null \
        | grep -q -i -F "HiMate"; then
    echo "⚠ 检测到旧 MSI 版仍已注册。本脚本不代卸载（卸载会波及安装目录），两版并存请自行在「应用」里卸旧版"
fi

# 安装器覆盖写文件要求目标进程退出；强杀壳可能留下孤儿 java，装完后统一清一次
MSYS_NO_PATHCONV=1 taskkill /F /IM HiMate.exe >/dev/null 2>&1 || true
sleep 2

INSTALL_DIR="${HIMATE_INSTALL_DIR:-D:\\apps\\himate}"
case "$INSTALL_DIR" in *" "*) echo "HIMATE_INSTALL_DIR 不能含空格"; exit 1 ;; esac
if [ -d "$(cygpath -u "$INSTALL_DIR")" ]; then
    NSIS_ARGS=(/S "/D=$INSTALL_DIR")
else
    echo "   目录 $INSTALL_DIR 不存在，装到安装器默认位置"
    NSIS_ARGS=(/S)
fi
MSYS_NO_PATHCONV=1 "$(cygpath -w "$SETUP_EXE")" "${NSIS_ARGS[@]}" || { echo "安装器返回失败"; exit 1; }

# 同版本覆盖安装的「成功输出」不可信：以落盘的 HiMate.exe 时间戳与版本为准
INSTALLED_EXE="$(cygpath -u "$INSTALL_DIR")/HiMate.exe"
if [ ! -d "$(cygpath -u "$INSTALL_DIR")" ]; then
    INSTALLED_EXE="$LOCALAPPDATA/Programs/himate-desktop/HiMate.exe"
fi
for _ in $(seq 1 60); do
    [ -f "$INSTALLED_EXE" ] && [ "$(stat -c %Y "$INSTALLED_EXE")" -ge "$START_TS" ] && break
    sleep 2
done
if [ ! -f "$INSTALLED_EXE" ] || [ "$(stat -c %Y "$INSTALLED_EXE")" -lt "$START_TS" ]; then
    echo "⚠ 装后核验失败: $INSTALLED_EXE 不是本次产物（时间戳未更新）"; exit 1
fi
INST_VER="$(MSYS_NO_PATHCONV=1 powershell -NoProfile -Command "(Get-Item '$(cygpath -w "$INSTALLED_EXE")').VersionInfo.ProductVersion")"
echo "==> 已安装: $INSTALLED_EXE (版本 $INST_VER，期望 $VERSION)"
case "$INST_VER" in
    "$VERSION"*) echo "==> 装机完成" ;;
    *) echo "⚠ 版本不符，装完的不是本次构建"; exit 1 ;;
esac
