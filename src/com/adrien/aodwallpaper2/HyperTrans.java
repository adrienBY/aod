package com.adrien.aodwallpaper2;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.RectF;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Pair;
import android.view.Choreographer;
import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import java.lang.ref.WeakReference;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * HyperOS-style app open / close transitions for the Nothing launcher (Launcher3 / quickstep).
 * Everything is a spring: mass 1, stiffness = (2*PI/response)^2, damping ratio.
 * See /home/claude/study/htrans_impl.md for hook points and tuning keys.
 */
class HyperTrans {
    static final String T = "HyperTrans: ";
    static final String ANIM_RUNNER = "com.android.launcher3.remoteanimations.SpringAnimRunner";
    static final String RECTF_ANIM = "com.android.quickstep.util.RectFSpringAnim";
    static final String ASYNC_ANIM = "o8.j";          // async RectFSpringAnim subclass (obfuscated)
    static final String QTM = "com.android.launcher3.QuickstepTransitionManager";
    static final String DEPTH = "com.android.quickstep.util.BaseDepthControllerImpl";
    static final String LAUNCHER = "com.android.launcher3.Launcher";

    // ---------------------------------------------------------------- settings (cached 400 ms)
    // Lucent.g is already cached (1 s, thread-safe). The old private HashMap here was also hit from the
    // animation thread (getWindowAlpha) and the main thread: unsafe.
    static int g(String k, int d) { return Lucent.g(k, d); }
    static boolean on() { return g("aodwp_htrans", 1) != 0; }

    // ---------------------------------------------------------------- spring math
    /** unit step response of x'' = -k(x-1) - c x', k=w^2, c=2 z w, x(0)=0, v(0)=0. */
    static double step(double z, double resp, double t) {
        double w = 2 * Math.PI / resp;
        if (t <= 0) return 0;
        if (Math.abs(z - 1.0) < 1e-4) {
            return 1 - (1 + w * t) * Math.exp(-w * t);
        } else if (z < 1) {
            double wd = w * Math.sqrt(1 - z * z);
            return 1 - Math.exp(-z * w * t) * (Math.cos(wd * t) + (z * w / wd) * Math.sin(wd * t));
        } else {
            double s = Math.sqrt(z * z - 1);
            double r1 = -w * (z - s), r2 = -w * (z + s);
            return 1 - (r2 * Math.exp(r1 * t) - r1 * Math.exp(r2 * t)) / (r2 - r1);
        }
    }

    static Method mDurScale;
    static float stiff(double resp) {
        double k = Math.pow(2 * Math.PI / resp, 2);
        try {
            if (mDurScale == null) mDurScale = ValueAnimator.class.getMethod("getDurationScale");
            float sc = (Float) mDurScale.invoke(null);
            if (sc > 0.01f && ValueAnimator.areAnimatorsEnabled()) k /= sc;   // same as k9.k.b
        } catch (Throwable t) { }
        return (float) k;
    }

    /** TimeInterpolator following a spring step response; duration = time to settle. */
    static class SpringInterp implements TimeInterpolator {
        final double z, r; final long dur;
        SpringInterp(double z, double r) {
            this.z = z; this.r = r;
            double last = 0;
            for (double t = 0; t < 3.0; t += 0.004) if (Math.abs(1 - step(z, r, t)) >= 0.003) last = t;
            dur = Math.max(80, (long) ((last + 0.008) * 1000));
        }
        public float getInterpolation(float f) {
            if (f >= 1f) return 1f;
            if (f <= 0f) return 0f;
            return (float) step(z, r, f * dur / 1000.0);
        }
    }

    // ---------------------------------------------------------------- window alpha tables
    /** table[i] = alpha-spring value at the moment the progress spring first reaches i/255. */
    static float[] alphaTable(double pz, double pr, double az, double ar) {
        float[] tab = new float[256];
        int idx = 0;
        for (double t = 0; t < 3.0 && idx < 256; t += 0.0005) {
            double p = step(pz, pr, t);
            double a = step(az, ar, t);
            int target = (int) Math.min(255, Math.floor(p * 255));
            while (idx <= target && idx < 256) { tab[idx++] = (float) Math.min(1, a); }
        }
        while (idx < 256) tab[idx++] = 1f;
        return tab;
    }
    static float lookup(float[] tab, float p) {
        if (p <= 0) return tab[0];
        if (p >= 1) return 1f;
        float x = p * 255f; int i = (int) x; float fr = x - i;
        return tab[i] * (1 - fr) + tab[Math.min(255, i + 1)] * fr;
    }
    static volatile float[] openTab, closeTab; static volatile int openSig, closeSig;
    static float[] openTab() {
        int sig = g("aodwp_ht_open_resp", 300) * 1000 + g("aodwp_ht_open_damp", 110);
        float[] t = openTab;
        if (t == null || sig != openSig) {
            double r = g("aodwp_ht_open_resp", 300) / 1000.0;
            t = alphaTable(g("aodwp_ht_open_damp", 110) / 100.0, r, 1.0, g("aodwp_ht_open_alpha", 300) / 1000.0);
            openTab = t; openSig = sig;
        }
        return t;
    }
    static float[] closeTab() {
        int sig = g("aodwp_ht_close_resp", 450) * 1000 + g("aodwp_ht_close_alpha", 450);
        float[] t = closeTab;
        if (t == null || sig != closeSig) {
            double r = g("aodwp_ht_close_resp", 450) / 1000.0 + 0.025;
            t = alphaTable(0.9, r, 1.0, g("aodwp_ht_close_alpha", 450) / 1000.0);
            closeTab = t; closeSig = sig;
        }
        return t;
    }

    // ---------------------------------------------------------------- install
    static void install(ClassLoader cl) {
        if (!on()) { Hook.log(T + "disabled (aodwp_htrans=0) at load; still hooking, checked live"); }
        try { hookRectSpring(cl); } catch (Throwable t) { Hook.log(T + "rect springs: " + t); }
        try { hookWindowAlpha(cl); } catch (Throwable t) { Hook.log(T + "window alpha: " + t); }
        try { hookHomeContent(cl); } catch (Throwable t) { Hook.log(T + "home content: " + t); }
        try { hookWallpaperZoom(); } catch (Throwable t) { Hook.log(T + "wp zoom: " + t); }
        try { hookBlur(cl); } catch (Throwable t) { Hook.log(T + "blur: " + t); }
        try { hookResumeSafety(cl); } catch (Throwable t) { Hook.log(T + "resume: " + t); }
        // Build the alpha tables off the animation path (6000 exp/cos steps each) so the first open/close doesn't hitch.
        H.postDelayed(new Runnable() { public void run() {
            try { if (on()) { openTab(); closeTab(); } } catch (Throwable t) { }
        } }, 3000);
    }

    // ================================================================ 1. window rect springs
    static void hookRectSpring(ClassLoader cl) throws Throwable {
        // (a) sync RectFSpringAnim: springs are created inside start(Context, DeviceProfile, PointF)
        Class<?> rc = XposedHelpers.findClass(RECTF_ANIM, cl);
        Method start = null;
        for (Method m : rc.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("start") && p.length == 3 && p[0] == Context.class && p[2] == android.graphics.PointF.class) start = m;
        }
        if (start != null) {
            XposedBridge.hookMethod(start, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (!on()) return;
                        Context c = (Context) p.args[0];
                        Object o = p.thisObject;
                        tuneRect(c, o, false,
                            XposedHelpers.getObjectField(o, "mRectXSpring"),
                            XposedHelpers.getObjectField(o, "mRectYSpring"),
                            XposedHelpers.getObjectField(o, "mRectScaleAnim"));
                    } catch (Throwable t) { Hook.log(T + "tune sync: " + t); }
                }
            });
            Hook.log(T + "hooked RectFSpringAnim.start");
        } else Hook.log(T + "RectFSpringAnim.start(Context,DP,PointF) NOT FOUND");

        // (b) async variant o8.j: private u(Context, PointF) configures o8.m springs f29728d/e/f
        try {
            Class<?> ac = XposedHelpers.findClass(ASYNC_ANIM, cl);
            Method u = null;
            for (Method m : ac.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (m.getName().equals("u") && p.length == 2 && p[0] == Context.class && p[1] == android.graphics.PointF.class) u = m;
            }
            if (u != null) {
                XposedBridge.hookMethod(u, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            if (!on()) return;
                            Object o = p.thisObject;
                            tuneRect((Context) p.args[0], o, true,
                                XposedHelpers.getObjectField(o, "f29728d"),
                                XposedHelpers.getObjectField(o, "f29729e"),
                                XposedHelpers.getObjectField(o, "f29730f"));
                        } catch (Throwable t) { Hook.log(T + "tune async: " + t); }
                    }
                });
                Hook.log(T + "hooked o8.j.u");
            } else Hook.log(T + "o8.j.u NOT FOUND (async open/close keeps stock springs)");
        } catch (Throwable t) { Hook.log(T + "o8.j: " + t); }
    }

    static boolean logTune = true;
    static void setSpring(Object s, boolean async, float damp, float stiffness) {
        if (async) {   // o8.m: j(stiffness), d(damping)
            XposedHelpers.callMethod(s, "j", stiffness);
            XposedHelpers.callMethod(s, "d", damp);
        } else {       // androidx SpringAnimation
            Object sf = XposedHelpers.callMethod(s, "getSpring");
            XposedHelpers.callMethod(sf, "setStiffness", stiffness);
            XposedHelpers.callMethod(sf, "setDampingRatio", damp);
        }
    }

    static void tuneRect(Context c, Object anim, boolean async, Object sx, Object sy, Object ss) {
        int dir = XposedHelpers.getIntField(anim, "mAnimDirection");
        RectF target = (RectF) XposedHelpers.getObjectField(anim, "mTargetRect");
        float xD, xR, yD, yR, sD, sR;
        if (dir == 1) {                                   // OPEN_FROM_HOME
            float d = g("aodwp_ht_open_damp", 110) / 100f, r = g("aodwp_ht_open_resp", 300) / 1000f;
            xD = yD = sD = d; xR = yR = sR = r;
        } else {                                          // CLOSE_TO_HOME
            float h = Math.max(1, c.getResources().getDisplayMetrics().heightPixels);
            float f = Math.max(0f, Math.min(1f, target.centerY() / h));   // 0 top .. 1 bottom
            float base = g("aodwp_ht_close_resp", 450) / 1000f;
            float xdTop = g("aodwp_ht_close_damp_top", 95) / 100f, xdBot = g("aodwp_ht_close_damp_bot", 82) / 100f;
            xD = yD = xdTop + (xdBot - xdTop) * f;
            xR = yR = base + 0.05f * f;
            sD = g("aodwp_ht_close_scale_damp", 90) / 100f;
            sR = base + 0.025f * f;
        }
        setSpring(sx, async, xD, stiff(xR));
        setSpring(sy, async, yD, stiff(yR));
        setSpring(ss, async, sD, stiff(sR));
        if (logTune) { logTune = false; Hook.log(T + "tuned springs dir=" + dir + " async=" + async + " x(" + xD + "," + xR + ") s(" + sD + "," + sR + ")"); }
    }

    // ================================================================ 2. window alpha (progress -> spring-timed alpha)
    static void hookWindowAlpha(ClassLoader cl) throws Throwable {
        Class<?> rc = XposedHelpers.findClass(ANIM_RUNNER, cl);
        XposedHelpers.findAndHookMethod(rc, "getWindowAlpha", float.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                try {
                    if (!on() || g("aodwp_ht_alpha", 1) == 0) return;
                    int mode = XposedHelpers.getIntField(p.thisObject, "mode");
                    float pr = (Float) p.args[0];
                    if (mode == 0) p.setResult(lookup(openTab(), pr));
                    else if (mode == 1) p.setResult(1f - lookup(closeTab(), pr));
                } catch (Throwable t) { }
            }
        });
        Hook.log(T + "hooked SpringAnimRunner.getWindowAlpha");
    }

    // ================================================================ 3. launcher content behind the window
    static final ArrayList<WeakReference<View>> HIDDEN = new ArrayList<WeakReference<View>>();
    static volatile boolean contentActive;
    static volatile long contentEndedAt;
    static final Handler H = new Handler(Looper.getMainLooper());

    static void hookHomeContent(ClassLoader cl) throws Throwable {
        Class<?> q = XposedHelpers.findClass(QTM, cl);
        Method gm = null;
        for (Method m : q.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("getLauncherContentAnimator") && p.length == 4 && p[0] == boolean.class) gm = m;
        }
        if (gm == null) { Hook.log(T + "getLauncherContentAnimator NOT FOUND"); return; }
        XposedBridge.hookMethod(gm, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                try {
                    if (!on() || g("aodwp_ht_home", 1) == 0) return;
                    Object r = p.getResult();
                    if (!(r instanceof Pair)) return;
                    Object first = ((Pair<?, ?>) r).first;
                    if (!(first instanceof AnimatorSet)) return;
                    reshapeContent((AnimatorSet) first, (Boolean) p.args[0]);
                } catch (Throwable t) { Hook.log(T + "content: " + t); }
            }
        });
        Hook.log(T + "hooked QuickstepTransitionManager.getLauncherContentAnimator");
    }

    static SpringInterp siCache;       // SpringInterp's constructor runs ~750 exp/cos steps: reuse per response value
    static SpringInterp homeInterp(double resp) {
        SpringInterp c = siCache;
        if (c == null || c.r != resp) { c = new SpringInterp(1.0, resp); siCache = c; }
        return c;
    }

    static void reshapeContent(final AnimatorSet set, final boolean opening) {
        final SpringInterp si = homeInterp(g("aodwp_ht_home_resp", 350) / 1000.0);
        final float small = g("aodwp_ht_home_scale", 95) / 100f;
        final boolean doAlpha = g("aodwp_ht_homealpha", 1) != 0;
        ArrayList<Animator> kids = new ArrayList<Animator>(set.getChildAnimations());
        final ArrayList<View> views = new ArrayList<View>();
        for (Animator a : kids) {
            if (!(a instanceof ObjectAnimator)) continue;
            ObjectAnimator oa = (ObjectAnimator) a;
            Object tg = oa.getTarget();
            String pn = String.valueOf(oa.getPropertyName());
            if (!(tg instanceof View)) continue;
            if (tg.getClass().getName().contains("HiddenApps")) continue;   // all-apps page: keep stock
            View v = (View) tg;
            if (pn.toLowerCase().contains("scale")) {
                if (opening) oa.setFloatValues(v.getScaleX(), small);
                else oa.setFloatValues(small, 1f);
                oa.setInterpolator(si);
                oa.setDuration(si.dur);
                if (!views.contains(v)) views.add(v);
            }
        }
        if (doAlpha) {
            for (View v : views) {
                float cur = v.getAlpha();
                if (opening) {
                    if (cur <= 0.01f) continue;
                    ObjectAnimator al = ObjectAnimator.ofFloat(v, View.ALPHA, cur, 0f);
                    al.setInterpolator(si); al.setDuration(si.dur);
                    set.play(al);
                } else {
                    if (cur >= 0.99f && !isHidden(v)) continue;
                    ObjectAnimator al = ObjectAnimator.ofFloat(v, View.ALPHA, Math.min(cur, 0f), 1f);
                    al.setInterpolator(si); al.setDuration(si.dur);
                    set.play(al);
                }
            }
        }
        contentActive = true;
        final boolean fAlpha = doAlpha;
        set.addListener(new AnimatorListenerAdapter() {
            boolean done;
            void fin(boolean cancel) {
                if (done) return; done = true;
                contentActive = false; contentEndedAt = SystemClock.uptimeMillis();
                if (!fAlpha) return;
                if (opening && !cancel) { for (View v : views) markHidden(v); }
                else { for (View v : views) { v.setAlpha(1f); unmark(v); } }
            }
            @Override public void onAnimationEnd(Animator a) { fin(false); }
            @Override public void onAnimationCancel(Animator a) { fin(true); }
        });
    }
    static boolean isHidden(View v) { for (WeakReference<View> w : HIDDEN) if (w.get() == v) return true; return false; }
    static void markHidden(View v) { if (!isHidden(v)) HIDDEN.add(new WeakReference<View>(v)); }
    static void unmark(View v) { for (int i = HIDDEN.size() - 1; i >= 0; i--) { View x = HIDDEN.get(i).get(); if (x == null || x == v) HIDDEN.remove(i); } }

    /** If the launcher resumes without a close animation ever running, bring the hidden home back. */
    static void hookResumeSafety(ClassLoader cl) throws Throwable {
        XposedHelpers.findAndHookMethod(LAUNCHER, cl, "onResume", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                H.postDelayed(new Runnable() { public void run() {
                    try {
                        if (contentActive || HIDDEN.isEmpty()) return;
                        if (SystemClock.uptimeMillis() - contentEndedAt < 1200) return;
                        for (WeakReference<View> w : new ArrayList<WeakReference<View>>(HIDDEN)) {
                            View v = w.get();
                            if (v != null) { v.setAlpha(1f); v.setScaleX(1f); v.setScaleY(1f); }
                        }
                        HIDDEN.clear();
                        Hook.log(T + "resume safety restored home alpha");
                    } catch (Throwable t) { }
                } }, 1500);
            }
        });
        Hook.log(T + "hooked Launcher.onResume (safety)");
    }

    // ================================================================ 4. wallpaper zoom follower (damping 1.05, response .6 / .7)
    static boolean zInit, zRun; static float zCur, zVel, zTgt; static long zLast;
    static Object zWm; static IBinder zTok; static Member zMethod;
    static Method zInvoke;                          // XposedBridge.invokeOriginalMethod, resolved once
    static final Object[] zArgs = new Object[2];    // reused (UI thread only)

    static void hookWallpaperZoom() throws Throwable {
        XposedHelpers.findAndHookMethod(WallpaperManager.class, "setWallpaperZoomOut", IBinder.class, float.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    if (!on() || g("aodwp_ht_zoom", 1) == 0) return;
                    float tg = (Float) p.args[1];
                    if (!zInit) { zInit = true; zCur = tg; zTgt = tg; zVel = 0; return; }
                    if (!zRun && Math.abs(tg - zCur) < 0.002f) { zCur = tg; zTgt = tg; return; }
                    zTgt = tg; zWm = p.thisObject; zTok = (IBinder) p.args[0]; zMethod = p.method;
                    p.setResult(null);
                    if (!zRun) { zRun = true; zLast = 0; H.post(new Runnable() { public void run() { Choreographer.getInstance().postFrameCallback(ZCB); } }); }
                } catch (Throwable t) { }
            }
        });
        Hook.log(T + "hooked WallpaperManager.setWallpaperZoomOut");
    }
    static final Choreographer.FrameCallback ZCB = new Choreographer.FrameCallback() {
        public void doFrame(long ns) {
            try {
                float dt = zLast == 0 ? 1f / 60f : Math.min(0.05f, (ns - zLast) / 1e9f);
                zLast = ns;
                double resp = (zTgt > zCur ? g("aodwp_ht_zoom_in", 600) : g("aodwp_ht_zoom_out", 700)) / 1000.0;
                double z = g("aodwp_ht_zoom_damp", 105) / 100.0;
                double k = Math.pow(2 * Math.PI / resp, 2), c = 2 * z * Math.sqrt(k);
                int n = 4; float h = dt / n;
                for (int i = 0; i < n; i++) {
                    double a = -k * (zCur - zTgt) - c * zVel;
                    zVel += a * h; zCur += zVel * h;
                }
                boolean done = Math.abs(zCur - zTgt) < 0.0015 && Math.abs(zVel) < 0.01;
                if (done) { zCur = zTgt; zVel = 0; }
                float v = Math.max(0f, Math.min(1f, zCur));
                if (zInvoke == null) zInvoke = XposedBridge.class.getMethod("invokeOriginalMethod", Member.class, Object.class, Object[].class);
                zArgs[0] = zTok; zArgs[1] = v;
                zInvoke.invoke(null, zMethod, zWm, zArgs);
                if (done) { zRun = false; return; }
                Choreographer.getInstance().postFrameCallback(this);
            } catch (Throwable t) { zRun = false; Hook.log(T + "zoom frame: " + t); }
        }
    };

    // ================================================================ 5. background blur radius
    static void hookBlur(ClassLoader cl) throws Throwable {
        Class<?> dc = XposedHelpers.findClass(DEPTH, cl);
        XposedBridge.hookAllConstructors(dc, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                try {
                    int dp = g("aodwp_ht_blur_dp", 36);
                    if (!on() || dp <= 0) return;
                    Context c = null;
                    for (Object a : p.args) if (a instanceof Context) c = (Context) a;
                    float den = c != null ? c.getResources().getDisplayMetrics().density : 2.75f;
                    int px = Math.round(dp * den);
                    int old = XposedHelpers.getIntField(p.thisObject, "mMaxBlurRadius");
                    java.lang.reflect.Field f = null;
                    for (Class<?> k = dc; k != null && f == null; k = k.getSuperclass()) { try { f = k.getDeclaredField("mMaxBlurRadius"); } catch (NoSuchFieldException e) { } }
                    f.setAccessible(true);
                    f.setInt(p.thisObject, px);
                    Hook.log(T + "max blur radius " + old + " -> " + px + " px");
                } catch (Throwable t) { Hook.log(T + "blur ctor: " + t); }
            }
        });
        Hook.log(T + "hooked BaseDepthControllerImpl ctor (mMaxBlurRadius)");
    }
}
