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
        log("lock hooks ok");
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
        Layer(Context c, boolean front, int bit) {
            super(c);
            this.front = front; this.bit = bit;
            setId(View.generateViewId());          // ConstraintSet.clone/applyTo refuse children without ids
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setClickable(false); setFocusable(false);
            setWillNotDraw(false);
        }
        final Runnable inv = new Runnable() { public void run() { invalidate(); } };
        final Runnable poll = new Runnable() { public void run() {
            if (!isAttachedToWindow()) return;
            if (front && (running() || vis > 0f)) { invalidate(); if (peer != null) peer.invalidate(); }
            postDelayed(this, 120);
        }};
        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); if (front) { removeCallbacks(poll); postDelayed(poll, 120); } }
        @Override protected void onDetachedFromWindow() { removeCallbacks(poll); super.onDetachedFromWindow(); }
        void kick() { if (running()) { invalidate(); if (peer != null) peer.invalidate(); } }

        boolean running() { return target() > 0f; }

        /** How visible the weather should be now (0 = hidden). */
        float target() {
            String w;
            float a = 1f;
            if (!on(bit)) w = "off";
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
            if (!w.equals(why)) { why = w; if (front) log((bit == LOCK ? "lock" : "home") + (w.isEmpty() ? " running" : " stopped: " + w)); }
            return w.isEmpty() ? a : 0f;
        }

        @Override protected void onDraw(Canvas c) {
            try { frame(c); } catch (Throwable t) { if (!err) { err = true; log((front ? "front" : "back") + " draw: " + t); } }
        }

        void frame(Canvas c) {
            Sim s = front ? sim : (peer != null ? peer.sim : null);
            if (!front) { if (s != null && s.live && !(ThemeFx.gpuRain() && ThemeFx.draw(c, this, false))) s.drawBack(c, getResources().getDisplayMetrics().density); return; }
            float tg = target();
            long nowV = SystemClock.uptimeMillis();
            float dtv = visAt == 0 ? 0.016f : Math.min(0.1f, (nowV - visAt) / 1000f); visAt = nowV;
            vis += (tg - vis) * Math.min(1f, dtv * (tg < vis ? 14f : 10f));
            if (Math.abs(tg - vis) < 0.01f) vis = tg;
            setAlpha(vis); if (peer != null) peer.setAlpha(vis);
            if (vis <= 0f && tg <= 0f) { visAt = 0; if (sim != null && sim.live) { sim.live = false; if (peer != null) peer.invalidate(); } return; }   // keep the piles for later
            int m = mode();
            float dp = getResources().getDisplayMetrics().density;
            if (sim == null || sim.mode != m || sim.Wp != getWidth() || sim.Hp != getHeight()) {
                sim = new Sim(m, getWidth(), getHeight(), dp, bit);
                if (!logged) { logged = true; log("sim " + m + " " + getWidth() + "x" + getHeight() + " cells " + sim.GW + "x" + sim.GH); }
            }
            if (!sim.live) sim.prefill();
            sim.live = true;
            sim.tick(this);
            sim.drawFront(c, dp);
            if (ThemeFx.gpuRain()) ThemeFx.draw(c, this, true);
            if (ThemeFx.gpuRain()) postOnAnimationDelayed(inv, 12); else postInvalidateOnAnimation();   // v86: themes run at 60 fps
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

    static void collectLock(Sim s, View layer, float dp) {
        // Under the shade the lock clock and corner buttons stay "shown" (the scene UI fades them in Compose),
        // so they only count on the bare lock screen.
        boolean lockUi = lockUiAmount() > 0.5f;
        View clock = lockClock != null ? lockClock.get() : null;
        if (lockUi && clock != null && clock.isShown()) {
            try {
                CosClock cc = CosClock.st(clock).draw;
                clock.getLocationOnScreen(LOC); layer.getLocationOnScreen(LOC2);
                Matrix m = new Matrix(); m.setTranslate(LOC[0] - LOC2[0], LOC[1] - LOC2[1]); m.postScale(1f / dp, 1f / dp);
                for (int i = 0; i < 4; i++) {
                    Ob o = s.ob(); o.kind = 2; if (o.path == null) o.path = new Path();
                    cc.glyph[i].transform(m, o.path); o.path.computeBounds(o.r, true);
                    o.col = i == 0 ? g("aodwp_cos_clock_accent", CosClock.RED) : 0xFFE6ECF4;
                }
                if (cc.dotA > 0.5f && cc.dot.width() > 0) {
                    Ob o = s.ob(); o.kind = 1; o.r.set(cc.dot); m.mapRect(o.r); o.col = 0xFFE6ECF4;
                }
            } catch (Throwable t) { if (!s.errObs) { s.errObs = true; log("clock obstacles: " + t); } }
        }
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
            Ob o = s.ob(); o.kind = 0; o.col = 0xFF9FB4CC; o.glass = true;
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
                Ob o = s.ob(); o.kind = 0; o.rad = rad; o.col = 0xFF9FB4CC; o.glass = true;
                if (!rectOf(ch, layer, dp, o.r, 0, 0, ch.getWidth(), h)) s.obsN--; else rowTop = Math.min(rowTop, o.r.top);
            }
        }
        // The quick settings tiles and brightness slider are Compose: read them from its semantics tree.
        if (shadeUp()) {
            if (now - s.cmpScanAt > 250) { s.cmpScanAt = now; scanCompose(s, layer, dp); }
            layer.getLocationInWindow(LOC2);
            for (int i = 0; i < s.cmp.size(); i++) {
                Ob o = s.ob(); o.kind = 0; o.col = 0xFF9FB4CC; o.glass = true;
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
                Ob o = s.ob(); o.kind = 1; o.col = 0xFF9FB4CC; o.glass = true;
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
                    Ob o = s.ob(); o.kind = 2; if (o.path == null) o.path = new Path();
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
                Ob o = s.ob(); o.kind = 0; o.rad = ib.width() / dp * 0.3f; o.col = 0xFF8FA3BC;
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
                Ob o = s.ob(); o.kind = 0; o.rad = pb.width() / dp * 0.3f; o.col = 0xFFB8C4D4; o.glass = true;
                if (!rectOf(v, layer, dp, o.r, pb.left, pb.top, pb.width(), pb.height())) s.obsN--;
                continue;
            }
            if (n.contains("AppWidgetHostView")) {
                Ob o = s.ob(); o.kind = 0; o.rad = widgetRad; o.col = 0xFF9FB4CC; o.glass = true;
                if (!rectOf(v, layer, dp, o.r, 0, 0, v.getWidth(), v.getHeight())) s.obsN--;
                continue;
            }
            if (v instanceof ViewGroup) walkHome(s, (ViewGroup) v, layer, dp, depth + 1);
        }
    }

    // ================================================================ simulation (dp units, port of the draft)
    static final class P { float x, y, r, ph, f, amp, vy, vx, kx, ky, a, life, z, m, hang, go, run, lim; int b, cx, cy; boolean pass; }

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
        boolean live; float t; long lastMs; int fr; long lastFrame = -1, lastCollect; int sig;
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
            lastMs = SystemClock.uptimeMillis();
        }

        float rnd() { return R.nextFloat(); }
        /** Fill the sky at once (first start, or coming back after a pause). */
        void prefill() {
            lastMs = SystemClock.uptimeMillis();
            int I = Math.max(5, Math.min(100, g("aodwp_wx_amt", 55)));
            if (mode == 2 && drops.size() < 20) {
                int n = (int) ((28 + I * 4.2f) * H / 1000f * 1.1f);
                for (int i = 0; i < n; i++) { P d = new P(); d.z = 0.5f + rnd() * 0.5f; d.x = rnd() * W; d.y = rnd() * H; d.vy = 720 + 520 * d.z; d.pass = true; drops.add(d); }
            }
            if (mode >= 2 && farR.size() < 20) {
                int n = (int) ((40 + I * 5) * (mode == 3 ? 1.3f : 1f) * H / 530f);
                for (int i = 0; i < n; i++) { P d = new P(); d.x = rnd() * W; d.y = rnd() * H; d.vy = 420 + rnd() * 220; farR.add(d); }
            }
            if (mode == 1 && mid.size() < 20) {
                int n = (int) ((6 + I * 0.75f) * H / 45f);
                for (int i = 0; i < n; i++) { P f = new P(); f.r = 0.9f + rnd() * 1.6f; f.x = rnd() * W; f.y = rnd() * H; f.ph = rnd() * 6.28f; f.f = 1.1f + rnd() * 1.3f; f.amp = 5 + rnd() * 12; f.vy = 24 + f.r * 16; f.pass = true; mid.add(f); }
                int m = (int) ((6 + I * 0.55f) * H / 30f);
                for (int i = 0; i < m; i++) { P f = new P(); f.r = 0.35f + rnd() * 0.6f; f.x = rnd() * W; f.y = rnd() * H; f.ph = rnd() * 6.28f; f.f = 0.8f + rnd(); f.amp = 3 + rnd() * 6; f.vy = 18 + f.r * 20; f.b = R.nextInt(3); far.add(f); }
            }
        }
        Ob ob() { Ob o; if (obsN < obs.size()) o = obs.get(obsN); else { o = new Ob(); obs.add(o); } obsN++; o.dr = null; o.glass = false; o.rad = 0; return o; }
        boolean fr(int cx, int cy) { return cx >= 0 && cx < GW && (cy < 0 || (cy < GH && solid[cy * GW + cx] == 0)); }
        boolean hit(float x, float y) { int cx = (int) (x / 2), cy = (int) (y / 2); return x >= 0 && y >= 0 && cx < GW && cy < GH && solid[cy * GW + cx] != 0; }
        void setPile(int i, boolean on) { boolean was = solid[i] == 2; if (was == on) return; solid[i] = (byte) (on ? 2 : 0); rowCnt[i / GW] += on ? 1 : -1; pileDirty = true; }

        float gust(int wind) { return wind * (1 + 0.35f * (float) Math.sin(t * 0.37f) + 0.2f * (float) Math.sin(t * 1.13f + 1.7f)) + 4 * (float) Math.sin(t * 0.23f); }
        float swirl(float x, float y) { return 10 * (float) Math.sin(y * 0.012f + t * 0.8f) + 7 * (float) Math.sin(x * 0.019f - t * 0.55f + y * 0.006f); }

        // ---------------------------------------------------- per frame
        void tick(Layer l) {
            long frame = android.view.animation.AnimationUtils.currentAnimationTimeMillis();
            if (frame == lastFrame) return;
            lastFrame = frame;
            long now = SystemClock.uptimeMillis();
            float dt = (now - lastMs) / 1000f; lastMs = now;
            if (dt > 0.25f) dt = 0.016f; else if (dt > 0.05f) dt = 0.05f; else if (dt <= 0) dt = 0.001f;
            float dp = l.getResources().getDisplayMetrics().density;
            if (bit == LOCK || (fr & 1) == 0) { lastCollect = now; refreshObstacles(l, dp); }
            t += dt; fr++;
            int I = Math.max(5, Math.min(100, g("aodwp_wx_amt", 55)));
            int wind = Math.max(-50, Math.min(50, g("aodwp_wx_wind", 6)));
            boolean pileOn = g("aodwp_wx_pile", 1) == 1;
            if (mode == 1) stepSnow(dt, I, gust(wind), pileOn);
            else if (mode == 2) stepRain(dt, I, gust(wind), pileOn);
            else stepGlass(dt, I, gust(wind), l, dp);
        }

        void refreshObstacles(View l, float dp) {
            obsN = 0;
            if (bit == LOCK) collectLock(this, l, dp); else collectHome(this, l, dp);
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
                        if (mid.size() < 900 && rnd() < 0.5f) { P f = new P(); f.x = x * 2; f.y = y * 2; f.r = 0.8f + rnd(); f.vy = 30 + rnd() * 30; f.f = 2; f.amp = 4; f.ph = rnd() * 6; f.pass = true; mid.add(f); }
                    }
                }
            }
            pileDirty = true;
            for (int j = beads.size() - 1; j >= 0; j--) { P b = beads.get(j); if (!fr(b.cx, b.cy) || fr(b.cx, b.cy + 1) && b.hang < 0) { if (fr(b.cx, b.cy)) { P f = new P(); f.x = b.cx * 2 + 1; f.y = b.cy * 2 + 2; f.vy = 30; f.m = b.m; fall.add(f); } beads.remove(j); } }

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
            aM += (6 + I * 0.75f) * dt; aF += (6 + I * 0.55f) * dt; aN += (0.12f + I * 0.01f) * dt;
            while (aM >= 1) { aM--; P f = new P(); f.r = 0.9f + rnd() * 1.6f; f.x = rnd() * (W + 100) - 50 - gw * 1.5f; f.y = -6; f.ph = rnd() * 6.28f; f.f = 1.1f + rnd() * 1.3f; f.amp = 5 + rnd() * 12; f.vy = 24 + f.r * 16; mid.add(f); }
            while (aF >= 1) { aF--; P f = new P(); f.r = 0.35f + rnd() * 0.6f; f.x = rnd() * (W + 60) - 30; f.y = -4; f.ph = rnd() * 6.28f; f.f = 0.8f + rnd(); f.amp = 3 + rnd() * 6; f.vy = 18 + f.r * 20; f.b = R.nextInt(3); far.add(f); }
            while (aN >= 1) { aN--; P f = new P(); f.r = 6 + rnd() * 8; f.x = rnd() * (W + 160) - 80 - gw * 2; f.y = -f.r * 2; f.ph = rnd() * 6.28f; f.f = 0.5f + rnd() * 0.6f; f.amp = 14 + rnd() * 18; f.vy = 95 + f.r * 7; f.a = 0.16f + rnd() * 0.2f; near.add(f); }
            int n = 0;
            for (int i = 0; i < far.size(); i++) { P f = far.get(i); f.x += (gw * 0.45f + (float) Math.sin(t * f.f + f.ph) * f.amp) * dt; f.y += f.vy * dt; if (f.y < H + 4) far.set(n++, f); }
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
                mid.set(n++, f);
            }
            trim(mid, n);
            for (int k = 0; k < 24; k++) {
                int i = R.nextInt(N);
                if (solid[i] == 2 && i >= GW && solid[i - GW] == 0 && rnd() < 0.85f) setPile(i, false);
            }
            n = 0;
            for (int i = 0; i < near.size(); i++) { P f = near.get(i); f.x += (gw * 2 + (float) Math.sin(t * f.f + f.ph) * f.amp) * dt; f.y += f.vy * dt; if (f.y < H + 30) near.set(n++, f); }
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
                P p = new P(); p.x = x; p.y = y - 0.5f; p.vx = (float) Math.cos(a) * s; p.vy = (float) Math.sin(a) * s; p.life = 0.18f + rnd() * 0.22f; parts.add(p);
            }

        }
        void addBead(int bx, int by) {
            for (int j = 0; j < beads.size(); j++) { P q = beads.get(j); if (Math.abs(q.cx - bx) <= 2 && Math.abs(q.cy - by) <= 1) { q.m = Math.min(6, q.m + 0.6f); return; } }
            if (rnd() < 0.25f && beads.size() < 220) { P b = new P(); b.cx = bx; b.cy = by; b.m = 1; b.hang = -1; beads.add(b); }
        }
        void stepFarRain(float dt, float gw, int I, float k) {
            aFR += (40 + I * 5) * k * dt;
            while (aFR >= 1) { aFR--; P d = new P(); d.x = rnd() * (W + 120) - 60 - gw * 2; d.y = -20 - rnd() * 40; d.vy = 420 + rnd() * 220; farR.add(d); }
            int n = 0;
            for (int i = 0; i < farR.size(); i++) { P d = farR.get(i); d.x += gw * 1.6f * dt; d.y += d.vy * dt; d.vx = gw * 1.6f; if (d.y < H + 20) farR.set(n++, d); }
            trim(farR, n);
        }
        void stepRain(float dt, int I, float gw, boolean unused) {
            stepFarRain(dt, gw, I, 1);
            aD += (28 + I * 4.2f) * dt; aNR += (0.6f + I * 0.05f) * dt;
            while (aD >= 1) { aD--; P d = new P(); d.z = 0.5f + rnd() * 0.5f; d.x = rnd() * (W + 120) - 60 - gw * 3; d.y = -30 - rnd() * 30; d.vy = 720 + 520 * d.z; drops.add(d); }
            while (aNR >= 1) { aNR--; P d = new P(); d.x = rnd() * (W + 120) - 60 - gw * 5; d.y = -90; d.vy = 1500 + rnd() * 400; nearR.add(d); }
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
                drops.set(n++, d);
            }
            trim(drops, n);
            for (int j = beads.size() - 1; j >= 0; j--) {
                P b = beads.get(j);
                if (!fr(b.cx, b.cy)) { beads.remove(j); continue; }
                if (fr(b.cx, b.cy + 1)) {
                    if (b.hang < 0) b.hang = 0;
                    b.hang += dt * (0.5f + b.m * 0.3f);
                    if (b.hang > 0.7f + rnd() * 3) { P f = new P(); f.x = b.cx * 2 + 1; f.y = b.cy * 2 + 2 + b.m; f.vy = 20; f.m = b.m; fall.add(f); beads.remove(j); }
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
                fall.set(n++, f);
            }
            trim(fall, n);
            n = 0;
            for (int i = 0; i < parts.size(); i++) {
                P p = parts.get(i);
                p.life -= dt; if (p.life <= 0) continue;
                p.vy += 1100 * dt; p.x += p.vx * dt; p.y += p.vy * dt;
                if (hit(p.x, p.y)) continue;
                parts.set(n++, p);
            }
            trim(parts, n);
            n = 0;
            for (int i = 0; i < crowns.size(); i++) { P q = crowns.get(i); q.life += dt; if (q.life <= 0.12f) crowns.set(n++, q); }
            trim(crowns, n);
            n = 0;
            for (int i = 0; i < nearR.size(); i++) { P d = nearR.get(i); d.x += vx * 1.4f * dt; d.vx = vx * 1.4f; d.y += d.vy * dt; if (d.y < H + 100) nearR.set(n++, d); }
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
            stepFarRain(dt, gw, I, 1.3f);
            if (scene == null) buildScene(l, dp);
            if (fr % 3 == 0) { dots(2); }
            aG += (3 + I * 0.6f) * dt;
            while (aG >= 1) {
                aG--;
                if (gd.size() < 240) { boolean big = rnd() < 0.3f; P d = new P(); d.x = rnd() * W; d.y = rnd() * H; d.r = big ? 2.6f + rnd() * 2.6f : 0.9f + rnd() * 1.6f; d.ph = rnd() * 6.28f; d.lim = 5 + rnd() * 2.2f; gd.add(d); }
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
                    if (d.run > 6 + rnd() * 6 && gd.size() < 270) { d.run = 0; d.r *= 0.982f; P q = new P(); q.x = d.x + (rnd() - 0.5f) * 1.4f; q.y = d.y - d.r * 1.1f; q.r = 0.6f + rnd() * 0.9f; q.lim = 99; gd.add(q); }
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
            for (int i = 0; i < cnt; i++) { P d = gd.get(i); if (d != null && d.y < H + 12) gd.set(n++, d); }
            trim(gd, n);
        }

        static void trim(ArrayList<P> l, int n) { for (int i = l.size() - 1; i >= n; i--) l.remove(i); }

        // ---------------------------------------------------- drawing
        void lineBuf(int need) { if (lines.length < need) lines = new float[need * 2]; }

        void drawBack(Canvas c, float dp) {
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
                pt.setShader(new LinearGradient(0, H * 0.5f, 0, H, 0x00AABECD, Color.argb((int) (255 * (0.04f + I * 0.0011f)), 170, 190, 205), Shader.TileMode.CLAMP));
                c.drawRect(0, H * 0.5f, W, H, pt); pt.setShader(null);
            }
            c.restore();
        }

        void drawFront(Canvas c, float dp) {
            c.save(); c.scale(dp, dp);
            pt.setShader(null); pt.setStyle(Paint.Style.FILL); pt.setAlpha(255); pf.setColorFilter(null); pf.setAlpha(255);
            if (mode == 1) drawSnow(c);
            else if (mode == 2) drawRain(c);
            else drawGlass(c);
            c.restore();
        }

        void drawSnow(Canvas c) {
            rf.set(0, 0, GW * 2, GH * 2);
            pf.setColorFilter(new PorterDuffColorFilter(0x4D000000, PorterDuff.Mode.SRC_IN));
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
            boolean gpu = ThemeFx.gpuOk();   // v86: the theme shader draws the streaks, the sim only splashes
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
