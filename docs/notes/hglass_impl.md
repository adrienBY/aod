# HyperGlass implementation (src24/.../HyperGlass.java)

## Choice
Take over, do not stack. Nothing cards/folders already paint via FrostedBackdropDrawable.draw (Lucent replaces it with a BackgroundBlurDrawable only for non-Atmosphere wallpapers). HyperGlass hooks the same draw() at XCallback.priority=10000 (set reflectively, stubs lack the ctor) and setResult(null) when it draws, so Lucent's hook is skipped: one blur per surface. Third-party widgets (no frosted drawable) get a wrapped host background. Cards are NOT LauncherAppWidgetHostView (NavigableCardWidgetHostView -> FrostedCardWidgetHostView), so no overlap.
If priority fails (see log "glass prio"), Lucent may win; fix: in Lucent.hookDraw start with `if (HyperGlass.on()) return;`.

## Hook points (verified in decomp; launcher3 names are not obfuscated)
- com.android.launcher3.widget.LauncherAppWidgetHostView: onAttachedToWindow(), onLayout(boolean,int,int,int,int) after -> ensure(): if tag class endsWith LauncherAppWidgetInfo, view.setBackground(GlassBg(orig focus bg)). GlassBg extends DrawableWrapper; draws glass then inner. State lives in the drawable (no map). Toggling key off just skips glass.
- BaseLauncherAppWidgetHostView private enforceRoundedCorners()/resetRoundedCorners() after -> set outline round rect 20dp + clipToOutline (aodwp_hglass_clip).
- com.nothing.commBase.frosted.stdview.FrostedBackdropDrawable.draw(Canvas) before (fields clipRadius, paint). View found via callback chain; kind: ancestor class name contains "Folder" -> folder; contains "CardWidgetHostView" -> widget; non-View callback (PreviewBackground$1) -> folder icon, view = this$0.mInvalidateDelegate; null callback while com.nothing.launcher.folder.j.draw is on stack -> open folder panel (view = j.f21316n). Other frosted views untouched unless aodwp_hglass_other=1. WeakHashMap<Drawable,St> holds per-drawable blur.
- com.nothing.launcher.folder.j.draw(Canvas) marker (obfuscated; field f21316n); Launcher.onResume -> cache ViewRootImpl fallback.
- Blur: view.getViewRootImpl().createBackgroundBlurDrawable(); setBlurRadius(int px)/setCornerRadius(float)/setColor(int); setAlpha from view alpha (widgets) or drawable paint alpha (frosted).

## Layer recipe
Blur radius 50dp (folders 30dp), corner 20dp (folders: drawable clipRadius, capped at half min side). Blur colour = SRC_OVER composition of the HyperOS stack with alpha scale:
- widget day: {66e6e6e6, 99ffffff} x70% -> ~#94f8f8f8 (LAB #99c7e000 and linear-light modes not reproducible: cross-window blur only composites SRC_OVER).
- widget night: {66c8c8cc, 99f0f0f4, 30000010} x70%.
- folder day: {e6747474, 99525252, 33d1d1d1} x55% -> ~#b2515151; folder night: {66777777, 33747474, 33000000} x100% -> ~#9d505050.
Then in-app overlays: top highlight gradient white 0x38 (folder 0x22) -> 0 over top 55%; 1dp inner stroke white 0x66 top -> 0x14 bottom. No blur support (or non-HW canvas): solid #d9ffffff / #d91a1a1b (folder: tint alpha>=0xcc).

## Keys (Settings.Global int)
aodwp_hglass 1; _radius 50 (dp); _corner 20; _wa 70 (% widget tint alpha); _fa 55; _fradius 30; _stroke 1; _hilite 1; _clip 1; _widgets 1; _cards 1; _folder 1; _other 0; _dark 1; _tint ARGB override (-1 off).

## Test checklist
1. log "glass hooks ok", "glass drawing kind=0 blurred=true" (third-party widget), kind=1 (folder).
2. Third-party widget on home: frosted rounded 20dp, wallpaper (Unity) moves live behind it; widget content clipped to 20dp.
3. Nothing card: single blur only (no double frost); same look as other widgets.
4. Folder icon (circle/squircle) and open folder panel glass; open/close animation follows bounds.
5. Resize widget, swipe pages, drag (alpha fades), toggle night mode, toggle aodwp_hglass 0 (reverts, Lucent resumes).
6. Battery saver / cross-window blur off -> solid fallback.

## Risks
- Blur radius semantics (dp vs Xiaomi) need visual tuning; Android BackgroundBlurDrawable ignores canvas clipPath, so folder icon relies on cornerRadius (non-circle squircle shapes approximate).
- Third-party widgets that paint their own opaque background cover the glass (HyperOS needs provider opt-in; stripping inner bg not implemented).
- Drag previews / widget picker host views with LauncherAppWidgetInfo tag also get glass.
- Several VRIs (popups): uses view's VRI, fallback last known one for panel.
- obfuscated j/f21316n breaks on launcher update (caught; panel then falls back to Lucent/original).
- Blur drawn with view parent alpha animations not tracked beyond own alpha.
