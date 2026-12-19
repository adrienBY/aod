package com.adrien.aodwallpaper2;

import java.util.Random;

/**
 * v89 material engine, pure Java (no Android classes, so it is also rendered and checked on a desktop JVM).
 *
 * A material is a height field (in pixels) plus an albedo factor, lit once by a soft light from the top left
 * (the same side the ColorOS tiles and the clock are lit from). The result is a shade factor k per pixel
 * (1 = unchanged). It is used three ways:
 *   overlay():  k encoded as one SRC_OVER layer (black with alpha 1-k where darker, white with alpha k-1 where
 *               lighter), so a single draw call puts the material on ANY colour: tiles, folders, clock digits.
 *   colour():   k applied to a colour: a solid material wallpaper.
 *   object():   an alpha mask (the fingerprint character) turned into a bevelled object made of the material.
 * Fields made with wrap = true tile seamlessly (everything is periodic over the field size).
 * Everything is 1:1 with screen pixels: grain is sized for a ~460 ppi screen.
 */
final class MatGen {
    static final int NONE = 0, PAPER = 1, LINEN = 2, CANVAS = 3, FELT = 4, LEATHER = 5, STONE = 6, ALU = 7, FROST = 8;
    static final String[] NAMES = {"None", "Paper", "Linen", "Canvas", "Felt", "Leather", "Stone", "Aluminium", "Frosted Glass"};
    static final String[] BLURB = {"", "Cold-press cotton paper", "Natural plain weave", "Primed artist canvas", "Pressed wool felt",
            "Pebble-grain leather", "Fine sandstone", "Bead-blasted metal", "Sandblasted glass"};
    /** Natural colourways: {light, dark} per material. */
    static final int[][] TONES = {
            {0xFF808080, 0xFF808080},
            {0xFFF2EDE2, 0xFF27272A},   // paper: warm white / black stock
            {0xFFD6CAB4, 0xFF37383B},   // linen: natural flax / charcoal
            {0xFFE4DCCA, 0xFF2A3142},   // canvas: raw / navy
            {0xFFB4B3B0, 0xFF2F4A3C},   // felt: dove grey / forest
            {0xFF97623E, 0xFF1D1C1C},   // leather: tan / black
            {0xFFC9B8A0, 0xFF33373C},   // stone: sandstone / slate
            {0xFFC5C8CD, 0xFF4A4C50},   // aluminium: silver / space grey
            {0xFFDCE2E8, 0xFF2A2E33},   // frosted glass: clear / smoke
    };
    static final String[][] TONE_NAMES = {{"", ""}, {"Warm White", "Black"}, {"Natural", "Charcoal"}, {"Raw", "Navy"},
            {"Dove Grey", "Forest"}, {"Tan", "Black"}, {"Sandstone", "Slate"}, {"Silver", "Space Grey"}, {"Clear", "Smoke"}};

    /** A lit material: per-pixel shade factor k (1 = no change). */
    static final class Surf {
        final int w, h; final float[] k;
        Surf(int w, int h) { this.w = w; this.h = h; k = new float[w * h]; }
    }

    // ================================================================ noise toolkit (all periodic over w x h)
    static float[] noise(int w, int h, float sx, float sy, Random r) {
        int gx = Math.max(3, Math.round(w / sx)), gy = Math.max(3, Math.round(h / sy));
        float[] g = new float[gx * gy];
        for (int i = 0; i < g.length; i++) g[i] = (float) r.nextGaussian();
        // Catmull-Rom, separable: rows of the lattice to w samples, then columns to h samples
        int[] xi = new int[w * 4]; float[] xw = new float[w * 4];
        weights(w, gx, xi, xw);
        int[] yi = new int[h * 4]; float[] yw = new float[h * 4];
        weights(h, gy, yi, yw);
        float[] tmp = new float[gy * w];
        for (int j = 0; j < gy; j++) {
            int o = j * gx, t = j * w;
            for (int x = 0; x < w; x++) {
                int q = x * 4;
                tmp[t + x] = g[o + xi[q]] * xw[q] + g[o + xi[q + 1]] * xw[q + 1] + g[o + xi[q + 2]] * xw[q + 2] + g[o + xi[q + 3]] * xw[q + 3];
            }
        }
        float[] out = new float[w * h];
        for (int y = 0; y < h; y++) {
            int q = y * 4, a0 = yi[q] * w, a1 = yi[q + 1] * w, a2 = yi[q + 2] * w, a3 = yi[q + 3] * w, o = y * w;
            float w0 = yw[q], w1 = yw[q + 1], w2 = yw[q + 2], w3 = yw[q + 3];
            for (int x = 0; x < w; x++) out[o + x] = tmp[a0 + x] * w0 + tmp[a1 + x] * w1 + tmp[a2 + x] * w2 + tmp[a3 + x] * w3;
        }
        return normalize(out);
    }
    static void weights(int n, int g, int[] idx, float[] wt) {
        for (int x = 0; x < n; x++) {
            float f = (x + 0.5f) * g / n - 0.5f;
            int i = (int) Math.floor(f); float t = f - i;
            float t2 = t * t, t3 = t2 * t;
            float a = -0.5f * t3 + t2 - 0.5f * t, b = 1.5f * t3 - 2.5f * t2 + 1f, c = -1.5f * t3 + 2f * t2 + 0.5f * t, d = 0.5f * t3 - 0.5f * t2;
            int q = x * 4;
            idx[q] = mod(i - 1, g); idx[q + 1] = mod(i, g); idx[q + 2] = mod(i + 1, g); idx[q + 3] = mod(i + 2, g);
            wt[q] = a; wt[q + 1] = b; wt[q + 2] = c; wt[q + 3] = d;
        }
    }
    static int mod(int a, int m) { int r = a % m; return r < 0 ? r + m : r; }
    static float[] normalize(float[] a) {
        double s = 0, s2 = 0;
        for (float v : a) { s += v; s2 += v * v; }
        float m = (float) (s / a.length), sd = (float) Math.sqrt(Math.max(1e-12, s2 / a.length - m * m));
        for (int i = 0; i < a.length; i++) a[i] = (a[i] - m) / sd;
        return a;
    }
    static float[] white(int n, Random r) { float[] a = new float[n]; for (int i = 0; i < n; i++) a[i] = (float) r.nextGaussian(); return a; }
    static void add(float[] dst, float[] src, float k) { for (int i = 0; i < dst.length; i++) dst[i] += src[i] * k; }

    /** Separable box blur with wrap, run 3 times ~ gaussian (sigma ~ r * 1.0). rx/ry in px (0 = skip axis). */
    static float[] blur(float[] a, int w, int h, int rx, int ry) {
        float[] t = new float[a.length], s = a.clone();
        for (int p = 0; p < 3; p++) {
            if (rx > 0) { boxH(s, t, w, h, rx); float[] u = s; s = t; t = u; }
            if (ry > 0) { boxV(s, t, w, h, ry); float[] u = s; s = t; t = u; }
        }
        return s;
    }
    static void boxH(float[] src, float[] dst, int w, int h, int r) {
        float inv = 1f / (2 * r + 1);
        for (int y = 0; y < h; y++) {
            int o = y * w; float acc = 0;
            for (int k = -r; k <= r; k++) acc += src[o + mod(k, w)];
            for (int x = 0; x < w; x++) {
                dst[o + x] = acc * inv;
                acc += src[o + mod(x + r + 1, w)] - src[o + mod(x - r, w)];
            }
        }
    }
    static void boxV(float[] src, float[] dst, int w, int h, int r) {
        float inv = 1f / (2 * r + 1);
        float[] acc = new float[w];
        for (int k = -r; k <= r; k++) { int o = mod(k, h) * w; for (int x = 0; x < w; x++) acc[x] += src[o + x]; }
        for (int y = 0; y < h; y++) {
            int o = y * w, add = mod(y + r + 1, h) * w, sub = mod(y - r, h) * w;
            for (int x = 0; x < w; x++) { dst[o + x] = acc[x] * inv; acc[x] += src[add + x] - src[sub + x]; }
        }
    }

    /** Antialiased (bilinear-splatted) poly-line fibres, wrapped. */
    static void fibres(float[] f, int w, int h, int n, float meanLen, float bend, float[] inten, Random r) {
        for (int i = 0; i < n; i++) {
            float x = r.nextFloat() * w, y = r.nextFloat() * h, a = (float) (r.nextFloat() * Math.PI * 2);
            float len = (float) (meanLen * (0.35 + -Math.log(1e-6 + r.nextFloat()) * 0.65));
            float b = (r.nextFloat() - 0.5f) * bend, v = inten[r.nextInt(inten.length)];
            int steps = Math.max(2, (int) (len * 2));
            for (int s = 0; s < steps; s++) {
                float t = s / (float) steps;
                float aa = a + b * t;
                x += (float) Math.cos(aa) * 0.5f; y += (float) Math.sin(aa) * 0.5f;
                splat(f, w, h, x, y, v * 0.5f);
            }
        }
    }
    static void splat(float[] f, int w, int h, float x, float y, float v) {
        int ix = (int) Math.floor(x), iy = (int) Math.floor(y);
        float fx = x - ix, fy = y - iy;
        int x0 = mod(ix, w), x1 = mod(ix + 1, w), y0 = mod(iy, h) * w, y1 = mod(iy + 1, h) * w;
        f[y0 + x0] += v * (1 - fx) * (1 - fy); f[y0 + x1] += v * fx * (1 - fy);
        f[y1 + x0] += v * (1 - fx) * fy;       f[y1 + x1] += v * fx * fy;
    }

    // ================================================================ lighting
    static final float LAZ = (float) Math.toRadians(135), LEL = (float) Math.toRadians(38);
    static final float LX = (float) (Math.cos(LEL) * Math.cos(LAZ)), LY = (float) (-Math.cos(LEL) * Math.sin(LAZ)), LZ = (float) Math.sin(LEL);

    /** k = (amb + (1-amb) * lambert / lz) * (1 + ao * cavity) * albedo. h in px, strength scales the slopes. */
    static void light(Surf s, float[] h, float[] alb, float strength, float amb, float ao, int aoR) {
        int w = s.w, H = s.h;
        float[] cav = ao > 0 ? blur(h, w, H, aoR, aoR) : null;
        for (int y = 0; y < H; y++) {
            int ym = mod(y - 1, H) * w, yp = mod(y + 1, H) * w, o = y * w;
            for (int x = 0; x < w; x++) {
                int xm = mod(x - 1, w), xp = x + 1 == w ? 0 : x + 1;
                // Sobel slopes
                float gx = (h[ym + xp] + 2 * h[o + xp] + h[yp + xp] - h[ym + xm] - 2 * h[o + xm] - h[yp + xm]) * 0.125f;
                float gy = (h[yp + xm] + 2 * h[yp + x] + h[yp + xp] - h[ym + xm] - 2 * h[ym + x] - h[ym + xp]) * 0.125f;
                float nx = -gx * strength, ny = -gy * strength;
                float d = (nx * LX + ny * LY + LZ) / (float) Math.sqrt(nx * nx + ny * ny + 1f);
                float k = amb + (1 - amb) * d / LZ;
                if (cav != null) k *= 1 + ao * clamp(h[o + x] - cav[o + x], -3f, 3f);
                if (alb != null) k *= alb[o + x];
                s.k[o + x] = k;
            }
        }
    }
    static float clamp(float v, float a, float b) { return v < a ? a : v > b ? b : v; }

    // ================================================================ materials
    static Surf make(int id, int w, int h, long seed) {
        Random r = new Random(seed * 1000003L + id * 7919L);
        Surf s = new Surf(w, h);
        int n = w * h;
        switch (id) {
            case PAPER: {
                float[] hh = new float[n];
                add(hh, noise(w, h, 5, 5, r), 0.80f * 0.8f);          // tooth
                add(hh, noise(w, h, 2.6f, 2.6f, r), 0.50f * 0.8f);
                add(hh, noise(w, h, 11, 11, r), 0.60f * 0.8f);
                float[] form = noise(w, h, 110, 110, r);              // formation: cloudy pulp density
                add(form, noise(w, h, 48, 48, r), 0.6f);
                add(form, noise(w, h, 260, 260, r), 0.9f);
                add(hh, form, 0.20f);
                float[] fib = new float[n];
                fibres(fib, w, h, Math.round(n / 390f), 12, 0.9f, new float[]{0.25f, 0.25f, 0.45f, 0.7f}, r);
                fib = blur(fib, w, h, 1, 1);
                add(hh, fib, 0.9f);
                add(hh, blur(white(n, r), w, h, 1, 1), 0.6f);
                float[] alb = new float[n];
                for (int i = 0; i < n; i++) alb[i] = 1 + 0.010f * form[i] - 0.03f * fib[i];
                light(s, hh, alb, 0.42f, 0.86f, 0.05f, 3);
                break;
            }
            case LINEN: weave(s, r, 6.0f, 0.47f, 0.09f, 0.25f, 0.45f, 0.80f, 0.045f, true); break;
            case CANVAS: weave(s, r, 9.0f, 0.50f, 0.035f, 0.33f, 0.30f, 0.88f, 0.020f, false); break;
            case FELT: {
                // dense tangle of fine short curly fibres, small soft clumps, almost no large-scale tone change
                float[] fib = new float[n];
                fibres(fib, w, h, Math.round(n / 6f), 4.5f, 3.2f, new float[]{0.25f, 0.4f, 0.6f, 0.9f}, r);
                normalize(fib);
                float[] fuzz = blur(white(n, r), w, h, 1, 1);
                normalize(fuzz);
                float[] clump = noise(w, h, 7, 7, r);
                add(clump, noise(w, h, 16, 16, r), 0.6f);
                normalize(clump);
                float[] hh = new float[n];
                add(hh, fib, 0.50f); add(hh, fuzz, 0.35f); add(hh, clump, 0.55f);
                float[] alb = new float[n];
                float[] mott = noise(w, h, 90, 90, r);
                for (int i = 0; i < n; i++) alb[i] = 1 + 0.030f * clump[i] + 0.022f * fib[i] + 0.010f * mott[i];
                light(s, hh, alb, 0.34f, 0.82f, 0.03f, 2);
                break;
            }
            case LEATHER: leather(s, r); break;
            case STONE: {
                float[] hh = new float[n];
                add(hh, noise(w, h, 60, 60, r), 0.22f);
                add(hh, noise(w, h, 22, 22, r), 0.30f);
                add(hh, noise(w, h, 7, 7, r), 0.45f);
                add(hh, noise(w, h, 2.5f, 2.5f, r), 0.35f);
                float[] alb = new float[n];
                float[] tone = noise(w, h, 90, 90, r);
                add(tone, noise(w, h, 30, 30, r), 0.25f);
                for (int i = 0; i < n; i++) alb[i] = 1 + 0.016f * tone[i];
                // grains: light and dark specks; pores: small pits
                int grains = n / 60;
                for (int i = 0; i < grains; i++) {
                    float x = r.nextFloat() * w, y = r.nextFloat() * h, rad = 0.6f + r.nextFloat() * 1.3f;
                    float v = (r.nextFloat() < 0.55f ? -1f : 1f) * (0.05f + r.nextFloat() * 0.11f);
                    disc(alb, w, h, x, y, rad, v);
                    disc(hh, w, h, x, y, rad, v > 0 ? 0.6f : -0.3f);
                }
                for (int i = 0; i < n / 700; i++) disc(hh, w, h, r.nextFloat() * w, r.nextFloat() * h, 0.8f + r.nextFloat() * 1.2f, -2.2f);
                light(s, hh, alb, 0.55f, 0.82f, 0.06f, 2);
                break;
            }
            case ALU: {
                float[] hh = new float[n];
                add(hh, noise(w, h, 1.6f, 1.6f, r), 0.55f);
                add(hh, noise(w, h, 3.2f, 3.2f, r), 0.35f);
                add(hh, blur(white(n, r), w, h, 1, 1), 0.5f);
                float[] alb = new float[n];
                float[] mott = noise(w, h, 140, 140, r);
                for (int i = 0; i < n; i++) alb[i] = 1 + 0.012f * mott[i];
                light(s, hh, alb, 0.35f, 0.90f, 0f, 0);
                sparkle(s, r, n / 450, 0.18f, 0.45f);
                break;
            }
            case FROST: {
                float[] hh = new float[n];
                add(hh, noise(w, h, 1.3f, 1.3f, r), 0.6f);
                add(hh, noise(w, h, 2.6f, 2.6f, r), 0.4f);
                add(hh, noise(w, h, 40, 40, r), 0.25f);
                light(s, hh, null, 0.30f, 0.90f, 0f, 0);
                sparkle(s, r, n / 650, 0.12f, 0.30f);
                break;
            }
            default: java.util.Arrays.fill(s.k, 1f);
        }
        return s;
    }

    static void disc(float[] f, int w, int h, float cx, float cy, float rad, float v) {
        int r0 = (int) Math.ceil(rad + 1);
        for (int dy = -r0; dy <= r0; dy++) for (int dx = -r0; dx <= r0; dx++) {
            float px = (float) Math.floor(cx) + dx + 0.5f - cx, py = (float) Math.floor(cy) + dy + 0.5f - cy;
            float d = (float) Math.sqrt(px * px + py * py);
            float a = clamp(rad + 0.5f - d, 0f, 1f);
            if (a <= 0) continue;
            int i = mod((int) Math.floor(cy) + dy, h) * w + mod((int) Math.floor(cx) + dx, w);
            f[i] += v * a;
        }
    }
    /** Tiny glints: matte metal / glass catch the light in a few grains. */
    static void sparkle(Surf s, Random r, int n, float min, float max) {
        for (int i = 0; i < n; i++) {
            int x = r.nextInt(s.w), y = r.nextInt(s.h);
            float v = min + r.nextFloat() * r.nextFloat() * (max - min);
            s.k[y * s.w + x] += v;
            float hv = v * 0.25f;
            s.k[y * s.w + mod(x + 1, s.w)] += hv; s.k[y * s.w + mod(x - 1, s.w)] += hv;
            s.k[mod(y + 1, s.h) * s.w + x] += hv; s.k[mod(y - 1, s.h) * s.w + x] += hv;
        }
    }

    /**
     * Plain weave. Threads wander, swell and thin (slubs), go over and under each other; gaps fall into shadow.
     * pitch px per thread, hw half width (thread units), slub amount, und over/under, fuzz, cavMin (gap darkness), tone var.
     */
    static void weave(Surf s, Random r, float pitch, float hw0, float slub, float und, float fuzzK, float cavMin, float toneK, boolean streaky) {
        int w = s.w, h = s.h, n = w * h;
        int ncx = Math.max(2, Math.round(w / pitch)); if ((ncx & 1) == 1) ncx++;
        int ncy = Math.max(2, Math.round(h / pitch)); if ((ncy & 1) == 1) ncy++;
        float px = w / (float) ncx, py = h / (float) ncy;           // exact periods so the tile wraps
        float[] wobX = noise(w, h, 220, 220, r), wobY = noise(w, h, 220, 220, r);
        add(wobX, noise(w, h, 60, 60, r), 0.28f); add(wobY, noise(w, h, 60, 60, r), 0.28f);
        float sl = streaky ? 1f : 0.45f;
        float[] slW = noise(w, h, 30 * sl + 10, 250, r), slF = noise(w, h, 250, 30 * sl + 10, r);
        add(slW, noise(w, h, 9, 22, r), 0.45f); add(slF, noise(w, h, 22, 9, r), 0.45f);
        float[] fzV = blur(white(n, r), w, h, 0, 3), fzH = blur(white(n, r), w, h, 3, 0);
        normalize(fzV); normalize(fzH);
        float[] toneC = new float[ncx], toneR = new float[ncy];
        for (int i = 0; i < ncx; i++) toneC[i] = (float) r.nextGaussian();
        for (int i = 0; i < ncy; i++) toneR[i] = (float) r.nextGaussian();
        float[] uneven = noise(w, h, 300, 300, r);
        float[] hh = new float[n], alb = new float[n];
        float pi = (float) Math.PI;
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) {
            int i = y * w + x;
            float u = (x + wobX[i] * 0.9f) / px, v = (y + wobY[i] * 0.9f) / py;
            int iu = (int) Math.floor(u), iv = (int) Math.floor(v);
            float fu = u - iu - 0.5f, fv = v - iv - 0.5f;
            int ci = mod(iu, ncx), ri = mod(iv, ncy);
            float sw = clamp(slW[i] * 0.8f, -1.4f, 1.8f), sf = clamp(slF[i] * 0.8f, -1.4f, 1.8f);
            float hwW = hw0 + slub * sw, hwF = hw0 + slub * sf;
            float bw = (float) Math.sqrt(Math.max(0f, 1 - (fu / hwW) * (fu / hwW)));
            float bf = (float) Math.sqrt(Math.max(0f, 1 - (fv / hwF) * (fv / hwF)));
            float ew = (float) Math.cos(pi * (v - 0.5f) + pi * (ci & 1));
            float ef = -(float) Math.cos(pi * (u - 0.5f) + pi * (ri & 1));
            float zw = bw * (1 + und * ew) * (1 + 0.15f * sw), zf = bf * (1 + und * ef) * (1 + 0.15f * sf);
            boolean topW = zw >= zf;
            float z = Math.max(zw, zf);
            float fz = topW ? fzV[i] : fzH[i];
            hh[i] = z * (px + py) * 0.5f * 0.22f + fz * fuzzK;
            float cav = clamp(cavMin + (1 - cavMin) * (float) Math.sqrt(Math.min(z, 1.6f) / 1.3f), cavMin - 0.02f, 1.04f);
            float tone = (topW ? toneC[ci] : toneR[ri]) * toneK + (topW ? sw : sf) * toneK;
            alb[i] = cav * (1 + tone) * (1 + 0.025f * fz) * (1 + 0.02f * uneven[i]);
        }
        light(s, hh, alb, 0.75f, 0.85f, 0f, 0);
    }

    /** Pebble grain: domed cells (jittered grid, wrapped) with creases between them, fine pores, a few soft wrinkles. */
    static void leather(Surf s, Random r) {
        int w = s.w, h = s.h, n = w * h;
        float[] hh = new float[n];
        cells(hh, w, h, 9f, 1.0f, r);          // fine pebbles, varied sizes from two overlaid grids
        cells(hh, w, h, 5.5f, 0.45f, r);
        hh = blur(hh, w, h, 1, 1);             // soft, rounded creases (not cracks)
        float[] wr = noise(w, h, 16, 110, r);
        add(wr, noise(w, h, 110, 16, r), 0.8f);
        for (int i = 0; i < n; i++) { float q = Math.abs(wr[i]); if (q < 0.10f) hh[i] -= 0.28f * (0.10f - q) / 0.10f; }
        for (int i = 0; i < n / 320; i++) disc(hh, w, h, r.nextFloat() * w, r.nextFloat() * h, 0.5f + r.nextFloat() * 0.5f, -0.6f);
        add(hh, noise(w, h, 2.2f, 2.2f, r), 0.10f);
        float[] alb = new float[n];
        float[] mott = noise(w, h, 80, 80, r);
        float[] cav = blur(hh, w, h, 2, 2);
        for (int i = 0; i < n; i++) alb[i] = (1 + 0.012f * mott[i]) * (1 + 0.06f * clamp(hh[i] - cav[i], -1.5f, 1f));
        light(s, hh, alb, 0.62f, 0.82f, 0.03f, 2);
        for (int i = 0; i < n; i++) if (s.k[i] > 1.03f) s.k[i] += (s.k[i] - 1.03f) * 0.5f;   // satin sheen on the tops
    }
    static void cells(float[] hh, int w, int h, float size, float amp, Random r) {
        int gx = Math.max(2, Math.round(w / size)), gy = Math.max(2, Math.round(h / size));
        float cw = w / (float) gx, ch = h / (float) gy;
        float[] px = new float[gx * gy], py = new float[gx * gy], ph = new float[gx * gy];
        for (int i = 0; i < px.length; i++) { px[i] = r.nextFloat() * 0.8f + 0.1f; py[i] = r.nextFloat() * 0.8f + 0.1f; ph[i] = 0.75f + r.nextFloat() * 0.5f; }
        for (int y = 0; y < h; y++) {
            int cy = (int) (y / ch);
            for (int x = 0; x < w; x++) {
                int cx = (int) (x / cw);
                float f1 = 1e9f, f2 = 1e9f; int b = 0;
                for (int dy = -1; dy <= 1; dy++) for (int dx = -1; dx <= 1; dx++) {
                    int gxx = cx + dx, gyy = cy + dy, k = mod(gyy, gy) * gx + mod(gxx, gx);
                    float qx = (gxx + px[k]) * cw - x, qy = (gyy + py[k]) * ch - y;
                    float d = qx * qx + qy * qy;
                    if (d < f1) { f2 = f1; f1 = d; b = k; } else if (d < f2) f2 = d;
                }
                float e = ((float) Math.sqrt(f2) - (float) Math.sqrt(f1)) / (Math.min(cw, ch) * 0.5f);   // 0 on the crease
                float dome = (float) Math.sqrt(clamp(e * 1.05f, 0f, 1f));
                hh[y * w + x] += amp * size * 0.22f * dome * ph[b];
            }
        }
    }

    // ================================================================ outputs
    /** One SRC_OVER layer: black alpha (1-k) where darker, white alpha (k-1)*hiK where lighter. Non-premultiplied ARGB. */
    static int[] overlay(Surf s, float gain, float hiK, long seed) {
        Random r = new Random(seed ^ 0x5DEECE66DL);
        int[] o = new int[s.k.length];
        for (int i = 0; i < o.length; i++) {
            float d = (s.k[i] - 1f) * gain;
            float dith = r.nextFloat() - r.nextFloat();
            if (d < 0) { int a = (int) clamp(-d * 255f + 0.5f + dith, 0, 255); o[i] = a << 24; }
            else { int a = (int) clamp(d * hiK * 255f + 0.5f + dith, 0, 255); o[i] = (a << 24) | 0xFFFFFF; }
        }
        return o;
    }

    /** Solid material in colour c (opaque ARGB), dithered. */
    static int[] colour(Surf s, int c, long seed) {
        Random r = new Random(seed ^ 0x2545F491L);
        float cr = ((c >> 16) & 255) / 255f, cg = ((c >> 8) & 255) / 255f, cb = (c & 255) / 255f;
        int[] o = new int[s.k.length];
        for (int i = 0; i < o.length; i++) {
            float k = s.k[i], t = r.nextFloat() - r.nextFloat();
            o[i] = 0xFF000000 | (ch(cr, k, t) << 16) | (ch(cg, k, t) << 8) | ch(cb, k, t);
        }
        return o;
    }
    /** k < 1 darkens (multiply), k > 1 lightens towards white (screen-like), so dark materials still show their highlights. */
    static int ch(float c, float k, float dith) {
        float v = k <= 1f ? c * k : c + (1f - c) * Math.min(1f, (k - 1f) * 1.6f) * 0.9f + c * (k - 1f) * 0.4f;
        return (int) clamp(v * 255f + 0.5f + dith, 0, 255);
    }

    /** Photo printed on the material: blacks lifted like ink on paper, a hint of the stock's tone, then the relief. */
    static void finish(int[] px, Surf s, int stock, float amt) {
        float sr = ((stock >> 16) & 255) / 255f, sg = ((stock >> 8) & 255) / 255f, sb = (stock & 255) / 255f;
        float mx = Math.max(sr, Math.max(sg, sb));
        sr /= mx; sg /= mx; sb /= mx;
        Random r = new Random(77);
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            float R = ((c >> 16) & 255) / 255f, G = ((c >> 8) & 255) / 255f, B = (c & 255) / 255f;
            float L = 0.2126f * R + 0.7152f * G + 0.0722f * B;
            float ds = 0.06f * amt;
            R = R + (L - R) * ds; G = G + (L - G) * ds; B = B + (L - B) * ds;
            float lift = 0.035f * amt, gain = 1 - 0.05f * amt;
            R = (R * gain + lift) * (1 + (sr - 1) * 0.6f * amt);
            G = (G * gain + lift) * (1 + (sg - 1) * 0.6f * amt);
            B = (B * gain + lift) * (1 + (sb - 1) * 0.6f * amt);
            // ink on a textured stock: the relief modulates the ink (multiply), highlights barely lift dark areas
            float k = 1 + (s.k[i] - 1) * amt * 1.1f, t = r.nextFloat() - r.nextFloat(), lift2 = Math.max(0f, k - 1f) * 0.05f;
            px[i] = 0xFF000000 | (pr(R, k, lift2, t) << 16) | (pr(G, k, lift2, t) << 8) | pr(B, k, lift2, t);
        }
    }

    static int pr(float c, float k, float lift, float dith) { return (int) clamp((c * k + lift) * 255f + 0.5f + dith, 0, 255); }

    /**
     * Turns an alpha mask (0..255 per pixel, n x n) into a bevelled object made of the material, lit from the top left,
     * with a soft contact shadow. Returns non-premultiplied ARGB.
     */
    static int[] object(int[] mask, int n, int id, int tone, long seed, float texAmt) {
        int N = n * n;
        float[] a = new float[N];
        for (int i = 0; i < N; i++) a[i] = (mask[i] >>> 24) / 255f;
        float rb = Math.max(2, n / 64f);
        float[] b1 = blur(a, n, n, Math.round(rb), Math.round(rb));
        float[] b2 = blur(a, n, n, Math.round(rb * 2.2f), Math.round(rb * 2.2f));
        float[] hh = new float[N];
        float depth = n * 0.035f;
        for (int i = 0; i < N; i++) hh[i] = (b1[i] * 0.6f + b2[i] * 0.4f) * depth;
        Surf tex = make(id == NONE ? PAPER : id, n, n, seed);
        Surf s = new Surf(n, n);
        light(s, hh, null, 1.0f, 0.62f, 0f, 0);
        float[] sh = blur(a, n, n, Math.round(rb * 1.6f), Math.round(rb * 1.6f));
        int off = Math.round(n * 0.018f);
        float tr = ((tone >> 16) & 255) / 255f, tg = ((tone >> 8) & 255) / 255f, tb = (tone & 255) / 255f;
        int[] o = new int[N];
        Random r = new Random(seed);
        for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
            int i = y * n + x;
            float k = s.k[i] * (id == NONE ? 1f : 1f + (tex.k[i] - 1f) * texAmt);
            float t = r.nextFloat() - r.nextFloat();
            float A = a[i];
            int sy = y - off, sx = x - off / 2;
            float S = sy >= 0 && sx >= 0 ? sh[sy * n + sx] * 0.42f : 0f;   // contact shadow, down and a little right
            float outA = A + S * (1 - A);
            if (outA <= 0.002f) { o[i] = 0; continue; }
            float cr = ch(tr, k, t) / 255f * A, cg = ch(tg, k, t) / 255f * A, cb = ch(tb, k, t) / 255f * A;   // premultiplied object
            cr /= outA; cg /= outA; cb /= outA;                                                          // shadow is black: just alpha
            o[i] = ((int) (outA * 255 + 0.5f) << 24) | ((int) clamp(cr * 255 + 0.5f, 0, 255) << 16) | ((int) clamp(cg * 255 + 0.5f, 0, 255) << 8) | (int) clamp(cb * 255 + 0.5f, 0, 255);
        }
        return o;
    }
}
