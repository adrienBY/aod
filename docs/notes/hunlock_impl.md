# HyperOS 3.1 home unlock/lock animation - findings and port

## HyperOS source (com.miui.home.launcher.compat / launcher.util / common)
- UserPresentAnimationCompatPhone (+ Base, Complex), launcher.util.CameraLite, common.animate.SpringAnimator,
  launcher.common.UnlockAnimationStateMachine (trigger: onStop/screen off -> setPrepare -> prepareAnimationForUnlock;
  onWindowFocus/onResume/display on -> showPresent()).
- NOT a whole-launcher scale. Per-item pseudo-3D "fly-in": every child of the current CellLayout, hotseat children,
  search bar, page indicator is a separate spring. All start together (no stagger delay; delay ratio ctor args unused);
  the stagger look comes from per-item z depth.
- Camera (CameraLite): FOV_X 120 deg, camDis = (W/2)/tan(60deg) (~0.289 W). Pivot = (W/2, H/3).
  projection: k = camDis/(z+camDis); translation = d*k - d (d = item centre minus pivot); scale = k.
- Item depth: z0 = -(mult*(e-1)*(dist+0.5)/n)*2, dist = distance px to pivot, mult 4 (3 for SearchBar),
  n = int(sqrt(cellsX^2+cellsY^2)), cellsY = gridY+1 (+1 with search bar). minDis = min over items of
  max((-z0-camDis)+distW(2|dx|), (-z0-camDis)+distH(2|dy|)); start z' = z0 + minDis, end z = 0.
  So items start NEAR the camera (very large, spread outward) and shrink/converge to place.
- Spring: SpringAnimator x:0->1 value = z' -> 0, mass 1, damping/response: high refresh (0.85, 0.60), else (0.90, 0.45),
  fold large screen (0.85,0.55)/(0.9,0.40). stiffness=(2pi/response)^2. minVisibleChange 1e-4.
- Alpha = clamp(map(z, -camDis, -0.15*camDis, 0, 1)). Blur (RenderEffect.createBlurEffect r,r,CLAMP, only if
  isThreeLayerBlurSupported): r = floorDiv(int((1-alpha)*10dp), 3)*3 px, set only when r changes, null at 0.
  Non-high-end devices get hardware layer during anim. endAnimation: cancel, setRenderEffect(null), reset transforms.
- LOCK: HyperOS plays NO visible home-out. On screen off it only "prepares" (items placed in the start pose: tiny
  alpha 0 etc.) so the unlock can start. The disappearing is the wallpaper's job.

## Implementation (HyperUnlock.java)
- Items = children of every on-screen ShortcutAndWidgetContainer (workspace page + hotseat, folders if open). If none
  found, returns false (Home falls back to the old decor scale). Root decor is reset to scale 1/alpha 1/no effect.
- Same math as above (own CameraLite port, analytic spring via ValueAnimator, settle at |1-x|<0.002, <=2 s).
  Pivot (W/2,H/3), grid cells assumed 4x7. End state: all items reset (scale 1, alpha 1, translation 0, no RenderEffect).
- in(): prepare (reset items, measure), set start pose immediately, run spring.
- out() (my addition, HyperOS has none): reverse flight, 380 ms ease-out cubic, ends in the hidden start pose;
  next in() (or Home.restoreIfStuck -> in()) restores it. Cancels any running animation first.
- Tuning keys (Settings.Global via Lucent.g): aodwp_hunlock(1), aodwp_hu_damp(85 = 0.85), aodwp_hu_resp(60 = 0.60 s),
  aodwp_hu_delay(0 ms), aodwp_hu_out_ms(380), aodwp_hu_blur_dp(10), aodwp_hu_fov(120), aodwp_hu_zmul(100 = 1.0x depth).

## Test notes
- Compiles with javac --release 8. Untested on device.
- If items look too huge/short, raise aodwp_hu_zmul or lower fov; if too slow, aodwp_hu_resp 45, damp 90.
- If the wallpaper zoom finishes earlier, use aodwp_hu_delay (ms) so items stay hidden then appear.
- Item class name match is "ShortcutAndWidgetContainer" (Launcher3); verify on com.nothing.launcher (log shows
  "home in (hyper)" only when items were found, else fallback).
