#!/usr/bin/env bash
# quick-deploy.sh — HiMate 桌面版一键：构建 → 安装 → 重启 → 探活验证
# 封装 himate-desktop-release 全流程：build-deb.sh --install + 旧壳/孤儿清理 + GUI 环境拉起 + 版本核验
# 用法：bash scripts/quick-deploy.sh [--yes] [--vup [版本]]
#   --yes                跳过交互确认
#   --vup [版本]         构建前升级版本（五处同步：tauri.conf.json + Cargo.toml + pom.xml +
#                        ARCHITECTURE.md + deploy-local.ps1）：给版本号升到指定值；
#                        不给则 patch 自动 +1；不给 --vup 则不升级
set -euo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP="/usr/bin/himate"
PORT=18089
LOG_DIR="/tmp/opencode/quick-deploy"
mkdir -p "$LOG_DIR"
TS="$(date +%Y%m%d-%H%M%S)"
BUILD_LOG="$LOG_DIR/build-$TS.log"
RUN_LOG="$LOG_DIR/run-$TS.log"

say() { echo "[quick-deploy] $*"; }
die() { echo "[quick-deploy] 失败: $*" >&2; exit 1; }

# ---------- 参数解析 ----------
ASSUME_YES=0
VUP_VER=""
VUP_AUTO=0
while [ $# -gt 0 ]; do
  case "$1" in
    --yes) ASSUME_YES=1; shift ;;
    --vup)
      shift
      # 带版本号：紧随的非选项参数；裸 --vup：patch 自动 +1
      if [ $# -gt 0 ] && ! echo "$1" | grep -q '^--'; then
        VUP_VER="$1"
        echo "$VUP_VER" | grep -qE '^[0-9]+\.[0-9]+\.[0-9]+$' || die "版本号格式非法: $VUP_VER（期望 x.y.z）"
        shift
      else
        VUP_AUTO=1
      fi
      ;;
    *) die "未知参数: $1（用法：--yes / --vup [版本]）" ;;
  esac
done

# ---------- 0) 前置检查 ----------
cd "$REPO"

# 版本升级（--vup）：五处同步——tauri.conf.json（产物命名/核验）、Cargo.toml（Rust 壳）、
# backend/pom.xml（后端 jar 版本 = /runtime/ready 探活返回值，漏它必版本不匹配）、
# ARCHITECTURE.md（文档版本引用）、deploy-local.ps1（Windows MSI 路径，Linux 上照改保同步）
CONF="desktop/src-tauri/tauri.conf.json"
CARGO="desktop/src-tauri/Cargo.toml"
POM="backend/pom.xml"
ARCH="ARCHITECTURE.md"
PS1_FILE="desktop/deploy-local.ps1"
if [ -n "$VUP_VER" ]; then
  CUR_VER=$(grep -o '"version": *"[^"]*"' "$CONF" | head -1 | grep -o '[0-9][0-9.]*')
  [ -n "$CUR_VER" ] || die "无法从 tauri.conf.json 解析当前版本号"
elif [ "$VUP_AUTO" = "1" ]; then
  CUR_VER=$(grep -o '"version": *"[^"]*"' "$CONF" | head -1 | grep -o '[0-9][0-9.]*')
  [ -n "$CUR_VER" ] || die "无法从 tauri.conf.json 解析当前版本号"
  VUP_VER=$(echo "$CUR_VER" | awk -F. '{$3+=1; print $1"."$2"."$3}')
fi
if [ -n "$VUP_VER" ]; then
  sed -i "s/\"version\": \"$CUR_VER\"/\"version\": \"$VUP_VER\"/" "$CONF"
  sed -i "0,/^version = \".*\"/s//version = \"$VUP_VER\"/" "$CARGO"
  sed -i "s|<version>$CUR_VER</version>|<version>$VUP_VER</version>|" "$POM"
  sed -i "s/backend \`$CUR_VER\`/backend \`$VUP_VER\`/" "$ARCH"
  sed -i "s/HiMate_${CUR_VER}_x64_en-US\.msi/HiMate_${VUP_VER}_x64_en-US.msi/" "$PS1_FILE" || true
  grep -q "\"version\": \"$VUP_VER\"" "$CONF" || die "tauri.conf.json 版本升级失败"
  grep -q "^version = \"$VUP_VER\"" "$CARGO" || die "Cargo.toml 版本升级失败"
  grep -q "<version>$VUP_VER</version>" "$POM" || die "pom.xml 版本升级失败"
  grep -q "backend \`$VUP_VER\`" "$ARCH" || die "ARCHITECTURE.md 版本升级失败"
  say "版本升级: $CUR_VER → $VUP_VER（conf+cargo+pom+ARCH+ps1 五处）"
fi

# 并发构建守卫（单独匹配，脚本自身命令行不含 build-deb.sh 字样，不会自中）
pgrep -f 'build-deb\.sh' >/dev/null 2>&1 && die "已有 build-deb.sh 在跑，先确认无并发构建"

# 停 vite dev server（npm ci 会整删 node_modules，运行中 vite 会坏死）
VPIDS=$(pgrep -f 'npm run dev' 2>/dev/null || true)
[ -n "$VPIDS" ] && { say "停 vite dev: $VPIDS"; kill $VPIDS 2>/dev/null || true; sleep 1; }

# JDK 21 定位（默认 java 已漂到 25，Lombok 不兼容必须显式 21）
JDK21=""
for c in /data/devsoft/jdk-21-latest "/data/devsoft/jdk-21.0.12.1+1" /usr/lib/jvm/java-21-openjdk-amd64; do
  [ -x "$c/bin/java" ] && { JDK21="$c"; break; }
done
[ -n "$JDK21" ] || die "找不到 JDK 21（候选：/data/devsoft/jdk-21-latest 等）"
say "JDK21 = $JDK21"

# 期望版本（tauri.conf.json）
EXPECTED_VER=$(grep -o '"version": *"[^"]*"' desktop/src-tauri/tauri.conf.json | head -1 | grep -o '[0-9][0-9.]*')
[ -n "$EXPECTED_VER" ] || die "无法从 tauri.conf.json 解析版本号"
say "期望版本 = $EXPECTED_VER"

# 工作区状态提示（-DskipTests 打包会把未提交改动一并上台）
if [ -n "$(git status --porcelain)" ]; then
  say "⚠ 工作区有未提交改动，将随本次构建上台："
  git status --short | head -20
fi

# 交互确认（非 tty 或 --yes 跳过）
if [ -t 0 ] && [ "$ASSUME_YES" != "1" ]; then
  read -r -p "[quick-deploy] 将停掉当前 HiMate、覆盖安装并重启，继续? [y/N] " ans
  [ "$ans" = "y" ] || [ "$ans" = "Y" ] || die "已取消"
fi

# ---------- 1) 构建安装（前台单跑，约 5-8 分钟） ----------
say "构建安装开始，日志: $BUILD_LOG"
PATH="$JDK21/bin:$PATH" bash desktop/build-deb.sh --install > "$BUILD_LOG" 2>&1 \
  || { tail -40 "$BUILD_LOG"; die "构建/安装失败，完整日志 $BUILD_LOG"; }
grep -E '\[6/6\] 构建完成' "$BUILD_LOG" || { tail -20 "$BUILD_LOG"; die "构建日志无成功标志"; }
dpkg -s hi-mate 2>/dev/null | grep '^Status.*installed' >/dev/null || die "dpkg 显示 hi-mate 未安装成功"
say "构建安装完成"

# ---------- 2) 产物核验（同版本覆盖安装输出不可信，必查 mtime） ----------
DEB="$(ls -t desktop/src-tauri/target/release/bundle/deb/HiMate_${EXPECTED_VER}_amd64.deb 2>/dev/null | head -1)"
[ -n "$DEB" ] || die "未找到 $EXPECTED_VER 的 deb 产物"
NOW=$(date +%s)
DEB_AGE=$(( NOW - $(stat -c '%Y' "$DEB") ))
JAR_AGE=$(( NOW - $(stat -c '%Y' /usr/lib/HiMate/resources/himate-app.jar) ))
[ "$DEB_AGE" -lt 1800 ] || die "deb mtime 过旧（${DEB_AGE}s 前），覆盖安装可能空转"
[ "$JAR_AGE" -lt 1800 ] || die "已安装 jar mtime 过旧（${JAR_AGE}s 前），dpkg 覆盖未生效"
say "核验通过: deb $(du -h "$DEB" | cut -f1)，jar mtime ${JAR_AGE}s 前"

# ---------- 3) 杀旧壳 + 清孤儿 sidecar ----------
SHELL_PIDS=$(ps -eo pid,args | awk '$2=="/usr/bin/himate"{print $1}')
for p in $SHELL_PIDS; do say "杀旧壳 PID $p"; kill "$p" 2>/dev/null || true; done
sleep 2
REMAIN=$(ps -eo pid,args | awk '$2=="/usr/bin/himate"' || true)
[ -z "$REMAIN" ] || die "旧壳未杀净: $REMAIN"

ORPH_PIDS=$(ps -eo pid,args | awk '$3=="-jar"{print $1}')
for p in $ORPH_PIDS; do say "清孤儿 sidecar PID $p"; kill "$p" 2>/dev/null || true; done
sleep 2
if ss -tln 2>/dev/null | grep -q ":$PORT "; then
  die "端口 $PORT 仍被占用，请查 ss -tlnp | grep $PORT 后手动处理"
fi
say "旧壳与孤儿已清，$PORT 空闲"

# ---------- 4) 拉新壳（Wayland/GNOME 环境动态取 XAUTHORITY） ----------
XAUTH="$(ls /run/user/$(id -u)/.mutter-Xwaylandauth* 2>/dev/null | head -1 || true)"
say "拉起新壳（日志: $RUN_LOG）"
nohup env DISPLAY=:0 WAYLAND_DISPLAY=wayland-0 \
  XAUTHORITY="$XAUTH" \
  XDG_RUNTIME_DIR="/run/user/$(id -u)" \
  DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$(id -u)/bus" \
  "$APP" > "$RUN_LOG" 2>&1 &

# ---------- 5) 探活 + 版本核验 ----------
READY=""
for i in $(seq 1 30); do
  sleep 2
  R=$(curl -s --max-time 3 "http://localhost:$PORT/api/v1/himate/runtime/ready" 2>/dev/null || true)
  if echo "$R" | grep -q '"ready":true'; then READY="$R"; break; fi
  # 壳秒退（单实例互斥特征：进程消失 + 日志 0 字节）
  if ! ps -eo args | grep -qx "$APP" && [ ! -s "$RUN_LOG" ]; then
    die "新壳疑似秒退（单实例互斥?），查 ps -eo pid,etime,args | awk '\$3==\"himate\"'"
  fi
done
[ -n "$READY" ] || die "18089 就绪探活超时（60s），查 ~/.himate/logs/himate.log 与 $RUN_LOG"

GOT_VER=$(echo "$READY" | grep -o '"version":"[^"]*"' | cut -d'"' -f4)
[ "$GOT_VER" = "$EXPECTED_VER" ] \
  || die "版本不匹配: 探活=$GOT_VER 期望=$EXPECTED_VER（可能打到旧孤儿，查 ss -tlnp | grep $PORT）"

say "✅ 完成: v$GOT_VER ready @ :$PORT"
say "   构建日志: $BUILD_LOG"
say "   运行日志: $RUN_LOG"
