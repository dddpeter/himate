@echo off
rem Console to UTF-8 for consistent output.
chcp 65001 >nul
rem HiMate stopper: kills java processes running himate.jar from this install dir only.
rem Excludes 'target' paths so a repo dev instance running the same jar name survives.
powershell -NoProfile -Command "Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -match 'himate\.jar' -and $_.CommandLine -notmatch 'target' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force; Write-Host ('Stopped PID ' + $_.ProcessId) }"
echo Done.
pause >nul
