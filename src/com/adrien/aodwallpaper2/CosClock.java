package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.BitmapShader;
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

    /** v84: the module app (editor) uses this class too, where the Xposed API (and so class Hook) doesn't exist. */
    static void clog(String m) { try { Hook.log(m); } catch (Throwable ignored) {} }

    /** v112 Glass font: Bodoni Moda (SIL OFL, assets/GlassClock_OFL.txt) - a Didone like HyperOS 4's clock face. */
    static final String GFONT = "GlassClock.ttf";
    static final float G_DH = 0.76f;                     // its digit height in em (measured)
    private static Typeface gface; private static boolean gtried;
    static synchronized Typeface glassFace(Context c) {
        if (gtried) return gface;
        gtried = true;
        try { gface = new Typeface.Builder(c.createPackageContext(MOD, 0).getAssets(), GFONT).build(); }
        catch (Throwable t) { clog("glass font (assets): " + t); }
        if (gface == null) try {
            java.io.InputStream in = CosClock.class.getClassLoader().getResourceAsStream("assets/" + GFONT);
            if (in != null) {
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[8192]; int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                in.close();
                byte[] all = bo.toByteArray();
                java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocateDirect(all.length); bb.put(all); bb.flip();
                android.graphics.fonts.Font f = new android.graphics.fonts.Font.Builder(bb).build();
                gface = new Typeface.CustomFallbackBuilder(new android.graphics.fonts.FontFamily.Builder(f).build()).build();
            }
        } catch (Throwable t) { clog("glass font (classloader): " + t); }
        clog(gface == null ? "glass font missing" : "glass font ok");
        return gface;
    }
    private static Paint glassPaint(Typeface tf, int w) {
        int wg = Math.max(400, Math.min(900, w));
        int op = Math.max(6, Math.min(96, gOpsz));        // v114: opsz 6 = the heavy-hairline cut (96 vanished into outlines)
        Integer k = (1 << 29) | (op << 12) | wg;
        Paint p;
        synchronized (VAR) { p = VAR.get(k); }
        if (p != null) return p;
        p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(tf); p.setFontVariationSettings("'wght' " + wg + ", 'opsz' " + op);
        synchronized (VAR) { Paint q = VAR.get(k); if (q != null) return q; VAR.put(k, p); }
        return p;
    }

    private static Paint P100; private static int p100W = -1, p100O = -1;
    private static synchronized Paint p100(Typeface tf, int w) {
        if (P100 == null || p100W != w || p100O != gOpsz) { P100 = new Paint(glassPaint(tf, w)); P100.setTextSize(100f); p100W = w; p100O = gOpsz; }
        return P100;
    }

    static synchronized Typeface face(Context c) {
        if (tried) return face;
        tried = true;
        try {
            face = new Typeface.Builder(c.createPackageContext(MOD, 0).getAssets(), FONT).build();
        } catch (Throwable t) { clog("cos font (assets): " + t); }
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
        } catch (Throwable t) { clog("cos font (classloader): " + t); }
        if (face == null) { fallback = true; clog("cos font missing: fallback to stretched sans-serif"); }
        else {
            Paint p = new Paint(); p.setTypeface(face); p.setTextSize(1000f);
            clog("cos font ok adv0=" + Math.round(p.measureText("0")) + " (expect 767)");
        }
        return face;
    }

    private static final java.util.LinkedHashMap<Integer, Paint> VAR =
        new java.util.LinkedHashMap<Integer, Paint>(32, 0.75f, true) {
            @Override protected boolean removeEldestEntry(java.util.Map.Entry<Integer, Paint> e) { return size() > 512; }   // v109: a morph path + the wake stretch overflowed 64
        };

    /** Paint with the variation applied; cached (a variation = a native typeface instance). */
    // v109: the native typeface is made OUTSIDE the lock (the warm thread used to hold it ~2 ms per Paint while the
    // wallpaper thread waited for its own, cached one -> 25-60 ms frames during the unlock morph)
    private static Paint varPaint(Typeface tf, int w, int h) {
        Integer k = (w << 11) | h | (tf == null ? 1 << 30 : 0);
        Paint p;
        synchronized (VAR) { p = VAR.get(k); }
        if (p != null) return p;
        p = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (tf != null) { p.setTypeface(tf); p.setFontVariationSettings("'wght' " + w + ", 'HGHT' " + h); }
        else { p.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
               p.setFontVariationSettings("'wght' " + Math.max(100, Math.min(900, w))); }
        synchronized (VAR) { Paint q = VAR.get(k); if (q != null) return q; VAR.put(k, p); }
        return p;
    }
    static boolean hasPaint(int w, int h) { Integer k = (w << 11) | h; synchronized (VAR) { return VAR.containsKey(k); } }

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
    /** v110: which parts draw - bits 0-3 the digits, 16 the dot (the morphs draw hours and minutes on two springs). */
    int mask = 31;
    /** v111 "Glass" style (HyperOS 4): a see-through fill and a bright edge. Per process, read with the other settings. */
    static volatile boolean gOn; static volatile float gFill = 0.40f, gRim = 0.55f, gRimW = 0.005f;
    static volatile int gOpsz = 6; static volatile float gBold = 0.047f;   // v114: glass cut + even emboldening (of size)
    /** v114: digit d of the glass font at text size 100, emboldened by a pen that is round AFTER the clock's anisotropic
     *  stretch (ratio = vertical / horizontal stretch), so every stroke gains the same width on screen. Cached: path ops
     *  cost ~1 ms, the morphs rebuild the layout every frame. */
    private static final java.util.LinkedHashMap<Long, Path> BOLD = new java.util.LinkedHashMap<Long, Path>(64, 0.75f, true) {
        protected boolean removeEldestEntry(java.util.Map.Entry<Long, Path> e) { return size() > 96; } };
    private static final Paint BP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Matrix BM = new Matrix();
    static Path boldDigit(Paint p100, int wg, int d, float ratio, float w100) {
        int rq = Math.max(1, Math.min(4000, Math.round(ratio * 20f))), wq = Math.max(0, Math.min(4000, Math.round(w100 * 4f)));
        long key = ((long) wg << 48) | ((long) gOpsz << 40) | ((long) d << 32) | ((long) rq << 16) | wq;
        synchronized (BOLD) {
        Path c = BOLD.get(key); if (c != null) return c;
        Path g = new Path(), st = new Path();
        p100.getTextPath(DIG[d], 0, 1, 0f, 0f, g);
        if (wq > 0) {
            float r = rq / 20f;
            BM.setScale(1f, r); g.transform(BM);
            BP.setStyle(Paint.Style.STROKE); BP.setStrokeJoin(Paint.Join.ROUND); BP.setStrokeWidth(wq / 4f);
            BP.getFillPath(g, st);
            if (!g.op(st, Path.Op.UNION)) g.addPath(st);
            BM.setScale(1f, 1f / r); g.transform(BM);
        }
        BOLD.put(key, g);
        return g;
        }
    }
    static volatile boolean gAccent;
    static void glassRead(int style, int fill, int rim, int rimW) {
        gOn = style == 1; gFill = fill / 100f; gRim = rim / 100f; gRimW = rimW / 10000f;
    }
    static volatile boolean gDigits = true;
    static void glassCut(int opsz, int bold, int digits) { gOpsz = Math.max(6, Math.min(96, opsz)); gBold = Math.max(0, Math.min(200, bold)) / 1000f; gDigits = digits == 1; }
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG), inner = new Paint(Paint.ANTI_ALIAS_FLAG);
    private android.graphics.BlurMaskFilter innerBlur; private float innerBlurR;
    private float lastSize;
    final RectF dot = new RectF();
    final RectF bounds = new RectF();
    boolean aodPose;                                   // v81: WallClock's copy: always the AOD pose
    float dotA;
    private final Path colon = new Path();
    private final RectF tmp = new RectF();
    private final Matrix mx = new Matrix();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    // v89: material on the digits (own paint + shader: the clock is also drawn by the wallpaper thread). matK = 1 - doze, set per draw.
    float matK;
    private final Paint matP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private BitmapShader matSh; private int matId; private final Matrix matM = new Matrix();
    private Shader sMain, sRed;
    private float gt, gb; private boolean built;
    // last inputs
    private int kD = -1, kW, kH, kTop, kBot, kRed;
    private float kSize, kDot, kAnchor, kAlign, kY, kTrack, kXs = 1f;
    private boolean kG, kDg; private int kOp = -1; private float kBo = -1f;
    /** v84: horizontal stretch of the digits (1 = font width), set by pose() before build(). */
    float xs = 1f;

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
    float fitL, fitW;                               // v101: per instance (was static: shared with the wallpaper thread)

    /** v101: one build at a time - the cached variation Paints (text size!) are shared by the view and the wallpaper thread. */
    static final Object BUILD = new Object();
    boolean build(Context c, int[] dg, int w, int h, float size, float dotT, float anchorX, float align, float top,
                  float track, int colTop, int colBot, int colRed) {
        synchronized (BUILD) { return build0(c, dg, w, h, size, dotT, anchorX, align, top, track, colTop, colBot, colRed); }
    }
    private boolean build0(Context c, int[] dg, int w, int h, float size, float dotT, float anchorX, float align, float top,
                  float track, int colTop, int colBot, int colRed) {
        int d = dg[0] * 1000 + dg[1] * 100 + dg[2] * 10 + dg[3];
        if (d == kD && w == kW && h == kH && size == kSize && dotT == kDot && anchorX == kAnchor && align == kAlign
            && top == kY && track == kTrack && xs == kXs && colTop == kTop && colBot == kBot && colRed == kRed && gOn == kG && gOpsz == kOp && gBold == kBo && gDigits == kDg) return false;
        xfOn = false;
        kG = gOn; kOp = gOpsz; kBo = gBold; kDg = gDigits;
        kD = d; kW = w; kH = h; kSize = size; kDot = dotT; kAnchor = anchorX; kAlign = align; kY = top; kTrack = track; kXs = xs;
        kTop = colTop; kBot = colBot; kRed = colRed;
        Typeface gTf = gOn ? glassFace(c) : null;
        boolean gl = gTf != null;
        Typeface tf = gl ? gTf : face(c);
        Paint p = gl ? glassPaint(gTf, w) : varPaint(tf, w, h);
        p.setTextSize(size);
        boolean cd = gl && gDigits;                      // v117: the module's own glass digits (ClockDigits)
        float adv = cd ? ClockDigits.PITCH * em(h) * size / ClockDigits.H + track * size : p.measureText("0") + track * size;
        float dotS;
        if (!fallback) { p.getTextPath(":", 0, 1, 0, 0, colon); colon.computeBounds(tmp, true); dotS = tmp.width(); }
        else dotS = (0.054f + 0.000176f * w) * size;
        if (!(dotS > 0)) dotS = (0.054f + 0.000176f * w) * size;
        dotS *= 0.7f;                                   // home "." is smaller than the colon dot (reference f155)
        float gap = dotT * dotS * 1.7f;
        float total = 4 * adv - track * size + gap;
        float maxW = fitW > 0 ? fitW : Float.MAX_VALUE;  // v42: never wider than the clock view (it clipped the last digit)
        if (total * xs > maxW && total > 0) {
            float k = maxW / (total * xs);
            size *= k; p.setTextSize(size);
            adv = cd ? ClockDigits.PITCH * em(h) * size / ClockDigits.H + track * size : p.measureText("0") + track * size; dotS *= k; gap *= k;
            total = 4 * adv - track * size + gap;
        }
        float totS = total * xs;                         // v84: width after the horizontal stretch
        float x0 = anchorX - totS * align;
        if (fitW > 0) x0 = Math.max(fitL, Math.min(x0, fitL + fitW - totS));
        float base = top + ASC * size;
        lastSize = size;                                 // v111: the glass edge scales with the digits
        // fallback font: stretch the light sans digits (~0.71 em) downwards to the height OPPOBigClock06 has at this
        // HGHT (measured: 0.915 em at HGHT 50, 2.54 em at 550, ~linear)
        float stretch = cd ? 1f : gl ? em(h) / G_DH : fallback ? Math.max(1f, (0.915f + (h - 50) * 0.00325f) / 0.71f) : 1f;
        float dTop = gl ? G_DH : 0.71f;                  // digit height (em) of the font that is stretched
        float adv0 = p.measureText("0");
        float minBottom = Float.MAX_VALUE;
        bounds.setEmpty();
        for (int i = 0; i < 4; i++) {
            float x = x0 + i * adv + (i >= 2 ? gap : 0f);
            if (gl && !cd) x += (adv0 - p.measureText(DIG[dg[i] % 10])) * 0.5f;   // proportional figures, centred in a tabular cell
            if (cd) {
                float ku = em(h) * size / ClockDigits.H;    // same digit height as the font path: em(h) x size
                mx.setScale(ku, ku); mx.postTranslate(x, top); ClockDigits.get(dg[i] % 10).transform(mx, glyph[i]);
                glyph[i].setFillType(Path.FillType.EVEN_ODD);
            } else if (gl && gBold > 0f) {
                float k100 = size / 100f;
                Path bp = boldDigit(p100(gTf, w), Math.max(400, Math.min(900, w)), dg[i] % 10, stretch / Math.max(0.05f, xs), gBold * 100f / Math.max(0.05f, xs));
                mx.setScale(k100, k100); mx.postTranslate(x, base); bp.transform(mx, glyph[i]);
            } else p.getTextPath(DIG[dg[i] % 10], 0, 1, x, base, glyph[i]);
            if (!cd) glyph[i].setFillType(Path.FillType.WINDING);
            if (stretch != 1f) { mx.setScale(1f, stretch, 0, base - dTop * size); glyph[i].transform(mx); }
            if (xs != 1f) { mx.setScale(xs, 1f, x0, 0f); glyph[i].transform(mx); }
            glyph[i].computeBounds(tmp, true);
            minBottom = Math.min(minBottom, tmp.bottom);
            bounds.union(tmp);
        }
        dotA = Math.max(0f, Math.min(1f, dotT * 1.4f - 0.2f));
        if (dotA > 0f) {
            float cx = x0 + (2 * adv + gap / 2f - track * size / 2f) * xs;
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

    // ---------------------------------------------------------------- v138: shape morph output
    /** True while this instance holds a blended shape (ShapeMorph); xf then maps it to where the spring puts it. */
    boolean xfOn; final Matrix xf = new Matrix();
    private static int ori;                         // Path.interpolate weight: 1 = t is the weight of the OTHER path, -1 = of this one
    private final RectF tb = new RectF();
    static float interpT(float s) {
        if (ori == 0) {
            Path a = new Path(), b = new Path(), r = new Path();
            a.moveTo(0, 0); a.lineTo(10, 0); a.lineTo(0, 10); a.close();
            b.moveTo(100, 0); b.lineTo(110, 0); b.lineTo(100, 10); b.close();
            ori = 1;
            if (a.interpolate(b, 0f, r)) { RectF q = new RectF(); r.computeBounds(q, true); ori = q.left < 50f ? 1 : -1; }
        }
        return ori > 0 ? s : 1f - s;
    }
    /** The glyphs of a and b (same digits, same font: interpolatable outlines) blended at s (0 = a, 1 = b). No font work. */
    boolean shapeFrom(CosClock a, CosClock b, float s) {
        float t = interpT(s);
        bounds.setEmpty();
        for (int i = 0; i < 4; i++) {
            if (!a.glyph[i].interpolate(b.glyph[i], t, glyph[i])) return false;
            glyph[i].setFillType(a.glyph[i].getFillType());
            glyph[i].computeBounds(tb, true); bounds.union(tb);
        }
        dot.set(lerp(a.dot.left, b.dot.left, s), lerp(a.dot.top, b.dot.top, s), lerp(a.dot.right, b.dot.right, s), lerp(a.dot.bottom, b.dot.bottom, s));
        dotA = lerp(a.dotA, b.dotA, s);
        if (dotA > 0f) bounds.union(dot);
        gt = bounds.top; gb = Math.max(bounds.bottom, gt + 1f);
        kTop = a.kTop; kBot = a.kBot; kRed = a.kRed; kD = -1;  // a later build() always rebuilds
        lastSize = lerp(a.lastSize, b.lastSize, s);
        sMain = sRed = null; built = true;
        return true;
    }

    void draw(Canvas cv, float alpha) { draw(cv, alpha, alpha); }
    /** v101: the last build's inputs (WallClock's unlock copy interpolates between two of them). */
    void inputs(float[] o) {
        o[0] = kW; o[1] = kH; o[2] = kSize; o[3] = kDot; o[4] = kAnchor; o[5] = kAlign; o[6] = kY; o[7] = kTrack; o[8] = kXs;
        o[9] = fitL; o[10] = fitW;
    }
    /** v101: pre-creates a variation Paint (the unlock morph visits ~70 of them in ~70 frames). */
    static void warm(Context c, int w, int h) { try { varPaint(face(c), w, h); } catch (Throwable ignored) {} }
    /** v112: identity of the last layout (GlassFx rebuilds its height map when it changes). */
    int layoutKey() {
        int k = kD * 31 + kW; k = k * 31 + kH; k = k * 31 + Float.floatToIntBits(kSize); k = k * 31 + Float.floatToIntBits(kAnchor);
        k = k * 31 + Float.floatToIntBits(kY); k = k * 31 + Float.floatToIntBits(kXs); k = k * 31 + Float.floatToIntBits(kTrack);
        return k * 31 + (kG ? 1 : 0) + Float.floatToIntBits(kDot) * 7;
    }
    float dotA() { return dotA; }
    android.graphics.RectF dotRect() { return dot; }
    /** v105: the digits of the last build. */
    void digitsOf(int[] o) { int d = Math.max(0, kD); o[0] = d / 1000; o[1] = (d / 100) % 10; o[2] = (d / 10) % 10; o[3] = d % 10; }
    // v140: colour blend on top of the built colours (Adaptive: lock -> home colours through the unlock), no rebuild
    volatile int mixTop, mixBot; volatile float mixK;
    Object glz;                                       // v145: ClockGlaze per-instance cache
    private int shTop, shBot;
    int colTop() { float k = mixK; return k > 0f ? Adapt.mix(kTop, mixTop, k) : kTop; }
    int colBot() { float k = mixK; return k > 0f ? Adapt.mix(kBot, mixBot, k) : kBot; }
    void mixFrom(CosClock o) { mixTop = o.mixTop; mixBot = o.mixBot; mixK = o.mixK; }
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
        int ct = colTop(), cb = colBot();
        if (sMain == null || sRed == null || ct != shTop || cb != shBot) {
            sMain = new LinearGradient(0, gt, 0, gb, ct, cb, Shader.TileMode.CLAMP);
            if (sRed == null) sRed = new LinearGradient(0, gt, 0, gb, kRed, shade(kRed, 0.80f), Shader.TileMode.CLAMP);
            shTop = ct; shBot = cb;
        }
        drawShaders(cv, alphaMain, alphaRed, sMain, sRed);
    }

    private void drawShaders(Canvas cv, float alphaMain, float alphaRed, Shader sMain, Shader sRed) {
        int a = Math.round(255 * Math.max(0f, Math.min(1f, alphaMain)));
        int ar = Math.round(255 * Math.max(0f, Math.min(1f, alphaRed)));
        fill.setColor(0xFF000000);
        int mk = mask;
        if (gOn) { drawGlass(cv, a, ar, sMain, sRed, mk); return; }
        boolean ad = Adapt.on();
        if (ad && (a > 0 || ar > 0)) try { glazeUnder(cv, a, ar, mk); } catch (Throwable t) { }
        if (ad) a = Math.round(a * glazeA());
        if (ar > 0 && (mk & 1) != 0) { fill.setShader(sRed); fill.setAlpha(ar); cv.drawPath(glyph[0], fill); }
        if (a > 0) {
            fill.setShader(sMain); fill.setAlpha(a);
            for (int i = 1; i < 4; i++) if ((mk >> i & 1) != 0) cv.drawPath(glyph[i], fill);
            if (dotA > 0f && (mk & 16) != 0) {
                fill.setAlpha(Math.round(a * dotA));
                float r = dot.width() * 0.5f;
                cv.drawRoundRect(dot, r, r, fill);
            }
        }
        fill.setShader(null);
        if (ad && a > 0) try { glazeSweep(cv, a, mk); } catch (Throwable t) { }
        if (matK > 0.004f && (a > 0 || ar > 0)) try { drawMat(cv, a, ar); } catch (Throwable t) { matK = 0; }
    }

    /** v144: what the flat Adaptive fill draws on top of the digits (glint sweep, material), for ClockGlaze's path.
     *  Local (clock) coordinates, same alphas as drawShaders. */
    void glazeOver(Canvas cv, float alphaMain, float alphaRed) {
        if (!built) return;
        int a = Math.round(255 * Math.max(0f, Math.min(1f, alphaMain)));
        int ar = Math.round(255 * Math.max(0f, Math.min(1f, alphaRed)));
        a = Math.round(a * glazeA());
        int mk = mask;
        if (a > 0) try { glazeSweep(cv, a, mk); } catch (Throwable t) { }
        if (matK > 0.004f && (a > 0 || ar > 0)) try { drawMat(cv, a, ar); } catch (Throwable t) { matK = 0; }
    }

    // ================================================================ v141: ColorOS 17 "glaze" look (Adaptive style)
    private final Paint gzSh = new Paint(Paint.ANTI_ALIAS_FLAG), gzSw = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path gzU = new Path(); private float gzR = -1f;
    // v143: by the brightest channel (the glaze light digits can be deep blue, relative luminance ~0.13; light >= 0.72, dark <= 0.66)
    private boolean darkDigits() { int c = colTop(); return Math.max((c >> 16) & 255, Math.max((c >> 8) & 255, c & 255)) < 176; }
    /** Digits are slightly see-through (the wallpaper glows through, like the glaze clocks); dark digits less so. */
    private float glazeA() {
        return Math.max(0.3f, Math.min(1f, Lucent.g(darkDigits() ? "aodwp_cos_adapt_alpha_dark" : "aodwp_cos_adapt_alpha", darkDigits() ? 93 : 90) / 100f));
    }
    /** Soft halo in the opposite tone around (never under) the digits, so mid-tone wallpapers keep an edge. */
    private void glazeUnder(Canvas cv, int a, int ar, int mk) {
        boolean dark = darkDigits();
        // v143: the glaze clocks show no light halo around dark digits (aodwp_cos_adapt_shadow_dark, default 0)
        int k = dark ? Lucent.g("aodwp_cos_adapt_shadow_dark", 0) : Lucent.g("aodwp_cos_adapt_shadow", 0);
        if (k <= 0 || lastSize <= 0f) return;
        float r = Math.max(1f, lastSize * (dark ? 0.045f : 0.035f));
        if (r != gzR) { gzR = r; gzSh.setMaskFilter(new android.graphics.BlurMaskFilter(r, android.graphics.BlurMaskFilter.Blur.NORMAL)); }
        gzU.reset();
        for (int i = 0; i < 4; i++) if ((mk >> i & 1) != 0 && glyph[i] != null) gzU.addPath(glyph[i]);
        if (dotA > 0f && (mk & 16) != 0) { float rr = dot.width() * 0.5f; gzU.addRoundRect(dot, rr, rr, Path.Direction.CW); }
        if (gzU.isEmpty()) return;
        int al = Math.round(Math.max(a, ar) * (dark ? 0.30f : 0.26f) * Math.min(2f, k / 100f));
        gzSh.setColor(dark ? 0xFFFFFFFF : 0xFF000000); gzSh.setAlpha(Math.min(255, al));
        int sv = cv.save();
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) cv.clipOutPath(gzU);
            cv.translate(0f, dark ? 0f : r * 0.25f);
            cv.drawPath(gzU, gzSh);
        } finally { cv.restoreToCount(sv); }
    }
    /** The glaze light sweep: a soft diagonal glint crossing the digits once after waking. */
    private void glazeSweep(Canvas cv, int a, int mk) {
        float t = Adapt.sweepT();
        if (t < 0f || bounds.isEmpty()) return;
        float w = bounds.width(), band = w * 0.35f;
        float x = bounds.left - band + (w + 2f * band) * t;
        float tilt = bounds.height() * 0.35f;
        int pk = Math.round(a * Lucent.g("aodwp_cos_adapt_sweep", 60) / 100f * (float) Math.sin(Math.PI * Math.min(1f, t * 1.15f)));
        if (pk <= 0) return;
        gzSw.setShader(new LinearGradient(x - band / 2f, bounds.top, x + band / 2f + tilt * 0.3f, bounds.bottom,
            new int[]{0x00FFFFFF, (Math.min(255, pk) << 24) | 0xFFFFFF, 0x00FFFFFF}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        for (int i = 0; i < 4; i++) if ((mk >> i & 1) != 0 && glyph[i] != null) cv.drawPath(glyph[i], gzSw);
        gzSw.setShader(null);
    }

    /** v111 Glass: each digit on its own - a faint fill, then its outline (overlapping digits keep both edges, as HyperOS). */
    private void drawGlass(Canvas cv, int a, int ar, Shader sMain, Shader sRed, int mk) {
        float rw = Math.max(1.6f, lastSize * gRimW * 0.5f);
        rim.setStyle(Paint.Style.STROKE); rim.setStrokeWidth(rw); rim.setStrokeJoin(Paint.Join.ROUND); rim.setDither(true);
        inner.setStyle(Paint.Style.STROKE); inner.setStrokeJoin(Paint.Join.ROUND); inner.setDither(true);
        float br = rw * 1.6f;
        if (innerBlur == null || Math.abs(br - innerBlurR) > 0.3f) { innerBlur = new android.graphics.BlurMaskFilter(br, android.graphics.BlurMaskFilter.Blur.NORMAL); innerBlurR = br; }
        inner.setMaskFilter(innerBlur);
        for (int i = 0; i < 4; i++) {
            if ((mk >> i & 1) == 0) continue;
            boolean red = i == 0 && gAccent;             // HyperOS: every digit the same glass
            int al = red ? ar : a;
            if (al <= 0) continue;
            Shader sh = red ? sRed : sMain;
            // v114: additive (PLUS), like the real glass: the wallpaper stays visible and keeps its colour
            fill.setBlendMode(android.graphics.BlendMode.PLUS); rim.setBlendMode(android.graphics.BlendMode.PLUS);
            fill.setShader(sh); fill.setAlpha(Math.round(al * gFill * 0.24f)); cv.drawPath(glyph[i], fill);
            rim.setShader(sh); rim.setAlpha(Math.round(al * Math.min(1f, gRim * 0.185f))); cv.drawPath(glyph[i], rim);
            fill.setBlendMode(null); rim.setBlendMode(null);
        }
        inner.setShader(null);
        if (a > 0 && dotA > 0f && (mk & 16) != 0) {
            fill.setShader(sMain); fill.setAlpha(Math.round(a * dotA * Math.max(gFill, 0.6f)));
            float r = dot.width() * 0.5f; cv.drawRoundRect(dot, r, r, fill);
        }
        fill.setShader(null); rim.setShader(null);
        if (matK > 0.004f && (a > 0 || ar > 0)) try { drawMat(cv, Math.round(a * gFill), Math.round(ar * gFill)); } catch (Throwable t) { matK = 0; }
    }

    /** v89: the digits' material: one SRC_OVER overlay per digit path (grain anchored to the clock, so it never swims). */
    private void drawMat(Canvas cv, int a, int ar) {
        int id = Mat.id(Mat.CLOCK);
        if (id == 0) return;
        android.graphics.Bitmap b = Mat.bitmap(id);
        if (b == null) return;
        if (matSh == null || matId != id) { matSh = new BitmapShader(b, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT); matId = id; }
        matM.setTranslate(Math.round(bounds.left), Math.round(bounds.top));
        matSh.setLocalMatrix(matM);
        matP.setShader(matSh);
        float k = Mat.amt(Mat.CLOCK) * Math.min(1f, matK);
        int mk = mask;
        if (ar > 0 && (mk & 1) != 0) { matP.setAlpha(Math.round(ar * k)); cv.drawPath(glyph[0], matP); }
        if (a > 0) {
            matP.setAlpha(Math.round(a * k));
            for (int i = 1; i < 4; i++) if ((mk >> i & 1) != 0) cv.drawPath(glyph[i], matP);
            if (dotA > 0f && (mk & 16) != 0) { matP.setAlpha(Math.round(a * k * dotA)); float r = dot.width() * 0.5f; cv.drawRoundRect(dot, r, r, matP); }
        }
        matP.setShader(null);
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
        int effCand = Integer.MIN_VALUE; long effSince;   // v155
        volatile boolean awakeNow;
        // v47: doze transform pinning, sub-step height scale, GPU effects
        final Matrix follow = new Matrix();
        float ySc = 1f, yTop, pxRange;
        Object fx; boolean fxActive;
        // v48: clean AOD pop-in after locking from home
        boolean hasFollow, appear, slept; long goneSeen, fadeAt, sceneSeen, lastDrawAt;
        final float[] pos = new float[2];
        final float[] restPos = new float[2]; float restW; boolean hasRest;   // v81: lock-screen geometry, reused on the AOD
        float hlEff = -1f; long hlT; boolean hlMov;             // v57 depth readability height
        int published = Integer.MIN_VALUE;
    }
    static final java.util.WeakHashMap<View, St> ST = new java.util.WeakHashMap<>();
    static boolean loggedLock;

    static St st(View v) { St s = ST.get(v); if (s == null) { s = new St(); ST.put(v, s); } return s; }

    /** OPPOBigClock06 digit height in em for a HGHT value (measured: 0.915 em at 50, 2.535 at 550, ~linear). */
    static float em(float hght) { return Math.max(0.3f, 0.915f + (hght - 50f) * 0.00325f); }

    static final Matrix MM = new Matrix(), MD = new Matrix(), MI = new Matrix(), MT = new Matrix();
    static final float[] VA = new float[9], VB = new float[9];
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
            if (goneAt <= s.goneSeen && alphaChain(v) > 0.99f) { s.follow.set(MM); s.follow.preTranslate(-s.pos[0], -s.pos[1]); s.hasFollow = true;
                s.restPos[0] = s.pos[0]; s.restPos[1] = s.pos[1]; s.restW = v.getWidth(); s.hasRest = true; }
            return;
        }
        if (!s.hasFollow) return;
        MD.set(s.follow); MD.preTranslate(s.pos[0], s.pos[1]);
        int mod = minuteOfDay();
        float dp = v.getResources().getDisplayMetrics().density;
        MD.postTranslate(((mod * 7) % 9 - 4) * Lucent.g("aodwp_cos_clock_burn", 10) / 10f * dp * d, 0f);
        try {   // v81: after a wallpaper-drawn lock the view stays exactly where the wallpaper drew the clock
            float w = WallClock.pinWeight(pinAwake, pinRaw);
            if (w > 0f && WallClock.target(v, s, pinRaw, MT)) {
                MD.getValues(VA); MT.getValues(VB);
                for (int i = 0; i < 9; i++) VA[i] += (VB[i] - VA[i]) * w;
                MD.setValues(VA);
            }
        } catch (Throwable ignored) {}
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
        long now = SystemClock.uptimeMillis();
        // v118: back to the v80 trigger (doze amount only). v112e's "start when interactive" flipped the target every
        // frame while the doze amount was still 1, so the clock twitched, then stretched again (a two-step stretch).
        boolean tg = d < 0.5f;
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
    /** v140: digit colours - stock / picked, blended to the Adaptive wallpaper colours on the awake lock screen only
     *  (stock on the AOD, back to stock while it becomes the home clock). Quantised so a resting clock never rebuilds. */
    /** v140: Adaptive digit colours. Builds with the AOD -> lock blend (by doze); the home colours are a draw-time
     *  blend by the unlock progress (mixK), so the unlock never rebuilds for colour. @return {top, bottom} to build with */
    static int[] adCols(CosClock cc, float d, float u) {
        int[] base = Tone.digits(null);
        int[] a = Adapt.on() ? Adapt.cols() : null;
        if (a == null) { cc.mixK = 0f; return base; }
        float k = cc.aodPose ? 0f : Math.round((1f - Math.max(0f, Math.min(1f, d))) * 32f) / 32f;
        cc.mixTop = a[4]; cc.mixBot = a[5];
        cc.mixK = cc.aodPose ? 0f : Math.round(Math.max(0f, Math.min(1f, u)) * 64f) / 64f;
        return new int[]{Adapt.mix(a[2], a[0], k), Adapt.mix(a[3], a[1], k)};
    }

    /** v151: the lock-screen view's clock through the shared Glaze entry point (screen canvas = inverse view chain). */
    private static final Matrix GVS = new Matrix(), GVZ = new Matrix();
    private static String gvWhy = "";
    static boolean glazeView(View v, Canvas cv, CosClock cc, float am, float ar) {
        if (!Glaze.on()) return false;
        try {
            screenMatrix(v, GVS);
            if (!GVS.invert(GVZ)) return false;
            boolean ok = Glaze.draw(cv, GVZ, cc, am, ar, v.getContext());
            if (ok && !Glaze.ready(v.getContext())) v.postInvalidateDelayed(120);
            String w = ok ? "drawing" : "not drawn";
            if (!w.equals(gvWhy)) { gvWhy = w; Hook.log("glaze view: " + w); }
            return ok;
        } catch (Throwable x) { Hook.log("glaze view: " + x); return false; }
    }

    static void pose(CosClock cc, View v, int[] dg, float d, float sm, St s) {
        android.util.DisplayMetrics dm = v.getResources().getDisplayMetrics();
        float dp = dm.density;
        int sw = Math.min(dm.widthPixels, dm.heightPixels);
        basePos(v, s.pos);
        float vw = v.getWidth();
        // v81: Nothing's AOD burn-in (AodBurnInViewModel -> KeyguardClockViewBinder: applyAodBurnIn + burn-in Layer)
        // shrinks and shifts the clock's layout over time while dozing. Ignore it: on the AOD the clock keeps the
        // lock-screen geometry (exactly what the wallpaper draws while locking); our own x drift handles burn-in.
        if (cc.aodPose && aodKnown && Lucent.g("aodwp_cos_clock_noburn", 1) != 1) { s.pos[0] = aodPos[0]; s.pos[1] = aodPos[1]; }
        else if (d > 0.001f && s.hasRest && Lucent.g("aodwp_cos_clock_noburn", 1) == 1) { s.pos[0] = s.restPos[0]; s.pos[1] = s.restPos[1]; vw = s.restW; }
        {   // visible part of the view on screen, minus a small margin
            float l = Math.max(0f, -s.pos[0]) , r = Math.min(vw, dm.widthPixels - s.pos[0]);
            float m = 14 * dp;
            cc.fitL = l + m; cc.fitW = Math.max(0f, r - l - 2 * m);
        }
        glassCut(Lucent.g("aodwp_cos_clock_glass_opsz", 6), Lucent.g("aodwp_cos_clock_glass_bold", 47), Lucent.g("aodwp_cos_clock_glass_digits", 1));
        gAccent = Lucent.g("aodwp_cos_clock_glass_accent", 0) == 1; glassRead(Lucent.g("aodwp_cos_clock_style", 0), Lucent.g("aodwp_cos_clock_glass_fill", 40),
            Lucent.g("aodwp_cos_clock_glass_rim", 55), Lucent.g("aodwp_cos_clock_glass_w", 50));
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
        else if (cc.aodPose) { ew = eh = 0f; }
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
        float hf = lerp(lerp(lerp(hA, hLd, eh), hS, sm), Lucent.g("aodwp_cos_hclock_hght", HomeClock.H_HOME), u);
        int w = Math.max(1, Math.min(1000, Math.round(wf / 10f) * 10));
        int h = Math.max(1, Math.min(1000, Math.round(hf / 5f) * 5));
        // sub-step: smooth bounce tail. v112e: also past the font's HGHT 1000 - at Height 1000 (the Glass preset) the
        // wake overshoot was clamped away and the stretch just stopped ("stiff").
        if (cc == s.draw) s.ySc = fallback ? 1f : em(Math.max(1f, Math.min(1400f, hf))) / em(h);
        size = lerp(size, size * Lucent.g("aodwp_cos_hclock_scale", 90) / 100f, u);
        float topBig = Math.max(0f, Lucent.g("aodwp_cos_clock_top", 128) * dp - s.pos[1]);
        float topSmall = Lucent.g("aodwp_cos_clock_small_top", 4) * dp;
        float anchorBig = dm.widthPixels / 2f + Lucent.g("aodwp_cos_clock_dx", 0) * dp - s.pos[0];
        float anchorSmall = Lucent.g("aodwp_cos_clock_small_x", 0) * dp;
        cc.xs = lerp(Math.max(0.3f, Math.min(3f, Lucent.g("aodwp_cos_clock_xs", 1000) / 1000f)), 1f, Math.max(sm, u));
        int[] ac = adCols(cc, d, u);
        cc.build(v.getContext(), dg, w, h, lerp(size, sizeS, sm), Math.max(Lucent.g("aodwp_cos_clock_dot", 1) == 1 ? 1f : 0f, Math.max(sm, u)), lerp(anchorBig, anchorSmall, sm), lerp(0.5f, 0f, sm),
            lerp(topBig, topSmall, sm), Lucent.g("aodwp_cos_clock_track", 0) / 1000f,
            ac[0], ac[1],
            Tone.accent(null));
        // v140: the Adaptive style samples the wallpaper under the resting lock clock
        if (cc == s.draw && d < 0.01f && u < 0.01f && sm < 0.01f && !s.animating && !s.wAnim && Math.abs(s.ySc - 1f) < 0.002f && Adapt.on()) try { Adapt.track(cc.bounds, s.pos[0], s.pos[1]); } catch (Throwable ignored) {}
        if (cc == s.draw) Adapt.wakeEdge(d);
        if (cc == s.draw) {
            s.yTop = lerp(topBig, topSmall, sm);
            s.pxRange = Math.max(0f, em(hLd) - em(hA)) * lerp(size, sizeS, sm);
            if (sm == 0f && d == 0f && u == 0f && DepthClock.on())
                DepthClock.geom(s.pos[0] + cc.bounds.left, s.pos[0] + cc.bounds.right, s.pos[1] + cc.bounds.top, size, hA, hL);
        }
        // v155: publish only a lock pose that has held still for 500 ms, outside any unlock. The keyguard's going-away
        // frames lay the clock out 48 dp higher (y 152 instead of 296); publishing those made the launcher's home clock
        // and the home -> AOD morph start from a pose the clock never showed.
        if (cc == s.draw && sm == 0f && d == 0f && u == 0f && unlockAt == 0 && !WallClock.unlockArmed() && !s.animating && !s.wAnim) {
            int y = Math.round(s.pos[1] + topBig);
            long now = SystemClock.uptimeMillis();
            if (y != s.effCand) { s.effCand = y; s.effSince = now; }
            else if (now - s.effSince >= 500) publish(v, s, y);
            else v.postInvalidateDelayed(520);
        }
    }

    // ---- v42 unlock stretch (driven from Hook.sendGoingAway) ----
    static volatile long unlockAt, goneAt;
    /** v101: >= 0: unlockT() returns this (main thread, only while WallClock captures the unlock's two poses). */
    static float uOverride = -1f;
    static boolean cutErr;
    /** v77: start (power press) of SystemUI's screen-off scene (Scene.java): the AOD clock plays its appear animation from here, while the display is still on. */
    static volatile long sceneAt;

    /** Product of the view's and all its parents' alpha (0 if any is not VISIBLE or the window is not visible). */
    static final float[] aodPos = new float[2]; static volatile boolean aodKnown; private static String dbgSig = "";
    private static OSpring bounce; private static int bounceK, bounceZ;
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
        if (WallClock.unlockArmed()) return;                    // v101: the wallpaper plays the morph; the view holds the lock pose
        unlockAt = SystemClock.uptimeMillis();
        final View v = lockView == null ? null : lockView.get();
        if (v != null) try { v.post(new Runnable() { public void run() { v.postInvalidateOnAnimation(); } }); } catch (Throwable t) { clog("cos unlock post: " + t); }
    }
    /** 0 = lock pose, 1 = home pose. Resets itself once the keyguard is long gone. */
    static float unlockT() {
        float uo = uOverride;
        if (uo >= 0f) return uo;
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
            catch (Throwable t) { clog("cos publish: " + t); }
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
    static volatile float pinRaw; static boolean pinAwake;
    private static final Matrix LM = new Matrix();
    static void drawLock(View v, Canvas cv, int[] dg, float d) {
        St s = st(v);
        pinRaw = d;
        if (lockView == null || lockView.get() != v) { lockView = new java.lang.ref.WeakReference<>(v);
            try { WallClock.register(v.getContext()); } catch (Throwable ignored) {} }   // v109: launcher clock reports
        // v48: first draw after the keyguard was dismissed (e.g. locking from home): show the AOD clock directly in its
        // final pose/place - no lock->AOD shrink, no glow, no keyguard slide - until the screen is woken.
        boolean awake = Clock.interactive(v);
        s.awakeNow = awake;
        try { Probe.viewDraw(awake); } catch (Throwable ignored) {}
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
        int la = Lucent.g("aodwp_cos_clock_alpha", 255);
        float aMain = lerp(alpha, Lucent.g("aodwp_cos_hclock_alpha", la) / 255f, u);
        float aRed = lerp(alpha, Lucent.g("aodwp_cos_hclock_red_alpha", la) / 255f, u);
        float grow = 1f, growY = 1f;                               // v71: AOD clock grows in from slightly larger (lock implode)
        final float wv = WallClock.viewMul();                 // v81: the wallpaper draws the clock until the AOD is up
        if (WallClock.busy()) s.fadeAt = 0;
        {   // v80: the view is not drawn while the lock screen is still hidden - a stale fade timer popped the clock in
            long nw = SystemClock.uptimeMillis();
            if (s.fadeAt != 0 && s.lastDrawAt != 0 && nw - s.lastDrawAt > 90) { s.fadeAt = nw; }
            s.lastDrawAt = nw;
        }
        if (s.fadeAt != 0) {                                       // v49: soft fade-in when the AOD clock appears after home
            // v76: OxygenOS 16 PanoramicScreenOffAnimFromUnlock: 60 ms delay, then alpha 0->1 on the 320 spring and scale
            // 1.10 -> 0.95 on the soft 110 spring, 700 ms (we end at our own size: start 1.10/0.95 = 116 %).
            boolean oos = Lucent.g("aodwp_lockfx", 1) == 1 && Lucent.g("aodwp_lockfx_style", 1) == 1;
            // v77j: the lock screen draws the clock while a parent is still at alpha 0 / not shown (~0.5 s): hold the
            // fade's start until the clock is really visible, so it fades in instead of popping in fully faded-in
            if (oos && sceneAt != 0 && !Curtain.active() && effAlpha(v) < 0.5f) s.fadeAt = Math.max(s.fadeAt, SystemClock.uptimeMillis());
            float t = (SystemClock.uptimeMillis() - s.fadeAt - Lucent.g("aodwp_cos_clock_fadein_delay", oos ? 60 : 0))
                    / (float) Math.max(1, Lucent.g("aodwp_cos_clock_fadein_ms", oos ? 700 : 550));
            if (t >= 1f) s.fadeAt = 0;
            else if (oos) {
                // v80: faster, cleaner fade (own length) + a springy, tall-and-narrow stretch with a slight overshoot
                float tc = Math.max(0f, t);
                float ta = tc * Math.max(1, Lucent.g("aodwp_cos_clock_fadein_ms", 700)) / (float) Math.max(60, Lucent.g("aodwp_clock_fade_ms", 280));
                float ea = 1f - Math.min(1f, ta); float f = 1f - ea * ea * ea; aMain *= f; aRed *= f;
                int bk = Lucent.g("aodwp_clock_bounce_k", 150), bz = Lucent.g("aodwp_clock_bounce_z", 40);
                if (bounce == null || bk != bounceK || bz != bounceZ) { bounce = new OSpring(bk, bz / 100.0); bounceK = bk; bounceZ = bz; }
                float b = bounce.getInterpolation(tc);
                float sx = Lucent.g("aodwp_clock_sx", 80) / 100f, sy = Lucent.g("aodwp_clock_sy", 126) / 100f;
                grow = sx + (1f - sx) * b; growY = sy + (1f - sy) * b;
            } else {
                float f = sstep(t); aMain *= f; aRed *= f;
                if (Lucent.g("aodwp_lockfx", 1) == 1) {
                    float tc = Math.max(0f, t), k = 1f - tc;
                    grow = 1f + (Lucent.g("aodwp_lockfx_clock_scale", 112) / 100f - 1f) * k * k * k;
                }
            }
        }
        if (wv < 1f) { aMain *= wv; aRed *= wv; grow = 1f; growY = 1f; }
        // v52: depth mode - the clock goes behind the wallpaper subject as it stretches from AOD to lock
        float dep = 0f;
        try { dep = DepthClock.amount(v, s.wake, u, awake); } catch (Throwable t) { dep = 0f; }
        int layer = dep > 0.002f ? cv.saveLayer(null, null) : -1;
        int save = cv.save();
        try {                                                      // never leave the canvas stack unbalanced
            pinAwake = awake;
            WallClock.track(awake, pinRaw);
            pin(v, cv, s, d);
            try {   // v81: learn where the view really sits on the AOD (Nothing lays the clock out lower there)
                if (d >= 0.999f && !awake && wv >= 1f && !WallClock.busy()) {
                    if (Math.abs(s.pos[0] - aodPos[0]) > 24f || Math.abs(s.pos[1] - aodPos[1]) > 24f || !aodKnown)
                        clog("wclock: learned AOD pos " + s.pos[0] + "," + s.pos[1] + " follow=" + s.hasFollow);
                    aodPos[0] = s.pos[0]; aodPos[1] = s.pos[1]; aodKnown = true;
                }
                String sig = (WallClock.session ? "X" : "x") + (awake ? "A" : "a") + (s.appear ? "P" : "p") + (wv < 1f ? "W" : "w") + (d >= 0.999f ? "1" : d <= 0.001f ? "0" : "m") + (s.wAnim ? "S" : "s");
                if (!sig.equals(dbgSig)) { dbgSig = sig; clog("clockstate " + sig + " d=" + d + " pos=" + (int) s.pos[0] + "," + (int) s.pos[1] + " wake=" + s.wake + " raw=" + pinRaw + " t=" + SystemClock.uptimeMillis()); }
            } catch (Throwable ignored) {}
            if (grow != 1f || growY != 1f) cv.scale(grow, growY == 1f ? grow : growY, s.draw.bounds.centerX(), s.draw.bounds.centerY());
            if (Math.abs(s.ySc - 1f) > 0.0005f) cv.scale(1f, s.ySc, 0f, s.yTop);
            s.draw.matK = 1f - Math.max(0f, Math.min(1f, d));   // v89: material fades out towards the AOD
            if (s.draw.matK > 0f && Mat.id(Mat.CLOCK) != 0) Mat.watch(v);
            cv.getMatrix(LM);                                     // v105: the stage draws this frame in the wallpaper
            boolean staged = Stage.publish(v, s, s.draw, aMain, aRed, d, LM, awake, layer >= 0 ? dep : 0f);
            if (!staged && !glazeView(v, cv, s.draw, aMain, aRed) && !ClockFx.draw(v, cv, s, aMain, aRed, d, s.pxRange)) s.draw.draw(cv, aMain, aRed);   // v147: the glaze before ClockFx (its chromatic smear fought the glaze)
        } finally { cv.restoreToCount(save); }
        if (layer >= 0) { try { DepthClock.cut(v, cv, dep); } catch (Throwable t) { if (!cutErr) { cutErr = true; clog("depth cut: " + t); } } cv.restoreToCount(layer); }
        if (s.animating || s.wAnim || s.fxActive || s.fadeAt != 0 || s.hlMov || WallClock.busy() || (unlockAt != 0 && u < 1f) || Adapt.sweepT() >= 0f) {
            SceneLight.busyUntil = SystemClock.uptimeMillis() + 500;
            v.postInvalidateOnAnimation();
        }
        if (!loggedLock) { loggedLock = true;
            clog("cos clock: view base " + (int) s.pos[0] + "," + (int) s.pos[1] + " w=" + v.getWidth()
                + " clock " + s.draw.bounds.toShortString() + " doze=" + d + " small=" + sm); }
    }

    /** NTClockView.getClockHeight replacement (target pose, not the animated one). */
    static int lockHeight(View v, int[] dg, float d) {
        St s = st(v);
        pose(s.meas, v, dg, d, normal(v) ? 0f : 1f, s);
        float extra = s.meas.bounds.height() * 0.07f;             // v47: room for the overshoot + bloom (no clipping)
        int base = (int) Math.ceil(s.meas.bottom() + extra + Lucent.g("aodwp_cos_clock_bottom", 12) * v.getResources().getDisplayMetrics().density);
        if (d <= 0.01f) LockWidgets.baseH = base;                  // v139: the widget row sits right under the lock clock
        int add = 0;
        try { add = LockWidgets.reservePx(v, d); } catch (Throwable ignored) {}
        return base + add;
    }
}
