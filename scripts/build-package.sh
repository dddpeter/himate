#!/bin/bash
# HiMate 打包：前端构建产物打进 Spring Boot 静态资源 → 单可执行 jar → dist/himate-<version>.zip
#
# 前置：JDK 21、Maven 3.9+、Node 18+。产物自包含（前端由 jar 内 classpath:/static 提供），
# 解压到目标机器后双击 start.bat 即用，模板见 scripts/package/。
set -euo pipefail
cd "$(dirname "$0")/.."

VERSION=$(grep -o '"version": *"[^"]*"' frontend/package.json | head -1 | sed 's/.*"\([^"]*\)"$/\1/')
STAGE="dist/himate-${VERSION}"

echo "==> 1/4 前端构建（tsc -b && vite build）"
(cd frontend && npm run build)

echo "==> 2/4 前端产物复制进后端静态资源（Spring Boot 默认服务 classpath:/static）"
rm -rf backend/src/main/resources/static
mkdir -p backend/src/main/resources/static
cp -r frontend/dist/. backend/src/main/resources/static/

echo "==> 3/4 后端 fat jar（跳过测试）"
# pom 固定 finalName=himate：运行中的实例（java -jar target/himate-0.0.1-SNAPSHOT.jar）锁住旧名 jar，
# 独立产物名避开 Windows 文件锁，打包不打断运行中的服务
(cd backend && mvn -q -DskipTests package)
JAR=backend/target/himate.jar

echo "==> 4/4 组装安装包"
rm -rf "$STAGE"
mkdir -p "$STAGE"
cp "$JAR" "$STAGE/himate.jar"
cp scripts/package/start.bat scripts/package/stop.bat scripts/package/config.bat "$STAGE/"
cp "scripts/package/安装说明.md" "$STAGE/"
(cd dist && rm -f "himate-${VERSION}.zip" && zip -qr "himate-${VERSION}.zip" "himate-${VERSION}")

echo ""
echo "完成：dist/himate-${VERSION}.zip"
echo "安装：解压到目标目录（如 D:\\apps\\himate），按需改 config.bat，双击 start.bat。"
