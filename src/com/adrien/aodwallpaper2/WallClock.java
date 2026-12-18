package com.adrien.aodwallpaper2;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * v81: lock -> AOD the super-wallpaper way. One owner (the wallpaper surface, WallDim) draws the dim AND the AOD
 * clock on one timeline from the power press; Nothing's own clock view stays hidden until the AOD is up, then takes
 * over with a constant-coverage crossfade (same pose, same place, drawn by the same code). Scrims stay clear meanwhile.
 * Off: aodwp_wclock=0 (back to v80f).
 */
final class WallClock {
    static boolean on() { return Lucent.g("aodwp_wclock", 1) == 1 && CosClock.lockOn(); }

    private static final Object LOCK = new Object();
    private static final CosClock REC = new CosClock();
    static { REC.aodPose = true; }
    private static final Matrix TO_SCREEN = new Matrix(), BASE = new Matrix(), SI = new Matrix();
    private static float burnPx;
    static volatile boolean session, slept;
    static float burnNow() { int mod = CosClock.minuteOfDay(); return ((mod * 7) % 9 - 4) * burnPx; }

    /** Main thread, every clock frame: the session ends once the view is awake and fully out of doze again. */
    static void track(boolean awake, float dz) {
        if (!session) return;
        if (!awake) slept = true;
        else if (slept && dz <= 0.001f && phase == 0) { session = false; Hook.log("wclock: session over (awake)"); }
        if (SystemClock.uptimeMillis() - t0 > 600000 && awake) session = false;
    }
    /** How much of the 'stay where the wallpaper drew it' target to use (blends out during the wake). */
    static float pinWeight(boolean awake, float dz) {
        if (!session || Lucent.g("aodwp_wclock_pin", 0) != 1) return 0f;
        if (!awake || !slept) {
            if (phase != 0 || handDone == 0) return 1f;
            // v81i: after the handover glide from where the wallpaper drew it to Nothing's AOD layout (date above it)
            float u = (SystemClock.uptimeMillis() - handDone) / (float) Math.max(1, Lucent.g("aodwp_wclock_settle_ms", 350));
            if (u >= 1f) return 0f;
            u = Math.max(0f, u);
            return 1f - u * u * (3f - 2f * u);
        }
        return Math.max(0f, Math.min(1f, dz));
    }
    /** Screen target for pin(): undo Nothing's hidden AOD scale (91.2 % about (centre x, view top - 56)) on top of
     *  where the wallpaper drew the clock, with the current minute's burn-in drift. */
    static boolean target(View v, CosClock.St s, float dz, Matrix out) {
        float k0 = Lucent.g("aodwp_wclock_k", 1000) / 1000f;   // 1 = no extra scale (the 0.912 was the wallpaper zoom)
        float k = 1f - (1f - k0) * Math.max(0f, Math.min(1f, dz));
        float px = v.getResources().getDisplayMetrics().widthPixels / 2f;
        float py = s.pos[1] + Lucent.g("aodwp_wclock_py", -56);
        out.set(BASE);
        out.postTranslate(burnNow(), 0f);
        out.postScale(1f / k, 1f / k, px, py);
        return true;
    }
    private static float aMain = 0.86f, aRed = 0.86f, cx, cy;
    static volatile int phase;          // 0 none, 1 the wallpaper owns the clock, 2 crossfade to the view
    static volatile long t0, handAt;
    static volatile boolean locking;    // press -> wake: scrims stay clear
    private static int screenW, screenH;
    private static boolean loggedMap;
    private static OSpring bounce; private static int bK, bZ;

    /** Power press (main thread): lay out the AOD clock exactly like the view will, in screen space. */
    static void capture(final long at) {
        locking = true;
        try { probeAll(at); } catch (Throwable ignored) {}
        if (!on()) return;
        Scene.MAIN.post(new Runnable() { public void run() {
            try {
                View v = CosClock.lockView != null ? CosClock.lockView.get() : null;
                if (v == null) { Hook.log("wclock: no lock clock view yet"); return; }
                CosClock.St s = CosClock.st(v);
                float sm = s.small < 0f ? (CosClock.normal(v) ? 0f : 1f) : s.small;
                Matrix m = new Matrix();
                synchronized (LOCK) {
                    CosClock.pose(REC, v, CosClock.digits(v.getContext()), 1f, sm, s);
                    if (s.hasFollow && Lucent.g("aodwp_cos_clock_pin", 1) == 1) {
                        m.set(s.follow); m.preTranslate(s.pos[0], s.pos[1]);   // pose() just set pos to the lock-screen geometry
                    } else CosClock.screenMatrix(v, m);
                    BASE.set(m);
                    burnPx = v.getResources().getDisplayMetrics().density * Lucent.g("aodwp_cos_clock_burn", 10) / 10f;
                    m.postTranslate(burnNow(), 0f);
                    TO_SCREEN.set(m);
                    session = true; slept = false;
                    float a = Lucent.g("aodwp_cos_clock_aod_alpha", 220) / 255f;
                    aMain = a; aRed = a;
                    cx = REC.bounds.centerX(); cy = REC.bounds.centerY();
                    try {
                        android.view.WindowManager wm = (android.view.WindowManager) v.getContext().getSystemService(android.content.Context.WINDOW_SERVICE);
                        Rect r = wm.getMaximumWindowMetrics().getBounds();
                        screenW = r.width(); screenH = r.height();
                    } catch (Throwable t) {
                        android.util.DisplayMetrics dm = v.getResources().getDisplayMetrics(); screenW = dm.widthPixels; screenH = dm.heightPixels;
                    }
                    t0 = at; handAt = 0; handDone = 0; phase = 1;
                }
                Hook.log("wclock: captured AOD clock " + REC.bounds.toShortString() + " pos now " + s.pos[0] + "," + s.pos[1] + " aod " + (CosClock.aodKnown ? CosClock.aodPos[0] + "," + CosClock.aodPos[1] : "unknown") + " follow=" + s.hasFollow + " screen " + screenW + "x" + screenH);
                v.invalidate();
            } catch (Throwable t) { phase = 0; Hook.log("wclock capture: " + t); }
        } });
    }

    /** DOZE_AOD reached: hand the clock to the view a moment later. */
    static void onDoze() {
        if (phase != 1) return;
        long d = Math.max(0, Lucent.g("aodwp_wclock_hand_delay", 0));
        handAt = SystemClock.uptimeMillis() + d;
        Hook.log("wclock: DOZE_AOD -> handover in " + d + " ms");
        kick(d);
    }

    /** Wake / unlock / abort: the view is the clock again, at once. */
    static void abort(String why) {
        locking = false;
        if (phase == 0) return;
        phase = 0; handAt = 0;
        Hook.log("wclock: released (" + why + ")");
        kick(0);
    }

    private static void kick(long delay) {
        Scene.MAIN.postDelayed(new Runnable() { public void run() {
            try { View v = CosClock.lockView != null ? CosClock.lockView.get() : null; if (v != null) v.invalidate(); } catch (Throwable ignored) {}
        } }, delay);
        try { WallDim.pump(); } catch (Throwable ignored) {}
    }

    private static float x() {   // crossfade progress 0..1 (0 = all wallpaper)
        long h = handAt;
        if (h == 0) return 0f;
        float x = (SystemClock.uptimeMillis() - h) / (float) Math.max(1, Lucent.g("aodwp_wclock_hand_ms", 150));
        return x < 0f ? 0f : (x > 1f ? 1f : x);
    }

    /** Multiplier for the view's clock alpha (1 = normal). */
    static float viewMul() {
        int p = phase;
        if (p == 0) return 1f;
        if (Lucent.g("aodwp_wclock", 1) != 1) return 1f;
        if (SystemClock.uptimeMillis() - t0 > 6000) { phase = 0; return 1f; }   // safety
        float x = x();
        if (x >= 1f) { phase = 0; handDone = SystemClock.uptimeMillis(); Hook.log("wclock: handed over to the view"); kick(0); return 1f; }
        return x;
    }
    static volatile long handDone;
    static boolean busy() { return phase != 0 || (handDone != 0 && SystemClock.uptimeMillis() - handDone < Lucent.g("aodwp_wclock_settle_ms", 350) + 50); }
    static boolean animating() {
        if (phase == 0) return false;
        long now = SystemClock.uptimeMillis();
        return now - t0 < 1400 || handAt != 0;
    }

    /** WallDim's frame (wallpaper thread, engine locks held): draw the clock over the dim. */
    private static final float[] MAP = new float[3];
    static void drawOn(Canvas c, Rect surf, Object engine) {
        if (phase == 0 || Lucent.g("aodwp_wclock", 1) != 1) return;
        float x = x();
        if (x >= 1f) return;
        long now = SystemClock.uptimeMillis();
        float el = now - t0 - Lucent.g("aodwp_wclock_delay", 150);
        if (el <= 0f) return;
        float ta = el / Math.max(60, Lucent.g("aodwp_clock_fade_ms", 280));
        float e = 1f - Math.min(1f, ta), fa = 1f - e * e * e;
        int k = Lucent.g("aodwp_clock_bounce_k", 150), z = Lucent.g("aodwp_clock_bounce_z", 40);
        if (bounce == null || k != bK || z != bZ) { bounce = new OSpring(k, z / 100.0); bK = k; bZ = z; }
        float b = bounce.getInterpolation(Math.min(1f, el / Math.max(1, Lucent.g("aodwp_cos_clock_fadein_ms", 700))));
        float sx0 = Lucent.g("aodwp_clock_sx", 80) / 100f, sy0 = Lucent.g("aodwp_clock_sy", 126) / 100f;
        float gx = sx0 + (1f - sx0) * b, gy = sy0 + (1f - sy0) * b;
        // constant-coverage crossfade: 1-(1-xC)(1-wC) = C
        float wm = 1f;
        if (x > 0f) { float C = aMain; wm = Math.max(0f, (1f - (1f - C) / (1f - x * C)) / C); }
        int save = c.save();
        try {
            float sw = surf.width(), sh = surf.height();
            int W = screenW > 0 ? screenW : (int) sw, Hh = screenH > 0 ? screenH : (int) sh;
            float xo = 0.5f, yo = 0.5f;
            try { xo = XposedHelpers.getFloatField(engine, "mPendingXOffset"); } catch (Throwable ignored) {}
            try { yo = XposedHelpers.getFloatField(engine, "mPendingYOffset"); } catch (Throwable ignored) {}
            WpCrop.map(engine, surf, W, Hh, xo, yo, MAP);            // v83: only the WM's wallpaper crop is on screen
            float sc = MAP[0], ox = MAP[1], oy = MAP[2];
            if (!loggedMap) { loggedMap = true; Hook.log("wclock map: surface " + surf.toShortString() + " screen " + W + "x" + Hh + " sc=" + sc + " off=" + xo + "," + yo + " -> " + ox + "," + oy); }
            c.scale(1f / sc, 1f / sc);
            c.translate(ox, oy);
            // v81f: WindowManager shows the wallpaper zoomed: scale = lerp(1, config_wallpaperMaxScale, 1 - zoom) about the
            // display centre (WallpaperController.zoomOutToScale). Undo it so the clock lands on its real screen spot.
            float zoom = 0f;
            try { zoom = XposedHelpers.getFloatField(engine, "mZoom"); } catch (Throwable ignored) {}
            float ws = 1f + (maxScale() - 1f) * (1f - Math.max(0f, Math.min(1f, zoom)));
            if (Math.abs(ws - lastWs) > 0.002f) { lastWs = ws; Hook.log("wclock wallpaper zoom " + zoom + " -> scale " + ws); }
            if (ws > 0.5f && ws != 1f) c.scale(1f / ws, 1f / ws, W / 2f, Hh / 2f);
            synchronized (LOCK) {
                c.concat(TO_SCREEN);
                c.scale(gx, gy, cx, cy);
                if (!drawLit(c, fa * wm)) REC.draw(c, aMain * fa * wm, aRed * fa * wm);
            }
        } finally { c.restoreToCount(save); }
    }

    // ---------------------------------------------------------------- v82: scene lighting on the wallpaper clock
    private static final android.graphics.RenderNode LIT = new android.graphics.RenderNode("aodwp-wclock-lit");
    private static final float[] LBOX = new float[4], LPOS = new float[2];
    private static boolean litErr;
    /** Draws REC through SceneLight's shader, like ClockFx does for the view clock. Caller holds LOCK, canvas in view coords. */
    private static boolean drawLit(Canvas c, float alpha) {
        if (litErr || !SceneLight.on() || !c.isHardwareAccelerated()) return false;
        try {
            float dp = android.content.res.Resources.getSystem().getDisplayMetrics().density;
            android.graphics.RectF b = REC.bounds;
            float m2 = SceneLight.shadowOff(dp) * 1.8f + 6 * dp;
            int cl = (int) Math.floor(b.left - m2), ct = (int) Math.floor(b.top - m2), cr = (int) Math.ceil(b.right + m2), cb = (int) Math.ceil(b.bottom + m2);
            LPOS[0] = 0f; LPOS[1] = 0f; TO_SCREEN.mapPoints(LPOS);     // view origin on screen
            LBOX[0] = b.left - cl; LBOX[1] = b.top - ct; LBOX[2] = b.right - cl; LBOX[3] = b.bottom - ct;
            android.graphics.RuntimeShader ls = SceneLight.effectWp(dp, cl, ct, LPOS, LBOX);
            if (ls == null) return false;
            LIT.setPosition(cl, ct, cr, cb);
            android.graphics.RecordingCanvas rc = LIT.beginRecording();
            try { rc.translate(-cl, -ct); REC.draw(rc, aMain, aRed); } finally { LIT.endRecording(); }
            LIT.setRenderEffect(android.graphics.RenderEffect.createRuntimeShaderEffect(ls, "content"));
            LIT.setAlpha(Math.max(0f, Math.min(1f, alpha)));
            c.drawRenderNode(LIT);
            return true;
        } catch (Throwable t) { litErr = true; Hook.log("wclock scene light: " + t); return false; }
    }

    // ---------------------------------------------------------------- scrims stay clear while we own the lock
    private static final java.util.WeakHashMap<View, String> NAMES = new java.util.WeakHashMap<>();
    private static final java.util.WeakHashMap<View, Float> LAST = new java.util.WeakHashMap<>();
    /** v81e: Nothing's Compose burn-in (BurnInModifiersKt.burnInAware: graphicsLayer translationY + clock-only scale)
     *  moved/scaled our clock on the AOD, invisible to View matrices. Neutralised for the clock element only. */
    static void installBurnIn(ClassLoader cl) {
        try {
            Class<?> k = XposedHelpers.findClass("com.android.systemui.keyguard.ui.composable.modifier.BurnInModifiersKt", cl);
            XposedBridge.hookAllMethods(k, "burnInAware$lambda$0", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args.length < 3 || !Boolean.TRUE.equals(p.args[0])) return;
                        if (!CosClock.lockOn() || Lucent.g("aodwp_cos_clock_noburn", 1) != 1) return;
                        Object sc = p.args[2];
                        XposedHelpers.callMethod(sc, "setTranslationY", 0f);
                        XposedHelpers.callMethod(sc, "setScaleX", 1f);
                        XposedHelpers.callMethod(sc, "setScaleY", 1f);
                    } catch (Throwable t) { if (!burnLogged) { burnLogged = true; Hook.log("wclock burnin: " + t); } }
                }
            });
            Hook.log("wclock: compose burn-in hook ok");
        } catch (Throwable t) { Hook.log("wclock burnin hook: " + t); }
    }
    private static boolean burnLogged;
    // ---- v81g debug: who darkens the screen after the press (aodwp_wclock_probe=1)
    static void probeAll(final long at) {
        if (Lucent.g("aodwp_wclock_probe", 0) != 1) return;
        int[] ds = {700, 1000};
        for (final int d : ds) Scene.MAIN.postDelayed(new Runnable() { public void run() { probe("+" + d); } }, Math.max(0, at + d - SystemClock.uptimeMillis()));
    }
    static void probe(String tag) {
        try {
            Object g = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null);
            java.util.List<?> roots = (java.util.List<?>) XposedHelpers.getObjectField(g, "mRoots");
            StringBuilder sb = new StringBuilder();
            for (Object r : roots) {
                View v = (View) XposedHelpers.callMethod(r, "getView");
                if (v == null) continue;
                walk(v, sb, 0, 1f);
            }
            Hook.log("probe " + tag + ": " + sb);
        } catch (Throwable t) { Hook.log("probe: " + t); }
    }
    private static void walk(View v, StringBuilder sb, int depth, float pa) {
        if (v.getVisibility() != View.VISIBLE || depth > 40) return;
        float a = pa * v.getAlpha();
        if (a < 0.01f) return;
        String n = v.getClass().getName();
        boolean big = v.getWidth() >= 1000 && v.getHeight() >= 2000;
        String extra = "";
        try { android.graphics.drawable.Drawable bg = v.getBackground(); if (bg instanceof android.graphics.drawable.ColorDrawable) extra = " bg=" + Integer.toHexString(((android.graphics.drawable.ColorDrawable) bg).getColor()); } catch (Throwable ignored) {}
        big = v.getWidth() >= 900 && v.getHeight() >= 1200;
        if (big) {
            String id = ""; try { id = v.getResources().getResourceEntryName(v.getId()); } catch (Throwable ignored) {}
            String more = "";
            try { if (n.contains("LightReveal")) more = " reveal=" + XposedHelpers.callMethod(v, "getRevealAmount"); } catch (Throwable ignored) {}
            try { if (n.contains("ScrimView")) more = " va=" + XposedHelpers.callMethod(v, "getViewAlpha") + " tint=" + Integer.toHexString((Integer) XposedHelpers.callMethod(v, "getTint")); } catch (Throwable ignored) {}
            int[] lo = new int[2]; try { v.getLocationOnScreen(lo); } catch (Throwable ignored) {}
            sb.append(" | ").append(depth).append(' ').append(n.substring(n.lastIndexOf('.') + 1)).append('/').append(id).append(' ').append(lo[1]).append('+').append(v.getHeight()).append(" a=").append(String.format("%.2f", a)).append(extra).append(more);
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) walk(vg.getChildAt(i), sb, depth + 1, a);
        }
    }
    private static float maxS = -1f, lastWs = 1f;
    static float maxScale() {
        if (maxS > 0f) return maxS;
        float m = 1.1f;
        try {
            android.content.res.Resources r = android.content.res.Resources.getSystem();
            int id = r.getIdentifier("config_wallpaperMaxScale", "dimen", "android");
            if (id != 0) m = r.getFloat(id);
        } catch (Throwable ignored) {}
        if (!(m >= 1f && m < 2f)) m = 1.1f;
        maxS = m; Hook.log("wclock: config_wallpaperMaxScale " + m);
        return m;
    }

    /** v81g: Nothing's AOD darkening is AOSP's LightRevealScrim (view alpha 0.4, revealAmount 1 -> 0 just after
     *  DOZE_AOD: a sudden 40 % drop). After a lock from home the wallpaper dim already includes it: keep it revealed. */
    static void installReveal(ClassLoader cl) {
        try {
            Class<?> k = XposedHelpers.findClass("com.android.systemui.statusbar.LightRevealScrim", cl);
            XposedBridge.hookAllMethods(k, "setRevealAmount", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args.length != 1 || !(p.args[0] instanceof Float)) return;
                        if ((session || locking) && WallDim.handles() && Lucent.g("aodwp_wclock_noreveal", 1) == 1) p.args[0] = 1f;
                    } catch (Throwable ignored) {}
                }
            });
            Hook.log("wclock: reveal hook ok");
        } catch (Throwable t) { Hook.log("wclock reveal hook: " + t); }
    }

    /** v81k: the clock keeps its lock-screen place on the AOD, so the date (KeyguardSliceView) must too: Nothing's
     *  AOD layout moves it down onto the clock. While dozing it is translated back to where it sat on the lock screen. */
    static void installDate(ClassLoader cl) {
        try {
            Class<?> k = XposedHelpers.findClass("com.android.keyguard.KeyguardSliceView", cl);
            XposedBridge.hookAllMethods(k, "onAttachedToWindow", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    final View v = (View) p.thisObject;
                    if (v.getTag(0x7f0aa081) != null) return;
                    final float[] st = new float[3];   // restY, applied translation, have rest
                    android.view.ViewTreeObserver.OnPreDrawListener l = new android.view.ViewTreeObserver.OnPreDrawListener() {
                        @Override public boolean onPreDraw() {
                            try { date(v, st); } catch (Throwable t) { }
                            return true;
                        }
                    };
                    v.getViewTreeObserver().addOnPreDrawListener(l);
                    v.setTag(0x7f0aa081, l);
                }
            });
            Hook.log("wclock: date hook ok");
        } catch (Throwable t) { Hook.log("wclock date hook: " + t); }
    }
    private static final int[] DLOC = new int[2];
    private static void date(View v, float[] st) {
        boolean on = CosClock.lockOn() && Lucent.g("aodwp_cos_clock_noburn", 1) == 1 && Lucent.g("aodwp_date_fix", 1) == 1;
        float dz = CosClock.pinRaw;
        v.getLocationOnScreen(DLOC);
        float base = DLOC[1] - st[1];                         // where it would be without our translation
        float mine = st[1];
        if (!on || (dz <= 0.001f && CosClock.pinAwake)) {
            if (on && CosClock.alphaChain(v) > 0.99f && v.isShown()) { st[0] = base; st[2] = 1f; }   // learn at rest on the lock screen
            if (mine != 0f) { v.setTranslationY(v.getTranslationY() - mine); st[1] = 0f; }
            return;
        }
        if (st[2] == 0f) return;
        float want = st[0] - base;
        if (Math.abs(want - mine) > 0.5f) { v.setTranslationY(v.getTranslationY() - mine + want); st[1] = want; }
    }

    /** v81l: LockscreenBehindScrimViewModel.getAlpha() = composite(AodDimInteractor dim, LOCKSCREEN_WALLPAPER_DIM_AMOUNT 0.2):
     *  a Compose scrim that steps in at the real sleep (-20 % in one frame). After a lock from home the wallpaper dim
     *  already includes it (aodwp_walldim_bright 26 = 33 % x 0.8): keep it clear until the phone is woken. */
    static void installBehindScrim(ClassLoader cl) {
        try {
            Class<?> k = XposedHelpers.findClass("com.android.systemui.keyguard.ui.viewmodel.LockscreenBehindScrimViewModel", cl);
            XposedBridge.hookAllMethods(k, "getAlpha", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (Lucent.g("aodwp_wclock_behind", 1) != 1 || !WallDim.handles()) return;
                        boolean woke = slept && CosClock.pinAwake;
                        if ((session || locking) && !woke) p.setResult(0f);
                    } catch (Throwable ignored) {}
                }
            });
            Hook.log("wclock: behind-scrim hook ok");
        } catch (Throwable t) { Hook.log("wclock behind hook: " + t); }
    }

    static void installScrim(ClassLoader cl) {
        try {
            Class<?> sv = XposedHelpers.findClass("com.android.systemui.scrim.ScrimView", cl);
            XposedBridge.hookAllMethods(sv, "setViewAlpha", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args.length != 1 || !(p.args[0] instanceof Float)) return;
                        View v = (View) p.thisObject;
                        String n = NAMES.get(v);
                        if (n == null) { try { n = v.getResources().getResourceEntryName(v.getId()); } catch (Throwable t) { n = "?"; } NAMES.put(v, n); }
                        float a = (Float) p.args[0];
                        boolean own = locking && Lucent.g("aodwp_wclock_scrims", 1) == 1 && WallDim.handles() && !"scrim_in_front".equals(n);
                        Float last = LAST.get(v);
                        if (locking && (last == null || Math.abs(last - a) > 0.02f)) {
                            LAST.put(v, a);
                            Hook.log("wclock scrim " + n + " " + String.format("%.2f", a) + (own ? " -> 0" : "") + " (+" + (SystemClock.uptimeMillis() - t0) + ")");
                        }
                        if (own) p.args[0] = 0f;
                    } catch (Throwable ignored) {}
                }
            });
            Hook.log("wclock scrim hook ok");
        } catch (Throwable t) { Hook.log("wclock scrim hook: " + t); }
    }
}
