# HyperIcons implementation notes
Source: src24/com/adrien/aodwallpaper2/HyperIcons.java (compiles; untested on device).

## Hook points (verified in decompiled launcher; names NOT obfuscated)
- com.android.launcher3.icons.FastBitmapDrawable.draw(Canvas) -> before/after hook. Stock draw = delegate.drawContent (shape-clipped bitmap at 0.92 of bounds + shadowLayer), then badge; honours `scale` (getAnimatedScale()).
- Drawable callback = com.android.launcher3.BubbleTextView (compound drawable top); NTBubbleTextView extends it. Protected field `mDisplay` (reflected): 0 workspace/hotseat, 2 folder (open), 5 taskbar, 1 all-apps, 6/7/9 search, 8 prediction, 100/101 private space.
- Only drawables whose callback is a BubbleTextView are touched (FolderIcon preview items, FloatingIconView copies, drag bitmaps -> stock look).
- Item identity: view.getTag() = ItemInfo; getTargetComponent() + public field `user`.
- Folder icon background (PreviewBackground) is already Nothing "frosted"; left untouched.

## Recipe (bounds b = icon bounds, plate = centered square size = min(b)*0.92 (aodwp_hicons_size))
1. BackgroundBlurDrawable (ViewRootImpl.createBackgroundBlurDrawable via view.getViewRootImpl), one per FastBitmapDrawable (WeakHashMap), blurRadius 25dp, cornerRadius 30% of plate, color #33ffffff, alpha=drawable alpha. Software canvas (drag) or aodwp_hicons_blur=0 -> plain #47ffffff roundrect.
2. Highlight: roundrect filled with vertical gradient (shared shader + local matrix): #59ffffff @0, #16ffffff @0.22, #00ffffff @0.5.
3. Stroke: 0.75dp, inset 0.5 stroke, gradient #99ffffff @0, #40ffffff @0.35, #2effffff @0.7, #59ffffff @1.
4. Mode 1: stock draw skipped (setResult(null)); glyph = 58% of plate, centered, white (tint key), alpha 242, faint 1dp-down shadow #40000000; badge drawn after. Mode 0 (or glyph not loaded yet): stock icon scaled to 74% of plate via canvas.scale, restored in after().
- Glyph extraction (background single thread, cached by component@user): LauncherApps.resolveActivity(...).getIcon(0) -> AdaptiveIconDrawable.getMonochrome() (white via ColorMatrix) else foreground layer (colour kept if aodwp_hicons_fg=1, else white) else full drawable at 92%. Rendered 160px over the 72/108 visible region; postInvalidate on completion.

## Keys (Settings.Global, re-read every 1s)
aodwp_hicons 1; _mode 1; _blur 1; _apps 0 (all-apps/search/prediction); _size 92; _glyph 58; _radius 30; _blur_dp 25; _plate_alpha 51; _hl_alpha 89; _stroke_alpha 153; _glyph_alpha 242; _fg 1; _shadow 1; _icon0 74; _tint -1 (ARGB).

## Test checklist
- logcat/Xposed log: "hicons: hook ok"; no "hicons: before/blur" errors.
- Home, dock, open folder show glass tiles; colour icon flashes briefly then glyph (async load).
- Blur live over MIUI Earth (move wallpaper/scroll pages); FPS with 24+ icons; try aodwp_hicons_blur=0.
- Mode 0 vs 1; apps without monochrome (foreground colour); non-adaptive/legacy icons; work-profile badge; notification dot; press-scale anim; drag icon; app launch animation (FloatingIconView shows stock icon - pop).
- Dark/light wallpaper contrast of white glyph.

## Risks
- Blur per icon cost; BackgroundBlurDrawable in page that is swiping/scaled; blur drawn at non-integer positions.
- Launch/close animations and drag use stock icon (inconsistent).
- Themed-icon (IconThemeController) bitmaps ignored in mode 1 (glyph comes from app resources).
- Glyph bitmap pending -> brief stock look; shortcuts/widgets without target component stay stock.
- Folder preview thumbnails and folder-icon background not restyled; all-apps off by default.
