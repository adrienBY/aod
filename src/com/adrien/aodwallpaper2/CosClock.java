package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.View;

/**
 * ColorOS 16/17 big clock = KeyguardPersonalityClocks "CENTER_HORIZONTAL_SINGLE_CLOCK": four digits of OPPO's variable
 * font OPPOBigClock06.ttf (axes 'wght' 1..1000, 'HGHT' 1..1000; HGHT stretches the digits DOWNWARDS from a fixed top),
 * laid side by side at their (tabular) advance, centred, first digit in the accent red.
 * The home screen variant is the same clock with HGHT near its minimum and a "." between hours and minutes; the unlock
 * morph just animates HGHT (top edge fixed), exactly like the reference video.
 *
 * One instance per drawing view (it caches glyph paths + shaders and rebuilds only when an input changes).
 * Static part: font loading, variation-paint cache, and the SystemUI (NTClockView) entry points used by class Clock.
 */
final class CosClock {
    static final String MOD = "com.adrien.aodwallpaper2";
    static final String FONT = "OPPOBigClock06.ttf";
    // ---- values from KeyguardPersonalityClocks (OxygenOS 16 dump) ----
    static final int RED = 0xFFE32E27;              // res/values/colors.xml couiRedFifthNormal
    static final int H_LOCK = 800;                  // v47: lock pose stretched further than OPPO's 550 (user)
    static final int H_BIG = 550;                   // TextFontHeightUtil.j(): CENTER_HORIZONTAL max font height (phone)
    static final int H_SMALL = 50;                  // TextFontHeightUtil.l(): CENTER_HORIZONTAL min font height (small clock)
    // big_clock_center_horizontal_clock_time_text_size = 108dp (263 permille of a 411dp phone); the reference video's
    // clock ink spans ~77% of the screen width -> 285 permille (= 108dp on a ~380dp wide OPPO screen)
    static final int SIZE_PERMILLE = 285;
    static final float ASC = 0.70f;                 // font hhea ascent: TextView top = baseline - ascent

    // ---------------------------------------------------------------- font
    private static Typeface face;
    private static boolean tried, fallback;

    static synchronized Typeface face(Context c) {
        if (tried) return face;
        tried = true;
        try {
            face = new Typeface.Builder(c.createPackageContext(MOD, 0).getAssets(), FONT).build();
        } catch (Throwable t) { Hook.log("cos font (assets): " + t); }
        if (face == null) try {          // package visibility fallback: read the asset straight from the module APK
            java.io.InputStream in = CosClock.class.getClassLoader().getResourceAsStream("assets/" + FONT);
            if (in != null) {
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[8192]; int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                in.close();
                byte[] all = bo.toByteArray();
                java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocateDirect(all.length); bb.put(all); bb.flip();
                android.graphics.fonts.Font f = new android.graphics.fonts.Font.Builder(bb).build();
                face = new Typeface.CustomFallbackBuilder(new android.graphics.fonts.FontFamily.Builder(f).build()).build();
            }
        } catch (Throwable t) { Hook.log("cos font (classloader): " + t); }
        if (face == null) { fallback = true; Hook.log("cos font missing: fallback to stretched sans-serif"); }
        else {
            Paint p = new Paint(); p.setTypeface(face); p.setTextSize(1000f);
            Hook.log("cos font ok adv0=" + Math.round(p.measureText("0")) + " (expect 767)");
        }
        return face;
    }

    private static final java.util.LinkedHashMap<Integer, Paint> VAR =
        new java.util.LinkedHashMap<Integer, Paint>(32, 0.75f, true) {
            @Override protected boolean removeEldestEntry(java.util.Map.Entry<Integer, Paint> e) { return size() > 64; }
        };

    /** Paint with the variation applied; cached (a variation = a native typeface instance). */
    private static synchronized Paint varPaint(Typeface tf, int w, int h) {
        Integer k = (w << 11) | h | (tf == null ? 1 << 30 : 0);
        Paint p = VAR.get(k);
        if (p == null) {
            p = new Paint(Paint.ANTI_ALIAS_FLAG);
            if (tf != null) { p.setTypeface(tf); p.setFontVariationSettings("'wght' " + w + ", 'HGHT' " + h); }
            else { p.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
                   p.setFontVariationSettings("'wght' " + Math.max(100, Math.min(900, w))); }
            VAR.put(k, p);
        }
        return p;
    }

    static float lerp(float a, float b, float t) { return a + (b - a) * t; }
    static int lerpColor(int a, int b, float t) {
        int r = 0;
        for (int s = 0; s < 32; s += 8) r |= (Math.round(lerp((a >>> s) & 255, (b >>> s) & 255, t)) & 255) << s;
        return r;
    }
    static int shade(int c, float k) {
        return (c & 0xFF000000) | (Math.min(255, Math.round(((c >> 16) & 255) * k)) << 16)
            | (Math.min(255, Math.round(((c >> 8) & 255) * k)) << 8) | Math.min(255, Math.round((c & 255) * k));
    }

    // ---------------------------------------------------------------- instance (one per view)
    private static final String[] DIG = {"0", "1", "2", "3", "4", "5", "6", "7", "8", "9"};
    final Path[] glyph = {new Path(), new Path(), new Path(), new Path()};
    final RectF dot = new RectF();
    final RectF bounds = new RectF();
    float dotA;
    private final Path colon = new Path();
    private final RectF tmp = new RectF();
    private final Matrix mx = new Matrix();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Shader sMain, sRed;
    private float gt, gb; private boolean built;
    // last inputs
    private int kD = -1, kW, kH, kTop, kBot, kRed;
    private float kSize, kDot, kAnchor, kAlign, kY, kTrack;

    /**
     * @param dg      four digits
     * @param w       'wght' (1..1000), h 'HGHT' (1..1000)
     * @param size    text size px
     * @param dotT    0..1 "." between hours and minutes (home / small clock)
     * @param anchorX x the clock is aligned to, align 0.5 = centred on it, 0 = starts at it
     * @param top     y of the text box top (= baseline - ascent)
     * @param track   extra advance in em (negative = overlap)
     * @return true when the geometry changed
     */
    /** v42: horizontal room inside the clock view (view coords), set by pose() before build(); 0 = unlimited. */
    static float fitL, fitW;

    boolean build(Context c, int[] dg, int w, int h, float size, float dotT, float anchorX, float align, float top,
                  float track, int colTop, int colBot, int colRed) {
        int d = dg[0] * 1000 + dg[1] * 100 + dg[2] * 10 + dg[3];
        if (d == kD && w == kW && h == kH && size == kSize && dotT == kDot && anchorX == kAnchor && align == kAlign
            && top == kY && track == kTrack && colTop == kTop && colBot == kBot && colRed == kRed) return false;
        kD = d; kW = w; kH = h; kSize = size; kDot = dotT; kAnchor = anchorX; kAlign = align; kY = top; kTrack = track;
        kTop = colTop; kBot = colBot; kRed = colRed;
        Typeface tf = face(c);
        Paint p = varPaint(tf, w, h);
        p.setTextSize(size);
        float adv = p.measureText("0") + track * size;
        float dotS;
        if (!fallback) { p.getTextPath(":", 0, 1, 0, 0, colon); colon.computeBounds(tmp, true); dotS = tmp.width(); }
        else dotS = (0.054f + 0.000176f * w) * size;
        if (!(dotS > 0)) dotS = (0.054f + 0.000176f * w) * size;
        dotS *= 0.7f;                                   // home "." is smaller than the colon dot (reference f155)
        float gap = dotT * dotS * 1.7f;
        float total = 4 * adv - track * size + gap;
        float maxW = fitW > 0 ? fitW : Float.MAX_VALUE;  // v42: never wider than the clock view (it clipped the last digit)
        if (total > maxW && total > 0) {
            float k = maxW / total;
            size *= k; p.setTextSize(size);
            adv = p.measureText("0") + track * size; dotS *= k; gap *= k;
            total = 4 * adv - track * size + gap;
        }
        float x0 = anchorX - total * align;
        if (fitW > 0) x0 = Math.max(fitL, Math.min(x0, fitL + fitW - total));
        float base = top + ASC * size;
        // fallback font: stretch the light sans digits (~0.71 em) downwards to the height OPPOBigClock06 has at this
        // HGHT (measured: 0.915 em at HGHT 50, 2.54 em at 550, ~linear)
        float stretch = fallback ? Math.max(1f, (0.915f + (h - 50) * 0.00325f) / 0.71f) : 1f;
        float minBottom = Float.MAX_VALUE;
        bounds.setEmpty();
        for (int i = 0; i < 4; i++) {
            float x = x0 + i * adv + (i >= 2 ? gap : 0f);
            p.getTextPath(DIG[dg[i] % 10], 0, 1, x, base, glyph[i]);
            if (stretch != 1f) { mx.setScale(1f, stretch, 0, base - 0.71f * size); glyph[i].transform(mx); }
            glyph[i].computeBounds(tmp, true);
            minBottom = Math.min(minBottom, tmp.bottom);
            bounds.union(tmp);
        }
        dotA = Math.max(0f, Math.min(1f, dotT * 1.4f - 0.2f));
        if (dotA > 0f) {
            float cx = x0 + 2 * adv + gap / 2f - track * size / 2f;
            dot.set(cx - dotS / 2f, minBottom - dotS, cx + dotS / 2f, minBottom);
            bounds.union(dot);
        }
        if (!bounds.isEmpty()) {                       // v45: the top of the digits never moves, only the height changes
            float dy = top - bounds.top;
            if (dy != 0f) {
                for (int i = 0; i < 4; i++) glyph[i].offset(0f, dy);
                dot.offset(0f, dy);
                bounds.offset(0f, dy);
            }
        }
        gt = bounds.top; gb = Math.max(bounds.bottom, gt + 1f);
        sMain = sRed = null;                            // gradients are made lazily: ClockFx draws with its own shaders
        built = true;
        return true;
    }

    void draw(Canvas cv, float alpha) { draw(cv, alpha, alpha); }
    int colTop() { return kTop; }
    int colBot() { return kBot; }
    int colRed() { return kRed; }
    /** Same as draw() with other fill shaders (ClockFx). */
    void drawWith(Canvas cv, float aMain, float aRed, Shader main, Shader red) {
        if (!built) return;
        fill.setDither(true);
        drawShaders(cv, aMain, aRed, main, red);
    }

    /** alphaMain for digits 2-4 and the dot, alphaRed for the first (accent) digit. */
    void draw(Canvas cv, float alphaMain, float alphaRed) {
        if (!built) return;
        if (sMain == null) {
            sMain = new LinearGradient(0, gt, 0, gb, kTop, kBot, Shader.TileMode.CLAMP);
            sRed = new LinearGradient(0, gt, 0, gb, kRed, shade(kRed, 0.80f), Shader.TileMode.CLAMP);
        }
        drawShaders(cv, alphaMain, alphaRed, sMain, sRed);
    }

    private void drawShaders(Canvas cv, float alphaMain, float alphaRed, Shader sMain, Shader sRed) {
        int a = Math.round(255 * Math.max(0f, Math.min(1f, alphaMain)));
        int ar = Math.round(255 * Math.max(0f, Math.min(1f, alphaRed)));
        fill.setColor(0xFF000000);
        if (ar > 0) { fill.setShader(sRed); fill.setAlpha(ar); cv.drawPath(glyph[0], fill); }
        if (a > 0) {
            fill.setShader(sMain); fill.setAlpha(a);
            for (int i = 1; i < 4; i++) cv.drawPath(glyph[i], fill);
            if (dotA > 0f) {
                fill.setAlpha(Math.round(a * dotA));
                float r = dot.width() * 0.5f;
                cv.drawRoundRect(dot, r, r, fill);
            }
        }
        fill.setShader(null);
    }

    /** Text box top for a given text size (glyphs sit (ASC - 0.672) em lower). */
    float bottom() { return bounds.bottom; }

    // ---------------------------------------------------------------- shared helpers
    /** Screen position of v from layout only (ignores transient translations/scales of v and its ancestors). */
    static void basePos(View v, float[] out) {
        float x = 0, y = 0; View c = v;
        while (true) {
            x += c.getLeft(); y += c.getTop();
            android.view.ViewParent p = c.getParent();
            if (!(p instanceof View)) break;
            View pv = (View) p; x -= pv.getScrollX(); y -= pv.getScrollY(); c = pv;
        }
        int[] l = LOC; l[0] = 0; l[1] = 0;            // main thread only (both callers draw/layout on it)
        try { c.getLocationOnScreen(l); } catch (Throwable t) { }
        out[0] = x + l[0] - c.getLeft(); out[1] = y + l[1] - c.getTop();
    }
    private static final int[] LOC = new int[2];

    static int[] digits(Context c) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        int h = cal.get(java.util.Calendar.HOUR_OF_DAY);
        if (!android.text.format.DateFormat.is24HourFormat(c)) { h = h % 12; if (h == 0) h = 12; }
        int m = cal.get(java.util.Calendar.MINUTE);
        return new int[]{h / 10, h % 10, m / 10, m % 10};
    }

    // ================================================================ SystemUI lock clock (called from class Clock)
    static boolean lockOn() { return Lucent.g("aodwp_cos_clock", 1) == 1; }

    /** Per NTClockView state: renderer, height-measure renderer, normal<->small morph. */
    static final class St {
        final CosClock draw = new CosClock(), meas = new CosClock();
        float small = -1f, from; long t0; boolean target, animating;
        // v45 wake stretch: 0 = AOD pose (short, thin), 1 = lock pose; measured on the reference (f42-f82)
        float wake = -1f, wFrom, wVel, wV; long wT0; boolean wTarget, wAnim;
        // v47: doze transform pinning, sub-step height scale, GPU effects
        final Matrix follow = new Matrix();
        float ySc = 1f, yTop, pxRange;
        Object fx; boolean fxActive;
        // v48: clean AOD pop-in after locking from home
        boolean hasFollow, appear, slept; long goneSeen, fadeAt, sceneSeen;
        final float[] pos = new float[2];
        float hlEff = -1f; long hlT; boolean hlMov;             // v57 depth readability height
        int published = Integer.MIN_VALUE;
    }
    static final java.util.WeakHashMap<View, St> ST = new java.util.WeakHashMap<>();
    static boolean loggedLock;

    static St st(View v) { St s = ST.get(v); if (s == null) { s = new St(); ST.put(v, s); } return s; }

    /** OPPOBigClock06 digit height in em for a HGHT value (measured: 0.915 em at 50, 2.535 at 550, ~linear). */
    static float em(float hght) { return Math.max(0.3f, 0.915f + (hght - 50f) * 0.00325f); }

    static final Matrix MM = new Matrix(), MD = new Matrix(), MI = new Matrix();
    /** local -> screen matrix of v including every translation/scale of v and its ancestors. */
    static void screenMatrix(View v, Matrix out) {
        out.reset();
        View c = v;
        while (true) {
            android.view.ViewParent p = c.getParent();
            if (!(p instanceof View)) {
                int[] l = LOC; l[0] = 0; l[1] = 0;
                try { c.getLocationOnScreen(l); } catch (Throwable t) { }
                out.postTranslate(l[0], l[1]);
                return;
            }
            View pv = (View) p;
            out.postConcat(c.getMatrix());
            out.postTranslate(c.getLeft() - pv.getScrollX(), c.getTop() - pv.getScrollY());
            c = pv;
        }
    }
    /**
     * v47: keeps the clock where it is on the lock screen while dozing. SystemUI moves/scales the clock container between
     * the lock and AOD positions (and for burn-in) - that is cancelled so the top of the digits never moves; awake, every
     * transform (swipe up etc.) is followed as before. Burn-in protection on AOD becomes a small horizontal-only drift.
     */
    static void pin(View v, Canvas cv, St s, float d) {
        if (Lucent.g("aodwp_cos_clock_pin", 1) != 1) return;
        screenMatrix(v, MM);
        if (d <= 0f) {
            // v48: learn the position only at rest on the lock screen (not mid swipe / unlock / fade-in animations)
            if (goneAt <= s.goneSeen && alphaChain(v) > 0.99f) { s.follow.set(MM); s.follow.preTranslate(-s.pos[0], -s.pos[1]); s.hasFollow = true; }
            return;
        }
        if (!s.hasFollow) return;
        MD.set(s.follow); MD.preTranslate(s.pos[0], s.pos[1]);
        int mod = minuteOfDay();
        float dp = v.getResources().getDisplayMetrics().density;
        MD.postTranslate(((mod * 7) % 9 - 4) * Lucent.g("aodwp_cos_clock_burn", 10) / 10f * dp * d, 0f);
        if (!MM.invert(MI)) return;
        MI.preConcat(MD);
        if (!MI.isIdentity()) cv.concat(MI);
    }

    // minute of day, refreshed every 5 s (a Calendar per frame was a steady allocation during AOD/doze animations)
    private static final java.util.Calendar CAL = java.util.Calendar.getInstance();
    private static long modAt = -100000; private static int modV;
    static int minuteOfDay() {
        long now = SystemClock.uptimeMillis();
        if (now - modAt > 5000) {
            modAt = now; CAL.setTimeInMillis(System.currentTimeMillis());
            modV = CAL.get(java.util.Calendar.HOUR_OF_DAY) * 60 + CAL.get(java.util.Calendar.MINUTE);
        }
        return modV;
    }

    static float alphaChain(View v) {
        float a = 1f;
        for (Object c = v; c instanceof View; c = ((View) c).getParent()) a *= ((View) c).getAlpha();
        return a;
    }

    static float sstep(float x) { x = x < 0f ? 0f : (x > 1f ? 1f : x); return x * x * (3f - 2f * x); }

    /** Damped spring (analytic, retargetable): from s.wFrom with velocity s.wVel at s.wT0 towards tgt. out = {pos, vel}. */
    static void spring(St s, float tgt, long now, float[] out) {
        boolean wake = tgt > 0.5f;
        float resp = Math.max(50, Lucent.g(wake ? "aodwp_cos_clock_wake_ms" : "aodwp_cos_clock_sleep_ms", wake ? 620 : 460)) / 1000f;
        float z = Math.max(5, Lucent.g(wake ? "aodwp_cos_clock_wake_damp" : "aodwp_cos_clock_sleep_damp", wake ? 52 : 78)) / 100f;
        double w0 = 2 * Math.PI / resp, t = (now - s.wT0) / 1000.0, y0 = s.wFrom - tgt, v0 = s.wVel, y, v;
        if (z < 1f) {
            double wd = w0 * Math.sqrt(1 - z * z), e = Math.exp(-z * w0 * t), c = Math.cos(wd * t), sn = Math.sin(wd * t);
            double B = (v0 + z * w0 * y0) / wd;
            y = e * (y0 * c + B * sn);
            v = e * (-z * w0 * (y0 * c + B * sn) + wd * (B * c - y0 * sn));
        } else {
            double e = Math.exp(-w0 * t), k = v0 + w0 * y0;
            y = (y0 + k * t) * e; v = (v0 - w0 * k * t) * e;
        }
        out[0] = (float) (tgt + y); out[1] = (float) v;
    }
    static final float[] SP = new float[2];

    /** Advances the AOD<->lock stretch (springy, overshoots a little); out = {weight progress, height progress}. */
    static void wakeT(St s, float d, float[] out) {
        boolean tg = d < 0.5f;
        long now = SystemClock.uptimeMillis();
        if (s.wake < 0f) { s.wake = tg ? 1f : 0f; s.wVel = 0f; s.wTarget = tg; s.wAnim = false; }
        if (tg != s.wTarget) {                                  // retarget from the current position and velocity
            if (s.wAnim) { spring(s, s.wTarget ? 1f : 0f, now, SP); s.wFrom = SP[0]; s.wVel = SP[1]; }
            else { s.wFrom = s.wake; s.wVel = 0f; }
            s.wTarget = tg; s.wT0 = now; s.wAnim = true;
        }
        float tgt = s.wTarget ? 1f : 0f;
        if (s.wAnim) {
            spring(s, tgt, now, SP);
            s.wake = SP[0]; s.wV = SP[1];
            if (Math.abs(SP[0] - tgt) < 0.002f && Math.abs(SP[1]) < 0.02f && now - s.wT0 > 120) { s.wake = tgt; s.wAnim = false; s.wV = 0f; }
        }
        out[0] = Math.max(0f, Math.min(1f, s.wake));
        out[1] = s.wake;                                        // height may overshoot: the bottom bounces, the top stays
    }
    static final float[] WK = new float[2];

    static float smallT(St s, boolean normal) {
        boolean tg = !normal;
        long now = SystemClock.uptimeMillis();
        if (s.small < 0f) { s.small = tg ? 1f : 0f; s.target = tg; s.animating = false; return s.small; }
        if (tg != s.target) { s.target = tg; s.from = s.small; s.t0 = now; s.animating = true; }
        if (!s.animating) return s.small;
        float t = Math.min(1f, (now - s.t0) / (float) Math.max(1, Lucent.g("aodwp_cos_clock_morph_ms", 380)));
        float u = 1f - t, e = 1f - u * u * u;            // ease-out cubic
        s.small = lerp(s.from, tg ? 1f : 0f, e);
        if (t >= 1f) s.animating = false;
        return s.small;
    }

    /** Lays the clock out for view v: sm = small-clock amount (0 big, 1 small), d = doze amount. */
    static void pose(CosClock cc, View v, int[] dg, float d, float sm, St s) {
        android.util.DisplayMetrics dm = v.getResources().getDisplayMetrics();
        float dp = dm.density;
        int sw = Math.min(dm.widthPixels, dm.heightPixels);
        basePos(v, s.pos);
        {   // visible part of the view on screen, minus a small margin
            float l = Math.max(0f, -s.pos[0]) , r = Math.min(v.getWidth(), dm.widthPixels - s.pos[0]);
            float m = 14 * dp;
            fitL = l + m; fitW = Math.max(0f, r - l - 2 * m);
        }
        int wL = Lucent.g("aodwp_cos_clock_wght", 560);
        int wA = Lucent.g("aodwp_cos_clock_aod_wght", wL);     // v46: same stroke width as the lock clock
        int hL = Lucent.g("aodwp_cos_clock_hght", H_LOCK);
        int hA = Lucent.g("aodwp_cos_clock_aod_hght", 360);   // v45: AOD height ~67% of the lock one (reference), same top
        int hS = Lucent.g("aodwp_cos_clock_small_hght", H_SMALL);
        float size = sw * Lucent.g("aodwp_cos_clock_size", SIZE_PERMILLE) / 1000f;
        float sizeS = size * Lucent.g("aodwp_cos_clock_small", 55) / 100f;
        // v42: unlock stretch - squash into the home clock pose in sync with the launcher layer (reference f106-f127)
        float u = unlockT();
        float ew, eh;
        if (cc == s.meas) { ew = eh = 1f; }                       // v47: layout always reserves the lock pose (nothing jumps or clips)
        else { wakeT(s, d, WK); ew = WK[0]; eh = WK[1]; }
        float wf = lerp(lerp(wA, wL, ew), Lucent.g("aodwp_cos_hclock_wght", 700), u);
        float hLd = hL;                                            // v57: depth mode stretches less when the subject would hide it
        if (cc == s.draw) {
            float tg = DepthClock.lockHght(hL);
            long now = SystemClock.uptimeMillis();
            if (s.hlEff < 0f) s.hlEff = tg;
            else if (s.hlEff != tg) {
                float k = 1f - (float) Math.exp(-Math.max(0, now - s.hlT) / 220f);
                s.hlEff += (tg - s.hlEff) * Math.min(1f, k);
                if (Math.abs(tg - s.hlEff) < 0.5f) s.hlEff = tg;
            }
            s.hlT = now; s.hlMov = s.hlEff != tg; hLd = s.hlEff;
        }
        float hf = lerp(lerp(lerp(hA, hLd, eh), hS, sm), Lucent.g("aodwp_cos_hclock_hght", 1), u);
        int w = Math.max(1, Math.min(1000, Math.round(wf / 10f) * 10));
        int h = Math.max(1, Math.min(1000, Math.round(hf / 5f) * 5));
        if (cc == s.draw) s.ySc = fallback ? 1f : em(Math.max(1f, Math.min(1000f, hf))) / em(h);   // sub-step: smooth bounce tail
        size = lerp(size, size * Lucent.g("aodwp_cos_hclock_scale", 90) / 100f, u);
        float topBig = Math.max(0f, Lucent.g("aodwp_cos_clock_top", 128) * dp - s.pos[1]);
        float topSmall = Lucent.g("aodwp_cos_clock_small_top", 4) * dp;
        float anchorBig = dm.widthPixels / 2f + Lucent.g("aodwp_cos_clock_dx", 0) * dp - s.pos[0];
        float anchorSmall = Lucent.g("aodwp_cos_clock_small_x", 0) * dp;
        cc.build(v.getContext(), dg, w, h, lerp(size, sizeS, sm), Math.max(Lucent.g("aodwp_cos_clock_dot", 1) == 1 ? 1f : 0f, Math.max(sm, u)), lerp(anchorBig, anchorSmall, sm), lerp(0.5f, 0f, sm),
            lerp(topBig, topSmall, sm), Lucent.g("aodwp_cos_clock_track", 0) / 1000f,
            Lucent.g("aodwp_cos_clock_color", 0xFFF4F4F6), Lucent.g("aodwp_cos_clock_color2", 0xFFB4B8C1),
            Lucent.g("aodwp_cos_clock_accent", RED));
        if (cc == s.draw) {
            s.yTop = lerp(topBig, topSmall, sm);
            s.pxRange = Math.max(0f, em(hLd) - em(hA)) * lerp(size, sizeS, sm);
            if (sm == 0f && d == 0f && u == 0f && DepthClock.on())
                DepthClock.geom(s.pos[0] + cc.bounds.left, s.pos[0] + cc.bounds.right, s.pos[1] + cc.bounds.top, size, hA, hL);
        }
        if (sm == 0f && d == 0f && u == 0f) publish(v, s, Math.round(s.pos[1] + topBig));
    }

    // ---- v42 unlock stretch (driven from Hook.sendGoingAway) ----
    static volatile long unlockAt, goneAt;
    /** v77: start (power press) of SystemUI's screen-off scene (Scene.java): the AOD clock plays its appear animation from here, while the display is still on. */
    static volatile long sceneAt;

    /** Product of the view's and all its parents' alpha (0 if any is not VISIBLE or the window is not visible). */
    static float effAlpha(android.view.View v) {
        try {
            if (v.getWindowVisibility() != android.view.View.VISIBLE) return 0f;
            float a = 1f;
            Object p = v;
            while (p instanceof android.view.View) {
                android.view.View x = (android.view.View) p;
                if (x.getVisibility() != android.view.View.VISIBLE) return 0f;
                a *= x.getAlpha();
                if (a < 0.01f) return 0f;
                p = x.getParent();
            }
            return a;
        } catch (Throwable t) { return 1f; }
    }
    static java.lang.ref.WeakReference<View> lockView;
    static final android.view.animation.PathInterpolator UNLOCK_EASE = new android.view.animation.PathInterpolator(0.3f, 0f, 0.1f, 1f);
    static void onUnlock() {
        goneAt = SystemClock.uptimeMillis();                     // v48: keyguard dismissed -> next appearance is a fresh one
        sceneAt = 0;
        if (Lucent.g("aodwp_cos_clock", 1) != 1) return;
        if (Lucent.g("aodwp_cos_hclock", 0) != 1) return;       // v46: no squash/thicken on unlock unless the home clock is on
        unlockAt = SystemClock.uptimeMillis();
        final View v = lockView == null ? null : lockView.get();
        if (v != null) try { v.post(new Runnable() { public void run() { v.postInvalidateOnAnimation(); } }); } catch (Throwable t) { Hook.log("cos unlock post: " + t); }
    }
    /** 0 = lock pose, 1 = home pose. Resets itself once the keyguard is long gone. */
    static float unlockT() {
        long at = unlockAt;
        if (at == 0) return 0f;
        long dt = SystemClock.uptimeMillis() - at;
        int ms = Math.max(1, Lucent.g("aodwp_cos_hclock_morph_ms", 420));
        if (dt > ms + 1500) { unlockAt = 0; return 0f; }
        return UNLOCK_EASE.getInterpolation(Math.min(1f, dt / (float) ms));
    }

    /** Effective screen top of the big lock clock, for the launcher layer's unlock morph (written only on change). */
    static void publish(View v, final St s, final int y) {
        if (y == s.published) return;
        s.published = y;
        final android.content.Context c = v.getContext().getApplicationContext();
        Runnable r = new Runnable() { public void run() {
            try { android.provider.Settings.Global.putInt(c.getContentResolver(), "aodwp_cos_clock_eff", y); }
            catch (Throwable t) { Hook.log("cos publish: " + t); }
        }};
        if (Clock.bg != null) Clock.bg.post(r); else new Thread(r).start();
    }

    private static java.lang.reflect.Field fNormal; private static boolean fNormalTried;
    /** NTClockView.normalSize (reflection cached: this runs every frame and every layout). */
    static boolean normal(View v) {
        try {
            if (fNormal == null && !fNormalTried && Clock.base != null) {
                fNormalTried = true;
                fNormal = Clock.base.getDeclaredField("normalSize"); fNormal.setAccessible(true);
            }
            return fNormal == null || !Boolean.FALSE.equals(fNormal.get(v));
        } catch (Throwable t) { return true; }
    }

    /** NTClockView.onDraw replacement body (inside the depth-mask layer when that is on). */
    static void drawLock(View v, Canvas cv, int[] dg, float d) {
        St s = st(v);
        if (lockView == null || lockView.get() != v) lockView = new java.lang.ref.WeakReference<>(v);
        // v48: first draw after the keyguard was dismissed (e.g. locking from home): show the AOD clock directly in its
        // final pose/place - no lock->AOD shrink, no glow, no keyguard slide - until the screen is woken.
        boolean awake = Clock.interactive(v);
        long ga = goneAt;
        if (!awake && ga > s.goneSeen && SystemClock.uptimeMillis() - ga > 400) {   // dozing again since the last unlock
            s.goneSeen = ga;
            s.appear = true;
            s.wake = -1f; s.wT0 = 0; s.fxActive = false; s.small = -1f; s.fadeAt = SystemClock.uptimeMillis();
        }
        // v77: SystemUI owns the screen-off scene (Scene.java): the clock appears from the power press, the display still awake
        long sa = sceneAt; boolean hold = false;
        if (sa != 0) {
            long age = SystemClock.uptimeMillis() - sa;
            if (age > 4000) sceneAt = 0;
            else {
                if (s.sceneSeen != sa) {
                    s.sceneSeen = sa; s.slept = false; s.appear = true; s.goneSeen = goneAt;
                    s.wake = -1f; s.wT0 = 0; s.fxActive = false; s.small = -1f; s.fadeAt = Math.max(sa, SystemClock.uptimeMillis() - 16);   // v77g: fade from the first VISIBLE frame (the shade shows ~0.5 s in)
                }
                if (!awake) s.slept = true;
                hold = !s.slept;
            }
        }
        if (awake && !hold) s.appear = false;
        if (s.appear) d = 1f;
        float sm = smallT(s, normal(v));
        pose(s.draw, v, dg, d, sm, s);
        float alpha = lerp(Lucent.g("aodwp_cos_clock_alpha", 255) / 255f, Lucent.g("aodwp_cos_clock_aod_alpha", 220) / 255f, d);
        float u = unlockT();
        float aMain = lerp(alpha, Lucent.g("aodwp_cos_hclock_alpha", 150) / 255f, u);
        float aRed = lerp(alpha, Lucent.g("aodwp_cos_hclock_red_alpha", 215) / 255f, u);
        float grow = 1f;                                           // v71: AOD clock grows in from slightly larger (lock implode)
        if (s.fadeAt != 0) {                                       // v49: soft fade-in when the AOD clock appears after home
            // v76: OxygenOS 16 PanoramicScreenOffAnimFromUnlock: 60 ms delay, then alpha 0->1 on the 320 spring and scale
            // 1.10 -> 0.95 on the soft 110 spring, 700 ms (we end at our own size: start 1.10/0.95 = 116 %).
            boolean oos = Lucent.g("aodwp_lockfx", 1) == 1 && Lucent.g("aodwp_lockfx_style", 1) == 1;
            // v77j: the lock screen draws the clock while a parent is still at alpha 0 / not shown (~0.5 s): hold the
            // fade's start until the clock is really visible, so it fades in instead of popping in fully faded-in
            if (oos && sceneAt != 0 && effAlpha(v) < 0.5f) s.fadeAt = Math.max(s.fadeAt, SystemClock.uptimeMillis());
            float t = (SystemClock.uptimeMillis() - s.fadeAt - Lucent.g("aodwp_cos_clock_fadein_delay", oos ? 60 : 0))
                    / (float) Math.max(1, Lucent.g("aodwp_cos_clock_fadein_ms", oos ? 700 : 550));
            if (t >= 1f) s.fadeAt = 0;
            else if (oos) {
                float tc = Math.max(0f, t);
                float f = OSpring.ALPHA.getInterpolation(tc); aMain *= f; aRed *= f;
                float g0 = Lucent.g("aodwp_lockfx_clock_scale", 116) / 100f;
                grow = g0 + (1f - g0) * OSpring.SCALE.getInterpolation(tc);
            } else {
                float f = sstep(t); aMain *= f; aRed *= f;
                if (Lucent.g("aodwp_lockfx", 1) == 1) {
                    float tc = Math.max(0f, t), k = 1f - tc;
                    grow = 1f + (Lucent.g("aodwp_lockfx_clock_scale", 112) / 100f - 1f) * k * k * k;
                }
            }
        }
        // v52: depth mode - the clock goes behind the wallpaper subject as it stretches from AOD to lock
        float dep = 0f;
        try { dep = DepthClock.amount(v, s.wake, u, awake); } catch (Throwable t) { dep = 0f; }
        int layer = dep > 0.002f ? cv.saveLayer(null, null) : -1;
        int save = cv.save();
        try {                                                      // never leave the canvas stack unbalanced
            pin(v, cv, s, d);
            if (grow != 1f) cv.scale(grow, grow, s.draw.bounds.centerX(), s.draw.bounds.centerY());
            if (Math.abs(s.ySc - 1f) > 0.0005f) cv.scale(1f, s.ySc, 0f, s.yTop);
            if (!ClockFx.draw(v, cv, s, aMain, aRed, d, s.pxRange)) s.draw.draw(cv, aMain, aRed);
        } finally { cv.restoreToCount(save); }
        if (layer >= 0) { try { DepthClock.cut(v, cv, dep); } catch (Throwable ignored) {} cv.restoreToCount(layer); }
        if (s.animating || s.wAnim || s.fxActive || s.fadeAt != 0 || s.hlMov || (unlockAt != 0 && u < 1f)) {
            SceneLight.busyUntil = SystemClock.uptimeMillis() + 500;
            v.postInvalidateOnAnimation();
        }
        if (!loggedLock) { loggedLock = true;
            Hook.log("cos clock: view base " + (int) s.pos[0] + "," + (int) s.pos[1] + " w=" + v.getWidth()
                + " clock " + s.draw.bounds.toShortString() + " doze=" + d + " small=" + sm); }
    }

    /** NTClockView.getClockHeight replacement (target pose, not the animated one). */
    static int lockHeight(View v, int[] dg, float d) {
        St s = st(v);
        pose(s.meas, v, dg, d, normal(v) ? 0f : 1f, s);
        float extra = s.meas.bounds.height() * 0.07f;             // v47: room for the overshoot + bloom (no clipping)
        return (int) Math.ceil(s.meas.bottom() + extra + Lucent.g("aodwp_cos_clock_bottom", 12) * v.getResources().getDisplayMetrics().density);
    }
}
