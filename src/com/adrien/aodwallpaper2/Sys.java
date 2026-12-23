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

// system_server: power press on an unlocked screen with AOD on -> zoom the home out, show the
// lock screen while still awake, then sleep from the lock screen (the smooth path).
class Sys {
    static final String ACTION_WP_LOCK = "fr.adrien.aodwp.WP_LOCK";
    static boolean done, bypass, busy;
    static long busyAt;                       // watchdog: a stuck "busy" would swallow every power press
    static volatile long pressAt;             // v77l: last power press handled by our sequence
    static volatile Context pressCtx;
    static final java.util.WeakHashMap<Object, Float> LAST_BRT = new java.util.WeakHashMap<>();
    static volatile long wpKeepUntil;
    static volatile Runnable pendingSleep;
    static boolean doneReg;

    /** v77e: SystemUI tells us when its screen-off scene has ended; the real sleep follows (the timer is only the cap). */
    static void doneReceiver(Context c, final android.os.Handler h) {
        if (doneReg) return; doneReg = true;
        try {
            c.registerReceiver(new android.content.BroadcastReceiver() {
                @Override public void onReceive(Context cc, Intent i) {
                    try {
                        Runnable r = pendingSleep;
                        int w = Math.max(0, Math.min(1500, i.getIntExtra("wait", 30)));
                        Hook.log("SCENE_DONE received, pendingSleep=" + (r != null) + " -> sleep in " + w + " ms (t=" + android.os.SystemClock.uptimeMillis() + ")");
                        if (r == null) return;
                        h.removeCallbacks(r);
                        h.postDelayed(r, w);
                    } catch (Throwable t) { Hook.log("scene done recv: ", t); }
                }
            }, new IntentFilter(Scene.ACTION_DONE), Context.RECEIVER_EXPORTED);
            Hook.log("SCENE_DONE receiver ok");
        } catch (Throwable t) { doneReg = false; Hook.log("scene done reg: ", t); }
    }

    static int g(Context c, String k, int d) {
        try { return android.provider.Settings.Global.getInt(c.getContentResolver(), k, d); } catch (Throwable t) { return d; }
    }

    static void install(ClassLoader cl) {
        if (done) return; done = true;
        // v90: Essential Key -> weather on/off. InputManagerCallback is the one entry every key takes into the policy
        // (whatever subclass Nothing uses for PhoneWindowManager); fall back to PhoneWindowManager itself.
        try {
            Class<?> imc = XposedHelpers.findClassIfExists("com.android.server.wm.InputManagerCallback", cl);
            if (imc == null) imc = XposedHelpers.findClass("com.android.server.policy.PhoneWindowManager", cl);
            int n = XposedBridge.hookAllMethods(imc, "interceptKeyBeforeQueueing", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try { if (EKey.handle(p.thisObject, p.args)) p.setResult(0); } catch (Throwable t) { Hook.log("ekey: ", t); }
                }
            }).size();
            Hook.log("ekey hooks=" + n + " on " + imc.getName());
        } catch (Throwable t) { Hook.log("ekey hook: ", t); }
        try {
            Class<?> pwm = XposedHelpers.findClass("com.android.server.policy.PhoneWindowManager", cl);
            XposedBridge.hookAllMethods(pwm, "sleepDefaultDisplayFromPowerButton", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(final MethodHookParam p) {
                    if (bypass) return;
                    try {
                        final Object o = p.thisObject;
                        if (busy && android.os.SystemClock.uptimeMillis() - busyAt < 3000) { p.setResult(Boolean.TRUE); return; }
                        if ((Boolean) Wp.call(o, "isKeyguardShowing")) return;
                        final Context c = (Context) XposedHelpers.getObjectField(o, "mContext");
                        if (android.provider.Settings.Secure.getInt(c.getContentResolver(), "doze_always_on", 0) != 1) return;
                        if (g(c, "aodwp_power_seq", 1) != 1) return;
                        final boolean own = g(c, "aodwp_lock_owner", 1) == 1;
                        final int kgMs = g(c, "aodwp_kg_ms", own ? 20 : 370), sleepMs = own ? g(c, "aodwp_sleep_cap_ms", 1500) : g(c, "aodwp_sleep_ms", 430);   // owner: SystemUI says when the scene is over (SCENE_DONE); this is the cap
                        wpKeepUntil = g(c, "aodwp_wpkeep", 1) == 1 ? android.os.SystemClock.uptimeMillis() + sleepMs + 700 : 0;
                        final Object[] args = p.args.clone();
                        android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(o, "mHandler");
                        busy = true; busyAt = android.os.SystemClock.uptimeMillis(); pressAt = busyAt; pressCtx = c;
                        if (g(c, "aodwp_shot", 0) == 1) send(c, Shot.ACTION_SEQ, "com.android.systemui");
                        if (own) sendAt(c, Scene.ACTION, "com.android.systemui", android.os.SystemClock.uptimeMillis());
                        sendAt(c, Home.ACTION_OUT, "com.nothing.launcher", android.os.SystemClock.uptimeMillis());
                        Hook.log("power press t=" + android.os.SystemClock.uptimeMillis() + " owner=" + own);
                        for (String pk : new String[]{"com.miui.miwallpaper.earth", "com.miui.miwallpaper.snowmountain", "com.miui.miwallpaper.geometry"})
                            send(c, ACTION_WP_LOCK, pk);
                        h.postDelayed(new Runnable() { public void run() {
                            try { Hook.log("lockNow t=" + android.os.SystemClock.uptimeMillis()); Wp.call(o, "lockNow", (Object) null); } catch (Throwable t) { Hook.log("lockNow: ", t); }
                        } }, kgMs);
                        final android.os.Handler hh = h;
                        pendingSleep = new Runnable() { public void run() {
                            pendingSleep = null;
                            if (wpKeepUntil != 0) wpKeepUntil = android.os.SystemClock.uptimeMillis() + 700;
                            busy = false; bypass = true;
                            try {
                                args[0] = android.os.SystemClock.uptimeMillis();
                                Hook.log("real sleep t=" + args[0]);
                                Wp.call(o, "sleepDefaultDisplayFromPowerButton", args);
                            } catch (Throwable t) { Hook.log("sleep: ", t); }
                            bypass = false;
                        } };
                        h.postDelayed(pendingSleep, sleepMs);
                        if (own) doneReceiver(c, hh);
                        p.setResult(Boolean.TRUE);
                        Hook.log("power seq: kg " + kgMs + "ms, sleep " + sleepMs + "ms");
                    } catch (Throwable t) { busy = false; Hook.log("power hook: ", t); }
                }
            });
            Hook.log("system power hook ok");
            // v77l: the AOD's backlight drop (e.g. 39 -> 5 nits) after our lock scene was instant: on the panel it reads as a
            // black overlay over everything. Shortly after our power sequence, ramp brightness DEcreases slowly instead.
            try {
                Class<?> dpc = XposedHelpers.findClass("com.android.server.display.DisplayPowerController", cl);
                XposedBridge.hookAllMethods(dpc, "animateScreenBrightness", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args.length < 3 || !(p.args[0] instanceof Float) || !(p.args[2] instanceof Float)) return;
                            float tgt = (Float) p.args[0];
                            Float last = LAST_BRT.get(p.thisObject);
                            LAST_BRT.put(p.thisObject, tgt);
                            Context c = pressCtx;
                            long age = android.os.SystemClock.uptimeMillis() - pressAt;
                            if (c == null || pressAt == 0 || age > g(c, "aodwp_doze_ramp_window", 4000)) return;
                            if (last == null || !(tgt < last - 0.001f)) return;          // only decreases
                            float rate = g(c, "aodwp_doze_ramp", 35) / 100f;               // brightness units / s
                            if (rate <= 0f) return;
                            float r0 = (Float) p.args[2];
                            if (r0 == 0f || r0 > rate) {
                                p.args[2] = rate;
                                if (p.args.length > 3 && p.args[3] instanceof Boolean) p.args[3] = Boolean.TRUE;   // ignore animation limits
                                Hook.log("doze ramp: " + last + " -> " + tgt + " at " + rate + "/s (was " + r0 + "), " + age + " ms after press");
                            }
                        } catch (Throwable t) { Hook.log("doze ramp: ", t); }
                    }
                });
                Hook.log("doze ramp hook ok");
            } catch (Throwable t) { Hook.log("doze ramp hook: ", t); }
            // Keyguard appearing while awake: its transition ends before the shade owns the wallpaper,
            // so core hides the wallpaper (TO_BACK) for ~20ms -> black frame. Keep it during our sequence.
            try {
                Class<?> wwt = XposedHelpers.findClass("com.android.server.wm.WallpaperWindowToken", cl);
                XposedBridge.hookAllMethods(wwt, "setVisible", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args.length == 1 && Boolean.FALSE.equals(p.args[0]) && android.os.SystemClock.uptimeMillis() < wpKeepUntil) {
                                p.setResult(null);
                                Hook.log("kept wallpaper client-visible (power seq)");
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                XposedBridge.hookAllMethods(wwt, "commitVisibility", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args.length == 1 && Boolean.FALSE.equals(p.args[0]) && android.os.SystemClock.uptimeMillis() < wpKeepUntil) {
                                p.setResult(null);
                                Hook.log("kept wallpaper visible (power seq)");
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                Hook.log("wallpaper keep hook ok");
            } catch (Throwable t) { Hook.log("wpkeep: ", t); }
        } catch (Throwable t) { Hook.log("system hooks: ", t); }
    }

    static void sendAt(Context c, String action, String pkg, long at) {
        try {
            Intent i = new Intent(action).setPackage(pkg).addFlags(Intent.FLAG_RECEIVER_FOREGROUND).putExtra("at", at);
            Wp.call(c, "sendBroadcastAsUser", i, android.os.Process.myUserHandle());
        } catch (Throwable t) {
            try { c.sendBroadcast(new Intent(action).setPackage(pkg).putExtra("at", at)); } catch (Throwable ignored) {}
        }
    }

    static void send(Context c, String action, String pkg) {
        try {
            Intent i = new Intent(action).setPackage(pkg).addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            Wp.call(c, "sendBroadcastAsUser", i, android.os.Process.myUserHandle());
        } catch (Throwable t) {
            try { c.sendBroadcast(new Intent(action).setPackage(pkg)); } catch (Throwable ignored) {}
        }
    }
}
