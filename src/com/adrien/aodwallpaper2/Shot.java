package com.adrien.aodwallpaper2;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.view.animation.PathInterpolator;
import android.os.SystemClock;
import android.view.WindowManager;

// SystemUI: instant screenshot of the home screen shown on top, shrinking/fading away while the
// lock screen + Unity globe load behind it (hides the wallpaper's dark desk->lock gap).
class Shot {
    static final String ACTION_SEQ = "fr.adrien.aodwp.LOCK_SEQ";
    static boolean registered;

    static void register(final Application app) {
        if (registered) return; registered = true;
        try {
            app.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) { show(app); }
            }, new IntentFilter(ACTION_SEQ), Context.RECEIVER_EXPORTED);
            Hook.log("shot receiver ok");
        } catch (Throwable t) { Hook.log("shot receiver: ", t); }
    }

    static int g(Context c, String k, int d) { return Sys.g(c, k, d); }

    static android.graphics.Bitmap capture() throws Throwable {
        Class<?> sci = Class.forName("android.window.ScreenCaptureInternal");
        Object b = Class.forName("android.window.ScreenCaptureInternal$CaptureArgs$Builder").getConstructor().newInstance();
        Object args = Wp.call(b, "build");
        Object listener = sci.getMethod("createSyncCaptureListener").invoke(null);
        Object wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
        Wp.call(wm, "captureDisplay", 0, args, listener);
        Object buf = Wp.call(listener, "getBuffer");
        return buf == null ? null : (android.graphics.Bitmap) Wp.call(buf, "asBitmap");
    }

    static void show(final Context c) {
        try {
            long t0 = android.os.SystemClock.uptimeMillis();
            android.graphics.Bitmap bmp = capture();
            if (bmp == null) { Hook.log("shot: no bitmap"); return; }
            final android.view.WindowManager wmgr = c.getSystemService(android.view.WindowManager.class);
            final android.widget.ImageView iv = new android.widget.ImageView(c);
            iv.setImageBitmap(bmp);
            iv.setScaleType(android.widget.ImageView.ScaleType.FIT_XY);
            android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(
                -1, -1, 2036 /* TYPE_SCREENSHOT */,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                    | android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                android.graphics.PixelFormat.TRANSLUCENT);
            lp.layoutInDisplayCutoutMode = 3;
            lp.setFitInsetsTypes(0);
            lp.windowAnimations = 0;
            lp.setTitle("AODWP-shot");
            wmgr.addView(iv, lp);
            final int total = g(c, "aodwp_shot_ms", 750), hold = g(c, "aodwp_shot_hold_ms", 300);
            final float small = g(c, "aodwp_shot_scale", 86) / 100f;
            iv.animate().scaleX(small).scaleY(small).setDuration(total)
                .setInterpolator(new PathInterpolator(0.25f, 0.1f, 0.1f, 1f)).start();
            final android.animation.ValueAnimator a = android.animation.ValueAnimator.ofFloat(1f, 0f);
            a.setStartDelay(hold); a.setDuration(Math.max(100, total - hold));
            a.setInterpolator(new PathInterpolator(0.4f, 0f, 0.6f, 1f));
            a.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
                public void onAnimationUpdate(android.animation.ValueAnimator va) { iv.setAlpha((Float) va.getAnimatedValue()); }
            });
            a.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator an) {
                    try { wmgr.removeViewImmediate(iv); } catch (Throwable ignored) {}
                }
            });
            a.start();
            // Safety: never leave the overlay up.
            iv.postDelayed(new Runnable() { public void run() {
                try { if (iv.isAttachedToWindow()) wmgr.removeViewImmediate(iv); } catch (Throwable ignored) {}
            } }, total + 1500);
            Hook.log("shot shown in " + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
        } catch (Throwable t) { Hook.log("shot: ", t); }
    }
}
