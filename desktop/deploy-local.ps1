# HiMate local MSI deploy (ASCII only - GBK-safe)
# Steps: stop app+sidecar -> backup desktop.env -> elevated silent install -> restore -> report
$ErrorActionPreference = 'Stop'
$msi = 'D:\code\himate\desktop\src-tauri\target\release\bundle\msi\HiMate_0.2.100_x64_en-US.msi'
$out = 'D:\code\himate\desktop\deploy-result.txt'
$vlog = 'D:\code\himate\desktop\deploy-msi.log'
$envFile = 'D:\apps\himate\resources\desktop.env'
$envBak = 'D:\apps\himate\desktop.env.bak'

"=== deploy start $(Get-Date -Format 'HH:mm:ss')" | Out-File $out -Encoding ascii

# 1. stop shell + sidecar (force; SQLite crash-recovery is by design)
Get-Process himate -ErrorAction SilentlyContinue | Stop-Process -Force
Get-CimInstance Win32_Process -Filter "Name='java.exe'" |
    Where-Object { $_.CommandLine -like '*himate-app.jar*' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
Start-Sleep -Seconds 2
"killed app+sidecar" | Out-File $out -Append -Encoding ascii

# 2. backup desktop.env (upgrade transaction removes resources\)
Copy-Item $envFile $envBak -Force
"backed up desktop.env" | Out-File $out -Append -Encoding ascii

# 3. elevated silent install (MajorUpgrade 0.1.0 -> 0.2.0)
$p = Start-Process msiexec.exe -ArgumentList "/i `"$msi`" /qn /norestart /L*v `"$vlog`"" -Verb RunAs -Wait -PassThru
"INSTALL_EXIT=$($p.ExitCode)" | Out-File $out -Append -Encoding ascii

# 4. restore desktop.env
Copy-Item $envBak $envFile -Force
"restored desktop.env" | Out-File $out -Append -Encoding ascii

# 5. report
$exe = Get-Item 'D:\apps\himate\himate.exe'
"exe_mtime=$($exe.LastWriteTime.ToString('yyyy-MM-dd HH:mm:ss'))" | Out-File $out -Append -Encoding ascii
"exe_version=$($exe.VersionInfo.ProductVersion)" | Out-File $out -Append -Encoding ascii
"=== deploy end" | Out-File $out -Append -Encoding ascii
