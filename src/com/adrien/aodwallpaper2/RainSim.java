package com.adrien.aodwallpaper2;

import java.util.Random;

/**
 * v91 rain physics, pure Java (no Android classes: also run and rendered on a desktop JVM for testing).
 * Units: dp and seconds. The world (clock digits, notifications, icons, widgets) is a solid test, hit(x, y).
 *
 * Drops:   real size mix (Marshall-Palmer: many small, few big) with terminal velocities from their diameter, so
 *          drizzle drifts and big drops fall fast; streak length = speed x a fixed exposure (the same look at any refresh rate).
 * Weather: one clock shared by the lock screen and the home screen (uptime), so wind gusts, rain sheets and the
 *          breathing of the intensity line up when you unlock.
 * Water:   a hit splashes (secondary droplets, crown, mist puff by size) and can leave a bead on the top edge; beads merge,
 *          overflow down the front face as rivulets that leave a wet trail, hang under the bottom edge, grow and drip onto
 *          what's below (where they splash again).
 * Touch:   a finger is an umbrella (drops splash on it, rain parts around it) and a wiper (clears the water it crosses).
 * Fade:    amp ramps spawning up when the rain starts and down when it stops; what's already falling lands, beads dry.
 */
final class RainSim {
    interface World {
        boolean hit(float x, float y);
        /** v94: the surfaces with a stable key: keys[i] and rects[4i..] = left, top, width, height. Returns the count. */
        default int surfaces(long[] keys, float[] rects) { return 0; }
    }
    /** Drawn sizes (dp), shared by the phone renderer and the desktop test: few small specks, real-looking drops. */
    static float beadR(float m) { return 2.0f + m * 1.5f; }
    static float runR(float m) { return 1.7f + m * 1.25f; }
    static float dripR(float m) { return 1.4f + m * 0.85f; }

    final float W, H;
    final World world;
    final Random R;
    static final float EXPO = 0.017f, G = 1100f;

    // drops (front, mid depth)
    static final int MD = 1400;
    int nD; final float[] dX = new float[MD], dY = new float[MD], dV = new float[MD], dVX = new float[MD], dD = new float[MD], dZ = new float[MD];
    final boolean[] dPass = new boolean[MD];
    // splash droplets
    static final int MP = 900;
    int nP; final float[] pX = new float[MP], pY = new float[MP], pVX = new float[MP], pVY = new float[MP], pL = new float[MP], pS = new float[MP];
    // crowns (type 0) and mist puffs (type 1)
    static final int MC = 160;
    int nC; final float[] cX = new float[MC], cY = new float[MC], cL = new float[MC], cS = new float[MC]; final byte[] cT = new byte[MC];
    // beads: sitting on a top edge (bH < 0) or hanging under a bottom edge (bH = time hanging)
    static final int MB = 180;
    int nB; final float[] bX = new float[MB], bY = new float[MB], bM = new float[MB], bH = new float[MB], bDir = new float[MB];
    final long[] bK = new long[MB]; final float[] bR = new float[MB * 4];   // v94: the surface it's on, and its rect when last seen
    // rivulets running down a face
    static final int MR = 60;
    int nR; final float[] rX = new float[MR], rY = new float[MR], rM = new float[MR], rV = new float[MR], rGo = new float[MR], rPh = new float[MR], rLX = new float[MR], rLY = new float[MR];
    final long[] rK = new long[MR]; final float[] rR = new float[MR * 4];
    // wet trail segments left by rivulets
    static final int MS = 700;
    int nS; final float[] sX0 = new float[MS], sY0 = new float[MS], sX1 = new float[MS], sY1 = new float[MS], sL = new float[MS], sW = new float[MS];
    final long[] sK = new long[MS]; final float[] sR = new float[MS * 4];
    // drips falling from a hanging bead
    static final int MF = 80;
    int nF; final float[] fX = new float[MF], fY = new float[MF], fV = new float[MF], fM = new float[MF];
    // near drops: big, out of focus, close to the lens
    static final int MN = 60;
    int nN; final float[] nX = new float[MN], nY = new float[MN], nV = new float[MN], nVX = new float[MN];
    // far rain (CPU fallback when the GPU layer isn't available)
    static final int MA = 900;
    int nA; final float[] aX = new float[MA], aY = new float[MA], aV = new float[MA], aVX = new float[MA];
    boolean cpuFar = true;

    float amp, ampTo = 1f;            // spawning strength 0..1 (fade in / out)
    float stopT;                      // seconds since stopping
    float wind, inten, accD, accN, accA, accRun;
    float tg;                         // shared clock (s)
    // finger (dp; x < 0 = none)
    float fx = -1, fy, fpx = -1, fpy; boolean fdown;
    static final float UMB = 30f;
    // dry spots from wiping: runners don't start there for a moment
    static final int MW = 24;
    int nW; final float[] wX = new float[MW], wY = new float[MW], wL = new float[MW];

    boolean ledges = true;      // v95: false = the water lives on the glass (Glass), nothing collects on the UI
    RainSim(float w, float h, World world, long seed) { W = w; H = h; this.world = world; R = new Random(seed); }
    float rnd() { return R.nextFloat(); }

    // ================================================================ weather (shared clock)
    /** Occasional gusts: smooth bumps, ~1 every 10-20 s. */
    static float gustEnv(float t) {
        double s = Math.sin(0.11 * t + 0.6 * Math.sin(0.037 * t)) * 0.5 + Math.sin(0.067 * t + 1.3) * 0.5;
        return (float) Math.pow(Math.max(0, s), 5);
    }
    /** Wind in dp/s of sideways drift per unit drop speed factor: base setting, slow swing, gusts in the wind's direction. */
    static float windAt(float t, int base) {
        float sgn = base < 0 ? -1f : 1f;
        return base * (1 + 0.30f * (float) Math.sin(t * 0.37f) + 0.18f * (float) Math.sin(t * 1.13f + 1.7f)) + 4 * (float) Math.sin(t * 0.23f) + sgn * 22f * gustEnv(t);
    }
    /** Intensity factor: breathes slowly between drizzle-ish and bursts; gusts bring bursts. */
    static float intenAt(float t) {
        return 0.80f + 0.16f * (float) Math.sin(t * 0.083f + 0.4f) + 0.10f * (float) Math.sin(t * 0.29f + 2.1f) + 0.40f * gustEnv(t);
    }
    /** Rain sheets: denser bands that sweep across with the wind. 0.45..1. */
    float sheet(float x, float t) {
        float dir = wind < 0 ? -1f : 1f;
        float b = 0.5f + 0.5f * (float) Math.sin((x - dir * 70f * t) / 85f + 0.7f * (float) Math.sin(t * 0.21f));
        return 0.45f + 0.55f * b * b;
    }

    // ================================================================ drop sizes
    /** Diameter in mm from an exponential size spectrum (rain rate rr mm/h), visible drops only. */
    float diameter(float rr) {
        float lam = 4.1f * (float) Math.pow(Math.max(0.3f, rr), -0.21f);
        float d = 0.45f + (float) (-Math.log(1e-6 + rnd()) / lam);
        return Math.min(4.6f, d);
    }
    /** Terminal velocity in m/s (Atlas et al.). */
    static float vTerm(float d) { return Math.max(1.2f, 9.65f - 10.3f * (float) Math.exp(-0.6f * d)); }

    // ================================================================ step
    /**
     * I 5..100 intensity setting, baseWind -50..50, t shared clock in seconds, dt frame step.
     */
    void step(float dt, int I, int baseWind, float t) {
        tg = t;
        if (ampTo > amp) amp = Math.min(ampTo, amp + dt / 2.2f);                       // ~2 s ramp up
        else if (ampTo < amp) amp = Math.max(ampTo, amp - dt * amp * 1.6f - dt * 0.05f); // eased ramp down
        if (ampTo <= 0f) stopT += dt; else stopT = 0f;
        wind = windAt(t, baseWind);
        inten = intenAt(t);
        float rr = 0.3f + 0.25f * I;
        float rate = (52 + I * 4.0f) * amp * inten * (H / 900f);      // v95: more visible when light
        float vx = wind * 3f;

        // ---- spawn
        accD += rate * dt;
        while (accD >= 1f) {
            accD -= 1f;
            if (nD >= MD) break;
            float x = rnd() * (W + 160) - 80 - vx * 0.35f;
            if (rnd() > sheet(x, t)) continue;
            int i = nD++;
            float d = diameter(rr), z = 0.45f + rnd() * 0.55f;
            dD[i] = d; dZ[i] = z;
            dV[i] = vTerm(d) * 170f * (0.55f + 0.45f * z);
            dVX[i] = vx * (0.55f + 0.45f * z) * (dV[i] / 1100f);
            dX[i] = x; dY[i] = -20 - rnd() * 40; dPass[i] = false;
        }
        accN += (0.5f + I * 0.045f) * amp * inten * dt;
        while (accN >= 1f) { accN -= 1f; if (nN >= MN) break; int i = nN++; nX[i] = rnd() * (W + 160) - 80 - vx * 0.5f; nY[i] = -100; nV[i] = 1500 + rnd() * 450; nVX[i] = vx * 1.4f; }
        if (cpuFar) {
            accA += (40 + I * 5) * amp * inten * (H / 900f) * dt;
            while (accA >= 1f) { accA -= 1f; if (nA >= MA) break; int i = nA++; aX[i] = rnd() * (W + 120) - 60 - vx * 0.6f; aY[i] = -20 - rnd() * 40; aV[i] = 380 + rnd() * 220; aVX[i] = vx * 0.5f; }
        }
        // drops landing straight on a face (front of the clock, a widget): they run down it
        accRun += ledges ? (0.6f + I * 0.035f) * amp * inten * dt : 0f;
        while (accRun >= 1f) {
            accRun -= 1f;
            for (int k = 0; k < 24; k++) {
                float x = rnd() * W, y = rnd() * H;
                if (world.hit(x, y) && world.hit(x, y - 3) && !dry(x, y)) { addRunner(x, y, 0.9f + rnd() * 1.4f); break; }
            }
        }

        // ---- drops
        int n = 0;
        for (int i = 0; i < nD; i++) {
            float x0 = dX[i], y0 = dY[i], ddx = dVX[i] * dt, ddy = dV[i] * dt;
            dX[i] += ddx; dY[i] += ddy;
            if (dY[i] > H + 40) continue;
            // umbrella
            if (fx >= 0 && hitsUmbrella(dX[i], dY[i])) {
                float ux = dX[i], uy = umbTop(ux);
                splash(ux, uy, dD[i], dZ[i], I, false);
                continue;
            }
            float h = -1;
            for (int s = 1; s <= 5; s++) {
                float tt = s / 5f; boolean hh = world.hit(x0 + ddx * tt, y0 + ddy * tt);
                if (!hh) dPass[i] = false;
                else if (!dPass[i]) { if (rnd() < 0.8f) { h = tt; break; } dPass[i] = true; }   // v97: most drops land (was 50%)
            }
            if (h >= 0) {
                float hx = x0 + ddx * (h - 0.2f), hy = surfY(hx, Math.max(0, y0 + ddy * (h - 0.2f)));
                splash(hx, hy, dD[i], dZ[i], I, true);
                continue;
            }
            copyD(i, n++);
        }
        nD = n;

        // ---- near / far
        n = 0;
        for (int i = 0; i < nN; i++) { nX[i] += nVX[i] * dt; nY[i] += nV[i] * dt; if (nY[i] < H + 120) { nX[n] = nX[i]; nY[n] = nY[i]; nV[n] = nV[i]; nVX[n] = nVX[i]; n++; } }
        nN = n;
        n = 0;
        for (int i = 0; i < nA; i++) { aVX[i] = vx * 0.5f; aX[i] += aVX[i] * dt; aY[i] += aV[i] * dt; if (aY[i] < H + 30) { aX[n] = aX[i]; aY[n] = aY[i]; aV[n] = aV[i]; aVX[n] = aVX[i]; n++; } }
        nA = n;

        // ---- splash droplets
        n = 0;
        for (int i = 0; i < nP; i++) {
            pL[i] -= dt; if (pL[i] <= 0) continue;
            pVY[i] += G * dt; pX[i] += pVX[i] * dt; pY[i] += pVY[i] * dt;
            if (pVY[i] > 0 && world.hit(pX[i], pY[i])) continue;
            pX[n] = pX[i]; pY[n] = pY[i]; pVX[n] = pVX[i]; pVY[n] = pVY[i]; pL[n] = pL[i]; pS[n] = pS[i]; n++;
        }
        nP = n;
        n = 0;
        for (int i = 0; i < nC; i++) {
            cL[i] += dt;
            if (cL[i] < (cT[i] == 0 ? 0.12f : 0.55f)) { cX[n] = cX[i]; cY[n] = cY[i]; cL[n] = cL[i]; cS[n] = cS[i]; cT[n] = cT[i]; n++; }
        }
        nC = n;

        stepBeads(dt);
        stepRunners(dt);
        stepDrips(dt, I);
        // trail segments fade
        n = 0;
        for (int i = 0; i < nS; i++) {
            sL[i] -= dt * (ampTo <= 0 ? 1.6f : 0.75f);
            if (sL[i] <= 0) continue;
            sX0[n] = sX0[i]; sY0[n] = sY0[i]; sX1[n] = sX1[i]; sY1[n] = sY1[i]; sL[n] = sL[i]; sW[n] = sW[i]; sK[n] = sK[i]; System.arraycopy(sR, i * 4, sR, n * 4, 4); n++;
        }
        nS = n;
        n = 0;
        for (int i = 0; i < nW; i++) { wL[i] -= dt; if (wL[i] > 0) { wX[n] = wX[i]; wY[n] = wY[i]; wL[n] = wL[i]; n++; } }
        nW = n;
        fpx = fx; fpy = fy;
    }

    void copyD(int i, int n) {
        if (i == n) return;
        dX[n] = dX[i]; dY[n] = dY[i]; dV[n] = dV[i]; dVX[n] = dVX[i]; dD[n] = dD[i]; dZ[n] = dZ[i]; dPass[n] = dPass[i];
    }
    float surfY(float x, float y) { for (int k = 0; k < 14 && !world.hit(x, y + 1); k++) y += 1; return y; }

    // ---- umbrella: a disc just above the fingertip
    boolean hitsUmbrella(float x, float y) {
        float cx = fx, cy = fy - 8f, dx = x - cx, dy = y - cy;
        return dy < 4f && dx * dx + dy * dy < UMB * UMB;
    }
    float umbTop(float x) { float dx = Math.max(-UMB, Math.min(UMB, x - fx)); return fy - 8f - (float) Math.sqrt(Math.max(0, UMB * UMB - dx * dx)); }

    // ---- splashes
    void splash(float x, float y, float d, float z, int I, boolean surface) {
        float sz = Math.min(1f, d / 3f);
        // v97: a visible ricochet: more droplets, thrown higher, living longer, plus a short flash on the surface
        int k = 2 + (int) ((2.6f + d * 3.4f) * (0.45f + z * 0.55f) * (0.7f + rnd() * 0.6f));
        for (int i = 0; i < k && nP < MP; i++) {
            float a = (float) (-Math.PI + 0.25 + rnd() * (Math.PI - 0.5)), s = (75 + rnd() * 190) * (float) Math.sqrt(d) * (0.65f + z * 0.5f) * (0.8f + I / 240f);
            int j = nP++;
            pX[j] = x; pY[j] = y - 0.5f; pVX[j] = (float) Math.cos(a) * s; pVY[j] = (float) Math.sin(a) * s;
            pL[j] = 0.20f + rnd() * 0.28f; pS[j] = 0.7f + sz * 1.1f * rnd();
        }
        if (surface && nC < MC) { int j = nC++; cX[j] = x; cY[j] = y; cL[j] = 0f; cS[j] = 2.2f + d * 1.6f; cT[j] = 0; }
        if (ledges && surface && d > 0.9f && ampTo > 0 && rnd() < 0.30f) addBead(x, y, 0.35f + d * 0.30f);
    }

    // ---- beads on top edges
    void addBead(float x, float y, float m) {
        float rr = beadR(m);
        for (int j = 0; j < nB; j++) if (bH[j] < 0 && Math.abs(bX[j] - x) < (beadR(bM[j]) + rr) * 0.75f && Math.abs(bY[j] - y) < 3f) { bM[j] = Math.min(4.5f, bM[j] + m); return; }
        if (nB >= MB) return;
        int j = nB++;
        bX[j] = x; bY[j] = y; bM[j] = m; bH[j] = -1; bDir[j] = rnd() < 0.5f ? -1f : 1f; bK[j] = 0;
    }
    void stepBeads(float dt) {
        int n = 0;
        for (int j = 0; j < nB; j++) {
            if (ampTo <= 0) bM[j] -= dt * 0.7f;                 // drying when the rain has stopped
            if (bM[j] < 0.15f) continue;
            if (wiped(bX[j], bY[j])) continue;
            if (bH[j] < 0) {
                // sits on a top edge: needs support just below
                if (!world.hit(bX[j], bY[j] + 1.5f)) {
                    if (world.hit(bX[j], bY[j] + 5f)) bY[j] += 1f;     // the surface moved a little: follow
                    else { bH[j] = 0; }                                // nothing under it: it hangs (it's over an edge)
                } else if (world.hit(bX[j], bY[j] - 1f)) {
                    bY[j] -= 1f;                                       // inside the shape (a page moved): pop up
                } else if (bM[j] > 3.0f) {
                    // overflow: part of it runs down the front face
                    addRunner(bX[j], bY[j] + 3f, bM[j] * 0.55f);
                    bM[j] *= 0.45f;
                } else if (bM[j] > 1.3f && rnd() < dt * (0.5f + bM[j] * 0.3f)) {
                    float nx = bX[j] + bDir[j] * 1.2f;                // creep towards an edge
                    if (!world.hit(nx, bY[j] - 1f)) bX[j] = nx;
                    if (!world.hit(bX[j], bY[j] + 1.5f)) {               // went over the side edge: it runs down the side
                        addRunner(bX[j] - bDir[j] * 1.5f, bY[j] + 2f, bM[j]);
                        continue;
                    }
                }
            } else {
                // hangs under a bottom edge: grows, then lets go
                bH[j] += dt * (0.45f + bM[j] * 0.25f);
                if (world.hit(bX[j], bY[j] + 1f)) { bH[j] = -1; }  // something came under it
                else if (!world.hit(bX[j], bY[j] - 1.5f) && !world.hit(bX[j], bY[j] - 3.5f)) {   // its edge went away: it falls now
                    if (nF < MF) { int f = nF++; fX[f] = bX[j]; fY[f] = bY[j] + 1f; fV[f] = 30; fM[f] = bM[j]; }
                    continue;
                }
                else if (bH[j] > 0.75f + bM[j] * 0.2f) {
                    if (nF < MF) { int f = nF++; fX[f] = bX[j]; fY[f] = bY[j] + 1.5f + bM[j] * 0.8f; fV[f] = 30; fM[f] = bM[j]; }
                    continue;
                }
            }
            bX[n] = bX[j]; bY[n] = bY[j]; bM[n] = bM[j]; bH[n] = bH[j]; bDir[n] = bDir[j]; bK[n] = bK[j]; System.arraycopy(bR, j * 4, bR, n * 4, 4); n++;
        }
        nB = n;
    }
    /** Hanging bead under the shape at (x, y): find the bottom edge below and hang there. */
    void hangAt(float x, float y, float m) {
        if (nB >= MB) return;
        int j = nB++;
        bX[j] = x; bY[j] = y; bM[j] = Math.min(4.5f, m); bH[j] = 0; bDir[j] = 1; bK[j] = 0;
    }

    // ---- rivulets on faces
    void addRunner(float x, float y, float m) {
        if (nR >= MR || !world.hit(x, y)) return;
        int j = nR++;
        rX[j] = x; rY[j] = y; rM[j] = Math.min(4f, m); rV[j] = 0; rGo[j] = rnd() * 0.3f; rPh[j] = rnd() * 6.28f; rLX[j] = x; rLY[j] = y; rK[j] = 0;
    }
    void stepRunners(float dt) {
        int n = 0;
        for (int j = 0; j < nR; j++) {
            if (ampTo <= 0) rM[j] -= dt * 0.35f;
            if (rM[j] < 0.25f || wiped(rX[j], rY[j])) continue;
            // stick-slip: short pauses, then a run whose speed grows with the drop's mass
            rGo[j] -= dt;
            if (rGo[j] <= 0) { rGo[j] = 0.08f + rnd() * 0.45f; rV[j] = rnd() < 0.22f ? 0f : (16f + rM[j] * (12f + rnd() * 26f)); }
            float ny = rY[j] + rV[j] * dt, nx = rX[j] + (float) Math.sin(ny * 0.09f + rPh[j]) * 5f * dt + wind * 0.02f * dt;
            if (!world.hit(nx, rY[j])) nx = rX[j];
            if (world.hit(nx, ny)) { rX[j] = nx; rY[j] = ny; rM[j] -= rV[j] * dt * 0.0016f; }
            else {
                // reached the bottom of the face: hang under the edge
                float by = rY[j];
                for (int k = 0; k < 8 && world.hit(nx, by + 0.5f); k++) by += 0.5f;
                hangAt(nx, by, rM[j]);
                trail(j, nx, by);
                continue;
            }
            float dx = rX[j] - rLX[j], dy = rY[j] - rLY[j];
            if (dx * dx + dy * dy > 9f) trail(j, rX[j], rY[j]);
            rX[n] = rX[j]; rY[n] = rY[j]; rM[n] = rM[j]; rV[n] = rV[j]; rGo[n] = rGo[j]; rPh[n] = rPh[j]; rLX[n] = rLX[j]; rLY[n] = rLY[j]; rK[n] = rK[j]; System.arraycopy(rR, j * 4, rR, n * 4, 4); n++;
        }
        nR = n;
    }
    void trail(int j, float x, float y) {
        if (nS < MS) {
            int s = nS++; sX0[s] = rLX[j]; sY0[s] = rLY[j]; sX1[s] = x; sY1[s] = y; sL[s] = 1f; sW[s] = runR(rM[j]) * 0.85f;
            sK[s] = rK[j]; System.arraycopy(rR, j * 4, sR, s * 4, 4);       // the trail is on the runner's surface
        }
        rLX[j] = x; rLY[j] = y;
    }

    // ---- drips
    void stepDrips(float dt, int I) {
        int n = 0;
        for (int i = 0; i < nF; i++) {
            fV[i] += G * dt; float y0 = fY[i]; fY[i] += fV[i] * dt;
            if (fY[i] > H + 10) continue;
            if (fx >= 0 && hitsUmbrella(fX[i], fY[i])) { splash(fX[i], umbTop(fX[i]), 0.9f + fM[i] * 0.3f, 0.8f, I, false); continue; }
            if (world.hit(fX[i], fY[i]) || world.hit(fX[i], (fY[i] + y0) / 2)) {
                float sy = surfY(fX[i], y0);
                splash(fX[i], sy, 0.8f + fM[i] * 0.35f, 0.8f, 40, false);
                addBead(fX[i], sy, fM[i] * 0.5f);                    // the water carries on down the UI
                continue;
            }
            fX[n] = fX[i]; fY[n] = fY[i]; fV[n] = fV[i]; fM[n] = fM[i]; n++;
        }
        nF = n;
    }

    // ================================================================ touch
    /** Finger position in dp (down = touching). Moving with it down wipes water along the path. */
    void finger(boolean down, float x, float y) {
        if (!down) { fdown = false; fx = -1; return; }
        if (fdown && fx >= 0) wipeSeg(fx, fy, x, y);
        fdown = true; fx = x; fy = y;
    }
    void wipeSeg(float x0, float y0, float x1, float y1) {
        float len = (float) Math.hypot(x1 - x0, y1 - y0);
        int steps = Math.max(1, (int) (len / 8f));
        for (int k = 0; k <= steps && nW < MW; k++) {
            float t = k / (float) steps, x = x0 + (x1 - x0) * t, y = y0 + (y1 - y0) * t;
            boolean near = false;
            for (int i = 0; i < nW; i++) if (Math.abs(wX[i] - x) < 6 && Math.abs(wY[i] - y) < 6) { wL[i] = 2f; near = true; break; }
            if (!near) { int i = nW++; wX[i] = x; wY[i] = y; wL[i] = 2f; }
        }
        // clear trails crossed by the finger
        for (int s = 0; s < nS; s++) if (distSeg(sX0[s], sY0[s], sX1[s], sY1[s], x0, y0, x1, y1) < 14f) sL[s] = Math.min(sL[s], 0.05f);
    }
    boolean wiped(float x, float y) {
        if (!fdown) return false;
        float dx = x - fx, dy = y - fy;
        if (dx * dx + dy * dy < 16 * 16) return true;
        if (fpx >= 0 && distSeg(fpx, fpy, fx, fy, x, y, x, y) < 16f) return true;
        return false;
    }
    boolean dry(float x, float y) { for (int i = 0; i < nW; i++) { float dx = x - wX[i], dy = y - wY[i]; if (dx * dx + dy * dy < 22 * 22) return true; } return false; }
    static float distSeg(float ax, float ay, float bx, float by, float px, float py, float qx, float qy) {
        float mx = (px + qx) / 2, my = (py + qy) / 2;
        float vx = bx - ax, vy = by - ay, l2 = vx * vx + vy * vy;
        float t = l2 <= 1e-4f ? 0 : Math.max(0, Math.min(1, ((mx - ax) * vx + (my - ay) * vy) / l2));
        float cx = ax + vx * t - mx, cy = ay + vy * t - my;
        return (float) Math.sqrt(cx * cx + cy * cy);
    }

    // ================================================================ layout changes
    /**
     * v93: the UI moved (page swipe, unlock zoom, a widget resized): water that lost the surface it sat on, or that
     * the surface moved into, is gone at once instead of floating where the old layout was. Trails were painted on
     * the old layout: cleared.
     */
    void relayout() {
        int n = 0;
        for (int j = 0; j < nB; j++) {
            boolean keep;
            if (bH[j] < 0) keep = (world.hit(bX[j], bY[j] + 1.5f) || world.hit(bX[j], bY[j] + 3.5f)) && !world.hit(bX[j], bY[j] - 1.5f);
            else keep = !world.hit(bX[j], bY[j] + 1f) && (world.hit(bX[j], bY[j] - 1.5f) || world.hit(bX[j], bY[j] - 3.5f));
            if (!keep) continue;
            bX[n] = bX[j]; bY[n] = bY[j]; bM[n] = bM[j]; bH[n] = bH[j]; bDir[n] = bDir[j]; bK[n] = bK[j]; System.arraycopy(bR, j * 4, bR, n * 4, 4); n++;
        }
        nB = n;
        n = 0;
        for (int j = 0; j < nR; j++) {
            if (!world.hit(rX[j], rY[j])) continue;
            rX[n] = rX[j]; rY[n] = rY[j]; rM[n] = rM[j]; rV[n] = rV[j]; rGo[n] = rGo[j]; rPh[n] = rPh[j]; rLX[n] = rLX[j]; rLY[n] = rLY[j]; rK[n] = rK[j]; System.arraycopy(rR, j * 4, rR, n * 4, 4); n++;
        }
        nR = n;
        n = 0;
        for (int i = 0; i < nS; i++) {
            if (!world.hit((sX0[i] + sX1[i]) * 0.5f, (sY0[i] + sY1[i]) * 0.5f)) continue;
            sX0[n] = sX0[i]; sY0[n] = sY0[i]; sX1[n] = sX1[i]; sY1[n] = sY1[i]; sL[n] = sL[i]; sW[n] = sW[i]; sK[n] = sK[i]; System.arraycopy(sR, i * 4, sR, n * 4, 4); n++;
        }
        nS = n;
    }

    // ================================================================ v94: water moves with its surface
    static final int MK = 512;
    final long[] SK = new long[MK]; final float[] SRC = new float[MK * 4]; int nSK;
    final int[] HT = new int[1024];                         // open-addressing key -> index + 1
    int slot(long k) { return (int) ((k ^ (k >>> 29) ^ (k >>> 13)) * 0x9E3779B1L >>> 22) & 1023; }
    int find(long k) {
        if (k == 0) return -1;
        for (int h = slot(k), n = 0; n < 1024; n++, h = (h + 1) & 1023) { int v = HT[h]; if (v == 0) return -1; if (SK[v - 1] == k) return v - 1; }
        return -1;
    }
    /** Surface under (x, y + dy), topmost first, or 0. */
    long keyAt(float x, float y) {
        for (int i = nSK - 1; i >= 0; i--) { int o = i * 4; if (x >= SRC[o] && x <= SRC[o] + SRC[o + 2] && y >= SRC[o + 1] && y <= SRC[o + 1] + SRC[o + 3]) return SK[i]; }
        return 0;
    }
    /**
     * Call after the surfaces were re-read: each bead, rivulet and trail is moved (and scaled) with the surface it sits
     * on, so water follows a sliding page, a quick-settings tile or a zooming folder in the same frame.
     */
    void follow() {
        nSK = Math.min(MK, world.surfaces(SK, SRC));
        java.util.Arrays.fill(HT, 0);
        for (int i = 0; i < nSK; i++) { if (SK[i] == 0) continue; int h = slot(SK[i]); while (HT[h] != 0) h = (h + 1) & 1023; HT[h] = i + 1; }
        for (int j = 0; j < nB; j++) bK[j] = anchor(bK, bR, j, bX, bY, null, null, bH[j] < 0 ? 2.5f : -2.5f);
        for (int j = 0; j < nR; j++) rK[j] = anchor(rK, rR, j, rX, rY, rLX, rLY, 0f);
        for (int j = 0; j < nS; j++) sK[j] = anchor(sK, sR, j, sX0, sY0, sX1, sY1, 0f);
    }
    long anchor(long[] K, float[] RR, int j, float[] X, float[] Y, float[] X2, float[] Y2, float probe) {
        long k = K[j];
        int i = find(k);
        if (i < 0) {                                         // new, or its surface is gone: find the one it's on now
            k = keyAt(X[j], Y[j] + probe);
            i = find(k);
            if (i >= 0) System.arraycopy(SRC, i * 4, RR, j * 4, 4);
            return i >= 0 ? k : 0;
        }
        int o = j * 4, q = i * 4;
        float ow = RR[o + 2], oh = RR[o + 3];
        float sx = ow > 0.5f ? SRC[q + 2] / ow : 1f, sy = oh > 0.5f ? SRC[q + 3] / oh : 1f;
        if (SRC[q] != RR[o] || SRC[q + 1] != RR[o + 1] || sx != 1f || sy != 1f) {
            X[j] = SRC[q] + (X[j] - RR[o]) * sx; Y[j] = SRC[q + 1] + (Y[j] - RR[o + 1]) * sy;
            if (X2 != null) { X2[j] = SRC[q] + (X2[j] - RR[o]) * sx; Y2[j] = SRC[q + 1] + (Y2[j] - RR[o + 1]) * sy; }
            System.arraycopy(SRC, q, RR, o, 4);
        }
        return k;
    }
    /** Coming back to a screen: the water from the last visit belongs to the layout it was on. */
    void clearWater() { nB = 0; nR = 0; nS = 0; nF = 0; nP = 0; nC = 0; }

    // ================================================================ fill / state
    /** Sky full at once (coming back to the screen while it's raining): steady-state drops, no water yet. */
    void prefill(int I, float t) {
        amp = ampTo = 1f; stopT = 0;
        wind = windAt(t, 0); inten = intenAt(t);
        float rr = 0.3f + 0.25f * I, vx = 0;
        int n = (int) ((52 + I * 4.0f) * inten * (H / 900f) * (H / 900f) * 1.0f);
        for (int k = 0; k < n && nD < MD; k++) {
            int i = nD++;
            float d = diameter(rr), z = 0.45f + rnd() * 0.55f;
            dD[i] = d; dZ[i] = z; dV[i] = vTerm(d) * 170f * (0.55f + 0.45f * z); dVX[i] = vx;
            dX[i] = rnd() * W; dY[i] = rnd() * H; dPass[i] = true;
        }
        if (cpuFar) {
            int m = (int) ((40 + I * 5) * (H / 530f));
            for (int k = 0; k < m && nA < MA; k++) { int i = nA++; aX[i] = rnd() * W; aY[i] = rnd() * H; aV[i] = 380 + rnd() * 220; aVX[i] = 0; }
        }
    }
    /** Everything has landed and dried after a stop. */
    boolean drained() {
        return amp < 0.02f && nD == 0 && nP == 0 && nF == 0 && nN == 0 && nA == 0 && nR == 0 && nB == 0 && nC == 0 && nS == 0 || stopT > 6f;
    }

    // ================================================================ AOD: a lone drop sliding down the clock now and then
    float aodWait = 4f;
    /** Steps only runners / hanging beads / drips; returns true while something is moving (keep drawing). */
    boolean aodStep(float dt, float elapsed, float x0, float y0, float x1, float y1) {
        ampTo = 1f; amp = 1f;
        aodWait -= elapsed;
        if (aodWait <= 0 && nR == 0 && nB == 0 && nF == 0) {
            aodWait = 10f + rnd() * 9f;
            for (int k = 0; k < 40; k++) {
                float x = x0 + rnd() * (x1 - x0), y = y0 + rnd() * (y1 - y0) * 0.45f;
                if (world.hit(x, y) && world.hit(x, y - 3)) { addRunner(x, y, 1.6f + rnd() * 1.2f); break; }
            }
        }
        stepRunners(dt);
        stepBeads(dt);
        int n = 0;
        for (int i = 0; i < nF; i++) { fV[i] += G * dt; fY[i] += fV[i] * dt; if (fY[i] < Math.min(H + 10, y1 + 140)) { fX[n] = fX[i]; fY[n] = fY[i]; fV[n] = fV[i]; fM[n] = fM[i]; n++; } }
        nF = n;
        n = 0;
        for (int i = 0; i < nS; i++) { sL[i] -= dt * 0.5f; if (sL[i] > 0) { sX0[n] = sX0[i]; sY0[n] = sY0[i]; sX1[n] = sX1[i]; sY1[n] = sY1[i]; sL[n] = sL[i]; sW[n] = sW[i]; sK[n] = sK[i]; System.arraycopy(sR, i * 4, sR, n * 4, 4); n++; } }
        nS = n;
        return nR > 0 || nB > 0 || nF > 0 || nS > 0;
    }
}
