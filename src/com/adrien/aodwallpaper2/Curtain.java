package com.adrien.aodwallpaper2;

import android.app.WallpaperManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorSpace;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Handler;
import android.os.Looper;
import android.os.OutcomeReceiver;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.View;
import android.view.WindowManager;

import java.lang.ref.WeakReference;
import java.util.concurrent.Executor;

/**
 * v78 "curtain": the whole lock -> AOD scene is drawn by us in a top-most SystemUI window, so nothing Nothing OS does
 * underneath (the late lock-screen scene, the wallpaper moving between windows, scrims) can show. Frames:
 *   instant snapshot of the home screen (fades out on the OxygenOS alpha spring, 700 ms)
 *   over the wallpaper, dimmed to the AOD brightness on the same spring
 *   + the AOD clock, drawn by CosClock itself (60 ms delay, alpha spring, 116 % -> 100 % scale)
 * When the real AOD underneath has settled (DOZE_AOD + its transitions), the curtain fades away onto an identical
 * picture. Any wake, unlock, error or timeout removes it at once. Off switch: aodwp_curtain=0 (v77j behaviour).
 */
final class Curtain {
    static final Handler MAIN = new Handler(Looper.getMainLooper());
    static Context ctx;
    static WindowManager wm;
    static View view;
    static boolean added;
    static volatile boolean active;
    static Bitmap snap, wall;
    static final Matrix WM_ = new Matrix(), CM = new Matrix();
    static final Paint P = new Paint(Paint.FILTER_BITMAP_FLAG), SP = new Paint(Paint.FILTER_BITMAP_FLAG);
    static long tc, liftAt, endAt;
    static int seq;
    static boolean clockOk;
    static float dim = 0.43f, lift0 = 1f;

    static int g(String k, int d) { return Lucent.g(k, d); }
    static boolean on() { return g("aodwp_curtain", 0) == 1; }
    static boolean active() { return active; }

    // ------------------------------------------------------------------ setup (SystemUI start)
    static void init(final Context c) {
        if (ctx != null || c == null) return;
        ctx = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        loadWall();
        try {
            ctx.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context x, Intent i) { loadWall(); }
            }, new IntentFilter(Intent.ACTION_WALLPAPER_CHANGED));
        } catch (Throwable t) { Hook.log("curtain wp reg: " + t); }
        MAIN.post(new Runnable() { public void run() { ensureWindow(); } });
    }

    static void loadWall() {
        new Thread(new Runnable() { public void run() {
            try {
                WallpaperManager w = WallpaperManager.getInstance(ctx);
                if (w.getWallpaperInfo() != null) { wall = null; Hook.log("curtain: live wallpaper -> off"); return; }
                Bitmap b = null;
                try { b = (Bitmap) w.getClass().getMethod("getBitmap").invoke(w); } catch (Throwable ignored) {}
                if (b == null) {
                    android.graphics.drawable.Drawable d = w.getDrawable();
                    if (d instanceof android.graphics.drawable.BitmapDrawable) b = ((android.graphics.drawable.BitmapDrawable) d).getBitmap();
                }
                if (b == null) { wall = null; Hook.log("curtain: no wallpaper bitmap"); return; }
                Rect r = screen();
                // centre-crop to the screen (how ImageWallpaper shows a portrait image with no scrolling)
                float s = Math.max(r.width() / (float) b.getWidth(), r.height() / (float) b.getHeight());
                Bitmap out = Bitmap.createBitmap(r.width(), r.height(), Bitmap.Config.ARGB_8888);
                Canvas cv = new Canvas(out);
                Matrix m = new Matrix();
                m.setScale(s, s);
                m.postTranslate((r.width() - b.getWidth() * s) / 2f, (r.height() - b.getHeight() * s) / 2f);
                cv.drawBitmap(b, m, new Paint(Paint.FILTER_BITMAP_FLAG));
                wall = out;
                Hook.log("curtain: wallpaper ready " + b.getWidth() + "x" + b.getHeight() + " -> " + r.width() + "x" + r.height());
            } catch (Throwable t) { wall = null; Hook.log("curtain wall: " + t); }
        } }).start();
    }

    static Rect screen() {
        try {
            WindowManager w = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            return w.getMaximumWindowMetrics().getBounds();
        } catch (Throwable t) {
            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            return new Rect(0, 0, dm.widthPixels, dm.heightPixels);
        }
    }

    static void ensureWindow() {
        if (added || ctx == null) return;
        try {
            wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            view = new View(ctx) {
                @Override protected void onDraw(Canvas cv) { try { drawFrame(cv); } catch (Throwable t) { Hook.log("curtain draw: " + t); abort("draw error"); } }
            };
            view.setVisibility(View.GONE);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                2036 /* TYPE_SCREENSHOT: above the shade and the bars */,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
            lp.layoutInDisplayCutoutMode = 3; // ALWAYS
            try { lp.setFitInsetsTypes(0); } catch (Throwable ignored) {}
            lp.setTitle("aodwp-curtain");
            lp.windowAnimations = 0;
            wm.addView(view, lp);
            added = true;
            Hook.log("curtain window ready");
        } catch (Throwable t) { Hook.log("curtain window: " + t); }
    }

    // ------------------------------------------------------------------ the scene
    /** Power press stamp (main thread, ~5 ms after the press). */
    static void begin() {
        if (!on() || ctx == null || wall == null || active) return;
        ensureWindow();
        if (!added) return;
        final int my = ++seq;
        dim = 1f - Math.max(10, Math.min(100, g("aodwp_curtain_bright", 57))) / 100f;
        try {
            Class<?> sc = Class.forName("android.window.ScreenCapture");
            Class<?> pc = Class.forName("android.window.ScreenCapture$ScreenCaptureParams");
            Class<?> pb = Class.forName("android.window.ScreenCapture$ScreenCaptureParams$Builder");
            Object b = pb.getConstructor(int.class).newInstance(0);
            Object params = pb.getMethod("build").invoke(b);
            Executor ex = new Executor() { public void execute(Runnable r) { MAIN.post(r); } };
            OutcomeReceiver<Object, Exception> rcv = new OutcomeReceiver<Object, Exception>() {
                @Override public void onResult(Object res) {
                    try {
                        if (my != seq) return;
                        HardwareBuffer hb = (HardwareBuffer) res.getClass().getMethod("getHardwareBuffer").invoke(res);
                        ColorSpace cs = (ColorSpace) res.getClass().getMethod("getColorSpace").invoke(res);
                        Bitmap bm = Bitmap.wrapHardwareBuffer(hb, cs);
                        if (bm == null) { Hook.log("curtain: null snapshot"); return; }
                        show(bm);
                    } catch (Throwable t) { Hook.log("curtain snap: " + t); }
                }
                @Override public void onError(Exception e) { Hook.log("curtain snap error: " + e); }
            };
            sc.getMethod("capture", pc, Executor.class, OutcomeReceiver.class).invoke(null, params, ex, rcv);
        } catch (Throwable t) { Hook.log("curtain capture: " + t); }
    }

    static void show(Bitmap bm) {
        if (active) return;
        snap = bm; active = true; clockOk = true;
        tc = SystemClock.uptimeMillis(); liftAt = 0; endAt = 0; lift0 = 1f;
        try { CosClock.sceneAt = tc; } catch (Throwable ignored) {}
        view.setAlpha(1f);
        view.setVisibility(View.VISIBLE);
        view.invalidate();
        Choreographer.getInstance().postFrameCallback(PUMP);
        MAIN.removeCallbacks(MAXLIFE);
        MAIN.postDelayed(MAXLIFE, Math.max(1500, g("aodwp_curtain_max_ms", 3500)));
        Hook.log("curtain: SHOWN (snapshot " + bm.getWidth() + "x" + bm.getHeight() + ") t=" + tc);
    }

    static final Runnable MAXLIFE = new Runnable() { public void run() { if (active) { Hook.log("curtain: max life"); lift(0); } } };

    /** The real AOD has started: lift the curtain once it has settled underneath. */
    static void onDoze(String st) {
        if (!active || !"DOZE_AOD".equals(st)) return;
        final long d = Math.max(0, g("aodwp_curtain_lift_delay", 600));
        Hook.log("curtain: DOZE_AOD, lifting in " + d + " ms");
        MAIN.postDelayed(new Runnable() { public void run() { lift(Math.max(0, g("aodwp_curtain_out_ms", 220))); } }, d);
    }

    static void lift(long ms) {
        if (!active || liftAt != 0) return;
        liftAt = SystemClock.uptimeMillis(); endAt = liftAt + ms;
        Hook.log("curtain: lift over " + ms + " ms (clock drawn=" + clockOk + ")");
        if (ms <= 0) finish("lift");
    }

    /** Wake / unlock / error: remove it now. */
    static void abort(String why) {
        if (!active) return;
        Hook.log("curtain: abort (" + why + ")");
        finish(why);
    }

    static void finish(final String why) {
        Runnable r = new Runnable() { public void run() {
            active = false; seq++;
            MAIN.removeCallbacks(MAXLIFE);
            try { if (view != null) { view.setVisibility(View.GONE); view.setAlpha(1f); } } catch (Throwable ignored) {}
            Bitmap b = snap; snap = null;
            if (b != null) try { b.recycle(); } catch (Throwable ignored) {}
            Hook.log("curtain: gone (" + why + ")");
        } };
        if (Looper.myLooper() == Looper.getMainLooper()) r.run(); else MAIN.post(r);
    }

    static final Choreographer.FrameCallback PUMP = new Choreographer.FrameCallback() {
        @Override public void doFrame(long ns) {
            if (!active) return;
            try {
                long now = SystemClock.uptimeMillis();
                if (liftAt != 0) {
                    float f = endAt <= liftAt ? 1f : (now - liftAt) / (float) (endAt - liftAt);
                    if (f >= 1f) { finish("lifted"); return; }
                    view.setAlpha(1f - ShadeDim.OUT.getInterpolation(f));
                }
                view.invalidate();
                Choreographer.getInstance().postFrameCallback(this);
            } catch (Throwable t) { Hook.log("curtain pump: " + t); finish("pump error"); }
        }
    };

    static void drawFrame(Canvas cv) {
        if (!active) return;
        Bitmap w = wall, s = snap;
        if (w == null || s == null) return;
        float dur = Math.max(100, g("aodwp_curtain_ms", 700));
        float f = (SystemClock.uptimeMillis() - tc) / dur;
        float a = OSpring.ALPHA.getInterpolation(Math.max(0f, Math.min(1f, f)));
        // 1) wallpaper, dimming to the AOD brightness
        cv.drawBitmap(w, 0f, 0f, P);
        int da = Math.round(255 * dim * a);
        if (da > 0) cv.drawColor(da << 24);
        // 2) the AOD clock (CosClock draws itself; its own fade/scale timeline started at tc)
        if (clockOk && g("aodwp_curtain_clock", 1) == 1) {
            View v = CosClock.lockView != null ? CosClock.lockView.get() : null;
            if (v != null && v.getWidth() > 0 && v.getHeight() > 0) {
                int save = cv.save();
                try {
                    CosClock.screenMatrix(v, CM);
                    cv.concat(CM);
                    v.draw(cv);
                } catch (Throwable t) { clockOk = false; Hook.log("curtain clock: " + t); }
                finally { cv.restoreToCount(save); }
            } else if (clockOk) { clockOk = false; Hook.log("curtain: no clock view to draw"); }
        }
        // 3) the home screen snapshot, fading out
        int ha = Math.round(255 * (1f - a));
        if (ha > 0) { SP.setAlpha(ha); cv.drawBitmap(s, 0f, 0f, SP); }
    }
}
