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
    static final int H_HOME = 140;             // v104: a bit taller than the reference's 1 (user)
    static final int W_HOME = 700;             // home digits are bolder (reference f155 vs f057)
    static Layer layer;

    static void install(ClassLoader cl) {
        try {
            Class<?> L = XposedHelpers.findClass("com.android.launcher3.Launcher", cl);
            XposedHelpers.findAndHookMethod(L, "onCreate", "android.os.Bundle", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try { attach((Activity) p.thisObject); } catch (Throwable t) { Hook.log("hclock attach: ", t); }
                }
            });
            XposedHelpers.findAndHookMethod(L, "onResume", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Layer l = layer;
                        if (l != null && l.a == p.thisObject) l.resumed();
                        // v102: switched on while the launcher was running -> create it now (was only done in onCreate)
                        else if (g((Activity) p.thisObject, "aodwp_cos_hclock", 0) == 1) attach((Activity) p.thisObject);
                    } catch (Throwable t) { Hook.log("hclock resume: ", t); }
                }
            });
            XposedHelpers.findAndHookMethod(L, "onPause", new XC_MethodHook() {      // v109: an app or recents on top
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try { Layer l = layer; if (l != null && l.a == p.thisObject) l.report(false); } catch (Throwable t) { }
                }
            });
            XposedHelpers.findAndHookMethod(L, "onDestroy", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try { Layer l = layer; if (l != null && l.a == p.thisObject) { l.detach(); layer = null; } } catch (Throwable t) { Hook.log("hclock destroy: ", t); }
                }
            });
            Hook.log("hclock hooks ok");
        } catch (Throwable t) { Hook.log("hclock install: ", t); }
    }

    /** Direct read: these follow values SystemUI published a moment ago, before the cache's observer may have run. */
    static int g(Context c, String k, int d) { return Cfg.direct(c, k, d); }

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
        // v101: the wallpaper (SystemUI WallClock) plays the unlock morph; this copy waits parked at alpha 0 in the home
        // pose and rises on the shared uptime clock for a constant-coverage crossfade (handAt)
        float handMul = 1f; boolean parked, visLogged = true, visNow; ValueAnimator handAnim; long parkedAt, handSetAt;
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
            CosClock.glassCut(g(c, "aodwp_cos_clock_glass_opsz", 6), g(c, "aodwp_cos_clock_glass_bold", 47), g(c, "aodwp_cos_clock_glass_digits", 1));
            CosClock.gAccent = g(c, "aodwp_cos_clock_glass_accent", 0) == 1; CosClock.glassRead(g(c, "aodwp_cos_clock_style", 0), g(c, "aodwp_cos_clock_glass_fill", 40),
                g(c, "aodwp_cos_clock_glass_rim", 55), g(c, "aodwp_cos_clock_glass_w", 50));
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
            int[] dg2 = Tone.digits(c);
            sTop = dg2[0];
            sBot = dg2[1];
            if (g(c, "aodwp_cos_clock_style", 0) == 2) {       // v140: Adaptive - colours SystemUI measured on the home wallpaper
                int at = g(c, "aodwp_cos_adapt_home_t", 0), ab = g(c, "aodwp_cos_adapt_home_b", 0);
                if (at != 0 && ab != 0) { sTop = at; sBot = ab; }
            }
            sRed = Tone.accent(c);
            sAlphaLock = g(c, "aodwp_cos_clock_alpha", 255) / 255f;
            int la = g(c, "aodwp_cos_clock_alpha", 255);                      // v104: same opacity as the lock clock
            sAlphaHome = g(c, "aodwp_cos_hclock_alpha", la) / 255f;
            sAlphaRedHome = g(c, "aodwp_cos_hclock_red_alpha", la) / 255f;
            setVisibility(on ? VISIBLE : GONE);
        }

        void register() {
            timeRx = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    try { if (Intent.ACTION_TIME_TICK.equals(i.getAction())) refresh(false); else refresh(true); }
                    catch (Throwable t) { Hook.log("hclock tick: ", t); }
                }
            };
            IntentFilter tf = new IntentFilter(Intent.ACTION_TIME_TICK);
            tf.addAction(Intent.ACTION_TIME_CHANGED); tf.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            a.registerReceiver(timeRx, tf, Context.RECEIVER_NOT_EXPORTED);
            homeRx = new BroadcastReceiver() {      // sent by SystemUI (class Sys / FpDrop) on lock / unlock
                @Override public void onReceive(Context c, Intent i) {
                    try {
                        String act = i.getAction();
                        kgAt = 0;
                        boolean wp = g(a, "aodwp_wclock_unlock", 1) == 1;
                        if (WallClockHand.ACTION.equals(act)) { if (i.getBooleanExtra("ask", false)) { report(vis()); return; } onHand(i.getLongExtra("at", 0L)); return; }
                        if (Home.ACTION_OUT.equals(act)) {
                            outAt = android.os.SystemClock.uptimeMillis(); refresh(true);
                            if (wp && g(a, "aodwp_wclock_lockmorph", 1) == 1) {   // v109d: also mid hand-off (the wallpaper morphs from its own copy)   // v109: the wallpaper grows it into the AOD clock
                                long at = i.getLongExtra("at", 0L), now = android.os.SystemClock.uptimeMillis();
                                long d = at > 0 && now - at < 1000 ? Math.max(0L, at + g(a, "aodwp_wclock_lockmorph_hide", 70) - now) : 50L;
                                parked = true; parkedAt = now;
                                postDelayed(new Runnable() { public void run() { if (parked) parkNow(); } }, d);
                                Hook.log("hclock: lock morph, hiding in " + d + " ms");
                            } else if (wp) park(150);                // v101: fades out with the home, no morph into the lock pose
                            else morphTo(0f, 380, 0);
                        } else {
                            refresh(true);
                            if (i.getBooleanExtra("wpu", false)) {   // the wallpaper owns this unlock
                                if (android.os.SystemClock.uptimeMillis() - handSetAt > 2000) parkNow();   // (hand-off not already scheduled)
                                if (anim != null) { anim.cancel(); anim = null; }
                                if (morph != 1f) { morph = 1f; if (rebuild()) invalidate(); }
                                reply();
                                final long pa = parkedAt;
                                postDelayed(new Runnable() { public void run() {
                                    if (parked && parkedAt == pa && (handAnim == null || !handAnim.isStarted())) { Hook.log("hclock: no hand-off -> fade in"); unpark(220); }
                                }}, 1800);
                            } else if (wp) {                         // unlock the wallpaper does not animate: just come back
                                if (anim != null) { anim.cancel(); anim = null; }
                                if (morph != 1f) { morph = 1f; if (rebuild()) invalidate(); }
                                unpark(220);
                            } else morphTo(1f, sMorphMs, g(a, "aodwp_cos_hclock_delay", 0));
                        }
                    } catch (Throwable t) { Hook.log("hclock home: ", t); }
                }
            };
            IntentFilter hf = new IntentFilter(Home.ACTION_OUT); hf.addAction(Home.ACTION_IN); hf.addAction(WallClockHand.ACTION);
            a.registerReceiver(homeRx, hf, Context.RECEIVER_EXPORTED);
        }

        void detach() {
            try { if (timeRx != null) a.unregisterReceiver(timeRx); } catch (Throwable t) { }
            try { if (homeRx != null) a.unregisterReceiver(homeRx); } catch (Throwable t) { }
            timeRx = homeRx = null;
            if (anim != null) anim.cancel();
            if (fade != null) fade.cancel();
            if (handAnim != null) handAnim.cancel();
            try { ViewGroup p = (ViewGroup) getParent(); if (p != null) p.removeView(this); } catch (Throwable t) { }
        }

        /** Launcher resumed: if no unlock broadcast arrives soon, settle at the home pose. */
        /** v110: the clock is on screen for the user: shown, opaque, its page, and no keyguard over the launcher. */
        boolean vis() { return on && lastAlpha > 0.5f && Math.abs(lastTx) < 2f && isShown() && !kgLocked(); }
        /** Is the keyguard up? A call into system_server, asked on every launcher frame: one answer serves 100 ms, and a
         *  frame that used a cached one is checked again afterwards (the last frame of an animation must not keep it). */
        boolean kgVal, kgPosted; long kgAt;
        boolean kgLocked() {
            long now = android.os.SystemClock.uptimeMillis();
            if (kgAt != 0 && now - kgAt < 100) {
                if (!kgPosted) { kgPosted = true; postDelayed(KG_CHECK, 120); }
                return kgVal;
            }
            try { kgVal = ((android.app.KeyguardManager) a.getSystemService(Context.KEYGUARD_SERVICE)).isKeyguardLocked(); }
            catch (Throwable t) { kgVal = false; }
            kgAt = now;
            return kgVal;
        }
        final Runnable KG_CHECK = new Runnable() { public void run() {
            kgPosted = false; kgAt = 0;
            boolean vn = vis();
            if (vn != visNow) report(vn);
        } };
        void resumed() {
            kgAt = 0;
            Cfg.reload();                                  // changes made while the launcher was in the background
            refresh(true);
            postDelayed(new Runnable() { public void run() { kgAt = 0; report(vis()); } }, 80);   // v110: always tell (state is per process)
            postDelayed(new Runnable() { public void run() {
                if (morph < 1f && (anim == null || !anim.isRunning())) morphTo(1f, sMorphMs, 0);
                if (parked && (handAnim == null || !handAnim.isStarted()) && android.os.SystemClock.uptimeMillis() - parkedAt > 1500) unpark(220);
            }}, 700);
        }

        // ---- v101 parking / hand-off
        void parkNow() {
            if (handAnim != null) { handAnim.cancel(); handAnim = null; }
            parked = true; parkedAt = android.os.SystemClock.uptimeMillis(); handMul = 0f;
            applyAlphaNow();
        }
        void park(int ms) { Hook.log("hclock: park (lock)"); parked = true; parkedAt = android.os.SystemClock.uptimeMillis(); animHand(0f, ms, 0, false); }
        void unpark(int ms) { Hook.log("hclock: unpark from hand=" + handMul); animHand(1f, ms, 0, true); }
        /** SystemUI's hand-off time (uptime ms, same clock in every process); 0 = the wallpaper is not animating. */
        void onHand(long at) {
            if (at == 0L) { if (parked) unpark(150); return; }
            long d = Math.max(0L, at - android.os.SystemClock.uptimeMillis());
            if (handMul != 0f) parkNow();
            handSetAt = android.os.SystemClock.uptimeMillis();
            animHand(1f, Math.max(1, g(a, "aodwp_wclock_unlock_hand_ms", 150)), d, true);
            Hook.log("hclock: hand-off in " + d + " ms");
        }
        void animHand(final float target, int ms, long delay, final boolean done) {
            if (handAnim != null) { handAnim.cancel(); handAnim = null; }
            if (handMul == target && delay == 0) { if (done) parked = false; return; }
            ValueAnimator va = ValueAnimator.ofFloat(handMul, target);
            va.setDuration(Math.max(1, ms)); va.setStartDelay(delay);
            va.setInterpolator(new android.view.animation.LinearInterpolator());   // the wallpaper's share assumes x linear in time
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator x) { handMul = (Float) x.getAnimatedValue(); applyAlphaNow(); }
            });
            va.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationStart(android.animation.Animator x) {
                    if (done && delay > 0) { int[] l = new int[2]; getLocationOnScreen(l);
                        Hook.log("hclock: hand-off start, clock on screen " + Math.round(l[0] + clock.bounds.left + getTranslationX()) + ","
                            + Math.round(l[1] + clock.bounds.top + getTranslationY()) + " " + Math.round(clock.bounds.width()) + "x" + Math.round(clock.bounds.height())); }
                }
                @Override public void onAnimationEnd(android.animation.Animator x) { if (done && handMul >= 1f) parked = false; }
            });
            handAnim = va; va.start();
        }
        void applyAlphaNow() {
            try { applyAlpha(Math.min(sPage, Math.max(0, ws.getChildCount() - 1))); } catch (Throwable t) { }
        }
        /** v109: SystemUI keeps the last report (the lock morph only starts from a clock that is on screen). */
        void report(boolean vis) {
            visNow = vis;
            try {
                a.sendBroadcast(new Intent(WallClockHand.STATE).setPackage("com.android.systemui").putExtra("kind", "state")
                    .putExtra("vis", vis).addFlags(Intent.FLAG_RECEIVER_FOREGROUND));
            } catch (Throwable t) { Hook.log("hclock report: ", t); }
        }
        /** Answer HOME_IN: is the clock on screen right now (page, launcher state), and its page offset. */
        void reply() {
            boolean vis = false; float tx = 0f, ty = 0f;
            try {
                if (on && isAttachedToWindow() && ws.getVisibility() == VISIBLE && normalState() && ws.getChildCount() > 0) {
                    int page = Math.min(sPage, ws.getChildCount() - 1);
                    View pv0 = ws.getChildAt(page);
                    float sc;
                    if (mScrollFor != null) { pageArg[0] = page; sc = (Integer) mScrollFor.invoke(ws, pageArg); }
                    else sc = (pv0 == null ? 0 : pv0.getLeft()) - ws.getPaddingLeft();
                    tx = sc - ws.getScrollX() + ws.getTranslationX();
                    ty = ws.getTranslationY();
                    vis = Math.abs(tx) < 2f && Math.abs(ty) < 2f;
                }
            } catch (Throwable t) { Hook.log("hclock reply: ", t); }
            try {
                a.sendBroadcast(new Intent(WallClockHand.STATE).setPackage("com.android.systemui")
                    .putExtra("vis", vis).putExtra("tx", tx).putExtra("ty", ty).addFlags(Intent.FLAG_RECEIVER_FOREGROUND));
            } catch (Throwable t) { Hook.log("hclock reply send: ", t); }
            Hook.log("hclock: parked for the wallpaper unlock, on screen=" + vis + " tx=" + tx + " ty=" + ty);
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
                    try { if (rebuild()) invalidate(); } catch (Throwable t) { Hook.log("hclock morph: ", t); }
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
            clock.matK = Mat.id(Mat.CLOCK) != 0 ? 1f : 0f;     // v104: the lock clock's material too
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
            try { if (rebuild()) invalidate(); } catch (Throwable e) { Hook.log("hclock layout: ", e); }
        }

        @Override protected void onDraw(Canvas cv) {
            if (!on) return;
            try {
                if (clock.matK > 0f) Mat.watch(this);      // v104: redraw once the material bitmap is generated
                float am = CosClock.lerp(sAlphaLock, sAlphaHome, morph), ar = CosClock.lerp(sAlphaLock, sAlphaRedHome, morph);
                clock.draw(cv, am, ar); }
            catch (Throwable t) { if (!errLogged) { errLogged = true; Hook.log("hclock draw: ", t); } }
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
                boolean vn = on && show && Math.abs(tx) < 2f && Math.abs(ty) < 2f && handMul > 0.5f && !kgLocked();   // v109: tell SystemUI
                if (vn != visNow) report(vn);
                applyAlpha(page);
            } catch (Throwable t) { if (!errLogged) { errLogged = true; Hook.log("hclock frame: ", t); } }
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
            float al = Math.max(0f, Math.min(1f, stateA * content * handMul));
            if ((al > 0.02f) != visLogged) { visLogged = al > 0.02f;      // v103: why it is (not) visible
                Hook.log("hclock: " + (visLogged ? "visible" : "hidden") + " alpha=" + al + " state=" + stateA + " content=" + content
                    + " hand=" + handMul + " parked=" + parked + " shown=" + isShown() + " on=" + on + " page=" + page + " tx=" + lastTx
                    + " clock " + clock.bounds.toShortString() + " h=" + getHeight()); }
            if (al != lastAlpha) { lastAlpha = al; setAlpha(al); }
            // v109c: also report from here: after the unlock hand-off nothing redraws the static clock, so the per-frame
            // check never saw it come back and the next lock found "not on screen"
            boolean vn = vis();
            if (vn != visNow) report(vn);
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

/** v101: intent actions shared by SystemUI (WallClock) and the launcher (HomeClock); no Xposed classes here. */
final class WallClockHand {
    static final String ACTION = "fr.adrien.aodwp.HCLOCK_HAND", STATE = "fr.adrien.aodwp.HCLOCK_STATE";
    private WallClockHand() {}
}
