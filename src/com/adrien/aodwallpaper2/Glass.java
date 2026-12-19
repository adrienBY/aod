package com.adrien.aodwallpaper2;

/**
 * v95: water on the screen's glass (pure Java, no Android).
 *
 * Deterministic on the shared clock: step k is the uptime instant k * DT, every random choice is a hash of the step or
 * of the drop's id, so SystemUI (lock) and the launcher (home) run the same simulation and show the same drops when you
 * unlock. A finger wipe is local to the screen it happened on; the two converge again as the water renews.
 *
 * Drops land, grow by merging, and once heavy enough slide down in stick-slip jerks, swallowing what they cross and
 * leaving small droplets and a faint wet streak behind. Spawning balances what slides off the bottom, so the glass
 * reaches a steady coverage instead of piling up.
 *
 * Output: a height map (one byte per texel, TEX dp per texel) the glass shader turns into refraction.
 */
final class Glass {
    static final long STEP_NS = 16_666_667L;          // 60 Hz physics, rendered interpolated at the display rate
    static final float DT = STEP_NS / 1e9f;
    static final float TEX = 1f;                       // dp per texel
    static final float HMAX = 9f;                      // dp of water for a byte of 255
    static final float R_SLIDE = 5.0f, R_STOP = 3.8f, R_MAX = 10f;

    final float W, H;
    final int TW, TH;
    final byte[] hm, base;
    boolean baseDirty = true;
    int nPend; final float[] pend = new float[3 * 128];         // new resting drops to stamp into the base
    int nEr; final float[] ers = new float[3 * 128];            // resting drops that left it (erased locally)
    static final float[] SQ = new float[1025];
    static { for (int i = 0; i <= 1024; i++) SQ[i] = (float) Math.sqrt(1f - i / 1024f); }
    boolean dirty = true;

    // ---- drops (structure of arrays)
    static final int MD = 320;
    int n;
    final float[] x = new float[MD], y = new float[MD], r = new float[MD], px = new float[MD], py = new float[MD];
    final float[] vy = new float[MD], la = new float[MD], st = new float[MD], lx = new float[MD], ly = new float[MD];
    final int[] id = new int[MD];
    final boolean[] mv = new boolean[MD];
    // ---- wet streaks behind sliding drops and wipes
    static final int MT = 900;
    int nt;
    final float[] tx0 = new float[MT], ty0 = new float[MT], tx1 = new float[MT], ty1 = new float[MT], tw = new float[MT], tl = new float[MT];
    final boolean[] ts = new boolean[MT];                          // already in the base map

    long k = Long.MIN_VALUE;                           // last step done
    float acc, amp;
    int spawnN, moving;

    Glass(float w, float h) {
        W = w; H = h;
        TW = ((int) Math.ceil(w / TEX) + 3) & ~3;      // rows of whole words (A8 bitmaps pad rows to 4)
        TH = (int) Math.ceil(h / TEX);
        hm = new byte[TW * TH]; base = new byte[TW * TH];
    }

    // ================================================================ randomness: pure functions
    static float hash(long a, int b) {
        long h = a * 0x9E3779B97F4A7C15L + b * 0xC2B2AE3D27D4EB4FL;
        h ^= h >>> 31; h *= 0xBF58476D1CE4E5B9L; h ^= h >>> 27; h *= 0x94D049BB133111EBL; h ^= h >>> 31;
        return (h >>> 40) / 16777216f;
    }
    static float cbrt(float v) { return (float) Math.cbrt(v); }

    /** Spawn rate per second for intensity I (5..100), over the whole screen. */
    float rate(int I) { return (1.5f + I * 0.09f) * (W * H / (420f * 933f)); }
    /** Size of a new drop: mostly small, some medium. */
    static float size(float u) { return 2.0f + 3.6f * u * u; }

    // ================================================================ time
    /**
     * Bring the glass to uptime `nowNs`. Catches up step by step; after a long gap (screen off, process start) it
     * starts again from a state that depends only on the time, so both processes land on the same water.
     */
    void advance(long nowNs, int I, boolean on) {
        long target = nowNs / STEP_NS;
        if (k == Long.MIN_VALUE || target - k > 300 || target < k - 600) reseed(target, I, on);
        if (target <= k) return;            // a vsync stamp a little older than the last idle step: nothing to do
        int guard = 0;
        while (k < target && guard++ < 1600) step(I, on);
        if (k < target) k = target;
    }

    /** Where the other process restarted its glass (shared through a setting), so both restart from the same step. */
    interface Seeds { long get(); void put(long k0); }
    static Seeds seeds;

    void reseed(long target, int I, boolean on) {
        long k0 = (target / 240L) * 240L - 240L;      // a 4 s boundary both processes agree on
        try {
            long other = seeds != null ? seeds.get() : -1L;
            if (other > 0 && target - other >= 0 && target - other <= 1500) k0 = other;   // the other screen restarted just before: join it
            else if (seeds != null) seeds.put(k0);
        } catch (Throwable ignored) {}
        n = 0; nt = 0; acc = 0f; spawnN = 0; amp = on ? 1f : 0f; baseDirty = true; nEr = 0; nPend = 0;
        if (on) {
            // a settled glass: random drops, a few already grown
            int cnt = (int) (rate(I) * 9f);
            for (int i = 0; i < cnt; i++) {
                float u = hash(k0, 3 * i + 7);
                add(hash(k0, 3 * i + 5) * W, hash(k0, 3 * i + 6) * H, size(u) * (u > 0.93f ? 1.6f : 1f), (int) (k0 * 31 + i));
            }
        }
        k = k0;
        for (int i = 0; i < n; i++) { px[i] = x[i]; py[i] = y[i]; }
        dirty = true;
    }

    /** Add (or merge into a drop it touches). */
    void add(float ax, float ay, float ar, int aid) {
        for (int j = 0; j < n; j++) {
            float dx = x[j] - ax, dy = y[j] - ay, rr = (r[j] + ar) * 0.88f;
            if (dx * dx + dy * dy < rr * rr) {
                float v0 = r[j] * r[j] * r[j], v1 = ar * ar * ar, v = v0 + v1;
                if (!mv[j]) erase(x[j], y[j], r[j]);
                x[j] = (x[j] * v0 + ax * v1) / v; y[j] = (y[j] * v0 + ay * v1) / v; px[j] = x[j]; py[j] = y[j];
                r[j] = Math.min(R_MAX, cbrt(v));
                if (!mv[j]) pending(x[j], y[j], r[j]);
                return;
            }
        }
        if (n >= MD) return;
        int j = n++;
        x[j] = ax; y[j] = ay; px[j] = ax; py[j] = ay; r[j] = ar; vy[j] = 0f; la[j] = 0f; st[j] = 0f; mv[j] = false; id[j] = aid;
        pending(ax, ay, ar);
    }
    void erase(float ax, float ay, float ar) {
        if (nEr * 3 >= ers.length) { baseDirty = true; return; }
        ers[nEr * 3] = ax; ers[nEr * 3 + 1] = ay; ers[nEr * 3 + 2] = ar; nEr++;
    }
    void pending(float ax, float ay, float ar) {
        if (nPend * 3 >= pend.length) { baseDirty = true; return; }
        pend[nPend * 3] = ax; pend[nPend * 3 + 1] = ay; pend[nPend * 3 + 2] = ar; nPend++;
    }

    void trail(float x0, float y0, float x1, float y1, float w, float life) {
        if (nt >= MT) return;
        int i = nt++;
        tx0[i] = x0; ty0[i] = y0; tx1[i] = x1; ty1[i] = y1; tw[i] = w; tl[i] = life; ts[i] = false;
    }

    void step(int I, boolean on) {
        k++;
        float ampTo = on ? 1f : 0f;
        amp += (ampTo - amp) * Math.min(1f, DT / 1.2f);
        if (Math.abs(ampTo - amp) < 0.002f) amp = ampTo;
        boolean ch = false;
        // ---- new drops
        acc += rate(I) * amp * DT;
        int j = 0;
        while (acc >= 1f) {
            acc -= 1f;
            float u = hash(k, 40 + 4 * j);
            add(hash(k, 41 + 4 * j) * W, hash(k, 42 + 4 * j) * H * 1.02f - 4f, size(u), (int) (k * 17 + j));
            j++; ch = true;
        }
        // ---- motion
        moving = 0;
        for (int i = 0; i < n; i++) {
            px[i] = x[i]; py[i] = y[i];
            if (r[i] <= 0f) continue;
            if (!mv[i]) {
                if (r[i] < 2.6f) { r[i] -= 0.12f * DT; if (r[i] < 1.4f) { erase(x[i], y[i], 2.6f); r[i] = 0f; ch = true; } continue; }   // the smallest dry up
                r[i] -= 0.035f * DT;                         // the rest evaporate slowly: the glass never fills up
                if (r[i] >= R_SLIDE) {                       // heavy enough: lets go after a moment
                    float p = (r[i] - R_SLIDE) * 0.3f + 0.08f;
                    if (hash(id[i], (int) (k / 6)) < p * DT * 6f) { mv[i] = true; vy[i] = 4f; st[i] = 0f; lx[i] = x[i]; ly[i] = y[i]; erase(x[i], y[i], r[i]); }
                }
                continue;
            }
            ch = true; moving++;
            float ex = r[i] - R_STOP;
            // stick-slip: it catches on the glass now and then, then lurches on
            if (st[i] > 0f) { st[i] -= DT; vy[i] *= 0.6f; }
            else {
                float vmax = 30f + ex * 38f;
                vy[i] = Math.min(vmax, vy[i] + (30f + ex * 140f) * DT);
                if (hash(id[i], (int) (k / 5)) < 0.035f * DT * 60f / Math.max(1f, ex * 1.5f)) st[i] = 0.05f + 0.25f * hash(id[i], (int) k);
            }
            float dy = vy[i] * DT;
            float wig = (float) Math.sin(id[i] * 1.7f + k * DT * (1.3f + hash(id[i], 3) * 1.6f)) * 0.22f + (hash(id[i], (int) (k / 40)) - 0.5f) * 0.5f;
            float dx = wig * dy;
            x[i] += dx; y[i] += dy;
            // leaves a little water behind
            la[i] += dy;
            float gap = 16f + 26f * hash(id[i], (int) (y[i] / 8));
            if (la[i] > gap) {
                la[i] = 0f;
                float rc = r[i] * (0.22f + 0.18f * hash(id[i], (int) y[i]));
                if (rc > 1.3f && r[i] > 5.0f && n < MD) {
                    float v = r[i] * r[i] * r[i] - rc * rc * rc;
                    r[i] = cbrt(Math.max(0.1f, v));
                    int c = n++;
                    x[c] = x[i] - dx * 2f; y[c] = y[i] - r[i] * 1.3f; px[c] = x[c]; py[c] = y[c]; r[c] = rc; vy[c] = 0f; la[c] = 0f; st[c] = 0f; mv[c] = false; id[c] = id[i] * 31 + (int) y[i];
                    pending(x[c], y[c], rc);
                }
            }
            float tdx = x[i] - lx[i], tdy = y[i] - ly[i];
            if (tdx * tdx + tdy * tdy > 16f) { trail(lx[i], ly[i] - r[i] * 0.4f, x[i], y[i] - r[i] * 0.4f, r[i] * 0.7f, 1f); lx[i] = x[i]; ly[i] = y[i]; }
            r[i] -= dy * 0.0025f;                          // the streak keeps some
            // swallows what it runs into
            for (int q = 0; q < n; q++) {
                if (q == i || r[q] <= 0f) continue;
                float ddx = x[q] - x[i], ddy = y[q] - y[i], rr = (r[q] + r[i]) * 0.85f;
                if (ddx * ddx + ddy * ddy < rr * rr) {
                    r[i] = Math.min(R_MAX, cbrt(r[i] * r[i] * r[i] + r[q] * r[q] * r[q]));
                    if (!mv[q]) erase(x[q], y[q], r[q]); r[q] = 0f;
                }
            }
            if (r[i] < R_STOP) { mv[i] = false; vy[i] = 0f; pending(x[i], y[i], r[i]); }
            if (y[i] - r[i] * 2f > H) r[i] = 0f;
        }
        // ---- compact
        int m = 0;
        for (int i = 0; i < n; i++) {
            if (r[i] <= 0f) { ch = true; continue; }
            if (m != i) {
                x[m] = x[i]; y[m] = y[i]; px[m] = px[i]; py[m] = py[i]; r[m] = r[i]; vy[m] = vy[i]; la[m] = la[i]; st[m] = st[i]; mv[m] = mv[i]; id[m] = id[i]; lx[m] = lx[i]; ly[m] = ly[i];
            }
            m++;
        }
        n = m;
        // ---- streaks dry
        m = 0;
        for (int i = 0; i < nt; i++) {
            tl[i] -= DT / 2.6f;
            if (tl[i] <= 0f) {
                ch = true;
                if (ts[i]) erase((tx0[i] + tx1[i]) * 0.5f, (ty0[i] + ty1[i]) * 0.5f, Math.max(Math.abs(tx1[i] - tx0[i]), Math.abs(ty1[i] - ty0[i])) * 0.5f + tw[i]);
                continue;
            }
            if (m != i) { tx0[m] = tx0[i]; ty0[m] = ty0[i]; tx1[m] = tx1[i]; ty1[m] = ty1[i]; tw[m] = tw[i]; tl[m] = tl[i]; ts[m] = ts[i]; }
            m++;
        }
        nt = m;
        if (ch) dirty = true;
    }

    /** Dry glass (the rain was just switched on: it starts, it doesn't appear). */
    void clearWater() { n = 0; nt = 0; amp = 0f; acc = 0f; baseDirty = true; dirty = true; nEr = 0; nPend = 0; }

    /** A finger across the glass (dp): clears the water and leaves a wet smear. Local to this screen. */
    void wipe(float x0, float y0, float x1, float y1) {
        float R = 13f;
        float sx = x1 - x0, sy = y1 - y0, L2 = Math.max(1e-4f, sx * sx + sy * sy);
        for (int i = 0; i < n; i++) {
            float t = Math.max(0f, Math.min(1f, ((x[i] - x0) * sx + (y[i] - y0) * sy) / L2));
            float dx = x[i] - (x0 + sx * t), dy = y[i] - (y0 + sy * t), rr = R + r[i];
            if (dx * dx + dy * dy < rr * rr) r[i] = 0f;
        }
        int m = 0;
        for (int i = 0; i < n; i++) {
            if (r[i] <= 0f) continue;
            if (m != i) { x[m] = x[i]; y[m] = y[i]; px[m] = px[i]; py[m] = py[i]; r[m] = r[i]; vy[m] = vy[i]; la[m] = la[i]; st[m] = st[i]; mv[m] = mv[i]; id[m] = id[i]; lx[m] = lx[i]; ly[m] = ly[i]; }
            m++;
        }
        n = m;
        trail(x0, y0, x1, y1, R * 0.8f, 0.8f);
        dirty = true; baseDirty = true;
    }

    // ================================================================ height map
    /**
     * Writes the water thickness at render time `nowNs` (between the last two steps) into hm.
     * Returns false when the glass is dry (nothing to draw).
     */
    boolean raster(long nowNs) {
        if (n == 0 && nt == 0) { java.util.Arrays.fill(hm, (byte) 0); return false; }
        if (baseDirty) {                                   // resting drops change rarely: kept in their own map
            java.util.Arrays.fill(base, (byte) 0);
            for (int i = 0; i < nt; i++) { stampTrail(i); }
            for (int i = 0; i < n; i++) if (!mv[i]) drop(base, x[i], y[i], r[i], 0f);
            baseDirty = false; nPend = 0; nEr = 0;
        } else {
            for (int e = 0; e < nEr; e++) {                // clear what left, then redraw the neighbours it overlapped
                float ex = ers[e * 3], ey = ers[e * 3 + 1], er = ers[e * 3 + 2] + 1.5f;
                int x0 = Math.max(0, (int) ((ex - er) / TEX)), x1 = Math.min(TW - 1, (int) ((ex + er) / TEX));
                int y0 = Math.max(0, (int) ((ey - er) / TEX)), y1 = Math.min(TH - 1, (int) ((ey + er) / TEX));
                if (x0 <= x1) for (int ty = y0; ty <= y1; ty++) java.util.Arrays.fill(base, ty * TW + x0, ty * TW + x1 + 1, (byte) 0);
                for (int i = 0; i < nt; i++) {
                    if (!ts[i]) continue;
                    float rr = tw[i] + er + Math.max(Math.abs(tx1[i] - tx0[i]), Math.abs(ty1[i] - ty0[i]));
                    if (Math.abs(tx0[i] - ex) < rr && Math.abs(ty0[i] - ey) < rr) stampTrail(i);
                }
                for (int i = 0; i < n; i++) {
                    if (mv[i]) continue;
                    float rr = r[i] + er;
                    if (Math.abs(x[i] - ex) < rr && Math.abs(y[i] - ey) < rr) drop(base, x[i], y[i], r[i], 0f);
                }
            }
            nEr = 0;
            for (int q = 0; q < nPend; q++) drop(base, pend[q * 3], pend[q * 3 + 1], pend[q * 3 + 2], 0f);
            nPend = 0;
        }
        boolean nb = false;
        for (int i = 0; i < nt; i++) if (!ts[i]) { stampTrail(i); nb = true; }
        if (nb) for (int i = 0; i < n; i++) if (!mv[i]) { /* drops sit over streaks: redraw the ones a new streak touched */
            for (int q = 0; q < nt; q++) { if (tl[q] < 0.999f) continue; float rr = r[i] + tw[q] + 4f; if (Math.abs(x[i] - tx1[q]) < rr && Math.abs(y[i] - ty1[q]) < rr) { drop(base, x[i], y[i], r[i], 0f); break; } }
        }
        System.arraycopy(base, 0, hm, 0, hm.length);
        float a = Math.max(0f, Math.min(1f, (nowNs - k * STEP_NS) / (float) STEP_NS));   // drawn one step behind, interpolated
        for (int i = 0; i < n; i++) {
            if (!mv[i]) continue;
            float cx = mv[i] ? px[i] + (x[i] - px[i]) * a : x[i], cy = mv[i] ? py[i] + (y[i] - py[i]) * a : y[i];
            float stretch = mv[i] ? Math.min(0.55f, vy[i] / 160f) : 0f;
            drop(hm, cx, cy, r[i], stretch);
        }
        dirty = false;
        return true;
    }

    /** A drop as a spherical cap (contact angle ~75 degrees); a sliding one is drawn out into a teardrop above. */
    void drop(byte[] hm, float cx, float cy, float rr, float stretch) {
        float hc = rr * 0.5f;          // flat lens: drops on a vertical screen are low, not beads
        float top = rr * (1f + stretch * 1.6f);
        int x0 = Math.max(0, (int) ((cx - rr) / TEX) - 1), x1 = Math.min(TW - 1, (int) ((cx + rr) / TEX) + 1);
        int y0 = Math.max(0, (int) ((cy - top) / TEX) - 1), y1 = Math.min(TH - 1, (int) ((cy + rr) / TEX) + 1);
        float inv = 1f / rr;
        for (int ty = y0; ty <= y1; ty++) {
            float dy = ((ty + 0.5f) * TEX - cy) * inv;
            float wq = 1f;
            if (dy < 0f) { dy /= (1f + stretch * 1.6f); wq = Math.max(0.3f, 1f + dy * stretch * 1.4f); }
            int row = ty * TW;
            for (int tx = x0; tx <= x1; tx++) {
                float dx = ((tx + 0.5f) * TEX - cx) * inv / wq;
                float d2 = dx * dx + dy * dy;
                if (d2 >= 1f) continue;
                float h = hc * SQ[(int) (d2 * 1024f)];
                int v = Math.min(255, (int) (h / HMAX * 255f + 0.5f));
                int o = row + tx;
                if (v > (hm[o] & 255)) hm[o] = (byte) v;
            }
        }
    }

    void stampTrail(int i) { ts[i] = true; seg(base, tx0[i], ty0[i], tx1[i], ty1[i], Math.max(0.6f, tw[i]), 0.32f); }
    void seg(byte[] hm, float ax, float ay, float bx, float by, float w, float th) {
        float sx = bx - ax, sy = by - ay, L2 = Math.max(1e-4f, sx * sx + sy * sy);
        int x0 = Math.max(0, (int) ((Math.min(ax, bx) - w) / TEX) - 1), x1 = Math.min(TW - 1, (int) ((Math.max(ax, bx) + w) / TEX) + 1);
        int y0 = Math.max(0, (int) ((Math.min(ay, by) - w) / TEX) - 1), y1 = Math.min(TH - 1, (int) ((Math.max(ay, by) + w) / TEX) + 1);
        float iw = 1f / w;
        for (int ty = y0; ty <= y1; ty++) {
            float py0 = (ty + 0.5f) * TEX;
            int row = ty * TW;
            for (int tx = x0; tx <= x1; tx++) {
                float px0 = (tx + 0.5f) * TEX;
                float t = Math.max(0f, Math.min(1f, ((px0 - ax) * sx + (py0 - ay) * sy) / L2));
                float dx = (px0 - ax - sx * t) * iw, dy = (py0 - ay - sy * t) * iw, d2 = dx * dx + dy * dy;
                if (d2 >= 1f) continue;
                int v = (int) (th * (1f - d2) / HMAX * 255f + 0.5f);
                int o = row + tx;
                if (v > (hm[o] & 255)) hm[o] = (byte) v;
            }
        }
    }
}
