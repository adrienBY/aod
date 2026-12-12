# Shared paths. Dot-source from the other scripts: . "$PSScriptRoot\common.ps1"
$Root  = if ($env:AOD_ROOT) { $env:AOD_ROOT } else { "C:\aod-root" }   # set AOD_ROOT to your working folder
$Adb   = "$Root\build\tools\sdk\platform-tools\adb.exe"
$Jadx  = "$env:LOCALAPPDATA\AndroidTools\jadx\bin\jadx.bat"
$Src   = "$Root\src"          # full decompiles live here (grep instead of re-running jadx)
function sh([string]$c) { & $Adb shell $c }
function su([string]$c) { & $Adb shell "su -c '$c'" }
