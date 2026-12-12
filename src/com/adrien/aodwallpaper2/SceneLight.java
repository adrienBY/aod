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
 * A tiny wallpaper capture (screen/16) is taken ~10x/s awake (every 1.5 s on AOD) on a background thread; the GPU
 * crossfades between the last two captures, so live wallpapers change the light smoothly.
 */
final class SceneLight {
    static final String LIGHT =
        "uniform shader content; uniform shader bgA; uniform shader bgB; uniform float mixT;\n" +
        "uniform float2 ldir; uniform float lstr; uniform float3 lcol;\n" +
        "uniform float tint; uniform float wrap; uniform float shad; uniform float rad; uniform float soff;\n" +
        "uniform float4 box;\n" +
        "half4 main(float2 p) {\n" +
        "  half4 c = content.eval(p);\n" +
        // soft shadow, cast away from the light
        "  float2 sp = p + ldir * soff;\n" +
        "  float sa = 2.0 * float(content.eval(sp).a);\n" +
        "  for (int i = 0; i < 8; i++) { float a = float(i) * 0.785398;\n" +
        "    sa += float(content.eval(sp + float2(cos(a), sin(a)) * soff * 0.7).a); }\n" +
        "  half4 sh = half4(0.0, 0.0, 0.0, sa / 10.0 * shad);\n" +
        "  if (c.a < 0.004) return sh;\n" +
        "  float3 col = float3(c.rgb) / float(c.a);\n" +
        "  float3 bg = mix(float3(bgA.eval(p).rgb), float3(bgB.eval(p).rgb), mixT);\n" +
        // colour match: luminance-keeping tint towards the hue behind (dark/grey backgrounds leave it neutral)
        "  float mx = max(max(bg.r, bg.g), bg.b);\n" +
        "  float3 hue = mix(float3(1.0), bg / max(mx, 0.001), smoothstep(0.03, 0.22, mx));\n" +
        "  float3 tc = col * hue;\n" +
        "  float L0 = dot(col, float3(0.2126, 0.7152, 0.0722)), L1 = dot(tc, float3(0.2126, 0.7152, 0.0722));\n" +
        "  tc *= min(L0 / max(L1, 0.001), 1.7);\n" +
        "  col = mix(col, clamp(tc, 0.0, 1.0), tint);\n" +
        // edges and outward normal from a ring of coverage samples
        "  float ring = 0.0; float2 g = float2(0.0);\n" +
        "  for (int i = 0; i < 8; i++) { float a = float(i) * 0.785398; float2 d = float2(cos(a), sin(a));\n" +
        "    float s = float(content.eval(p + d * rad).a); ring += s; g += d * s; }\n" +
        "  float edge = clamp((1.0 - ring / 8.0) * 2.0, 0.0, 1.0);\n" +
        "  float gl = length(g); float2 n = gl > 0.001 ? -g / gl : float2(0.0);\n" +
        // light wrap
        "  col = mix(col, bg, edge * wrap);\n" +
        // light direction: brighter towards the light, lit rims, darker rims on the far side
        "  float2 ctr = (box.xy + box.zw) * 0.5; float hb = max(1.0, max(box.z - box.x, box.w - box.y) * 0.5);\n" +
        "  float lin = clamp(dot((p - ctr) / hb, ldir), -1.0, 1.0);\n" +
        "  col *= 1.0 + lstr * 0.24 * lin;\n" +
        "  float nd = dot(n, ldir);\n" +
        "  col += lcol * max(0.0, nd) * edge * lstr * 0.6;\n" +
        "  col *= 1.0 - max(0.0, -nd) * edge * lstr * 0.28;\n" +
        "  col = clamp(col, 0.0, 1.0);\n" +
        "  float n2 = fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453) - 0.5;\n" +
        "  col = clamp(col + n2 / 255.0, 0.0, 1.0);\n" +
        "  half4 o = half4(half3(col) * c.a, c.a);\n" +
        "  return o + sh * (1.0 - c.a);\n" +
        "}\n";

    static int g(String k, int d) { return Lucent.g(k, d); }
    static volatile boolean dead;
    static boolean on() { return !dead && Build.VERSION.SDK_INT >= 33 && g("aodwp_clock_scene", 0) == 1; }

    /** One analysed capture (written by the worker, read on the draw thread). */
    static final class Snap {
        Bitmap bmp; BitmapShader sh; float kx, ky;
        float lx, ly, lstr, lr, lg, lb;
        long at;
    }
    static volatile Snap cur, prev;
    static volatile float cx = -1f, cy = -1f;     // clock centre on screen (from the last draw)
    static java.lang.ref.WeakReference<View> view;
    static Handler h;
    static volatile boolean running;
    static int[] lastSig;

    // smoothed values on the draw thread
    static float sx, sy, sl, sr = 1f, sg = 1f, sb = 1f; static long sT; static boolean sInit;
    static RuntimeShader shader;
    static final Matrix MX = new Matrix();

    static void request(View v) {
        view = new java.lang.ref.WeakReference<>(v);
        if (running) return;
        if (h == null) { HandlerThread t = new HandlerThread("aodwp-scenelight"); t.start(); h = new Handler(t.getLooper()); }
        running = true;
        h.post(TICK);
    }

    static final Runnable TICK = new Runnable() { public void run() {
        View v = view == null ? null : view.get();
        if (v == null || !on() || !v.isAttachedToWindow()) { running = false; return; }
        boolean awake = Clock.interactive(v);
        long delay = awake ? Math.max(33, g("aodwp_clock_scene_ms", 100)) : 1500;
        try {
            if (v.isShown()) {
                DisplayMetrics dm = v.getResources().getDisplayMetrics();
                int k = Math.max(4, g("aodwp_clock_scene_scale", 16));
                Bitmap fr = Clock.captureScaled(new Rect(0, 0, dm.widthPixels, dm.heightPixels), 1f / k);
                if (fr != null) {
                    Snap s = analyse(fr, dm);
                    fr.recycle();
                    if (s != null) {
                        prev = cur == null ? s : cur; cur = s;
                        v.postInvalidateOnAnimation();
                    }
                } else delay = Math.max(delay, 1000);
            }
        } catch (Throwable t) { Hook.log("scene light: " + t); delay = 2000; }
        h.postDelayed(this, delay);
    }};

    /** Blurs the capture and finds where the light comes from. Returns null when nothing changed. */
    static Snap analyse(Bitmap fr, DisplayMetrics dm) {
        int w = fr.getWidth(), hh = fr.getHeight(), n = w * hh;
        int[] px = new int[n];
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
        int[] hist = new int[256]; int[] lum = new int[n]; long sum = 0;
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
        int[] t = new int[px.length];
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
        Snap a = prev, b = cur;
        if (b == null) return null;
        if (a == null) a = b;
        float dp = v.getResources().getDisplayMetrics().density;
        long now = SystemClock.uptimeMillis();
        float iv = Math.max(33, g("aodwp_clock_scene_ms", 100));
        float mt = Math.min(1f, (now - b.at) / (iv * 1.2f));
        // smooth the light parameters (no jumps when the bright spot changes)
        float k = sInit ? 1f - (float) Math.exp(-Math.max(0, now - sT) / 250f) : 1f;
        sInit = true; sT = now;
        sx += (b.lx - sx) * k; sy += (b.ly - sy) * k; sl += (b.lstr - sl) * k;
        sr += (b.lr - sr) * k; sg += (b.lg - sg) * k; sb += (b.lb - sb) * k;
        float ll = (float) Math.hypot(sx, sy);
        float lx = ll > 1e-3f ? sx / ll : 0f, ly = ll > 1e-3f ? sy / ll : -1f;
        if (shader == null) {
            try { shader = new RuntimeShader(LIGHT); }
            catch (Throwable t) { dead = true; Hook.log("scene light shader: " + t); return null; }
        }
        RuntimeShader r = shader;
        r.setInputShader("bgA", local(a, nl + pos[0], nt + pos[1], new Matrix()));
        r.setInputShader("bgB", local(b, nl + pos[0], nt + pos[1], new Matrix()));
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

    static float shadowOff(float dp) { return Math.max(1f, g("aodwp_clock_scene_shadow", 5) * dp); }

    private static BitmapShader local(Snap s, float ox, float oy, Matrix m) {
        m.setScale(s.kx, s.ky);
        m.postTranslate(-ox, -oy);
        s.sh.setLocalMatrix(m);
        return s.sh;
    }
}
