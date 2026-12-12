# Lock -> check AOD -> wake. Prints a few key lines + the AOD's average brightness (no screenshot needed in chat).
# -From home|lock : where to lock from. WARNING: turns the screen off/on, tell Adrien first.
param([ValidateSet("home","lock")][string]$From="home", [int]$Wait=3, [switch]$KeepPng)
. "$PSScriptRoot\common.ps1"
if ($From -eq "home") { sh "input keyevent 224"; Start-Sleep 1; sh "wm dismiss-keyguard"; Start-Sleep 1; sh "input keyevent 3"; Start-Sleep 1 }
else { sh "input keyevent 224"; Start-Sleep 1 }
sh "logcat -c"
sh "input keyevent 223"; Start-Sleep $Wait
"wakefulness: " + (sh "dumpsys power | grep '^  mWakefulness='").Trim()
sh "dumpsys activity service com.android.systemui/.SystemUIService NotificationShadeWindowControllerImpl" | Select-String -Pattern "lightRevealScrimOpaque|show wallpaper|dozing=" | Select-Object -First 4 | ForEach-Object { "  " + $_.Line.Trim() }
"  SF wallpaper layers: " + ((sh "dumpsys SurfaceFlinger" | Select-String -Pattern "Wallpaper" | Measure-Object).Count)
sh "logcat -d -s AODWP2 LSPosed-Bridge:* | grep -i aodwp | tail -5"
$png = "$env:TEMP\aod.png"
& $Adb shell screencap -p /data/local/tmp/aod.png; & $Adb pull /data/local/tmp/aod.png $png | Out-Null
Add-Type -AssemblyName System.Drawing; $b = [System.Drawing.Bitmap]::FromFile($png); $s=0; $n=0
for ($x=0; $x -lt $b.Width; $x+=24) { for ($y=0; $y -lt $b.Height; $y+=24) { $c=$b.GetPixel($x,$y); $s+=($c.R+$c.G+$c.B)/3; $n++ } }
$b.Dispose(); "  AOD mean brightness: {0:N1} / 255  (plain Nothing AOD ~1-3, planet visible >> 5)" -f ($s/$n)
if (-not $KeepPng) { Remove-Item $png }
sh "input keyevent 224"
