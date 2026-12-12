package com.adrien.aodwallpaper2;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.AnimatorSet;
import android.animation.ObjectAnimator;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.PointF;
import android.graphics.RectF;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Pair;
import android.view.Choreographer;
import android.view.View;
import android.view.ViewGroup;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Modifier;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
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

    // ---------------------------------------------------------------- reflection helpers (all cached, used only at start/retire time)
    static Field fld(Class<?> c, String n) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try { Field f = k.getDeclaredField(n); f.setAccessible(true); return f; } catch (NoSuchFieldException e) { }
        }
        return null;
    }
    /** n-th non-static field of exactly this type declared in c (declaration order; survives obfuscated renames). */
    static Field fldType(Class<?> c, Class<?> type, int nth) {
        int i = 0;
        for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || f.getType() != type) continue;
            if (i++ == nth) { f.setAccessible(true); return f; }
        }
        return null;
    }
    static Method mth(Class<?> c, String n, Class<?>... p) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try { Method m = k.getDeclaredMethod(n, p); m.setAccessible(true); return m; } catch (NoSuchMethodException e) { }
        }
        return null;
    }
    static float clamp(float v, float a, float b) { return v < a ? a : (v > b ? b : v); }
    static float clamp01(float v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }

    // RectFSpringAnim (sync) + SpringAnimRunner fields
    static Field fDir, fTracking, fTarget, fStart, fStartRadio, fEndRadio, fCurRect, fCurProg, fListeners;
    static Field fMode, fStartRadius, fEndRadius;
    // async o8.j / o8.m
    static Class<?> aCls, mCls;
    static Field aRect, aProg, aLock, aList;
    static Field[] aSprF = new Field[3];
    static Method mKey, mH, mI, mJ, mD;
    static int mValIdx = -1, mVelIdx = -1;
    static Field[] mFloats;
    // androidx
    static Method sStartVal, sStartVel, sGetSpring, fStiff, fDamp;
    static Field sVelF;
    static Method aSetFinal;           // not used; kept null-safe
    static Object animExec;            // Executors.ANIM_EXECUTOR (LooperExecutor)
    static Method execRun;

    static boolean resolveCommon(ClassLoader cl) {
        try {
            Class<?> rc = XposedHelpers.findClass(RECTF_ANIM, cl);
            fDir = fld(rc, "mAnimDirection"); fTracking = fld(rc, "mTracking"); fTarget = fld(rc, "mTargetRect");
            fStart = fld(rc, "mStartRect"); fStartRadio = fld(rc, "mStartRadio"); fEndRadio = fld(rc, "mEndRadio");
            fCurRect = fld(rc, "mCurrentRect"); fCurProg = fld(rc, "mCurrentScaleProgress"); fListeners = fld(rc, "mOnUpdateListeners");
            Class<?> sr = XposedHelpers.findClass(ANIM_RUNNER, cl);
            fMode = fld(sr, "mode"); fStartRadius = fld(sr, "startRadius"); fEndRadius = fld(sr, "endRadius");
            try {
                Class<?> ex = XposedHelpers.findClass("com.android.launcher3.util.Executors", cl);
                animExec = ex.getField("ANIM_EXECUTOR").get(null);
                execRun = animExec.getClass().getMethod("execute", Runnable.class);
            } catch (Throwable t) { Hook.log(T + "no ANIM_EXECUTOR: " + t); }
            return fDir != null && fTarget != null && fStart != null && fMode != null;
        } catch (Throwable t) { Hook.log(T + "resolveCommon: " + t); return false; }
    }

    /** Resolve o8.j / o8.m by structure (type and declaration order), not by obfuscated member names. */
    static boolean resolveAsync(ClassLoader cl) {
        try {
            aCls = XposedHelpers.findClass(ASYNC_ANIM, cl);
            mCls = XposedHelpers.findClass("o8.m", cl);
            aRect = fldType(aCls, RectF.class, 0); aProg = fldType(aCls, float.class, 0); aLock = fldType(aCls, Object.class, 0);
            aList = fldType(aCls, List.class, 0);
            for (int i = 0; i < 3; i++) aSprF[i] = fldType(aCls, mCls, i);
            for (Method m : mCls.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (m.getReturnType() == String.class && p.length == 0 && !m.getName().equals("toString")) { mKey = m; mKey.setAccessible(true); }
            }
            mH = mth(mCls, "h", float.class); mI = mth(mCls, "i", float.class); mJ = mth(mCls, "j", float.class); mD = mth(mCls, "d", float.class);
            // Probe which float fields hold value / velocity (h sets the value, i the velocity).
            Object probe = mCls.getConstructor(String.class).newInstance("probe");
            mH.invoke(probe, 3.5f); mI.invoke(probe, -2.25f);
            ArrayList<Field> fl = new ArrayList<Field>();
            for (Field f : mCls.getDeclaredFields()) if (!Modifier.isStatic(f.getModifiers()) && f.getType() == float.class) { f.setAccessible(true); fl.add(f); }
            mFloats = fl.toArray(new Field[0]);
            for (int i = 0; i < mFloats.length; i++) {
                float v = mFloats[i].getFloat(probe);
                if (v == 3.5f && mValIdx < 0) mValIdx = i;
                if (v == -2.25f && mVelIdx < 0) mVelIdx = i;
            }
            boolean ok = aRect != null && aProg != null && aLock != null && aList != null && aSprF[2] != null
                && mKey != null && mH != null && mI != null && mValIdx >= 0 && mVelIdx >= 0;
            if (!ok) Hook.log(T + "async probe failed: carry disabled for async");
            return ok;
        } catch (Throwable t) { Hook.log(T + "resolveAsync: " + t); return false; }
    }
    static boolean asyncOk;

    // ---- o8.m helpers
    static float mVal(Object m) { try { return mFloats[mValIdx].getFloat(m); } catch (Throwable t) { return 0; } }
    static float mVel(Object m) { try { float v = mFloats[mVelIdx].getFloat(m); return (Math.abs(v) > 1e5f || v != v) ? 0 : v; } catch (Throwable t) { return 0; } }
    static void mSet(Object m, float val, float vel) { try { mH.invoke(m, val); mI.invoke(m, vel); } catch (Throwable t) { } }

    /** Springs of an async anim, in order x, y, scale (identified by key, with order fallback). */
    static void findAsyncSprings(Tr t) {
        try {
            Object[] ord = new Object[3];
            for (int i = 0; i < 3; i++) if (aSprF[i] != null) ord[i] = aSprF[i].get(t.anim);
            Object x = null, y = null, s = null;
            for (Object o : ord) {
                if (o == null) continue;
                String k = String.valueOf(mKey.invoke(o));
                if (k.contains("center_x")) x = o; else if (k.contains("rect_y")) y = o; else if (k.contains("scale")) s = o;
            }
            t.mx = x != null ? x : ord[0]; t.my = y != null ? y : ord[1]; t.ms = s != null ? s : ord[2];
        } catch (Throwable e) { Hook.log(T + "findAsyncSprings: " + e); }
    }

    // ---- androidx SpringAnimation helpers (sync)
    static float sVel(Object sp) {
        try {
            if (sVelF == null) sVelF = fld(sp.getClass(), "mVelocity");
            return sVelF.getFloat(sp);
        } catch (Throwable t) { return 0; }
    }
    static void sSet(Object sp, float val, float vel) {
        try {
            if (sStartVal == null) { sStartVal = mth(sp.getClass(), "setStartValue", float.class); sStartVel = mth(sp.getClass(), "setStartVelocity", float.class); }
            sStartVal.invoke(sp, val); sStartVel.invoke(sp, vel);
        } catch (Throwable t) { }
    }

    // ================================================================ transition registry
    /** One running spring transition (open or close). Allocated once per transition, never per frame. */
    static final class Tr {
        Object anim; boolean async; int dir; int tracking;
        final Object[] runners = new Object[4]; int nr;
        Object mx, my, ms;            // async springs
        Object sx, sy, ss;            // sync springs
        boolean blank;                // window has (probably) no content yet -> early crossfade to the icon
        boolean fallback;             // no icon target: flying to the screen centre
        boolean widget;
        boolean carry; float p0, a0, base0;
        volatile float lastAlpha = -1f;
        long startMs = SystemClock.uptimeMillis();
        // last applied target (debounce of retargets)
        float tCx, tCy, tW, tH;
        boolean has(Object r) { for (int i = 0; i < nr; i++) if (runners[i] == r) return true; return false; }
    }
    /** What was on screen when a transition was interrupted. */
    static final class Snap {
        float l, t, r, b, p, vx, vy, vp, dWdt, radius, alpha; int dir; long atMs;
    }
    static volatile Tr cur;
    static final Tr[] stale = new Tr[4]; static int staleI;
    static volatile Snap pending;
    static volatile long lastOpenStartMs;

    static boolean isStale(Object runner) {
        for (int i = 0; i < stale.length; i++) { Tr s = stale[i]; if (s != null && s.has(runner)) return true; }
        return false;
    }

    static float openCurve(float p) {                    // smooth window fade-in: fully opaque by p = .38 (home fade is timed to match)
        return smooth(p / 0.38f);
    }
    static float smooth(float x) { x = clamp01(x); return x * x * (3 - 2 * x); }
    static float blankFade(float p) { return smooth(p / 0.38f); }

    static float baseAlpha(Tr t, int mode, float p) {
        if (mode == 0) return g("aodwp_ht_alpha_curve", 1) != 0 ? openCurve(p) : lookup(openTab(), p);
        return 1f - (t.blank ? blankFade(p) : lookup(closeTab(), p));
    }
    static float alphaFor(Tr t, int mode, float p) {
        float base = baseAlpha(t, mode, p), a = base;
        if (t.carry) {
            if (mode == 0) {
                float b0 = t.base0;
                a = b0 >= 0.999f ? 1f : t.a0 + (1f - t.a0) * clamp01((base - b0) / (1f - b0));
            } else {
                float b0 = t.base0;
                a = b0 <= 0.001f ? 0f : t.a0 * clamp01(base / b0);
            }
        }
        t.lastAlpha = a;
        return a;
    }

    // ---------------------------------------------------------------- install
    static void install(ClassLoader cl) {
        if (!on()) { Hook.log(T + "disabled (aodwp_htrans=0) at load; still hooking, checked live"); }
        boolean common = resolveCommon(cl);
        asyncOk = resolveAsync(cl);
        Hook.log(T + "resolved common=" + common + " async=" + asyncOk);
        try { hookAnimStart(cl); } catch (Throwable t) { Hook.log(T + "anim start: " + t); }
        try { hookWindowAlpha(cl); } catch (Throwable t) { Hook.log(T + "window alpha: " + t); }
        try { hookRunnerGuards(cl); } catch (Throwable t) { Hook.log(T + "runner guards: " + t); }
        try { hookRetire(cl); } catch (Throwable t) { Hook.log(T + "retire: " + t); }
        try { hookTargets(cl); } catch (Throwable t) { Hook.log(T + "targets: " + t); }
        try { hookRetarget(cl); } catch (Throwable t) { Hook.log(T + "retarget: " + t); }
        try { hookDtClamp(cl); } catch (Throwable t) { Hook.log(T + "dt clamp: " + t); }
        try { hookHomeContent(cl); } catch (Throwable t) { Hook.log(T + "home content: " + t); }
        try { hookWallpaperZoom(); } catch (Throwable t) { Hook.log(T + "wp zoom: " + t); }
        try { hookBlur(cl); } catch (Throwable t) { Hook.log(T + "blur: " + t); }
        try { hookResumeSafety(cl); } catch (Throwable t) { Hook.log(T + "resume: " + t); }
        // Build the alpha tables off the animation path so the first open/close doesn't hitch.
        H.postDelayed(new Runnable() { public void run() {
            try { if (on()) { openTab(); closeTab(); } } catch (Throwable t) { }
        } }, 3000);
    }

    // ================================================================ 1. animation start: spring tuning + continuity
    static void hookAnimStart(ClassLoader cl) throws Throwable {
        // (a) sync RectFSpringAnim.start(Context, DeviceProfile, PointF): springs exist after it returns.
        Class<?> rc = XposedHelpers.findClass(RECTF_ANIM, cl);
        for (Method m : rc.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("start") && p.length == 3 && p[0] == Context.class && p[2] == PointF.class) {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try { if (on()) onAnimStart(p.thisObject, (Context) p.args[0], false); }
                        catch (Throwable t) { Hook.log(T + "start sync: " + t); }
                    }
                });
                Hook.log(T + "hooked RectFSpringAnim.start");
            }
        }
        // (b) async o8.j: private void (Context, PointF) configures the springs; located by signature, not by name.
        if (!asyncOk) return;
        Method u = null;
        for (Method m : aCls.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (Modifier.isPrivate(m.getModifiers()) && !Modifier.isStatic(m.getModifiers()) && m.getReturnType() == void.class
                && p.length == 2 && p[0] == Context.class && p[1] == PointF.class) u = m;
        }
        if (u != null) {
            XposedBridge.hookMethod(u, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try { if (on()) onAnimStart(p.thisObject, (Context) p.args[0], true); }
                    catch (Throwable t) { Hook.log(T + "start async: " + t); }
                }
            });
            Hook.log(T + "hooked o8.j spring setup " + u.getName());
        } else Hook.log(T + "o8.j spring setup NOT FOUND");
    }

    static int logN;
    static void onAnimStart(Object anim, Context c, boolean async) throws Throwable {
        Tr old = cur;
        if (old != null && old.anim != anim) retire("start");      // fallback if the earlier hooks did not fire
        final Tr t = new Tr();
        t.anim = anim; t.async = async;
        t.dir = fDir.getInt(anim); t.tracking = fTracking != null ? fTracking.getInt(anim) : 0;
        RectF target = (RectF) fTarget.get(anim);
        if (async) findAsyncSprings(t);
        else { t.sx = fld(anim.getClass(), "mRectXSpring").get(anim); t.sy = fld(anim.getClass(), "mRectYSpring").get(anim); t.ss = fld(anim.getClass(), "mRectScaleAnim").get(anim); }
        // runners (SpringAnimRunner update listeners)
        List<?> ls = (List<?>) (async ? aList.get(anim) : fListeners.get(anim));
        Class<?> base = fMode.getDeclaringClass();
        if (ls != null) for (Object o : ls) {
            if (o != null && base.isInstance(o) && t.nr < 4) {
                t.runners[t.nr++] = o;
                hookAlphaFor(o.getClass(), base);
                if (fld(o.getClass(), "$listenerView") != null) t.fallback = true;
                Field iw = fld(o.getClass(), "$isWidget");
                if ((iw != null && iw.getBoolean(o)) || fld(o.getClass(), "mWidgetAlphaLowerBound") != null) t.widget = true;
            }
        }
        tuneRect(c, t, target);
        long now = SystemClock.uptimeMillis();
        Snap s = pending; pending = null;
        if (s != null && (now - s.atMs > 600 || s.dir == t.dir)) s = null;   // carry only into the opposite direction
        // window with (probably) no content: fresh launch, or interrupted before it could draw
        t.blank = t.dir == -1 && (t.fallback || (s != null && s.dir == 1) || now - lastOpenStartMs < 900);
        if (t.dir == 1) lastOpenStartMs = now;
        if (s != null && !t.widget) applyCarry(t, s, target);
        t.tCx = target.centerX(); t.tCy = target.centerY(); t.tW = target.width(); t.tH = target.height();
        cur = t;
        final Object fa = anim;
        try {
            XposedHelpers.callMethod(anim, "addAnimatorListener", new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator a) { if (cur == t) cur = null; }
            });
        } catch (Throwable e) { }
        if (logN++ < 12) Hook.log(T + "start dir=" + t.dir + " async=" + async + " carry=" + t.carry + " blank=" + t.blank + " fallback=" + t.fallback + " p0=" + t.p0);
    }

    // ---- tuned springs (same keys / values as before)
    static void setSpring(Object s, boolean async, float damp, float stiffness) throws Throwable {
        if (async) { mJ.invoke(s, stiffness); mD.invoke(s, damp); }
        else {
            if (sGetSpring == null) sGetSpring = mth(s.getClass(), "getSpring");
            Object sf = sGetSpring.invoke(s);
            if (fStiff == null) { fStiff = mth(sf.getClass(), "setStiffness", float.class); fDamp = mth(sf.getClass(), "setDampingRatio", float.class); }
            fStiff.invoke(sf, stiffness); fDamp.invoke(sf, damp);
        }
    }
    static void tuneRect(Context c, Tr t, RectF target) throws Throwable {
        float xD, xR, sD, sR;
        if (t.dir == 1) {
            float d = g("aodwp_ht_open_damp", 110) / 100f, r = g("aodwp_ht_open_resp", 300) / 1000f;
            xD = sD = d; xR = sR = r;
        } else {
            float h = Math.max(1, c.getResources().getDisplayMetrics().heightPixels);
            float f = clamp01(target.centerY() / h);
            float base = g("aodwp_ht_close_resp", 450) / 1000f;
            float xdTop = g("aodwp_ht_close_damp_top", 95) / 100f, xdBot = g("aodwp_ht_close_damp_bot", 82) / 100f;
            xD = xdTop + (xdBot - xdTop) * f;
            xR = base + 0.05f * f;
            sD = g("aodwp_ht_close_scale_damp", 90) / 100f;
            sR = base + 0.025f * f;
        }
        Object x = t.async ? t.mx : t.sx, y = t.async ? t.my : t.sy, s = t.async ? t.ms : t.ss;
        setSpring(x, t.async, xD, stiff(xR));
        setSpring(y, t.async, xD, stiff(xR));
        setSpring(s, t.async, sD, stiff(sR));
    }

    // ---- continuity
    /** Progress p at which the stock width/height mapping best reproduces the current rect. */
    static float solveProgress(float sW, float sH, float tW, float tH, float rS, float rE, float curW, float curH) {
        float best = 0, bestE = Float.MAX_VALUE;
        for (int pass = 0; pass < 2; pass++) {
            float lo = pass == 0 ? 0f : Math.max(0f, best - 0.02f), hi = pass == 0 ? 1f : Math.min(1f, best + 0.02f);
            for (int i = 0; i <= 64; i++) {
                float p = lo + (hi - lo) * i / 64f;
                float w = sW + (tW - sW) * p;
                float h = Math.min((rS + (rE - rS) * p) * w, sH + (tH - sH) * p);
                float e = Math.abs(w - curW) / Math.max(curW, 1f) + 0.5f * Math.abs(h - curH) / Math.max(curH, 1f);
                if (e < bestE) { bestE = e; best = p; }
            }
        }
        return best;
    }

    static Snap capture(Tr t) {
        try {
            if (t == null || t.nr == 0 && t.mx == null && t.sx == null) return null;
            Snap s = new Snap(); s.dir = t.dir; s.atMs = SystemClock.uptimeMillis();
            RectF r; float p;
            if (t.async) {
                synchronized (aLock.get(t.anim)) { r = (RectF) aRect.get(t.anim); s.l = r.left; s.t = r.top; s.r = r.right; s.b = r.bottom; }
                p = aProg.getFloat(t.anim);
                s.vx = mVel(t.mx); s.vy = mVel(t.my); s.vp = mVel(t.ms);
            } else {
                r = (RectF) fCurRect.get(t.anim); s.l = r.left; s.t = r.top; s.r = r.right; s.b = r.bottom;
                p = fCurProg.getFloat(t.anim);
                s.vx = sVel(t.sx); s.vy = sVel(t.sy); s.vp = sVel(t.ss);
            }
            if (!(s.r - s.l > 1f) || !(s.b - s.t > 1f) || s.l != s.l) return null;     // no frame drawn yet
            // only a transition that is really still on screen may be carried over: a finished/settled one
            // (e.g. a close that already landed on a dock icon) must never become the start of the next open
            if (p >= 0.96f || s.atMs - t.startMs > 1400) return null;
            s.p = p;
            RectF st = (RectF) fStart.get(t.anim), tg = (RectF) fTarget.get(t.anim);
            s.dWdt = s.vp * (tg.width() - st.width());
            for (int i = 0; i < t.nr; i++) {
                Object ru = t.runners[i];
                if (fMode.getInt(ru) == (t.dir == 1 ? 0 : 1)) {
                    float a = fStartRadius.getFloat(ru), b = fEndRadius.getFloat(ru);
                    s.radius = a + (b - a) * p; break;
                }
            }
            float la = t.lastAlpha;
            s.alpha = la >= 0 ? la : baseAlpha(t, t.dir == 1 ? 0 : 1, p);
            return s;
        } catch (Throwable e) { Hook.log(T + "capture: " + e); return null; }
    }

    static void applyCarry(Tr n, Snap s, RectF tg) throws Throwable {
        RectF st = (RectF) fStart.get(n.anim);
        float sW = st.width(), sH = st.height(), tW = tg.width(), tH = tg.height();
        float rS = fStartRadio.getFloat(n.anim), rE = fEndRadio.getFloat(n.anim);
        float p0 = solveProgress(sW, sH, tW, tH, rS, rE, s.r - s.l, s.b - s.t);
        float cx = (s.l + s.r) / 2f, ty = n.tracking == 0 ? s.t : (n.tracking == 2 ? s.b : (s.t + s.b) / 2f);
        float vx = clamp(s.vx, -7000f, 7000f), vy = clamp(s.vy, -7000f, 7000f);
        float pv = Math.abs(tW - sW) > 1f ? clamp(s.dWdt / (tW - sW), -10f, 10f) : 0f;
        if ((p0 <= 0.02f && pv < 0) || (p0 >= 0.98f && pv > 0)) pv = 0;
        if (n.async) {
            if (!asyncOk) return;
            mSet(n.mx, cx, vx); mSet(n.my, ty, vy); mSet(n.ms, p0, pv);
        } else { sSet(n.sx, cx, vx); sSet(n.sy, ty, vy); sSet(n.ss, p0, pv); }
        // radius: lerp(startRadius, endRadius, p0) == current on-screen radius
        if (s.radius > 0 && p0 < 0.97f) for (int i = 0; i < n.nr; i++) {
            Object ru = n.runners[i];
            if (fMode.getInt(ru) != (n.dir == 1 ? 0 : 1)) continue;
            float e = fEndRadius.getFloat(ru);
            fStartRadius.setFloat(ru, (s.radius - p0 * e) / (1f - p0));
        }
        n.carry = true; n.p0 = p0; n.a0 = clamp01(s.alpha);
        n.base0 = baseAlpha(n, n.dir == 1 ? 0 : 1, p0);
    }

    /** Stop the running transition WITHOUT a snap: remember its on-screen state, mute its runners, cancel it. */
    static void retire(String why) {
        Tr t = cur;
        if (t == null) return;
        cur = null;
        try {
            Snap s = capture(t);
            pending = s;
            stale[staleI++ & 3] = t;
            t.anim.getClass().getMethod("cancel").invoke(t.anim);
            if (logN++ < 24) Hook.log(T + "retire(" + why + ") dir=" + t.dir + " snap=" + (s != null));
        } catch (Throwable e) { Hook.log(T + "retire: " + e); }
    }

    static void hookRetire(ClassLoader cl) throws Throwable {
        Class<?> lr = XposedHelpers.findClass("com.android.launcher3.LauncherAnimationRunner", cl);
        // 1) every new remote animation supersedes whatever spring is still flying
        for (Method m : lr.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().startsWith("lambda$onAnimationStart$") && p.length == 5 && p[0] == Runnable.class && p[1] == int.class) {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) { try { if (on()) retire("newAnim"); } catch (Throwable t) { } }
                });
                Hook.log(T + "hooked LauncherAnimationRunner " + m.getName());
            }
        }
        // 2) the runner finishing its previous result (shell cancelled it)
        final Field fRes = fld(lr, "mAnimationResult");
        for (Method m : lr.getDeclaredMethods()) {
            if (m.getName().equals("finishExistingAnimation") && m.getParameterTypes().length == 0) {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try { if (on() && fRes != null && fRes.get(p.thisObject) != null) retire("finishExisting"); } catch (Throwable t) { }
                    }
                });
                Hook.log(T + "hooked LauncherAnimationRunner.finishExistingAnimation");
            }
        }
    }

    // ================================================================ 2. window alpha (smooth, continuous, timed with the home fade)
    static final XC_MethodHook ALPHA_HOOK = new XC_MethodHook() {
        @Override protected void afterHookedMethod(MethodHookParam p) {
            try {
                Tr t = cur;
                if (t == null || t.widget || !t.has(p.thisObject) || !on() || g("aodwp_ht_alpha", 1) == 0) return;
                int mode = fMode.getInt(p.thisObject);
                p.setResult(alphaFor(t, mode, (Float) p.args[0]));
            } catch (Throwable t) { }
        }
    };
    static final HashSet<Class<?>> alphaHooked = new HashSet<Class<?>>();
    static void hookAlphaFor(Class<?> c, Class<?> base) {
        synchronized (alphaHooked) {
            for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
                if (alphaHooked.add(k)) {
                    try { XposedBridge.hookMethod(k.getDeclaredMethod("getWindowAlpha", float.class), ALPHA_HOOK); } catch (NoSuchMethodException e) { }
                    catch (Throwable e) { Hook.log(T + "alpha hook " + k + ": " + e); }
                }
                if (k == base) break;
            }
        }
    }
    static void hookWindowAlpha(ClassLoader cl) throws Throwable {
        hookAlphaFor(XposedHelpers.findClass(ANIM_RUNNER, cl), XposedHelpers.findClass(ANIM_RUNNER, cl));
        Hook.log(T + "hooked SpringAnimRunner.getWindowAlpha (+subclasses lazily)");
    }

    /** Runners of a superseded transition must not touch the window any more. */
    static void hookRunnerGuards(ClassLoader cl) throws Throwable {
        Class<?> rc = XposedHelpers.findClass(ANIM_RUNNER, cl);
        for (Method m : rc.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("onUpdate") && p.length == 2 && p[0] == RectF.class) {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try { if (isStale(p.thisObject)) p.setResult(null); } catch (Throwable t) { }
                    }
                });
                Hook.log(T + "hooked SpringAnimRunner.onUpdate (stale guard)");
            }
        }
    }

    // ================================================================ 3. retarget debounce + continuity (async)
    static void hookRetarget(ClassLoader cl) throws Throwable {
        XC_MethodHook h = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    Tr t = cur;
                    if (t == null || t.anim != p.thisObject || !on()) return;
                    RectF tg = (RectF) fTarget.get(t.anim);
                    // ignore sub-pixel layout noise: it only makes the springs wobble
                    if (Math.abs(tg.centerX() - t.tCx) < 1.5f && Math.abs(tg.centerY() - t.tCy) < 1.5f
                        && Math.abs(tg.width() - t.tW) < 1.5f && Math.abs(tg.height() - t.tH) < 1.5f) { p.setResult(null); return; }
                    float oldW = t.tW;
                    t.tCx = tg.centerX(); t.tCy = tg.centerY(); t.tW = tg.width(); t.tH = tg.height();
                    // keep the rect width continuous while the target size changes under the spring
                    if (t.async && asyncOk && animExec != null && Math.abs(tg.width() - oldW) > 0.5f) {
                        final Tr ft = t; final float tW = tg.width();
                        execRun.invoke(animExec, new Runnable() { public void run() {
                            try {
                                RectF st = (RectF) fStart.get(ft.anim);
                                float sW = st.width(); if (Math.abs(tW - sW) < 1f) return;
                                float curW; synchronized (aLock.get(ft.anim)) { curW = ((RectF) aRect.get(ft.anim)).width(); }
                                float np = clamp01((curW - sW) / (tW - sW));
                                mSet(ft.ms, np, mVel(ft.ms));
                            } catch (Throwable e) { }
                        } });
                    }
                } catch (Throwable e) { }
            }
        };
        Class<?> rc = XposedHelpers.findClass(RECTF_ANIM, cl);
        XposedBridge.hookMethod(rc.getDeclaredMethod("onTargetPositionChanged"), h);
        if (asyncOk) { try { XposedBridge.hookMethod(aCls.getDeclaredMethod("onTargetPositionChanged"), h); } catch (Throwable t) { } }
        Hook.log(T + "hooked onTargetPositionChanged (debounce)");
    }

    // ================================================================ 4. frame-time clamp for the async spring engine
    static void hookDtClamp(ClassLoader cl) throws Throwable {
        if (!asyncOk) return;
        for (Method m : mCls.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 2 && p[0] == long.class && p[1] == boolean.class && m.getReturnType() == boolean.class) {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        // A hitch must slow the motion, never make it jump: step at most ~2 frames at 120 Hz.
                        if ((Long) p.args[0] > 20L) p.args[0] = Long.valueOf(20L);
                    }
                });
                Hook.log(T + "hooked o8.m." + m.getName() + " (dt clamp 20 ms)");
            }
        }
    }

    // ================================================================ 5. closing target: the real icon tile (big folder children!)
    static final int NOPEN = 6;
    static final int[] openIds = new int[NOPEN]; static final WeakReference<?>[] openViews = new WeakReference<?>[NOPEN]; static int openI;
    static Method mTargetComp, mBigCont; static Field fUser;

    static void hookTargets(ClassLoader cl) throws Throwable {
        // remember which view each task was launched from
        Class<?> nt = XposedHelpers.findClassIfExists("com.android.quickstep.NTQuickstepTransitionManager", cl);
        if (nt != null) for (Method m : nt.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("getOpeningWindowSpringAnim") && p.length >= 3 && View.class.isAssignableFrom(p[1])) {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            View v = (View) p.args[1];
                            Object[] ts = (Object[]) p.args[2];
                            if (v == null || ts == null) return;
                            for (Object o : ts) if (o != null && XposedHelpers.getIntField(o, "mode") == 0) {
                                int i = openI++ % NOPEN;
                                openIds[i] = XposedHelpers.getIntField(o, "taskId"); openViews[i] = new WeakReference<View>(v);
                                return;
                            }
                        } catch (Throwable t) { }
                    }
                });
                Hook.log(T + "hooked getOpeningWindowSpringAnim (launch view tracking)");
            }
        }
        Class<?> q = XposedHelpers.findClass(QTM, cl);
        for (Method m : q.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("findLauncherView") && p.length == 1 && p[0].isArray()) {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            if (!on()) return;
                            View stock = (View) p.getResult();
                            View v = resolveClose(p.thisObject, (Object[]) p.args[0], stock);
                            if (v != stock) { p.setResult(v); Hook.log(T + "close target -> " + (v == null ? "null" : v.getClass().getSimpleName())); }
                        } catch (Throwable t) { Hook.log(T + "resolve: " + t); }
                    }
                });
                Hook.log(T + "hooked QuickstepTransitionManager.findLauncherView");
            }
        }
    }

    static String pkgOf(Object target) {
        try {
            Object ti = XposedHelpers.getObjectField(target, "taskInfo");
            if (ti == null) return null;
            String[] n = { "baseActivity", "origActivity", "realActivity", "topActivity" };
            for (String f : n) { android.content.ComponentName c = (android.content.ComponentName) XposedHelpers.getObjectField(ti, f); if (c != null) return c.getPackageName(); }
        } catch (Throwable t) { }
        return null;
    }
    /** Package of the item a launcher view represents (null for folders / unknown). */
    static String viewPkg(View v) {
        try {
            Object info = v.getTag();
            if (info == null) return null;
            if (mTargetComp == null) mTargetComp = mth(findItemInfo(info.getClass()), "getTargetComponent");
            android.content.ComponentName c = (android.content.ComponentName) mTargetComp.invoke(info);
            return c == null ? null : c.getPackageName();
        } catch (Throwable t) { return null; }
    }
    static Class<?> findItemInfo(Class<?> c) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) if (k.getName().equals("com.android.launcher3.model.data.ItemInfo")) return k;
        return c;
    }
    static int viewUser(View v) {
        try {
            Object info = v.getTag();
            if (fUser == null) fUser = fld(findItemInfo(info.getClass()), "user");
            Object u = fUser.get(info);
            return u == null ? -1 : u.hashCode();
        } catch (Throwable t) { return -1; }
    }
    static boolean onScreen(View v) {
        if (v == null || !v.isAttachedToWindow() || !v.isShown() || v.getWidth() <= 0 || v.getHeight() <= 0) return false;
        int[] xy = new int[2]; v.getLocationOnScreen(xy);
        android.util.DisplayMetrics dm = v.getResources().getDisplayMetrics();
        float cx = xy[0] + v.getWidth() / 2f, cy = xy[1] + v.getHeight() / 2f;
        return cx > -dm.widthPixels * 0.05f && cx < dm.widthPixels * 1.05f && cy > 0 && cy < dm.heightPixels;
    }
    static boolean isTile(View v) { return v != null && v.getClass().getName().contains("BubbleTextView") || (v != null && isBubble(v.getClass())); }
    static boolean isBubble(Class<?> c) { for (Class<?> k = c; k != null; k = k.getSuperclass()) if (k.getName().equals("com.android.launcher3.BubbleTextView")) return true; return false; }

    static View resolveClose(Object qtm, Object[] ts, View stock) throws Throwable {
        Object tgt = null;
        if (ts != null) for (Object o : ts) if (o != null && XposedHelpers.getIntField(o, "mode") == 1) { tgt = o; break; }
        if (tgt == null) return stock;
        String pkg = pkgOf(tgt);
        int taskId = XposedHelpers.getIntField(tgt, "taskId");
        boolean stockTile = stock != null && isBubble(stock.getClass());
        if (stockTile && onScreen(stock) && (pkg == null || pkg.equals(viewPkg(stock)))) return stock;
        // 1) the exact view this task was launched from
        for (int i = 0; i < NOPEN; i++) {
            if (openIds[i] == taskId && openViews[i] != null) {
                View v = (View) openViews[i].get();
                if (v != null && isBubble(v.getClass()) && onScreen(v) && (pkg == null || pkg.equals(viewPkg(v)))) return v;
            }
        }
        // 2) stock gave a folder icon: pick the matching tile of a 2x2 big folder (small folders keep their icon)
        if (stock != null && !stockTile && stock.getClass().getName().endsWith("BigFolderIcon") && pkg != null) {
            if (mBigCont == null) mBigCont = mth(stock.getClass(), "getBigFolderIconContainer");
            ViewGroup cont = (ViewGroup) mBigCont.invoke(stock);
            int uid = XposedHelpers.getIntField(XposedHelpers.getObjectField(tgt, "taskInfo"), "userId");
            View any = null;
            for (int i = 0; cont != null && i < cont.getChildCount(); i++) {
                View ch = cont.getChildAt(i);
                if (!isBubble(ch.getClass()) || !pkg.equals(viewPkg(ch)) || !onScreen(ch)) continue;
                if (viewUser(ch) == uid) return ch;
                if (any == null) any = ch;
            }
            if (any != null) return any;
        }
        return stock;
    }

    // ================================================================ 6. launcher content behind the window
    static final ArrayList<WeakReference<View>> HIDDEN = new ArrayList<WeakReference<View>>();
    static volatile boolean contentActive;
    static volatile long contentEndedAt;
    static final Handler H = new Handler(Looper.getMainLooper());
    static AnimatorSet curContent; static boolean contentSuperseded;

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
                    reshapeContent((AnimatorSet) first, (Boolean) p.args[0], XposedHelpers.getObjectField(p.thisObject, "mLauncher"));
                } catch (Throwable t) { Hook.log(T + "content: " + t); }
            }
        });
        Hook.log(T + "hooked QuickstepTransitionManager.getLauncherContentAnimator");
    }

    static SpringInterp siCache;
    static SpringInterp homeInterp(double resp) {
        SpringInterp c = siCache;
        if (c == null || c.r != resp) { c = new SpringInterp(1.0, resp); siCache = c; }
        return c;
    }

    static void reshapeContent(final AnimatorSet set, final boolean opening, Object launcher) {
        final SpringInterp si = homeInterp(g("aodwp_ht_home_resp", 350) / 1000.0);
        // the home fade finishes together with the window fade-in (window is opaque at p=.38 of the open spring)
        final SpringInterp fadeSi = opening ? homeInterp(Math.min(g("aodwp_ht_home_resp", 350), g("aodwp_ht_open_resp", 300)) / 1000.0 * 0.8) : si;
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
            if (tg.getClass().getName().contains("HiddenApps")) continue;
            View v = (View) tg;
            if (pn.toLowerCase().contains("scale")) {
                // always start from where the view is NOW (an interrupted transition leaves it mid-way)
                oa.setFloatValues(v.getScaleX(), opening ? small : 1f);
                oa.setInterpolator(si);
                oa.setDuration(si.dur);
                if (!views.contains(v)) views.add(v);
            }
        }
        // dock and workspace must fade with the rest (they were left bright/sharp beside the window)
        try {
            for (String gname : new String[] { "getHotseat", "getWorkspace" }) {
                Object o = XposedHelpers.callMethod(launcher, gname);
                if (o instanceof View && !views.contains(o)) views.add((View) o);
            }
        } catch (Throwable t) { }
        if (doAlpha) {
            for (View v : views) {
                float cur = v.getAlpha();
                ObjectAnimator al;
                if (opening) {
                    if (cur <= 0.01f) continue;
                    al = ObjectAnimator.ofFloat(v, View.ALPHA, cur, 0f);
                } else {
                    if (cur >= 0.99f && !isHidden(v)) continue;
                    al = ObjectAnimator.ofFloat(v, View.ALPHA, clamp01(cur), 1f);   // from the current alpha, never from 0
                }
                al.setInterpolator(fadeSi); al.setDuration(fadeSi.dur);
                set.play(al);
                if (!views.contains(v)) views.add(v);
            }
        }
        // a previous content animator must not fight this one; it is cancelled silently (values stay where they are)
        AnimatorSet prev = curContent;
        if (prev != null && prev != set && prev.isRunning()) { contentSuperseded = true; try { prev.cancel(); } catch (Throwable t) { } contentSuperseded = false; }
        curContent = set;
        contentActive = true;
        final boolean fAlpha = doAlpha;
        set.addListener(new AnimatorListenerAdapter() {
            boolean done;
            void fin(boolean cancel) {
                if (done) return; done = true;
                if (curContent == set) curContent = null;
                if (cancel && contentSuperseded) return;
                contentActive = false; contentEndedAt = SystemClock.uptimeMillis();
                if (!fAlpha) return;
                if (opening && !cancel) { for (View v : views) markHidden(v); }
                else if (cancel) { for (View v : views) markHidden(v); }   // keep state; Launcher.onResume safety restores if nobody follows up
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
                        if (contentActive || HIDDEN.isEmpty() || cur != null) return;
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
    static final Object[] zCall = new Object[3];    // reused varargs array for invokeOriginalMethod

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
                float dt = zLast == 0 ? 1f / 120f : Math.min(0.025f, (ns - zLast) / 1e9f);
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
                zCall[0] = zMethod; zCall[1] = zWm; zCall[2] = zArgs;
                zInvoke.invoke(null, zCall);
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
