package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Choreographer;
import android.view.SurfaceControl;
import android.view.View;
import android.view.WindowManager;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * v37: fingerprint "liquid drop" unlock (port of fingerprint-unlock.html).
 * On fingerprint unlock from the visible lock screen, an overlay above the keyguard renders the drop
 * with one AGSL shader fed by three live images:
 *   wall = the live wallpaper (mirror of the wallpaper layer, captured every frame),
 *   ui   = the keyguard UI as it was at unlock (one capture of the shade window),
 *   home = everything behind the overlay and keyguard (launcher + wallpaper), captured every frame.
 * The real unlock is held back two frames so the overlay is on screen before the keyguard leaves.
 * Any failure -> overlay removed, the stock unlock + fingerprint animation run as before.
 * A SystemUI crash mid-drop turns the drop off at the next SystemUI start (aodwp_fpanim=0).
 */
class FpDrop {
    static final String LIVE = "aodwp_fpanim_live", FAILS = "aodwp_fpanim_fails";
    static boolean on() { return Lucent.g("aodwp_fpanim", 0) == 1; }   // v38: off by default

    static final float FPS = 90f, FS = 20f, F1 = 136f;
    static final float[][] T_R = {{22f,0f},{26f,0.1f},{34f,0.17f},{42f,0.22f},{50f,0.26f},{58f,0.33f},{70f,0.4f},{86f,0.48f},{98f,0.66f},{110f,0.92f},{122f,1.35f},{142f,1.6f}};
    static final float[][] T_MIN = {{48f,0f},{60f,1f}};
    static final float[][] T_MOUT = {{84f,0f},{104f,1f}};
    static final float[][] T_RIM = {{23f,0f},{30f,1f},{88f,1f},{102f,0.2f},{114f,0f}};
    static final float[][] T_UI = {{22f,1f},{28f,0.4f},{36f,0f}};
    static final float[][] T_SMEAR = {{22f,0f},{32f,1f},{44f,1f},{54f,0f}};
    static final float[][] T_MILK = {{24f,0f},{28f,0.85f},{40f,0.75f},{49f,0f}};
    static final float[][] T_DOME = {{22f,0f},{28f,0.062f},{38f,0.27f},{46f,0.405f},{52f,0.28f},{57f,0.061f},{64f,0.017f},{90f,0.01f},{142f,0f}};
    static final float[][] T_SOFT = {{80f,0f},{100f,1f}};
    static final float[][] T_WASH = {{20f,0f},{26f,0.2f},{40f,0.7f},{84f,0.72f},{102f,0.4f},{120f,0.1f},{136f,0f}};
    static final float[][] T_SPOT = {{20f,0f},{25f,0.7f},{38f,0f}};
    static final float[][] T_ZOOM = {{96f,1.045f},{142f,1f}};

    static float K(float[][] k, float f) {
        int n = k.length;
        if (f <= k[0][0]) return k[0][1];
        if (f >= k[n - 1][0]) return k[n - 1][1];
        int i = 0; while (k[i + 1][0] < f) i++;
        float[] p0 = k[Math.max(i - 1, 0)], p1 = k[i], p2 = k[i + 1], p3 = k[Math.min(i + 2, n - 1)];
        float t = (f - p1[0]) / (p2[0] - p1[0]), t2 = t * t, t3 = t2 * t, span = p2[0] - p1[0];
        float d0 = p2[0] - p0[0], d1 = p3[0] - p1[0];
        float s1 = (p2[1] - p0[1]) / (d0 == 0 ? 1 : d0) * span, s2 = (p3[1] - p1[1]) / (d1 == 0 ? 1 : d1) * span;
        return (2 * t3 - 3 * t2 + 1) * p1[1] + (t3 - 2 * t2 + t) * s1 + (-2 * t3 + 3 * t2) * p2[1] + (t3 - t2) * s2;
    }
    static float cl(float x) { return Math.max(0f, Math.min(1f, x)); }

    static final String SRC = ""
        + "uniform shader wall;\n"
        + "uniform shader ui;\n"
        + "uniform shader home;\n"
        + "uniform float2 res;\n"
        + "uniform float2 c;\n"
        + "uniform float2 fp;\n"
        + "uniform float r;\n"
        + "uniform float dome;\n"
        + "uniform float depth;\n"
        + "uniform float mIn;\n"
        + "uniform float mOut;\n"
        + "uniform float rim;\n"
        + "uniform float soft;\n"
        + "uniform float wash;\n"
        + "uniform float spot;\n"
        + "uniform float zoom;\n"
        + "uniform float uia;\n"
        + "uniform float smear;\n"
        + "uniform float milk;\n"
        + "\n"
        + "float th(float x) { x = clamp(x, -9.0, 9.0); float e = exp(2.0 * x); return (e - 1.0) / (e + 1.0); }\n"
        + "\n"
        + "float3 lockAt(float2 p) {\n"
        + "    float4 w = float4(wall.eval(p));\n"
        + "    float4 u = float4(ui.eval(p)) * uia;\n"
        + "    return u.rgb + w.rgb * (1.0 - u.a);\n"
        + "}\n"
        + "float3 homeAt(float2 p) { return float3(home.eval(res * 0.5 + (p - res * 0.5) / zoom).rgb); }\n"
        + "float3 scene(float2 p, float k) {\n"
        + "    if (k > 0.999) return homeAt(p);\n"
        + "    if (k < 0.001) return lockAt(p);\n"
        + "    return mix(lockAt(p), homeAt(p), k);\n"
        + "}\n"
        + "float3 blurred(float2 p, float rad, float k) {\n"
        + "    float3 s = scene(p, k);\n"
        + "    for (int i = 0; i < 6; i++) {\n"
        + "        float a = float(i) * 1.0472 + 0.4;\n"
        + "        s += scene(p + float2(cos(a), sin(a)) * rad, k);\n"
        + "    }\n"
        + "    return s / 7.0;\n"
        + "}\n"
        + "// Liquid drop height field (px): central dome + rounded edge + meniscus skirt.\n"
        + "float height(float2 p) {\n"
        + "    float R = max(r, 1.0);\n"
        + "    float d = length(p - c);\n"
        + "    float e = R - d;\n"
        + "    float x = d / R;\n"
        + "    float q = max(1.0 - x * x, 0.0);\n"
        + "    float dm = dome * R * q * q;\n"
        + "    float wb = (0.07 + 0.05 * soft) * R + 1.5;\n"
        + "    float bev = 0.3 * R * 0.5 * (1.0 + th((e - 0.03 * R) / wb));\n"
        + "    float ws = 0.18 * R + 4.0;\n"
        + "    float sk = 0.05 * R * 0.5 * (1.0 + th(e / ws));\n"
        + "    return rim * (dm + bev + sk);\n"
        + "}\n"
        + "float2 bend(float2 p, float3 N, float eta, float dd) {\n"
        + "    float3 T = refract(float3(0.0, 0.0, -1.0), N, eta);\n"
        + "    return p + T.xy / max(-T.z, 0.05) * dd;\n"
        + "}\n"
        + "\n"
        + "half4 main(float2 p) {\n"
        + "    float2 d = p - c;\n"
        + "    float dist = length(d);\n"
        + "    float2 n = dist > 0.001 ? d / dist : float2(0.0);\n"
        + "    float R = max(r, 1.0);\n"
        + "    float x = dist / R;\n"
        + "    float inside = smoothstep(1.03, 0.97, x);\n"
        + "    float k = mix(mOut, mix(mOut, 1.0, mIn), inside);\n"
        + "    float o = max(dist - R, 0.0);\n"
        + "    float2 pull = -n * smear * 0.5 * o * exp(-o / (0.35 * res.y));\n"
        + "    float3 col;\n"
        + "    if (rim < 0.001 || dist > R * 1.9 + 60.0) {\n"
        + "        col = scene(p + pull, k);\n"
        + "    } else {\n"
        + "        float h = height(p);\n"
        + "        float s = 1.5;\n"
        + "        float2 g = float2(height(p + float2(s, 0.0)) - height(p - float2(s, 0.0)),\n"
        + "                          height(p + float2(0.0, s)) - height(p - float2(0.0, s))) / (2.0 * s);\n"
        + "        float3 N = normalize(float3(-g, 1.0));\n"
        + "        float slope = length(g);\n"
        + "        float lod = clamp((slope - 0.7) * 2.5, 0.0, 5.0) + milk * 3.0 * inside;\n"
        + "        float dd = h + depth * rim;\n"
        + "        float2 pp = p + pull;\n"
        + "        if (lod > 0.4) {\n"
        + "            col = blurred(bend(pp, N, 1.0 / 1.333, dd), exp2(lod) * 0.7, k);\n"
        + "        } else {   // dispersion: red bends least\n"
        + "            col = float3(scene(bend(pp, N, 1.0 / 1.318, dd), k).r,\n"
        + "                         scene(bend(pp, N, 1.0 / 1.333, dd), k).g,\n"
        + "                         scene(bend(pp, N, 1.0 / 1.348, dd), k).b);\n"
        + "        }\n"
        + "        float F = clamp(pow(1.0 - N.z, 3.0) * 1.9, 0.0, 1.0) * rim;    // Fresnel\n"
        + "        if (F > 0.01) {\n"
        + "            float3 Rv = reflect(float3(0.0, 0.0, -1.0), N);\n"
        + "            float2 sb = Rv.xy - float2(-0.4, -0.5);\n"
        + "            float3 studio = float3(0.8 - 0.18 * Rv.y) + exp(-dot(sb, sb) * 6.0) * 0.5;\n"
        + "            float3 env = mix(blurred(p - Rv.xy * R * 0.6, 24.0, k), studio, 0.6);\n"
        + "            col = mix(col, env, F);\n"
        + "        }\n"
        + "        col = mix(col, float3(0.97), smoothstep(0.6, 2.6, slope) * 0.5 * rim);   // light scattered in the edge\n"
        + "        col = mix(col, float3(0.96), milk * inside * 0.8);                        // milky first contact\n"
        + "        col *= mix(float3(1.0), float3(0.965, 0.98, 1.0), clamp(h / (R * 0.6), 0.0, 1.0));\n"
        + "        float3 H1 = normalize(normalize(float3(-0.45, -0.6, 0.7)) + float3(0.0, 0.0, 1.0));\n"
        + "        float nh = max(dot(N, H1), 0.0);\n"
        + "        col += (pow(nh, 120.0) * 0.45 + pow(nh, 25.0) * 0.1) * rim * (1.0 - 0.7 * soft);\n"
        + "        float3 H2 = normalize(normalize(float3(0.5, 0.6, 0.6)) + float3(0.0, 0.0, 1.0));\n"
        + "        col += pow(max(dot(N, H2), 0.0), 120.0) * 0.22 * rim * (1.0 - 0.7 * soft);\n"
        + "    }\n"
        + "    col = mix(col, float3(0.92), wash * mix(0.5, 0.3, inside));\n"
        + "    col += exp(-distance(p, fp) / (0.06 * res.x)) * spot;\n"
        + "    return half4(half3(min(col, float3(1.0))), 1.0);\n"
        + "}\n"
        + "\n";

    static final Handler H = new Handler(Looper.getMainLooper());
    static Handler bg;
    static RuntimeShader shader; static String shaderErr;
    static volatile boolean active, resumed, capBusy;
    static float sx = -1, sy = -1;                        // sensor centre (screen px)
    static java.lang.ref.WeakReference<View> udfps;
    static WindowManager wm;
    static DropView view;
    static volatile SurfaceControl mirror, mroot, shadeSc, overlaySc;
    static volatile SurfaceControl[] excl;
    static volatile Bitmap uiBmp, wallBmp, homeBmp;
    static final java.util.ArrayDeque<Bitmap> OLD = new java.util.ArrayDeque<>();
    static int W, Hh; static float scale, speed;
    static java.lang.reflect.Member meth; static Object thiz; static Object[] args;
    static boolean excludeWarned;

    static void log(String s, Throwable t) { Hook.log("drop: " + s, t); }
    static void log(String s) { Hook.log("drop: " + s); }

    // ---------------------------------------------------------------- setup
    static void install(ClassLoader cl) {
        try {
            android.os.HandlerThread ht = new android.os.HandlerThread("aodwp-drop"); ht.start();
            bg = new Handler(ht.getLooper());
            Class<?> uv = XposedHelpers.findClassIfExists("com.nothing.systemui.biometrics.NTUdfpsView", cl);
            if (uv != null) XposedBridge.hookAllMethods(uv, "onFingerDown", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        View v = (View) p.thisObject; int[] l = new int[2]; v.getLocationOnScreen(l);
                        if (v.getWidth() > 0) { sx = l[0] + v.getWidth() / 2f; sy = l[1] + v.getHeight() / 2f; }
                        udfps = new java.lang.ref.WeakReference<>(v);
                    } catch (Throwable ignored) {}
                }
            });
            Class<?> arc = XposedHelpers.findClassIfExists("com.android.systemui.biometrics.AuthRippleController", cl);
            int rip = 0;
            if (arc != null) rip = XposedBridge.hookAllMethods(arc, "showUnlockRipple", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) { try { if (active) p.setResult(null); } catch (Throwable t) { log("ripple hook: ", t); } }
            }).size();
            Class<?> kvm = XposedHelpers.findClassIfExists("com.android.systemui.keyguard.KeyguardViewMediator", cl);
            if (kvm != null) XposedBridge.hookAllMethods(kvm, "onStartedGoingToSleep", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try { if (active) H.post(new Runnable() { public void run() { safeFinish("sleep"); } }); } catch (Throwable t) { log("sleep hook: ", t); }
                }
            });
            log("hooks ok (udfps=" + (uv != null) + " ripple=" + rip + ")");
        } catch (Throwable t) { log("install: ", t); }
    }

    /** SystemUI start: a drop still marked live means SystemUI died during it -> turn it off. */
    static void boot(final Context c) {
        try {
            android.content.ContentResolver cr = c.getContentResolver();
            if (Settings.Global.getInt(cr, LIVE, 0) == 1) {
                Settings.Global.putInt(cr, LIVE, 0);
                Settings.Global.putInt(cr, "aodwp_fpanim", 0);
                log("SystemUI died during the drop last time: drop turned OFF (settings put global aodwp_fpanim 1 to retry)");
            }
        } catch (Throwable t) { log("boot: ", t); }
        if (bg != null) bg.post(new Runnable() { public void run() { shaderReady(); } });
    }

    static synchronized boolean shaderReady() {
        if (shader != null) return true;
        if (shaderErr != null) return false;
        try { shader = new RuntimeShader(SRC); log("shader ok"); return true; }
        catch (Throwable t) { shaderErr = String.valueOf(t); log("shader FAILED: ", t); return false; }
    }

    static void setLive(int v) {
        try { Context c = Lucent.ctx(); if (c != null) Settings.Global.putInt(c.getContentResolver(), LIVE, v); } catch (Throwable ignored) {}
    }

    static void fail(String where, Throwable t) {
        log("FAILED (-> stock unlock) in " + where + ": ", t);
        try {
            Context c = Lucent.ctx();
            if (c != null) {
                int n = Settings.Global.getInt(c.getContentResolver(), FAILS, 0) + 1;
                Settings.Global.putInt(c.getContentResolver(), FAILS, n);
                if (n >= 3) { Settings.Global.putInt(c.getContentResolver(), "aodwp_fpanim", 0); log("3 failures: drop turned OFF"); }
            }
        } catch (Throwable ignored) {}
        finish("fail");
    }

    // ---------------------------------------------------------------- reflection helpers
    static SurfaceControl surfaceOf(View v) throws Exception {
        Object vri = View.class.getMethod("getViewRootImpl").invoke(v);
        return vri == null ? null : (SurfaceControl) vri.getClass().getMethod("getSurfaceControl").invoke(vri);
    }
    static java.lang.reflect.Method mAsBitmap;
    static Bitmap bmpOf(Object buf) throws Exception {
        if (buf == null) return null;
        if (mAsBitmap == null) mAsBitmap = buf.getClass().getMethod("asBitmap");
        return (Bitmap) mAsBitmap.invoke(buf);
    }
    static java.lang.reflect.Method mCapLayers; static final Rect capRect = new Rect();
    static Bitmap capLayer(SurfaceControl sc, float s) throws Exception {
        if (sc == null) return null;
        if (mCapLayers == null) mCapLayers = Class.forName("android.window.ScreenCaptureInternal")
            .getMethod("captureLayers", SurfaceControl.class, Rect.class, float.class);
        capRect.set(0, 0, W, Hh);                                   // capture thread only
        return bmpOf(mCapLayers.invoke(null, sc, capRect, s));
    }
    static java.lang.reflect.Method findM(Class<?> c, String name, int n) {
        for (Class<?> k = c; k != null; k = k.getSuperclass())
            for (java.lang.reflect.Method m : k.getDeclaredMethods())
                if (m.getName().equals(name) && m.getParameterTypes().length == n) { m.setAccessible(true); return m; }
        return null;
    }
    static Class<?> cBuilder; static java.lang.reflect.Method mScale, mExcl, mBuild, mListener, mCapDisp, mGetBuf;
    static Object wms; static java.lang.reflect.Constructor<?> cBuilderCtor;
    /** Everything behind the overlay and the keyguard: launcher + live wallpaper. */
    static Bitmap capBehind() throws Exception {
        SurfaceControl[] ex = excl;
        if (ex == null) return null;
        if (cBuilder == null) {
            cBuilder = Class.forName("android.window.ScreenCaptureInternal$CaptureArgs$Builder");
            mScale = findM(cBuilder, "setFrameScale", 1);
            mExcl = findM(cBuilder, "setExcludeLayers", 1);
            mBuild = findM(cBuilder, "build", 0);
            mListener = Class.forName("android.window.ScreenCaptureInternal").getMethod("createSyncCaptureListener");
            wms = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
            mCapDisp = findM(wms.getClass(), "captureDisplay", 3);
        }
        if (mExcl == null || mCapDisp == null) {
            if (!excludeWarned) { excludeWarned = true; log("no setExcludeLayers/captureDisplay: home shows wallpaper only"); }
            return null;
        }
        if (cBuilderCtor == null) cBuilderCtor = cBuilder.getConstructor();
        Object b = cBuilderCtor.newInstance();
        if (mScale != null) mScale.invoke(b, scale);
        mExcl.invoke(b, (Object) ex);
        Object a = mBuild.invoke(b);
        Object l = mListener.invoke(null);
        mCapDisp.invoke(wms, 0, a, l);
        if (mGetBuf == null) mGetBuf = findM(l.getClass(), "getBuffer", 0);
        return bmpOf(mGetBuf.invoke(l));
    }
    static void invokeOriginal() throws Exception {
        XposedBridge.class.getMethod("invokeOriginalMethod", java.lang.reflect.Member.class, Object.class, Object[].class)
            .invoke(null, meth, thiz, args);
    }

    // ---------------------------------------------------------------- start / stop
    /** Called from BiometricUnlockController.startWakeAndUnlock (mode 5). True = drop owns this unlock. */
    static boolean tryStart(XC_MethodHook.MethodHookParam p) {
        if (!on() || active) return false;
        try {
            Object c = Hook.nswc; if (c == null) return false;
            View shade = (View) XposedHelpers.getObjectField(c, "mWindowRootView");
            Context ctx = shade.getContext();
            if (!ctx.getSystemService(android.os.PowerManager.class).isInteractive()) return false;
            if (!shaderReady()) return false;
            long t0 = SystemClock.uptimeMillis();
            wm = ctx.getSystemService(WindowManager.class);
            Rect bd = wm.getMaximumWindowMetrics().getBounds(); W = bd.width(); Hh = bd.height();
            scale = Math.max(.25f, Math.min(1f, Lucent.g("aodwp_fpanim_res", 60) / 100f));
            speed = Math.max(.25f, Lucent.g("aodwp_fpanim_speed", 100) / 100f);
            if (sx < 0) { sx = W / 2f; sy = Hh * .8f; }
            shadeSc = surfaceOf(shade);
            uiBmp = capLayer(shadeSc, 1f);                         // keyguard UI as it is now
            if (uiBmp == null) { log("no keyguard capture"); return false; }
            Object wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null);
            mirror = (SurfaceControl) wmg.getClass().getMethod("mirrorWallpaperSurface", int.class).invoke(wmg, 0);
            if (mirror == null) { log("no wallpaper mirror"); cleanup(); return false; }
            mroot = new SurfaceControl.Builder().setName("AODWP-drop").build();
            SurfaceControl.Transaction tr = new SurfaceControl.Transaction();
            tr.reparent(mirror, mroot).setLayer(mirror, 0);
            SurfaceControl.Transaction.class.getMethod("apply", boolean.class).invoke(tr, true);
            wallBmp = capLayer(mroot, scale);
            if (wallBmp == null) { log("no wallpaper capture"); cleanup(); return false; }
            homeBmp = wallBmp; keep(wallBmp);
            // The drop takes over from the fingerprint press animation.
            try { if (Fp.view != null) Fp.view.stop(); } catch (Throwable ignored) {}
            meth = p.method; thiz = p.thisObject; args = p.args.clone();
            resumed = false; capBusy = false; excl = null;
            active = true; setLive(1);
            view = new DropView(ctx);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(-1, -1, 2036 /* TYPE_SCREENSHOT */,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, android.graphics.PixelFormat.TRANSLUCENT);
            lp.layoutInDisplayCutoutMode = 3;
            lp.setFitInsetsTypes(0);
            lp.windowAnimations = 0;
            lp.setTitle("AODWP-drop");
            wm.addView(view, lp);
            H.postDelayed(RESUME, 250);                               // never hold the unlock longer than this
            H.postDelayed(TIMEOUT, (long) (3000 / speed));
            p.setResult(null);
            log("start " + W + "x" + Hh + " @" + scale + " sensor " + (int) sx + "," + (int) sy + " in " + (SystemClock.uptimeMillis() - t0) + "ms");
            return true;
        } catch (Throwable t) {
            log("start failed (-> stock unlock): ", t);
            active = false; setLive(0);
            try { if (view != null) wm.removeViewImmediate(view); } catch (Throwable ignored) {}
            view = null; cleanup();
            return false;
        }
    }

    static final Runnable RESUME = new Runnable() { public void run() {
        if (resumed) return; resumed = true;
        try { invokeOriginal(); } catch (Throwable t) { log("resume: ", t); }
    }};
    static final Runnable TIMEOUT = new Runnable() { public void run() { if (active) safeFinish("timeout"); } };
    /** finish() for callbacks: nothing may escape into SystemUI's main looper. */
    static void safeFinish(String why) { try { finish(why); } catch (Throwable t) { log("finish(" + why + "): ", t); } }

    static void finish(String why) {
        H.removeCallbacks(TIMEOUT);
        if (!resumed) { H.removeCallbacks(RESUME); RESUME.run(); }    // the real unlock always happens
        if (!active) return;
        active = false;
        try { if (view != null) wm.removeViewImmediate(view); } catch (Throwable ignored) {}
        view = null; excl = null; overlaySc = null;
        cleanup();
        setLive(0);
        if ("end".equals(why)) {
            try { Context c = Lucent.ctx(); if (c != null) Settings.Global.putInt(c.getContentResolver(), FAILS, 0); } catch (Throwable ignored) {}
        }
        log("end (" + why + ")");
    }

    /** Release on the capture thread, after any in-flight capture; let the last frames retire first. */
    static void cleanup() {
        final SurfaceControl m = mirror, r = mroot; mirror = null; mroot = null;
        final Bitmap u = uiBmp; uiBmp = null;
        wallBmp = null; homeBmp = null;
        Runnable rel = new Runnable() { public void run() {
            try { if (m != null) m.release(); } catch (Throwable ignored) {}
            try { if (r != null) r.release(); } catch (Throwable ignored) {}
            synchronized (OLD) { for (Bitmap b : OLD) try { b.recycle(); } catch (Throwable ignored) {} OLD.clear(); }
            try { if (u != null) u.recycle(); } catch (Throwable ignored) {}
        }};
        if (bg != null) bg.postDelayed(rel, 700); else rel.run();
    }

    // ---------------------------------------------------------------- live capture
    static void keep(Bitmap b) {
        synchronized (OLD) {
            OLD.add(b);
            while (OLD.size() > 8) { Bitmap o = OLD.poll(); if (o != wallBmp && o != homeBmp) try { o.recycle(); } catch (Throwable ignored) {} }
        }
    }
    static final Runnable CAPTURE = new Runnable() { public void run() {
        try {
            if (!active) return;
            Bitmap w = capLayer(mroot, scale);
            if (w != null) { keep(w); wallBmp = w; }
            Bitmap h = capBehind();
            if (h != null) { keep(h); homeBmp = h; }
        } catch (Throwable t) { log("capture: ", t); }
        finally { capBusy = false; }
    }};
    static void requestCapture() {
        if (capBusy || bg == null) return;
        capBusy = true; bg.post(CAPTURE);
    }

    // ---------------------------------------------------------------- drawing
    static final Matrix BSM = new Matrix();                         // draw thread only
    static BitmapShader bs(Bitmap b) {
        BitmapShader s = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        BSM.setScale(W / (float) b.getWidth(), Hh / (float) b.getHeight());
        s.setLocalMatrix(BSM);
        s.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
        return s;
    }

    static class DropView extends View {
        final Paint paint = new Paint();
        long t0;
        boolean first = true; Bitmap aw, ah, au;                                  // bitmaps whose shaders are currently set (wall/home change per capture)
        DropView(Context c) { super(c); }

        @Override protected void onDraw(Canvas cv) {
            if (!active) return;
            try { frame(cv); } catch (Throwable t) { final Throwable e = t; H.post(new Runnable() { public void run() { fail("draw", e); } }); }
        }

        void frame(Canvas cv) throws Exception {
            long now = SystemClock.uptimeMillis();
            if (t0 == 0) {
                t0 = now;
                // Our first frame goes on screen at the next vsync; release the real unlock one vsync after that.
                final Choreographer ch = Choreographer.getInstance();
                ch.postFrameCallback(new Choreographer.FrameCallback() { public void doFrame(long a) {
                    try {
                        ch.postFrameCallback(new Choreographer.FrameCallback() { public void doFrame(long b) {
                            try { H.removeCallbacks(RESUME); RESUME.run(); } catch (Throwable t) { log("resume cb: ", t); }
                        } });
                    } catch (Throwable t) { log("frame cb: ", t); try { RESUME.run(); } catch (Throwable ignored) {} }
                }});
                java.util.ArrayList<SurfaceControl> ex = new java.util.ArrayList<>();
                overlaySc = surfaceOf(this);
                if (overlaySc != null) ex.add(overlaySc);
                if (shadeSc != null) ex.add(shadeSc);
                try { if (Fp.view != null && Fp.view.isAttachedToWindow()) { SurfaceControl s = surfaceOf(Fp.view); if (s != null) ex.add(s); } } catch (Throwable ignored) {}
                try { View u = udfps == null ? null : udfps.get(); if (u != null && u.isAttachedToWindow()) { SurfaceControl s = surfaceOf(u); if (s != null) ex.add(s); } } catch (Throwable ignored) {}
                excl = ex.toArray(new SurfaceControl[0]);
            }
            float f = FS + (now - t0) * FPS * speed / 1000f;
            boolean last = f >= F1;
            if (last) f = F1;
            Bitmap wb = wallBmp, hb = homeBmp, ub = uiBmp;
            if (wb == null || hb == null || ub == null) throw new IllegalStateException("no images");
            RuntimeShader s = shader;
            float w = getWidth(), h = getHeight();
            if (wb != aw) { s.setInputShader("wall", bs(wb)); aw = wb; }     // shaders only when a new capture arrived
            if (ub != au) { s.setInputShader("ui", bs(ub)); au = ub; }
            if (hb != ah) { s.setInputShader("home", bs(hb)); ah = hb; }
            if (first) {                                                      // constant for the whole drop
                first = false;
                s.setFloatUniform("res", w, h);
                s.setFloatUniform("c", sx, sy);
                s.setFloatUniform("fp", sx, sy);
                s.setFloatUniform("depth", .9f * w);
            }
            s.setFloatUniform("r", Math.max(0f, K(T_R, f)) * w);
            s.setFloatUniform("dome", K(T_DOME, f));
            s.setFloatUniform("mIn", cl(K(T_MIN, f)));
            s.setFloatUniform("mOut", cl(K(T_MOUT, f)));
            s.setFloatUniform("rim", cl(K(T_RIM, f)));
            s.setFloatUniform("soft", cl(K(T_SOFT, f)));
            s.setFloatUniform("wash", cl(K(T_WASH, f)));
            s.setFloatUniform("spot", cl(K(T_SPOT, f)));
            s.setFloatUniform("zoom", K(T_ZOOM, f));
            s.setFloatUniform("uia", cl(K(T_UI, f)));
            s.setFloatUniform("smear", cl(K(T_SMEAR, f)));
            s.setFloatUniform("milk", cl(K(T_MILK, f)));
            paint.setShader(s);
            cv.drawRect(0, 0, w, h, paint);
            if (last) { H.post(new Runnable() { public void run() { safeFinish("end"); } }); return; }
            requestCapture();
            postInvalidateOnAnimation();
        }
    }
}
