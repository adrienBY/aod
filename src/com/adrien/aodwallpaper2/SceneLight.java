package com.adrien.aodwallpaper2;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.View;

/**
 * v59 scene lighting for the lock clock (opt-in, aodwp_clock_scene): the wallpaper lights the digits.
 *  - colour match: the digits take the hue of the blurred wallpaper right behind them
 *  - light wrap: a little of that blurred wallpaper bleeds onto the digit edges
 *  - light direction: the bright part of the wallpaper brightens the digits (and their rims) on its side,
 *    and a soft shadow falls on the other side
 * Settings: aodwp_clock_scene_src 0 = WallpaperManager when possible (default), 1 = always capture.
 * Cheap by design: a plain image wallpaper is read once from WallpaperManager (no capture); a live one is captured at
 * screen/16 at most every 2 s (never on AOD once a snapshot exists), on a background thread, never while anything animates, and the
 * worker sleeps when the clock stops drawing. The GPU crossfades (0.4 s) between the last two snapshots.
 */
final class SceneLight {
    // v82: about half the texture reads of v59 (shadow 9 -> 5 taps and skipped under opaque glyph pixels,
    // edge ring 8 -> 4 taps, second wallpaper snapshot only read during its 0.4 s crossfade, no sin() dither).
    static final String LIGHT =
        "uniform shader content; uniform shader bgA; uniform shader bgB; uniform float mixT;\n" +
        "uniform float2 ldir; uniform float lstr; uniform float3 lcol;\n" +
        "uniform float tint; uniform float wrap; uniform float shad; uniform float rad; uniform float soff;\n" +
        "uniform float4 box;\n" +
        "half4 main(float2 p) {\n" +
        "  half4 c = content.eval(p);\n" +
        "  half4 sh = half4(0.0);\n" +
        "  if (shad > 0.001 && c.a < 0.996) {\n" +
        "    float2 sp = p + ldir * soff; float o = soff * 0.7;\n" +
        "    float sa = 2.0 * float(content.eval(sp).a) + float(content.eval(sp + float2(o, 0.0)).a)\n" +
        "      + float(content.eval(sp - float2(o, 0.0)).a) + float(content.eval(sp + float2(0.0, o)).a)\n" +
        "      + float(content.eval(sp - float2(0.0, o)).a);\n" +
        "    sh = half4(0.0, 0.0, 0.0, sa / 6.0 * shad);\n" +
        "  }\n" +
        "  if (c.a < 0.004) return sh;\n" +
        "  float3 col = float3(c.rgb) / float(c.a);\n" +
        "  float3 bg = float3(bgB.eval(p).rgb);\n" +
        "  if (mixT < 0.999) bg = mix(float3(bgA.eval(p).rgb), bg, mixT);\n" +
        "  float mx = max(max(bg.r, bg.g), bg.b);\n" +
        "  float3 hue = mix(float3(1.0), bg / max(mx, 0.001), smoothstep(0.03, 0.22, mx));\n" +
        "  float3 tc = col * hue;\n" +
        "  float L0 = dot(col, float3(0.2126, 0.7152, 0.0722)), L1 = dot(tc, float3(0.2126, 0.7152, 0.0722));\n" +
        "  tc *= min(L0 / max(L1, 0.001), 1.7);\n" +
        "  col = mix(col, clamp(tc, 0.0, 1.0), tint);\n" +
        "  float2 ctr = (box.xy + box.zw) * 0.5; float hb = max(1.0, max(box.z - box.x, box.w - box.y) * 0.5);\n" +
        "  float lin = clamp(dot((p - ctr) / hb, ldir), -1.0, 1.0);\n" +
        "  col *= 1.0 + lstr * 0.24 * lin;\n" +
        "  if (wrap > 0.001 || lstr > 0.001) {\n" +
        "    float aR = float(content.eval(p + float2(rad, 0.0)).a), aL = float(content.eval(p - float2(rad, 0.0)).a);\n" +
        "    float aD = float(content.eval(p + float2(0.0, rad)).a), aU = float(content.eval(p - float2(0.0, rad)).a);\n" +
        "    float edge = clamp((1.0 - (aR + aL + aD + aU) * 0.25) * 2.0, 0.0, 1.0);\n" +
        "    float2 g = float2(aR - aL, aD - aU); float gl = length(g);\n" +
        "    float2 n = gl > 0.001 ? -g / gl : float2(0.0);\n" +
        "    col = mix(col, bg, edge * wrap);\n" +
        "    float nd = dot(n, ldir);\n" +
        "    col += lcol * max(0.0, nd) * edge * lstr * 0.6;\n" +
        "    col *= 1.0 - max(0.0, -nd) * edge * lstr * 0.28;\n" +
        "  }\n" +
        "  float n2 = fract(dot(p, float2(0.06711056, 0.00583715)) * 52.9829189) - 0.5;\n" +
        "  col = clamp(col + n2 / 255.0, 0.0, 1.0);\n" +
        "  half4 o = half4(half3(col) * c.a, c.a);\n" +
        "  return o + sh * (1.0 - c.a);\n" +
        "}\n";

    static int g(String k, int d) { return Lucent.g(k, d); }
    static volatile boolean dead;
    static boolean on() { return !dead && Build.VERSION.SDK_INT >= 33 && g("aodwp_clock_scene", 0) == 1; }

    /** One analysed capture (written by the worker, read on the draw thread). */
    static final class Snap {
        Bitmap bmp; BitmapShader sh, shWp; float kx, ky;
        float lx, ly, lstr, lr, lg, lb;
        long at;
    }
    static volatile Snap cur, prev;
    static volatile float cx = -1f, cy = -1f;     // clock centre on screen (from the last draw)
    static volatile long busyUntil;               // set by the clock while anything animates: no capture then
    static volatile long lastDraw;                // the worker sleeps when the clock has not drawn for a while
    static volatile RuntimeShader shaderRdy;      // compiled on the worker, used on the draw thread
    static volatile RuntimeShader shaderWp;       // v82: own instance for the clock the wallpaper draws while locking
    static java.lang.ref.WeakReference<View> view;
    static Handler h;
    static volatile boolean running;
    static int[] lastSig;
    static final long FADE_MS = 400;              // crossfade between two snapshots (then no more redraws)
    static final long IDLE_STOP_MS = 5000;

    // static wallpaper source (WallpaperManager): analysed once per wallpaper id, no capture at all
    static int wpId = -2; static long wpRecheck; static boolean wpFailLogged;

    // smoothed values on the draw thread
    static float sx, sy, sl, sr = 1f, sg = 1f, sb = 1f; static long sT; static boolean sInit;
    static final Matrix MXA = new Matrix(), MXB = new Matrix();

    static void request(View v) {
        View o = view == null ? null : view.get();
        if (o != v) view = new java.lang.ref.WeakReference<>(v);
        lastDraw = SystemClock.uptimeMillis();
        if (running) return;
        if (h == null) {
            HandlerThread t = new HandlerThread("aodwp-scenelight", android.os.Process.THREAD_PRIORITY_BACKGROUND);
            t.start(); h = new Handler(t.getLooper());
        }
        running = true;
        h.post(TICK);
    }

    /** True while something moves (unlock, wake/AOD transition, drop): capturing then would steal frame time. */
    static boolean busy(long now) {
        return now < busyUntil || now - CosClock.goneAt < 2500 || FpDrop.active
            || HyperUnlock.inActive || HyperUnlock.pendingIn;
    }

    static final Runnable TICK = new Runnable() { public void run() {
        long delay = 1000;
        try {
            View v = view == null ? null : view.get();
            long now = SystemClock.uptimeMillis();
            if (v == null || !on() || !v.isAttachedToWindow() || now - lastDraw > IDLE_STOP_MS) { running = false; return; }
            if (shaderRdy == null) {
                try { shaderRdy = new RuntimeShader(LIGHT); shaderWp = new RuntimeShader(LIGHT); }
                catch (Throwable t) { dead = true; Hook.log("scene light shader: " + t); running = false; return; }
            }
            boolean awake = Clock.interactive(v);
            delay = awake ? Math.max(1000, g("aodwp_clock_scene_ms", 2000)) : 6000;
            if (busy(now)) delay = 400;
            else if (!awake && cur != null && wpId == -2) { /* AOD: keep the last snapshot, no screen capture */ }
            else if (v.isShown()) {
                DisplayMetrics dm = v.getResources().getDisplayMetrics();
                int k = Math.max(4, g("aodwp_clock_scene_scale", 16));
                Bitmap fr = null;
                if (g("aodwp_clock_scene_src", 0) == 0 && (wpId != -2 || now >= wpRecheck)) {      // image wallpaper: cheap, once per id
                    fr = wallpaperFrame(v, dm, k);
                    if (wpId == -2) wpRecheck = now + 30000;
                }
                if (fr == null && wpId == -2) fr = Clock.captureScaled(new Rect(0, 0, dm.widthPixels, dm.heightPixels), 1f / k);
                if (fr != null) {
                    Snap s = analyse(fr, dm);
                    fr.recycle();
                    if (s != null) {
                        prev = cur == null ? s : cur; cur = s;
                        v.postInvalidateOnAnimation();
                    }
                } else if (wpId == -2) delay = Math.max(delay, 2000);
                else delay = 5000;                                              // wallpaper unchanged
            }
        } catch (Throwable t) { Hook.log("scene light: " + t); delay = 3000; }
        try { h.postDelayed(this, delay); } catch (Throwable t) { running = false; }
    }};

    /**
     * Frame from the WallpaperManager bitmap when the wallpaper is a plain image (no capture needed).
     * Returns null when the wallpaper is live / unreadable (wpId stays -2: use the screen capture) or unchanged.
     */
    static Bitmap wallpaperFrame(View v, DisplayMetrics dm, int k) {
        try {
            android.app.WallpaperManager wm = (android.app.WallpaperManager) v.getContext().getSystemService(android.content.Context.WALLPAPER_SERVICE);
            if (wm == null || wm.getWallpaperInfo() != null) { wpId = -2; return null; }
            int flag = android.app.WallpaperManager.FLAG_LOCK;
            int id = wm.getWallpaperId(flag);
            if (id <= 0) { flag = android.app.WallpaperManager.FLAG_SYSTEM; id = wm.getWallpaperId(flag); }
            
            if (id <= 0) { wpId = -2; return null; }
            if (id == wpId) return null;
            int tw = Math.max(1, dm.widthPixels / k), th = Math.max(1, dm.heightPixels / k);
            android.os.ParcelFileDescriptor pfd = wm.getWallpaperFile(flag);
            if (pfd == null) { wpId = -2; return null; }
            Bitmap src;
            try {
                android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                android.graphics.BitmapFactory.decodeFileDescriptor(pfd.getFileDescriptor(), null, o);
                int ss = 1;
                while (o.outWidth / (ss * 2) >= tw * 2 && o.outHeight / (ss * 2) >= th * 2) ss *= 2;
                o = new android.graphics.BitmapFactory.Options();
                o.inSampleSize = ss;
                src = android.graphics.BitmapFactory.decodeFileDescriptor(pfd.getFileDescriptor(), null, o);
            } finally { try { pfd.close(); } catch (Throwable ignored) {} }
            if (src == null) { wpId = -2; return null; }
            // v83: the part the WM shows (its wallpaper crop, at the current offset), not a centre crop of the file
            float[] vr = WpCrop.visible(v.getContext(), flag, src.getWidth(), src.getHeight(), dm.widthPixels, dm.heightPixels, WallDim.ENG != null ? WallDim.ENG.get() : null);
            float sc = Math.max(tw / vr[2], th / vr[3]);
            Bitmap out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
            android.graphics.Canvas c = new android.graphics.Canvas(out);
            Matrix m = new Matrix();
            m.setScale(sc, sc);
            m.postTranslate(-vr[0] * sc, -vr[1] * sc);
            c.drawBitmap(src, m, new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
            src.recycle();
            wpId = id; lastSig = null;
            return out;
        } catch (Throwable t) {
            if (!wpFailLogged) { wpFailLogged = true; Hook.log("scene light wallpaper source: " + t + " (using capture)"); }
            wpId = -2;
            return null;
        }
    }

    static int[] bufPx, bufLum, bufTmp; static final int[] HIST = new int[256];

    /** Blurs the capture and finds where the light comes from. Returns null when nothing changed. */
    static Snap analyse(Bitmap fr, DisplayMetrics dm) {
        int w = fr.getWidth(), hh = fr.getHeight(), n = w * hh;
        if (bufPx == null || bufPx.length != n) { bufPx = new int[n]; bufLum = new int[n]; bufTmp = new int[n]; }
        int[] px = bufPx;
        fr.getPixels(px, 0, w, 0, 0, w, hh);
        // change check on a coarse signature (skip identical frames: no redraw on a still wallpaper)
        int[] sig = new int[48];
        for (int i = 0; i < n; i++) { int c = px[i], cell = ((i / w) * 8 / hh) * 6 + (i % w) * 6 / w;
            sig[cell] += ((c >> 16) & 255) + ((c >> 8) & 255) + (c & 255); }
        if (lastSig != null) {
            long dsum = 0, tot = 0;
            for (int i = 0; i < 48; i++) { dsum += Math.abs(sig[i] - lastSig[i]); tot += sig[i]; }
            if (dsum <= (tot >> 9) + n) return null;
        }
        lastSig = sig;
        // light: luminance-weighted centroid of the brightest ~8% of the wallpaper
        int[] hist = HIST; java.util.Arrays.fill(hist, 0); int[] lum = bufLum; long sum = 0;
        for (int i = 0; i < n; i++) { int c = px[i];
            int l = (54 * ((c >> 16) & 255) + 183 * ((c >> 8) & 255) + 19 * (c & 255)) >> 8;
            lum[i] = l; hist[l]++; sum += l; }
        int thr = 255, acc = 0, top = Math.max(1, n * 8 / 100);
        while (thr > 0 && acc + hist[thr] < top) acc += hist[thr--];
        double wx = 0, wy = 0, ws = 0, cr = 0, cg = 0, cb = 0, bl = 0;
        for (int i = 0; i < n; i++) { int l = lum[i]; if (l < thr) continue;
            double q = l - thr + 1; int c = px[i];
            wx += q * (i % w + 0.5); wy += q * (i / w + 0.5); ws += q;
            cr += q * ((c >> 16) & 255); cg += q * ((c >> 8) & 255); cb += q * (c & 255); bl += q * l; }
        Snap s = new Snap();
        float kx = dm.widthPixels / (float) w, ky = dm.heightPixels / (float) hh;
        s.kx = kx; s.ky = ky;
        float mean = sum / (float) n;
        if (ws > 0) {
            float lx = (float) (wx / ws) * kx, ly = (float) (wy / ws) * ky;
            float ox = cx >= 0 ? cx : dm.widthPixels / 2f, oy = cy >= 0 ? cy : dm.heightPixels * 0.25f;
            float dx = lx - ox, dy = ly - oy, dl = (float) Math.hypot(dx, dy);
            float contrast = Math.max(0f, Math.min(1f, ((float) (bl / ws) - mean) / 90f));
            float far = Math.min(1f, dl / (0.22f * dm.widthPixels));   // a light right behind the clock has no direction
            if (dl > 1f) { s.lx = dx / dl; s.ly = dy / dl; } else { s.lx = 0f; s.ly = -1f; }
            s.lstr = contrast * far;
            float m = (float) Math.max(cr, Math.max(cg, cb)) / (float) ws;
            m = Math.max(m, 1f);
            s.lr = (float) (cr / ws) / m; s.lg = (float) (cg / ws) / m; s.lb = (float) (cb / ws) / m;
        } else { s.lx = 0f; s.ly = -1f; s.lstr = 0f; s.lr = s.lg = s.lb = 1f; }
        // blurred copy (two box passes at capture size ~ a wide soft blur on screen)
        int r = Math.max(1, g("aodwp_clock_scene_blur", 2));
        blur(px, w, hh, r); blur(px, w, hh, r);
        Bitmap b = Bitmap.createBitmap(px, w, hh, Bitmap.Config.ARGB_8888);
        b.prepareToDraw();
        s.bmp = b;
        s.sh = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        s.sh.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
        s.at = SystemClock.uptimeMillis();
        return s;
    }

    static void blur(int[] px, int w, int h, int r) {
        int[] t = bufTmp;
        for (int pass = 0; pass < 2; pass++) {
            int[] src = pass == 0 ? px : t, dst = pass == 0 ? t : px;
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
                int ar = 0, ag = 0, ab = 0, c = 0;
                for (int k = -r; k <= r; k++) {
                    int xx = pass == 0 ? x + k : x, yy = pass == 0 ? y : y + k;
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue;
                    int p = src[yy * w + xx]; ar += (p >> 16) & 255; ag += (p >> 8) & 255; ab += p & 255; c++;
                }
                dst[y * w + x] = 0xFF000000 | ((ar / c) << 16) | ((ag / c) << 8) | (ab / c);
            }
        }
    }

    /**
     * Shader effect for ClockFx's content node, or null when off / no capture yet.
     * @param nl,nt node origin in view coords; pos view origin on screen; box clock bounds in node coords
     */
    static RuntimeShader effect(View v, float nl, float nt, float[] pos, float[] box) {
        if (!on()) return null;
        request(v);
        RuntimeShader r = shaderRdy;
        Snap a = prev, b = cur;
        if (r == null || b == null) return null;
        if (a == null) a = b;
        float dp = v.getResources().getDisplayMetrics().density;
        long now = SystemClock.uptimeMillis();
        float mt = Math.min(1f, (now - b.at) / (float) FADE_MS);
        // smooth the light parameters (no jumps when the bright spot changes)
        float k = sInit ? 1f - (float) Math.exp(-Math.max(0, now - sT) / 250f) : 1f;
        sInit = true; sT = now;
        sx += (b.lx - sx) * k; sy += (b.ly - sy) * k; sl += (b.lstr - sl) * k;
        sr += (b.lr - sr) * k; sg += (b.lg - sg) * k; sb += (b.lb - sb) * k;
        float ll = (float) Math.hypot(sx, sy);
        float lx = ll > 1e-3f ? sx / ll : 0f, ly = ll > 1e-3f ? sy / ll : -1f;
        r.setInputShader("bgA", local(a, nl + pos[0], nt + pos[1], MXA));
        r.setInputShader("bgB", local(b, nl + pos[0], nt + pos[1], MXB));
        r.setFloatUniform("mixT", mt);
        float dir = g("aodwp_clock_scene_dir", 60) / 100f;
        r.setFloatUniform("ldir", lx, ly);
        r.setFloatUniform("lstr", Math.min(1.5f, sl * dir * 1.6f));
        r.setFloatUniform("lcol", sr, sg, sb);
        r.setFloatUniform("tint", g("aodwp_clock_scene_tint", 55) / 100f);
        r.setFloatUniform("wrap", g("aodwp_clock_scene_wrap", 35) / 100f);
        r.setFloatUniform("shad", dir * (0.35f + 0.65f * Math.min(1f, sl * 1.6f)) * 0.55f);
        r.setFloatUniform("rad", Math.max(1.5f, g("aodwp_clock_scene_rad", 25) / 10f * dp));
        r.setFloatUniform("soff", shadowOff(dp));
        r.setFloatUniform("box", box);
        if (mt < 1f || Math.abs(b.lx - sx) + Math.abs(b.ly - sy) + Math.abs(b.lstr - sl) > 0.01f) v.postInvalidateOnAnimation();
        return r;
    }

    static final Matrix MWA = new Matrix(), MWB = new Matrix();
    /**
     * v82: the same lighting for the clock WallClock paints into the wallpaper between the power press and the AOD,
     * so it matches the view clock it hands over to. Wallpaper thread: own shader + bitmap shaders, and it only reads
     * the light the view last settled on (no smoothing state is touched here).
     */
    static RuntimeShader effectWp(float dp, float nl, float nt, float[] pos, float[] box) { return effectWp(dp, nl, nt, pos, box, 1f); }
    /** v103: k scales the whole effect (light, tint, wrap, shadow): the unlock fades it out towards the unlit home clock. */
    static RuntimeShader effectWp(float dp, float nl, float nt, float[] pos, float[] box, float k) {
        if (!on()) return null;
        RuntimeShader r = shaderWp;
        Snap a = prev, b = cur;
        if (r == null || b == null) return null;
        if (a == null) a = b;
        if (a.shWp == null) { a.shWp = new BitmapShader(a.bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); a.shWp.setFilterMode(BitmapShader.FILTER_MODE_LINEAR); }
        if (b.shWp == null) { b.shWp = new BitmapShader(b.bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); b.shWp.setFilterMode(BitmapShader.FILTER_MODE_LINEAR); }
        float mt = Math.min(1f, (SystemClock.uptimeMillis() - b.at) / (float) FADE_MS);
        float x = sInit ? sx : b.lx, y = sInit ? sy : b.ly, l = sInit ? sl : b.lstr;
        float cr = sInit ? sr : b.lr, cg = sInit ? sg : b.lg, cb = sInit ? sb : b.lb;
        float ll = (float) Math.hypot(x, y);
        float lx = ll > 1e-3f ? x / ll : 0f, ly = ll > 1e-3f ? y / ll : -1f;
        MWA.setScale(a.kx, a.ky); MWA.postTranslate(-(nl + pos[0]), -(nt + pos[1])); a.shWp.setLocalMatrix(MWA);
        MWB.setScale(b.kx, b.ky); MWB.postTranslate(-(nl + pos[0]), -(nt + pos[1])); b.shWp.setLocalMatrix(MWB);
        r.setInputShader("bgA", a.shWp);
        r.setInputShader("bgB", b.shWp);
        r.setFloatUniform("mixT", mt);
        float dir = g("aodwp_clock_scene_dir", 60) / 100f;
        r.setFloatUniform("ldir", lx, ly);
        k = Math.max(0f, Math.min(1f, k));
        r.setFloatUniform("lstr", Math.min(1.5f, l * dir * 1.6f) * k);
        r.setFloatUniform("lcol", cr, cg, cb);
        r.setFloatUniform("tint", g("aodwp_clock_scene_tint", 55) / 100f * k);
        r.setFloatUniform("wrap", g("aodwp_clock_scene_wrap", 35) / 100f * k);
        r.setFloatUniform("shad", dir * (0.35f + 0.65f * Math.min(1f, l * 1.6f)) * 0.55f * k);
        r.setFloatUniform("rad", Math.max(1.5f, g("aodwp_clock_scene_rad", 25) / 10f * dp));
        r.setFloatUniform("soff", shadowOff(dp));
        r.setFloatUniform("box", box);
        return r;
    }

    static float shadowOff(float dp) { return Math.max(1f, g("aodwp_clock_scene_shadow", 5) * dp); }

    private static BitmapShader local(Snap s, float ox, float oy, Matrix m) {
        m.setScale(s.kx, s.ky);
        m.postTranslate(-ox, -oy);
        s.sh.setLocalMatrix(m);
        return s.sh;
    }
}
