package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.RectF;

/**
 * v138: the clock morphs (home -> AOD on lock, AOD -> home on unlock) blend two finished shapes instead of re-laying the
 * clock out from blended settings every frame.
 *
 * Both ends are laid out once (same digits, same variable font: the outlines are interpolatable), then each frame:
 *  - the SHAPE (weight, height, width, dot, width limit) is the two outlines blended at s, a progress that is clamped to
 *    0..1 and only moves forward - it can never overshoot, step, or go back;
 *  - the MOTION (position, size, the spring's bounce, the speed stretch) is one continuous transform on top: the group's
 *    box at s is mapped onto the box the spring asks for at u (which may overshoot).
 * No font objects are made during the animation, nothing is quantised, no limit can cross the clock, and nothing switches
 * in one frame. If the outlines can't be blended (other font mode), the two ends crossfade instead.
 */
final class ShapeMorph {
    final CosClock A = new CosClock(), B = new CosClock();
    private final float[] pa = new float[11], pb = new float[11];
    private int dk = -1, ck;
    boolean ok, interp;
    float hA, hB;
    /** per group (0 hours + dot, 1 minutes): centre x, top, width, height of each end. */
    private final float[] GA = new float[8], GB = new float[8];
    private final RectF r = new RectF(), q = new RectF();
    private final float[] fs = new float[4], fu = new float[4];
    final String name;
    ShapeMorph(String name) { this.name = name; }

    /** Lays out both ends if anything changed (digits, inputs, colours). Wallpaper thread. */
    boolean prepare(Context cx, int[] dg, float[] P0, float[] P1, int cT, int cB, int cR) {
        int d = dg[0] * 1000 + dg[1] * 100 + dg[2] * 10 + dg[3];
        int c = (cT * 31 + cB) * 31 + cR;
        if (ok && d == dk && c == ck && java.util.Arrays.equals(P0, pa) && java.util.Arrays.equals(P1, pb)) return true;
        long t0 = System.nanoTime();
        end(A, cx, dg, P0, cT, cB, cR); end(B, cx, dg, P1, cT, cB, cR);
        System.arraycopy(P0, 0, pa, 0, 11); System.arraycopy(P1, 0, pb, 0, 11); dk = d; ck = c;
        groups(A, GA); groups(B, GB);
        interp = true;
        for (int i = 0; i < 4; i++) if (!A.glyph[i].isInterpolatable(B.glyph[i])) { interp = false; break; }
        hA = P0[1]; hB = P1[1]; ok = true;
        Hook.log("wclock " + name + ": shapes ready (" + (interp ? "blend" : "crossfade") + ") in " + (System.nanoTime() - t0) / 1000 + " us");
        return true;
    }
    private static void end(CosClock c, Context cx, int[] dg, float[] P, int cT, int cB, int cR) {
        c.xs = P[8]; c.fitL = P[9]; c.fitW = P[10];
        c.build(cx, dg, Math.max(1, Math.min(1000, Math.round(P[0]))), Math.max(1, Math.min(1000, Math.round(P[1]))), P[2],
            Math.max(0f, Math.min(1f, P[3])), P[4], P[5], P[6], P[7], cT, cB, cR);
    }
    private void groups(CosClock c, float[] G) {
        r.setEmpty(); c.glyph[0].computeBounds(q, true); r.union(q); c.glyph[1].computeBounds(q, true); r.union(q);
        if (c.dotA() > 0f) r.union(c.dotRect());
        put(G, 0, r);
        r.setEmpty(); c.glyph[2].computeBounds(q, true); r.union(q); c.glyph[3].computeBounds(q, true); r.union(q);
        put(G, 4, r);
    }
    private static void put(float[] G, int o, RectF b) { G[o] = b.centerX(); G[o + 1] = b.top; G[o + 2] = Math.max(1f, b.width()); G[o + 3] = Math.max(1f, b.height()); }

    /** Group g's box at progress u (may be outside 0..1: the spring's overshoot), the B end moved by (dx, dy). */
    void frame(int g, float u, float dx, float dy, float[] o) {
        int k = g * 4;
        o[0] = CosClock.lerp(GA[k], GB[k] + dx, u); o[1] = CosClock.lerp(GA[k + 1], GB[k + 1] + dy, u);
        o[2] = Math.max(1f, CosClock.lerp(GA[k + 2], GB[k + 2], u)); o[3] = Math.max(1f, CosClock.lerp(GA[k + 3], GB[k + 3], u));
    }
    private void map(CosClock c, int g, float s, float u, float dx, float dy) {
        frame(g, s, 0f, 0f, fs); frame(g, u, dx, dy, fu);
        c.xf.setTranslate(-fs[0], -fs[1]);
        c.xf.postScale(fu[2] / fs[2], fu[3] / fs[3]);
        c.xf.postTranslate(fu[0], fu[1]);
        c.xfOn = true;
    }
    /** out = the shape at s, placed where the spring puts group g at u. False: not blendable (use the ends). */
    boolean pose(CosClock out, int g, float s, float u, float dx, float dy) {
        if (!ok || !interp) return false;
        if (!out.shapeFrom(A, B, s)) { interp = false; return false; }
        map(out, g, s, u, dx, dy);
        return true;
    }
    /** Crossfade fallback: end e (0 = A, 1 = B) placed where the spring puts group g at u. */
    CosClock poseEnd(int e, int g, float u, float dx, float dy) {
        CosClock c = e == 0 ? A : B;
        map(c, g, e, u, dx, dy);
        return c;
    }
    /** Group g's top / centre x at u (pivot of the speed stretch). */
    float top(int g, float u, float dy) { frame(g, u, 0f, dy, fu); return fu[1]; }
    float cx(int g, float u, float dx) { frame(g, u, dx, 0f, fu); return fu[0]; }
    void boundsOf(CosClock c, RectF out) { out.set(c.bounds); if (c.xfOn) c.xf.mapRect(out); }
}
