@echo off
rem Console to UTF-8 for consistent output.
chcp 65001 >nul
rem HiMate stopper: kills java processes running himate.jar from this install dir only.
rem Excludes 'target' paths (repo dev instance) and the powershell process itself ($PID),
rem whose own command line contains the match text.
powershell -NoProfile -Command "Get-CimInstance Win32_Process | Where-Object { $_.ProcessId -ne $PID -and $_.CommandLine -match 'himate\.jar' -and $_.CommandLine -notmatch 'target' } | ForEach-Object { Stop-Process -Id $_.ProcessId -Force; Write-Host ('Stopped PID ' + $_.ProcessId) }"
echo Done.
pause >nul
