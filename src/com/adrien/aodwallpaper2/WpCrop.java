package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.SystemClock;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;

/**
 * v83: which part of a static wallpaper is actually on screen.
 *
 * WallpaperController.updateWallpaperOffset does not scroll over the whole wallpaper surface: it first takes
 * WallpaperCropper.getCrop(display, bitmap, cropHints) and only scales/parallaxes inside that crop. For a normal image
 * the crop is the whole bitmap, but an image wider than 2x the screen aspect is cut (LTR: from the right) to 2x, and
 * crop hints from the wallpaper picker narrow it further. Everything that maps the wallpaper to the screen (the
 * transition clock, the depth mask, scene light, the icon frost) assumed the whole bitmap -> wrong place and size.
 *
 * The crop comes from WallpaperManager.getBitmapCrops (the same WallpaperCropper.getCrop the WM uses; needs
 * READ_WALLPAPER_INTERNAL, SystemUI has it). Without it we redo getCrop's no-hint path.
 */
final class WpCrop {
    private WpCrop() {}

    private static int kW, kH, kBw, kBh, kWhich;
    private static long kT;
    private static Rect kR;
    private static boolean logged, apiFail;

    static Context ctx() {
        try { return (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null); }
        catch (Throwable t) { return null; }
    }

    /** The shown part of a bw x bh wallpaper bitmap on a W x H display, in bitmap pixels. */
    static synchronized Rect crop(Context c, int which, int bw, int bh, int W, int H) {
        long now = SystemClock.uptimeMillis();
        if (kR != null && kW == W && kH == H && kBw == bw && kBh == bh && kWhich == which && now - kT < 3000) return kR;
        Rect r = null; String src = "api";
        if (c != null && !apiFail) r = api(c, which, bw, bh, W, H);
        if (r == null) { r = fallback(bw, bh, W, H); src = "fallback"; }
        if (!r.equals(kR) || !logged) {
            logged = true;
            Hook.log("wallpaper crop (" + src + ", which " + which + "): bitmap " + bw + "x" + bh + " screen " + W + "x" + H + " -> " + r.toShortString());
        }
        kR = r; kW = W; kH = H; kBw = bw; kBh = bh; kWhich = which; kT = now;
        return r;
    }

    @SuppressWarnings("unchecked")
    private static Rect api(Context c, int which, int bw, int bh, int W, int H) {
        try {
            android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(c);
            Method m = android.app.WallpaperManager.class.getMethod("getBitmapCrops", List.class, int.class, boolean.class);
            List<Point> ds = Collections.singletonList(new Point(W, H));
            List<Rect> l = (List<Rect>) m.invoke(wm, ds, which, false);
            if ((l == null || l.isEmpty() || l.get(0) == null) && which != android.app.WallpaperManager.FLAG_SYSTEM) {
                which = android.app.WallpaperManager.FLAG_SYSTEM;
                l = (List<Rect>) m.invoke(wm, ds, which, false);
            }
            if (l == null || l.isEmpty() || l.get(0) == null || l.get(0).isEmpty()) return null;
            Rect r = new Rect(l.get(0));
            // the crop is relative to the stored (cropped, sampled) wallpaper file; rescale if our bitmap differs
            int fw = bw, fh = bh;
            try {
                Rect d = (Rect) android.app.WallpaperManager.class.getMethod("peekBitmapDimensions", int.class, boolean.class).invoke(wm, which, true);
                if (d != null && d.width() > 0 && d.height() > 0) { fw = d.width(); fh = d.height(); }
            } catch (Throwable t1) {
                try {
                    Rect d = (Rect) android.app.WallpaperManager.class.getMethod("peekBitmapDimensions", int.class).invoke(wm, which);
                    if (d != null && d.width() > 0 && d.height() > 0) { fw = d.width(); fh = d.height(); }
                } catch (Throwable ignored) {}
            }
            if (fw != bw || fh != bh) {
                float kx = bw / (float) fw, ky = bh / (float) fh;
                r.set(Math.round(r.left * kx), Math.round(r.top * ky), Math.round(r.right * kx), Math.round(r.bottom * ky));
            }
            r.intersect(0, 0, bw, bh);
            return r.isEmpty() ? null : r;
        } catch (Throwable t) {
            apiFail = true;
            Hook.log("wallpaper crop api: " + t + " (using the default crop)");
            return null;
        }
    }

    /** WallpaperCropper.getCrop without crop hints: whole bitmap, then getAdjustedCrop(parallax, LTR). */
    static Rect fallback(int bw, int bh, int W, int H) {
        Rect r = new Rect(0, 0, bw, bh);
        float cr = bw / (float) bh, sr = W / (float) H;
        if (cr > sr) {
            float extra = cr / sr - 1f;
            if (extra > 1f) r.right -= (int) Math.ceil((extra - 1f) * sr * bh);
        } else if (cr < sr) {
            int rem = Math.round(bh - bw / sr);
            r.top += rem / 2 + rem % 2;
            r.bottom -= rem / 2;
        }
        return r;
    }

    static int which(Object engine) {
        try {
            Object f = de.robv.android.xposed.XposedHelpers.callMethod(engine, "getWallpaperFlags");
            int w = (Integer) f;
            if ((w & android.app.WallpaperManager.FLAG_SYSTEM) != 0) return android.app.WallpaperManager.FLAG_SYSTEM;
            if (w == android.app.WallpaperManager.FLAG_LOCK) return w;
        } catch (Throwable ignored) {}
        return android.app.WallpaperManager.FLAG_SYSTEM;
    }

    /**
     * Surface -> screen mapping of the ImageWallpaper engine e drawing into surf on a W x H display, at wallpaper
     * offsets xo/yo, before the WM zoom: screen = out[0] * surface - (out[1], out[2]).
     */
    static void map(Object e, Rect surf, int W, int H, float xo, float yo, float[] out) {
        float sw = surf.width(), sh = surf.height();
        int bw = (int) sw, bh = (int) sh;
        try {
            android.graphics.Bitmap b = (android.graphics.Bitmap) de.robv.android.xposed.XposedHelpers.getObjectField(e, "mBitmap");
            if (b != null && !b.isRecycled()) { bw = b.getWidth(); bh = b.getHeight(); }
        } catch (Throwable ignored) {}
        Rect r = crop(ctx(), which(e), bw, bh, W, H);
        float kx = sw / bw, ky = sh / bh;
        float fl = r.left * kx, ft = r.top * ky, fw = r.width() * kx, fh = r.height() * ky;
        float sc = Math.max(W / fw, H / fh);
        out[0] = sc;
        out[1] = (fl + xo * Math.max(0f, fw - W / sc)) * sc;
        out[2] = (ft + yo * Math.max(0f, fh - H / sc)) * sc;
        if (out.length >= 7) { out[3] = fl; out[4] = ft; out[5] = fw; out[6] = fh; }
    }

    /**
     * The visible W:H window of a bw x bh wallpaper bitmap, {left, top, width, height} in bitmap pixels, at the
     * offsets of ImageWallpaper engine e (null: 0.5, 0.5).
     */
    static float[] visible(Context c, int which, int bw, int bh, int W, int H, Object e) {
        float xo = 0.5f, yo = 0.5f;
        if (e != null) {
            try { xo = de.robv.android.xposed.XposedHelpers.getFloatField(e, "mPendingXOffset"); } catch (Throwable ignored) {}
            try { yo = de.robv.android.xposed.XposedHelpers.getFloatField(e, "mPendingYOffset"); } catch (Throwable ignored) {}
        }
        Rect r = crop(c, which, bw, bh, W, H);
        float sc = Math.max(W / (float) r.width(), H / (float) r.height());
        float vw = W / sc, vh = H / sc;
        return new float[] { r.left + xo * Math.max(0f, r.width() - vw), r.top + yo * Math.max(0f, r.height() - vh), vw, vh };
    }
}
