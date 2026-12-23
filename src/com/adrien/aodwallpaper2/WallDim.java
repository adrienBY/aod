package com.adrien.aodwallpaper2;

import android.animation.TimeInterpolator;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.Surface;
import android.view.SurfaceHolder;

import java.lang.ref.WeakReference;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * v79: static wallpapers behave like the super wallpaper on lock: Android's ImageWallpaper (it runs in SystemUI) draws
 * the lock/AOD dim ITSELF, frame by frame, on its own surface. The dim therefore stays exactly on the wallpaper
 * (right page position / parallax / zoom) however the window manager moves the wallpaper between the home screen,
 * the lock screen and the AOD - no separate dim layer to be uncovered or doubled.
 * Lock: 0 -> AOD dim on the OxygenOS alpha spring (700 ms) from the power press; kept through the AOD;
 * wake / unlock: back to 0. Off: aodwp_walldim=0. Brightness on the AOD: aodwp_walldim_bright (57 %).
 */
final class WallDim {
    static WeakReference<Object> ENG;
    static volatile Rect lastSurf;                 // v82: surface frame, for DepthClock's mask mapping
    static volatile float level;
    static float from, to, adur;
    static long a0;
    static TimeInterpolator ip;
    static volatile boolean anim;
    static volatile boolean pumping; static boolean hiRate;
    static Handler H;

    static boolean on() { return Lucent.g("aodwp_walldim", 1) == 1; }
    /** True when a static ImageWallpaper is showing and we can draw on it. */
    static volatile boolean failed;
    static boolean handles() { return on() && !failed && ENG != null && ENG.get() != null; }
    static boolean active() { return level > 0.003f || (anim && to > 0f); }

    static void install(ClassLoader cl) {
        Class<?> ce = XposedHelpers.findClassIfExists("com.android.systemui.wallpapers.ImageWallpaper$CanvasEngine", cl);
        if (ce == null) { Hook.log("walldim: no ImageWallpaper$CanvasEngine"); return; }
        XposedBridge.hookAllMethods(ce, "drawFrameOnCanvas", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    if (!on() || failed || p.args.length != 1 || !(p.args[0] instanceof Bitmap)) return;
                    ENG = new WeakReference<>(p.thisObject);
                    // v133: while our frame pump runs, it is the ONLY drawer. A system-triggered draw in between landed at
                    // a random moment with a stale time: an out-of-step frame -> the "sometimes vibrates" lock morph.
                    if (pumping && !inPump && Lucent.g("aodwp_walldim_onedrawer", 1) == 1) { foreign++; pump(); p.setResult(null); return; }
                    if (draw(p.thisObject, (Bitmap) p.args[0])) p.setResult(null);
                } catch (Throwable t) { Hook.log("walldim draw hook: " + t); }   // falls through to the stock draw
            }
        });
        // keep the bitmap loaded (stock unloads it after every draw): we redraw it every frame during the lock
        XposedBridge.hookAllMethods(ce, "unloadBitmapIfNotUsedInternal", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) { if (on()) p.setResult(null); }
        });
        XposedBridge.hookAllMethods(ce, "onDestroy", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                Object e = ENG != null ? ENG.get() : null;
                if (e == p.thisObject) ENG = null;
            }
        });
        try {
            HandlerThread ht = new HandlerThread("aodwp-walldim", android.os.Process.THREAD_PRIORITY_DISPLAY);
            ht.start();
            H = new Handler(ht.getLooper());
        } catch (Throwable t) { Hook.log("walldim thread: " + t); }
        Hook.log("walldim hook ok");
    }

    /** Our version of CanvasEngine.drawFrameOnCanvas: the stock bitmap draw + our dim. Caller holds the engine locks. */
    static boolean draw(Object e, Bitmap b) {
        SurfaceHolder sh = (SurfaceHolder) XposedHelpers.getObjectField(e, "mSurfaceHolder");
        if (sh == null || b == null || b.isRecycled()) return false;
        Surface s = sh.getSurface();
        if (s == null || !s.isValid()) return false;
        boolean wcg = false;
        try { wcg = XposedHelpers.getBooleanField(e, "mWideColorGamut"); } catch (Throwable ignored) {}
        try {                                                   // v108: ask the display for 120 Hz while the clock moves here
            boolean fast = WallClock.unlockAnimating() || WallClock.animating() || Stage.moving();
            if (fast != hiRate && android.os.Build.VERSION.SDK_INT >= 31) {
                hiRate = fast;
                s.setFrameRate(fast ? 120f : 0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT, Surface.CHANGE_FRAME_RATE_ALWAYS);
            }
        } catch (Throwable ignored) {}
        Canvas c;
        try { c = wcg ? (Canvas) XposedHelpers.callMethod(s, "lockHardwareWideColorGamutCanvas") : s.lockHardwareCanvas(); }
        catch (Throwable t) { return false; }
        if (c == null) return false;
        try {
            Rect f = sh.getSurfaceFrame();
            lastSurf = f;
            try { XposedHelpers.setObjectField(e, "mLastDest", f); } catch (Throwable ignored) {}
            try { ((Rect) XposedHelpers.getObjectField(e, "mLastWallpaperSize")).set(0, 0, b.getWidth(), b.getHeight()); } catch (Throwable ignored) {}
            c.drawBitmap(b, null, f, null);
            try { LockWidgets.wall(b, f, e); } catch (Throwable ignored) {}   // v139: lock widget glass texture
            try { Adapt.wall(b, f, e); } catch (Throwable ignored) {}         // v140: Adaptive clock colours
            float l = level;
            if (l > 0.003f) c.drawColor(Math.round(255 * Math.min(1f, l)) << 24);
            float sd = Stage.dim();                             // v105: the lock screen's dim, under the staged clock
            if (sd > 0.003f) c.drawColor(Math.round(255 * sd) << 24);
            try { Probe.wallDraw(); } catch (Throwable ignored) {}
            try { WallClock.drawOn(c, f, e); } catch (Throwable t) { Hook.log("wclock draw: " + t); WallClock.phase = 0; }
            try { WallClock.drawUnlock(c, f, e); } catch (Throwable t) { Hook.log("wclock unlock draw: " + t); WallClock.unlockEnd("draw error"); }
            try { Stage.draw(c, f, e); } catch (Throwable t) { Hook.log("stage draw: " + t); Stage.die("draw error"); }
            try { XposedHelpers.setBooleanField(e, "mDrawn", true); } catch (Throwable ignored) {}
        } finally {
            try { s.unlockCanvasAndPost(c); } catch (Throwable ignored) {}
        }
        return true;
    }

    /** Redraw now with the current level (our thread). */
    static volatile boolean inPump; static volatile int foreign;
    static void redraw() {
        Object e = ENG != null ? ENG.get() : null;
        if (e == null) return;
        Object lock = XposedHelpers.getObjectField(e, "mLock"), sl = XposedHelpers.getObjectField(e, "mSurfaceLock");
        synchronized (lock) {
            Bitmap b = (Bitmap) XposedHelpers.getObjectField(e, "mBitmap");
            if (b == null || b.isRecycled()) { XposedHelpers.callMethod(e, "drawFrameInternal"); return; }   // loads, then draws through our hook
            synchronized (sl) { draw(e, b); }
        }
    }

    static float aodDim() { return 1f - Math.max(10, Math.min(100, Lucent.g("aodwp_walldim_bright", 26))) / 100f; }

    /** Power press (lock from an unlocked screen). */
    static void lock(long t0) {
        try { WallClock.unlockEnd("lock"); } catch (Throwable ignored) {}
        if (!handles()) return;
        try { WallClock.capture(t0); } catch (Throwable t) { Hook.log("wclock: " + t); }
        go(level, aodDim(), t0, Math.max(100, Lucent.g("aodwp_walldim_ms", 900)), LOCK_EASE);   // v81: a real 700 ms curve (the 320 spring was done in ~200 ms)
        Hook.log("walldim: lock -> " + aodDim());
    }

    /** Wake / unlock: back to the plain wallpaper. */
    static void wake(String why) {
        try { WallClock.abort(why); } catch (Throwable ignored) {}
        if (!active()) return;
        go(level, 0f, SystemClock.uptimeMillis(), Math.max(0, Lucent.g("aodwp_walldim_out_ms", 300)), ShadeDim.OUT);
        Hook.log("walldim: wake (" + why + ")");
    }

    static final android.view.animation.PathInterpolator LOCK_EASE = new android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f);
    /** v81: keep frames coming while WallClock animates. */
    static void pump() {
        if (H == null) return;
        H.post(new Runnable() { public void run() {
            if (!pumping) { pumping = true; Choreographer.getInstance().postFrameCallback(PUMP); }
        } });
    }

    static void go(final float a, final float b, final long t0, final float dur, final TimeInterpolator i) {
        if (H == null) return;
        H.post(new Runnable() { public void run() {
            from = a; to = b; a0 = t0; adur = Math.max(1f, dur); ip = i; anim = true;
            if (!pumping) { pumping = true; Choreographer.getInstance().postFrameCallback(PUMP); }
        } });
    }

    static final Choreographer.FrameCallback PUMP = new Choreographer.FrameCallback() {
        @Override public void doFrame(long ns) {
            try {
                WallClock.frameMs = ns / 1000000L;               // v101: vsync time (same clock as uptimeMillis)
                boolean clk = WallClock.animating() || WallClock.unlockAnimating();
                if (!anim && !clk) { pumping = false; redraw(); return; }
                inPump = true;
                if (anim) {
                    float f = (SystemClock.uptimeMillis() - a0) / adur;
                    if (f >= 1f) { level = to; anim = false; }
                    else level = from + (to - from) * ip.getInterpolation(Math.max(0f, f));
                }
                try { redraw(); } finally { inPump = false; }
                if (anim || WallClock.animating() || WallClock.unlockAnimating()) Choreographer.getInstance().postFrameCallback(this);
                else pumping = false;
            } catch (Throwable t) {
                pumping = false; anim = false; failed = true; level = 0f;      // never leave the wallpaper dimmed
                Hook.log("walldim frame: " + t + " -> disabled, restoring the plain wallpaper");
                try { redraw(); } catch (Throwable ignored) {}
            }
        }
    };
}
