package com.adrien.aodwallpaper2;

import android.animation.TimeInterpolator;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.view.WindowManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.View;
import android.view.animation.PathInterpolator;

import java.lang.ref.WeakReference;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * v77f: the lock -> AOD wallpaper dim drawn INSIDE the notification-shade (keyguard) window, at the very bottom of
 * its content, like OxygenOS' OplusKgdMask. It sits above the wallpaper and the fading home whatever WM does with the
 * wallpaper surface (moving the wallpaper above a SurfaceControl dim layer was the +410 ms "pop"), and it simply stays
 * as the AOD dim: no hand-over. Released (faded out) on screen-on / going-away.
 */
final class ShadeDim {
    static WeakReference<View> ROOT;
    static volatile float level;
    static float from, to, adur;
    static long a0;
    static TimeInterpolator ip;
    static boolean anim, pumping, registered;
    static final Handler MAIN = new Handler(Looper.getMainLooper());
    static final TimeInterpolator OUT = new PathInterpolator(0.3f, 0f, 0.2f, 1f);

    static boolean on() { return Lucent.g("aodwp_scene_dim_mode", 2) == 2; }
    static WeakReference<View> REAL;          // the actual NotificationShade window root (whatever its class is)
    static Drawable savedBg; static boolean bgSet;
    static final ColorDrawable DIM = new ColorDrawable(0xff000000);

    /** The real shade window root: the ViewRootImpl whose window title is NotificationShade. */
    static View realRoot() {
        View v = REAL != null ? REAL.get() : null;
        if (v != null && v.isAttachedToWindow()) return v;
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object g = wmg.getMethod("getInstance").invoke(null);
            java.util.List<?> roots = (java.util.List<?>) XposedHelpers.getObjectField(g, "mRoots");
            synchronized (XposedHelpers.getObjectField(g, "mLock")) {
                for (Object r : roots) {
                    WindowManager.LayoutParams lp = (WindowManager.LayoutParams) XposedHelpers.getObjectField(r, "mWindowAttributes");
                    CharSequence t = lp != null ? lp.getTitle() : null;
                    if (t != null && t.toString().contains("NotificationShade")) {
                        v = (View) XposedHelpers.callMethod(r, "getView");
                        REAL = new WeakReference<>(v);
                        Hook.log("shadedim: shade root = " + v.getClass().getName());
                        return v;
                    }
                }
            }
        } catch (Throwable t) { Hook.log("shadedim root: " + t); }
        return null;
    }

    /** Apply the current level as the shade root's background (drawn under all of the window's content). */
    static void apply() {
        View v = realRoot();
        if (v == null) return;
        float l = level;
        if (l > 0.003f) {
            if (!bgSet) { savedBg = v.getBackground(); bgSet = true; v.setBackground(DIM); }
            DIM.setAlpha(Math.round(255 * Math.min(1f, l)));
        } else if (bgSet) {
            v.setBackground(savedBg); savedBg = null; bgSet = false;
        }
    }
    static boolean active() { return level > 0.003f || (anim && to > 0f); }

    static void install(ClassLoader cl) {
        Class<?> c = XposedHelpers.findClassIfExists("com.android.systemui.shade.NotificationShadeWindowView", cl);
        if (c == null) { Hook.log("shadedim: no NotificationShadeWindowView"); return; }
        XC_MethodHook keep = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                try { ROOT = new WeakReference<>((View) p.thisObject); } catch (Throwable ignored) {}
            }
        };
        XposedBridge.hookAllConstructors(c, keep);
        XposedBridge.hookAllMethods(c, "onAttachedToWindow", keep);
        Hook.log("shadedim hook ok");
    }

    static void register(Context c) {
        if (registered || c == null) return;
        registered = true;
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
            c.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context x, Intent i) {
                    if (active()) { Hook.log("shadedim: screen on -> release"); release(Math.max(0, Lucent.g("aodwp_scene_dim_out_ms", 260))); }
                }
            }, f);
        } catch (Throwable t) { Hook.log("shadedim reg: " + t); }
    }

    /** Scene start: 0 -> dim on the OxygenOS alpha spring, same t0 and duration as the home fade. */
    static void start(long t0, float dur, float dim) {
        float B = 1f - dim, kg = Math.max(0, Math.min(90, Lucent.g("aodwp_scene_kg", 16))) / 100f;
        float d = Math.max(0f, Math.min(0.95f, 1f - B / (1f - kg)));
        go(level, d, t0, dur, OSpring.ALPHA);
        Hook.log("shadedim: start -> " + d + " (target brightness " + B + ", keyguard scrim " + kg + ") over " + dur + " ms");
    }

    /** Doze machine reached the AOD: Nothing's own AOD dim fades in now (~130 ms) -> fade ours out in step. */
    static void onDoze(String st) {
        if (!"DOZE_AOD".equals(st)) return;
        long ms = Math.max(0, Lucent.g("aodwp_scene_dim_aod_ms", 150));
        try { Scene.fadeMaskOut(ms); } catch (Throwable t) { Hook.log("shadedim mask: " + t); }
        if (!active()) return;
        Hook.log("shadedim: DOZE_AOD -> fade out over " + ms + " ms");
        go(level, 0f, SystemClock.uptimeMillis() + Math.max(0, Lucent.g("aodwp_scene_dim_aod_delay", 0)), ms, OUT);
    }

    static void release(long ms) {
        if (!active()) return;
        if (ms <= 0) { anim = false; level = 0f; inval(); Hook.log("shadedim: released"); return; }
        go(level, 0f, SystemClock.uptimeMillis(), ms, OUT);
    }

    static void go(final float a, final float b, final long t0, final float dur, final TimeInterpolator i) {
        MAIN.post(new Runnable() { public void run() {
            from = a; to = b; a0 = t0; adur = Math.max(1f, dur); ip = i; anim = true;
            if (!pumping) { pumping = true; Choreographer.getInstance().postFrameCallback(PUMP); }
        } });
    }

    static final Choreographer.FrameCallback PUMP = new Choreographer.FrameCallback() {
        @Override public void doFrame(long ns) {
            try {
                if (!anim) { pumping = false; return; }
                float f = (SystemClock.uptimeMillis() - a0) / adur;
                if (f >= 1f) { level = to; anim = false; }
                else level = from + (to - from) * ip.getInterpolation(Math.max(0f, f));
                inval();
                if (anim) Choreographer.getInstance().postFrameCallback(this);
                else { pumping = false; Hook.log("shadedim: settled at " + level); }
            } catch (Throwable t) { pumping = false; anim = false; Hook.log("shadedim frame: " + t); }
        }
    };

    static void inval() {
        try { apply(); } catch (Throwable t) { Hook.log("shadedim apply: " + t); }
    }
}
