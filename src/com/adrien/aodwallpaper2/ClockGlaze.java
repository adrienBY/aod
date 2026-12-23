package com.adrien.aodwallpaper2;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;

/**
 * v144 "glaze" for the Adaptive clock (aodwp_cos_clock_style 2), like the ColorOS 17 glaze clocks: each digit is a
 * slab of frosted, tinted glass. Fitted offline on 5 ColorOS 17 screenshots (/home/claude/agents/glaze):
 *  - the wallpaper shows through the digits frosted (gaussian ~20 px on screen), its detail passes at about full
 *    strength (texture gain ~1, additive in sRGB): clouds, light bands and gradients move inside the digits;
 *  - the digits' average colour is the Adaptive tint (colTop -> colBot, the v143 fit), so the colour stays as fitted:
 *    col = mix(base, tint, glazeA) + T x (frost(q) - base(p)); base = the wallpaper blurred much more, so the average
 *    is exactly the v143 flat fill and only the wallpaper's detail is added;
 *  - optional bend at the edge (q = p - n x bend); the fit found no measurable displacement, default 0;
 *  - a faint inner glow along the edge (+3 L over ~5 px), lit from the right; none on the left edge.
 * Drawn by the stage (Stage.draw) on the wallpaper canvas, where the wallpaper bitmap is at hand; the Solid glyphs are
 * kept (same font, wght/HGHT and animations as the flat Adaptive fill). k blends from the v143 flat fill (k = 0) to
 * the glaze (k = 1): the stage passes 1 - doze and a short ramp after it takes the clock, so waking never pops.
 */
final class ClockGlaze {
    private ClockGlaze() {}

    static final String SRC =
        "uniform shader wall; uniform shader frost; uniform shader base; uniform shader hgt; uniform shader tint;\n" +
        "uniform float T; uniform float scr; uniform float bend; uniform float rimA; uniform float rimW; uniform float ramb;\n" +
        "uniform float rdir; uniform float st; uniform float dim; uniform float k; uniform float ga; uniform float dimT;\n" +
        "half4 main(float2 p) {\n" +
        "  half3 t = tint.eval(p).rgb * half(dimT);\n" +
        "  half3 w = wall.eval(p).rgb * half(dim);\n" +
        "  half3 flt = mix(w, t, half(ga));\n" +
        "  if (k <= 0.0) return half4(flt, 1.0);\n" +
        "  float h = hgt.eval(p).a;\n" +
        "  float hx = hgt.eval(p + float2(st, 0)).a - hgt.eval(p - float2(st, 0)).a;\n" +
        "  float hy = hgt.eval(p + float2(0, st)).a - hgt.eval(p - float2(0, st)).a;\n" +
        "  float2 g = float2(hx, hy) / (2.0 * st);\n" +
        "  float gl = length(g);\n" +
        "  float d = gl > 1e-4 ? max(h - 0.5, 0.0) / gl : 1e4;\n" +
        "  float2 n = gl > 1e-4 ? g / gl : float2(0);\n" +
        "  float prof = clamp((1.0 - h) * 2.0, 0.0, 1.0);\n" +
        "  half3 F = frost.eval(p - n * bend * prof).rgb;\n" +
        "  half3 B = base.eval(p).rgb;\n" +
        "  half3 te = half(T) * mix(half3(1.0), clamp((1.0 - t) / max(1.0 - B, half3(0.05)), 0.0, 2.0), half(scr));\n" +
        "  half3 col = mix(B * half(dim), t, half(ga)) + te * (F - B) * half(dim);\n" +
        "  float lit = clamp(ramb - rdir * n.x, 0.0, 1.0);\n" +
        "  col += half(rimA * exp(-d / rimW) * lit);\n" +
        "  return half4(mix(flt, clamp(col, 0.0, 1.0), half(k)), 1.0);\n" +
        "}\n";

    // ------------------------------------------------------------------ fitted defaults (x100 / x10 in the keys)
    static boolean on() { if (true) return false;   // v157: glaze removed (user: back to the clock that does not bend the wallpaper)
        return Adapt.on() && !CosClock.gOn && !err && android.os.Build.VERSION.SDK_INT >= 33
            && Lucent.g("aodwp_cos_adapt_glaze", 1) == 1;
    }

    /** Frosted (sigma ~ _frost) and base (sigma ~ _base) copies of the wallpaper, surface px, made once per bitmap. */
    /** v146: two cached wallpapers (the stage / wallpaper copies use the engine bitmap, the view the lock texture). */
    static final class Tx { volatile Bitmap f, b; volatile java.lang.ref.WeakReference<Bitmap> of; volatile int key = -1; volatile long used; }
    private static final Tx[] TX = {new Tx(), new Tx()};
    private static volatile boolean busy;
    /** v149: ONE pair of compiled shaders for every clock copy (per-instance shaders meant 2 AGSL compiles per new copy
     *  on the wallpaper thread at the start of each lock / unlock morph: the morphs dropped frames and snapped). A draw
     *  captures the shader's uniforms when it is recorded, so sharing is safe. */
    private static RuntimeShader RS, RS_RED;
    static void warm() {
        if (RS != null || err || android.os.Build.VERSION.SDK_INT < 33) return;
        try { long t0 = android.os.SystemClock.uptimeMillis(); RS = new RuntimeShader(SRC); RS_RED = new RuntimeShader(SRC);
              Hook.log("clock glaze: shaders compiled in " + (android.os.SystemClock.uptimeMillis() - t0) + " ms"); }
        catch (Throwable t) { err = true; Hook.log("clock glaze shader: " + t); }
    }
    private static Tx find(Bitmap wall, int key) {
        for (Tx t : TX) { Bitmap o = t.of == null ? null : t.of.get(); if (o == wall && t.key == key) { t.used = android.os.SystemClock.uptimeMillis(); return t; } }
        return null;
    }
    private static BitmapShader fSh, bSh; private static Bitmap fShOf, bShOf;
    private static int rFor(float sigma) {            // 3 box passes of radius r: variance r(r+1)
        return Math.max(1, Math.min(12, Math.round((float) ((-1 + Math.sqrt(1 + 4 * sigma * sigma)) / 2))));
    }
    private static void texFor(final Bitmap wall, Rect frame, final float sf, final float sb) {
        final int key = Math.round(sf) * 1000 + Math.round(sb);
        if (find(wall, key) != null || busy) return;
        busy = true;
        final Tx slot = TX[0].used <= TX[1].used ? TX[0] : TX[1];
        final int fw = Math.max(8, frame.width() / 8), fh = Math.max(8, frame.height() / 8);
        final int bw = Math.max(4, frame.width() / 32), bh = Math.max(4, frame.height() / 32);
        new Thread(new Runnable() { public void run() {
            try {
                long t0 = android.os.SystemClock.uptimeMillis();
                Bitmap sw = wall.getConfig() == Bitmap.Config.HARDWARE ? wall.copy(Bitmap.Config.ARGB_8888, false) : wall;
                Bitmap sm = Bitmap.createScaledBitmap(sw, fw, fh, true);
                if (sw != wall) sw.recycle();
                int[] a = new int[fw * fh], b = new int[fw * fh];
                sm.getPixels(a, 0, fw, 0, 0, fw, fh);
                if (sm != wall) sm.recycle();
                int rf = rFor(sf / 8f);
                for (int i = 0; i < 3; i++) { box(a, b, fw, fh, rf, true); box(b, a, fw, fh, rf, false); }
                Bitmap f = Bitmap.createBitmap(a, fw, fh, Bitmap.Config.ARGB_8888);
                Bitmap s2 = Bitmap.createScaledBitmap(f, bw, bh, true);
                int[] c = new int[bw * bh], e = new int[bw * bh];
                s2.getPixels(c, 0, bw, 0, 0, bw, bh); s2.recycle();
                int rb = rFor((float) Math.sqrt(Math.max(1f, sb * sb - sf * sf)) / 32f);
                for (int i = 0; i < 3; i++) { box(c, e, bw, bh, rb, true); box(e, c, bw, bh, rb, false); }
                Bitmap bb = Bitmap.createBitmap(c, bw, bh, Bitmap.Config.ARGB_8888);
                slot.f = f; slot.b = bb; slot.of = new java.lang.ref.WeakReference<>(wall); slot.key = key; slot.used = android.os.SystemClock.uptimeMillis();
                Hook.log("clock glaze: frost " + fw + "x" + fh + " r" + rf + ", base " + bw + "x" + bh + " r" + rb + " in "
                    + (android.os.SystemClock.uptimeMillis() - t0) + " ms");
                try { WallDim.pump(); } catch (Throwable ignored) {}
            } catch (Throwable t) { slot.f = null; slot.b = null; slot.of = new java.lang.ref.WeakReference<>(wall); slot.key = key; Hook.log("clock glaze tex: " + t); }
            finally { busy = false; }
        }}, "aodwp-glaze").start();
    }
    private static void box(int[] src, int[] dst, int w, int h, int r, boolean horiz) {
        int n = 2 * r + 1, len = horiz ? w : h, lines = horiz ? h : w;
        for (int l = 0; l < lines; l++) {
            int sr = 0, sg = 0, sb = 0;
            for (int i = -r; i <= r; i++) { int c = src[idx(Math.max(0, Math.min(len - 1, i)), l, w, horiz)];
                sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255; }
            for (int i = 0; i < len; i++) {
                dst[idx(i, l, w, horiz)] = 0xFF000000 | ((sr / n) << 16) | ((sg / n) << 8) | (sb / n);
                int o = src[idx(Math.max(0, i - r), l, w, horiz)], ni = src[idx(Math.min(len - 1, i + r + 1), l, w, horiz)];
                sr += ((ni >> 16) & 255) - ((o >> 16) & 255); sg += ((ni >> 8) & 255) - ((o >> 8) & 255); sb += (ni & 255) - (o & 255);
            }
        }
    }
    private static int idx(int i, int l, int w, boolean horiz) { return horiz ? l * w + i : i * w + l; }

    // ------------------------------------------------------------------ height map (same scheme as ClockGlass, own state)
    private static boolean err;
    private static final Matrix WM = new Matrix(), TM = new Matrix(), FM = new Matrix(), BM = new Matrix();
    private static final Path[] GP = {new Path(), new Path(), new Path(), new Path()};
    private static final Path DOT = new Path(), TP = new Path();
    private static final RectF R = new RectF(), SRC_R = new RectF(), DST_R = new RectF();
    private static final float[] MV = new float[9];
    private static Bitmap lastWall; private static BitmapShader wallSh;
    private static final Paint P = new Paint(Paint.ANTI_ALIAS_FLAG), HP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final float HS = 0.5f, HS_MOVE = 0.2f;
    /** v145: per clock instance (the unlock / lock morphs draw two digit groups a frame: no shared cache to thrash). */
    static final class St {
        Bitmap hmap; final Matrix HM = new Matrix(); final float[] KEY = new float[9];
        int keyD = -1, keyMask = -1; float keyB, hsNow = HS, hpBlurR; long lastChange; BlurMaskFilter hpBlur;
        BitmapShader hSh; Bitmap hShOf;
        LinearGradient tMain, tRed; int tTop, tBot, tRedC; float tGt = Float.NaN, tGb = Float.NaN;
    }
    private static final Runnable SETTLE = new Runnable() { public void run() { WallDim.pump(); } };

    /**
     * @param m local (clock) -> surface px. k = 0 flat Adaptive fill .. 1 glaze. False = not drawn (caller draws flat).
     */
    /** v145: true once the frosted copies of this wallpaper bitmap exist (else draw() shows the flat fill). */
    static boolean ready(Bitmap wall) {
        for (Tx t : TX) { Bitmap o = t.of == null ? null : t.of.get(); if (o == wall && t.f != null && t.b != null) return true; }
        return false;
    }
    /** v146: make the frosted copies ahead of the first draw (no flat -> glaze pop). */
    static void prepare(Bitmap wall, Rect frame) {
        if (wall == null || frame == null || !on()) return;
        float dp = android.content.res.Resources.getSystem().getDisplayMetrics().density;
        float sf = Math.max(1f, Lucent.g("aodwp_cos_adapt_glaze_frost", 31) / 10f * dp);
        float sb = Math.max(sf + 1f, Lucent.g("aodwp_cos_adapt_glaze_base", 694) / 10f * dp);
        try { texFor(wall, frame, sf, sb); } catch (Throwable ignored) {}
    }

    static boolean draw(Canvas c, CosClock sc, Matrix m, Bitmap wall, Rect frame, float dimMul, float aMain, float aRed, float k) {
        if (err || wall == null || wall.isRecycled() || sc.bounds.isEmpty() || Math.max(aMain, aRed) <= 0.004f) return false;
        if (!c.isHardwareAccelerated()) return false;
        try {
            St S = sc.glz instanceof St ? (St) sc.glz : null;
            if (S == null) { S = new St(); sc.glz = S; }
            float dp = android.content.res.Resources.getSystem().getDisplayMetrics().density;
            float sf = Math.max(1f, Lucent.g("aodwp_cos_adapt_glaze_frost", 31) / 10f * dp);   // surface px
            float sb = Math.max(sf + 1f, Lucent.g("aodwp_cos_adapt_glaze_base", 694) / 10f * dp);
            texFor(wall, frame, sf, sb);
            Tx tx = find(wall, Math.round(sf) * 1000 + Math.round(sb));
            Bitmap fb = tx != null ? tx.f : null, bb = tx != null ? tx.b : null;
            if (fb == null || bb == null) k = 0f;                     // until the frosted copies exist: the flat fill
            float blur = Math.max(2f, Lucent.g("aodwp_cos_adapt_glaze_soft", 40) / 10f * dp);
            m.getValues(MV);
            boolean same = sc.layoutKey() == S.keyD && sc.mask == S.keyMask && blur == S.keyB;
            for (int i = 0; i < 9 && same; i++) same = MV[i] == S.KEY[i];
            long now = android.os.SystemClock.uptimeMillis();
            if (!same) {
                S.lastChange = now;
                try { if (WallDim.H != null) { WallDim.H.removeCallbacks(SETTLE); WallDim.H.postDelayed(SETTLE, 140); } } catch (Throwable ignored) {}
            }
            for (int i = 0; i < 4; i++) { GP[i].set(sc.glyph[i]); GP[i].transform(m); }
            DOT.reset();
            if (sc.dotA() > 0f) { RectF d = sc.dotRect(); float r = d.width() * 0.5f; DOT.addRoundRect(d, r, r, Path.Direction.CW); DOT.transform(m); }
            float hsWant = now - S.lastChange < 120 ? HS_MOVE : HS;
            if (k > 0f && (!same || S.hmap == null || (hsWant != S.hsNow && now - S.lastChange >= 120))) {
                S.hsNow = hsWant;
                System.arraycopy(MV, 0, S.KEY, 0, 9); S.keyD = sc.layoutKey(); S.keyMask = sc.mask; S.keyB = blur;
                R.set(sc.bounds); m.mapRect(R); R.inset(-blur * 3f, -blur * 3f);
                int w = Math.max(1, (int) Math.ceil(R.width() * S.hsNow)), h = Math.max(1, (int) Math.ceil(R.height() * S.hsNow));
                if (S.hmap == null || S.hmap.getWidth() != w || S.hmap.getHeight() != h) {
                    if (S.hmap != null) S.hmap.recycle();
                    S.hmap = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8);
                } else S.hmap.eraseColor(0);
                Canvas hc = new Canvas(S.hmap);
                TM.setTranslate(-R.left, -R.top); TM.postScale(S.hsNow, S.hsNow);
                HP.setColor(0xFFFFFFFF);
                float br = Math.max(1f, blur * S.hsNow);
                if (S.hpBlur == null || br != S.hpBlurR) { S.hpBlur = new BlurMaskFilter(br, BlurMaskFilter.Blur.NORMAL); S.hpBlurR = br; }
                HP.setMaskFilter(S.hpBlur);
                for (int i = 0; i < 4; i++) {
                    if ((sc.mask >> i & 1) == 0) continue;
                    TP.set(GP[i]); TP.transform(TM); hc.drawPath(TP, HP);
                }
                if (!DOT.isEmpty() && (sc.mask & 16) != 0) { TP.set(DOT); TP.transform(TM); hc.drawPath(TP, HP); }
                S.HM.setScale(1f / S.hsNow, 1f / S.hsNow); S.HM.postTranslate(R.left, R.top);
                S.hShOf = null;
            }
            warm(); if (RS == null) return false;
            if (wall != lastWall || wallSh == null) { wallSh = new BitmapShader(wall, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR); wallSh.setFilterMode(BitmapShader.FILTER_MODE_LINEAR); lastWall = wall; }
            SRC_R.set(0, 0, wall.getWidth(), wall.getHeight()); DST_R.set(frame);
            WM.setRectToRect(SRC_R, DST_R, Matrix.ScaleToFit.FILL); wallSh.setLocalMatrix(WM);
            Shader fS = wallSh, bS = wallSh;
            if (fb != null && bb != null) {
                if (fSh == null || fShOf != fb) { fSh = new BitmapShader(fb, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR); fSh.setFilterMode(BitmapShader.FILTER_MODE_LINEAR); fShOf = fb; }
                if (bSh == null || bShOf != bb) { bSh = new BitmapShader(bb, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR); bSh.setFilterMode(BitmapShader.FILTER_MODE_LINEAR); bShOf = bb; }
                SRC_R.set(0, 0, fb.getWidth(), fb.getHeight()); FM.setRectToRect(SRC_R, DST_R, Matrix.ScaleToFit.FILL); fSh.setLocalMatrix(FM);
                SRC_R.set(0, 0, bb.getWidth(), bb.getHeight()); BM.setRectToRect(SRC_R, DST_R, Matrix.ScaleToFit.FILL); bSh.setLocalMatrix(BM);
                fS = fSh; bS = bSh;
            }
            Shader hS = fS;
            if (S.hmap != null) {
                if (S.hSh == null || S.hShOf != S.hmap) { S.hSh = new BitmapShader(S.hmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); S.hSh.setFilterMode(BitmapShader.FILTER_MODE_LINEAR); S.hShOf = S.hmap; }
                S.hSh.setLocalMatrix(S.HM); hS = S.hSh;
            } else k = 0f;
            // tint: the clock's own gradient (colTop -> colBot, with the lock -> home mix) in clock coordinates
            int ct = sc.colTop(), cb = sc.colBot(), cr = sc.colRed();
            float gt = sc.bounds.top, gbm = Math.max(sc.bounds.bottom, gt + 1f);
            if (S.tMain == null || ct != S.tTop || cb != S.tBot || cr != S.tRedC || gt != S.tGt || gbm != S.tGb) {
                S.tMain = new LinearGradient(0, gt, 0, gbm, ct, cb, Shader.TileMode.CLAMP);
                S.tRed = new LinearGradient(0, gt, 0, gbm, cr, CosClock.shade(cr, 0.80f), Shader.TileMode.CLAMP);
                S.tTop = ct; S.tBot = cb; S.tRedC = cr; S.tGt = gt; S.tGb = gbm;
            }
            S.tMain.setLocalMatrix(m); S.tRed.setLocalMatrix(m);
            boolean dark = Math.max((ct >> 16) & 255, Math.max((ct >> 8) & 255, ct & 255)) < 176;
            float kk = Math.max(0f, Math.min(1f, k));
            set(S, RS, wallSh, fS, bS, hS, S.tMain, dp, dimMul, kk, dark, glazeA(dark));
            P.setShader(RS);
            int a = Math.round(255 * Math.max(0f, Math.min(1f, aMain)));
            P.setAlpha(a);
            for (int i = 1; i < 4; i++) if ((sc.mask >> i & 1) != 0) c.drawPath(GP[i], P);
            if (!DOT.isEmpty() && (sc.mask & 16) != 0) { P.setAlpha(Math.round(a * Math.min(1f, sc.dotA()))); c.drawPath(DOT, P); }
            if ((sc.mask & 1) != 0 && aRed > 0.004f) {
                // the first digit: the accent gradient, opaque, exactly like the flat fill (CosClock.drawShaders)
                set(S, RS_RED, wallSh, fS, bS, hS, S.tRed, dp, dimMul, kk, dark, 1f);
                P.setShader(RS_RED); P.setAlpha(Math.round(255 * Math.max(0f, Math.min(1f, aRed))));
                c.drawPath(GP[0], P);
            }
            P.setShader(null);
            return true;
        } catch (Throwable t) { err = true; Hook.log("glaze fx: " + t); return false; }
    }
    private static float glazeA(boolean dark) {   // v146: the glaze has its own tint opacity (more wallpaper through, less bright)
        return Math.max(0.2f, Math.min(1f, Lucent.g(dark ? "aodwp_cos_adapt_glaze_a_dark" : "aodwp_cos_adapt_glaze_a", dark ? 90 : 90) / 100f));
    }
    private static void set(St S, RuntimeShader s, Shader wall, Shader f, Shader b, Shader h, Shader tint, float dp, float dim, float k, boolean dark, float ga) {
        s.setInputShader("wall", wall); s.setInputShader("frost", f); s.setInputShader("base", b);
        s.setInputShader("hgt", h); s.setInputShader("tint", tint);
        s.setFloatUniform("T", (dark ? Lucent.g("aodwp_cos_adapt_glaze_t_dark", 0) : Lucent.g("aodwp_cos_adapt_glaze_t", 71)) / 100f);
        s.setFloatUniform("scr", Lucent.g("aodwp_cos_adapt_glaze_scr", 0) / 100f);
        s.setFloatUniform("bend", Lucent.g("aodwp_cos_adapt_glaze_bend", 0) / 10f * dp);
        s.setFloatUniform("rimA", (dark ? Lucent.g("aodwp_cos_adapt_glaze_rim_dark", 0) : Lucent.g("aodwp_cos_adapt_glaze_rim", 7)) / 100f);
        s.setFloatUniform("rimW", Math.max(0.5f, Lucent.g("aodwp_cos_adapt_glaze_rim_w", 15) / 10f * dp));
        s.setFloatUniform("ramb", Lucent.g("aodwp_cos_adapt_glaze_rim_amb", 95) / 100f);
        s.setFloatUniform("rdir", Lucent.g("aodwp_cos_adapt_glaze_rim_dir", 71) / 100f);
        s.setFloatUniform("st", Math.max(1f, 1f / S.hsNow));
        s.setFloatUniform("dim", dim);
        // v148: the tint dims with the wallpaper (AOD / dimmed lock), else a bright tint swamps the dimmed frost and the
        // glaze looks flat; kept readable on a black AOD
        float dk = Lucent.g("aodwp_cos_adapt_glaze_dimt", 100) / 100f;
        s.setFloatUniform("dimT", Math.max(Lucent.g("aodwp_cos_adapt_glaze_dimt_min", 50) / 100f, 1f - (1f - dim) * dk));
        s.setFloatUniform("k", k);
        s.setFloatUniform("ga", ga);
    }
}
