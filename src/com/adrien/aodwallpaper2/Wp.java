package com.adrien.aodwallpaper2;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.SystemClock;
import android.provider.Settings;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

// Inside the MIUI super wallpaper: lock from home plays desk -> lock (reverse unlock) -> AOD,
// and Unity gets a couple of frames after resuming before an animated event (no time jump).
class Wp {
    static final String SW = "com.miui.miwallpaper.basesuperwallpaper.SuperWallpaper";
    static boolean done, paused, resending;
    static long resumedAt;
    static Runnable pendingAod, deferred;
    static Object engine;
    static long holdUntil, lockAnimUntil, earlyAodUntil, offT;
    static float ema; static android.os.Handler offH; static int sendErr;
    static volatile String pendingRefresh;
    static void flushRefresh(Object w) {
        String r = pendingRefresh; if (r == null) return; pendingRefresh = null;
        resending = true;
        try { call(w, "sendUnityMessage", r); Hook.log("refresh flushed: " + r); } catch (Throwable t) { Hook.log("flush: ", t); }
        resending = false;
    }

    static int revMs() {
        try {
            Context c = (Context) Wp.call(engine == null ? null : XposedHelpers.getObjectField(engine, "this$0"), "getApplicationContext");
            return android.provider.Settings.Global.getInt(c.getContentResolver(), "aodwp_rev_ms", 1150);
        } catch (Throwable t) { return 1150; }
    }

    // Defer an AOD request until the reversed unlock (desk -> lock) has finished.
    static XC_MethodHook holdAod(final String what) {
        return new XC_MethodHook() {
            @Override protected void beforeHookedMethod(final MethodHookParam p) {
                if (resending) return;
                long now = android.os.SystemClock.uptimeMillis();
                if (now < earlyAodUntil) { p.setResult(null); Hook.log("dropped duplicate " + what); return; }
                if (now >= holdUntil) return;
                try {
                    Object w = p.thisObject.getClass().getName().endsWith("Engine") ? XposedHelpers.getObjectField(p.thisObject, "this$0") : p.thisObject;
                    android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(w, "mHandler");
                    if (deferred != null) h.removeCallbacks(deferred);
                    final Object o = p.thisObject; final Object[] a = p.args.clone();
                    deferred = new Runnable() { public void run() {
                        deferred = null; resending = true;
                        try { Wp.call(o, what, a); } catch (Throwable t) { Hook.log("deferred " + what + ": ", t); }
                        resending = false;
                    } };
                    h.postDelayed(deferred, holdUntil - now);
                    p.setResult(null);
                    Hook.log("held " + what + " " + (holdUntil - now) + "ms");
                } catch (Throwable t) { Hook.log("hold: ", t); }
            }
        };
    }

    // Power pressed on the home screen (system_server tells us before showing the keyguard):
    // desk -> lock pose now; the real sleep comes from the lock screen a moment later.
    static void lockFromDesk() {
        try {
            final Object e = engine; if (e == null) return;
            if (!"show_desk".equals(XposedHelpers.getObjectField(e, "mWallpaperState"))) return;
            Object w = XposedHelpers.getObjectField(e, "this$0");
            int mode = wpg(w, "aodwp_wplock", 2);
            if (mode == 2) {
                // Start the AOD animation now, straight from the desk pose (day -> night -> globe, one move).
                android.os.Handler hh = (android.os.Handler) XposedHelpers.getObjectField(w, "mHandler");
                XposedHelpers.setBooleanField(w, "mHadUnLocked", false);
                call(w, "unityResume");
                long since = android.os.SystemClock.uptimeMillis() - resumedAt;
                final Object fe = e;
                hh.postDelayed(new Runnable() { public void run() {
                    resending = true;
                    try { call(fe, "goToAodState", 0); } catch (Throwable t) { Hook.log("early aod: ", t); }
                    resending = false;
                } }, since < 90 ? 90 - since : 0);
                holdUntil = 0;
                earlyAodUntil = android.os.SystemClock.uptimeMillis() + 2500;
                lockAnimUntil = android.os.SystemClock.uptimeMillis() + 2500;
                Hook.log("power on home: early AOD");
                return;
            }
            if (mode != 1) { Hook.log("power on home: Lock pose skipped"); return; }
            android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(w, "mHandler");
            h.removeMessages(1);
            h.sendEmptyMessageDelayed(1, 4000);
            XposedHelpers.setBooleanField(w, "mHadUnLocked", false);
            call(w, "unityResume");
            call(w, "sendUnityMessage", "Lock");
            XposedHelpers.setObjectField(e, "mWallpaperState", "show_lock");
            holdUntil = android.os.SystemClock.uptimeMillis() + revMs();
            lockAnimUntil = android.os.SystemClock.uptimeMillis() + 2500;
            Hook.log("power on home: desk -> Lock (reverse)");
        } catch (Throwable t) { Hook.log("lockFromDesk: ", t); }
    }

    // Reflection cache: class -> name -> methods indexed by arg count (first match up the hierarchy, as before).
    private static final java.util.HashMap<Class<?>, java.util.HashMap<String, java.lang.reflect.Method[]>> MC = new java.util.HashMap<>();
    private static java.lang.reflect.Method findM(Class<?> k0, String name, int n) {
        synchronized (MC) {
            java.util.HashMap<String, java.lang.reflect.Method[]> byName = MC.get(k0);
            if (byName == null) { byName = new java.util.HashMap<>(); MC.put(k0, byName); }
            java.lang.reflect.Method[] arr = byName.get(name);
            if (n < 8 && arr != null && arr[n] != null) return arr[n];
            for (Class<?> c = k0; c != null; c = c.getSuperclass()) {
                for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(name) && m.getParameterTypes().length == n) {
                        try { m.setAccessible(true); } catch (Throwable ignored) {}
                        if (n < 8) { if (arr == null) { arr = new java.lang.reflect.Method[8]; byName.put(name, arr); } arr[n] = m; }
                        return m;
                    }
                }
            }
        }
        return null;
    }

    static Object call(Object o, String name, Object... args) {
        java.lang.reflect.Method m = findM(o.getClass(), name, args.length);
        if (m == null) throw new RuntimeException("no method " + name + " in " + o.getClass());
        try { return m.invoke(o, args); }
        catch (Throwable t) { throw new RuntimeException(name + ": " + t); }
    }

    static int wpg(Object w, String k, int d) { return Cfg.g(k, d); }

    static void install(ClassLoader cl) {
        if (done) return;
        final Class<?> sw = XposedHelpers.findClassIfExists(SW, cl);
        if (sw == null) return;
        done = true;
        final Class<?> eng = XposedHelpers.findClassIfExists(SW + "$SuperWallpaperEngine", cl);
        try {
            XposedBridge.hookAllMethods(sw, "unityPause", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) { paused = true; }
            });
            XposedBridge.hookAllMethods(sw, "unityResume", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (paused) { paused = false; resumedAt = android.os.SystemClock.uptimeMillis(); }
                }
            });
            XposedBridge.hookAllMethods(sw, "sendUnityMessage", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(final MethodHookParam p) {
                    try { onSend(p); } catch (Throwable t) { if (sendErr++ < 3) Hook.log("sendUnity hook: ", t); }
                }
                private void onSend(final MethodHookParam p) {
                    if (resending || p.args.length != 1 || !(p.args[0] instanceof String)) return;
                    final String m = (String) p.args[0];
                    if (m.startsWith("Offset_")) {
                        try {
                            final Object w = p.thisObject;
                            int k = wpg(w, "aodwp_pagerot_pct", 100), lead = wpg(w, "aodwp_pagerot_lead", 0);
                            float out = 50f + (Float.parseFloat(m.substring(7)) - 50f) * k / 100f;
                            Fx.base = out;
                            long now = android.os.SystemClock.uptimeMillis();
                            if (lead > 0) {
                                ema = (now - offT > 200) ? out : ema + (out - ema) * 0.35f;
                                final float target = out;
                                out = out + (out - ema) * lead / 100f;
                                if (offH == null) offH = new android.os.Handler(android.os.Looper.getMainLooper());
                                offH.removeCallbacksAndMessages(null);
                                offH.postDelayed(new Runnable() { public void run() { ema = target; resending = true;
                                    try { call(w, "sendUnityMessage", "Offset_" + (Math.round((target + Fx.tilt) * 10f) / 10f)); } catch (Throwable ignored) {}
                                    resending = false; } }, 70);
                            }
                            offT = now;
                            out += Fx.tilt; Fx.lastSent = out;
                            p.args[0] = "Offset_" + (Math.round(out * 10f) / 10f);
                        } catch (Throwable ignored) {}
                        return;
                    }
                    if (m.startsWith("Refresh_")) {
                        long now = android.os.SystemClock.uptimeMillis();
                        if ("Refresh_30".equals(m) || now >= lockAnimUntil) { pendingRefresh = null; Hook.log("unity " + m); return; }
                        // Don't drop it (that left Unity stuck at 30 fps after a quick lock/unlock): defer it.
                        pendingRefresh = m; p.setResult(null);
                        final Object w = p.thisObject;
                        final android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(w, "mHandler");
                        h.postDelayed(new Runnable() { public void run() {
                            long left = lockAnimUntil - android.os.SystemClock.uptimeMillis();
                            if (left > 0) h.postDelayed(this, left + 20); else flushRefresh(w);
                        } }, lockAnimUntil - now + 20);
                        return;
                    }
                    if ("Lock".equals(m) || m.startsWith("AOD") || m.startsWith("ForceAOD") || "ForceLock".equals(m)) Fx.leavingDesk();
                    if ("Desk".equals(m) || m.startsWith("AOD") || m.startsWith("ForceAOD")) Fx.stopTilt();
                    if ("Lock".equals(m) || "ForceLock".equals(m)) {
                        try { ((android.os.Handler) XposedHelpers.getObjectField(p.thisObject, "mHandler")).postDelayed(new Runnable() {
                            public void run() { Fx.startTilt(); } }, 400); } catch (Throwable ignored) {}
                    }
                    if ("Desk".equals(m)) earlyAodUntil = 0;
                    if ("Desk".equals(m) && pendingRefresh != null) { lockAnimUntil = 0; flushRefresh(p.thisObject); }
                    if (!("Lock".equals(m) || "Desk".equals(m))) return;
                    long since = android.os.SystemClock.uptimeMillis() - resumedAt;
                    if (since >= 90) return;
                    p.setResult(null);
                    android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(p.thisObject, "mHandler");
                    h.postDelayed(new Runnable() { public void run() {
                        resending = true;
                        try { Wp.call(p.thisObject, "sendUnityMessage", m); } catch (Throwable t) { Hook.log("resend: ", t); }
                        resending = false;
                    } }, 90 - since);
                    Hook.log("deferred " + m + " by " + (90 - since) + "ms after resume");
                }
            });
            XposedBridge.hookAllMethods(sw, "onCreate", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Context c = (Context) p.thisObject;
                        c.registerReceiver(new BroadcastReceiver() {
                            @Override public void onReceive(Context cc, Intent i) { lockFromDesk(); }
                        }, new IntentFilter(Sys.ACTION_WP_LOCK), Context.RECEIVER_EXPORTED);
                    } catch (Throwable t) { Hook.log("wp receiver: ", t); }
                    Fx.onWpCreate(p.thisObject);
                }
            });
            if (eng != null) {
                XC_MethodHook grab = new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Object w = XposedHelpers.getObjectField(p.thisObject, "this$0");
                            if (!XposedHelpers.getBooleanField(w, "mIsPreview")) engine = p.thisObject;
                        } catch (Throwable ignored) {}
                    }
                };
                XposedBridge.hookAllMethods(eng, "onVisibilityChanged", grab);
                XposedBridge.hookAllMethods(eng, "onVisibilityChanged", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            if (p.thisObject != engine || p.args.length < 1) return;
                            Fx.vis = Boolean.TRUE.equals(p.args[0]);
                            if (Fx.vis) {
                                ((android.os.Handler) XposedHelpers.getObjectField(XposedHelpers.getObjectField(p.thisObject, "this$0"), "mHandler"))
                                    .postDelayed(new Runnable() { public void run() { Fx.startTilt(); } }, 400);
                            } else { Fx.leavingDesk(); Fx.stopTilt(); }
                        } catch (Throwable ignored) {}
                    }
                });
                XposedBridge.hookAllMethods(eng, "onCommand", grab);
                XposedBridge.hookAllMethods(eng, "onCommand", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            Object a = p.args.length > 0 ? p.args[0] : null;
                            if (!(a instanceof String) || !((String) a).startsWith(Fx.CMD + "Zoom")) return;
                            if (p.thisObject == engine) Fx.zoom(((String) a).substring(Fx.CMD.length()));
                            p.setResult(null);
                        } catch (Throwable t) { Hook.log("wp onCommand: ", t); }
                    }
                });
                XposedBridge.hookAllMethods(eng, "onGoingToSleep", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            final Object e = p.thisObject;
                            if (!"show_desk".equals(XposedHelpers.getObjectField(e, "mWallpaperState"))) return;
                            final Object w = XposedHelpers.getObjectField(e, "this$0");
                            if (XposedHelpers.getBooleanField(w, "mIsPreview")) return;
                            if (wpg(w, "aodwp_wplock", 2) == 0 || android.os.SystemClock.uptimeMillis() < earlyAodUntil) { Hook.log("sleep from desk: direct AOD"); return; }
                            final Context ctx = (Context) XposedHelpers.getObjectField(e, "mContext");
                            XposedHelpers.setBooleanField(w, "mHadUnLocked", false);
                            XposedHelpers.setBooleanField(w, "mScreenOn", false);
                            final int ms = revMs();
                            holdUntil = android.os.SystemClock.uptimeMillis() + ms;
                            android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(w, "mHandler");
                            h.removeMessages(1);
                            h.sendEmptyMessageDelayed(1, 2600 + ms);
                            Wp.call(w, "unityResume");
                            Wp.call(w, "sendUnityMessage", "Lock");
                            XposedHelpers.setObjectField(e, "mWallpaperState", "show_lock");
                            if (pendingAod != null) h.removeCallbacks(pendingAod);
                            pendingAod = new Runnable() { public void run() {
                                pendingAod = null; holdUntil = 0;
                                try {
                                    if (XposedHelpers.getBooleanField(w, "mScreenOn")) return;
                                    boolean ev = (Boolean) Wp.call(w, "isSupportEventStartedGoingToSleep", ctx);
                                    int y = ev ? -1 : XposedHelpers.getIntField(w, "mAodYPos");
                                    Wp.call(e, "goToAodState", y);
                                } catch (Throwable t) { Hook.log("aod after lock: ", t); }
                            } };
                            h.postDelayed(pendingAod, ms);
                            p.setResult(null);
                            Hook.log("sleep from desk: Lock, AOD in " + ms + "ms");
                        } catch (Throwable t) { Hook.log("wp sleep: ", t); }
                    }
                });
                XposedBridge.hookAllMethods(eng, "goToAodState", holdAod("goToAodState"));
                XposedBridge.hookAllMethods(sw, "gotoAod", holdAod("gotoAod"));
                XposedBridge.hookAllMethods(eng, "onAmbientModeChanged", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) { try { if (pendingAod != null) p.setResult(null); } catch (Throwable ignored) {} }
                });
                XposedBridge.hookAllMethods(eng, "onWakeUp", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        holdUntil = 0;
                        try {
                            if (deferred != null) {
                                Object w0 = XposedHelpers.getObjectField(p.thisObject, "this$0");
                                ((android.os.Handler) XposedHelpers.getObjectField(w0, "mHandler")).removeCallbacks(deferred);
                                deferred = null;
                            }
                        } catch (Throwable ignored) {}
                        if (pendingAod == null) return;
                        try {
                            Object w = XposedHelpers.getObjectField(p.thisObject, "this$0");
                            ((android.os.Handler) XposedHelpers.getObjectField(w, "mHandler")).removeCallbacks(pendingAod);
                        } catch (Throwable ignored) {}
                        pendingAod = null;
                    }
                });
            }
            Hook.log("wallpaper hooks ok");
        } catch (Throwable t) { Hook.log("wallpaper hooks: ", t); }
    }
}
