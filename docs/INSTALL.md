# Install and test

Needs a rooted phone with LSPosed or Vector, and `adb`.

1. Install over the previous build (same signing key required):
   ```
   adb install -r -d <build>.apk
   ```
2. In LSPosed/Vector enable the module with scope **System UI**, **Nothing Launcher**, **System Framework**
   and **Nothing wallpaper** (the module recommends these).
3. Restart the hooked processes instead of rebooting:
   ```
   adb shell "su -c 'killall com.android.systemui; am force-stop com.nothing.launcher'"
   ```
   SystemUI changes need the SystemUI restart, launcher changes only the launcher stop.
4. Open the module's **Customize** screen (`Picker`) to change settings, or set keys by hand:
   ```
   adb shell "su -c 'settings put global <key> <value>'"      # override
   adb shell "su -c 'settings delete global <key>'"           # back to the default
   ```
   All keys are listed in [SETTINGS.md](SETTINGS.md).

## Glass clock preset

```
settings put global aodwp_cos_clock_wght 900
settings put global aodwp_cos_clock_hght 1000
settings put global aodwp_cos_clock_xs   1000
settings put global aodwp_cos_clock_track 0
settings put global aodwp_cos_clock_size 250
```
v119 uses a tighter digit pitch than earlier builds, so the same size gives a narrower clock; adjust `_size` to taste.

## Logs

```
adb shell "su -c 'cat /data/adb/lspd/log/modules_*.log'" | grep AODWP29
```

Detailed lines are written only with the diagnostic log on: `settings put global aodwp_debug 1` (or "Diagnostic Log" in the
settings screen). Errors are always there.

Screenshots: `adb exec-out screencap -p > shot.png`. Lock-screen tests need the phone unlocked by hand.
