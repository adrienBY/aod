# q.ps1: run any command and return only a compact summary. The full output is saved to a log so it can be grepped later.
# Usage:  .\q.ps1 { & $Adb logcat -d }                   -> line count + errors + last 15 lines
#         .\q.ps1 { gradlew assembleDebug } -Tail 5
#         .\q.ps1 { & $Adb shell dumpsys SurfaceFlinger } -Grep "Wallpaper|LightReveal" -Max 20
#         .\q.ps1 -Last -Grep "AODWP"                    -> search the previous log, no re-run
param([scriptblock]$Cmd, [string]$Grep, [int]$Tail = 15, [int]$Max = 30, [int]$Width = 200, [switch]$Last)
if (Test-Path "$PSScriptRoot\common.ps1") { . "$PSScriptRoot\common.ps1" } else { $Root = $PSScriptRoot; $Adb = "adb" }
$LogDir = "$Root\logs"; New-Item -ItemType Directory -Force $LogDir | Out-Null
$log = "$LogDir\last.log"

if (-not $Last) {
  $t = [Diagnostics.Stopwatch]::StartNew()
  $out = & $Cmd 2>&1 | ForEach-Object { "$_" }
  $code = $LASTEXITCODE; $t.Stop()
  $out | Set-Content -Encoding utf8 $log
  Copy-Item $log "$LogDir\$(Get-Date -Format HHmmss).log"
} else { $out = Get-Content $log; $code = "-" }

# Normalise: strip timestamps/pids/hex so repeated lines collapse, cut very long lines
function norm($l) { ($l -replace '^\d\d-\d\d \d\d:\d\d:\d\d\.\d+\s+\d+\s+\d+\s+','' -replace '0x[0-9a-f]{6,}','0x…' -replace '\s+',' ').Trim() }
function cut($l)  { if ($l.Length -gt $Width) { $l.Substring(0,$Width) + " …(+$($l.Length-$Width))" } else { $l } }

$n = @($out).Count
"[exit $code | $n lines | $(if($t){'{0:N1}s' -f $t.Elapsed.TotalSeconds}) | full log: logs\last.log]"

$sel = if ($Grep) { @($out | Select-String -Pattern $Grep | ForEach-Object { $_.Line }) }
       else { @($out | Select-String -Pattern '(?i)\b(error|exception|fail(ed|ure)?|fatal|denied|not found|cannot|unable)\b' | ForEach-Object { $_.Line }) }

# Collapse duplicates (keep the first occurrence + a count)
$seen = [ordered]@{}
foreach ($l in $sel) { $k = norm $l; if ($seen.Contains($k)) { $seen[$k]++ } else { $seen[$k] = 1 } }
if ($seen.Count) {
  "-- $(if($Grep){"matches /$Grep/"}else{'errors'}): $($sel.Count) ($($seen.Count) unique)"
  $seen.GetEnumerator() | Select-Object -First $Max | ForEach-Object { (cut $_.Key) + $(if ($_.Value -gt 1) { "  ×$($_.Value)" }) }
  if ($seen.Count -gt $Max) { "… $($seen.Count - $Max) more unique, see the log" }
}
if (-not $Grep -and $Tail -gt 0 -and $n -gt 0) {
  "-- last $([Math]::Min($Tail,$n)):"
  $out | Select-Object -Last $Tail | ForEach-Object { cut $_ }
}
