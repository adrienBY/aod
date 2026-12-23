package com.adrien.aodwallpaper2;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * v81: lock -> AOD the super-wallpaper way. One owner (the wallpaper surface, WallDim) draws the dim AND the AOD
 * clock on one timeline from the power press; Nothing's own clock view stays hidden until the AOD is up, then takes
 * over with a constant-coverage crossfade (same pose, same place, drawn by the same code). Scrims stay clear meanwhile.
 * Off: aodwp_wclock=0 (back to v80f).
 */
final class WallClock {
    static boolean on() { return Lucent.g("aodwp_wclock", 1) == 1 && CosClock.lockOn(); }

    private static final Object LOCK = new Object();
    private static final CosClock REC = new CosClock();
    static { REC.aodPose = true; }
    private static final Matrix TO_SCREEN = new Matrix(), BASE = new Matrix(), SI = new Matrix();
    private static float burnPx;
    static volatile boolean session, slept;
    static float burnNow() { int mod = CosClock.minuteOfDay(); return ((mod * 7) % 9 - 4) * burnPx; }

    /** Main thread, every clock frame: the session ends once the view is awake and fully out of doze again. */
    static void track(boolean awake, float dz) {
        if (!session) return;
        if (!awake) slept = true;
        else if (slept && dz <= 0.001f && phase == 0) { session = false; Hook.log("wclock: session over (awake)"); }
        if (SystemClock.uptimeMillis() - t0 > 600000 && awake) session = false;
    }
    /** How much of the 'stay where the wallpaper drew it' target to use (blends out during the wake). */
    static float pinWeight(boolean awake, float dz) {
        if (!session || Lucent.g("aodwp_wclock_pin", 0) != 1) return 0f;
        if (!awake || !slept) {
            if (phase != 0 || handDone == 0) return 1f;
            // v81i: after the handover glide from where the wallpaper drew it to Nothing's AOD layout (date above it)
            float u = (SystemClock.uptimeMillis() - handDone) / (float) Math.max(1, Lucent.g("aodwp_wclock_settle_ms", 350));
            if (u >= 1f) return 0f;
            u = Math.max(0f, u);
            return 1f - u * u * (3f - 2f * u);
        }
        return Math.max(0f, Math.min(1f, dz));
    }
    /** Screen target for pin(): undo Nothing's hidden AOD scale (91.2 % about (centre x, view top - 56)) on top of
     *  where the wallpaper drew the clock, with the current minute's burn-in drift. */
    static boolean target(View v, CosClock.St s, float dz, Matrix out) {
        float k0 = Lucent.g("aodwp_wclock_k", 1000) / 1000f;   // 1 = no extra scale (the 0.912 was the wallpaper zoom)
        float k = 1f - (1f - k0) * Math.max(0f, Math.min(1f, dz));
        float px = v.getResources().getDisplayMetrics().widthPixels / 2f;
        float py = s.pos[1] + Lucent.g("aodwp_wclock_py", -56);
        out.set(BASE);
        out.postTranslate(burnNow(), 0f);
        out.postScale(1f / k, 1f / k, px, py);
        return true;
    }
    private static float aMain = 0.86f, aRed = 0.86f, cx, cy;
    static volatile int phase;          // 0 none, 1 the wallpaper owns the clock, 2 crossfade to the view
    static volatile long t0, handAt;
    static volatile boolean locking;    // press -> wake: scrims stay clear
    private static int screenW, screenH;
    private static boolean loggedMap;
    private static OSpring bounce; private static int bK, bZ;

    /** Power press (main thread): lay out the AOD clock exactly like the view will, in screen space. */
    static void capture(final long at) {
        locking = true;
        try { probeAll(at); } catch (Throwable ignored) {}
        if (!on()) return;
        Scene.MAIN.post(new Runnable() { public void run() {
            try {
                View v = CosClock.lockView != null ? CosClock.lockView.get() : null;
                if (v == null) { Hook.log("wclock: no lock clock view yet"); return; }
                CosClock.St s = CosClock.st(v);
                float sm = s.small < 0f ? (CosClock.normal(v) ? 0f : 1f) : s.small;
                Matrix m = new Matrix();
                synchronized (LOCK) {
                    try { CosClock.uOverride = 0f; CosClock.pose(REC, v, CosClock.digits(v.getContext()), 1f, sm, s); }
                    finally { CosClock.uOverride = -1f; }   // v110: else, after an unlock from AOD, the AOD clock had the home pose
                    if (s.hasFollow && Lucent.g("aodwp_cos_clock_pin", 1) == 1) {
                        m.set(s.follow); m.preTranslate(s.pos[0], s.pos[1]);   // pose() just set pos to the lock-screen geometry
                    } else CosClock.screenMatrix(v, m);
                    BASE.set(m);
                    burnPx = v.getResources().getDisplayMetrics().density * Lucent.g("aodwp_cos_clock_burn", 10) / 10f;
                    m.postTranslate(burnNow(), 0f);
                    TO_SCREEN.set(m);
                    session = true; slept = false;
                    float a = Lucent.g("aodwp_cos_clock_aod_alpha", 220) / 255f;
                    aMain = a; aRed = a;
                    cx = REC.bounds.centerX(); cy = REC.bounds.centerY();
                    try {
                        android.view.WindowManager wm = (android.view.WindowManager) v.getContext().getSystemService(android.content.Context.WINDOW_SERVICE);
                        Rect r = wm.getMaximumWindowMetrics().getBounds();
                        screenW = r.width(); screenH = r.height();
                    } catch (Throwable t) {
                        android.util.DisplayMetrics dm = v.getResources().getDisplayMetrics(); screenW = dm.widthPixels; screenH = dm.heightPixels;
                    }
                    t0 = at; handAt = 0; handDone = 0; phase = 1;
                    lockMorph(v, m);
                }
                Hook.log("wclock: captured AOD clock " + REC.bounds.toShortString() + " pos now " + s.pos[0] + "," + s.pos[1] + " aod " + (CosClock.aodKnown ? CosClock.aodPos[0] + "," + CosClock.aodPos[1] : "unknown") + " follow=" + s.hasFollow + " screen " + screenW + "x" + screenH);
                v.invalidate();
            } catch (Throwable t) { phase = 0; Hook.log("wclock capture: " + t); }
        } });
    }

    // ---------------------------------------------------------------- v109: home -> AOD = the unlock morph reversed
    // At the power press the launcher's home clock is copied into the wallpaper (same pose: HomeClock's own formula,
    // converted into the AOD clock's frame), the launcher hides its clock ~70 ms after the press (same press time in
    // both processes), and from +90 ms the copy springs into the AOD clock on the unlock spring.
    static volatile boolean hcVis; static volatile long hcVisAt;
    private static boolean lmOn;
    private static final float[] LM0 = new float[11], LA = new float[11];
    private static float lmA, lmMat, lmEnd = 0.9f, lmStretchH, lmStretchS; private static int lmDelay;
    static final Spr LSA = new Spr(), LSB = new Spr();      // v110: hours + dot / minutes (softer, later)
    private static final CosClock MC = new CosClock(), MC2 = new CosClock();
    private static void lockMorph(View v, Matrix m) {     // caller holds LOCK, REC is the AOD pose
        lmOn = false;
        if (Lucent.g("aodwp_wclock_lockmorph", 1) != 1 || Lucent.g("aodwp_cos_hclock", 0) != 1) return;
        boolean fromU = SystemClock.uptimeMillis() - ulpFrom < 400; ulpFrom = 0;
        boolean kg = kgGone; kgGone = false;              // v110: the press from the lock screen never morphs
        if (!kg) { Hook.log("wclock lock morph: pressed on the lock screen"); return; }
        if (!hcVis && !fromU) { Hook.log("wclock lock morph: home clock not on screen"); return; }
        float[] mv = new float[9]; m.getValues(mv);
        if (Math.abs(mv[1]) > 1e-3f || Math.abs(mv[3]) > 1e-3f || mv[0] < 0.5f || mv[4] < 0.5f) { Hook.log("wclock lock morph: transformed clock"); return; }
        android.util.DisplayMetrics dm = v.getResources().getDisplayMetrics();
        float dp = dm.density;
        float size = Math.min(dm.widthPixels, dm.heightPixels) * Lucent.g("aodwp_cos_clock_size", CosClock.SIZE_PERMILLE) / 1000f
            * Lucent.g("aodwp_cos_hclock_scale", 90) / 100f;
        int eff = Lucent.g("aodwp_cos_clock_eff", Integer.MIN_VALUE);       // exactly HomeClock.readSettings
        float topS = (eff != Integer.MIN_VALUE ? eff : Math.round(Lucent.g("aodwp_cos_clock_top", 128) * dp)) + Math.round(Lucent.g("aodwp_cos_hclock_dy", 0) * dp);
        float ancS = dm.widthPixels / 2f + Math.round(Lucent.g("aodwp_cos_clock_dx", 0) * dp);
        float sx = mv[0], sy = mv[4], tx = mv[2], ty = mv[5];
        REC.inputs(LA);
        LM0[0] = Lucent.g("aodwp_cos_hclock_wght", HomeClock.W_HOME); LM0[1] = Lucent.g("aodwp_cos_hclock_hght", HomeClock.H_HOME);
        LM0[2] = size / sy; LM0[3] = 1f; LM0[4] = (ancS - tx) / sx; LM0[5] = 0.5f; LM0[6] = (topS - ty) / sy;
        LM0[7] = LA[7]; LM0[8] = sy / sx; LM0[9] = 0f; LM0[10] = 0f;
        lmA = Lucent.g("aodwp_cos_hclock_alpha", Lucent.g("aodwp_cos_clock_alpha", 255)) / 255f;
        lmMat = Mat.id(Mat.CLOCK) != 0 ? 1f : 0f;
        if (fromU) synchronized (ULP) {                  // v109d: locked during the unlock: start from what was on screen
            LM0[0] = ULP[0]; LM0[1] = ULP[1]; LM0[2] = ULP[2] / sy; LM0[3] = ULP[3]; LM0[4] = (ULP[4] - tx) / sx; LM0[5] = ULP[5];
            LM0[6] = (ULP[6] - ty) / sy; LM0[7] = ULP[7]; LM0[8] = ULP[8] * sy / sx; LM0[9] = ULP[9]; LM0[10] = ULP[10];
            lmA = ulpA; lmMat = ulpMat;
            Hook.log("wclock lock morph: from the unlock in flight");
        }
        lmDelay = Math.max(0, Lucent.g("aodwp_wclock_lockmorph_delay", 90));
        float k = Math.max(30, Lucent.g("aodwp_wclock_lockmorph_k", 110)), z = Math.max(0.2f, Math.min(1f, Lucent.g("aodwp_wclock_lockmorph_z", 62) / 100f));
        float v0 = Lucent.g("aodwp_wclock_lockmorph_v0", 2);
        LSA.set(k, z, v0, 0f);
        // v130: the second spring sits closer to the first (aodwp_wclock_lockmorph_diff % of the recording's gap; 100 = as recorded)
        float dif = Math.max(0, Math.min(100, Lucent.g("aodwp_wclock_lockmorph_diff", 40))) / 100f;
        LSB.set(k * (1f - dif * (1f - 269f / 308f)), Math.min(1f, z * (1f - dif * (1f - 0.744f / 0.85f))), v0,
            dif * Lucent.g("aodwp_wclock_min_delay", 47) / 1000f);
        lmStretchH = Lucent.g("aodwp_wclock_lockmorph_hstretch", 160);       // extra HGHT at full speed
        lmStretchS = Lucent.g("aodwp_wclock_lockmorph_sstretch", 6) / 100f;   // extra scale at full speed
        lmEnd = Math.max(LSA.delay + LSA.end, LSB.delay + LSB.end);
        {   // v157: the bounce past the AOD pose grows with the size gap; a small home clock wobbled a lot.
            // Past the first crossing, the overshoot is scaled so the size bounce matches the default home size's.
            float aodS = LA[2] * sy, ref = Math.min(dm.widthPixels, dm.heightPixels) * Lucent.g("aodwp_cos_clock_size", CosClock.SIZE_PERMILLE) / 1000f * 0.9f;
            float dNow = Math.abs((float) Math.log(aodS / Math.max(1f, size))), dRef = Math.abs((float) Math.log(aodS / Math.max(1f, ref)));
            float fl = Math.max(0, Math.min(100, Lucent.g("aodwp_wclock_lm_bounce_min", 30))) / 100f;
            lmBF = dNow > dRef && dNow > 1e-3f ? Math.max(fl, Math.max(dRef, 0.06f) / dNow) : 1f;
            lmBF = Math.min(lmBF, 1f);
        }
        trc.setLength(0);
        lmWh = 0f; lmWm = 0f; lmReset();
        lmOn = true;
        Hook.log("wclock lock morph: home w" + (int) LM0[0] + " h" + (int) LM0[1] + " size " + Math.round(size) + " at " + Math.round(ancS) + "," + Math.round(topS)
            + " -> AOD w" + (int) LA[0] + " h" + (int) LA[1] + " size " + Math.round(LA[2] * sy) + " bounce x" + lmBF);
    }
    /** Draws the lock morph (caller holds LOCK, canvas in the AOD clock's frame). False once it reached the AOD pose. */
    private static boolean drawLockMorph(Canvas c, long now, float wm) {
        // v134: the press often lands while the display / GPU are busy (refresh-rate switch, keyguard, launcher): the
        // first ~150 ms then come at 5-21 ms intervals and the fastest part of the move judders. The clock holds its
        // home pose until frames arrive steadily (3 in a row), then moves; never later than aodwp_wclock_lm_wait_max.
        if (!lmGo) {
            long el = now - t0;
            if (lmLast != 0) { long g = now - lmLast; lmSteady = (g >= 6 && g <= 10) ? lmSteady + 1 : 0; }
            if ((el >= lmDelay && lmSteady >= Math.max(0, Lucent.g("aodwp_wclock_lm_steady", 3)))
                || el >= Math.max(lmDelay, Lucent.g("aodwp_wclock_lm_wait_max", 260))) { lmGo = true; lmWait = el; lmDelay = (int) el; }
        }
        float t = lmGo ? (now - t0 - lmDelay) / 1000f : 0f;
        if (t >= lmEnd) { lmStats(); trcDump("morph end"); return false; }
        long dn0 = System.nanoTime();
        if (lmLast != 0) { long g = now - lmLast; if (g > lmMaxGap) lmMaxGap = g; if (g > 12) lmSlow++; if (g <= 0) lmSame++; if (lmGaps.length() < 400) lmGaps.append(g).append(' '); }
        lmLast = now; lmFrames++; if (!WallDim.inPump) lmOff++;
        android.content.Context cx = cxt();
        int[] dg = LMDG; REC.digitsOf(dg);
        int cT = REC.colTop(), cB = REC.colBot(), cR = REC.colRed();
        LSM.prepare(cx, dg, LM0, LA, cT, cB, cR);         // v138: both ends laid out once (again only if the minute turns)
        float uh = LSA.at(t), um = LSB.at(t), vh = LSA.vel(t), vm = LSB.vel(t);
        if (uh >= 1f) lmXh = true; if (um >= 1f) lmXm = true;
        if (lmXh) { uh = 1f + (uh - 1f) * lmBF; vh *= lmBF; }
        if (lmXm) { um = 1f + (um - 1f) * lmBF; vm *= lmBF; }
        // v135: the speed stretch eases in (the spring starts at full speed)
        float rin = HyperTrans.smooth(t * 1000f / Math.max(1, Lucent.g("aodwp_wclock_lm_stretch_in", 90)));
        vh *= rin; vm *= rin;
        float uhc = Math.max(0f, Math.min(1f, uh)), umc = Math.max(0f, Math.min(1f, um));
        // v138: shape progress only moves forward and stops at 1; the bounce lives in the placement
        lmWh = Math.max(lmWh, uhc); lmWm = Math.max(lmWm, umc);
        MC.matK = lmMat * (1f - uhc); MC2.matK = lmMat * (1f - umc);
        {   // v140: Adaptive - home colours -> AOD colours along the morph
            int[] ad = Adapt.on() ? Adapt.cols() : null;
            if (ad != null) { MC.mixTop = MC2.mixTop = ad[4]; MC.mixBot = MC2.mixBot = ad[5]; MC.mixK = 1f - uhc; MC2.mixK = 1f - umc; }
            else { MC.mixK = 0f; MC2.mixK = 0f; }
        }
        float amH = CosClock.lerp(lmA, aMain, uhc) * wm, arH = CosClock.lerp(lmA, aRed, uhc) * wm;
        float amm = CosClock.lerp(lmA, aMain, umc) * wm;
        shaped(c, LSM, MC, 0, HOURS, lmWh, uh, 0f, 0f, lmStretchH * vh, lmStretchS, vh, amH, arH, null, null);
        shaped(c, LSM, MC2, 1, MINUTES, lmWm, um, 0f, 0f, lmStretchH * vm, lmStretchS, vm, amm, amm, null, null);
        long dc = (System.nanoTime() - dn0) / 1000; if (dc > lmMaxDraw) lmMaxDraw = dc;
        return true;
    }
    private static boolean lmGo; private static int lmSteady; private static long lmWait; private static int lmOff, lmFor0; private static long lmLast, lmMaxGap, lmMaxDraw; private static int lmFrames, lmSlow, lmSame, lmQw = -1, lmQh = -1, lmQwN, lmQhN, lmQhRev, lmQhDir;
    private static final StringBuilder lmGaps = new StringBuilder();
    private static void lmStats() {
        if (lmFrames == 0) return;
        Hook.log("wclock lock morph stats: start=+" + lmWait + "ms frames=" + lmFrames + " maxGap=" + lmMaxGap + "ms slow(>12ms)=" + lmSlow + " sameTime=" + lmSame
            + " maxDraw=" + (lmMaxDraw / 1000f) + "ms weightSteps=" + lmQwN + " heightSteps=" + lmQhN + " heightReversals=" + lmQhRev + " offPump=" + lmOff + " skippedSystemDraws=" + (WallDim.foreign - lmFor0) + " gaps: " + lmGaps);
        lmFrames = 0;
    }
    private static void lmReset() { lmXh = false; lmXm = false; lmGo = false; lmSteady = 0; lmWait = 0; lmOff = 0; lmFor0 = WallDim.foreign; lmLast = 0; lmMaxGap = 0; lmMaxDraw = 0; lmFrames = 0; lmSlow = 0; lmSame = 0; lmQw = -1; lmQh = -1; lmQwN = 0; lmQhN = 0; lmQhRev = 0; lmQhDir = 0; lmGaps.setLength(0); }
    private static final int[] LMDG = new int[4];
    static final ShapeMorph LSM = new ShapeMorph("lock morph"), USM = new ShapeMorph("unlock morph");
    /** v138: one group of a shape morph - the shape at s, placed at u, squash/stretch by speed v about its top. */
    static void shaped(Canvas c, ShapeMorph sm, CosClock out, int g, int mask, float s, float u, float dx, float dy,
                       float hAdd, float S, float v, float am, float ar, android.graphics.Shader shM, android.graphics.Shader shR) {
        float hs = CosClock.lerp(sm.hA, sm.hB, s);
        // v157: the speed stretch is measured at the taller end's height: on the HGHT axis the same extra height
        // nearly doubled a short (small) home clock, so it wobbled far more than at the default height
        float hr = Math.max(hs, Math.max(sm.hA, sm.hB));
        float fy = hAdd != 0f ? CosClock.em(Math.max(1f, Math.min(1000f, hr + hAdd))) / CosClock.em(hr) : 1f;
        float sx = 1f - 0.45f * S * v, sy = (1f + S * v) * fy;
        float top = sm.top(g, u, dy), px = sm.cx(g, u, dx);
        if (sm.pose(out, g, s, u, dx, dy)) { drawGroup(c, out, mask, 0f, top, sx, sy, px, am, ar, shM, shR); return; }
        if (!sm.ok) return;
        CosClock a = sm.poseEnd(0, g, u, dx, dy); a.matK = out.matK; a.mixFrom(out);
        drawGroup(c, a, mask, 0f, top, sx, sy, px, am * (1f - s), ar * (1f - s), shM, shR);
        CosClock b = sm.poseEnd(1, g, u, dx, dy); b.matK = out.matK; b.mixFrom(out);
        drawGroup(c, b, mask, 0f, top, sx, sy, px, am * s, ar * s, shM, shR);
    }
    private static float lmWh, lmWm, lmBF = 1f; private static boolean lmXh, lmXm;
    /** Creates the variation Paints of this morph's path off the wallpaper thread (cache hits after the first lock). */
    private static void warmMorph() {
        final android.content.Context c = cxt(); if (c == null) return;
        final float w0 = LM0[0], w1 = LA[0], h0 = LM0[1], h1 = LA[1], sh = lmStretchH; final int fsw = lmStepW(), fsh = lmStepH();
        new Thread(new Runnable() { public void run() {
            int n = 0; long st = SystemClock.uptimeMillis();
            for (Spr sp : new Spr[]{LSA, LSB}) {
                float uw = 0f;
                for (float t = 0f; t <= sp.delay + sp.end; t += 1f / 120f) {
                    float u = sp.at(t);
                    uw = Math.max(uw, Math.max(0f, Math.min(1f, u)));
                    int w = qwS(CosClock.lerp(w0, w1, uw), fsw), h = qhS(Math.max(1f, Math.min(1000f, CosClock.lerp(h0, h1, u) + sh * sp.vel(t) * HyperTrans.smooth(t * 1000f / Math.max(1, Lucent.g("aodwp_wclock_lm_stretch_in", 90))))), fsh);
                    if (CosClock.hasPaint(w, h)) continue;
                    CosClock.warm(c, w, h); n++;
                }
            }
            if (n > 0) Hook.log("wclock lock morph: warmed " + n + " paints in " + (SystemClock.uptimeMillis() - st) + " ms");
        } }, "aodwp-lmwarm").start();
    }
    private static android.content.Context cxt() {
        try { View v = CosClock.lockView != null ? CosClock.lockView.get() : null; if (v != null) return v.getContext(); } catch (Throwable ignored) {}
        return uCtx;
    }

    /** DOZE_AOD reached: hand the clock to the view a moment later. */
    static void onDoze() {
        if (phase != 1) return;
        long d = Math.max(0, Lucent.g("aodwp_wclock_hand_delay", 0));
        if (lmOn) d = Math.max(d, t0 + lmDelay + (long) (lmEnd * 1000f) - SystemClock.uptimeMillis());   // v109: let the morph land
        handAt = SystemClock.uptimeMillis() + d;
        Hook.log("wclock: DOZE_AOD -> handover in " + d + " ms");
        kick(d);
    }

    /** Wake / unlock / abort: the view is the clock again, at once. */
    static void abort(String why) {
        locking = false;
        if (phase == 0) return;
        phase = 0; handAt = 0;
        Hook.log("wclock: released (" + why + ")");
        kick(0);
    }

    private static void kick(long delay) {
        Scene.MAIN.postDelayed(new Runnable() { public void run() {
            try { View v = CosClock.lockView != null ? CosClock.lockView.get() : null; if (v != null) v.invalidate(); } catch (Throwable ignored) {}
        } }, delay);
        try { WallDim.pump(); } catch (Throwable ignored) {}
    }

    private static float x() {   // crossfade progress 0..1 (0 = all wallpaper)
        long h = handAt;
        if (h == 0) return 0f;
        float x = (SystemClock.uptimeMillis() - h) / (float) Math.max(1, Lucent.g("aodwp_wclock_hand_ms", 150));
        return x < 0f ? 0f : (x > 1f ? 1f : x);
    }

    /** Multiplier for the view's clock alpha (1 = normal). */
    static float viewMul() {
        int p = phase;
        if (p == 0) return 1f;
        if (Lucent.g("aodwp_wclock", 1) != 1) return 1f;
        if (SystemClock.uptimeMillis() - t0 > 6000) { phase = 0; return 1f; }   // safety
        float x = x();
        if (x >= 1f) { phase = 0; handDone = SystemClock.uptimeMillis(); Hook.log("wclock: handed over to the view"); trcDump("handover"); kick(0); return 1f; }
        return x;
    }
    static volatile long handDone;
    static boolean busy() { return phase != 0 || (handDone != 0 && SystemClock.uptimeMillis() - handDone < Lucent.g("aodwp_wclock_settle_ms", 350) + 50); }
    static boolean animating() {
        if (phase == 0) return false;
        long now = SystemClock.uptimeMillis();
        return now - t0 < 1400 || handAt != 0;
    }

    /** WallDim's frame (wallpaper thread, engine locks held): draw the clock over the dim. */
    private static final float[] MAP = new float[3];
    static final StringBuilder trc = new StringBuilder(); static void trcDump(String why) { if (trc.length() > 0) { Hook.log("wclock trace (" + why + "): " + trc); trc.setLength(0); } }
    // v151: the wallpaper's clock copies (lock morph, AOD copy, unlock morph) through the shared Glaze entry point.
    // The screen canvas = the canvas matrix right after toScreen(), captured once per frame.
    private static boolean gzOk; private static final Matrix GZS = new Matrix();
    static void gzBegin(Canvas c, Rect surf, Object engine) {
        gzOk = false;
        try {
            if (!Glaze.on()) return;
            int s = c.save();
            try { toScreen(c, surf, engine); c.getMatrix(GZS); } finally { c.restoreToCount(s); }
            gzOk = true;
        } catch (Throwable t) { gzOk = false; }
    }
    static boolean gzDraw(Canvas c, CosClock cc, float am, float ar) {
        if (!gzOk) return false;
        try { return Glaze.draw(c, GZS, cc, am, ar, cxt()); }
        catch (Throwable t) { gzOk = false; Hook.log("wclock glaze: " + t); return false; }
    }

    static void drawOn(Canvas c, Rect surf, Object engine) {
        if (phase == 0 || Lucent.g("aodwp_wclock", 1) != 1) return;
        gzBegin(c, surf, engine);
        float x = x();
        if (x >= 1f) return;
        long now = SystemClock.uptimeMillis();
        long fmv = frameMs;
        if (lmOn && fmv != 0 && Math.abs(now - fmv) < 40) now = fmv;   // vsync time for the spring
        float el = now - t0 - Lucent.g("aodwp_wclock_delay", 150);
        if (el <= 0f && !lmOn) return;
        float ta = el / Math.max(60, Lucent.g("aodwp_clock_fade_ms", 280));
        float e = 1f - Math.min(1f, ta), fa = 1f - e * e * e;
        int k = Lucent.g("aodwp_clock_bounce_k", 150), z = Lucent.g("aodwp_clock_bounce_z", 40);
        if (bounce == null || k != bK || z != bZ) { bounce = new OSpring(k, z / 100.0); bK = k; bZ = z; }
        float b = bounce.getInterpolation(Math.min(1f, el / Math.max(1, Lucent.g("aodwp_cos_clock_fadein_ms", 700))));
        float sx0 = Lucent.g("aodwp_clock_sx", 80) / 100f, sy0 = Lucent.g("aodwp_clock_sy", 126) / 100f;
        float gx = sx0 + (1f - sx0) * b, gy = sy0 + (1f - sy0) * b;
        if (lmOn) { fa = 1f; gx = 1f; gy = 1f; }          // v109: the morph replaces the fade-in and the stretch
        // constant-coverage crossfade: 1-(1-xC)(1-wC) = C
        float wm = 1f;
        if (x > 0f) { float C = aMain; wm = Math.max(0f, (1f - (1f - C) / (1f - x * C)) / C); }
        int save = c.save();
        try {
            float sw = surf.width(), sh = surf.height();
            int W = screenW > 0 ? screenW : (int) sw, Hh = screenH > 0 ? screenH : (int) sh;
            float xo = 0.5f, yo = 0.5f;
            try { xo = XposedHelpers.getFloatField(engine, "mPendingXOffset"); } catch (Throwable ignored) {}
            try { yo = XposedHelpers.getFloatField(engine, "mPendingYOffset"); } catch (Throwable ignored) {}
            WpCrop.map(engine, surf, W, Hh, xo, yo, MAP);            // v83: only the WM's wallpaper crop is on screen
            float sc = MAP[0], ox = MAP[1], oy = MAP[2];
            if (!loggedMap) { loggedMap = true; Hook.log("wclock map: surface " + surf.toShortString() + " screen " + W + "x" + Hh + " sc=" + sc + " off=" + xo + "," + yo + " -> " + ox + "," + oy); }
            c.scale(1f / sc, 1f / sc);
            c.translate(ox, oy);
            // v81f: WindowManager shows the wallpaper zoomed: scale = lerp(1, config_wallpaperMaxScale, 1 - zoom) about the
            // display centre (WallpaperController.zoomOutToScale). Undo it so the clock lands on its real screen spot.
            float zoom = 0f;
            try { zoom = XposedHelpers.getFloatField(engine, "mZoom"); } catch (Throwable ignored) {}
            float ws = 1f + (maxScale() - 1f) * (1f - Math.max(0f, Math.min(1f, zoom)));
            if (Math.abs(ws - lastWs) > 0.002f) { lastWs = ws; Hook.log("wclock wallpaper zoom " + zoom + " -> scale " + ws); }
            if (ws > 0.5f && ws != 1f) c.scale(1f / ws, 1f / ws, W / 2f, Hh / 2f);
            // v136: per-frame trace (the clock shrank to ~30 % and grew back, 240-700 ms after the press)
            if (now - t0 < 1500 && trc.length() < 6000) {
                trc.append((now - t0)).append(lmOn ? (lmGo ? " L " : " G ") : " R ").append(surf.width()).append('x').append(surf.height())
                   .append(" sc").append(Math.round(sc * 1000)).append(" o").append(Math.round(ox)).append(',').append(Math.round(oy))
                   .append(" ws").append(Math.round(ws * 1000)).append(" z").append(Math.round(zoom * 100));
                if (lmOn && lmGo) { float tt = (now - t0 - lmDelay) / 1000f; trc.append(" u").append(Math.round(LSA.at(tt) * 100)).append(" v").append(Math.round(LSA.vel(tt) * 100)); }
                trc.append(" | ");
            }
            synchronized (LOCK) {
                c.concat(TO_SCREEN);
                if (lmOn) {
                    int ls = c.save(); boolean drew;
                    stepW = lmStepW(); stepH = lmStepH();
                    try { drew = drawLockMorph(c, now, wm); } finally { stepW = 20; stepH = 10; }
                    c.restoreToCount(ls); if (drew) return;
                }
                c.scale(gx, gy, cx, cy);
                if (!drawLit(c, fa * wm) && !gzDraw(c, REC, aMain * fa * wm, aRed * fa * wm)) REC.draw(c, aMain * fa * wm, aRed * fa * wm);
            }
        } finally { c.restoreToCount(save); }
    }

    // ---------------------------------------------------------------- v82: scene lighting on the wallpaper clock
    private static final android.graphics.RenderNode LIT = new android.graphics.RenderNode("aodwp-wclock-lit");
    private static final float[] LBOX = new float[4], LPOS = new float[2];
    private static boolean litErr;
    /** Draws REC through SceneLight's shader, like ClockFx does for the view clock. Caller holds LOCK, canvas in view coords. */
    private static boolean drawLit(Canvas c, float alpha) {
        if (litErr || !SceneLight.on() || !c.isHardwareAccelerated()) return false;
        try {
            float dp = android.content.res.Resources.getSystem().getDisplayMetrics().density;
            android.graphics.RectF b = REC.bounds;
            float m2 = SceneLight.shadowOff(dp) * 1.8f + 6 * dp;
            int cl = (int) Math.floor(b.left - m2), ct = (int) Math.floor(b.top - m2), cr = (int) Math.ceil(b.right + m2), cb = (int) Math.ceil(b.bottom + m2);
            LPOS[0] = 0f; LPOS[1] = 0f; TO_SCREEN.mapPoints(LPOS);     // view origin on screen
            LBOX[0] = b.left - cl; LBOX[1] = b.top - ct; LBOX[2] = b.right - cl; LBOX[3] = b.bottom - ct;
            android.graphics.RuntimeShader ls = SceneLight.effectWp(dp, cl, ct, LPOS, LBOX);
            if (ls == null) return false;
            LIT.setPosition(cl, ct, cr, cb);
            android.graphics.RecordingCanvas rc = LIT.beginRecording();
            try { rc.translate(-cl, -ct); REC.draw(rc, aMain, aRed); } finally { LIT.endRecording(); }
            LIT.setRenderEffect(android.graphics.RenderEffect.createRuntimeShaderEffect(ls, "content"));
            LIT.setAlpha(Math.max(0f, Math.min(1f, alpha)));
            c.drawRenderNode(LIT);
            return true;
        } catch (Throwable t) { litErr = true; Hook.log("wclock scene light: " + t); return false; }
    }

    // ---------------------------------------------------------------- scrims stay clear while we own the lock
    private static final java.util.WeakHashMap<View, String> NAMES = new java.util.WeakHashMap<>();
    private static final java.util.WeakHashMap<View, Float> LAST = new java.util.WeakHashMap<>();
    /** v81e: Nothing's Compose burn-in (BurnInModifiersKt.burnInAware: graphicsLayer translationY + clock-only scale)
     *  moved/scaled our clock on the AOD, invisible to View matrices. Neutralised for the clock element only. */
    static void installBurnIn(ClassLoader cl) {
        try {
            Class<?> k = XposedHelpers.findClass("com.android.systemui.keyguard.ui.composable.modifier.BurnInModifiersKt", cl);
            XposedBridge.hookAllMethods(k, "burnInAware$lambda$0", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args.length < 3 || !Boolean.TRUE.equals(p.args[0])) return;
                        if (!CosClock.lockOn() || Lucent.g("aodwp_cos_clock_noburn", 1) != 1) return;
                        Object sc = p.args[2];
                        XposedHelpers.callMethod(sc, "setTranslationY", 0f);
                        XposedHelpers.callMethod(sc, "setScaleX", 1f);
                        XposedHelpers.callMethod(sc, "setScaleY", 1f);
                    } catch (Throwable t) { if (!burnLogged) { burnLogged = true; Hook.log("wclock burnin: " + t); } }
                }
            });
            Hook.log("wclock: compose burn-in hook ok");
        } catch (Throwable t) { Hook.log("wclock burnin hook: " + t); }
    }
    private static boolean burnLogged;
    // ---- v81g debug: who darkens the screen after the press (aodwp_wclock_probe=1)
    static void probeAll(final long at) {
        if (Lucent.g("aodwp_wclock_probe", 0) != 1) return;
        int[] ds = {700, 1000};
        for (final int d : ds) Scene.MAIN.postDelayed(new Runnable() { public void run() { probe("+" + d); } }, Math.max(0, at + d - SystemClock.uptimeMillis()));
    }
    static void probe(String tag) {
        try {
            Object g = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null);
            java.util.List<?> roots = (java.util.List<?>) XposedHelpers.getObjectField(g, "mRoots");
            StringBuilder sb = new StringBuilder();
            for (Object r : roots) {
                View v = (View) XposedHelpers.callMethod(r, "getView");
                if (v == null) continue;
                walk(v, sb, 0, 1f);
            }
            Hook.log("probe " + tag + ": " + sb);
        } catch (Throwable t) { Hook.log("probe: " + t); }
    }
    private static void walk(View v, StringBuilder sb, int depth, float pa) {
        if (v.getVisibility() != View.VISIBLE || depth > 40) return;
        float a = pa * v.getAlpha();
        if (a < 0.01f) return;
        String n = v.getClass().getName();
        boolean big = v.getWidth() >= 1000 && v.getHeight() >= 2000;
        String extra = "";
        try { android.graphics.drawable.Drawable bg = v.getBackground(); if (bg instanceof android.graphics.drawable.ColorDrawable) extra = " bg=" + Integer.toHexString(((android.graphics.drawable.ColorDrawable) bg).getColor()); } catch (Throwable ignored) {}
        big = v.getWidth() >= 900 && v.getHeight() >= 1200;
        if (big) {
            String id = ""; try { id = v.getResources().getResourceEntryName(v.getId()); } catch (Throwable ignored) {}
            String more = "";
            try { if (n.contains("LightReveal")) more = " reveal=" + XposedHelpers.callMethod(v, "getRevealAmount"); } catch (Throwable ignored) {}
            try { if (n.contains("ScrimView")) more = " va=" + XposedHelpers.callMethod(v, "getViewAlpha") + " tint=" + Integer.toHexString((Integer) XposedHelpers.callMethod(v, "getTint")); } catch (Throwable ignored) {}
            int[] lo = new int[2]; try { v.getLocationOnScreen(lo); } catch (Throwable ignored) {}
            sb.append(" | ").append(depth).append(' ').append(n.substring(n.lastIndexOf('.') + 1)).append('/').append(id).append(' ').append(lo[1]).append('+').append(v.getHeight()).append(" a=").append(String.format("%.2f", a)).append(extra).append(more);
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) walk(vg.getChildAt(i), sb, depth + 1, a);
        }
    }
    private static float maxS = -1f, lastWs = 1f;
    static float maxScale() {
        if (maxS > 0f) return maxS;
        float m = 1.1f;
        try {
            android.content.res.Resources r = android.content.res.Resources.getSystem();
            int id = r.getIdentifier("config_wallpaperMaxScale", "dimen", "android");
            if (id != 0) m = r.getFloat(id);
        } catch (Throwable ignored) {}
        if (!(m >= 1f && m < 2f)) m = 1.1f;
        maxS = m; Hook.log("wclock: config_wallpaperMaxScale " + m);
        return m;
    }

    /** v81g: Nothing's AOD darkening is AOSP's LightRevealScrim (view alpha 0.4, revealAmount 1 -> 0 just after
     *  DOZE_AOD: a sudden 40 % drop). After a lock from home the wallpaper dim already includes it: keep it revealed. */
    static void installReveal(ClassLoader cl) {
        try {
            Class<?> k = XposedHelpers.findClass("com.android.systemui.statusbar.LightRevealScrim", cl);
            XposedBridge.hookAllMethods(k, "setRevealAmount", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args.length != 1 || !(p.args[0] instanceof Float)) return;
                        if ((session || locking) && WallDim.handles() && Lucent.g("aodwp_wclock_noreveal", 1) == 1) p.args[0] = 1f;
                    } catch (Throwable ignored) {}
                }
            });
            Hook.log("wclock: reveal hook ok");
        } catch (Throwable t) { Hook.log("wclock reveal hook: " + t); }
    }

    /** v81k: the clock keeps its lock-screen place on the AOD, so the date (KeyguardSliceView) must too: Nothing's
     *  AOD layout moves it down onto the clock. While dozing it is translated back to where it sat on the lock screen. */
    static void installDate(ClassLoader cl) {
        try {
            Class<?> k = XposedHelpers.findClass("com.android.keyguard.KeyguardSliceView", cl);
            XposedBridge.hookAllMethods(k, "onAttachedToWindow", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    final View v = (View) p.thisObject;
                    if (v.getTag(0x7f0aa081) != null) return;
                    final float[] st = new float[3];   // restY, applied translation, have rest
                    android.view.ViewTreeObserver.OnPreDrawListener l = new android.view.ViewTreeObserver.OnPreDrawListener() {
                        @Override public boolean onPreDraw() {
                            try { date(v, st); } catch (Throwable t) { }
                            return true;
                        }
                    };
                    v.getViewTreeObserver().addOnPreDrawListener(l);
                    v.setTag(0x7f0aa081, l);
                }
            });
            Hook.log("wclock: date hook ok");
        } catch (Throwable t) { Hook.log("wclock date hook: " + t); }
    }
    private static final int[] DLOC = new int[2];
    private static void date(View v, float[] st) {
        boolean on = CosClock.lockOn() && Lucent.g("aodwp_cos_clock_noburn", 1) == 1 && Lucent.g("aodwp_date_fix", 1) == 1;
        float dz = CosClock.pinRaw;
        v.getLocationOnScreen(DLOC);
        float base = DLOC[1] - st[1];                         // where it would be without our translation
        float mine = st[1];
        if (!on || (dz <= 0.001f && CosClock.pinAwake)) {
            if (on && CosClock.alphaChain(v) > 0.99f && v.isShown()) { st[0] = base; st[2] = 1f; }   // learn at rest on the lock screen
            if (mine != 0f) { v.setTranslationY(v.getTranslationY() - mine); st[1] = 0f; }
            return;
        }
        if (st[2] == 0f) return;
        float want = st[0] - base;
        if (Math.abs(want - mine) > 0.5f) { v.setTranslationY(v.getTranslationY() - mine + want); st[1] = want; }
    }

    /** v81l: LockscreenBehindScrimViewModel.getAlpha() = composite(AodDimInteractor dim, LOCKSCREEN_WALLPAPER_DIM_AMOUNT 0.2):
     *  a Compose scrim that steps in at the real sleep (-20 % in one frame). After a lock from home the wallpaper dim
     *  already includes it (aodwp_walldim_bright 26 = 33 % x 0.8): keep it clear until the phone is woken. */
    static void installBehindScrim(ClassLoader cl) {
        try {
            Class<?> k = XposedHelpers.findClass("com.android.systemui.keyguard.ui.viewmodel.LockscreenBehindScrimViewModel", cl);
            XposedBridge.hookAllMethods(k, "getAlpha", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object r = p.getResult();                  // v105: the stage draws this dim in the wallpaper, under its clock
                        if (r instanceof Float && Stage.foldBehind((Float) r)) { p.setResult(0f); return; }
                    } catch (Throwable ignored) {}
                    try {
                        if (Lucent.g("aodwp_wclock_behind", 1) != 1 || !WallDim.handles()) return;
                        boolean woke = slept && CosClock.pinAwake;
                        if ((session || locking) && !woke) p.setResult(0f);
                    } catch (Throwable ignored) {}
                }
            });
            Hook.log("wclock: behind-scrim hook ok");
        } catch (Throwable t) { Hook.log("wclock behind hook: " + t); }
    }

    static void installScrim(ClassLoader cl) {
        try {
            Class<?> sv = XposedHelpers.findClass("com.android.systemui.scrim.ScrimView", cl);
            XposedBridge.hookAllMethods(sv, "setViewAlpha", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args.length != 1 || !(p.args[0] instanceof Float)) return;
                        View v = (View) p.thisObject;
                        String n = NAMES.get(v);
                        if (n == null) { try { n = v.getResources().getResourceEntryName(v.getId()); } catch (Throwable t) { n = "?"; } NAMES.put(v, n); }
                        float a = (Float) p.args[0];
                        boolean own = locking && Lucent.g("aodwp_wclock_scrims", 1) == 1 && WallDim.handles() && !"scrim_in_front".equals(n);
                        Float last = LAST.get(v);
                        if (locking && (last == null || Math.abs(last - a) > 0.02f)) {
                            LAST.put(v, a);
                            Hook.log("wclock scrim " + n + " " + String.format("%.2f", a) + (own ? " -> 0" : "") + " (+" + (SystemClock.uptimeMillis() - t0) + ")");
                        }
                        if (own) p.args[0] = 0f;
                    } catch (Throwable ignored) {}
                }
            });
            Hook.log("wclock scrim hook ok");
        } catch (Throwable t) { Hook.log("wclock scrim hook: " + t); }
    }

    // ================================================================ v101: unlock, the super-wallpaper way
    // Nothing's keyguard (and its clock) disappears in one frame and the launcher window fades in and blurs for ~300 ms,
    // so neither can show the clock morphing. Like a super wallpaper (CMD_GOING_AWAY), the wallpaper owns it:
    //  arm  (unlock decided, main thread): lay out the lock pose and the home pose with the real pose() code, warm the
    //        ~70 variation Paints the spring will visit, draw the lock pose under the keyguard (hidden by the opaque view);
    //  go   (Shell starts the going-away transition = the keyguard vanishes): spring lock -> home, measured on the
    //        OPPO reference (k=308, zeta=0.85, v0=8.1/s), driven by the vsync time;
    //  hand (t0 + 650 ms, everything settled, the launcher's unlock blur long gone): constant-coverage crossfade to the
    //        launcher's home clock (HomeClock), which was parked at alpha 0 in the same pose.
    // Anything unusual (dozing, animating, depth/scene light, lock-only wallpaper, rotation...) -> v97 behaviour.
    static final String ACTION_HAND = WallClockHand.ACTION, ACTION_STATE = WallClockHand.STATE;
    static final float SV = 8.1f, S_END = 0.6f;
    // v108: k=308 as measured; damping 0.70 (user: "a lil bouncier" than the reference's 0.85): ~5 % overshoot
    static float SK = 308f, SZ = 0.70f;
    /** v110: two springs as in the OPPO clip - the digits' (hours + dot) and the minutes', softer and 47 ms later. */
    static final Spr UA = new Spr(), UB = new Spr();
    static float spring(float t) { return UA.at(t); }
    static void unlockSprings() {
        SK = Math.max(50, Lucent.g("aodwp_wclock_unlock_k", 308));
        SZ = Math.max(0.2f, Math.min(0.99f, Lucent.g("aodwp_wclock_unlock_z", 70) / 100f));
        UA.set(SK, SZ, SV, 0f);
        UB.set(SK * 269f / 308f, Math.min(0.99f, SZ * 0.744f / 0.85f), SV, Lucent.g("aodwp_wclock_min_delay", 47) / 1000f);
    }
    // v109: morph steps - HGHT 10 (the sub-step scale makes it continuous), weight 20: half the Paints of v108
    // v135: step sizes of the cached font variations. The lock morph draws with fine steps (set around its draw on the
    // wallpaper thread): with 20/10 the digits' total width went up and down 2-4 px between frames (video analysis).
    static int stepW = 20, stepH = 10;
    static int qh(float hf) { return qhS(hf, stepH); }
    static int qw(float wf) { return qwS(wf, stepW); }
    static int qhS(float hf, int st) { return Math.max(1, Math.min(1000, Math.round(hf / st) * st)); }
    static int qwS(float wf, int st) { return Math.max(1, Math.min(1000, Math.round(wf / st) * st)); }
    static int lmStepW() { return Math.max(1, Math.min(20, Lucent.g("aodwp_wclock_lm_wstep", 4))); }
    static int lmStepH() { return Math.max(1, Math.min(10, Lucent.g("aodwp_wclock_lm_hstep", 2))); }
    static boolean unlockOn() {
        return Lucent.g("aodwp_wclock_unlock", 1) == 1 && Lucent.g("aodwp_cos_hclock", 0) == 1 && CosClock.lockOn();
    }
    static volatile int uPhase;                  // 0 none, 1 armed (hold under the keyguard), 2 morphing
    static volatile long uArmAt, uT0, uHandAt, uFadeAt;
    static volatile boolean uNotShown;           // the launcher said its clock is not on screen
    static volatile boolean uLauncherVis;        // ... or that it is
    static volatile float uDx, uDy;              // launcher page offset of its clock (normally 0)
    static volatile long frameMs;                // vsync time of WallDim's current frame (uptime ms)
    private static final CosClock UL = new CosClock(), UL2 = new CosClock();
    private static final android.graphics.RectF UB2 = new android.graphics.RectF();
    static final int HOURS = 1 | 2 | 16, MINUTES = 4 | 8;   // CosClock.mask: digits 0-3, 16 = the dot

    /** Lays cc out between poses A and B at u (both groups of both morphs). Returns the exact HGHT (sub-step scale). */
    static float lay(CosClock cc, android.content.Context cx, int[] dg, float[] A, float[] B, float u, float dxB, float dyB, float hAdd,
                     int cTop, int cBot, int cRed) {
        return lay(cc, cx, dg, A, B, u, u, dxB, dyB, hAdd, cTop, cBot, cRed);
    }
    /** uw drives the weight axis alone (quantised in steps of 20: must not cross a step back and forth). */
    static float lay(CosClock cc, android.content.Context cx, int[] dg, float[] A, float[] B, float u, float uw, float dxB, float dyB, float hAdd,
                     int cTop, int cBot, int cRed) {
        float hf = Math.max(1f, Math.min(1000f, CosClock.lerp(A[1], B[1], u) + hAdd));
        cc.xs = CosClock.lerp(A[8], B[8], u);
        cc.fitL = CosClock.lerp(A[9], B[9], u);
        // v135: one end without a width limit used to switch the limit on at u = 0.5 -> the clock jumped ~18 px sideways
        // in one frame (frame-by-frame video analysis). The missing end now gets a limit far outside the screen, so the
        // limit closes in continuously.
        // v137: clamped - the spring overshoots past 1, and extrapolating the far-off limit (8000 px away) by 5 % pulled it
        // 400 px INSIDE the clock: the whole clock was squeezed to ~30 % and grew back (v135 regression).
        final float uf = Math.max(0f, Math.min(1f, u));
        if (A[10] > 0f && B[10] > 0f) { cc.fitL = CosClock.lerp(A[9], B[9], uf); cc.fitW = CosClock.lerp(A[10], B[10], uf); }
        else if (A[10] > 0f || B[10] > 0f) {
            float[] F = A[10] > 0f ? A : B; float L0 = F[9] - 4000f, W0 = F[10] + 8000f;
            float lA = A[10] > 0f ? A[9] : L0, wA = A[10] > 0f ? A[10] : W0, lB = B[10] > 0f ? B[9] : L0, wB = B[10] > 0f ? B[10] : W0;
            cc.fitL = CosClock.lerp(lA, lB, uf); cc.fitW = CosClock.lerp(wA, wB, uf);
        } else cc.fitW = 0f;
        cc.build(cx, dg, qw(CosClock.lerp(A[0], B[0], uw)), qh(hf), CosClock.lerp(A[2], B[2], u),
            Math.max(0f, Math.min(1f, CosClock.lerp(A[3], B[3], u))), CosClock.lerp(A[4], B[4] + dxB, u),
            CosClock.lerp(A[5], B[5], u), CosClock.lerp(A[6], B[6] + dyB, u), A[7], cTop, cBot, cRed);
        return hf;
    }
    /** One group of digits: squash/stretch (sx, sy about px,top), the HGHT sub-step, then the paths. */
    static void drawGroup(Canvas c, CosClock cc, int mask, float hf, float top, float sx, float sy, float px,
                          float am, float ar, android.graphics.Shader sm, android.graphics.Shader sr) {
        int s = c.save();
        try {
            if (Math.abs(sx - 1f) > 1e-4f || Math.abs(sy - 1f) > 1e-4f) c.scale(sx, sy, px, top);
            if (cc.xfOn) c.concat(cc.xf);                 // v138: a blended shape, placed by the spring
            else {
                float ys = CosClock.em(hf) / CosClock.em(qh(hf));
                if (Math.abs(ys - 1f) > 0.0005f) c.scale(1f, ys, 0f, top);
            }
            cc.mask = mask;
            if (sm != null) cc.drawWith(c, am, ar, sm, sr); else if (!gzDraw(c, cc, am, ar)) cc.draw(c, am, ar);
        } finally { c.restoreToCount(s); }
    }
    private static final float[] P0 = new float[11], P1 = new float[11];
    private static float uSh, uShM; private static final android.graphics.RectF UBM = new android.graphics.RectF(), UBR = new android.graphics.RectF();
    private static final Matrix U_SCREEN = new Matrix();
    private static int uTop, uBot, uRed, uHandMs, uHomeT, uHomeB;
    private static float uA0, uA1m, uA1r, uMat, uGlow, uHomeDy;
    private static boolean uHold, uFx, uScene, uStaged;
    private static float uDepth;
    private static volatile boolean uEarly;
    private static android.content.Context uCtx;
    private static int[] uDg; private static long uDgAt;
    private static int uFrames; private static long uLast, uGap, uDrawMax;
    private static boolean rxOn;

    static boolean unlockArmed() { return uPhase != 0; }

    /** Unlock decided (Hook.sendGoingAway, before CosClock.onUnlock). */
    /** v110: set at every keyguard going-away (any unlock path), cleared at the next lock. */
    static volatile boolean kgGone;
    static void unlockArm(String why) {
        kgGone = true;
        long now = SystemClock.uptimeMillis();
        if (uPhase != 0 && now - uArmAt < 1500) return;
        if (uPhase != 0) unlockEnd("stale");
        if (!unlockOn()) {                                  // v106: say why (v105 was silent here)
            if (Lucent.g("aodwp_wclock_unlock", 1) == 1 && CosClock.lockOn()) Hook.log("wclock unlock: inactive (home screen clock is off)");
            return;
        }
        String no = null;
        View v = CosClock.lockView != null ? CosClock.lockView.get() : null;
        CosClock.St s = v == null ? null : CosClock.st(v);
        Object eng = WallDim.ENG != null ? WallDim.ENG.get() : null;
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) no = "not on the main thread";
        else if (!WallDim.handles() || eng == null) no = "wallpaper not drawable";
        else if (WpCrop.which(eng) == android.app.WallpaperManager.FLAG_LOCK) no = "lock-only wallpaper";
        else if (FpDrop.active) no = "fingerprint drop";
        else if (phase != 0) no = "AOD clock session";
        else if (v == null || !v.isShown() || !v.isAttachedToWindow()) no = "no lock clock";
        else if (!Clock.interactive(v)) no = "screen off";
        else if (CosClock.pinRaw > 0.001f) no = "dozing";
        else if (s.animating || s.fadeAt != 0) no = "clock animating";
        else if (CosClock.alphaChain(v) < 0.99f) no = "clock not fully shown";
        else { try { if (v.getDisplay() != null && v.getDisplay().getRotation() != 0) no = "rotated"; } catch (Throwable ignored) {} }
        if (no != null) { Hook.log("wclock unlock: v97 path (" + no + ")"); return; }
        try {
            Matrix m = new Matrix();
            CosClock.screenMatrix(v, m);
            float[] mv = new float[9]; m.getValues(mv);
            if (Math.abs(mv[0] - 1f) > 0.002f || Math.abs(mv[4] - 1f) > 0.002f || Math.abs(mv[1]) > 0.002f || Math.abs(mv[3]) > 0.002f
                || Math.abs(mv[6]) > 1e-5f || Math.abs(mv[7]) > 1e-5f) { Hook.log("wclock unlock: v97 path (clock transformed " + m + ")"); return; }
            float sm = s.small < 0f ? (CosClock.normal(v) ? 0f : 1f) : s.small;
            android.content.Context c = v.getContext();
            int[] dg = CosClock.digits(c);
            try {
                CosClock.uOverride = 0f; CosClock.pose(UL, v, dg, 0f, sm, s); UL.inputs(P0);
                uTop = UL.colTop(); uBot = UL.colBot();           // v140: lock colours (Adaptive: blended to home by u)
                CosClock.uOverride = 1f; CosClock.pose(UL, v, dg, 0f, sm, s); UL.inputs(P1);
            } finally { CosClock.uOverride = -1f; }
            uRed = UL.colRed();
            uHomeT = UL.colTop(); uHomeB = UL.colBot();
            if (!Adapt.on()) { uTop = uHomeT; uBot = uHomeB; }
            float dp = c.getResources().getDisplayMetrics().density;
            uA0 = Lucent.g("aodwp_cos_clock_alpha", 255) / 255f;
            int la = Lucent.g("aodwp_cos_clock_alpha", 255);
            uA1m = Lucent.g("aodwp_cos_hclock_alpha", la) / 255f;
            uA1r = Lucent.g("aodwp_cos_hclock_red_alpha", la) / 255f;
            uMat = Mat.id(Mat.CLOCK) != 0 ? 1f : 0f;
            uFx = ClockFx.on() && !ClockGlaze.on();   // v148: the glaze copy must match the glazed lock / home clocks
            uScene = uFx && SceneLight.on();
            uDepth = 0f;                                // v106: the lock clock behind the subject: start cut like the view
            try { if (DepthClock.on()) uDepth = DepthClock.amount(v, s.wake < 0f ? 1f : s.wake, 0f, true); } catch (Throwable t) { uDepth = 0f; }
            uGlow = uFx ? Lucent.g("aodwp_cos_clock_glow", 20) / 100f : 0f;
            uGlowR = Lucent.g("aodwp_cos_clock_glow_r", 26) * dp;
            uHomeDy = Lucent.g("aodwp_cos_hclock_dy", 0) * dp;
            uHandMs = Math.max(1, Lucent.g("aodwp_wclock_unlock_hand_ms", 150));
            uStaged = Stage.alive;                      // v105: the wallpaper already shows this clock (no view on top)
            uHold = uA0 >= 0.98f || uStaged;            // an opaque view hides the copy exactly; otherwise draw nothing early
            U_SCREEN.set(m);
            uCtx = c; uDg = dg; uDgAt = now;
            uDx = 0f; uDy = 0f; uNotShown = false; uLauncherVis = false; uWent = false; uT0 = 0; uHandAt = 0; uFadeAt = 0;
            uFrames = 0; uLast = 0; uGap = 0; uDrawMax = 0; uSh = 0f; uShM = 0f;
            unlockSprings();
            uArmAt = now;
            uPhase = 1;
            uEarly = why != null && why.startsWith("biometric mode 5") && Lucent.g("aodwp_wclock_unlock_early", 1) == 1;
            register(c);
            warm(c);
            final long armed = now;
            if (uEarly) {                               // v107: Nothing hides the lock screen ~1 frame after this decision
                uT0 = now + Math.max(0, Lucent.g("aodwp_wclock_unlock_lead", 30));
                uHandAt = uT0 + Math.max(300, Lucent.g("aodwp_wclock_unlock_hand", 650));
                uPhase = 2;
                hand(uHandAt);
            }
            WallDim.pump();                             // the hold copy, or the spring from now on
            Scene.MAIN.postDelayed(new Runnable() { public void run() {
                if (uArmAt == armed && (uPhase == 1 || (uEarly && !uWent && uPhase == 2))) { unlockEnd("no going-away transition"); hand(0L); }
            } }, 900);
            Hook.log("wclock unlock: armed (" + why + ") lock w" + (int) P0[0] + " h" + (int) P0[1] + " size " + Math.round(P0[2])
                + " top " + Math.round(P0[6]) + " -> home w" + (int) P1[0] + " h" + (int) P1[1] + " size " + Math.round(P1[2])
                + " top " + Math.round(P1[6]) + " fx=" + uFx + " mat=" + uMat + " hold=" + uHold + " depth=" + uDepth + " at " + mv[2] + "," + mv[5]);
        } catch (Throwable t) { uPhase = 0; CosClock.uOverride = -1f; Hook.log("wclock unlock arm: " + t); }
    }

    /** v108: as soon as the lock screen shows (main thread): lay out both ends and warm the morph's Paints, so the
     *  first frames never create typefaces (v107: 70-100 ms of warming ran in parallel with them). */
    private static String warmKey;
    static void prewarm(View v, CosClock.St s) {
        if (uPhase != 0 || !unlockOn()) return;
        float sm = s.small < 0f ? (CosClock.normal(v) ? 0f : 1f) : s.small;
        int[] dg = CosClock.digits(v.getContext());
        CosClock tmp = new CosClock();
        float[] a0 = new float[11], a1 = new float[11];
        try {
            CosClock.uOverride = 0f; CosClock.pose(tmp, v, dg, 0f, sm, s); tmp.inputs(a0);
            CosClock.uOverride = 1f; CosClock.pose(tmp, v, dg, 0f, sm, s); tmp.inputs(a1);
        } finally { CosClock.uOverride = -1f; }
        String k = a0[0] + "/" + a0[1] + "/" + a1[0] + "/" + a1[1] + "/" + Lucent.g("aodwp_wclock_unlock_z", 70);
        if (k.equals(warmKey)) return;
        warmKey = k;
        unlockSprings();
        warm(v.getContext(), a0[0], a1[0], a0[1], a1[1]);
    }
    private static void warm(final android.content.Context c) { warm(c, P0[0], P1[0], P0[1], P1[1]); }
    /** The variation Paints the spring will visit, in order, off the main thread (each is a native typeface). */
    private static void warm(final android.content.Context c, final float w0, final float w1, final float h0, final float h1) {
        Thread th = new Thread(new Runnable() { public void run() {
            long a = SystemClock.uptimeMillis(); int n = 0, lw = -1, lh = -1;
            for (Spr sp : new Spr[]{UA, UB})
                for (float t = 0f; t <= sp.delay + sp.end; t += 1f / 120f) {
                    float u = sp.at(t);
                    int w = qw(CosClock.lerp(w0, w1, u)), h = qh(Math.max(1f, CosClock.lerp(h0, h1, u)));
                    if (w == lw && h == lh) continue;
                    lw = w; lh = h;
                    if (CosClock.hasPaint(w, h)) continue;      // v109: only what is missing (the cache is shared)
                    CosClock.warm(c, w, h); n++;
                }
            if (n == 0) return;
            Hook.log("wclock unlock: warmed " + n + " paints in " + (SystemClock.uptimeMillis() - a) + " ms");
        } }, "aodwp-warm");
        th.setPriority(Thread.NORM_PRIORITY);
        th.start();
    }

    /** Shell started the going-away transition (the keyguard vanishes now). */
    private static volatile boolean uWent;
    static void unlockGo(long n, boolean homeSeen, boolean appSeen, String roles) {
        boolean toHome = homeSeen || (!appSeen && uLauncherVis);
        if (uPhase == 2 && uEarly && !uWent) {          // v107: already running since the decision; just confirm the target
            uWent = true;
            if (!toHome || uNotShown) { hcVis = false; Hook.log("wclock unlock: not going home (" + roles + ")"); if (uFadeAt == 0) uFadeAt = SystemClock.uptimeMillis(); hand(0L); WallDim.pump(); }
            else Hook.log("wclock unlock: transition +" + (n - uArmAt) + " ms after arm, spring at +" + (n - uT0) + " ms (" + roles + ")");
            return;
        }
        if (uPhase != 1) return;
        if (!toHome) { hcVis = false; Hook.log("wclock unlock: not going home (" + roles + ")"); unlockEnd("not to home"); hand(0L); return; }
        if (uNotShown) { unlockEnd("launcher clock not on screen"); hand(0L); return; }
        uT0 = n;
        uHandAt = n + Math.max(300, Lucent.g("aodwp_wclock_unlock_hand", 650));
        uPhase = 2;
        hand(uHandAt);
        WallDim.pump();
        Hook.log("wclock unlock: go +" + (n - uArmAt) + " ms after arm, hand at +" + (uHandAt - n) + " (" + roles + ")");
    }

    static final float[] ULP = new float[11]; private static final float[] UMV = new float[9];
    static volatile float ulpA, ulpMat; static volatile long ulpAt, ulpFrom; static volatile boolean ulpOk;
    static void unlockEnd(String why) {
        int p = uPhase;
        uPhase = 0;
        if (p == 0) return;
        if ("lock".equals(why) && p == 2 && ulpOk && SystemClock.uptimeMillis() - ulpAt < 150) ulpFrom = SystemClock.uptimeMillis();   // v109d
        Hook.log("wclock unlock: end (" + why + ") frames=" + uFrames + " maxGap=" + uGap + "ms maxDraw=" + uDrawMax + "ms");
        try { WallDim.pump(); } catch (Throwable ignored) {}   // one more frame without the clock
    }

    private static void hand(long at) {
        android.content.Context c = uCtx;
        if (c == null) return;
        try {
            c.sendBroadcast(new android.content.Intent(ACTION_HAND).setPackage("com.nothing.launcher").putExtra("at", at)
                .addFlags(android.content.Intent.FLAG_RECEIVER_FOREGROUND));
        } catch (Throwable t) { Hook.log("wclock hand: " + t); }
    }

    /** The launcher's answer to HOME_IN: is its clock on screen, and where (page offset). */
    static void register(android.content.Context c) {
        if (rxOn) return;
        try {
            android.content.Context app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
            app.registerReceiver(new android.content.BroadcastReceiver() {
                @Override public void onReceive(android.content.Context x, android.content.Intent i) {
                    boolean vis = i.getBooleanExtra("vis", true);
                    if ("state".equals(i.getStringExtra("kind"))) { hcVis = vis; hcVisAt = SystemClock.uptimeMillis(); return; }   // v109
                    uDx = i.getFloatExtra("tx", 0f); uDy = i.getFloatExtra("ty", 0f);
                    long age = SystemClock.uptimeMillis() - uArmAt;
                    Hook.log("wclock unlock: launcher clock vis=" + vis + " tx=" + uDx + " ty=" + uDy + " (+" + age + " ms, phase " + uPhase + ")");
                    if (vis) uLauncherVis = true;
                    if (!vis) {
                        uNotShown = true;
                        if (uPhase == 2 && uFadeAt == 0) { uFadeAt = SystemClock.uptimeMillis(); WallDim.pump(); }
                    }
                }
            }, new android.content.IntentFilter(ACTION_STATE), android.content.Context.RECEIVER_EXPORTED);
            rxOn = true;
            try { app.sendBroadcast(new android.content.Intent(ACTION_HAND).setPackage("com.nothing.launcher").putExtra("ask", true)); } catch (Throwable ignored) {}  // v109: state after a restart
        } catch (Throwable t) { Hook.log("wclock unlock rx: " + t); }
    }

    static boolean unlockAnimating() { return uPhase == 2 || (lmOn && phase == 1 && SystemClock.uptimeMillis() < t0 + lmDelay + (long) (lmEnd * 1000f) + 100); }   // v109: + the lock morph (120 Hz, vsync pump)

    /** WallDim's frame (wallpaper thread, engine locks held), after the dim and the AOD clock. */
    static void drawUnlock(Canvas c, Rect surf, Object engine) {
        int ph = uPhase;
        if (ph == 0 || (ph == 1 && !uHold)) return;
        gzBegin(c, surf, engine);
        long t1 = SystemClock.uptimeMillis();
        long fm = frameMs;
        long now = fm != 0 && Math.abs(t1 - fm) < 40 ? fm : t1;
        float u = 0f, um = 0f, x = 0f, fade = 1f;
        if (ph == 2) {
            float tt = (now - uT0) / 1000f;
            u = UA.at(tt); um = UB.at(tt);
            long ha = uHandAt;
            if (ha != 0 && now >= ha) {
                x = (now - ha) / (float) uHandMs;
                if (x >= 1f) { if (uLauncherVis) { hcVis = true; hcVisAt = SystemClock.uptimeMillis(); } unlockEnd("handed over"); return; }
            }
            long fa = uFadeAt;
            if (fa != 0) { fade = 1f - (now - fa) / 120f; if (fade <= 0f) { unlockEnd("faded (launcher clock not shown)"); return; } }
        }
        float uc = Math.max(0f, Math.min(1f, u)), umc = Math.max(0f, Math.min(1f, um));
        if (now - uDgAt > 1000) { uDgAt = now; uDg = CosClock.digits(uCtx); }
        float dyB = uHomeDy + uDy;
        // v138: both ends laid out once; the shape blends at a clamped forward-only progress, the spring only places it
        uSh = Math.max(uSh, uc); uShM = Math.max(uShM, umc);
        float hf, hfM, top, topM;
        if (USM.prepare(uCtx, uDg, P0, P1, uTop, uBot, uRed) && USM.pose(UL, 0, uSh, u, uDx, dyB) && USM.pose(UL2, 1, uShM, um, uDx, dyB)) {
            hf = CosClock.lerp(P0[1], P1[1], uSh); hfM = CosClock.lerp(P0[1], P1[1], uShM);
            top = USM.top(0, u, dyB); topM = USM.top(1, um, dyB);
        } else {
            hf = lay(UL, uCtx, uDg, P0, P1, u, uDx, dyB, 0f, uTop, uBot, uRed);
            hfM = lay(UL2, uCtx, uDg, P0, P1, um, uDx, dyB, 0f, uTop, uBot, uRed);
            top = CosClock.lerp(P0[6], P1[6] + dyB, u); topM = CosClock.lerp(P0[6], P1[6] + dyB, um);
        }
        UL.matK = uMat; UL2.matK = uMat;
        UL.mixTop = UL2.mixTop = uHomeT; UL.mixBot = UL2.mixBot = uHomeB;   // v140: lock -> home colours
        UL.mixK = uTop == uHomeT && uBot == uHomeB ? 0f : uSh; UL2.mixK = uTop == uHomeT && uBot == uHomeB ? 0f : uShM;                // v104: the home clock keeps the material
        float am = CosClock.lerp(uA0, uA1m, uc), ar = CosClock.lerp(uA0, uA1r, uc), amM = CosClock.lerp(uA0, uA1m, umc);
        if (ph == 2) synchronized (ULP) {               // v109d: where a lock during the unlock starts its morph from
            float[] mv = UMV; U_SCREEN.getValues(mv);
            ULP[0] = CosClock.lerp(P0[0], P1[0], uSh); ULP[1] = hf; ULP[2] = CosClock.lerp(P0[2], P1[2], u);
            ULP[3] = Math.max(0f, Math.min(1f, CosClock.lerp(P0[3], P1[3], u))); ULP[4] = CosClock.lerp(P0[4], P1[4] + uDx, u) + mv[2];
            ULP[5] = CosClock.lerp(P0[5], P1[5], u); ULP[6] = top + mv[5]; ULP[7] = P0[7]; ULP[8] = CosClock.lerp(P0[8], P1[8], uSh); ULP[9] = uSh < 0.5f ? P0[9] : P1[9]; ULP[10] = uSh < 0.5f ? P0[10] : P1[10];
            ulpA = am * fade; ulpMat = uMat; ulpAt = SystemClock.uptimeMillis(); ulpOk = uFadeAt == 0;
        }
        if (x > 0f) { am *= cover(x, uA1m); ar *= cover(x, uA1r); amM *= cover(x, uA1m); }
        am *= fade; ar *= fade; amM *= fade;
        float glow = ph == 1 && !uStaged ? 0f : uGlow * (1f - uc) * fade;
        float dep = uDepth * (1f - uc);                 // DepthClock.amount's (1 - unlock): it comes forward as it shrinks
        USM.boundsOf(UL, UB2); USM.boundsOf(UL2, UBM); UB2.union(UBM); UBR.set(UL.bounds); UBR.union(UL2.bounds);   // v138: on-screen boxes (the shape is placed by xf)
        int layer = -1;
        if (dep > 0.004f) {                             // v106: a layer around the clock only (glow margin included)
            int s0 = c.save();
            toScreen(c, surf, engine); c.concat(U_SCREEN);
            c.getMatrix(UM);
            c.restoreToCount(s0);
            float mg = (uGlowR + 16f) * 3f;
            UR.set(UB2); UR.inset(-mg, -mg); UM.mapRect(UR);
            UR.intersect(surf.left, surf.top, surf.right, surf.bottom);
            if (!UR.isEmpty()) layer = c.saveLayer(UR, null);
        }
        int save = c.save();
        try {
            toScreen(c, surf, engine);
            c.concat(U_SCREEN);
            if (!(uFx && c.isHardwareAccelerated() && drawFx(c, am, ar, amM, glow, 1f - uc, hf, top, hfM, topM))) {
                drawGroup(c, UL, HOURS, hf, top, 1f, 1f, 0f, am, ar, null, null);
                drawGroup(c, UL2, MINUTES, hfM, topM, 1f, 1f, 0f, amM, amM, null, null);
            }
        } finally { c.restoreToCount(save); }
        if (layer >= 0) {
            try { cutSubject(c, surf, dep); } catch (Throwable t) { uDepth = 0f; Hook.log("wclock unlock depth: " + t); }
            c.restoreToCount(layer);
        }
        if (ph == 2) {
            uFrames++;
            long t2 = SystemClock.uptimeMillis();
            if (uLast != 0) uGap = Math.max(uGap, t1 - uLast);
            uLast = t1;
            uDrawMax = Math.max(uDrawMax, t2 - t1);
        }
    }

    private static final Matrix UM = new Matrix();
    private static final android.graphics.RectF UR = new android.graphics.RectF();
    private static float uGlowR = 80f;
    /** v106: DepthClock.cut on the wallpaper canvas - it is already in surface pixels, where the mask lives (the WM's
     *  zoom and page offset move both together), so only bitmap -> surface remains. */
    static void cutSubject(Canvas c, Rect surf, float a) {
        android.graphics.Bitmap m = DepthClock.mask, ms = DepthClock.maskSrc;
        Rect mr = DepthClock.maskCrop;
        if (m == null || ms == null || mr == null || a <= 0f) return;
        int s = c.save();
        c.translate(surf.left, surf.top);
        c.scale(surf.width() / (float) ms.getWidth(), surf.height() / (float) ms.getHeight());
        c.translate(mr.left, mr.top);
        c.scale(mr.width() / (float) m.getWidth(), mr.height() / (float) m.getHeight());
        DMP.setAlpha(Math.round(255 * Math.min(1f, a)));
        c.drawBitmap(m, 0, 0, DMP);
        c.restoreToCount(s);
    }
    private static final android.graphics.Paint DMP = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
    static { DMP.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT)); }

    /** Wallpaper's share of a constant-coverage crossfade while the launcher's copy rises to x * C. */
    private static float cover(float x, float C) {
        if (C <= 0.001f) return 1f - x;
        return Math.max(0f, (1f - (1f - C) / (1f - x * C)) / C);
    }

    /** Screen coordinates -> this wallpaper surface (crop, page offset and the WM's wallpaper zoom), like drawOn(). */
    private static final float[] UMAP = new float[3];
    static void toScreen(Canvas c, Rect surf, Object engine) {
        int W = screenW, Hh = screenH;
        if (W <= 0 || Hh <= 0) {
            try {
                android.view.WindowManager wm = (android.view.WindowManager) uCtx.getSystemService(android.content.Context.WINDOW_SERVICE);
                Rect r = wm.getMaximumWindowMetrics().getBounds(); W = screenW = r.width(); Hh = screenH = r.height();
            } catch (Throwable t) { W = surf.width(); Hh = surf.height(); }
        }
        float xo = 0.5f, yo = 0.5f;
        try { xo = XposedHelpers.getFloatField(engine, "mPendingXOffset"); } catch (Throwable ignored) {}
        try { yo = XposedHelpers.getFloatField(engine, "mPendingYOffset"); } catch (Throwable ignored) {}
        WpCrop.map(engine, surf, W, Hh, xo, yo, UMAP);
        float sc = UMAP[0];
        c.scale(1f / sc, 1f / sc);
        c.translate(UMAP[1], UMAP[2]);
        float zoom = 0f;
        try { zoom = XposedHelpers.getFloatField(engine, "mZoom"); } catch (Throwable ignored) {}
        float ws = 1f + (maxScale() - 1f) * (1f - Math.max(0f, Math.min(1f, zoom)));
        if (ws > 0.5f && ws != 1f) c.scale(1f / ws, 1f / ws, W / 2f, Hh / 2f);
    }

    // ClockFx's rest look (liquid-metal fill + bloom) with this thread's own nodes/shaders (ClockFx's are the view's)
    private static android.graphics.RenderNode fxRaw, fxContent, fxGlow;
    private static android.graphics.RuntimeShader fxMain, fxRed;
    private static float fxLastR = -1f;
    private static final float[] FC0 = new float[4], FC1 = new float[4], FBOX = new float[4];
    private static final android.graphics.RectF FR = new android.graphics.RectF();
    private static boolean fxErr;
    private static final float[] SPOS = new float[2], SBOX = new float[4];
    private static boolean drawFx(Canvas cv, float am, float ar, float amM, float glowA, float light, float hf, float top, float hfM, float topM) {
        if (fxErr) return false;
        try {
            android.graphics.RectF b = UB2;
            if (b.isEmpty()) return false;
            if (fxRaw == null) {
                fxRaw = new android.graphics.RenderNode("aodwp-unlock-raw");
                fxContent = new android.graphics.RenderNode("aodwp-unlock");
                fxGlow = new android.graphics.RenderNode("aodwp-unlock-glow");
                fxMain = new android.graphics.RuntimeShader(ClockFx.FILL);
                fxRed = new android.graphics.RuntimeShader(ClockFx.FILL);
            }
            float dp = android.content.res.Resources.getSystem().getDisplayMetrics().density;
            FBOX[0] = UBR.left; FBOX[1] = UBR.top; FBOX[2] = UBR.right; FBOX[3] = UBR.bottom;   // v138: shader space = the shape's own coords
            rgba(UL.colTop(), FC0); rgba(UL.colBot(), FC1); fill(fxMain);
            rgba(UL.colRed(), FC0); rgba(CosClock.shade(UL.colRed(), 0.80f), FC1); fill(fxRed);
            float glowR = Lucent.g("aodwp_cos_clock_glow_r", 26) * dp;
            float m = glowR * 2.5f + 8 * dp;
            FR.set(b); FR.inset(-m, -m);
            int l = (int) Math.floor(FR.left), t = (int) Math.floor(FR.top), r = (int) Math.ceil(FR.right), bt = (int) Math.ceil(FR.bottom);
            fxRaw.setPosition(l, t, r, bt);
            android.graphics.RecordingCanvas rc = fxRaw.beginRecording();
            try {
                rc.translate(-l, -t);
                drawGroup(rc, UL, HOURS, hf, top, 1f, 1f, 0f, am, ar, fxMain, fxRed);
                drawGroup(rc, UL2, MINUTES, hfM, topM, 1f, 1f, 0f, amM, amM, fxMain, fxRed);
            } finally { fxRaw.endRecording(); }
            float m2 = 8 * dp;
            if (uScene) m2 = Math.max(m2, SceneLight.shadowOff(dp) * 1.8f + 6 * dp);   // room for the soft shadow (as ClockFx)
            FR.set(b); FR.inset(-m2, -m2);
            int cl = (int) Math.floor(FR.left), ct = (int) Math.floor(FR.top), cr = (int) Math.ceil(FR.right), cb = (int) Math.ceil(FR.bottom);
            fxContent.setPosition(cl, ct, cr, cb);
            android.graphics.RecordingCanvas cc = fxContent.beginRecording();
            try { cc.translate(-cl, -ct); cc.drawRenderNode(fxRaw); } finally { fxContent.endRecording(); }
            android.graphics.RenderEffect le = null;
            if (uScene && light > 0.002f) {                 // the view's scene light (same snapshot), fading out with the morph
                SPOS[0] = 0f; SPOS[1] = 0f; U_SCREEN.mapPoints(SPOS);
                SBOX[0] = b.left - cl; SBOX[1] = b.top - ct; SBOX[2] = b.right - cl; SBOX[3] = b.bottom - ct;
                android.graphics.RuntimeShader ls = SceneLight.effectWp(dp, cl, ct, SPOS, SBOX, light);
                if (ls != null) le = android.graphics.RenderEffect.createRuntimeShaderEffect(ls, "content");
            }
            fxContent.setRenderEffect(le);
            if (glowA > 0.005f) {
                int gw = Math.max(1, (r - l) / 4), gh = Math.max(1, (bt - t) / 4);
                fxGlow.setPosition(0, 0, gw, gh);
                android.graphics.RecordingCanvas gc = fxGlow.beginRecording();
                try { gc.scale(0.25f, 0.25f); gc.translate(-l, -t); gc.drawRenderNode(fxRaw); } finally { fxGlow.endRecording(); }
                float gr = Math.max(1f, glowR / 4f);
                if (Math.abs(gr - fxLastR) > 0.4f) {
                    fxGlow.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(gr, gr, android.graphics.Shader.TileMode.DECAL));
                    fxLastR = gr;
                }
                fxGlow.setAlpha(Math.min(1f, glowA));
                cv.save(); cv.translate(l, t); cv.scale(4f, 4f); cv.drawRenderNode(fxGlow); cv.restore();
            }
            cv.drawRenderNode(fxContent);
            return true;
        } catch (Throwable e) { fxErr = true; Hook.log("wclock unlock fx: " + e); return false; }
    }
    private static void rgba(int c, float[] o) {
        o[0] = ((c >> 16) & 255) / 255f; o[1] = ((c >> 8) & 255) / 255f; o[2] = (c & 255) / 255f; o[3] = 1f;
    }
    private static void fill(android.graphics.RuntimeShader sh) {
        sh.setFloatUniform("c0", FC0); sh.setFloatUniform("c1", FC1); sh.setFloatUniform("box", FBOX);
        sh.setFloatUniform("sheen", -0.35f); sh.setFloatUniform("amt", 0f);
    }

    /** A damped spring 0 -> 1 (k stiffness, z damping ratio, v0 start velocity /s), starting after delay s. */
    static final class Spr {
        float k = 308f, z = 0.7f, v0 = 8.1f, delay, end = 0.6f, vmax = 1f;
        void set(float k, float z, float v0, float delay) {
            this.k = k; this.z = z; this.v0 = v0; this.delay = Math.max(0f, delay);
            float vm = 1e-3f, e = 0.2f;
            for (float t = 0.004f; t < 2.5f; t += 0.004f) {
                float v = (raw(t + 0.002f) - raw(t - 0.002f)) / 0.004f;
                if (v > vm) vm = v;
                if (Math.abs(raw(t) - 1f) > 0.002f || Math.abs(v) > 0.05f) e = t + 0.03f;
            }
            vmax = vm; end = Math.min(2f, e);
        }
        float raw(float t) {
            if (t <= 0f) return 0f;
            double w = Math.sqrt(k);
            if (z >= 0.999f) return (float) (1 - Math.exp(-w * t) * (1 + (w - v0) * t));
            double wd = w * Math.sqrt(1 - z * z), b = (z * w - v0) / wd;
            return (float) (1 - Math.exp(-z * w * t) * (Math.cos(wd * t) + b * Math.sin(wd * t)));
        }
        float at(float t) { t -= delay; return t <= 0f ? 0f : t >= end ? 1f : raw(t); }
        /** Velocity / its peak, -1..1 (0 before and after). */
        float vel(float t) {
            t -= delay;
            if (t <= 0f || t >= end) return 0f;
            float a = Math.max(0f, t - 0.002f);
            return Math.max(-1f, Math.min(1f, (raw(t + 0.002f) - raw(a)) / (t + 0.002f - a) / vmax));
        }
    }
}
