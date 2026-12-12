# Run ONCE per session, in the background: full jadx of every APK we touch, in parallel.
# After that, everything is grep on disk (seconds) instead of 2-3 min --single-class runs.
. "$PSScriptRoot\common.ps1"
New-Item -ItemType Directory -Force "$Src\apk" | Out-Null
$pkgs = @{ systemui="com.android.systemui"; earth="com.miui.miwallpaper.earth"; snow="com.miui.miwallpaper.snowmountain";
           geo="com.miui.miwallpaper.geometry"; launcher=(sh "cmd package resolve-activity --brief -c android.intent.category.HOME -a android.intent.action.MAIN | tail -1").Split('/')[0] }
foreach ($k in $pkgs.Keys) {
  $p = (sh "pm path $($pkgs[$k])" | Select-Object -First 1) -replace '^package:',''
  if (-not $p) { "skip $k"; continue }
  & $Adb pull $p "$Src\apk\$k.apk" | Out-Null
  $bat = "$Src\jadx_$k.bat"
  "@call `"$Jadx`" --no-debug-info --show-bad-code -j 4 -d `"$Src\$k`" `"$Src\apk\$k.apk`" > `"$Src\jadx_$k.log`" 2>&1" | Set-Content -Encoding ascii $bat
  Start-Process -WindowStyle Hidden $bat
  "started $k ($($pkgs[$k]))"
}
