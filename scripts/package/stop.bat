@echo off
rem Console to UTF-8 for consistent output.
chcp 65001 >nul
rem HiMate stopper: kills java processes running himate.jar from THIS install dir only.
rem Matching the full install path (not just the file name) avoids killing instances
rem deployed in other directories. $PID excludes this powershell process itself,
rem whose own command line contains the match text.
setlocal EnableExtensions
set "HIMATE_HOME=%~dp0"
if "%HIMATE_HOME:~-1%"=="\" set "HIMATE_HOME=%HIMATE_HOME:~0,-1%"
powershell -NoProfile -Command "$home = '%HIMATE_HOME%'; $jar = [regex]::Escape((Join-Path $home 'himate.jar')); Get-CimInstance Win32_Process | Where-Object { $_.ProcessId -ne $PID -and $_.CommandLine -match $jar } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force; Write-Host ('Stopped PID ' + $_.ProcessId) }"
echo Done.
pause >nul
endlocal