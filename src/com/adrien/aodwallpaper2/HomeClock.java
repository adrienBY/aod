package com.adrien.aodwallpaper2;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.animation.PathInterpolator;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * ColorOS 17 home clock: the lock screen's big clock stays at the top of the home screen BEHIND the workspace
 * ("14.29", HGHT near minimum, red first digit, a bit dimmer), partly covered by icons/folders.
 * A plain View inserted in the DragLayer just below the Workspace; it is rendered into a hardware layer and only
 * re-rendered when the minute (or the unlock morph) changes. Every frame it only copies the Workspace scroll
 * (moves with the default page) and fades out outside NORMAL (all apps, overview, edit...).
 * On unlock (Home.ACTION_IN) the digits morph from the lock clock pose (tall) to the home pose, like the reference.
 */
final class HomeClock {
    static final int H_HOME = 1;               // measured on the reference (home digits ~0.3x the lock height)
    static final int W_HOME = 700;             // home digits are bolder (reference f155 vs f057)
    static Layer layer;

    static void install(ClassLoader cl) {
        try {
            Class<?> L = XposedHelpers.findClass("com.android.launcher3.Launcher", cl);
            XposedHelpers.findAndHookMethod(L, "onCreate", "android.os.Bundle", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try { attach((Activity) p.thisObject); } catch (Throwable t) { Hook.log("hclock attach: " + t); }
                }
            });
            XposedHelpers.findAndHookMethod(L, "onResume", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try { Layer l = layer; if (l != null && l.a == p.thisObject) l.resumed(); } catch (Throwable t) { Hook.log("hclock resume: " + t); }
                }
            });
            XposedHelpers.findAndHookMethod(L, "onDestroy", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try { Layer l = layer; if (l != null && l.a == p.thisObject) { l.detach(); layer = null; } } catch (Throwable t) { Hook.log("hclock destroy: " + t); }
                }
            });
            Hook.log("hclock hooks ok");
        } catch (Throwable t) { Hook.log("hclock install: " + t); }
    }

    static int g(Context c, String k, int d) {
        try { return android.provider.Settings.Global.getInt(c.getContentResolver(), k, d); } catch (Throwable t) { return d; }
    }

    static java.lang.reflect.Method method(Class<?> c, String n, Class<?>... pt) {
        for (Class<?> k = c; k != null; k = k.getSuperclass())
            try { java.lang.reflect.Method m = k.getDeclaredMethod(n, pt); m.setAccessible(true); return m; } catch (Throwable ignored) {}
        return null;
    }
    static java.lang.reflect.Field field(Class<?> c, String n) {
        for (Class<?> k = c; k != null; k = k.getSuperclass())
            try { java.lang.reflect.Field f = k.getDeclaredField(n); f.setAccessible(true); return f; } catch (Throwable ignored) {}
        return null;
    }
    static Object call(Object o, String n) {
        try { java.lang.reflect.Method m = method(o.getClass(), n); return m == null ? null : m.invoke(o); } catch (Throwable t) { return null; }
    }
    static View byId(Activity a, String name) {
        try { int id = a.getResources().getIdentifier(name, "id", a.getPackageName()); return id == 0 ? null : a.findViewById(id); }
        catch (Throwable t) { return null; }
    }

    static void attach(Activity a) {
        if (g(a, "aodwp_cos_hclock", 0) != 1) return;
        Object dl = call(a, "getDragLayer");
        if (!(dl instanceof ViewGroup)) dl = byId(a, "drag_layer");
        Object ws = call(a, "getWorkspace");
        if (!(ws instanceof ViewGroup)) ws = byId(a, "workspace");
        if (!(dl instanceof ViewGroup) || !(ws instanceof ViewGroup)) { Hook.log("hclock: no drag layer/workspace"); return; }
        if (layer != null) { try { layer.detach(); } catch (Throwable t) { } layer = null; }
        ViewGroup drag = (ViewGroup) dl;
        Layer l = new Layer(a, (ViewGroup) ws);
        int idx = Math.max(0, drag.indexOfChild((View) ws));       // just below the workspace
        drag.addView(l, idx, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, l.wantHeight()));
        try {   // InsettableFrameLayout would add the system insets as margins: we position in screen space ourselves
            ViewGroup.LayoutParams lp = l.getLayoutParams();
            java.lang.reflect.Field f = field(lp.getClass(), "ignoreInsets");
            if (f != null) { f.setBoolean(lp, true); l.setLayoutParams(lp); }
        } catch (Throwable t) { }
        l.register();
        layer = l;
        Hook.log("hclock attached at " + idx + " in " + drag.getClass().getSimpleName());
    }

    static final class Layer extends View implements ViewTreeObserver.OnPreDrawListener {
        final Activity a;
        final ViewGroup ws;
        final CosClock clock = new CosClock();
        final float[] base = new float[2];
        float morph = 1f, stateA = 1f, lastAlpha = -1f, lastTx = Float.NaN, lastTy = Float.NaN;
        boolean shown = true, on = true, errLogged;
        long minute = -1, outAt;
        ValueAnimator anim, fade;
        BroadcastReceiver timeRx, homeRx;
        // reflection cache
        java.lang.reflect.Method mScrollFor, mStateMgr, mGetState, mShortcuts;
        java.lang.reflect.Field fOrdinal;
        final Object[] pageArg = new Object[1];
        static final Object[] NOARGS = new Object[0];
        int pgKeyW = -1, pgKeyN = -1, pgKeyL = Integer.MIN_VALUE, pgKeyP = -1; float pgScroll;
        // settings cache (refreshed on rebuild triggers, never per frame)
        int sW, sWHome, sHLock, sHHome, sTopPx, sDx, sPage, sMorphMs, sTrack, sTop, sBot, sRed;
        float sSize, sAlphaHome, sAlphaRedHome, sAlphaLock, sScaleHome;

        Layer(Activity a, ViewGroup ws) {
            super(a);
            this.a = a; this.ws = ws;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            setClickable(false); setFocusable(false);
            setWillNotDraw(false);
            setLayerType(LAYER_TYPE_HARDWARE, null);     // rendered once per minute, composited every frame
            mScrollFor = method(ws.getClass(), "getScrollForPage", int.class);
            mStateMgr = method(a.getClass(), "getStateManager");
            readSettings();
        }

        int wantHeight() {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            float size = Math.min(dm.widthPixels, dm.heightPixels) * sSize * Math.max(1f, sScaleHome);
            int hMax = Math.max(sHLock, sHHome);           // glyph bottom ~ (0.243 + (HGHT-50)*0.00325) em below baseline
            return (int) Math.ceil(sTopPx + size * (CosClock.ASC + 0.25f + Math.max(0, hMax - 50) * 0.00325f) + 24 * dm.density);
        }

        void readSettings() {
            Context c = a;
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            on = g(c, "aodwp_cos_hclock", 0) == 1;
            sW = g(c, "aodwp_cos_clock_wght", 560);
            sWHome = g(c, "aodwp_cos_hclock_wght", W_HOME);
            sHLock = g(c, "aodwp_cos_clock_hght", CosClock.H_BIG);
            sHHome = g(c, "aodwp_cos_hclock_hght", H_HOME);
            sSize = g(c, "aodwp_cos_clock_size", CosClock.SIZE_PERMILLE) / 1000f;
            sScaleHome = g(c, "aodwp_cos_hclock_scale", 90) / 100f;
            int eff = g(c, "aodwp_cos_clock_eff", Integer.MIN_VALUE);        // published by SystemUI (lock clock top)
            sTopPx = eff != Integer.MIN_VALUE ? eff : Math.round(g(c, "aodwp_cos_clock_top", 128) * dm.density);
            sTopPx += Math.round(g(c, "aodwp_cos_hclock_dy", 0) * dm.density);
            sDx = Math.round(g(c, "aodwp_cos_clock_dx", 0) * dm.density);
            sPage = g(c, "aodwp_cos_hclock_page", 0);
            sMorphMs = g(c, "aodwp_cos_hclock_morph_ms", 420);
            sTrack = g(c, "aodwp_cos_clock_track", 0);
            sTop = g(c, "aodwp_cos_clock_color", 0xFFF4F4F6);
            sBot = g(c, "aodwp_cos_clock_color2", 0xFFB4B8C1);
            sRed = g(c, "aodwp_cos_clock_accent", CosClock.RED);
            sAlphaLock = g(c, "aodwp_cos_clock_alpha", 255) / 255f;
            sAlphaHome = g(c, "aodwp_cos_hclock_alpha", 150) / 255f;
            sAlphaRedHome = g(c, "aodwp_cos_hclock_red_alpha", 215) / 255f;
            setVisibility(on ? VISIBLE : GONE);
        }

        void register() {
            timeRx = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    try { if (Intent.ACTION_TIME_TICK.equals(i.getAction())) refresh(false); else refresh(true); }
                    catch (Throwable t) { Hook.log("hclock tick: " + t); }
                }
            };
            IntentFilter tf = new IntentFilter(Intent.ACTION_TIME_TICK);
            tf.addAction(Intent.ACTION_TIME_CHANGED); tf.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            a.registerReceiver(timeRx, tf, Context.RECEIVER_NOT_EXPORTED);
            homeRx = new BroadcastReceiver() {      // sent by SystemUI (class Sys / FpDrop) on lock / unlock
                @Override public void onReceive(Context c, Intent i) {
                    try {
                        if (Home.ACTION_OUT.equals(i.getAction())) { outAt = android.os.SystemClock.uptimeMillis(); refresh(true); morphTo(0f, 380, 0); }
                        else { refresh(true); morphTo(1f, sMorphMs, g(a, "aodwp_cos_hclock_delay", 0)); }
                    } catch (Throwable t) { Hook.log("hclock home: " + t); }
                }
            };
            IntentFilter hf = new IntentFilter(Home.ACTION_OUT); hf.addAction(Home.ACTION_IN);
            a.registerReceiver(homeRx, hf, Context.RECEIVER_EXPORTED);
        }

        void detach() {
            try { if (timeRx != null) a.unregisterReceiver(timeRx); } catch (Throwable t) { }
            try { if (homeRx != null) a.unregisterReceiver(homeRx); } catch (Throwable t) { }
            timeRx = homeRx = null;
            if (anim != null) anim.cancel();
            if (fade != null) fade.cancel();
            try { ViewGroup p = (ViewGroup) getParent(); if (p != null) p.removeView(this); } catch (Throwable t) { }
        }

        /** Launcher resumed: if no unlock broadcast arrives soon, settle at the home pose. */
        void resumed() {
            refresh(true);
            postDelayed(new Runnable() { public void run() {
                if (morph < 1f && (anim == null || !anim.isRunning())) morphTo(1f, sMorphMs, 0);
            }}, 700);
        }

        void refresh(boolean settings) {
            if (settings) readSettings();
            minute = System.currentTimeMillis() / 60000L;
            if (rebuild()) invalidate();
        }

        void morphTo(final float target, int ms, int delay) {
            if (anim != null) { anim.cancel(); anim = null; }
            if (morph == target) return;
            ValueAnimator va = ValueAnimator.ofFloat(morph, target);
            va.setDuration(Math.max(1, ms)); va.setStartDelay(Math.max(0, delay));
            va.setInterpolator(new PathInterpolator(0.3f, 0f, 0.1f, 1f));
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator x) {
                    morph = (Float) x.getAnimatedValue();
                    try { if (rebuild()) invalidate(); } catch (Throwable t) { Hook.log("hclock morph: " + t); }
                }
            });
            anim = va; va.start();
        }

        /** Rebuilds the glyphs for the current minute + morph. Coordinates are local (screen pose minus our base). */
        boolean rebuild() {
            if (!on || getWidth() == 0) return false;
            CosClock.basePos(this, base);           // layout position: our own scroll-follow translation is ignored
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            float size = Math.min(dm.widthPixels, dm.heightPixels) * sSize * CosClock.lerp(1f, sScaleHome, morph);
            int h = Math.max(1, Math.min(1000, Math.round(CosClock.lerp(sHLock, sHHome, morph) / 5f) * 5));
            int w = Math.max(1, Math.min(1000, Math.round(CosClock.lerp(sW, sWHome, morph) / 10f) * 10));
            boolean ch = clock.build(a, CosClock.digits(a), w, h, size, morph,
                dm.widthPixels / 2f + sDx - base[0], 0.5f, sTopPx - base[1], sTrack / 1000f, sTop, sBot, sRed);
            if (ch && clock.bottom() > getHeight()) {       // taller than planned (settings changed): grow the layer
                ViewGroup.LayoutParams lp = getLayoutParams();
                if (lp != null) { lp.height = (int) Math.ceil(clock.bottom() + 24 * dm.density); setLayoutParams(lp); }
            }
            return ch;
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            try { if (rebuild()) invalidate(); } catch (Throwable e) { Hook.log("hclock layout: " + e); }
        }

        @Override protected void onDraw(Canvas cv) {
            if (!on) return;
            try { clock.draw(cv, CosClock.lerp(sAlphaLock, sAlphaHome, morph), CosClock.lerp(sAlphaLock, sAlphaRedHome, morph)); }
            catch (Throwable t) { if (!errLogged) { errLogged = true; Hook.log("hclock draw: " + t); } }
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            try { getViewTreeObserver().addOnPreDrawListener(this); } catch (Throwable t) { }
        }
        @Override protected void onDetachedFromWindow() {
            try { getViewTreeObserver().removeOnPreDrawListener(this); } catch (Throwable t) { }
            super.onDetachedFromWindow();
        }

        /** Every frame: follow the default page's scroll, fade with the launcher state. No drawing, no allocation. */
        @Override public boolean onPreDraw() {
            if (!on) return true;
            try {
                long m = System.currentTimeMillis() / 60000L;
                if (m != minute) { minute = m; if (rebuild()) invalidate(); }
                if (ws.getChildCount() == 0) return true;      // pages not bound yet
                int page = Math.min(sPage, ws.getChildCount() - 1);
                View pv0 = ws.getChildAt(page);
                int pl = pv0 == null ? 0 : pv0.getLeft();
                if (ws.getWidth() != pgKeyW || ws.getChildCount() != pgKeyN || pl != pgKeyL || page != pgKeyP) {
                    pgKeyW = ws.getWidth(); pgKeyN = ws.getChildCount(); pgKeyL = pl; pgKeyP = page;   // page scrolls change on layout only
                    if (mScrollFor != null) { pageArg[0] = page; pgScroll = (Integer) mScrollFor.invoke(ws, pageArg); }
                    else pgScroll = pl - ws.getPaddingLeft();
                }
                float tx = pgScroll - ws.getScrollX() + ws.getTranslationX();
                float ty = ws.getTranslationY();
                if (tx != lastTx) { lastTx = tx; setTranslationX(tx); }
                if (ty != lastTy) { lastTy = ty; setTranslationY(ty); }
                boolean show = ws.getVisibility() == VISIBLE && normalState();
                if (show != shown) { shown = show; fadeTo(show ? 1f : 0f); }
                applyAlpha(page);
            } catch (Throwable t) { if (!errLogged) { errLogged = true; Hook.log("hclock frame: " + t); } }
            return true;
        }

        void applyAlpha(int page) {
            float content = ws.getAlpha();
            View pv = ws.getChildAt(page);
            if (pv != null) {
                content *= pv.getAlpha();
                if (mShortcuts == null) mShortcuts = method(pv.getClass(), "getShortcutsAndWidgets");
                Object sw = null;
                try { sw = mShortcuts != null ? mShortcuts.invoke(pv, NOARGS) : null; } catch (Throwable t) { }
                if (sw instanceof View) content *= ((View) sw).getAlpha();
            }
            float al = Math.max(0f, Math.min(1f, stateA * content));
            if (al != lastAlpha) { lastAlpha = al; setAlpha(al); }
        }

        void fadeTo(float target) {
            if (fade != null) fade.cancel();
            ValueAnimator va = ValueAnimator.ofFloat(stateA, target);
            va.setDuration(target > 0 ? 220 : 150);
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator x) {
                    stateA = (Float) x.getAnimatedValue();
                    try { applyAlpha(Math.min(sPage, Math.max(0, ws.getChildCount() - 1))); } catch (Throwable t) { }
                }
            });
            fade = va; va.start();
        }

        /** Launcher3 LauncherState ordinals: 0 NORMAL, 1 SPRING_LOADED, 6 BACKGROUND_APP, 7/8 HINT; others hide. */
        boolean normalState() {
            try {
                if (mStateMgr == null) return true;
                Object sm = mStateMgr.invoke(a, NOARGS);
                if (sm == null) return true;
                if (mGetState == null) mGetState = method(sm.getClass(), "getState");
                Object st = mGetState == null ? null : mGetState.invoke(sm, NOARGS);
                if (st == null) return true;
                if (fOrdinal == null) fOrdinal = field(st.getClass(), "ordinal");
                if (fOrdinal == null) return true;
                int o = fOrdinal.getInt(st);
                return o == 0 || o == 1 || o == 6 || o == 7 || o == 8;
            } catch (Throwable t) { return true; }
        }
    }
}
