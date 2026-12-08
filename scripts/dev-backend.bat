@echo off
rem 本地开发后端启动：从项目根 .env 加载环境变量（Windows 版，逻辑对齐 dev-backend.sh）
setlocal
chcp 65001 >nul

rem 进入项目根目录（scripts 的上一级）
cd /d "%~dp0.."

if not exist ".env" (
    >&2 echo 缺少 .env（参考 .env.example）
    exit /b 1
)

rem 逐行加载 .env：跳过整行注释与空行，支持行内 # 注释
for /f "usebackq eol=# delims=" %%L in (".env") do call :load_env "%%L"

cd backend
call mvn spring-boot:run
goto :eof

:load_env
set "line=%~1"
rem 去掉行内 # 注释（# 及其后内容）
for /f "tokens=1 delims=#" %%a in ("%line%") do set "line=%%a"
rem 去掉行尾空格
:trim
if "%line:~-1%"==" " (
    set "line=%line:~0,-1%"
    goto trim
)
rem 按第一个 = 拆 KEY / VALUE（值里可以再有 =）
for /f "tokens=1,* delims==" %%a in ("%line%") do set "%%a=%%~b"
exit /b
