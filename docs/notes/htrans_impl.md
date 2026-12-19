# HyperTrans.java - implementation notes

File: src24/com/adrien/aodwallpaper2/HyperTrans.java (install(cl) called from Hook.java in the launcher). Compiles clean.
Nothing launcher classes are mostly NOT obfuscated (only the async spring engine o8.*). Verified against decompile in root\shots\study_trans\.

## Hook points
1. com.android.quickstep.util.RectFSpringAnim.start(Context, DeviceProfile, PointF) afterHook - sync anim. Reads fields mAnimDirection (1=open, -1=close), mTargetRect, mRectXSpring, mRectYSpring, mRectScaleAnim (androidx SpringAnimation) and rewrites getSpring().setStiffness/setDampingRatio. Velocity handoff is stock (pointF*1000 start velocity).
2. o8.j (final, extends RectFSpringAnim, async variant used by configAsyncLaunchSpringAnim = the main icon-launch path, and configAsyncSpringWindowCloseAnim) private u(Context, PointF) afterHook. Springs are o8.m objects in fields f29728d (centerX), f29729e (Y/tracked edge), f29730f (scale progress). o8.m.j(float)=stiffness, o8.m.d(float)=damping ratio. OBFUSCATED names: will break on other launcher versions (caught, logged "o8.j.u NOT FOUND").
   - OPEN: x, y, scale all (damp 1.1, resp 0.3). CLOSE: x,y damping lerp .95->.82 by icon y/screen height, resp .45->.50; scale damping .9, resp .45->.475. stiffness=(2pi/resp)^2 / animator duration scale (same as k9.k.b).
3. SpringAnimRunner.getWindowAlpha(float) afterHook (mode field: 0 opening, 1 closing). Maps window-rect progress p to the alpha spring (1.0, 0.3 open / 1.0, 0.45 close) via a precomputed table (time-parametrised both springs, inverted on p). Open: window alpha reaches ~.95 at p~.7. Close: 1-alpha.
4. QuickstepTransitionManager.getLauncherContentAnimator(boolean opening,int,boolean,AnimationResult) afterHook: for each ObjectAnimator "scale" child on workspace/hotseat/qsb views: values -> cur..0.95 (open) / 0.95..1 (close), interpolator = analytic spring (1.0, .35) step response, duration = settle time. Adds View.ALPHA animators (open cur->0, close ->1) with same spring. All-apps ("HiddenApps") page left stock.
   Safety: hidden views tracked weakly; Launcher.onResume hook posts +1.5 s, if no content animator running and ended >1.2 s ago, restores alpha=1/scale=1.
5. WallpaperManager.setWallpaperZoomOut(IBinder,float) beforeHook: swallows the depth controller's value and drives it via own Choreographer spring (damping 1.05, response 0.6 when increasing, 0.7 when decreasing), calling the original via XposedBridge.invokeOriginalMethod (bypasses hooks). First call passes through.
6. BaseDepthControllerImpl constructors afterHook: sets final field mMaxBlurRadius to aodwp_ht_blur_dp dp (default 36 dp ~ 99 px at 2.75 density) = "120 MIUI units". Blur timing still follows launcher's own depth animation.
7. Launcher.onResume (safety only).

## Settings.Global int keys (all optional)
aodwp_htrans (1) master | aodwp_ht_open_resp ms (300) | aodwp_ht_open_damp x100 (110) | aodwp_ht_open_alpha ms (300) | aodwp_ht_close_resp ms (450) | aodwp_ht_close_damp_top (95) | aodwp_ht_close_damp_bot (82) | aodwp_ht_close_scale_damp (90) | aodwp_ht_close_alpha ms (450) | aodwp_ht_alpha (1) window alpha mapping | aodwp_ht_home (1) content scale/alpha | aodwp_ht_homealpha (1) | aodwp_ht_home_resp ms (350) | aodwp_ht_home_scale % (95) | aodwp_ht_zoom (1) | aodwp_ht_zoom_in ms (600) | aodwp_ht_zoom_out ms (700) | aodwp_ht_zoom_damp x100 (105) | aodwp_ht_blur_dp (36, 0=off). Cached 400 ms; springs are read at animation start; blur radius at depth-controller construction (needs launcher restart).

## Test / look for (log tag "AODWP24: HyperTrans:")
- Logs on launcher start: "hooked RectFSpringAnim.start", "hooked o8.j.u", "hooked SpringAnimRunner.getWindowAlpha", "hooked ...getLauncherContentAnimator", "hooked WallpaperManager.setWallpaperZoomOut", "max blur radius A -> B px". Any "NOT FOUND"/exception lines = that feature is off.
- On first launch/close: "tuned springs dir=1|-1 async=true|false".
- Open: no overshoot, ~350-450 ms, window fades in fast, home shrinks to .95 and fades. Close via gesture/back: slight bounce on position, home grows back.
- Return to home after app closes by other means: home must not stay transparent (safety restore).

## Known risks / limits
- Scale (W/H) spring has setMaxValue(1.0) and onUpdate clamps progress at 1, so W/H "bounce" is invisible; only x/y bounce (damping .82-.95). Overshoot of W/H would need replacing onUpdate.
- Radius stays stock (linear in progress from icon radius to window radius), not diagonal-ratio spring.
- Wallpaper zoom: Android zoomOut semantic (1 = zoomed OUT) is opposite of HyperOS' zoom-in (1.14); only timing is HyperOS-like. Unity live wallpaper may ignore zoom. Smoothing adds latency on top of depth animation already applied by launcher.
- Blur: only max radius changed; depth/blur is driven by launcher state depth, may not be engaged at all during remote-animation app launch (no depth hook in QuickstepTransitionManager).
- Swipe-up-to-home finger tracking phase (AbsSwipeUpHandler) is not changed except the release springs (same RectFSpringAnim.start) and window alpha; the home content during the gesture is stock.
- Alpha on workspace/hotseat views may fight other alpha writers (states/Home unlock fade); disable with aodwp_ht_homealpha=0.
- Per-frame getWindowAlpha hook uses cached Settings reads (400 ms).
