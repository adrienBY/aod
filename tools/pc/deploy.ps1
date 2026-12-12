# One call: install module APK(s) and/or overlay(s), then restart SystemUI. Prints only results.
param([string[]]$Apk=@(), [string[]]$Overlay=@(), [string]$Module="superwallpaper_aod", [switch]$Reboot)
. "$PSScriptRoot\common.ps1"
foreach ($a in $Apk) { $r = & $Adb install -r -d $a 2>&1 | Select-Object -Last 1; "install $(Split-Path $a -Leaf): $r" }
foreach ($o in $Overlay) {
  $n = Split-Path $o -Leaf; & $Adb push $o "/data/local/tmp/$n" | Out-Null
  foreach ($d in "/data/adb/modules/$Module/product/overlay", "/data/adb/metamodule/mnt/$Module/product/overlay") {
    su "mkdir -p $d && cp /data/local/tmp/$n $d/ && chmod 644 $d/$n && chcon u:object_r:system_file:s0 $d/$n"
  }
  "overlay $n -> both module paths"
}
if ($Reboot) { & $Adb reboot; & $Adb wait-for-device; do { Start-Sleep 3 } until ((sh "getprop sys.boot_completed") -eq "1"); "rebooted" }
else { su "pkill -f com.android.systemui"; Start-Sleep 4; "systemui restarted" }
