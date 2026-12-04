@echo off
rem ===== HiMate instance settings (edit then restart start.bat) =====

rem Server port. Default 8080. Use another port (e.g. 8090) while a dev instance
rem still occupies 8080; switch back to 8080 after stopping the dev instance.
set "SERVER_PORT=8080"

rem Listen address. Default 127.0.0.1 (this machine only).
rem Only set 0.0.0.0 if you really need LAN access -- management APIs have no login,
rem so an exposed instance can be driven by anyone on the same network.
rem set "SERVER_ADDRESS=0.0.0.0"

rem JDK 21 path. Leave empty to use java from PATH. Set explicitly for multi-JDK machines.
rem set "JAVA_HOME=D:\devsoft\jdk-21"

rem -- Model credentials (migrated into SQLite on first start; afterwards manage in UI Settings-Models) --
rem Priority: LLM_* (OpenAI-compatible / Anthropic) > HQAI_* > built-in demo endpoint
set "LLM_PROVIDER=openai"
set "LLM_API_KEY="
set "LLM_MODEL="
rem set "LLM_BASE_URL=https://api.deepseek.com"
rem set "LLM_PROVIDER=anthropic"
rem set "HQAI_KEY_ID="
rem set "HQAI_SECRET_KEY="

rem Data dir: defaults to <install dir>\data (uninstall = delete that folder).
rem To share data with the dev environment (~/.himate), leave DATA_DIR empty and use
rem EXTRA_JAVA_ARGS instead, e.g.:
rem set "EXTRA_JAVA_ARGS=-Dhimate.db.path=%USERPROFILE%/.himate/db/himate.db -Dstorage.local-path=%USERPROFILE%/.himate/data -Dhimate.memory-dir=%USERPROFILE%/.himate"
rem set "DATA_DIR="

rem Extra JVM args example:
rem set "EXTRA_JAVA_ARGS=-Dsearxng.base-url=http://localhost:18080"
