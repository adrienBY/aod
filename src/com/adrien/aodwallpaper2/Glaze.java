package com.adrien.aodwallpaper2;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;

/**
 * v151: the ONE entry point for the Adaptive glaze. Every path that draws the clock (lock-screen view, stage, the
 * wallpaper's lock / unlock morphs and AOD copy, the launcher's home clock) calls draw() with the same arguments:
 * the canvas, the canvas matrix that draws in SCREEN coordinates ("screen canvas"), the clock and its alphas.
 * The wallpaper source and its screen mapping are chosen here, never by the caller:
 *  - SystemUI: Adapt's copy of the lock wallpaper, mapped to the screen by Adapt.map (offsets + WM zoom)
 *  - launcher: WallFrost's panning copy of the home wallpaper at the current page offset
 * so every copy of the clock frosts the same pixels at the same place, and one frost cache serves the process.
 * One lock: the view (main thread) and the wallpaper (its own thread) share the shader + scratch objects.
 */
final class Glaze {
    private Glaze() {}
    private static final Object LOCK = new Object();
    private static final Matrix C = new Matrix(), ZI = new Matrix(), M = new Matrix(), CI = new Matrix(), X = new Matrix(), T = new Matrix();
    private static final RectF R = new RectF();
    private static final Rect F = new Rect();
    private static Boolean launcher; private static long logM, logW;

    static boolean on() { return ClockGlaze.on(); }

    private static boolean inLauncher() {
        Boolean l = launcher;
        if (l == null) {
            try { android.content.Context x = Lucent.ctx(); l = x != null && "com.nothing.launcher".equals(x.getPackageName()); }
            catch (Throwable t) { l = Boolean.FALSE; }
            launcher = l;
        }
        return l;
    }

    /** The wallpaper copy for this process and its frame in screen px (F), or null. */
    private static Bitmap source(android.content.Context ctx) {
        if (inLauncher()) {
            if (!WallFrost.inited && ctx != null) WallFrost.init(ctx);
            // v154: SystemUI's own mapping of the whole wallpaper (the launcher's crop/pan math differed: other region,
            // no WM zoom -> the home clock frosted brighter clouds than the wallpaper copies it hands over from)
            Bitmap full = WallFrost.bmFull;
            int fa = Lucent.g("aodwp_cos_glaze_fa", 0);
            if (full != null && fa > 0 && Math.abs(1000f * full.getWidth() / full.getHeight() - fa) <= 15f) {
                int l = Lucent.g("aodwp_cos_glaze_fl", 0), t = Lucent.g("aodwp_cos_glaze_ft", 0), r = Lucent.g("aodwp_cos_glaze_fr", 0), b = Lucent.g("aodwp_cos_glaze_fb", 0);
                if (r > l && b > t) { F.set(l, t, r, b); return full; }
            }
            Bitmap w = WallFrost.bmPan;
            if (w == null || WallFrost.state != WallFrost.READY) return null;
            float pw = WallFrost.panW, ph = WallFrost.panH;
            if (pw <= 0f || ph <= 0f) return null;
            float l = -WallFrost.xo * Math.max(0f, pw - WallFrost.scrW), t = -WallFrost.yo * Math.max(0f, ph - WallFrost.scrH);
            F.set(Math.round(l), Math.round(t), Math.round(l + pw), Math.round(t + ph));
            return w;
        }
        Adapt.Slot sl = Adapt.lockSlot();
        Bitmap w = sl == null ? null : sl.tex;
        if (w == null || ctx == null || !Adapt.map(sl, ctx, T)) return null;
        R.set(0, 0, w.getWidth(), w.getHeight()); T.mapRect(R);
        F.set(Math.round(R.left), Math.round(R.top), Math.round(R.right), Math.round(R.bottom));
        return w;
    }

    private static float dim() {
        if (inLauncher()) return 1f;
        return (1f - Math.min(1f, WallDim.level)) * (1f - Math.min(1f, Stage.dim()));
    }

    /** Frost the wallpaper source ahead of the first draw (no flat -> glaze pop). */
    static void prepare(android.content.Context ctx) {
        if (!on()) return;
        synchronized (LOCK) { Bitmap w = source(ctx); if (w != null) ClockGlaze.prepare(w, F); }
    }
    static boolean ready(android.content.Context ctx) {
        synchronized (LOCK) { Bitmap w = source(ctx); return w != null && ClockGlaze.ready(w); }
    }

    /**
     * @param screen the canvas matrix under which drawing coordinates are screen px (for a view: inverse of its
     *               view -> screen chain; for the wallpaper canvas: the matrix right after WallClock.toScreen)
     * @return false = not drawn, the caller draws its usual fill
     */
    static boolean draw(Canvas c, Matrix screen, CosClock cc, float am, float ar, android.content.Context ctx) {
        if (!on() || c == null || cc == null || screen == null) return false;
        boolean ok;
        synchronized (LOCK) {
            Bitmap w = source(ctx);
            if (w == null) return false;
            c.getMatrix(C);                                  // clock -> canvas
            if (!screen.invert(ZI)) return false;
            M.set(C); M.postConcat(ZI);                      // clock -> screen
            if (!C.invert(CI)) return false;
            X.set(CI); X.preConcat(screen);                  // C x X = screen: drawing coords become screen px
            int s = c.save();
            try { c.concat(X); ok = ClockGlaze.draw(c, cc, M, w, F, dim(), am, ar, 1f); }
            finally { c.restoreToCount(s); }
        }
        if (ok) cc.glazeOver(c, am, ar);
        try {   // v152: diagnostics, at most every 400 ms per thread kind
            boolean main = android.os.Looper.myLooper() == android.os.Looper.getMainLooper();
            long now = android.os.SystemClock.uptimeMillis();
            if (now - (main ? logM : logW) > 400) {
                if (main) logM = now; else logW = now;
                RectF b = new RectF(cc.bounds); M.mapRect(b);
                Hook.log("glaze " + (main ? "view" : "wall") + ": ok=" + ok + " a=" + am + "/" + ar + " mask=" + cc.mask + " clock " + b.toShortString()
                    + " src " + F.toShortString() + " dim=" + dim() + " hw=" + c.isHardwareAccelerated());
            }
        } catch (Throwable ignored) {}
        return ok;
    }
}
