package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.lang.ref.WeakReference;

/**
 * v140: "Adaptive" clock (aodwp_cos_clock_style 2) - the Solid clock, its digits coloured from the wallpaper right
 * behind them, like ColorOS (WallpaperColorInfo: isWallpaperDark + light / dark variants of the wallpaper colour).
 * Light wallpaper -> deep tint of its hue, dark wallpaper -> pale tint. Three targets, all computed in SystemUI:
 *  - lock clock: the lock wallpaper under the resting lock clock
 *  - AOD clock: the same strip, at the AOD's wallpaper brightness (aodwp_walldim_bright)
 *  - home clock: the home wallpaper under the home clock; published to Settings.Global aodwp_cos_adapt_home_t / _b
 *    for the launcher's HomeClock (and used by the wallpaper's unlock morph, so the colour flows lock -> home).
 * Source: small copies (<= 192 px) of the bitmaps ImageWallpaper draws (WallDim hook), mapped texel -> screen exactly
 * like LockWidgets.extMap. 20x8 samples, relative luminance, hysteresis around the white/black contrast crossover.
 *
 * Keys: aodwp_cos_adapt_on / _off (switch thresholds, luminance x1000, 620 / 520; the first decision after a new
 *       wallpaper uses their midpoint, no hysteresis), aodwp_cos_adapt_sat (sample saturation gain x100, 100).
 * v143: colours fitted offline against 5 ColorOS 17 glaze screenshots (Lab dE, /home/claude/agents/adaptmatch). Glaze
 *       digits keep the wallpaper hue and are mid-to-light vivid tints, not near-white: on dark / saturated
 *       wallpapers they stay fairly saturated; dark digits (only on light wallpapers, Y > ~0.6) are a mid-dark tint.
 *  light digits (x100): value = _lv0 73 + _lv1 32 x mean wallpaper value, clamped to [_lvmin 76, _light 100];
 *       saturation = mean sat x _lsat 85, clamped to [_lsat_min 6, _lsat_max 63];
 *       bottom = saturation x _lbot_sat 65, value x _lbot_v 115 (lighter towards the bottom), opaque.
 *  dark digits (x100): value _dark 60 (<= 66); saturation = mean sat x _dsat 450, clamped to [_dsat_min 20, _dsat_max 55];
 *       bottom = saturation x _dbot_sat 80, value x _dbot_v 84, opaque.
 *  grey wallpapers (mean chroma < 0.06): saturation 0.02 (light) / 0.04 (dark).
 * v144 glaze (ClockGlaze, lock clock drawn by the stage, aodwp_stage 1; fitted in /home/claude/agents/glaze):
 *  aodwp_cos_adapt_glaze 1 (on/off); _glaze_t 71 (wallpaper detail gain x100, light digits), _glaze_t_dark 0;
 *  _glaze_frost 31 (frost sigma, dp x10), _glaze_base 694 (base-level sigma, dp x10); _glaze_bend 0 (edge bend, dp x10);
 *  _glaze_rim 7 (inner edge glow x100), _glaze_rim_dark 0, _glaze_rim_w 15 (dp x10), _glaze_rim_amb 95 / _glaze_rim_dir 71
 *  (glow = amb + dir x outward normal x: lit right, faint left); _glaze_scr 0 (0 additive .. 100 screen-like gain);
 *  _glaze_soft 40 (height-map blur, dp x10); _glaze_in 450 (ms, flat -> glaze ramp after the stage takes the clock).
 *  The AOD, the unlock morph and the home clock keep the flat fill.
 */
final class Adapt {
    static boolean on() { return Lucent.g("aodwp_cos_clock_style", 0) == 2; }

    // ============================================================ wallpaper copies (SystemUI wallpaper thread)
    static final class Slot {
        volatile Bitmap tex; volatile WeakReference<Object> eng; volatile Rect f; volatile int bw, bh;
        WeakReference<Bitmap> src; int gen; volatile boolean busy;
        Object eng() { WeakReference<Object> r = eng; return r == null ? null : r.get(); }
    }
    static final Slot LOCK = new Slot(), HOME = new Slot();
    static volatile boolean fresh = true;            // v143: new wallpaper texture -> decide without hysteresis
    static WeakReference<Object> wE1, wE2; static int wV1, wV2;

    static void wall(Bitmap b, Rect f, Object e) {
        if (b == null || f == null || e == null || !on()) return;
        int w;
        if (wE1 != null && wE1.get() == e) w = wV1;
        else if (wE2 != null && wE2.get() == e) w = wV2;
        else { w = WpCrop.which(e); wE2 = wE1; wV2 = wV1; wE1 = new WeakReference<>(e); wV1 = w; }
        final Slot s = w == android.app.WallpaperManager.FLAG_LOCK ? LOCK : HOME;
        if (s.eng() != e) s.eng = new WeakReference<>(e);
        Rect of = s.f; if (of == null || !of.equals(f)) s.f = new Rect(f);
        Bitmap ls = s.src != null ? s.src.get() : null;
        if ((ls == b && s.gen == b.getGenerationId() && s.tex != null) || s.busy) return;
        s.busy = true; s.src = new WeakReference<>(b); s.gen = b.getGenerationId();
        final Bitmap fb = b;
        Thread th = new Thread(new Runnable() { @Override public void run() {
            Bitmap tmp = null;
            try {
                int bw = fb.getWidth(), bh = fb.getHeight();
                float k = Math.max(1f, Math.max(bw, bh) / 384f);
                Bitmap src = fb;
                if (fb.getConfig() == Bitmap.Config.HARDWARE) { tmp = fb.copy(Bitmap.Config.ARGB_8888, false); src = tmp; }
                Bitmap t = Bitmap.createScaledBitmap(src, Math.max(1, Math.round(bw / k)), Math.max(1, Math.round(bh / k)), true);
                s.bw = bw; s.bh = bh; s.tex = t; fresh = true;
                at = 0;                                                  // recompute on the next clock frame
                try { ClockGlaze.warm(); } catch (Throwable ignored) {}   // v149: compile off the draw paths
                Hook.log("adapt: " + (s == LOCK ? "lock" : "home") + " texture " + t.getWidth() + "x" + t.getHeight());
            } catch (Throwable x) { Hook.log("adapt texture: " + x); }
            finally { if (tmp != null) try { tmp.recycle(); } catch (Throwable ignored) {} s.busy = false; }
        } }, "aodwp-adapt");
        th.setPriority(Thread.MIN_PRIORITY + 1);
        th.start();
    }

    /** v146: the lock wallpaper copy (the view-drawn clock's glaze source). */
    static Slot lockSlot() { return LOCK.tex != null && LOCK.eng() != null ? LOCK : HOME.tex != null ? HOME : null; }
    static final float[] MAP = new float[3];
    /** texel -> screen for slot s (LockWidgets.extMap). */
    static boolean map(Slot s, Context c, Matrix out) {
        Bitmap t = s.tex; Rect f = s.f; Object e = s.eng();
        int bw = s.bw, bh = s.bh;
        if (t == null || f == null || e == null || bw <= 0 || bh <= 0 || f.width() <= 0) return false;
        android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int W = Math.min(dm.widthPixels, dm.heightPixels), H = Math.max(dm.widthPixels, dm.heightPixels);
        float xo = LockWidgets.fget(e, "mPendingXOffset", 0.5f, 0), yo = LockWidgets.fget(e, "mPendingYOffset", 0.5f, 1);
        float zoom = LockWidgets.fget(e, "mZoom", 0f, 2);
        synchronized (MAP) {
            WpCrop.map(e, f, W, H, xo, yo, MAP);
            float ws = 1f + (WallClock.maxScale() - 1f) * (1f - Math.max(0f, Math.min(1f, zoom)));
            out.setScale(bw / (float) t.getWidth(), bh / (float) t.getHeight());
            out.postScale(f.width() / (float) bw, f.height() / (float) bh);
            out.postTranslate(f.left, f.top);
            out.postScale(MAP[0], MAP[0]);
            out.postTranslate(-MAP[1], -MAP[2]);
            if (ws > 0.5f && ws != 1f) out.postScale(ws, ws, W / 2f, H / 2f);
        }
        return true;
    }

    // ============================================================ colours
    static final RectF rect = new RectF();          // resting lock clock on screen; empty = default strip
    static void track(RectF b, float px, float py) {
        if (b == null || b.isEmpty()) return;
        synchronized (rect) { rect.set(b.left + px, b.top + py, b.right + px, b.bottom + py); }
    }

    /** {lockTop, lockBot, aodTop, aodBot, homeTop, homeBot} or null. Recomputed at most every 300 ms. */
    static volatile int[] cols;
    static volatile long at;
    static boolean dLock, dAod, dHome;
    static int pubT, pubB; static String lastLog = "";
    static int[] cols() {
        long now = SystemClock.uptimeMillis();
        if (now - at < 300) return cols;
        at = now;
        try { compute(); } catch (Throwable t) { Hook.log("adapt: " + t); }
        return cols;
    }

    private static final float[] S1 = new float[5], S2 = new float[5];
    private static void compute() {
        Context c = Lucent.ctx();
        if (c == null) return;
        Slot ls = LOCK.tex != null && LOCK.eng() != null ? LOCK : HOME;
        Slot hs = HOME.tex != null && HOME.eng() != null ? HOME : ls;
        RectF r = new RectF();
        synchronized (rect) { r.set(rect); }
        android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
        if (r.isEmpty()) r.set(dm.widthPixels * 0.12f, 128 * dm.density, dm.widthPixels * 0.88f, 128 * dm.density + dm.widthPixels * 0.42f);
        // the home clock: same top, ~55 % of the lock clock's height, a bit narrower
        float hw = r.width() * 0.45f, cx = r.centerX();
        RectF hr = new RectF(cx - hw, r.top, cx + hw, r.top + r.height() * 0.55f);
        if (!sample(ls, c, r, S1)) return;
        boolean hok = sample(hs, c, hr, S2);
        if (!hok) System.arraycopy(S1, 0, S2, 0, 5);
        float on = Lucent.g("aodwp_cos_adapt_on", 620) / 1000f, off = Lucent.g("aodwp_cos_adapt_off", 520) / 1000f;
        float br = WallDim.on() ? Math.max(0.05f, Math.min(1f, Lucent.g("aodwp_walldim_bright", 57) / 100f)) : 1f;
        float lAod = S1[0] * (float) Math.pow(br, 2.2);
        if (fresh) {                                     // v143: a stale state must not carry over to another wallpaper
            fresh = false; float mid = (on + off) * 0.5f;
            dLock = S1[0] > mid; dAod = lAod > mid; dHome = S2[0] > mid;
        } else {
            dLock = dLock ? S1[0] > off : S1[0] > on;
            dAod = dAod ? lAod > off : lAod > on;
            dHome = dHome ? S2[0] > off : S2[0] > on;
        }
        int[] a = col(dLock, S1), b = col(dAod, S1), h = col(dHome, S2);
        // v153: the home clock keeps the lock clock's tint (ColorOS: one clock). Its own measurement sat on the
        // wallpaper's bright top, flipped light/dark and made the home glaze far brighter than the lock / AOD ones.
        if (Lucent.g("aodwp_cos_adapt_home_own", 0) != 1) h = a;
        cols = new int[]{a[0], a[1], b[0], b[1], h[0], h[1]};
        if (h[0] != pubT || h[1] != pubB) {
            pubT = h[0]; pubB = h[1];
            final Context fc = c; final int t0 = h[0], b0 = h[1];
            new Thread(new Runnable() { public void run() {
                try {
                    android.provider.Settings.Global.putInt(fc.getContentResolver(), "aodwp_cos_adapt_home_b", b0);
                    android.provider.Settings.Global.putInt(fc.getContentResolver(), "aodwp_cos_adapt_home_t", t0);
                } catch (Throwable x) { Hook.log("adapt publish: " + x); }
            } }, "aodwp-adapt-pub").start();
        }
        try { publishFrame(c, hs); } catch (Throwable ignored) {}
        String lg = (dLock ? "D" : "L") + (dAod ? "D" : "L") + (dHome ? "D" : "L");
        if (!lg.equals(lastLog)) {
            lastLog = lg;
            Hook.log("adapt: lock L=" + f3(S1[0]) + " aod L=" + f3(lAod) + " home L=" + f3(S2[0]) + (hs == ls ? " (same wallpaper)" : "")
                + " hue " + Math.round(S1[1]) + "/" + Math.round(S2[1]) + " -> lock " + (dLock ? "dark" : "light") + " #" + Integer.toHexString(a[0])
                + ", aod " + (dAod ? "dark" : "light") + ", home " + (dHome ? "dark" : "light") + " #" + Integer.toHexString(h[0]) + " rect " + r.toShortString());
        }
    }
    /** v154: where SystemUI puts the home wallpaper on screen (whole bitmap -> screen rect, offsets + WM zoom), so the
     *  launcher's home-clock glaze samples exactly the same pixels as the wallpaper's own copies. */
    static int pubL = Integer.MIN_VALUE, pubTp, pubR, pubBt, pubA;
    private static void publishFrame(Context c, Slot s) {
        Bitmap t = s.tex;
        if (t == null || !map(s, c, PM)) return;
        RectF r = new RectF(0, 0, t.getWidth(), t.getHeight()); PM.mapRect(r);
        final int l = Math.round(r.left), tp = Math.round(r.top), rr = Math.round(r.right), b = Math.round(r.bottom);
        final int asp = Math.round(1000f * s.bw / Math.max(1, s.bh));
        if (Math.abs(l - pubL) <= 2 && Math.abs(tp - pubTp) <= 2 && Math.abs(rr - pubR) <= 2 && Math.abs(b - pubBt) <= 2 && asp == pubA) return;
        pubL = l; pubTp = tp; pubR = rr; pubBt = b; pubA = asp;
        final Context fc = c;
        new Thread(new Runnable() { public void run() {
            try {
                android.content.ContentResolver cr = fc.getContentResolver();
                android.provider.Settings.Global.putInt(cr, "aodwp_cos_glaze_fl", l); android.provider.Settings.Global.putInt(cr, "aodwp_cos_glaze_ft", tp);
                android.provider.Settings.Global.putInt(cr, "aodwp_cos_glaze_fr", rr); android.provider.Settings.Global.putInt(cr, "aodwp_cos_glaze_fb", b);
                android.provider.Settings.Global.putInt(cr, "aodwp_cos_glaze_fa", asp);
                Hook.log("adapt: published glaze frame [" + l + "," + tp + "][" + rr + "," + b + "] aspect " + asp);
            } catch (Throwable x) { Hook.log("adapt frame publish: " + x); }
        } }, "aodwp-glaze-pub").start();
    }
    static final Matrix PM = new Matrix();
    static String f3(float v) { return String.format(java.util.Locale.US, "%.3f", v); }

    /** out = {mean relative luminance, chroma-weighted hue, mean chroma, mean saturation, mean HSV value}. */
    private static boolean sample(Slot s, Context c, RectF r, float[] out) {
        Bitmap t = s.tex;
        if (t == null || t.isRecycled()) return false;
        Matrix m = new Matrix(), inv = new Matrix();
        if (!map(s, c, m) || !m.invert(inv)) return false;
        int tw = t.getWidth(), th = t.getHeight();
        double sumL = 0, hx = 0, hy = 0, cw = 0, sw = 0, vw = 0; int n = 0;
        float[] hsv = new float[3], p = new float[2];
        final int GX = 20, GY = 8;
        for (int j = 0; j < GY; j++) for (int i = 0; i < GX; i++) {
            p[0] = r.left + (i + 0.5f) * r.width() / GX; p[1] = r.top + (j + 0.5f) * r.height() / GY;
            inv.mapPoints(p);
            int x = (int) Math.floor(p[0]), y = (int) Math.floor(p[1]);
            if (x < 0 || y < 0 || x >= tw || y >= th) continue;
            int px = t.getPixel(x, y);
            sumL += lum(px);
            Color.colorToHSV(px, hsv);
            double w = hsv[1] * hsv[2], a = Math.toRadians(hsv[0]);
            hx += Math.cos(a) * w; hy += Math.sin(a) * w; cw += w; sw += hsv[1]; vw += hsv[2];
            n++;
        }
        if (n < 8) return false;
        float hue = (float) Math.toDegrees(Math.atan2(hy, hx)); if (hue < 0) hue += 360f;
        out[0] = (float) (sumL / n); out[1] = hue; out[2] = (float) (cw / n);
        out[3] = (float) (sw / n) * Lucent.g("aodwp_cos_adapt_sat", 100) / 100f;
        out[4] = (float) (vw / n);
        return true;
    }

    private static float k(String key, int def) { return Lucent.g(key, def) / 100f; }
    private static float cl(float v, float lo, float hi) { return Math.max(lo, Math.min(hi, v)); }
    /** v143 glaze colours (see the header): {top, bottom}, both opaque - CosClock.glazeA() makes them a bit see-through. */
    private static int[] col(boolean dark, float[] s) {
        float hue = s[1], sat = s[3];
        boolean grey = s[2] < 0.06f;
        if (dark) {
            float v = cl(k("aodwp_cos_adapt_dark", 60), 0.05f, 0.66f);
            float sv = grey ? 0.04f : cl(sat * k("aodwp_cos_adapt_dsat", 450), k("aodwp_cos_adapt_dsat_min", 20), k("aodwp_cos_adapt_dsat_max", 55));
            int bot = Color.HSVToColor(new float[]{hue, cl(sv * k("aodwp_cos_adapt_dbot_sat", 80), 0f, 1f), cl(v * k("aodwp_cos_adapt_dbot_v", 84), 0f, 0.66f)});
            return new int[]{Color.HSVToColor(new float[]{hue, sv, v}), bot};
        }
        float vmax = cl(k("aodwp_cos_adapt_light", 100), 0.76f, 1f);
        float v = cl(k("aodwp_cos_adapt_lv0", 73) + k("aodwp_cos_adapt_lv1", 32) * s[4], cl(k("aodwp_cos_adapt_lvmin", 76), 0.72f, 1f), vmax);
        float sv = grey ? 0.02f : cl(sat * k("aodwp_cos_adapt_lsat", 85), k("aodwp_cos_adapt_lsat_min", 6), k("aodwp_cos_adapt_lsat_max", 63));
        int bot = Color.HSVToColor(new float[]{hue, cl(sv * k("aodwp_cos_adapt_lbot_sat", 65), 0f, 1f), cl(v * k("aodwp_cos_adapt_lbot_v", 115), 0.72f, 1f)});
        return new int[]{Color.HSVToColor(new float[]{hue, sv, v}), bot};
    }

    static double lum(int c) {
        return 0.2126 * lin((c >> 16) & 255) + 0.7152 * lin((c >> 8) & 255) + 0.0722 * lin(c & 255);
    }
    static double lin(int v) { double s = v / 255.0; return s <= 0.04045 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4); }

    static int mix(int a, int b, float k) {
        if (k <= 0f) return a; if (k >= 1f) return b;
        int al = Math.round((a >>> 24) + ((b >>> 24) - (a >>> 24)) * k);
        int r = Math.round(((a >> 16) & 255) + (((b >> 16) & 255) - ((a >> 16) & 255)) * k);
        int g = Math.round(((a >> 8) & 255) + (((b >> 8) & 255) - ((a >> 8) & 255)) * k);
        int bl = Math.round((a & 255) + ((b & 255) - (a & 255)) * k);
        return (al << 24) | (r << 16) | (g << 8) | bl;
    }

    // ============================================================ v141: the glaze sweep, once per wake
    static volatile long sweepAt; static float lastD = 1f;
    static void wakeEdge(float d) {
        if (on() && lastD > 0.6f && d < 0.4f && Lucent.g("aodwp_cos_adapt_sweep", 60) > 0)
            sweepAt = SystemClock.uptimeMillis() + Lucent.g("aodwp_cos_adapt_sweep_delay", 180);
        lastD = d;
    }
    /** 0..1 while the glint crosses the digits, else -1. */
    static float sweepT() {
        long s0 = sweepAt; if (s0 == 0) return -1f;
        float t = (SystemClock.uptimeMillis() - s0) / (float) Math.max(200, Lucent.g("aodwp_cos_adapt_sweep_ms", 1100));
        if (t >= 1f) { sweepAt = 0; return -1f; }
        return t < 0f ? 0f : t;
    }
}
