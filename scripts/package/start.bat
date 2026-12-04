@echo off
rem Console to UTF-8 so Spring Boot log lines with Chinese render correctly.
chcp 65001 >nul
rem HiMate launcher: double-click to run. Optional settings live in config.bat (same dir).
setlocal EnableExtensions
cd /d "%~dp0"
if exist config.bat call config.bat
if not defined SERVER_PORT set SERVER_PORT=8080
if not defined SERVER_ADDRESS set SERVER_ADDRESS=127.0.0.1
if defined JAVA_HOME (set "JAVA=%JAVA_HOME%\bin\java.exe") else (set "JAVA=java")

rem Install dir and data dir (config.bat may override DATA_DIR)
set "INSTALL_DIR=%~dp0"
if "%INSTALL_DIR:~-1%"=="\" set "INSTALL_DIR=%INSTALL_DIR:~0,-1%"
if not defined DATA_DIR set "DATA_DIR=%INSTALL_DIR%/data"
if not exist "%DATA_DIR%\db" mkdir "%DATA_DIR%\db" >nul 2>&1
if not exist "%DATA_DIR%\files" mkdir "%DATA_DIR%\files" >nul 2>&1

title HiMate :%SERVER_PORT%
echo [HiMate] http://localhost:%SERVER_PORT%   listen: %SERVER_ADDRESS%   data dir: %DATA_DIR%
echo Close this window or press Ctrl+C to stop the service.
echo.

"%JAVA%" -Xms256m -Xmx1024m -Dfile.encoding=UTF-8 ^
  -Dserver.port=%SERVER_PORT% ^
  -Dserver.address=%SERVER_ADDRESS% ^
  -Dhimate.db.path=%DATA_DIR%/db/himate.db ^
  -Dstorage.local-path=%DATA_DIR%/files ^
  -Dhimate.memory-dir=%DATA_DIR%/memory ^
  -Dhimate.log.dir=%INSTALL_DIR%/logs ^
  %EXTRA_JAVA_ARGS% ^
  -jar himate.jar

echo.
echo Process exited. Press any key to close this window.
pause >nul
endlocal
