# AOD Super Wallpaper + transitions + gravity: fix plan

Device: Nothing Phone (4a) Pro, A069P, Nothing OS C5.0 / Android 17, KernelSU LKM + meta-overlayfs + Vector.
PC paths: <root> (adb in build\tools\sdk\platform-tools, jadx in AppData\Local\AndroidTools\jadx).
Remember: module files must ALSO be copied to /data/adb/metamodule/mnt/<id>/. Keep each bridge wait under 120 s. Warn Adrien before toggling the screen.

## 1. AOD fails when locking from the home screen (task 14)

Symptom: wake → sleep from the lock screen shows the planet on AOD. Power button from home/an app shows the plain Nothing AOD.

Cause (to confirm): the unlocked path plays UnlockedScreenOffAnimationController (light reveal).
lightRevealScrimOpaque=true at the end → hook v1 condition `!opaque` fails → FLAG_SHOW_WALLPAPER stays cleared,
and the LightRevealScrim itself draws black on top.

Confirm first:
```
adb shell input keyevent 223   # from home screen
adb shell dumpsys activity service com.android.systemui/.SystemUIService NotificationShadeWindowControllerImpl | grep -iE "opaque|show wallpaper|dozing"
adb shell dumpsys SurfaceFlinger | grep -iE "wallpaper|LightReveal"
adb shell input keyevent 224
```

Fix options, in order:
  a) Hook `UnlockedScreenOffAnimationController.shouldPlayUnlockedScreenOffAnimation()` → return false
     when AOD wallpaper is enabled. Every lock then takes the same path as the working case.
     Check the exact class/method name with jadx --single-class (Nothing may rename or wrap it).
  b) Remove the `!opaque` check from the applyKeyguardFlags hook, and force LightRevealScrim
     revealAmount=1 / alpha 0 while dozing (see fp\jx8 LightRevealScrim.java, fp\jx5 Interactor).
  c) Also check KeyguardViewMediator / doKeyguardLaterLocked: keyguard may not show yet when doze
     starts, if "lock after screen timeout" is above 0 → test with "lock instantly with power button" both on and off.

Also: persist `settings put secure doze_always_on_wallpaper_enabled 1` in the superwallpaper_aod service.sh
(both /data/adb/modules and /data/adb/metamodule/mnt copies).

## 2. Wallpaper transitions (task 15)

Symptom: the unlock animation plays about 1 s AFTER unlocking. AOD → unlock breaks it. Locking breaks it.
Cause: the MIUI wallpaper expects MIUI keyguard signals. Today it only reacts when the unlock completes
(log "sendUnityMessage real Desk" → "LandFinish" about 1.1 s later).

Steps:
  1. Pull the Earth APK (`pm path com.miui.miwallpaper.earth`) and decompile it fully with jadx.
     Grep for: sendUnityMessage, "Desk", "Lock", "Aod"/"Ambient", onCommand, onVisibilityChanged,
     ACTION_USER_PRESENT, ACTION_SCREEN_ON/OFF, KeyguardManager, "miui.intent", ContentObserver.
  2. Map out the state machine: which input → which Unity message (Desk / Lock / AOD / screen off).
  3. List what Nothing SystemUI actually sends to the wallpaper (log WallpaperManager.sendWallpaperCommand
     + broadcasts with an Xposed logger, or `dumpsys wallpaper`):
     android.wallpaper.wakingup / goingtosleep / keyguardgoingaway / displaying, plus zoom changes.
  4. New hook, scoped to com.miui.miwallpaper.{earth,snowmountain,geometry}:
       - goingtosleep / onAmbientModeChanged(true)  → AOD state
       - wakingup (keyguard showing)                → lock state
       - keyguardgoingaway OR swipe start           → desk transition IMMEDIATELY
       - unlock cancelled (swipe back)              → back to lock
     If MIUI's own signal is a broadcast/command, just send it earlier from SystemUI
     (hook KeyguardViewMediator.startKeyguardExitAnimation / keyguardGoingAway).
  5. AOD → direct unlock (fingerprint from screen off): skip lock state, go AOD → desk with no stuck frame.
  6. Lock from unlocked: desk → lock → AOD in order, without replaying the unlock.

## 3. Gravity icons smoother (task 16)

PGravitation source is at build\PGravitation (read it first, this is a checklist):
  - Measure: `dumpsys gfxinfo <launcher> framestats` + a Perfetto trace while tilting.
  - Physics on a fixed timestep (e.g. 240 Hz substeps) with interpolation for rendering. No dt tied to frames.
  - Drive from Choreographer.postFrameCallback, not Handler/Timer. Request 120 Hz (Surface.setFrameRate
    or window preferredRefreshRate) so the panel doesn't drop to 60.
  - Sensor: SENSOR_DELAY_GAME (or FASTEST) + light low-pass. Use the gravity sensor rather than raw accelerometer if available.
  - Zero allocations per frame (reuse vectors/arrays). Move icons with setTranslationX/Y (RenderNode),
    never with layout params / requestLayout. setLayerType(HARDWARE) on icon views while moving.
  - Collisions: spatial grid if icon count is high, and a sleep threshold so icons at rest stop jittering.

## 4. Edge-case test matrix (task 17)

Each case: AOD shows the wallpaper (where expected), the transition is right, no black flash, no stuck animation.
  Locking:      power from home | power from an app | power from lock screen | screen timeout (home/app)
                | lock-after-timeout delay > 0 | Smart Lock / trusted device
  Waking:       power | tap/double-tap AOD | lift to wake | notification arrives | charger plugged in
  Unlocking:    fingerprint from AOD (screen off) | fingerprint from lock screen | swipe+PIN |
                swipe cancelled midway | face unlock (if on) | unlock straight into an app (notification tap)
  Interrupts:   incoming call on AOD/lock | alarm | camera shortcut from lock | media playing (backdrop)
                | rapid lock/unlock spam (5x fast)
  States:       battery saver (AOD off) | AOD schedule off | pocket/proximity | dark/light mode |
                switch Earth ↔ Snow ↔ Geometry | after reboot (overlays + setting + hooks still active)
  Other apps:   BNP Mes Comptes + Snapchat still open (root hiding not broken by the new hooks)
  Watch:        battery drain on AOD with the animated wallpaper + OLED burn-in (dim the AOD wallpaper if needed)

## 5. Lucent theme with animated wallpapers (task 18)

Lucent = the Nothing OS 5.0 theme with transparent/frosted widgets and Search, which blurs whatever wallpaper is behind them.
Likely problem: it needs a wallpaper bitmap to blur. With a live wallpaper there's no bitmap
(WallpaperManager.getDrawable/peekDrawable returns null, WallpaperInfo != null), so Nothing turns it off or falls back to solid.

Steps:
  1. Find the code: `pm list packages | grep -i nothing` → pull the launcher + SystemUI, then jadx + grep for
     "lucent", "Lucent", "frost", "glass", "blur", getWallpaperInfo, isLiveWallpaper, peekDrawable, getWallpaperFile.
     Also check `settings list secure/system | grep -i lucent` for a flag.
  2. Find exactly where it's gated: is the theme greyed out in settings, or enabled but drawn solid / wrongly?
  3. Fix options:
     a) Snapshot: when the wallpaper finishes its home-screen animation (LandFinish), grab the wallpaper layer
        (or have the MIUI engine render a frame) → give it to Lucent as its "static wallpaper" source. Cheap,
        works well since the Earth is mostly still on the home screen. Refresh on wallpaper switch / dark mode.
     b) Live: if Lucent already uses cross-window blur (setBackgroundBlurRadius / RenderEffect on a backdrop),
        just bypass the live-wallpaper check and let SurfaceFlinger blur in real time. Watch GPU/battery + jank.
  4. Test: home pages, widget scrolling, Search bar, app drawer, folders, the home-screen part of
     the unlock transition (no flash of solid widgets), and switching between Earth/Snow/Geometry.

## 6. HyperOS 4-style stretched clock + planet depth effect (task 19)

Goal: tall, stretched numerals on the lock screen (HyperOS 4 lets you scale the clock along two axes),
normal clock on the AOD, smooth morphing between the two, and the planet sitting IN FRONT of the digits.

  1. Find Nothing's clock: fp\jx4 AODClockCoverController + the keyguard clock (ClockRegistry / ClockProvider,
     Nothing's own clock faces). Decide: SystemUI ClockProviderPlugin (cleanest, if Nothing still uses
     the AOSP clock registry) vs an Xposed hook that swaps the view.
  2. Clock view: MiSans (free font from Xiaomi) or a variable font with wdth/wght axes → stretch vertically on the lock screen
     (2–3x height, condensed). On doze: animate back to Nothing-size digits (both AOD sizes are fine for burn-in).
     Respect the 24 h setting, the locale, and the notification stack pushing the layout.
  3. Depth effect: the planet's silhouette is a sphere → a circular mask. At the Earth's lock-screen pose, measure
     the centre/radius (screencap), then draw the clock with that circle cut out (PorterDuff CLEAR / clipOutPath)
     so the live planet shows through = the planet appears in front of the digits. No re-rendering of the planet needed.
     Per wallpaper: Earth/Snow/Geometry each need their own mask (Snow = mountain silhouette → a path from a screencap).
  4. Transitions: the mask follows the planet when it moves (lock → desk, AOD → lock), or the clock fades out during
     the movement. Tie into the signals from task 15.

## 7. HyperOS 4 fingerprint animations (task 20)

  1. Get a HyperOS 4 ROM (any Xiaomi 17 / Redmi K90 recovery or fastboot ROM, ~6–8 GB) → payload-dumper →
     system_ext → MiuiSystemUI.apk (+ check product/media and any "fod"/"gxzw" packages).
  2. Find the assets: grep jadx/apktool output for "fod", "gxzw", "fingerprint", "udfps", lottie json, webp/png frame sequences.
  3. Convert to Nothing's format: Nothing UDFPS = Lottie raw files (nt_udfps_lockscreen_fp_scanning, …).
     Lottie → drop in as-is. Frame sequences → an image-sequence Lottie (watch the size) or a hook that plays
     an AnimationDrawable or video in the UDFPS view.
  4. Deliver via RRO (preferred, like the ambient overlays: include every qualifier, --no-resource-deduping) or a hook.
  5. Check: centred on the sensor, right size, the HBM/illumination dot still works, touch / success / failure / lockout,
     on AOD and the lock screen, and in-app biometric prompts (BNP).

## 0. Speed / token rules for the PC sessions (read first)
- Run scripts/decompile-all.ps1 at session start (one full jadx of SystemUI, launcher, wallpapers in parallel) → grep on disk.
  Never run jadx --single-class again (it took 2–3 min per class).
- Build Xposed modules in the cloud: build/build.sh (javac + stubs + dx + apktool + uber-apk-signer, ~10 s).
  Keystore: not in the repo. Keep using the same one for updates (the installed module is signed with it).
  Add new stubs to aodhook2/stubs when a hook needs more Android/Xposed API.
- Push the APK to the PC with device_commit_files, then run scripts/deploy.ps1 -Apk ... (install + SystemUI restart in one call).
- Test with scripts/aodtest.ps1 -From home|lock: about 8 lines of output plus a brightness number, no screenshot images.
- Batch the device commands in each PowerShell call. Keep each call under 120 s. Filter every dumpsys/logcat with Select-String.
- Status lives in this file + the task list, so a fresh session doesn't need to re-derive it. /compact at the end of each task.
- Routine build/test loops can run on a cheaper model; switch back for reverse-engineering.

## Status
- v2 hook BUILT in the cloud (out/AOD Wallpaper Hook v2.apk), sent to Adrien to install from the phone. Not yet tested.

## 8. Parallel Sonnet subagents (Adrien's request)
Once decompile-all.ps1 has finished, fan the research/code work out to parallel subagents (Agent tool, model "sonnet"),
one per task. Each brief = its PLAN.md section + the decompile paths + "write code to /home/claude/<task>/, don't touch the device".
  - A: transitions (task 15): MIUI wallpaper state machine in $Src\earth → hook draft
  - B: Lucent (task 18): $Src\launcher + $Src\systemui → where it's gated + hook draft
  - C: clock + depth (task 19): Nothing clock code in $Src\systemui → clock view + hook draft
  - D: gravity (task 16): build\PGravitation → perf changes
  - E: HyperOS 4 fingerprint (task 20): ROM download/extract → assets converted to Lottie
Main session (me) owns the phone. Deploy and test are SERIAL (one SystemUI restart / screen toggle at a time),
using deploy.ps1 + aodtest.ps1, then the task 17 edge-case matrix at the end.
Trade-off: total tokens go up a bit (each agent starts cold), but on Sonnet the cost is similar and wall-clock time
drops a lot (5 investigations at once instead of one after another).

## Status update 22:11
- CORRECTED 22:30: v2 broke nothing; it just didn't fix the v1 bug. Planet AOD only shows when sleeping right after waking
  from AOD; locking from home OR from the lock screen gives the default AOD. Asked for: (1) wake, wait 10 s, lock test;
  (2) Vector logs "AODWP2". Customisation doc: https://claude.ai/artifact/Kbfy8NUYvj46duuYMAGzbK
- Wrap every noisy PC command in scripts/q.ps1: it returns exit code + line count + deduplicated errors/matches + a short tail,
  with long lines cut. The full log goes to root\logs\last.log, and `q.ps1 -Last -Grep x` searches it without re-running.
  (Written in the cloud, not run yet: test it on the first PC session.)
