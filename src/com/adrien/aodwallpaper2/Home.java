package com.adrien.aodwallpaper2;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.view.animation.PathInterpolator;
import android.os.SystemClock;
import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

// Launcher side: HyperOS-style zoom/fade of the whole home screen window.
class Home {
    static final String ACTION_OUT = "fr.adrien.aodwp.HOME_OUT";
    static final String ACTION_IN = "fr.adrien.aodwp.HOME_IN";
    static java.lang.ref.WeakReference<Activity> ref;
    static boolean hidden;
    static long inAt;

    // Cached (1 s) through Lucent.g: called per scroll frame from the launcher, and from SystemUI hooks
    // (where Home.ref is null: the old direct read always returned the default there, so those keys were dead).
    static int g(String k, int d) { return Lucent.g(k, d); }

    static View root() {
        Activity a = ref == null ? null : ref.get();
        if (a == null) return null;
        try { return a.getWindow().getDecorView(); } catch (Throwable t) { return null; }
    }

    static void out() { out(false); }

    /** force: SystemUI could not run the scene (no keyguard transition) -> the launcher fades itself as in v76. */
    static void out(boolean force) {
        View v = root(); if (v == null || (hidden && !force)) return;
        hidden = true;
        LockFx.force = force;
        try { if (LockFx.out(v)) { Hook.log("home out (lockfx)"); return; } } catch (Throwable t) { Hook.log("lockfx: ", t); }
        try { if (HyperUnlock.on() && HyperUnlock.out(v)) { Hook.log("home out (hyper)"); return; } } catch (Throwable t) { Hook.log("hunlock out: ", t); }
        final float small = g("aodwp_home_scale", 90) / 100f;
        v.animate().cancel();
        v.setPivotX(v.getWidth() / 2f); v.setPivotY(v.getHeight() / 2f);
        v.animate().scaleX(small).scaleY(small).alpha(0f).setStartDelay(0).setDuration(g("aodwp_home_out_ms", 320))
            .setInterpolator(new PathInterpolator(0.4f, 0f, 0.2f, 1f)).start();
        Hook.log("home out");
    }

    static void in() {
        View v = root(); if (v == null) return;
        LockFx.reset();
        try { BigGlass.unlocking(); } catch (Throwable t) { }
        inAt = android.os.SystemClock.uptimeMillis();
        hidden = false;
        try { if (HyperUnlock.on() && HyperUnlock.in(v)) { Hook.log("home in (hyper)"); Lucent.animStart("home in", g("aodwp_lucent_delay", 2600)); return; } } catch (Throwable t) { Hook.log("hunlock in: ", t); }
        final float small = g("aodwp_home_scale", 90) / 100f;
        v.animate().cancel();
        v.setPivotX(v.getWidth() / 2f); v.setPivotY(v.getHeight() / 2f);
        v.setScaleX(small); v.setScaleY(small); v.setAlpha(0f);
        v.animate().scaleX(1f).scaleY(1f).alpha(1f).setStartDelay(g("aodwp_home_in_delay", 180)).setDuration(g("aodwp_home_in_ms", 500))
            .setInterpolator(new PathInterpolator(0.05f, 0.7f, 0.1f, 1f)).start();
        Hook.log("home in");
        Lucent.animStart("home in", g("aodwp_lucent_delay", 2600));
    }

    /** v37: SystemUI's liquid drop is revealing home: show it at rest at once (the drop is the animation). */
    static void dropIn() {
        View v = root(); if (v == null) return;
        LockFx.reset();
        try { BigGlass.unlocking(); } catch (Throwable t) { }
        inAt = android.os.SystemClock.uptimeMillis();
        hidden = false;
        try { HyperUnlock.instant(); } catch (Throwable t) { Hook.log("hunlock instant: ", t); }
        v.animate().cancel();
        v.setScaleX(1f); v.setScaleY(1f); v.setAlpha(1f);
        Hook.log("home in (drop)");
        Lucent.animStart("home in", g("aodwp_lucent_delay", 2600));
    }

    static void restoreIfStuck() {
        View v = root(); if (v == null) return;
        if (hidden) { in(); return; }
        if (LockFx.active) LockFx.reset();
        if (v.getAlpha() >= 1f) return;
        if (android.os.SystemClock.uptimeMillis() - inAt < 1500) return;
        Hook.log("home restore (no unlock signal)");
        hidden = false; v.animate().cancel();
        v.setScaleX(1f); v.setScaleY(1f); v.setAlpha(1f);
    }

    static void install(ClassLoader cl) {
        try { // page scroll -> wallpaper offset (globe rotation); launcher pins it to page 0 otherwise
            Class<?> woi = XposedHelpers.findClass("com.android.launcher3.util.WallpaperOffsetInterpolator", cl);
            XposedBridge.hookAllMethods(woi, "wallpaperOffsetForScroll", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (g("aodwp_pagerot", 1) == 1) XposedHelpers.setBooleanField(p.thisObject, "mLockedToDefaultPage", false);
                }
            });
            Hook.log("page offset hook ok");
        } catch (Throwable t) { Hook.log("page offset: ", t); }
        try {
            XposedHelpers.findAndHookMethod("com.android.launcher3.Launcher", cl, "onCreate",
                "android.os.Bundle", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        final Activity a = (Activity) p.thisObject;
                        ref = new java.lang.ref.WeakReference<>(a);
                        IntentFilter f = new IntentFilter(); f.addAction(ACTION_OUT); f.addAction(ACTION_IN);
                        a.registerReceiver(new BroadcastReceiver() {
                            @Override public void onReceive(Context c, Intent i) {
                                if (ACTION_OUT.equals(i.getAction())) { LockFx.seq = i.getBooleanExtra("seq", false) || i.hasExtra("at"); out(i.getBooleanExtra("force", false)); } else if (i.getBooleanExtra("drop", false)) dropIn(); else in();
                            }
                        }, f, Context.RECEIVER_EXPORTED);
                        Hook.log("launcher receiver ok");
                    }
                });
            XposedHelpers.findAndHookMethod("com.android.launcher3.Launcher", cl, "onResume",
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        View v = root(); if (v != null) v.postDelayed(new Runnable() {
                            public void run() { restoreIfStuck(); } }, 250);
                    }
                });
        } catch (Throwable t) { Hook.log("launcher hooks: ", t); }
        Fx.launcher(cl);
    }
}
