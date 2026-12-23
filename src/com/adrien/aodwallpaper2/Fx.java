package com.adrien.aodwallpaper2;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.app.WallpaperManager;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

// v33: (1) folders / app drawer -> globe ZoomIn/ZoomOut (Earth's built-in folder zoom, never sent by Nothing's launcher)
//      (2) gyro tilt parallax -> extra Offset_ on top of the page offset, home screen only.
class Fx {
    static final String ACTION = "fr.adrien.aodwp.WP_FX";
    static final String CMD = "fr.adrien.aodwp.";
    static final String[] WPS = {"com.miui.miwallpaper.earth", "com.miui.miwallpaper.snowmountain", "com.miui.miwallpaper.geometry"};

    // ---------- launcher side ----------
    static boolean folderOpen, drawerOpen, sentIn;

    static void push(Context c) {
        boolean want = (folderOpen && Home.g("aodwp_fx_folder", 1) == 1) || (drawerOpen && Home.g("aodwp_fx_drawer", 1) == 1);
        if (want == sentIn) return;
        sentIn = want;
        String m = want ? "ZoomIn" : "ZoomOut";
        boolean ok = false;
        try { // straight to the wallpaper engine (oneway binder), no broadcast queue
            IBinder tok = ((Activity) c).getWindow().getDecorView().getWindowToken();
            if (tok != null) { WallpaperManager.getInstance(c).sendWallpaperCommand(tok, CMD + m, 0, 0, 0, null); ok = true; }
        } catch (Throwable t) { Hook.log("fx cmd: ", t); }
        if (!ok) for (String pk : WPS) {
            try { c.sendBroadcast(new Intent(ACTION).setPackage(pk).putExtra("m", m).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)); } catch (Throwable ignored) {}
        }
        Hook.log("fx " + (want ? "ZoomIn" : "ZoomOut") + " folder=" + folderOpen + " drawer=" + drawerOpen);
    }

    static Object allAppsV;
    static Object allApps(Class<?> ls) throws Exception {
        if (allAppsV == null) { java.lang.reflect.Field f = ls.getDeclaredField("ALL_APPS"); f.setAccessible(true); allAppsV = f.get(null); }
        return allAppsV;
    }
    static Context ctx() { Activity a = Home.ref == null ? null : Home.ref.get(); return a; }

    static int hookNames(Class<?> c, XC_MethodHook h, String... names) {
        int n = 0;
        for (String s : names) { try { n += XposedBridge.hookAllMethods(c, s, h).size(); } catch (Throwable ignored) {} }
        return n;
    }

    static void launcher(ClassLoader cl) {
        try {
            Class<?> folder = XposedHelpers.findClass("com.android.launcher3.folder.Folder", cl);
            int a = hookNames(folder, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    folderOpen = true; Context c = ctx(); if (c != null) push(c);
                }
            }, "animateOpen");
            int b = hookNames(folder, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (!folderOpen) return;
                    folderOpen = false; Context c = ctx(); if (c != null) push(c);
                }
            }, "handleClose", "closeComplete");
            Hook.log("fx folder hooks open=" + a + " close=" + b);
        } catch (Throwable t) { Hook.log("fx folder: ", t); }
        try {
            final Class<?> ls = XposedHelpers.findClass("com.android.launcher3.LauncherState", cl);
            Class<?> la = XposedHelpers.findClass("com.android.launcher3.Launcher", cl);
            int n = hookNames(la, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object st = p.args.length > 0 ? p.args[0] : null; if (st == null) return;
                        boolean all = st == allApps(ls);
                        if (all == drawerOpen) return;
                        drawerOpen = all; push((Context) p.thisObject);
                    } catch (Throwable ignored) {}
                }
            }, "onStateSetStart");
            hookNames(la, new XC_MethodHook() { // leaving the launcher (app opened): release the zoom
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    folderOpen = false; drawerOpen = false; push((Context) p.thisObject);
                }
            }, "onPause");
            Hook.log("fx drawer hooks=" + n);
        } catch (Throwable t) { Hook.log("fx drawer: ", t); }
        pinHook(cl);
    }

    // ---------- pinned widgets (launcher side) ----------
    static boolean pinReset = true; static long prefT; static int pinOn = 1, pinR = 150, pinD = 20, pinS = 5;
    static final java.util.HashMap<Class<?>, Boolean> wsCls = new java.util.HashMap<>();

    static boolean isWorkspace(Object o) {
        Class<?> c = o.getClass(); Boolean b = wsCls.get(c);
        if (b == null) {
            boolean r = false;
            for (Class<?> k = c; k != null; k = k.getSuperclass()) if ("Workspace".equals(k.getSimpleName())) { r = true; break; }
            b = r; wsCls.put(c, b);
        }
        return b;
    }

    /** Hooks the most derived onScrollChanged of the launcher's Workspace (View's own is called for every view). */
    static void pinHook(ClassLoader cl) {
        try {
            java.lang.reflect.Method m = null;
            for (Class<?> k = XposedHelpers.findClassIfExists("com.android.launcher3.Workspace", cl); k != null && m == null; k = k.getSuperclass())
                try { m = k.getDeclaredMethod("onScrollChanged", int.class, int.class, int.class, int.class); } catch (NoSuchMethodException ignored) {}
            if (m == null) m = View.class.getDeclaredMethod("onScrollChanged", int.class, int.class, int.class, int.class);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try { if (isWorkspace(p.thisObject)) pin((android.view.ViewGroup) p.thisObject); } catch (Throwable t) { Hook.log("pin: ", t); }
                }
            });
            Hook.log("pin hook ok on " + m.getDeclaringClass().getName());
        } catch (Throwable t) { Hook.log("pin hook: ", t); }
    }

    static void pin(android.view.ViewGroup ws) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - prefT > 400) {
            prefT = now;
            pinOn = Home.g("aodwp_pin", 1); pinR = Home.g("aodwp_pin_ratio", 150);
            pinD = Home.g("aodwp_pin_depth", 20); pinS = Home.g("aodwp_pin_scale", 5);
        }
        boolean ident = pinOn != 1 || Math.abs(ws.getScaleX() - 1f) > 0.01f || ws.getWidth() == 0;
        if (ident && pinReset) return;
        pinReset = ident;
        float W = ws.getWidth(), H = Math.max(1, ws.getHeight()), cx = ws.getScrollX() + W / 2f;
        float r = (pinR - 100) / 100f, d = pinD / 100f, s = pinS / 100f;
        ws.setClipChildren(false);
        for (int i = 0; i < ws.getChildCount(); i++) {
            View pg = ws.getChildAt(i);
            if (!(pg instanceof android.view.ViewGroup)) continue;
            android.view.ViewGroup pv = (android.view.ViewGroup) pg; pv.setClipChildren(false);
            float off = W == 0 ? 0 : ((pg.getLeft() + pg.getWidth() / 2f) - cx) / W;
            float sc = ident ? 1f : 1f - s * Math.min(1f, Math.abs(off));
            pg.setScaleX(sc); pg.setScaleY(sc);
            View c0 = pv.getChildCount() > 0 ? pv.getChildAt(0) : null;
            if (!(c0 instanceof android.view.ViewGroup)) continue;
            android.view.ViewGroup box = (android.view.ViewGroup) c0; box.setClipChildren(false);
            for (int j = 0; j < box.getChildCount(); j++) {
                View c = box.getChildAt(j);
                if (ident) { c.setTranslationX(0f); continue; }
                float cy = (c.getTop() + c.getHeight() / 2f) / H;
                c.setTranslationX((r + d * (0.5f - cy)) * off * W);
            }
        }
    }

    // ---------- wallpaper side ----------
    static Object w; static boolean zoomed;
    static float base = 50f, tilt, lastSent = -999f; static long lastT, lastSendT, lastChk;
    static volatile boolean vis = true;     // wallpaper engine visible (false = screen off / covered: no sensor)
    static android.hardware.SensorManager sm; static android.hardware.SensorEventListener lis;
    static java.lang.reflect.Method sendM;

    static boolean desk() {
        try { return Wp.engine != null && "show_desk".equals(XposedHelpers.getObjectField(Wp.engine, "mWallpaperState")); } catch (Throwable t) { return false; }
    }

    static boolean lockScr() {
        try { return Wp.engine != null && "show_lock".equals(XposedHelpers.getObjectField(Wp.engine, "mWallpaperState")); } catch (Throwable t) { return false; }
    }

    static void send(String m) {
        if (w == null) return;
        Wp.resending = true;
        try {
            if (sendM == null) {
                for (Class<?> c = w.getClass(); c != null && sendM == null; c = c.getSuperclass())
                    for (java.lang.reflect.Method mm : c.getDeclaredMethods())
                        if (mm.getName().equals("sendUnityMessage") && mm.getParameterTypes().length == 1) { mm.setAccessible(true); sendM = mm; break; }
            }
            sendM.invoke(w, m);
        } catch (Throwable t) { Hook.log("fx send: ", t); }
        Wp.resending = false;
    }

    static void zoom(String m) {
        boolean in = "ZoomIn".equals(m);
        if (in && !desk()) return;
        if (in == zoomed) return;
        zoomed = in; send(m);
    }

    static void onWpCreate(final Object wp) {
        w = wp;
        try {
            ((Context) wp).registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    String m = i.getStringExtra("m"); if (m == null) return;
                    zoom(m); Hook.log("fx wp bc " + m);
                }
            }, new IntentFilter(ACTION), Context.RECEIVER_EXPORTED);
        } catch (Throwable t) { Hook.log("fx wp receiver: ", t); }
    }

    // Called from the sendUnityMessage hook for messages that leave the home screen.
    static void leavingDesk() {
        if (zoomed) { zoomed = false; send("ZoomOut"); }
    }

    static int gi(String k, int d) { return w == null ? d : Wp.wpg(w, k, d); }


    static void startTilt() {
        if (lis != null || w == null || !vis || gi("aodwp_tilt", 1) != 1 || !lockScr()) return;
        try {
            sm = (android.hardware.SensorManager) ((Context) w).getSystemService(Context.SENSOR_SERVICE);
            android.hardware.Sensor gy = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE);
            if (gy == null) return;
            final float k = gi("aodwp_tilt_pct", 100) / 100f, tau = Math.max(200, gi("aodwp_tilt_tau", 1400)) / 1000f, lim = gi("aodwp_tilt_max", 12);
            tilt = 0; lastT = 0; lastChk = 0;
            lis = new android.hardware.SensorEventListener() {
                public void onAccuracyChanged(android.hardware.Sensor s, int a) {}
                public void onSensorChanged(android.hardware.SensorEvent e) {
                    long t = e.timestamp;
                    // state check (reflection) only every ~0.5 s, not on each sensor event
                    if (t - lastChk > 500000000L || lastChk == 0) { lastChk = t; if (!vis || !lockScr()) { stopTilt(); return; } } if (lastT == 0) { lastT = t; return; }
                    float dt = Math.min(0.1f, (t - lastT) / 1e9f); lastT = t;
                    // leaky integration of the turn rate (y = turning the phone left/right, z = twisting it):
                    // the globe follows the motion, then eases back to the page position on its own.
                    float rate = (float) Math.toDegrees(-e.values[1] - 0.5f * e.values[2]);
                    tilt = tilt * (1f - dt / tau) + rate * dt * 0.6f * k;
                    if (tilt > lim) tilt = lim; else if (tilt < -lim) tilt = -lim;
                    long now = android.os.SystemClock.uptimeMillis();
                    float out = base + tilt;
                    if (now - lastSendT < 33 || Math.abs(out - lastSent) < 0.15f) return;
                    lastSendT = now; lastSent = out;
                    send("Offset_" + (Math.round(out * 10f) / 10f));
                }
            };
            android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(w, "mHandler");
            sm.registerListener(lis, gy, android.hardware.SensorManager.SENSOR_DELAY_GAME, h);
            Hook.log("fx tilt on");
        } catch (Throwable t) { lis = null; Hook.log("fx tilt: ", t); }
    }

    static void stopTilt() {
        if (lis == null) return;
        try { sm.unregisterListener(lis); } catch (Throwable ignored) {}
        lis = null;
        if (Math.abs(tilt) > 0.05f) { tilt = 0; send("Offset_" + (Math.round(base * 10f) / 10f)); }
        tilt = 0;
        Hook.log("fx tilt off");
    }
}
