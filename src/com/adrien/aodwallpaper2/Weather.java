package com.adrien.aodwallpaper2;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.util.ArrayList;
import java.util.Random;

/**
 * v85: weather on the lock and home screens (port of the "Weather overlay drafts" canvas).
 * Two plain Views per screen: a back layer under the UI (far flakes / far rain) and a front layer above it.
 * Every clock digit, notification, shortcut, icon, folder and widget is rasterised into a 2 dp cell mask;
 * flakes settle on it as shaded snow banks, drops splash, bead up, slide off and drip. Glass mode draws
 * drops on the screen that refract the wallpaper and icons, and clear a fog layer as they run.
 * Settings (Settings.Global): aodwp_wx 0 off / 1 snow / 2 rain / 3 rain on glass, aodwp_wx_where bit 1 lock,
 * bit 2 home, aodwp_wx_amt 5..100, aodwp_wx_wind -50..50, aodwp_wx_pile 0/1, aodwp_wx_depth 0/1.
 * Units: everything simulates in dp, like the draft (the canvas is scaled by the density).
 */
final class Weather {
    static final int LOCK = 1, HOME = 2;
    static int g(String k, int d) { return Lucent.g(k, d); }
    static int mode() { int m = g("aodwp_wx", 0); return m >= 0 && m <= 3 ? m : 0; }
    static boolean on(int bit) { return mode() != 0 && (g("aodwp_wx_where", 3) & bit) != 0; }
    static boolean logged;
    static void log(String s) { try { Hook.log("wx: " + s); } catch (Throwable ignored) {} }

    // ================================================================ lock screen (SystemUI)
    static Layer lockF, lockB;
    /** StatusBarState: 0 SHADE (unlocked), 1 KEYGUARD, 2 SHADE_LOCKED (shade/control centre pulled on the lock screen). */
    static volatile int barState = 1;
    /** Shade panel expansion: on the lock screen it drops from 1 as you swipe up to unlock. */
    static volatile float panelFrac = 1f; static volatile boolean panelExp = true, panelTrack;
    static long lastStateLog;

    static void installLock(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod("com.android.systemui.statusbar.StatusBarStateControllerImpl", cl, "setState", int.class, boolean.class, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try { barState = (Integer) XposedHelpers.callMethod(p.thisObject, "getState"); } catch (Throwable t) { barState = (Integer) p.args[0]; }
                    if (lockF != null) lockF.kick();
                    if (mode() != 0) log("bar state " + barState);
                }
            });
        } catch (Throwable t) { log("hook bar state: " + t); }
        try {
            XposedHelpers.findAndHookMethod("com.android.systemui.shade.ShadeExpansionStateManager", cl, "onPanelExpansionChanged", float.class, boolean.class, boolean.class, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    float f = (Float) p.args[0];
                    if (Float.isNaN(f)) return;
                    panelFrac = f; panelExp = (Boolean) p.args[1]; panelTrack = (Boolean) p.args[2];
                    long now = SystemClock.uptimeMillis();
                    if (mode() != 0 && now - lastStateLog > 400) { lastStateLog = now; log("panel f=" + f + " exp=" + panelExp + " track=" + panelTrack + " bar=" + barState); }
                }
            });
        } catch (Throwable t) { log("hook panel: " + t); }
        try {   // Nothing's SystemUI runs the scene container: its SceneInteractor says what is really on screen
            de.robv.android.xposed.XposedBridge.hookAllConstructors(XposedHelpers.findClass("com.android.systemui.scene.domain.interactor.SceneInteractor", cl), new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) { sceneI = p.thisObject; log("scene interactor ok"); }
            });
        } catch (Throwable t) { log("hook scene: " + t); }
        try {   // v91: the finger on the lock screen is an umbrella and a wiper
            de.robv.android.xposed.XposedBridge.hookAllMethods(XposedHelpers.findClass("com.android.systemui.shade.NotificationShadeWindowView", cl), "dispatchTouchEvent", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) { if (p.args.length > 0 && p.args[0] instanceof MotionEvent) touch(LOCK, (MotionEvent) p.args[0]); }
            });
        } catch (Throwable t) { log("hook lock touch: " + t); }
        log("lock hooks ok");
    }

    // ================================================================ touch (v91)
    static final float[] TX = new float[3], TY = new float[3]; static final boolean[] TD = new boolean[3];
    static void touch(int bit, MotionEvent e) {
        try {
            if (mode() != 2) { TD[bit] = false; return; }
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) TD[bit] = false;
            else { TD[bit] = true; TX[bit] = e.getRawX(); TY[bit] = e.getRawY(); }
        } catch (Throwable ignored) {}
    }

    // ---------------------------------------------------------------- scene container state
    static volatile Object sceneI;
    /** Lower-case names: settled scene, what it is moving to (or ""), progress of that move, and any overlays. */
    static String scFrom = "", scTo = "", scOver = ""; static float scProg; static boolean scKnown; static long scAt; static String scLogged = "";
    static String keyName(Object k) {
        if (k == null) return "";
        try { Object n = XposedHelpers.callMethod(k, "getDebugName"); if (n != null) return n.toString().toLowerCase(); } catch (Throwable ignored) {}
        return k.toString().toLowerCase();
    }
    static void readScene() {
        long now = SystemClock.uptimeMillis();
        if (now - scAt < 30) return;
        scAt = now;
        Object si = sceneI;
        if (si == null) { scKnown = false; return; }
        try {
            Object cur = XposedHelpers.callMethod(XposedHelpers.callMethod(si, "getCurrentScene"), "getValue");
            String from = keyName(cur), to = ""; float prog = 0f;
            Object ts = XposedHelpers.callMethod(si, "getTransitionState");
            try {
                Object f = XposedHelpers.callMethod(ts, "getFromContent"), t = XposedHelpers.callMethod(ts, "getToContent");
                prog = (Float) XposedHelpers.callMethod(ts, "getProgress");
                from = keyName(f); to = keyName(t);
                if (Float.isNaN(prog)) prog = 0f;
            } catch (Throwable notMoving) {}
            StringBuilder ov = new StringBuilder();
            try {
                Object o = XposedHelpers.callMethod(XposedHelpers.callMethod(si, "getCurrentOverlays"), "getValue");
                if (o instanceof java.util.Collection) for (Object k : (java.util.Collection<?>) o) ov.append(keyName(k)).append(' ');
            } catch (Throwable ignored) {}
            scFrom = from; scTo = to; scProg = Math.max(0f, Math.min(1f, prog)); scOver = ov.toString(); scKnown = true;
            String s = from + (to.isEmpty() ? "" : " -> " + to) + (scOver.isEmpty() ? "" : " + " + scOver.trim());
            if (!s.equals(scLogged) && mode() != 0) { scLogged = s; log("scene " + s); }
        } catch (Throwable t) { scKnown = false; if (!"err".equals(scLogged)) { scLogged = "err"; log("scene read: " + t); } }
    }
    /** How much the bare lock screen (clock, corner buttons) is on screen, 0..1. */
    static float lockUiAmount() {
        readScene();
        if (!scKnown) return barState == 1 && !(panelExp && panelFrac > 0.05f) ? 1f : 0f;
        if (!scOver.isEmpty()) return 0f;
        boolean f = scFrom.contains("lockscreen"), t = scTo.contains("lockscreen");
        if (scTo.isEmpty()) return f ? 1f : 0f;
        return (f ? 1f - scProg : 0f) + (t ? scProg : 0f);
    }
    /** True while the shade / quick settings (Compose) are what's on screen. */
    static boolean shadeUp() {
        readScene();
        if (!scKnown) return barState == 2 || (panelExp && panelFrac > 0.05f);
        String all = scFrom + " " + scTo + " " + scOver;
        return all.contains("shade") || all.contains("quick");
    }
    static java.lang.ref.WeakReference<View> lockClock;
    static long lockTry;

    /** From the lock clock's onDraw: attach the layers to the keyguard root once, then keep them running. */
    static void lock(View clock) {
        if (lockClock == null || lockClock.get() != clock) lockClock = new java.lang.ref.WeakReference<>(clock);
        if (mode() == 0) return;
        if (lockF != null && lockF.isAttachedToWindow() && lockF.getParent() != null) { lockF.kick(); return; }
        long now = SystemClock.uptimeMillis();
        if (now - lockTry < 2000) return;
        lockTry = now;
        ViewGroup root = keyguardRoot(clock);
        if (root == null) { log("no keyguard root"); return; }
        try {
            detach(lockF); detach(lockB);
            Layer b = new Layer(root.getContext(), false, LOCK), f = new Layer(root.getContext(), true, LOCK);
            b.peer = f; f.peer = b;
            root.addView(b, 0, new ViewGroup.LayoutParams(-1, -1));
            root.addView(f, new ViewGroup.LayoutParams(-1, -1));
            lockB = b; lockF = f;
            log("lock layers in " + root.getClass().getSimpleName());
        } catch (Throwable t) { log("lock attach: " + t); }
    }

    static ViewGroup keyguardRoot(View v) {
        int id = 0;
        try { id = v.getResources().getIdentifier("keyguard_root_view", "id", "com.android.systemui"); } catch (Throwable ignored) {}
        View p = v; ViewGroup best = null;
        while (p.getParent() instanceof ViewGroup) {
            ViewGroup pg = (ViewGroup) p.getParent();
            if (id != 0 && pg.getId() == id) return pg;
            if (pg.getClass().getName().contains("NotificationShadeWindowView")) break;
            best = pg; p = pg;
        }
        if (best != null) log("keyguard_root_view not found, using " + best.getClass().getName());
        return best;
    }

    /** v95: the view the glass effect goes on for the lock screen: the shade window's content (lock, shade, quick settings). */
    static java.lang.ref.WeakReference<View> lockHostRef;
    static View lockHost(View layer) {
        View h = lockHostRef != null ? lockHostRef.get() : null;
        if (h != null && h.isAttachedToWindow()) return h;
        View r = layer.getRootView();
        if (r instanceof ViewGroup && ((ViewGroup) r).getChildCount() == 1) {
            View c0 = ((ViewGroup) r).getChildAt(0);
            if (c0.getWidth() == r.getWidth() && c0.getHeight() == r.getHeight()) r = c0;
        }
        lockHostRef = new java.lang.ref.WeakReference<>(r);
        log("lock glass host " + r.getClass().getName());
        return r;
    }

    static void detach(View v) {
        try { if (v != null && v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v); } catch (Throwable ignored) {}
    }

    // ================================================================ home screen (launcher)
    static Layer homeF, homeB;
    static Activity homeA;
    static ViewGroup homeWs;
    static boolean homeResumed;

    static void installHome(ClassLoader cl) {
        try {
            Class<?> L = XposedHelpers.findClass("com.android.launcher3.Launcher", cl);
            XposedHelpers.findAndHookMethod(L, "onCreate", "android.os.Bundle", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try { attachHome((Activity) p.thisObject); } catch (Throwable t) { log("home attach: " + t); }
                }
            });
            XposedHelpers.findAndHookMethod(L, "onResume", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (p.thisObject != homeA) return;
                    homeResumed = true;
                    try { if (homeF == null || homeF.getParent() == null) attachHome(homeA); if (homeF != null) homeF.kick(); } catch (Throwable t) { log("home resume: " + t); }
                }
            });
            XposedHelpers.findAndHookMethod(Activity.class, "dispatchTouchEvent", MotionEvent.class, new XC_MethodHook() {   // v91: umbrella / wiper
                @Override protected void beforeHookedMethod(MethodHookParam p) { if (p.thisObject == homeA) touch(HOME, (MotionEvent) p.args[0]); }
            });
            XposedHelpers.findAndHookMethod(Activity.class, "onPause", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) { if (p.thisObject == homeA) { homeResumed = false; if (homeF != null) homeF.invalidate(); } }
            });
            XposedHelpers.findAndHookMethod(L, "onDestroy", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.thisObject != homeA) return;
                    detach(homeF); detach(homeB); homeF = homeB = null; homeA = null; homeWs = null;
                }
            });
            log("home hooks ok");
        } catch (Throwable t) { log("home install: " + t); }
    }

    static void attachHome(Activity a) {
        Object dl = HomeClock.call(a, "getDragLayer");
        if (!(dl instanceof ViewGroup)) dl = HomeClock.byId(a, "drag_layer");
        Object ws = HomeClock.call(a, "getWorkspace");
        if (!(ws instanceof ViewGroup)) ws = HomeClock.byId(a, "workspace");
        if (!(dl instanceof ViewGroup) || !(ws instanceof ViewGroup)) { log("home: no drag layer/workspace"); return; }
        detach(homeF); detach(homeB);
        ViewGroup drag = (ViewGroup) dl;
        Layer b = new Layer(a, false, HOME), f = new Layer(a, true, HOME);
        b.peer = f; f.peer = b;
        drag.addView(b, Math.max(0, drag.indexOfChild((View) ws)), new ViewGroup.LayoutParams(-1, -1));
        drag.addView(f, new ViewGroup.LayoutParams(-1, -1));
        noInsets(b); noInsets(f);
        homeA = a; homeWs = (ViewGroup) ws; homeF = f; homeB = b; homeResumed = true;
        log("home layers attached");
    }

    static void noInsets(View l) {
        try {   // InsettableFrameLayout would add the system insets as margins
            ViewGroup.LayoutParams lp = l.getLayoutParams();
            java.lang.reflect.Field fi = HomeClock.field(lp.getClass(), "ignoreInsets");
            if (fi != null) { fi.setBoolean(lp, true); l.setLayoutParams(lp); }
        } catch (Throwable ignored) {}
    }

    // ================================================================ the layer views
    static final class Layer extends View {
        final boolean front; final int bit;
        Layer peer; Sim sim; boolean err;
        float vis = 0f; long visAt; String why = "";
        boolean lastWant, wantKnown;
        // ---- v91: AOD drops (a lone drop slides down the clock now and then; drawn only while it moves)
        RainSim aodSim; long aodLast, aodSince; boolean aodOn;
        boolean aodWanted() {
            View ck = lockClock != null ? lockClock.get() : null;
            try { return mode() == 2 && on(LOCK) && g("aodwp_wx_aod", 1) == 1 && ck != null && Clock.doze(ck) > 0.5f && isShown() && getWidth() > 0; } catch (Throwable t) { return false; }
        }
        boolean aodFrame(Canvas c) {
            boolean aod = aodWanted();
            if (!aod) { if (aodOn) { aodOn = false; aodSim = null; if (sim != null) sim.live = false; } return false; }
            float dp = getResources().getDisplayMetrics().density;
            if (!aodOn) { aodOn = true; vis = 0f; aodSince = SystemClock.uptimeMillis(); postInvalidateDelayed(1600); }
            setAlpha(1f); if (peer != null) peer.setAlpha(0f);
            if (sim == null || sim.mode != 2 || sim.Wp != getWidth() || sim.Hp != getHeight()) sim = new Sim(2, getWidth(), getHeight(), dp, bit);
            sim.live = false;
            long now = SystemClock.uptimeMillis();
            if (aodSim == null || now - sim.lastCollect > 1000) { aodClockOnly = true; try { sim.refreshObstacles(this, dp); } finally { aodClockOnly = false; } sim.lastCollect = now; }
            RectF cr = sim.clockRect();
            if (cr == null) { postInvalidateDelayed(2000); return true; }
            if (aodSim == null) { aodSim = new RainSim(sim.W, sim.H, sim.world, now); aodLast = now; }
            float el = Math.max(0f, (now - aodLast) / 1000f); aodLast = now;
            boolean moving = aodSim.aodStep(Math.min(0.06f, el), el, cr.left, cr.top, cr.right, cr.bottom);
            c.save(); c.scale(dp, dp); sim.drawWater(c, aodSim, true); c.restore();
            postInvalidateDelayed(moving ? 50 : Math.max(250, Math.min(20000, (long) (aodSim.aodWait * 1000))));
            return true;
        }
        Layer(Context c, boolean front, int bit) {
            super(c);
            this.front = front; this.bit = bit;
            setId(View.generateViewId());          // ConstraintSet.clone/applyTo refuse children without ids
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setClickable(false); setFocusable(false);
            setWillNotDraw(false);
        }
        final Runnable inv = new Runnable() { public void run() { invalidate(); } };
        final Frame.Driver drv = new Frame.Driver(this);
        final Runnable poll = new Runnable() { public void run() {
            if (!isAttachedToWindow()) return;
            if (front && (running() || vis > 0f)) { invalidate(); if (peer != null) peer.invalidate(); }
            else if (front && mode() == 2 && on(bit)) GlassFx.idle(getContext(), Math.max(5, Math.min(100, g("aodwp_wx_amt", 55))), true);   // v95: same water on both screens
            if (front && !GlassFx.warmed && mode() == 2 && on(bit)) invalidate();
            if (front) GlassFx.maint();
            else if (front && bit == LOCK && !aodOn && aodWanted()) invalidate();   // v91: wakes the AOD drops once; they schedule themselves
            postDelayed(this, 120);
        }};
        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); if (front) { removeCallbacks(poll); postDelayed(poll, 120); } }
        @Override protected void onDetachedFromWindow() { removeCallbacks(poll); super.onDetachedFromWindow(); }
        void kick() { if (running()) { invalidate(); if (peer != null) peer.invalidate(); } }

        /** v95: the water on the glass: one effect over the whole screen, or plain drops on this layer if it can't. */
        void glassFrame(Canvas c, float dp, boolean want) {
            Glass gl = GlassFx.glass(getContext());
            if (TD[bit]) {
                float x = TX[bit] / dp, y = TY[bit] / dp;
                if (fxPrev >= 0f && (Math.abs(x - fxPrev) > 0.5f || Math.abs(y - fyPrev) > 0.5f)) gl.wipe(fxPrev, fyPrev, x, y);
                fxPrev = x; fyPrev = y;
            } else fxPrev = -1f;
            long now = Frame.nanos();
            gl.advance(now, Math.max(5, Math.min(100, g("aodwp_wx_amt", 55))), want);
            View host = bit == LOCK ? lockHost(this) : (getParent() instanceof View ? (View) getParent() : null);
            boolean wallOn = bit == HOME || barState != 0;
            if (host != null && GlassFx.apply(host, gl, bit, dp, vis, wallOn, refractOn(), now)) return;
            GlassFx.clear();   // (the effect failed: plain drops)
            if (sim != null) sim.drawGlassPlain(c, gl, dp, now);
        }

        boolean running() { return target() > 0f || (sim != null && sim.winding && sim.live); }

        /** How visible the weather should be now (0 = hidden). */
        float target() { return target(false); }
        /** ignoreOff: how visible it would be if the weather were on (used to wind it down instead of cutting it). */
        float target(boolean ignoreOff) {
            String w;
            float a = 1f;
            if (!ignoreOff && !on(bit)) w = "off";
            else if (getWidth() == 0 || !isShown()) w = "not shown";
            else if (bit == LOCK) {
                View c = lockClock != null ? lockClock.get() : null;
                if (!Clock.interactive(this)) w = "screen off";
                else if (c != null && Clock.doze(c) >= 0.02f) w = "aod";
                else if (barState == 1 || barState == 2) w = "";                       // lock screen, shade/quick settings over it
                else if (panelExp && panelFrac > 0.02f) { w = ""; a = Math.min(1f, panelFrac * 1.4f); }   // unlocked shade: comes in with the pull
                else w = "unlocked";
            } else {
                int st = homeState();
                if (!homeResumed) w = "paused";
                else if (homeWs == null || !homeWs.isShown()) w = "workspace hidden";
                else if (st != 0) w = "launcher state " + st;
                else { w = ""; a = Math.min(1f, homeWs.getAlpha()) * (homeWs.getScaleX() < 0.98f || homeWs.getScaleX() > 1.02f ? 0f : 1f); }
            }
            if (!ignoreOff && !w.equals(why)) { why = w; if (front) log((bit == LOCK ? "lock" : "home") + (w.isEmpty() ? " running" : " stopped: " + w)); }
            return w.isEmpty() ? a : 0f;
        }

        /** v95: the layers fade with setAlpha; drawing each op with the alpha avoids a full-screen offscreen layer per frame. */
        @Override public boolean hasOverlappingRendering() { return false; }
        float fxPrev = -1f, fyPrev;

        @Override protected void onDraw(Canvas c) {
            try { frame(c); } catch (Throwable t) { if (!err) { err = true; log((front ? "front" : "back") + " draw: " + t); } }
        }

        void frame(Canvas c) {
            Sim s = front ? sim : (peer != null ? peer.sim : null);
            if (!front) { if (s != null && (s.live || aodOn)) { if (aodOn) return; s.drawBack(c, getResources().getDisplayMetrics().density); } return; }
            if (mode() == 2 && on(bit)) GlassFx.warm(this, c);
            if (bit == LOCK && aodFrame(c)) { if (SystemClock.uptimeMillis() - aodSince > 1500) GlassFx.clear(); else GlassFx.clearSoft(); return; }   // v91: a lone drop on the AOD clock
            boolean want = on(bit);
            float shown = target(true);
            float tg = want ? target() : 0f;
            boolean toggledOn = want && wantKnown && !lastWant && shown > 0f;   // switched on while looking: rain starts, not appears
            lastWant = want; wantKnown = true;
            boolean winding = false;
            if (!want && sim != null && sim.live && shown > 0f) {   // switched off while looking: what's falling lands, then it's gone
                sim.windDown();
                float k = sim.windK();
                if (k > 0f) { tg = shown * k; winding = true; }
            }
            long nowV = Frame.nanos();
            float dtv = visAt == 0 ? Frame.period(this) : Math.min(0.1f, (nowV - visAt) / 1e9f); visAt = nowV;
            if (winding || toggledOn) vis = tg;
            else vis += (tg - vis) * Math.min(1f, dtv * (tg < vis ? 14f : 10f));
            if (Math.abs(tg - vis) < 0.01f) vis = tg;
            setAlpha(vis); if (peer != null) peer.setAlpha(vis);
            if (vis <= 0f && tg <= 0f) { visAt = 0; if (want && mode() == 2) GlassFx.clearSoft(); else GlassFx.clear(); fxPrev = -1f; if (sim != null && sim.live) { sim.live = false; if (peer != null) peer.invalidate(); } return; }   // keep the piles for later
            int m = winding ? sim.mode : mode();
            if (m == 0) return;
            float dp = getResources().getDisplayMetrics().density;
            if (sim == null || sim.mode != m || sim.Wp != getWidth() || sim.Hp != getHeight()) {
                sim = new Sim(m, getWidth(), getHeight(), dp, bit);
                if (!logged) { logged = true; log("sim " + m + " " + getWidth() + "x" + getHeight() + " cells " + sim.GW + "x" + sim.GH); }
            }
            if (want && sim.winding) sim.resume();
            if (toggledOn) { sim.rampIn(); if (m == 2) GlassFx.glass(getContext()).clearWater(); log((bit == LOCK ? "lock" : "home") + " weather starting"); }
            else if (!sim.live) { sim.prefill(); if (tg > 0f) { vis = tg; setAlpha(vis); if (peer != null) peer.setAlpha(vis); } }   // v94: it was already raining: no fade-in, no mist pop
            sim.live = true;
            sim.tick(this);
            sim.drawFront(c, dp);
            if (m == 2) glassFrame(c, dp, want);
            drv.next();   // v88: vsync-driven, stamps the frame time the sim steps on
            if (peer != null) peer.invalidate();
        }
    }

    static java.lang.reflect.Method mStateMgr, mGetState;
    static java.lang.reflect.Field fOrdinal;
    /** Launcher state ordinal (0 = NORMAL), or 0 when it can't be read. */
    static int homeState() {
        try {
            Activity a = homeA; if (a == null) return 0;
            if (mStateMgr == null) mStateMgr = HomeClock.method(a.getClass(), "getStateManager");
            Object mgr = mStateMgr.invoke(a);
            if (mGetState == null) mGetState = HomeClock.method(mgr.getClass(), "getState");
            Object st = mGetState.invoke(mgr);
            if (fOrdinal == null) fOrdinal = HomeClock.field(st.getClass(), "ordinal");
            return fOrdinal.getInt(st);
        } catch (Throwable t) { return 0; }
    }

    // ================================================================ obstacles
    static final class Ob {
        int kind;               // 0 round rect, 1 oval, 2 path, 3 drawable
        final RectF r = new RectF(); float rad; Path path; Drawable dr; int col; boolean glass;
        long key;               // v94: the same surface keeps its key from frame to frame (water follows it)
    }

    static final int[] LOC = new int[2], LOC2 = new int[2];
    static final Rect TR = new Rect();

    /** Layer-relative rect of v in dp, from its screen position. */
    static boolean rectOf(View v, View layer, float dp, RectF out, float l, float t, float w, float h) {
        v.getLocationOnScreen(LOC); layer.getLocationOnScreen(LOC2);
        float sx = v.getScaleX(), sy = v.getScaleY();
        out.set((LOC[0] - LOC2[0] + l * sx) / dp, (LOC[1] - LOC2[1] + t * sy) / dp,
                (LOC[0] - LOC2[0] + (l + w) * sx) / dp, (LOC[1] - LOC2[1] + (t + h) * sy) / dp);
        return out.right > 0 && out.bottom > 0 && out.left < layer.getWidth() / dp && out.top < layer.getHeight() / dp && out.width() > 2 && out.height() > 2;
    }

    static boolean aodClockOnly;
    static void collectLock(Sim s, View layer, float dp) {
        // Under the shade the lock clock and corner buttons stay "shown" (the scene UI fades them in Compose),
        // so they only count on the bare lock screen.
        boolean lockUi = aodClockOnly || lockUiAmount() > 0.5f;
        View clock = lockClock != null ? lockClock.get() : null;
        if (lockUi && clock != null && clock.isShown()) {
            try {
                CosClock cc = CosClock.st(clock).draw;
                clock.getLocationOnScreen(LOC); layer.getLocationOnScreen(LOC2);
                Matrix m = new Matrix(); m.setTranslate(LOC[0] - LOC2[0], LOC[1] - LOC2[1]); m.postScale(1f / dp, 1f / dp);
                for (int i = 0; i < 4; i++) {
                    Ob o = s.ob(); o.key = 0x10000L + i; o.kind = 2; if (o.path == null) o.path = new Path();
                    cc.glyph[i].transform(m, o.path); o.path.computeBounds(o.r, true);
                    o.col = i == 0 ? g("aodwp_cos_clock_accent", CosClock.RED) : 0xFFE6ECF4;
                }
                if (cc.dotA > 0.5f && cc.dot.width() > 0) {
                    Ob o = s.ob(); o.key = 0x10010L; o.kind = 1; o.r.set(cc.dot); m.mapRect(o.r); o.col = 0xFFE6ECF4;
                }
            } catch (Throwable t) { if (!s.errObs) { s.errObs = true; log("clock obstacles: " + t); } }
        }
        if (aodClockOnly) return;
        long now = SystemClock.uptimeMillis();
        if (now - s.qsScanAt > 700) {
            s.qsScanAt = now; s.qs.clear();
            scanQs(layer.getRootView(), s.qs, 0);
            if (!s.qsLogged && s.qs.size() > 0) {
                s.qsLogged = true;
                java.util.TreeMap<String, Integer> k = new java.util.TreeMap<>();
                for (View v : s.qs) { String n = v.getClass().getSimpleName(); Integer c = k.get(n); k.put(n, c == null ? 1 : c + 1); }
                log("quick settings views: " + k);
            }
        }
        for (int i = 0; i < s.qs.size(); i++) {
            View v = s.qs.get(i);
            if (!v.isShown() || v.getAlpha() < 0.3f || v.getWidth() < 20) continue;
            Ob o = s.ob(); o.key = System.identityHashCode(v); o.kind = 0; o.col = 0xFF9FB4CC; o.glass = true;
            o.rad = Math.min(v.getWidth(), v.getHeight()) / dp * (v.getClass().getName().contains("Slider") || v.getClass().getName().contains("SeekBar") ? 0.5f : 0.28f);
            if (!rectOf(v, layer, dp, o.r, 0, 0, v.getWidth(), v.getHeight())) s.obsN--;
            if (s.obsN > 90) break;
        }
        View root = layer.getParent() instanceof View ? (View) layer.getParent() : null;
        View top = layer.getRootView();
        if (s.nssl == null || s.nssl.get() == null) { View n = find(top, "NotificationStackScrollLayout", 0); if (n != null) s.nssl = new java.lang.ref.WeakReference<>(n); }
        View n = s.nssl != null ? s.nssl.get() : null;
        float rowTop = 1e9f;
        if (n instanceof ViewGroup && n.isShown() && n.getAlpha() > 0.3f) {
            ViewGroup vg = (ViewGroup) n;
            float rad = 20f;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View ch = vg.getChildAt(i);
                if (ch.getVisibility() != View.VISIBLE || ch.getAlpha() < 0.3f) continue;
                if (!ch.getClass().getName().contains("ExpandableNotificationRow")) continue;
                int h = ch.getHeight();
                try { Object ah = HomeClock.call(ch, "getActualHeight"); if (ah instanceof Integer && (Integer) ah > 0) h = (Integer) ah; } catch (Throwable ignored) {}
                Ob o = s.ob(); o.key = System.identityHashCode(ch); o.kind = 0; o.rad = rad; o.col = 0xFF9FB4CC; o.glass = true;
                if (!rectOf(ch, layer, dp, o.r, 0, 0, ch.getWidth(), h)) s.obsN--; else rowTop = Math.min(rowTop, o.r.top);
            }
        }
        // The quick settings tiles and brightness slider are Compose: read them from its semantics tree.
        if (shadeUp()) {
            if (now - s.cmpScanAt > 250) { s.cmpScanAt = now; scanCompose(s, layer, dp); }
            layer.getLocationInWindow(LOC2);
            for (int i = 0; i < s.cmp.size(); i++) {
                Ob o = s.ob(); o.key = System.identityHashCode(s.cmp.get(i)); o.kind = 0; o.col = 0xFF9FB4CC; o.glass = true;
                if (!composeRect(s.cmp.get(i), layer, dp, o.r) || o.r.top > rowTop - 24f) { s.obsN--; continue; }   // tiles hidden under the notifications
                float mn = Math.min(o.r.width(), o.r.height());
                o.rad = mn < 90f ? mn * 0.5f : 30f;     // circles and pills, or the big square tiles
                if (s.obsN > 90) break;
            }
        } else s.cmp.clear();
        if (lockUi && root != null) {
            String[] circ = {"start_button", "end_button", "device_entry_icon_view", "lock_icon_view"};
            for (String id : circ) {
                View v = byName(top, id);
                if (v == null || !v.isShown() || v.getAlpha() < 0.3f) continue;
                Ob o = s.ob(); o.key = System.identityHashCode(v); o.kind = 1; o.col = 0xFF9FB4CC; o.glass = true;
                float d = Math.min(v.getWidth(), v.getHeight());
                if (!rectOf(v, layer, dp, o.r, (v.getWidth() - d) / 2f, (v.getHeight() - d) / 2f, d, d)) s.obsN--;
            }
        }
    }

    // ---------------------------------------------------------------- Compose semantics (quick settings tiles)
    static final ArrayList<View> composeViews = new ArrayList<>(); static long composeFindAt;
    static void findCompose(View v, int depth) {
        if (depth > 24 || composeViews.size() > 8 || v instanceof Layer) return;
        if (v.getClass().getName().endsWith("AndroidComposeView")) { composeViews.add(v); return; }
        if (!(v instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) findCompose(g.getChildAt(i), depth + 1);
    }
    static void scanCompose(Sim s, View layer, float dp) {
        s.cmp.clear();
        long now = SystemClock.uptimeMillis();
        if (now - composeFindAt > 3000 || composeViews.isEmpty()) { composeFindAt = now; composeViews.clear(); findCompose(layer.getRootView(), 0); }
        layer.getLocationInWindow(LOC2);
        for (int i = 0; i < composeViews.size(); i++) {
            View cv = composeViews.get(i);
            if (!cv.isShown()) continue;
            try {
                Object root = XposedHelpers.callMethod(XposedHelpers.callMethod(cv, "getSemanticsOwner"), "getRootSemanticsNode");
                walkSem(s, root, layer, dp, 0);
            } catch (Throwable t) { if (!s.cmpErr) { s.cmpErr = true; log("compose scan: " + t); } }
        }
        if (!s.cmpLogged && !s.cmp.isEmpty()) {
            s.cmpLogged = true;
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < Math.min(12, s.cmp.size()); i++) { RectF r = new RectF(); composeRect(s.cmp.get(i), layer, dp, r); b.append(Math.round(r.width())).append('x').append(Math.round(r.height())).append(' '); }
            log("quick settings shapes " + s.cmp.size() + " (" + composeViews.size() + " compose views): " + b);
        }
    }
    static final RectF SR = new RectF();
    static void walkSem(Sim s, Object node, View layer, float dp, int depth) {
        if (node == null || depth > 40 || s.cmp.size() > 50) return;
        Object cfg = XposedHelpers.callMethod(node, "getConfig");
        boolean hit = false;
        if (cfg instanceof Iterable) for (Object e : (Iterable<?>) cfg) {
            Object k = ((java.util.Map.Entry<?, ?>) e).getKey();
            String n; try { n = (String) XposedHelpers.callMethod(k, "getName"); } catch (Throwable t) { n = String.valueOf(k); }
            if ("OnClick".equals(n) || "SetProgress".equals(n) || "ProgressBarRangeInfo".equals(n)) { hit = true; break; }
        }
        if (hit && composeRect(node, layer, dp, SR)) {
            float W = layer.getWidth() / dp, H = layer.getHeight() / dp, w = SR.width(), h = SR.height();
            // tiles and sliders, not the full-screen scrims and panels that are also clickable
            if (w >= 24 && h >= 24 && w * h < W * H * 0.3f && !(w > W * 0.9f && h > 120)) { s.cmp.add(node); return; }
        }
        Object ch = XposedHelpers.callMethod(node, "getChildren");
        if (ch instanceof java.util.List) { java.util.List<?> l = (java.util.List<?>) ch; for (int i = 0; i < l.size(); i++) walkSem(s, l.get(i), layer, dp, depth + 1); }
    }
    /** Layer-relative bounds of a semantics node in dp (LOC2 must hold the layer's window position). */
    static boolean composeRect(Object node, View layer, float dp, RectF out) {
        try {
            Object r = XposedHelpers.callMethod(node, "getBoundsInWindow");
            float l = (Float) XposedHelpers.callMethod(r, "getLeft"), t = (Float) XposedHelpers.callMethod(r, "getTop");
            float rr = (Float) XposedHelpers.callMethod(r, "getRight"), b = (Float) XposedHelpers.callMethod(r, "getBottom");
            out.set((l - LOC2[0]) / dp, (t - LOC2[1]) / dp, (rr - LOC2[0]) / dp, (b - LOC2[1]) / dp);
            return out.right > 0 && out.bottom > 0 && out.left < layer.getWidth() / dp && out.top < layer.getHeight() / dp && out.width() > 2 && out.height() > 2;
        } catch (Throwable t) { return false; }
    }

    static void scanQs(View v, ArrayList<View> out, int depth) {
        if (out.size() > 60 || depth > 30 || v instanceof Layer) return;
        String n = v.getClass().getName();
        if (n.contains("TileView") || n.contains("BrightnessSlider") || n.contains("ToggleSeekBar") || n.contains("QSFooterActions")) { out.add(v); return; }
        if (n.contains("NotificationStackScrollLayout") || n.contains("ExpandableNotificationRow")) return;
        if (!(v instanceof ViewGroup) || v.getVisibility() != View.VISIBLE) return;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) scanQs(g.getChildAt(i), out, depth + 1);
    }

    static View byName(View root, String name) {
        try {
            int id = root.getResources().getIdentifier(name, "id", "com.android.systemui");
            return id == 0 ? null : root.findViewById(id);
        } catch (Throwable t) { return null; }
    }

    static View find(View v, String cls, int depth) {
        if (v.getClass().getName().contains(cls)) return v;
        if (depth > 14 || !(v instanceof ViewGroup)) return null;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) { View r = find(g.getChildAt(i), cls, depth + 1); if (r != null) return r; }
        return null;
    }

    static int widgetRad = -1;
    static void collectHome(Sim s, View layer, float dp) {
        ViewGroup drag = layer.getParent() instanceof ViewGroup ? (ViewGroup) layer.getParent() : null;
        if (drag == null) return;
        if (widgetRad < 0) {
            widgetRad = 16;
            try { int id = android.content.res.Resources.getSystem().getIdentifier("system_app_widget_background_radius", "dimen", "android");
                  if (id != 0) widgetRad = Math.round(android.content.res.Resources.getSystem().getDimension(id) / dp); } catch (Throwable ignored) {}
        }
        walkHome(s, drag, layer, dp, 0);
        try {   // the home clock behind the icons (HomeClock): snow settles on its digits too
            HomeClock.Layer hl = HomeClock.layer;
            if (hl != null && hl.isShown() && hl.getAlpha() > 0.3f) {
                hl.getLocationOnScreen(LOC); layer.getLocationOnScreen(LOC2);
                Matrix m = new Matrix(); m.setTranslate(LOC[0] - LOC2[0], LOC[1] - LOC2[1]); m.postScale(1f / dp, 1f / dp);
                for (int i = 0; i < 4; i++) {
                    Ob o = s.ob(); o.key = 0x20000L + i; o.kind = 2; if (o.path == null) o.path = new Path();
                    hl.clock.glyph[i].transform(m, o.path); o.path.computeBounds(o.r, true);
                    o.col = i == 0 ? CosClock.RED : 0xFFE6ECF4;
                    if (o.r.width() < 2) s.obsN--;
                }
                if (!s.homeClockLogged) { s.homeClockLogged = true; log("home clock obstacles at " + Math.round(s.obs.get(s.obsN - 1).r.left) + "," + Math.round(s.obs.get(s.obsN - 1).r.top)); }
            } else if (!s.homeClockLogged && hl == null) { s.homeClockLogged = true; log("home clock: no layer"); }
        } catch (Throwable t) { if (!s.errObs) { s.errObs = true; log("home clock obstacles: " + t); } }
    }

    static void walkHome(Sim s, ViewGroup g, View layer, float dp, int depth) {
        if (depth > 12 || s.obs.size() > 80) return;
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            if (v == layer || v instanceof Layer || v.getVisibility() != View.VISIBLE || v.getAlpha() < 0.3f) continue;
            if (v instanceof HomeClock.Layer) continue;
            String n = v.getClass().getName();
            if (n.contains("BubbleTextView")) {
                Rect ib = TR;
                boolean ok = false;
                try { java.lang.reflect.Method mb = HomeClock.method(v.getClass(), "getIconBounds", Rect.class); if (mb != null) { mb.invoke(v, ib); ok = ib.width() > 0; } } catch (Throwable ignored) {}
                if (!ok) {
                    int sz = 0;
                    try { Object o = HomeClock.call(v, "getIconSize"); if (o instanceof Integer) sz = (Integer) o; } catch (Throwable ignored) {}
                    if (sz <= 0) sz = Math.round(Math.min(v.getWidth(), v.getHeight()) * 0.62f);
                    ib.set((v.getWidth() - sz) / 2, v.getPaddingTop(), (v.getWidth() + sz) / 2, v.getPaddingTop() + sz);
                }
                Ob o = s.ob(); o.key = System.identityHashCode(v); o.kind = 0; o.rad = ib.width() / dp * 0.3f; o.col = 0xFF8FA3BC;
                Drawable d = null;
                try { Object ic = HomeClock.call(v, "getIcon"); if (ic instanceof Drawable) d = (Drawable) ic; } catch (Throwable ignored) {}
                if (d != null) { o.kind = 3; o.dr = d; }
                if (!rectOf(v, layer, dp, o.r, ib.left, ib.top, ib.width(), ib.height())) s.obsN--;
                continue;
            }
            if (n.contains("FolderIcon")) {
                Rect pb = TR; boolean ok = false;
                try { java.lang.reflect.Method mb = HomeClock.method(v.getClass(), "getPreviewBounds", Rect.class); if (mb != null) { mb.invoke(v, pb); ok = pb.width() > 0; } } catch (Throwable ignored) {}
                if (!ok) { int sz = Math.round(Math.min(v.getWidth(), v.getHeight()) * 0.62f); pb.set((v.getWidth() - sz) / 2, v.getPaddingTop(), (v.getWidth() + sz) / 2, v.getPaddingTop() + sz); }
                Ob o = s.ob(); o.key = System.identityHashCode(v); o.kind = 0; o.rad = pb.width() / dp * 0.3f; o.col = 0xFFB8C4D4; o.glass = true;
                if (!rectOf(v, layer, dp, o.r, pb.left, pb.top, pb.width(), pb.height())) s.obsN--;
                continue;
            }
            if (n.contains("AppWidgetHostView")) {
                Ob o = s.ob(); o.key = System.identityHashCode(v); o.kind = 0; o.rad = widgetRad; o.col = 0xFF9FB4CC; o.glass = true;
                if (!rectOf(v, layer, dp, o.r, 0, 0, v.getWidth(), v.getHeight())) s.obsN--;
                continue;
            }
            if (v instanceof ViewGroup) walkHome(s, (ViewGroup) v, layer, dp, depth + 1);
        }
    }

    // ================================================================ simulation (dp units, port of the draft)
    static final class P { float x, y, r, ph, f, amp, vy, vx, kx, ky, a, life, z, m, hang, go, run, lim; int b, cx, cy; boolean pass; }

    // ================================================================ v91: shared clock, light map, mist, GPU far rain
    /** One clock for the lock and home screens (uptime, wrapped): gusts and sheets line up across an unlock. */
    static float tg() { return (SystemClock.uptimeMillis() % 3600000L) / 1000f; }

    static android.os.Handler wxBg;
    static void bg(Runnable r) {
        try {
            if (wxBg == null) { android.os.HandlerThread h = new android.os.HandlerThread("aodwp-wx", android.os.Process.THREAD_PRIORITY_BACKGROUND); h.start(); wxBg = new android.os.Handler(h.getLooper()); }
            wxBg.post(r);
        } catch (Throwable t) { log("bg: " + t); }
    }

    static final Shader[] LIGHT = new Shader[3]; static final long[] LIGHT_AT = new long[3]; static final boolean[] LIGHT_BUSY = new boolean[3];
    static final Bitmap[] LIGHT_BM = new Bitmap[3];
    /** The wallpaper's light map for that screen (dp space); rebuilt off the UI thread at most once a minute. */
    static Shader light(final Context c, final int bit, final float W, final float H) {
        long now = SystemClock.uptimeMillis();
        if ((LIGHT[bit] == null || now - LIGHT_AT[bit] > 60000) && !LIGHT_BUSY[bit]) {
            LIGHT_BUSY[bit] = true; LIGHT_AT[bit] = now;
            final Context app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
            bg(new Runnable() { public void run() {
                try {
                    int w = Math.max(8, Math.round(W / 2)), h = Math.max(8, Math.round(H / 2));
                    Bitmap src = wallBitmap(app, bit == LOCK ? android.app.WallpaperManager.FLAG_LOCK : android.app.WallpaperManager.FLAG_SYSTEM, w, h);
                    int[] px = new int[w * h];
                    if (src != null) src.getPixels(px, 0, w, 0, 0, w, h);
                    else {
                        int c0 = 0xFF0A0F16, c1 = 0xFF1A2633;
                        try {
                            android.app.WallpaperColors wc = android.app.WallpaperManager.getInstance(app).getWallpaperColors(android.app.WallpaperManager.FLAG_SYSTEM);
                            if (wc != null) { c0 = 0xFF000000 | wc.getPrimaryColor().toArgb(); if (wc.getSecondaryColor() != null) c1 = 0xFF000000 | wc.getSecondaryColor().toArgb(); }
                        } catch (Throwable ignored) {}
                        for (int y = 0; y < h; y++) { int cc = mix(c0, c1, y / (float) h); for (int x = 0; x < w; x++) px[y * w + x] = cc; }
                    }
                    try { WALL_FULL[bit] = wallBitmap(app, bit == LOCK ? android.app.WallpaperManager.FLAG_LOCK : android.app.WallpaperManager.FLAG_SYSTEM, Math.max(8, Math.round(W)), Math.max(8, Math.round(H))); } catch (Throwable ignored) {}
                    int[] out = LightMap.process(px, w, h);
                    Bitmap b = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888);
                    BitmapShader sh = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                    Matrix m = new Matrix(); m.setScale(W / w, H / h); sh.setLocalMatrix(m);
                    LIGHT[bit] = sh; LIGHT_BM[bit] = b;
                    log("light map " + (bit == LOCK ? "lock" : "home") + " " + w + "x" + h + (src == null ? " (colours)" : ""));
                } catch (Throwable t) { log("light map: " + t); }
                finally { LIGHT_BUSY[bit] = false; }
            }});
        }
        return LIGHT[bit];
    }
    static int mix(int a, int b, float t) {
        int r = Math.round(((a >> 16) & 255) + (((b >> 16) & 255) - ((a >> 16) & 255)) * t), g = Math.round(((a >> 8) & 255) + (((b >> 8) & 255) - ((a >> 8) & 255)) * t), bl = Math.round((a & 255) + ((b & 255) - (a & 255)) * t);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }
    /** The wallpaper scaled to cover w x h (off the UI thread). */
    static Bitmap wallBitmap(Context c, int which, int w, int h) {
        try {
            android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(c);
            Drawable d = null;
            try { d = (Drawable) wm.getClass().getMethod("getDrawable", int.class).invoke(wm, which); } catch (Throwable ignored) {}
            if (d == null) d = wm.getDrawable();
            if (d == null) return null;
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas cc = new Canvas(b);
            float iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
            if (iw <= 0 || ih <= 0) { iw = w; ih = h; }
            float sc = Math.max(w / iw, h / ih);
            int dw = Math.round(iw * sc), dh = Math.round(ih * sc);
            d.setBounds((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2);
            d.draw(cc);
            return b;
        } catch (Throwable t) { log("light wallpaper: " + t); return null; }
    }
    static Shader flatLight;
    static Shader flatLight() { if (flatLight == null) flatLight = new LinearGradient(0, 0, 0, 1, 0xB3C8DCF0, 0xB3C8DCF0, Shader.TileMode.CLAMP); return flatLight; }

    static final int MIST_N = 192;
    static Shader mistSh; static boolean mistBusy;
    static Shader mistShader() {
        if (mistSh == null && !mistBusy) {
            mistBusy = true;
            bg(new Runnable() { public void run() {
                try {
                    Bitmap b = Bitmap.createBitmap(LightMap.mist(MIST_N, 11), MIST_N, MIST_N, Bitmap.Config.ARGB_8888).extractAlpha();
                    mistTex = new BitmapShader(b, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
                    mistSh = new BitmapShader(b, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
                } catch (Throwable t) { log("mist: " + t); }
            }});
        }
        return mistSh;
    }

    // GPU far rain: three depth layers of streak columns, slanted by the wind, coloured by the light map (AGSL, Android 13+)
    static final String FAR_AGSL =
        "uniform float t;\n" +
        "uniform float slant;\n" +
        "uniform float dens;\n" +
        "uniform float alpha;\n" +
        "uniform shader light;\n" +
        "float h(float n) { return fract(sin(n * 127.1) * 43758.5453); }\n" +
        "half4 main(float2 p) {\n" +
        "    float acc = 0.0;\n" +
        "    for (int L = 0; L < 3; L++) {\n" +
        "        float fl = float(L);\n" +
        "        float colW = 7.0 - fl * 1.7;\n" +
        "        float speed = 560.0 - fl * 150.0;\n" +
        "        float lenD = 26.0 - fl * 8.0;\n" +
        "        float q = p.x - p.y * slant * (0.8 - fl * 0.18);\n" +
        "        float col = floor(q / colW);\n" +
        "        float seed = col * 1.731 + fl * 91.7;\n" +
        "        float on = step(h(seed), dens);\n" +
        "        float off = (h(seed + 3.1) - 0.5) * 0.6;\n" +
        "        float dx = (fract(q / colW) - 0.5 - off) * colW;\n" +
        "        float period = 150.0 + 260.0 * h(seed + 7.7);\n" +
        "        float sp = speed * (0.75 + 0.5 * h(seed + 5.3));\n" +
        "        float y = fract((p.y - t * sp) / period + h(seed + 9.1)) * period;\n" +
        "        float inStreak = step(y, lenD) * (y / lenD);\n" +
        "        float sig = 0.30 - fl * 0.04;\n" +
        "        float line = exp(-dx * dx / (2.0 * sig * sig));\n" +
        "        acc += on * inStreak * line * (0.55 - fl * 0.13);\n" +
        "    }\n" +
        "    half4 lc = light.eval(p);\n" +
        "    float a = clamp(acc, 0.0, 1.0) * alpha;\n" +
        "    return lc * half(a);\n" +
        "}\n";
    static android.graphics.RuntimeShader farSh; static boolean farBroken;
    static android.graphics.RuntimeShader farShader() {
        if (farSh != null || farBroken) return farSh;
        if (android.os.Build.VERSION.SDK_INT < 33) { farBroken = true; return null; }
        try { farSh = new android.graphics.RuntimeShader(FAR_AGSL); log("far rain on the GPU"); }
        catch (Throwable t) { farBroken = true; log("far rain shader unavailable: " + t); }
        return farSh;
    }


    // ================================================================ v92: refractive drops (GPU lens on what's behind)
    /**
     * A water drop is a strong lens: it shows the world around it upside down and squeezed (fisheye), looking a little
     * above itself, so it never samples its own pixels in the captured scene. Dispersion at the rim, darker rim (light
     * bent away), caustic on the lower inside, sharp glint + soft sky reflection, thin lit meniscus. Anti-aliased edge.
     */
    static final String DROP_AGSL =
        "uniform float2 c;\n" +
        "uniform float2 rad;\n" +
        "uniform float px;\n" +
        "uniform float alpha;\n" +
        "uniform float3 shape;\n" +
        "uniform shader scene;\n" +
        "uniform shader env;\n" +
        "\n" +
        "float hash(float2 p) { return fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453); }\n" +
        "half4 main(float2 p) {\n" +
        "    float2 d = (p - c) / rad;\n" +
        "    float tp = shape.x;\n" +
        "    float wq = d.y < 0.0 ? max(0.22, 1.0 + tp * d.y) : 1.0;\n" +
        "    float2 e = float2(d.x / wq, d.y);\n" +
        "    float r = length(e);\n" +
        "    float edge = max(max(r - 1.0, d.y - shape.y), shape.z - d.y);\n" +
        "    if (edge >= 0.0) { return half4(0.0); }\n" +
        "    float z = sqrt(max(0.0, 1.0 - min(1.0, r * r)));\n" +
        "    float R = min(rad.x, rad.y);\n" +
        "    float3 n = normalize(float3(e * 1.15, z));\n" +
        "    float bend = 1.25 + 2.0 * (1.0 - z);\n" +
        "    float2 look = c + float2(0.0, -1.6 * rad.y);\n" +
        "    float2 s = look - e * rad * bend;\n" +
        "    float disp = 0.08 * (1.0 - z);\n" +
        "    half3 col = half3(scene.eval(s - e * rad * disp).r, scene.eval(s).g, scene.eval(s + e * rad * disp).b);\n" +
        "    col *= 0.90;\n" +
        "    float fr = pow(1.0 - z, 2.2);\n" +
        "    col *= half(1.0 - 0.70 * fr);\n" +
        "    half3 sky = env.eval(c + float2(n.x * rad.x * 5.0, -rad.y * 6.0 - abs(n.y) * rad.y * 4.0)).rgb;\n" +
        "    half lsky = dot(sky, half3(0.333));\n" +
        "    float F = 0.05 + 0.95 * pow(1.0 - z, 4.0);\n" +
        "    col += sky * half(F * 0.85 * smoothstep(0.35, -0.6, d.y));\n" +
        "    float2 q = (e - float2(0.18, 0.46)) * float2(1.0, 1.5);\n" +
        "    col += (sky * 0.6 + 0.25) * half(exp(-dot(q, q) * 6.0) * 0.55);\n" +
        "    float2 w = (e - float2(-0.30, -0.42)) * float2(2.2, 3.0);\n" +
        "    float win = smoothstep(1.0, 0.55, length(w));\n" +
        "    col = mix(col, half3(1.0), half(win * 0.45 * (0.55 + lsky)));\n" +
        "    float3 hv = normalize(normalize(float3(-0.45, -0.70, 0.55)) + float3(0.0, 0.0, 1.0));\n" +
        "    float nh = max(dot(n, hv), 0.0);\n" +
        "    col += half(pow(nh, 220.0) * 2.2);\n" +
        "    float rim = smoothstep(0.78, 0.97, r) * max(0.0, d.x * 0.4 + d.y * 0.75);\n" +
        "    col += (sky + 0.15) * half(rim * 0.45);\n" +
        "    float aa = 1.4 * px / R;\n" +
        "    float a = (1.0 - smoothstep(-aa, 0.0, edge)) * alpha;\n" +
        "    col += half((hash(p) - 0.5) / 255.0);\n" +
        "    return half4(clamp(col, 0.0, 1.0) * half(a), half(a));\n" +
        "}\n";
    /** v94: wet grade + mist + ground fog in one dithered pass, lit by the light map (no grey blotches or banding on black). */
    static final String ATMOS_AGSL =
        "uniform float2 o1;\n" +
        "uniform float2 o2;\n" +
        "uniform float2 size;\n" +
        "uniform float k1;\n" +
        "uniform float grade;\n" +
        "uniform float fog;\n" +
        "uniform float px;\n" +
        "uniform float t;\n" +
        "uniform float slant;\n" +
        "uniform float dens;\n" +
        "uniform float falpha;\n" +
        "uniform shader mist;\n" +
        "uniform shader light;\n" +
        "\n" +
        "float hash(float2 p) { return fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453); }\n" +
        "float h1(float n) { return fract(sin(n * 127.1) * 43758.5453); }\n" +
        "float farRain(float2 p) {\n" +
        "    if (dens <= 0.0) { return 0.0; }\n" +
        "    float acc = 0.0;\n" +
        "    for (int L = 0; L < 3; L++) {\n" +
        "        float fl = float(L);\n" +
        "        float colW = 7.0 - fl * 1.7;\n" +
        "        float speed = 560.0 - fl * 150.0;\n" +
        "        float lenD = 26.0 - fl * 8.0;\n" +
        "        float q = p.x - p.y * slant * (0.8 - fl * 0.18);\n" +
        "        float col = floor(q / colW);\n" +
        "        float seed = col * 1.731 + fl * 91.7;\n" +
        "        float on = step(h1(seed), dens);\n" +
        "        float off = (h1(seed + 3.1) - 0.5) * 0.6;\n" +
        "        float dx = (fract(q / colW) - 0.5 - off) * colW;\n" +
        "        float period = 150.0 + 260.0 * h1(seed + 7.7);\n" +
        "        float sp = speed * (0.75 + 0.5 * h1(seed + 5.3));\n" +
        "        float y = fract((p.y - t * sp) / period + h1(seed + 9.1)) * period;\n" +
        "        float inStreak = step(y, lenD) * (y / lenD);\n" +
        "        float sig = 0.42 - fl * 0.06;\n" +
        "        float line = exp(-dx * dx / (2.0 * sig * sig));\n" +
        "        acc += on * inStreak * line * (0.78 - fl * 0.16);\n" +
        "    }\n" +
        "    return clamp(acc, 0.0, 1.0) * falpha;\n" +
        "}\n" +
        "half4 main(float2 p) {\n" +
        "    half3 L = light.eval(p).rgb;   // premultiplied by the light map's own alpha\n" +
        "    half lum = dot(L, half3(0.2126, 0.7152, 0.0722));\n" +
        "    half lit = half(smoothstep(0.30, 0.95, float(lum)));\n" +
        "    float m = smoothstep(0.22, 0.85, float(mist.eval(p / 3.4 + o1).a) * 0.6 + float(mist.eval(p / 2.1 + o2).a) * 0.4) * k1;\n" +
        "    float yf = clamp((p.y / size.y - 0.45) / 0.55, 0.0, 1.0);\n" +
        "    float f = yf * yf * (3.0 - 2.0 * yf) * fog;\n" +
        "    float wa = clamp(m * float(lit) + f * (0.25 + 0.75 * float(lit)), 0.0, 1.0);\n" +
        "    half3 wc = mix(half3(0.80, 0.86, 0.92), L, 0.55);\n" +
        "    float ga = grade;\n" +
        "    float a = wa + ga * (1.0 - wa);\n" +
        "    half3 col = wc * half(wa) + half3(0.086, 0.133, 0.18) * half(ga * (1.0 - wa));\n" +
        "    half4 lc = light.eval(p);\n" +
        "    float ra = farRain(p) * float(lc.a);\n" +
        "    half3 rc = min(lc.rgb / max(lc.a, 0.001) * 1.15 + 0.06, half3(1.0));\n" +
        "    col = rc * half(ra) + col * half(1.0 - ra);\n" +
        "    a = ra + a * (1.0 - ra);\n" +
        "    float dth = (hash(p * px) + hash(p * px + 17.3) - 1.0) / 255.0;\n" +
        "    dth *= min(1.0, a * 40.0);\n" +
        "    col += half(dth); a += dth;\n" +
        "    return half4(max(col, half3(0.0)), half(clamp(a, 0.0, 1.0)));\n" +
        "}\n";
    static android.graphics.RuntimeShader atmSh; static boolean atmBroken;
    static android.graphics.RuntimeShader atmShader() {
        if (atmSh != null || atmBroken || android.os.Build.VERSION.SDK_INT < 33) return atmSh;
        try { atmSh = new android.graphics.RuntimeShader(ATMOS_AGSL); log("atmosphere on the GPU"); }
        catch (Throwable t) { atmBroken = true; log("atmosphere shader: " + t); }
        return atmSh;
    }
    static Shader mistTex;   // the mist bitmap with no matrix, sampled by the atmosphere shader
    static android.graphics.RuntimeShader dropSh; static boolean dropBroken;
    static android.graphics.RuntimeShader dropShader() {
        if (dropSh != null || dropBroken) return dropSh;
        if (android.os.Build.VERSION.SDK_INT < 34) { dropBroken = true; return null; }
        try { dropSh = new android.graphics.RuntimeShader(DROP_AGSL); log("refractive drops on the GPU"); }
        catch (Throwable t) { dropBroken = true; log("drop shader unavailable: " + t); }
        return dropSh;
    }
    static boolean refractOn() { return g("aodwp_wx_refract", 1) == 1; }

    // the scene behind the drops: the window copied by the GPU (PixelCopy, 1 px per dp) over the wallpaper
    static final Shader[] SNAP = new Shader[3]; static final long[] SNAP_AT = new long[3]; static final boolean[] SNAP_BUSY = new boolean[3];
    static final Bitmap[] SNAP_CAP = new Bitmap[3]; static final Bitmap[][] SNAP_COMP = new Bitmap[3][2]; static final int[] SNAP_I = new int[3];
    static final Bitmap[] WALL_FULL = new Bitmap[3];
    static boolean snapBroken; static int snapFails;
    static final java.util.concurrent.Executor BG_EX = new java.util.concurrent.Executor() { public void execute(Runnable r) { bg(r); } };
    /** At most ~3 captures a second, only while there's water to refract. */
    static void requestSnap(View v, final int bit, final float W, final float H) {
        if (snapBroken || android.os.Build.VERSION.SDK_INT < 34) return;
        long now = SystemClock.uptimeMillis();
        if (SNAP_BUSY[bit] || now - SNAP_AT[bit] < 320) return;
        SNAP_AT[bit] = now; SNAP_BUSY[bit] = true;
        try {
            final int w = Math.max(8, Math.round(W)), h = Math.max(8, Math.round(H));
            Bitmap cap = SNAP_CAP[bit];
            if (cap == null || cap.getWidth() != w || cap.getHeight() != h) { cap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); SNAP_CAP[bit] = cap; }
            final Bitmap fcap = cap;
            android.view.PixelCopy.Request req = android.view.PixelCopy.Request.Builder.ofWindow(v).setDestinationBitmap(cap).build();
            android.view.PixelCopy.request(req, BG_EX, new java.util.function.Consumer<android.view.PixelCopy.Result>() {
                public void accept(android.view.PixelCopy.Result r) {
                    try {
                        if (r.getStatus() != android.view.PixelCopy.SUCCESS) {
                            if (++snapFails > 20) { snapBroken = true; log("scene capture keeps failing (" + r.getStatus() + "): plain drops"); }
                            return;
                        }
                        snapFails = 0;
                        int k = SNAP_I[bit] ^ 1;
                        Bitmap comp = SNAP_COMP[bit][k];
                        if (comp == null || comp.getWidth() != w || comp.getHeight() != h) { comp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); SNAP_COMP[bit][k] = comp; }
                        Canvas cc = new Canvas(comp);
                        Bitmap wall = WALL_FULL[bit];
                        if (wall != null) cc.drawBitmap(wall, null, new RectF(0, 0, w, h), null); else cc.drawColor(0xFF0A0F16);
                        cc.drawBitmap(fcap, 0, 0, null);
                        BitmapShader sh = new BitmapShader(comp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                        Matrix m = new Matrix(); m.setScale(W / w, H / h); sh.setLocalMatrix(m);
                        SNAP[bit] = sh; SNAP_I[bit] = k;
                    } catch (Throwable t) { log("scene capture: " + t); }
                    finally { SNAP_BUSY[bit] = false; }
                }
            });
        } catch (Throwable t) { SNAP_BUSY[bit] = false; if (++snapFails > 5) { snapBroken = true; log("scene capture unavailable: " + t); } }
    }
    static final android.graphics.BlurMaskFilter[] SHADOW_BLUR = new android.graphics.BlurMaskFilter[4];
    static android.graphics.BlurMaskFilter shadowBlur(float r) {
        int i = r < 1.5f ? 0 : r < 2.5f ? 1 : r < 4f ? 2 : 3;
        if (SHADOW_BLUR[i] == null) SHADOW_BLUR[i] = new android.graphics.BlurMaskFilter(new float[]{0.5f, 0.85f, 1.3f, 2.0f}[i], android.graphics.BlurMaskFilter.Blur.NORMAL);
        return SHADOW_BLUR[i];
    }

    static Bitmap SPR, SOFT, LENS;
    static boolean noDrawables;
    static Bitmap sprite(float[] pos, int[] col) {
        Bitmap b = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b); Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new RadialGradient(32, 32, 32, col, pos, Shader.TileMode.CLAMP));
        c.drawCircle(32, 32, 32, p);
        return b;
    }
    static void sprites() {
        if (SPR != null) return;
        SPR = sprite(new float[]{0f, .3f, .55f, 1f}, new int[]{0xFFFFFFFF, 0xF2FFFFFF, 0x66FFFFFF, 0x00FFFFFF});
        SOFT = sprite(new float[]{0f, .45f, 1f}, new int[]{0xD9FFFFFF, 0x66FFFFFF, 0x00FFFFFF});
        LENS = sprite(new float[]{0f, .62f, .86f, 1f}, new int[]{0x00000000, 0x00000000, 0x52050F19, 0x8C050F19});
        Canvas c = new Canvas(LENS); Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xF2FFFFFF); c.save(); c.rotate(-28, 22, 19); c.drawOval(16, 14.5f, 28, 23.5f, p); c.restore();
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3); p.setColor(0x66FFFFFF);
        c.drawArc(8, 8, 56, 56, 28, 120, false, p);
    }

    static final class Sim {
        final int mode, Wp, Hp, bit; final float W, H; final int GW, GH, N;
        final byte[] solid; final int[] rowCnt;
        final Random R = new Random();
        final ArrayList<Ob> obs = new ArrayList<>(); int obsN; boolean errObs;
        java.lang.ref.WeakReference<View> nssl;
        final ArrayList<View> qs = new ArrayList<>(); long qsScanAt; boolean qsLogged;
        final ArrayList<Object> cmp = new ArrayList<>(); long cmpScanAt; boolean cmpLogged, cmpErr, homeClockLogged;
        boolean live; float t; long lastMs; int fr; long lastFrame = 0, lastCollect; int sig;
        final Paint pt = new Paint(Paint.ANTI_ALIAS_FLAG), pf = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        final RectF rf = new RectF();
        Bitmap mask; Canvas mc; int[] mpx;
        // snow
        final ArrayList<P> far = new ArrayList<>(), mid = new ArrayList<>(), near = new ArrayList<>();
        float aF, aM, aN; Bitmap pile; int[] pix; float[] A, B; boolean pileDirty;
        // rain
        final ArrayList<P> drops = new ArrayList<>(), parts = new ArrayList<>(), crowns = new ArrayList<>(), beads = new ArrayList<>(), fall = new ArrayList<>(), farR = new ArrayList<>(), nearR = new ArrayList<>();
        float aD, aNR, aFR; float[] sheen = new float[0]; int sheenN; float[] lines = new float[4096];
        // glass
        final ArrayList<P> gd = new ArrayList<>(); float aG; Bitmap scene, mist; Canvas mistC; BitmapShader sceneSh; long sceneAt;
        final Paint lensP = new Paint(Paint.ANTI_ALIAS_FLAG), wipeP = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Matrix mx = new Matrix();
        static final PorterDuffColorFilter SHADOW_CF = new PorterDuffColorFilter(0x4D000000, PorterDuff.Mode.SRC_IN);
        LinearGradient floorG; int floorI = -1;
        // v91: rain on RainSim, fade in / out for every mode
        RainSim rain; boolean winding; float stopT, amp = 1f, ampTo = 1f;
        final RainSim.World world = new RainSim.World() {
            public boolean hit(float x, float y) { return Sim.this.hit(x, y); }
            public int surfaces(long[] keys, float[] rects) {       // v94: water follows these
                int n = 0;
                for (int i = 0; i < obsN && n < keys.length; i++) {
                    Ob o = obs.get(i); if (o.key == 0) continue;
                    keys[n] = o.key; int q = n * 4; rects[q] = o.r.left; rects[q + 1] = o.r.top; rects[q + 2] = o.r.width(); rects[q + 3] = o.r.height(); n++;
                }
                return n;
            }
        };
        final Paint lp = new Paint(Paint.ANTI_ALIAS_FLAG), mp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        final Matrix mm = new Matrix(); final RectF rf2 = new RectF();
        void windDown() { if (!winding) { winding = true; stopT = 0f; } ampTo = 0f; if (rain != null) rain.ampTo = 0f; }
        void resume() { winding = false; stopT = 0f; ampTo = 1f; if (rain != null) rain.ampTo = 1f; }
        void rampIn() { amp = 0f; ampTo = 1f; winding = false; stopT = 0f; if (rain != null) { rain.amp = 0f; rain.ampTo = 1f; } }
        /** 1 while winding down; for rain, until everything has landed and dried; snow / glass fade out over 3 s. */
        float windK() {
            if (rain != null) return rain.drained() ? 0f : Math.max(0f, Math.min(1f, (7f - stopT) / 1f));
            return Math.max(0f, 1f - stopT / 3f);
        }
        /** Bounds of the clock digits among the obstacles (AOD), or null. */
        RectF clockRect() {
            RectF u = null;
            for (int i = 0; i < obsN; i++) { Ob o = obs.get(i); if (o.kind != 2) continue; if (u == null) u = new RectF(o.r); else u.union(o.r); }
            return u;
        }

        Sim(int mode, int wp, int hp, float dp, int bit) {
            this.mode = mode; this.Wp = wp; this.Hp = hp; this.bit = bit;
            W = wp / dp; H = hp / dp;
            GW = (int) Math.ceil(W / 2f); GH = (int) Math.ceil(H / 2f); N = GW * GH;
            solid = new byte[N]; rowCnt = new int[GH];
            mask = Bitmap.createBitmap(GW, GH, Bitmap.Config.ARGB_8888); mc = new Canvas(mask); mpx = new int[N];
            sprites();
            if (mode == 1) { pile = Bitmap.createBitmap(GW, GH, Bitmap.Config.ARGB_8888); pix = new int[N]; A = new float[N]; B = new float[N]; }
            if (mode == 3) {
                mist = Bitmap.createBitmap(Math.max(1, (int) W), Math.max(1, (int) H), Bitmap.Config.ARGB_8888); mistC = new Canvas(mist);
                mistC.drawColor(0x0DC8D7E6); dots(7000);
                wipeP.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT)); wipeP.setStyle(Paint.Style.STROKE); wipeP.setStrokeCap(Paint.Cap.ROUND); wipeP.setColor(0xE6000000);
            }
            if (mode == 2) {
                rain = new RainSim(W, H, world, SystemClock.uptimeMillis() ^ (bit * 7919L));
                rain.ledges = false;     // v95: water collects on the glass only
                rain.cpuFar = farShader() == null;
            }
            lastMs = SystemClock.uptimeMillis();
        }

        float rnd() { return R.nextFloat(); }
        /** Fill the sky at once (first start, or coming back after a pause). */
        void prefill() {
            lastMs = SystemClock.uptimeMillis(); lastFrame = 0;
            int I = Math.max(5, Math.min(100, g("aodwp_wx_amt", 55)));
            amp = ampTo = 1f; winding = false; stopT = 0f;
            if (rain != null) { rain.clearWater(); if (rain.nD < 20) rain.prefill(I, tg()); else { rain.amp = rain.ampTo = 1f; rain.stopT = 0f; } return; }
            if (mode == 2 && drops.size() < 20) {
                int n = (int) ((28 + I * 4.2f) * H / 1000f * 1.1f);
                for (int i = 0; i < n; i++) { P d = np(); d.z = 0.5f + rnd() * 0.5f; d.x = rnd() * W; d.y = rnd() * H; d.vy = 720 + 520 * d.z; d.pass = true; drops.add(d); }
            }
            if (mode >= 2 && farR.size() < 20) {
                int n = (int) ((40 + I * 5) * (mode == 3 ? 1.3f : 1f) * H / 530f);
                for (int i = 0; i < n; i++) { P d = np(); d.x = rnd() * W; d.y = rnd() * H; d.vy = 420 + rnd() * 220; farR.add(d); }
            }
            if (mode == 1 && mid.size() < 20) {
                int n = (int) ((6 + I * 0.75f) * H / 45f);
                for (int i = 0; i < n; i++) { P f = np(); f.r = 0.9f + rnd() * 1.6f; f.x = rnd() * W; f.y = rnd() * H; f.ph = rnd() * 6.28f; f.f = 1.1f + rnd() * 1.3f; f.amp = 5 + rnd() * 12; f.vy = 24 + f.r * 16; f.pass = true; mid.add(f); }
                int m = (int) ((6 + I * 0.55f) * H / 30f);
                for (int i = 0; i < m; i++) { P f = np(); f.r = 0.35f + rnd() * 0.6f; f.x = rnd() * W; f.y = rnd() * H; f.ph = rnd() * 6.28f; f.f = 0.8f + rnd(); f.amp = 3 + rnd() * 6; f.vy = 18 + f.r * 20; f.b = R.nextInt(3); far.add(f); }
            }
        }
        Ob ob() { Ob o; if (obsN < obs.size()) o = obs.get(obsN); else { o = new Ob(); obs.add(o); } obsN++; o.dr = null; o.glass = false; o.rad = 0; o.key = 0; return o; }
        boolean fr(int cx, int cy) { return cx >= 0 && cx < GW && (cy < 0 || (cy < GH && solid[cy * GW + cx] == 0)); }
        boolean useMask = true;
        boolean hit(float x, float y) {
            if (!useMask) { for (int i = 0; i < obsN; i++) { RectF r = obs.get(i).r; if (x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) return true; } return false; }
            int cx = (int) (x / 2), cy = (int) (y / 2); return x >= 0 && y >= 0 && cx < GW && cy < GH && solid[cy * GW + cx] != 0; }
        void setPile(int i, boolean on) { boolean was = solid[i] == 2; if (was == on) return; solid[i] = (byte) (on ? 2 : 0); rowCnt[i / GW] += on ? 1 : -1; pileDirty = true; }

        float gust(int wind) { return wind * (1 + 0.35f * (float) Math.sin(t * 0.37f) + 0.2f * (float) Math.sin(t * 1.13f + 1.7f)) + 4 * (float) Math.sin(t * 0.23f); }
        float swirl(float x, float y) { return 10 * (float) Math.sin(y * 0.012f + t * 0.8f) + 7 * (float) Math.sin(x * 0.019f - t * 0.55f + y * 0.006f); }

        // ---------------------------------------------------- per frame
        void tick(Layer l) {
            long frame = Frame.nanos();          // v88: vsync time, snapped steps (even motion at 120 Hz)
            if (frame == lastFrame) return;
            float dt = Frame.dt(lastFrame, frame, Frame.period(l));
            lastFrame = frame;
            long now = SystemClock.uptimeMillis();
            float dp = l.getResources().getDisplayMetrics().density;
            ctx = l.getContext(); this.dens = dp;
            if (fr % (mode == 2 ? 3 : 2) == 0) { lastCollect = now; refreshObstacles(l, dp); }   // obstacles at 40-60 Hz: only splashes use them
            t += dt; fr++;
            int I = Math.max(5, Math.min(100, g("aodwp_wx_amt", 55)));
            int wind = Math.max(-50, Math.min(50, g("aodwp_wx_wind", 6)));
            boolean pileOn = g("aodwp_wx_pile", 1) == 1;
            if (winding) stopT += dt;
            if (amp < ampTo) amp = Math.min(ampTo, amp + dt / 2.2f); else if (amp > ampTo) amp = Math.max(ampTo, amp - dt / 1.2f);
            if (rain != null) {
                l.getLocationOnScreen(LOC2);
                rain.finger(TD[bit], (TX[bit] - LOC2[0]) / dp, (TY[bit] - LOC2[1]) / dp);
                rain.step(dt, I, wind, tg());
                if (fr % 30 == 0) light(l.getContext(), bit, W, H);      // keeps the light map fresh (rebuilt off the UI thread)
            }
            else if (mode == 1) stepSnow(dt, I, gust(wind), pileOn);
            else if (mode == 2) stepRain(dt, I, gust(wind), pileOn);
            else stepGlass(dt, I, gust(wind), l, dp);
        }

        void refreshObstacles(View l, float dp) {
            obsN = 0;
            if (bit == LOCK) collectLock(this, l, dp); else collectHome(this, l, dp);
            useMask = mode != 2 || aodClockOnly;     // v95: rain only bounces off rectangles; the AOD drop still slides on the glyphs
            if (!useMask) return;
            int h = obsN;
            for (int i = 0; i < obsN; i++) { RectF r = obs.get(i).r; h = h * 31 + (int) r.left / 2; h = h * 31 + (int) r.top / 2; h = h * 31 + (int) r.width() / 2; h = h * 31 + (int) r.height() / 2; }
            if (h == sig && mask != null && fr > 0) return;
            sig = h;
            mask.eraseColor(0);
            paintObs(mc, 0.5f, false);
            mask.getPixels(mpx, 0, GW, 0, 0, GW, GH);
            for (int i = 0; i < N; i++) {
                boolean sol = (mpx[i] >>> 24) > 120;
                if (sol) { if (solid[i] == 2) rowCnt[i / GW]--; solid[i] = 1; }
                else if (solid[i] == 1) solid[i] = 0;
            }
            // snow without support falls off (a swiped page, a notification that left)
            for (int y = GH - 1; y >= 0; y--) {
                if (rowCnt[y] == 0) continue;
                for (int x = 0; x < GW; x++) {
                    int i = y * GW + x;
                    if (solid[i] != 2) continue;
                    if (y + 1 < GH && solid[i + GW] == 0) {
                        setPile(i, false);
                        if (mid.size() < 900 && rnd() < 0.5f) { P f = np(); f.x = x * 2; f.y = y * 2; f.r = 0.8f + rnd(); f.vy = 30 + rnd() * 30; f.f = 2; f.amp = 4; f.ph = rnd() * 6; f.pass = true; mid.add(f); }
                    }
                }
            }
            pileDirty = true;
            for (int j = beads.size() - 1; j >= 0; j--) { P b = beads.get(j); if (!fr(b.cx, b.cy) || fr(b.cx, b.cy + 1) && b.hang < 0) { if (fr(b.cx, b.cy)) { P f = np(); f.x = b.cx * 2 + 1; f.y = b.cy * 2 + 2; f.vy = 30; f.m = b.m; fall.add(f); } beads.remove(j); } }

            if (mode == 3) buildScene(l, dp);
        }

        void paintObs(Canvas c, float k, boolean scene) {
            c.save(); c.scale(k, k);
            pt.setStyle(Paint.Style.FILL); pt.setShader(null); pt.setAlpha(255);
            for (int i = 0; i < obsN; i++) {
                Ob o = obs.get(i);
                pt.setColor(scene && o.glass ? 0x2BFFFFFF : o.col);
                if (o.kind == 0) c.drawRoundRect(o.r, o.rad, o.rad, pt);
                else if (o.kind == 1) c.drawOval(o.r, pt);
                else if (o.kind == 2) c.drawPath(o.path, pt);
                else if (o.dr != null && !noDrawables) {
                    Rect old = o.dr.copyBounds();
                    try { o.dr.setBounds(Math.round(o.r.left), Math.round(o.r.top), Math.round(o.r.right), Math.round(o.r.bottom)); o.dr.draw(c); }
                    catch (Throwable e) { noDrawables = true; log("icon shapes unavailable (" + e.getClass().getSimpleName() + "), using tiles"); c.drawRoundRect(o.r, o.rad, o.rad, pt); }
                    finally { o.dr.setBounds(old); }
                } else c.drawRoundRect(o.r, o.rad, o.rad, pt);
            }
            c.restore();
        }

        // ---------------------------------------------------- snow
        void dep(int cx, int cy) {
            for (int k = 0; k < 6; k++) {
                if (cy + 1 < GH && fr(cx, cy + 1)) { cy++; continue; }
                int d = rnd() < 0.5f ? -1 : 1;
                if (fr(cx + d, cy) && fr(cx + d, cy + 1)) { cx += d; cy++; continue; }
                if (fr(cx - d, cy) && fr(cx - d, cy + 1)) { cx -= d; cy++; continue; }
                break;
            }
            if (cy >= 0 && cy < GH && fr(cx, cy)) setPile(cy * GW + cx, true);
        }

        void stepSnow(float dt, int I, float gw, boolean pileOn) {
            aM += (6 + I * 0.75f) * dt * amp; aF += (6 + I * 0.55f) * dt * amp; aN += (0.12f + I * 0.01f) * dt * amp;
            while (aM >= 1) { aM--; P f = np(); f.r = 0.9f + rnd() * 1.6f; f.x = rnd() * (W + 100) - 50 - gw * 1.5f; f.y = -6; f.ph = rnd() * 6.28f; f.f = 1.1f + rnd() * 1.3f; f.amp = 5 + rnd() * 12; f.vy = 24 + f.r * 16; mid.add(f); }
            while (aF >= 1) { aF--; P f = np(); f.r = 0.35f + rnd() * 0.6f; f.x = rnd() * (W + 60) - 30; f.y = -4; f.ph = rnd() * 6.28f; f.f = 0.8f + rnd(); f.amp = 3 + rnd() * 6; f.vy = 18 + f.r * 20; f.b = R.nextInt(3); far.add(f); }
            while (aN >= 1) { aN--; P f = np(); f.r = 6 + rnd() * 8; f.x = rnd() * (W + 160) - 80 - gw * 2; f.y = -f.r * 2; f.ph = rnd() * 6.28f; f.f = 0.5f + rnd() * 0.6f; f.amp = 14 + rnd() * 18; f.vy = 95 + f.r * 7; f.a = 0.16f + rnd() * 0.2f; near.add(f); }
            int n = 0;
            for (int i = 0; i < far.size(); i++) { P f = far.get(i); f.x += (gw * 0.45f + (float) Math.sin(t * f.f + f.ph) * f.amp) * dt; f.y += f.vy * dt; if (f.y < H + 4) keep(far, i, n++); }
            trim(far, n);
            n = 0;
            float dk = (float) Math.pow(0.04, dt);
            for (int i = 0; i < mid.size(); i++) {
                P f = mid.get(i);
                int pcx = (int) (f.x / 2), pcy = (int) (f.y / 2);
                f.x += (gw * (0.6f + f.r * 0.12f) + swirl(f.x, f.y) * 0.5f + (float) Math.sin(t * f.f + f.ph) * f.amp + f.kx) * dt;
                f.y += (f.vy + (float) Math.sin(t * f.f * 1.6f + f.ph) * 5 + f.ky) * dt;
                f.kx *= dk; f.ky *= dk;
                if (f.y > H + 8 || f.x < -60 || f.x > W + 60) continue;
                int cx = (int) (f.x / 2), cy = (int) (f.y / 2);
                boolean in = f.x >= 0 && f.y >= 0 && cx < GW && cy < GH && solid[cy * GW + cx] != 0;
                if (!in) f.pass = false;
                else if (!f.pass) {
                    if (!pileOn || rnd() >= 0.55f) f.pass = true;
                    else {
                        boolean okp = f.x >= 0 && pcx < GW && pcy >= 0 && pcy < GH && solid[pcy * GW + pcx] == 0;
                        int ox = okp ? pcx : cx, oy = okp ? pcy : cy - 1;
                        dep(ox, oy); if (f.r > 1.4f) dep(ox + (rnd() < 0.5f ? -1 : 1), oy);
                        continue;
                    }
                }
                keep(mid, i, n++);
            }
            trim(mid, n);
            for (int k = 0; k < 24; k++) {
                int i = R.nextInt(N);
                if (solid[i] == 2 && i >= GW && solid[i - GW] == 0 && rnd() < 0.85f) setPile(i, false);
            }
            n = 0;
            for (int i = 0; i < near.size(); i++) { P f = near.get(i); f.x += (gw * 2 + (float) Math.sin(t * f.f + f.ph) * f.amp) * dt; f.y += f.vy * dt; if (f.y < H + 30) keep(near, i, n++); }
            trim(near, n);
            if (pileDirty && fr % 2 == 0) { shadePile(); pileDirty = false; }
        }

        void shadePile() {
            int y0 = GH, y1 = -1;
            for (int y = 0; y < GH; y++) if (rowCnt[y] > 0) { if (y < y0) y0 = y; y1 = y; }
            java.util.Arrays.fill(pix, 0);
            if (y1 < 0) { pile.eraseColor(0); return; }
            y0 = Math.max(0, y0 - 2); y1 = Math.min(GH - 1, y1 + 2);
            for (int i = y0 * GW; i <= y1 * GW + GW - 1; i++) A[i] = solid[i] == 2 ? 1 : 0;
            for (int y = y0; y <= y1; y++) { int o = y * GW; for (int x = 0; x < GW; x++) B[o + x] = (A[o + x] + (x > 0 ? A[o + x - 1] : 0) + (x < GW - 1 ? A[o + x + 1] : 0)) / 3f; }
            for (int y = y0; y <= y1; y++) { int o = y * GW; for (int x = 0; x < GW; x++) { int i = o + x; A[i] = (B[i] + (y > y0 ? B[i - GW] : 0) + (y < y1 ? B[i + GW] : 0)) / 3f; } }
            int fz = (fr >> 4) * 40503;
            for (int y = y0; y <= y1; y++) for (int x = 0; x < GW; x++) {
                int i = y * GW + x; float v = A[i];
                if (v < 0.1f) continue;
                float up = y > y0 ? A[i - GW] : 0, dn = y < y1 ? A[i + GW] : 1;
                float lit = 0.42f + (dn - up) * 1.25f; lit = lit < 0 ? 0 : lit > 1 ? 1 : lit;
                float a = (v - 0.1f) / 0.4f; if (a > 1) a = 1; a = a * a * (3 - 2 * a);
                if (solid[i] == 1) a *= 0.55f;
                if (solid[i] == 2 && up < 0.2f && (((i * 0x9E3779B1) ^ fz) & 0x7fffffff) % 997 < 4) { pix[i] = 0xFFFFFFFF; continue; }
                int r = (int) (170 + 85 * lit), gg = (int) (190 + 65 * lit), b = (int) (222 + 33 * lit), al = (int) (255 * a);
                pix[i] = (al << 24) | (r << 16) | (gg << 8) | b;
            }
            pile.setPixels(pix, 0, GW, 0, 0, GW, GH);
        }

        // ---------------------------------------------------- rain
        void buildSheen() {
            int n = 0;
            for (int y = 1; y < GH; y++) {
                int x = 0;
                while (x < GW) {
                    int i = y * GW + x;
                    if (solid[i] == 1 && solid[i - GW] != 1) {
                        int x0 = x; while (x < GW && solid[y * GW + x] == 1 && solid[(y - 1) * GW + x] != 1) x++;
                        if (x - x0 < 3) continue;
                        if (n + 4 > sheen.length) sheen = java.util.Arrays.copyOf(sheen, sheen.length * 2 + 64);
                        sheen[n++] = x0 * 2 - 0.4f; sheen[n++] = y * 2 + 0.3f; sheen[n++] = x * 2 + 0.4f; sheen[n++] = y * 2 + 0.3f;
                    } else x++;
                }
            }
            sheenN = n;
        }
        float surfY(float x, float y) { for (int k = 0; k < 14 && !hit(x, y + 2); k++) y += 2; return y; }
        void splash(float x, float y, float z, int I) {
            int n = 3 + (int) (rnd() * 5 * z);
            for (int i = 0; i < n && parts.size() < 600; i++) {
                float a = (float) (-Math.PI + 0.35 + rnd() * (Math.PI - 0.7)), s = (60 + rnd() * 170) * z * (0.7f + I / 200f);
                P p = np(); p.x = x; p.y = y - 0.5f; p.vx = (float) Math.cos(a) * s; p.vy = (float) Math.sin(a) * s; p.life = 0.18f + rnd() * 0.22f; parts.add(p);
            }

        }
        void addBead(int bx, int by) {
            for (int j = 0; j < beads.size(); j++) { P q = beads.get(j); if (Math.abs(q.cx - bx) <= 2 && Math.abs(q.cy - by) <= 1) { q.m = Math.min(6, q.m + 0.6f); return; } }
            if (rnd() < 0.25f && beads.size() < 220) { P b = np(); b.cx = bx; b.cy = by; b.m = 1; b.hang = -1; beads.add(b); }
        }
        void stepFarRain(float dt, float gw, int I, float k) {
            aFR += (40 + I * 5) * k * dt;
            while (aFR >= 1) { aFR--; P d = np(); d.x = rnd() * (W + 120) - 60 - gw * 2; d.y = -20 - rnd() * 40; d.vy = 420 + rnd() * 220; farR.add(d); }
            int n = 0;
            for (int i = 0; i < farR.size(); i++) { P d = farR.get(i); d.x += gw * 1.6f * dt; d.y += d.vy * dt; d.vx = gw * 1.6f; if (d.y < H + 20) keep(farR, i, n++); }
            trim(farR, n);
        }
        void stepRain(float dt, int I, float gw, boolean unused) {
            stepFarRain(dt, gw, I, 1);
            aD += (28 + I * 4.2f) * dt; aNR += (0.6f + I * 0.05f) * dt;
            while (aD >= 1) { aD--; P d = np(); d.z = 0.5f + rnd() * 0.5f; d.x = rnd() * (W + 120) - 60 - gw * 3; d.y = -30 - rnd() * 30; d.vy = 720 + 520 * d.z; drops.add(d); }
            while (aNR >= 1) { aNR--; P d = np(); d.x = rnd() * (W + 120) - 60 - gw * 5; d.y = -90; d.vy = 1500 + rnd() * 400; nearR.add(d); }
            float vx = gw * 3;
            int n = 0;
            for (int i = 0; i < drops.size(); i++) {
                P d = drops.get(i);
                float x0 = d.x, y0 = d.y, dx = vx * d.z * dt, dy = d.vy * dt;
                d.x += dx; d.y += dy; d.vx = vx * d.z;
                if (d.y > H + 30) continue;
                float h = -1;
                for (int s = 1; s <= 5; s++) {
                    float tt = s / 5f; boolean hh = hit(x0 + dx * tt, y0 + dy * tt);
                    if (!hh) d.pass = false;
                    else if (!d.pass) { if (rnd() < 0.5f) { h = tt; break; } d.pass = true; }
                }
                if (h >= 0) {
                    float hx = x0 + dx * (h - 0.2f), hy = surfY(hx, Math.max(0, y0 + dy * (h - 0.2f)));
                    splash(hx, hy, d.z, I);
                    continue;
                }
                keep(drops, i, n++);
            }
            trim(drops, n);
            for (int j = beads.size() - 1; j >= 0; j--) {
                P b = beads.get(j);
                if (!fr(b.cx, b.cy)) { beads.remove(j); continue; }
                if (fr(b.cx, b.cy + 1)) {
                    if (b.hang < 0) b.hang = 0;
                    b.hang += dt * (0.5f + b.m * 0.3f);
                    if (b.hang > 0.7f + rnd() * 3) { P f = np(); f.x = b.cx * 2 + 1; f.y = b.cy * 2 + 2 + b.m; f.vy = 20; f.m = b.m; fall.add(f); beads.remove(j); }
                    continue;
                }
                b.hang = -1;
                if (b.m >= 2 && rnd() < 0.04f + b.m * 0.01f) {
                    int d = rnd() < 0.5f ? -1 : 1;
                    if (fr(b.cx + d, b.cy) && fr(b.cx + d, b.cy + 1)) { b.cx += d; b.cy++; }
                    else if (fr(b.cx + d, b.cy)) b.cx += d;
                    else if (fr(b.cx - d, b.cy)) b.cx -= d;
                    b.m -= 0.05f;
                }
            }
            n = 0;
            for (int i = 0; i < fall.size(); i++) {
                P f = fall.get(i);
                f.vy += 1100 * dt; float y0 = f.y; f.y += f.vy * dt;
                if (f.y > H + 10) continue;
                if (hit(f.x, f.y) || hit(f.x, (f.y + y0) / 2)) { splash(f.x, surfY(f.x, y0), 0.6f, 40); continue; }
                keep(fall, i, n++);
            }
            trim(fall, n);
            n = 0;
            for (int i = 0; i < parts.size(); i++) {
                P p = parts.get(i);
                p.life -= dt; if (p.life <= 0) continue;
                p.vy += 1100 * dt; p.x += p.vx * dt; p.y += p.vy * dt;
                if (hit(p.x, p.y)) continue;
                keep(parts, i, n++);
            }
            trim(parts, n);
            n = 0;
            for (int i = 0; i < crowns.size(); i++) { P q = crowns.get(i); q.life += dt; if (q.life <= 0.12f) keep(crowns, i, n++); }
            trim(crowns, n);
            n = 0;
            for (int i = 0; i < nearR.size(); i++) { P d = nearR.get(i); d.x += vx * 1.4f * dt; d.vx = vx * 1.4f; d.y += d.vy * dt; if (d.y < H + 100) keep(nearR, i, n++); }
            trim(nearR, n);
        }

        // ---------------------------------------------------- glass
        void dots(int k) {
            Paint p = pt; p.setShader(null); p.setStyle(Paint.Style.FILL);
            for (int i = 0; i < k; i++) {
                float r = 0.3f + rnd() * rnd() * 1.1f;
                p.setColor(Color.argb((int) (255 * (0.1f + rnd() * 0.22f)), 225, 235, 245));
                mistC.drawCircle(rnd() * W, rnd() * H, r, p);
            }
        }
        static Bitmap wallSmall; static long wallAt; static int wallWhich = -1;
        Bitmap wallpaper(Context c, int which) {
            long now = SystemClock.uptimeMillis();
            if (wallSmall != null && wallWhich == which && now - wallAt < 60000) return wallSmall;
            wallAt = now; wallWhich = which;
            try {
                android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(c);
                Drawable d = null;
                try { d = (Drawable) wm.getClass().getMethod("getDrawable", int.class).invoke(wm, which); } catch (Throwable ignored) {}
                if (d == null) d = wm.getDrawable();
                if (d != null) {
                    int w = Math.max(1, (int) W), h = Math.max(1, (int) H);
                    Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    Canvas cc = new Canvas(b);
                    float iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
                    if (iw <= 0 || ih <= 0) { iw = w; ih = h; }
                    float sc = Math.max(w / iw, h / ih);
                    int dw = Math.round(iw * sc), dh = Math.round(ih * sc);
                    d.setBounds((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2); d.draw(cc);
                    wallSmall = b; return b;
                }
            } catch (Throwable t) { log("glass wallpaper: " + t); }
            wallSmall = null;
            return null;
        }
        void buildScene(View l, float dp) {
            long now = SystemClock.uptimeMillis();
            if (scene != null && now - sceneAt < 1500) return;
            sceneAt = now;
            int w = Math.max(1, (int) W), h = Math.max(1, (int) H);
            if (scene == null) scene = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(scene);
            Bitmap wb = wallpaper(l.getContext(), bit == LOCK ? android.app.WallpaperManager.FLAG_LOCK : android.app.WallpaperManager.FLAG_SYSTEM);
            if (wb != null) c.drawBitmap(wb, 0, 0, null);
            else {
                int c0 = 0xFF0A0F16, c1 = 0xFF1A2633;
                try {
                    android.app.WallpaperColors wc = android.app.WallpaperManager.getInstance(l.getContext()).getWallpaperColors(android.app.WallpaperManager.FLAG_SYSTEM);
                    if (wc != null) { c0 = 0xFF000000 | wc.getPrimaryColor().toArgb(); if (wc.getSecondaryColor() != null) c1 = 0xFF000000 | wc.getSecondaryColor().toArgb(); }
                } catch (Throwable ignored) {}
                Paint p = new Paint(); p.setShader(new LinearGradient(0, 0, 0, h, c0, c1, Shader.TileMode.CLAMP)); c.drawRect(0, 0, w, h, p);
            }
            paintObs(c, 1f, true);
            sceneSh = new BitmapShader(scene, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            lensP.setShader(sceneSh);
        }
        void wipe(float x0, float y0, float x1, float y1, float w) { wipeP.setStrokeWidth(w); mistC.drawLine(x0, y0, x1 + 0.01f, y1, wipeP); }
        void stepGlass(float dt, int I, float gw, View l, float dp) {
            stepFarRain(dt, gw, I, 1.3f * amp);
            if (scene == null) buildScene(l, dp);
            if (fr % 3 == 0) { dots(2); }
            aG += (3 + I * 0.6f) * dt * amp;
            while (aG >= 1) {
                aG--;
                if (gd.size() < 240) { boolean big = rnd() < 0.3f; P d = np(); d.x = rnd() * W; d.y = rnd() * H; d.r = big ? 2.6f + rnd() * 2.6f : 0.9f + rnd() * 1.6f; d.ph = rnd() * 6.28f; d.lim = 5 + rnd() * 2.2f; gd.add(d); }
            }
            for (int i = 0; i < gd.size(); i++) {
                P d = gd.get(i);
                if (d.r >= d.lim || d.vy > 0 || d.go > 0) {
                    d.go -= dt;
                    if (d.go <= 0) { d.go = 0.08f + rnd() * 0.35f; d.vy = rnd() < 0.25f ? 0 : d.r * (9 + rnd() * 12); d.ph += (rnd() - 0.5f) * 1.5f; }
                    float x0 = d.x, y0 = d.y;
                    d.y += d.vy * dt; d.x += (float) Math.sin(d.y * 0.07f + d.ph) * 6 * dt + gw * 0.15f * dt;
                    d.run += d.vy * dt;
                    if (d.vy > 0) wipe(x0, y0, d.x, d.y, d.r * 1.5f);
                    if (d.run > 6 + rnd() * 6 && gd.size() < 270) { d.run = 0; d.r *= 0.982f; P q = np(); q.x = d.x + (rnd() - 0.5f) * 1.4f; q.y = d.y - d.r * 1.1f; q.r = 0.6f + rnd() * 0.9f; q.lim = 99; gd.add(q); }
                    if (d.r < 2.4f) { d.vy = 0; d.go = 0; d.lim = 99; }
                } else if (d.r < d.lim) d.r += 0.12f * dt * (0.4f + I / 100f);
            }
            int cnt = gd.size();
            for (int i = 0; i < cnt; i++) {
                P a = gd.get(i); if (a == null) continue;
                for (int j = i + 1; j < cnt; j++) {
                    P b = gd.get(j); if (b == null) continue;
                    float dx = a.x - b.x, dy = a.y - b.y, s = (a.r + b.r) * 0.85f;
                    if (dx * dx + dy * dy < s * s) {
                        float A2 = a.r * a.r, B2 = b.r * b.r; P big = A2 >= B2 ? a : b;
                        a.x = big.x; a.y = big.y; a.r = (float) Math.sqrt(A2 + B2); a.vy = Math.max(a.vy, b.vy); a.go = Math.max(a.go, b.go); a.lim = Math.min(a.lim, b.lim);
                        gd.set(j, null);
                    }
                }
            }
            int n = 0;
            for (int i = 0; i < cnt; i++) { P d = gd.get(i); if (d != null && d.y < H + 12) keep(gd, i, n++); }
            trim(gd, n);
        }

        // v88: particles are pooled (no allocation per frame in steady state, so no GC pauses in SystemUI / the launcher)
        final ArrayList<P> pool = new ArrayList<>();
        P np() {
            int s = pool.size();
            if (s == 0) return new P();
            P p = pool.remove(s - 1);
            p.x = p.y = p.r = p.ph = p.f = p.amp = p.vy = p.vx = p.kx = p.ky = p.a = p.life = p.z = p.m = p.hang = p.go = p.run = p.lim = 0f;
            p.b = p.cx = p.cy = 0; p.pass = false;
            return p;
        }
        /** Stable partition step: element i is kept at slot n; the one it replaces moves to i (dropped ones end up at the tail). */
        static void keep(ArrayList<P> l, int i, int n) { if (i != n) { P a = l.get(n); l.set(n, l.get(i)); l.set(i, a); } }
        void trim(ArrayList<P> l, int n) { for (int i = l.size() - 1; i >= n; i--) { P p = l.remove(i); if (p != null && pool.size() < 4000) pool.add(p); } }

        // ---------------------------------------------------- drawing
        void lineBuf(int need) { if (lines.length < need) lines = new float[need * 2]; }

        void drawBack(Canvas c, float dp) {
            if (rain != null) { drawRainBack(c, dp); return; }
            if (g("aodwp_wx_depth", 1) != 1) return;
            c.save(); c.scale(dp, dp);
            pt.setShader(null); pt.setStyle(Paint.Style.FILL);
            if (mode == 1) {
                for (int b = 0; b < 3; b++) {
                    pt.setColor(Color.argb((int) (255 * (0.28f + b * 0.16f)), 235, 242, 255));
                    for (int i = 0; i < far.size(); i++) { P f = far.get(i); if (f.b == b) c.drawCircle(f.x, f.y, f.r, pt); }
                }
            } else {
                int n = 0; lineBuf(farR.size() * 4);
                for (int i = 0; i < farR.size(); i++) { P d = farR.get(i); lines[n++] = d.x; lines[n++] = d.y; lines[n++] = d.x - d.vx * 0.02f; lines[n++] = d.y - d.vy * 0.02f; }
                pt.setStyle(Paint.Style.STROKE); pt.setStrokeWidth(0.7f); pt.setColor(0x38C8DCF0); pt.setStrokeCap(Paint.Cap.ROUND);
                c.drawLines(lines, 0, n, pt);
                int I = g("aodwp_wx_amt", 55);
                pt.setStyle(Paint.Style.FILL);
                if (floorG == null || floorI != I) { floorI = I; floorG = new LinearGradient(0, H * 0.5f, 0, H, 0x00AABECD, Color.argb((int) (255 * (0.04f + I * 0.0011f)), 170, 190, 205), Shader.TileMode.CLAMP); }
                pt.setShader(floorG);
                c.drawRect(0, H * 0.5f, W, H, pt); pt.setShader(null);
            }
            c.restore();
        }

        void drawFront(Canvas c, float dp) {
            c.save(); c.scale(dp, dp);
            pt.setShader(null); pt.setStyle(Paint.Style.FILL); pt.setAlpha(255); pf.setColorFilter(null); pf.setAlpha(255);
            if (rain != null) drawWater(c, rain, false);
            else if (mode == 1) drawSnow(c);
            else if (mode == 2) drawRain(c);
            else drawGlass(c);
            c.restore();
        }

        // ---------------------------------------------------- rain (v91): light-catching, atmosphere, water on the UI
        android.content.Context ctx;
        float[] ln = new float[4096];
        void lnBuf(int need) { if (ln.length < need) ln = new float[need * 2]; }
        /** The light paint: the wallpaper's light map (dp space), or a soft sky colour until it's ready. */
        void lightPaint() {
            Shader sh = ctx == null ? null : light(ctx, bit, W, H);
            lp.setShader(sh); lp.setColor(sh != null ? 0xFFFFFFFF : 0xFFC8DCF0);
        }

        void drawRainBack(Canvas c, float dp) {
            RainSim r = rain;
            int I = Math.max(5, Math.min(100, g("aodwp_wx_amt", 55)));
            float a = r.amp;
            if (a <= 0.003f && r.nA == 0) return;
            lightPaint();
            Shader ms = mistShader();
            android.graphics.RuntimeShader as = mistTex != null ? atmShader() : null;
            if (as != null) {        // v94: one dithered pass, mist lit by the scene, drifting on the shared clock (lock and home agree)
                c.save(); c.scale(dp, dp);
                try {
                    float tt = tg(), per = MIST_N;
                    as.setFloatUniform("o1", -((tt * 6f / 3.4f) % per), -((tt * 1.5f / 3.4f) % per));
                    as.setFloatUniform("o2", -((tt * 12f / 2.1f) % per), -((tt * 3.5f / 2.1f) % per));
                    as.setFloatUniform("size", W, H);
                    as.setFloatUniform("k1", 0.16f * a * (0.6f + I / 250f));
                    as.setFloatUniform("grade", (0.10f + I * 0.0011f) * a);
                    as.setFloatUniform("fog", (0.05f + I * 0.0012f) * a);
                    as.setFloatUniform("px", dp);
                    boolean deep = g("aodwp_wx_depth", 1) == 1;   // v95: far rain in the same pass (one full-screen blend, not two)
                    as.setFloatUniform("t", tg() % 300f);
                    as.setFloatUniform("slant", r.wind * 1.5f / 560f);
                    as.setFloatUniform("dens", deep ? Math.max(0f, Math.min(0.95f, (0.42f + I * 0.0050f) * a * Math.min(1.25f, r.inten))) : 0f);
                    as.setFloatUniform("falpha", Math.min(1f, 0.95f + I * 0.001f));
                    as.setInputShader("mist", mistTex);
                    as.setInputShader("light", lp.getShader() != null ? lp.getShader() : flatLight());
                    mp.setShader(as); mp.setAlpha(255); c.drawRect(0, 0, W, H, mp); mp.setShader(null);
                    c.restore();
                    return;
                } catch (Throwable e) { atmBroken = true; atmSh = null; log("atmosphere: " + e); c.restore(); }
            }
            // wet grade: the scene goes a little darker, cooler and flatter while it rains
            pt.setShader(null); pt.setStyle(Paint.Style.FILL); pt.setDither(true); mp.setDither(true);
            pt.setColor(Color.argb(Math.round(255 * (0.10f + I * 0.0011f) * a), 0x16, 0x22, 0x2E));
            c.drawRect(0, 0, Wp, Hp, pt);
            c.save(); c.scale(dp, dp);
            // mist: two banks drifting with the wind at different speeds
            if (ms != null) {
                float dir = r.wind < 0 ? -1f : 1f;
                for (int k = 0; k < 2; k++) {
                    float sc = k == 0 ? 3.4f : 2.1f, sp = (k == 0 ? 6f : 12f) + Math.abs(r.wind) * (k == 0 ? 0.5f : 1.0f), per = MIST_N * sc;
                    mm.setScale(sc, sc);
                    mm.postTranslate(dir * ((t * sp) % per), (t * (k == 0 ? 1.5f : 3.5f)) % per);
                    ms.setLocalMatrix(mm);
                    mp.setShader(ms); mp.setColor(0xFFD9E2EC);
                    mp.setAlpha(Math.round(255 * (k == 0 ? 0.085f : 0.055f) * a * (0.6f + I / 250f)));
                    c.drawRect(0, 0, W, H, mp);
                }
                mp.setShader(null);
            }
            farRain(c, r, I, a);
            // low mist near the ground
            if (floorG == null || floorI != I) { floorI = I; floorG = new LinearGradient(0, H * 0.5f, 0, H, 0x00AABECD, Color.argb((int) (255 * (0.04f + I * 0.0011f)), 170, 190, 205), Shader.TileMode.CLAMP); }
            pt.setShader(floorG); pt.setAlpha(Math.round(255 * a));
            c.drawRect(0, H * 0.5f, W, H, pt); pt.setShader(null); pt.setAlpha(255);
            c.restore();
        }

        void farRain(Canvas c, RainSim r, int I, float a) {
            if (g("aodwp_wx_depth", 1) == 1) {
                android.graphics.RuntimeShader fs = farShader();
                if (fs != null) {
                    try {
                        fs.setFloatUniform("t", tg() % 300f);   // shared clock (lock and home agree); float precision: keep the phase small
                        fs.setFloatUniform("slant", r.wind * 1.5f / 560f);
                        fs.setFloatUniform("dens", Math.max(0f, Math.min(0.95f, (0.42f + I * 0.0050f) * a * Math.min(1.25f, r.inten))));
                        fs.setFloatUniform("alpha", 0.78f + I * 0.0022f);
                        fs.setInputShader("light", lp.getShader() != null ? lp.getShader() : flatLight());
                        mp.setShader(fs); mp.setAlpha(255);
                        c.drawRect(0, 0, W, H, mp);
                        mp.setShader(null);
                    } catch (Throwable e) { farBroken = true; farSh = null; r.cpuFar = true; log("far rain shader: " + e); }
                } else if (r.nA > 0) {
                    int n = 0; lnBuf(r.nA * 4);
                    for (int i = 0; i < r.nA; i++) { ln[n++] = r.aX[i]; ln[n++] = r.aY[i]; ln[n++] = r.aX[i] - r.aVX[i] * 0.02f; ln[n++] = r.aY[i] - r.aV[i] * 0.02f; }
                    lp.setStyle(Paint.Style.STROKE); lp.setStrokeCap(Paint.Cap.ROUND); lp.setStrokeWidth(0.6f); lp.setAlpha(Math.round(255 * 0.40f));
                    c.drawLines(ln, 0, n, lp);
                    lp.setStyle(Paint.Style.FILL);
                }
            }
        }

        /** A water drop sitting on a surface: clear, a little darker, dark refraction rim + highlight (LENS), caught light low down. */
        boolean refr; float dens = 3f;
        final Paint rp = new Paint(Paint.ANTI_ALIAS_FLAG), sp = new Paint(Paint.ANTI_ALIAS_FLAG);
        /** v92: a drop drawn by the lens shader over the captured scene, with a soft contact shadow under it. */
        void refractDrop(Canvas c, float x, float y, float rx, float ry, float tp, float cb, float ct) {
            float r = Math.min(rx, ry);
            sp.setColor(0x29000810); sp.setMaskFilter(shadowBlur(r));
            rf.set(x - rx * 0.95f + r * 0.15f, y - ry * 0.8f + r * 0.35f, x + rx * 0.95f + r * 0.15f, y + ry * 1.05f + r * 0.35f);
            c.drawOval(rf, sp);
            try {
                dropSh.setFloatUniform("c", x, y);
                dropSh.setFloatUniform("rad", rx, ry);
                dropSh.setFloatUniform("shape", tp, cb, ct);
                rp.setShader(dropSh);
                rf.set(x - rx, y - ry, x + rx, y + ry);
                c.drawOval(rf, rp);
            } catch (Throwable t) { dropBroken = true; dropSh = null; refr = false; log("drop draw: " + t); }
        }
        void waterDrop(Canvas c, float x, float y, float rx, float ry, boolean aod) { waterDrop(c, x, y, rx, ry, aod, 0f, 1f, -9f); }
        /** tp narrows the top (teardrop / pendant neck), cb and ct cut it flat at the contact line (in radii from the centre). */
        void waterDrop(Canvas c, float x, float y, float rx, float ry, boolean aod, float tp, float cb, float ct) {
            if (refr && !aod) { refractDrop(c, x, y, rx, ry, tp, cb, ct); return; }
            rf.set(x - rx, y - ry, x + rx, y + ry);
            pt.setShader(null); pt.setStyle(Paint.Style.FILL); pt.setColor(aod ? 0x40000000 : 0x1E00080F);
            c.drawOval(rf, pt);
            pf.setAlpha(aod ? 200 : 255); c.drawBitmap(LENS, null, rf, pf); pf.setAlpha(255);
            rf2.set(x - rx * 0.55f, y + ry * 0.15f, x + rx * 0.55f, y + ry * 0.75f);
            if (aod) { pt.setColor(0x33FFFFFF); c.drawOval(rf2, pt); }
            else { lp.setStyle(Paint.Style.FILL); lp.setAlpha(140); c.drawOval(rf2, lp); }
        }

        /** v95 fallback (no RenderEffect): the glass water as plain lens drops on this layer. */
        void drawGlassPlain(Canvas c, Glass g, float dp, long now) {
            if (g.n == 0) return;
            float a = Math.max(0f, Math.min(1f, (now - g.k * Glass.STEP_NS) / (float) Glass.STEP_NS));
            c.save(); c.scale(dp, dp); c.translate(-LOC2[0] / dp, -LOC2[1] / dp);
            boolean was = refr; refr = false;
            for (int i = 0; i < g.n; i++) {
                float x = g.x[i], y = g.y[i], r = g.r[i];
                if (g.mv[i]) { x = g.px[i] + (x - g.px[i]) * a; y = g.py[i] + (y - g.py[i]) * a; }
                waterDrop(c, x, y, r, g.mv[i] ? r * 1.25f : r * 0.96f, false);
            }
            refr = was;
            c.restore();
        }

        /** Everything wet in front of the UI: trails, beads, rivulets, streaks, splashes, drips, near drops. */
        void drawWater(Canvas c, RainSim r, boolean aod) {
            if (!aod) lightPaint();
            // wet trails: a slightly darker line with a thin highlight on its lit side
            pt.setShader(null); pt.setStyle(Paint.Style.STROKE); pt.setStrokeCap(Paint.Cap.BUTT);
            for (int s = 0; s < r.nS; s++) {
                float l = Math.min(1f, r.sL[s]), w = r.sW[s], o = -w * 0.28f;
                pt.setStrokeWidth(w); pt.setColor(Color.argb(Math.round(255 * (aod ? 0.30f : 0.07f) * l), 10, 20, 30));
                c.drawLine(r.sX0[s], r.sY0[s], r.sX1[s], r.sY1[s], pt);
                pt.setStrokeWidth(Math.max(0.35f, w * 0.3f)); pt.setColor(Color.argb(Math.round(255 * (aod ? 0.30f : 0.20f) * l), 255, 255, 255));
                c.drawLine(r.sX0[s] + o, r.sY0[s], r.sX1[s] + o, r.sY1[s], pt);
            }
            pt.setStrokeCap(Paint.Cap.ROUND);
            refr = !aod && refractOn() && SNAP[bit] != null && dropShader() != null;
            if (refr) { try { dropSh.setInputShader("scene", SNAP[bit]); dropSh.setInputShader("env", lp.getShader() != null ? lp.getShader() : flatLight()); dropSh.setFloatUniform("px", 1f / dens); dropSh.setFloatUniform("alpha", 1f); } catch (Throwable t) { dropBroken = true; dropSh = null; refr = false; log("drop shader: " + t); } }
            for (int j = 0; j < r.nB; j++) {
                float rr = RainSim.beadR(r.bM[j]), x = r.bX[j];
                if (r.bH[j] >= 0) { float ry = rr * (1.15f + Math.min(1.0f, r.bH[j] * 0.6f)); waterDrop(c, x, r.bY[j] + ry * 0.7f, rr, ry, aod, 0.75f, 1f, -0.7f); }   // pendant
                else waterDrop(c, x, r.bY[j] - rr * 0.55f, rr * 1.08f, rr, aod, 0f, 0.55f, -9f);                                                  // sitting dome
            }
            for (int j = 0; j < r.nR; j++) { float rr = RainSim.runR(r.rM[j]); waterDrop(c, r.rX[j], r.rY[j], rr, rr * 1.4f, aod, 0.55f, 1f, -9f); }   // teardrop
            for (int i = 0; i < r.nF; i++) { float rr = RainSim.dripR(r.fM[i]), st = 1 + Math.min(3f, r.fV[i] / 260f); waterDrop(c, r.fX[i], r.fY[i] - rr * st * 0.5f, rr, rr * st, aod, 0.5f, 1f, -9f); }
            if (aod) return;
            int I = Math.max(5, Math.min(100, g("aodwp_wx_amt", 55)));
            // falling drops: three size classes, a faint full-length tail and a brighter head, all in the scene's light
            lp.setStyle(Paint.Style.STROKE); lp.setStrokeCap(Paint.Cap.ROUND);
            lnBuf(r.nD * 4);
            for (int k = 0; k < 3; k++) {
                float lo = k == 0 ? 0f : k == 1 ? 1.0f : 2.0f, hi = k == 0 ? 1.0f : k == 1 ? 2.0f : 99f;
                float wdt = 0.75f + k * 0.42f, a = Math.min(1f, (0.48f + k * 0.16f) * (1.45f - I * 0.0045f));   // v95: light rain stays visible
                for (int pass = 0; pass < 2; pass++) {
                    float lf = pass == 0 ? 1f : 0.42f;
                    int n = 0;
                    for (int i = 0; i < r.nD; i++) {
                        float d = r.dD[i]; if (d < lo || d >= hi) continue;
                        float L = (r.dV[i] * RainSim.EXPO + 2f) * lf, ux = r.dVX[i] / r.dV[i];
                        ln[n++] = r.dX[i]; ln[n++] = r.dY[i]; ln[n++] = r.dX[i] - ux * L; ln[n++] = r.dY[i] - L;
                    }
                    if (n == 0) continue;
                    lp.setStrokeWidth(wdt); lp.setAlpha(Math.round(255 * (pass == 0 ? a * 0.55f : a)));
                    c.drawLines(ln, 0, n, lp);
                }
            }
            // splash droplets
            if (r.nP > 0) {
                int n = 0; lnBuf(r.nP * 4);
                for (int i = 0; i < r.nP; i++) { ln[n++] = r.pX[i]; ln[n++] = r.pY[i]; ln[n++] = r.pX[i] - r.pVX[i] * 0.016f; ln[n++] = r.pY[i] - r.pVY[i] * 0.016f; }
                lp.setStrokeWidth(1.1f); lp.setAlpha(Math.round(255 * 0.85f));
                c.drawLines(ln, 0, n, lp);
            }
            // v97: impact flash: a thin bright sheet along the surface for ~0.1 s
            if (r.nC > 0) {
                int n = 0; lnBuf(r.nC * 4);
                for (int i = 0; i < r.nC; i++) { if (r.cT[i] != 0) continue; float w = r.cS[i] * (0.5f + r.cL[i] * 6f), y = r.cY[i] - 0.4f; ln[n++] = r.cX[i] - w; ln[n++] = y; ln[n++] = r.cX[i] + w; ln[n++] = y; }
                if (n > 0) { lp.setStrokeWidth(0.9f); lp.setAlpha(Math.round(255 * 0.55f)); c.drawLines(ln, 0, n, lp); }
            }
            pf.setAlpha(255);
            // near drops: big, soft, close to the lens
            if (g("aodwp_wx_depth", 1) == 1 && r.nN > 0) {
                int n = 0; lnBuf(r.nN * 4);
                for (int i = 0; i < r.nN; i++) { ln[n++] = r.nX[i]; ln[n++] = r.nY[i]; ln[n++] = r.nX[i] - r.nVX[i] * 0.05f; ln[n++] = r.nY[i] - r.nV[i] * 0.05f; }
                lp.setStrokeWidth(2.4f); lp.setAlpha(Math.round(255 * 0.10f));
                c.drawLines(ln, 0, n, lp);
            }
            lp.setStyle(Paint.Style.FILL); pt.setStyle(Paint.Style.FILL);
        }

        void drawSnow(Canvas c) {
            rf.set(0, 0, GW * 2, GH * 2);
            pf.setColorFilter(SHADOW_CF);
            c.save(); c.translate(0, 1.6f); c.drawBitmap(pile, null, rf, pf); c.restore();
            pf.setColorFilter(null);
            c.drawBitmap(pile, null, rf, pf);
            for (int i = 0; i < mid.size(); i++) {
                P f = mid.get(i); float s = f.r * 1.3f;
                pf.setAlpha((int) (255 * (0.55f + 0.4f * Math.min(1f, (f.r - 0.9f) / 1.6f))));
                rf.set(f.x - s, f.y - s, f.x + s, f.y + s); c.drawBitmap(SPR, null, rf, pf);
            }
            if (g("aodwp_wx_depth", 1) == 1) for (int i = 0; i < near.size(); i++) {
                P f = near.get(i); float s = f.r * 1.5f;
                pf.setAlpha((int) (255 * f.a)); rf.set(f.x - s, f.y - s, f.x + s, f.y + s); c.drawBitmap(SOFT, null, rf, pf);
            }
            pf.setAlpha(255);
        }

        void drawRain(Canvas c) {
            int I = g("aodwp_wx_amt", 55);
            pt.setStyle(Paint.Style.STROKE); pt.setStrokeCap(Paint.Cap.ROUND);
            if (sheenN > 0) { pt.setStrokeWidth(1.1f); pt.setColor(Color.argb((int) (255 * (0.16f + I * 0.0025f)), 255, 255, 255)); c.drawLines(sheen, 0, sheenN, pt); }
            boolean gpu = false;
            lineBuf(drops.size() * 4);
            for (int k = 0; k < 3 && !gpu; k++) {
                float a = 0.26f + k * 0.14f, wdt = 0.7f + k * 0.35f, L = 0.016f + k * 0.004f;
                for (int pass = 0; pass < 2; pass++) {
                    int n = 0; float lf = pass == 0 ? 1f : 0.4f;
                    for (int i = 0; i < drops.size(); i++) {
                        P d = drops.get(i); int bk = d.z < 0.67f ? 0 : d.z < 0.84f ? 1 : 2; if (bk != k) continue;
                        lines[n++] = d.x; lines[n++] = d.y; lines[n++] = d.x - d.vx * L * lf; lines[n++] = d.y - d.vy * L * lf;
                    }
                    pt.setStrokeWidth(wdt);
                    pt.setColor(pass == 0 ? Color.argb((int) (255 * a * 0.5f), 200, 225, 250) : Color.argb((int) (255 * a), 225, 240, 255));
                    c.drawLines(lines, 0, n, pt);
                }
            }
            pt.setStyle(Paint.Style.FILL);
            for (int j = 0; j < beads.size(); j++) {
                P b = beads.get(j); float r = 0.8f + b.m * 0.75f;
                float x = b.cx * 2 + 1, y = b.cy * 2 + 2 - r, ry = r;
                if (b.hang >= 0) { ry = r * (1 + Math.min(1.2f, b.hang * 0.6f)); y = b.cy * 2 + 1 + ry; }
                pt.setColor(0x4778A0BE); rf.set(x - r, y - ry, x + r, y + ry); c.drawOval(rf, pt);
                c.drawBitmap(LENS, null, rf, pf);
            }
            for (int i = 0; i < fall.size(); i++) {
                P f = fall.get(i); float r = 0.9f + f.m * 0.35f, st = 1 + Math.min(3f, f.vy / 260f);
                pt.setColor(0x73AACDEB); rf.set(f.x - r, f.y - r * st * 1.5f, f.x + r, f.y + r * st * 0.5f); c.drawOval(rf, pt);
                c.drawBitmap(LENS, null, rf, pf);
            }
            int n = 0; lineBuf(parts.size() * 4);
            for (int i = 0; i < parts.size(); i++) { P p = parts.get(i); lines[n++] = p.x; lines[n++] = p.y; lines[n++] = p.x - p.vx * 0.012f; lines[n++] = p.y - p.vy * 0.012f; }
            pt.setStyle(Paint.Style.STROKE); pt.setStrokeWidth(0.9f); pt.setColor(0xBFDCEEFF); c.drawLines(lines, 0, n, pt);
            pt.setStrokeWidth(0.8f);
            for (int i = 0; i < crowns.size(); i++) {
                P q = crowns.get(i); float k = q.life / 0.12f, rx = (1.5f + k * 6) * (0.6f + q.z * 0.6f);
                pt.setColor(Color.argb((int) (255 * 0.6f * (1 - k)), 225, 240, 255));
                rf.set(q.x - rx, q.y - rx * 0.5f, q.x + rx, q.y + rx * 0.5f); c.drawArc(rf, 180, 180, false, pt);
            }
            if (g("aodwp_wx_depth", 1) == 1 && !gpu) {
                n = 0; lineBuf(nearR.size() * 4);
                for (int i = 0; i < nearR.size(); i++) { P d = nearR.get(i); lines[n++] = d.x; lines[n++] = d.y; lines[n++] = d.x - d.vx * 0.05f; lines[n++] = d.y - d.vy * 0.05f; }
                pt.setStrokeWidth(2.2f); pt.setColor(0x14D2E6FA); c.drawLines(lines, 0, n, pt);
            }
            pt.setStyle(Paint.Style.FILL);
        }

        void drawGlass(Canvas c) {
            if (mist != null) { rf.set(0, 0, mist.getWidth(), mist.getHeight()); c.drawBitmap(mist, null, rf, pf); }
            pt.setStyle(Paint.Style.FILL);
            float k = 0.3f;
            for (int i = 0; i < gd.size(); i++) {
                P d = gd.get(i); float r = d.r;
                if (r < 1.3f) {
                    pt.setColor(0x38000000); c.drawCircle(d.x, d.y + 0.3f, r, pt);
                    pt.setColor(0xB3FFFFFF); c.drawCircle(d.x - r * 0.3f, d.y - r * 0.3f, r * 0.45f, pt);
                    continue;
                }
                pt.setColor(0x40000000); rf.set(d.x - r * 1.02f, d.y + r * 0.12f - r * 1.05f, d.x + r * 1.02f, d.y + r * 0.12f + r * 1.05f); c.drawOval(rf, pt);
                if (sceneSh != null) { mx.setScale(-k, -k); mx.postTranslate(d.x * (1 + k), d.y * (1 + k)); sceneSh.setLocalMatrix(mx); c.drawCircle(d.x, d.y, r, lensP); }
                rf.set(d.x - r, d.y - r, d.x + r, d.y + r); c.drawBitmap(LENS, null, rf, pf);
            }
        }
    }
}
