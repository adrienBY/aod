package com.adrien.aodwallpaper2;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;

/**
 * v89 materials on the home and lock screens (Android side of MatGen).
 * One seamless 512 px overlay tile per material, made once on a background thread and kept as a repeating shader.
 * Surfaces: TILE (ColorOS icon tiles, baked into the cached tile bitmaps: free per frame), FOLD (glass folders),
 * CLOCK (lock clock digits) and FP (the fingerprint character, baked into its icon). All off by default.
 */
final class Mat {
    static final int TILE = 0, FOLD = 1, CLOCK = 2, FP = 3;
    static final String[] KEY = {"aodwp_mat_tile", "aodwp_mat_fold", "aodwp_mat_clock", "aodwp_mat_fp"};
    static final String[] AMT = {"aodwp_mat_tile_amt", "aodwp_mat_fold_amt", "aodwp_mat_clock_amt", "aodwp_mat_fp_amt"};
    static final int[] AMT_DEF = {80, 70, 70, 100};
    static final int T = 512;

    static int id(int where) { int v = Lucent.g(KEY[where], 0); return v < 0 || v >= MatGen.NAMES.length ? 0 : v; }
    static float amt(int where) { return Math.max(0, Math.min(100, Lucent.g(AMT[where], AMT_DEF[where]))) / 100f; }

    static final Bitmap[] BMP = new Bitmap[MatGen.NAMES.length];
    static final BitmapShader[] SH = new BitmapShader[MatGen.NAMES.length];
    static final boolean[] BUSY = new boolean[MatGen.NAMES.length];
    static volatile int readyMask;
    static Handler bg;
    static final Handler MAIN = new Handler(Looper.getMainLooper());

    static void log(String s, Throwable t) { Hook.log("mat: " + s, t); }
    static void log(String s) { try { Hook.log("mat: " + s); } catch (Throwable ignored) {} }

    /** Overlay tile for a material: made synchronously off the main thread, or queued (null for now) on it. */
    static Bitmap bitmap(int id) {
        if (id <= 0 || id >= BMP.length) return null;
        Bitmap b = BMP[id];
        if (b != null) return b;
        if (Looper.myLooper() == Looper.getMainLooper()) { async(id); return null; }
        return make(id);
    }
    static synchronized Bitmap make(int id) {
        if (BMP[id] != null) return BMP[id];
        try {
            long t0 = android.os.SystemClock.uptimeMillis();
            MatGen.Surf s = MatGen.make(id, T, T, 1);
            int[] px = MatGen.overlay(s, 1f, 1f, 5);
            Bitmap b = Bitmap.createBitmap(px, T, T, Bitmap.Config.ARGB_8888);
            b.prepareToDraw();
            SH[id] = new BitmapShader(b, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
            BMP[id] = b;
            readyMask |= 1 << id;
            log(MatGen.NAMES[id] + " ready in " + (android.os.SystemClock.uptimeMillis() - t0) + " ms");
            MAIN.post(new Runnable() { public void run() { redraw(); } });
            return b;
        } catch (Throwable t) { log("make " + id + ": ", t); return null; }
    }
    static void async(final int id) {
        synchronized (BUSY) { if (BUSY[id]) return; BUSY[id] = true; }
        try {
            if (bg == null) { HandlerThread ht = new HandlerThread("aodwp-mat", android.os.Process.THREAD_PRIORITY_BACKGROUND); ht.start(); bg = new Handler(ht.getLooper()); }
            bg.post(new Runnable() { public void run() { make(id); } });
        } catch (Throwable t) { log("async: ", t); }
    }
    /** Starts making the materials the settings ask for, so they are ready before the first draw needs them. */
    static void prewarm(int... where) { for (int w : where) { int i = id(w); if (i > 0 && BMP[i] == null) async(i); } }

    /** For cache keys (icon tiles): changes when a used material, its strength or its readiness changes. */
    static int sig(int where) { int i = id(where); return i == 0 ? 0 : (i * 131 + Math.round(amt(where) * 100)) * 31 + ((readyMask >> i) & 1); }

    // ---------------------------------------------------------------- redraw when a material becomes ready
    static final java.util.ArrayList<WeakReference<View>> ROOTS = new java.util.ArrayList<>();
    static void watch(View v) {
        if (v == null) return;
        View r = v.getRootView();
        synchronized (ROOTS) {
            for (int i = ROOTS.size() - 1; i >= 0; i--) { View x = ROOTS.get(i).get(); if (x == null) ROOTS.remove(i); else if (x == r) return; }
            if (ROOTS.size() < 8) ROOTS.add(new WeakReference<>(r));
        }
    }
    static void redraw() {
        try { HyperIcons.sLast = 0; } catch (Throwable ignored) {}   // re-read the tile signature now (it includes readiness)
        synchronized (ROOTS) { for (WeakReference<View> w : ROOTS) { View v = w.get(); if (v != null) invalidateAll(v, 0); } }
    }
    static void invalidateAll(View v, int depth) {
        v.invalidate();
        if (v instanceof ViewGroup && depth < 40) { ViewGroup g = (ViewGroup) v; for (int i = 0; i < g.getChildCount(); i++) invalidateAll(g.getChildAt(i), depth + 1); }
    }

    // ---------------------------------------------------------------- drawing
    static final Paint P = new Paint(Paint.ANTI_ALIAS_FLAG);   // main thread only
    static final Matrix M = new Matrix();

    /**
     * Fills r (or path, if given) with the material of `where`, anchored at (ox, oy) so the grain moves with the
     * surface; scale > 1 when the surface is drawn bigger than 1:1 (e.g. a 2x tile). Returns false if nothing drawn.
     */
    static boolean fill(Canvas cv, RectF r, Path path, int where, float alpha, float ox, float oy, float scale, View v) {
        int id = id(where);
        if (id == 0 || alpha <= 0.003f) return false;
        if (v != null) watch(v);
        Bitmap b = bitmap(id);
        BitmapShader sh = SH[id];
        if (b == null || sh == null) return false;
        M.setScale(scale, scale);
        M.postTranslate(Math.round(ox), Math.round(oy));
        sh.setLocalMatrix(M);
        P.setShader(sh);
        P.setAlpha(Math.round(255 * Math.min(1f, alpha * amt(where))));
        if (path != null) cv.drawPath(path, P); else cv.drawRect(r, P);
        P.setShader(null);
        return true;
    }

    /** Same, with a private paint and shader (for worker threads baking bitmaps). */
    static boolean bake(Canvas cv, Path clip, RectF r, int where, float ox, float oy, float scale) {
        int id = id(where);
        if (id == 0) return false;
        Bitmap b = bitmap(id);
        if (b == null) return false;
        BitmapShader sh = new BitmapShader(b, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT);
        Matrix m = new Matrix(); m.setScale(scale, scale); m.postTranslate(Math.round(ox), Math.round(oy));
        sh.setLocalMatrix(m);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(sh);
        p.setAlpha(Math.round(255 * amt(where)));
        int s = cv.save();
        if (clip != null) cv.clipPath(clip);
        cv.drawRect(r, p);
        cv.restoreToCount(s);
        return true;
    }
}
