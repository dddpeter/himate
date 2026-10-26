#!/bin/bash
# 本地开发后端启动：从项目根 .env 加载环境变量
set -euo pipefail
cd "$(dirname "$0")/.."
if [ ! -f .env ]; then echo "缺少 .env（参考 .env.example）" >&2; exit 1; fi
set -a; source .env; set +a
cd backend
exec mvn spring-boot:run
