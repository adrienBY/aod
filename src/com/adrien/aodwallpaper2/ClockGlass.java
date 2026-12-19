package com.adrien.aodwallpaper2;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;

/**
 * v112 "real glass" for the Glass clock style (HyperOS 4): each digit is a slab of glass that refracts the wallpaper
 * behind it, frosts it a little, and catches light on its curved rim. Drawn on the wallpaper canvas (Stage), where the
 * wallpaper bitmap is at hand. The glass surface is a blurred copy of the digits (a low-res height map, rebuilt only
 * when the layout changes); its slope bends the wallpaper lookup and lights the edges. Coverage comes from drawing the
 * digit paths themselves, so the outlines stay sharp.
 */
final class ClockGlass {
    private ClockGlass() {}

    // v114: flat slab, crisp polished rim. The photo stays visible (screen-brightened, never mixed toward white), no
    // shadow side, and the view bends only in a thin band along the edge. d = distance from the edge in px, estimated
    // from the blurred height map (h = 0.5 on the outline) and its slope.
    // v116 (fitted to the HyperOS 4 reference's pixels): a thick flat slab - what lies behind a stroke shows through
    // offset as a whole (~28 dp right, 11 dp up: the tower's copy inside the "0"), softly frosted (~6 px) and milky
    // (darks lifted more than lights), a slight bend only right at the edge, a hairline edge with a faint glow inside it, brighter
    // where the edge faces down-left. No tube shading, no dark side.
    static final String SRC =
        "uniform shader wall; uniform shader frost; uniform shader hgt;\n" +
        "uniform float refr; uniform float lift; uniform float rimA; uniform float rimW; uniform float st; uniform float dim; uniform float frostK; uniform float2 off;\n" +
        "half4 main(float2 p) {\n" +
        "  float h = hgt.eval(p).a;\n" +
        "  float hx = hgt.eval(p + float2(st, 0)).a - hgt.eval(p - float2(st, 0)).a;\n" +
        "  float hy = hgt.eval(p + float2(0, st)).a - hgt.eval(p - float2(0, st)).a;\n" +
        "  float2 g = float2(hx, hy) / (2.0 * st);\n" +
        "  float gl = length(g);\n" +
        "  float d = gl > 1e-4 ? max(h - 0.5, 0.0) / gl : 1e4;\n" +
        "  float2 n = gl > 1e-4 ? g / gl : float2(0);\n" +
        "  float prof = clamp((1.0 - h) * 2.0, 0.0, 1.0);\n" +
        "  float2 q = p + off - n * refr * prof;\n" +
        "  half3 bg = mix(wall.eval(q).rgb, frost.eval(q).rgb, half(frostK));\n" +
        "  half3 col = bg * half(1.0 - 1.2 * lift) + half(1.6 * lift);\n" +
        "  float glow = exp(-d / (rimW * 3.0)) * 0.12;\n" +
        "  float lit = 0.35 + 0.65 * max(dot(-n, float2(-0.34, 0.94)), 0.0);\n" +
        "  col += half(glow * rimA * lit);\n" +
        "  return half4(min(col, half3(1.0)) * half(dim), 1.0);\n" +
        "}\n";

    /** v115: the frosted copy of the wallpaper: 1/8 size, three box blurs (~22 px on screen), made once per wallpaper
     *  bitmap off the render thread; until it exists the glass shows the sharp wallpaper. */
    private static volatile Bitmap frostBmp, frostOf; private static volatile boolean frostBusy;
    private static BitmapShader frostSh; private static Bitmap frostShOf;
    private static void frostFor(final Bitmap wall, Rect frame) {
        if (frostOf == wall || frostBusy) return;
        frostBusy = true;
        final int tw = Math.max(8, frame.width() / 4), th = Math.max(8, frame.height() / 4);
        new Thread(new Runnable() { public void run() {
            try {
                long t0 = android.os.SystemClock.uptimeMillis();
                Bitmap sw = wall.getConfig() == Bitmap.Config.HARDWARE ? wall.copy(Bitmap.Config.ARGB_8888, false) : wall;
                Bitmap sm = Bitmap.createScaledBitmap(sw, tw, th, true);
                if (sw != wall) sw.recycle();
                int[] a = new int[tw * th], b = new int[tw * th];
                sm.getPixels(a, 0, tw, 0, 0, tw, th);
                if (sm != wall) sm.recycle();
                for (int k = 0; k < 3; k++) { box(a, b, tw, th, 1, true); box(b, a, tw, th, 1, false); }
                frostBmp = Bitmap.createBitmap(a, tw, th, Bitmap.Config.ARGB_8888);
                frostOf = wall;
                Hook.log("clock glass: frost " + tw + "x" + th + " in " + (android.os.SystemClock.uptimeMillis() - t0) + " ms");
                try { WallDim.pump(); } catch (Throwable ignored) {}
            } catch (Throwable t) { frostBmp = null; frostOf = wall; Hook.log("clock glass frost: " + t); }
            finally { frostBusy = false; }
        }}, "aodwp-frost").start();
    }
    private static void box(int[] src, int[] dst, int w, int h, int r, boolean horiz) {
        int n = 2 * r + 1, len = horiz ? w : h, lines = horiz ? h : w;
        for (int l = 0; l < lines; l++) {
            int sa = 0, sr = 0, sg = 0, sb = 0;
            for (int i = -r; i <= r; i++) { int c = src[idx(Math.max(0, Math.min(len - 1, i)), l, w, horiz)];
                sa += c >>> 24; sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255; }
            for (int i = 0; i < len; i++) {
                dst[idx(i, l, w, horiz)] = ((sa / n) << 24) | ((sr / n) << 16) | ((sg / n) << 8) | (sb / n);
                int o = src[idx(Math.max(0, i - r), l, w, horiz)], ni = src[idx(Math.min(len - 1, i + r + 1), l, w, horiz)];
                sa += (ni >>> 24) - (o >>> 24); sr += ((ni >> 16) & 255) - ((o >> 16) & 255);
                sg += ((ni >> 8) & 255) - ((o >> 8) & 255); sb += (ni & 255) - (o & 255);
            }
        }
    }
    private static int idx(int i, int l, int w, boolean horiz) { return horiz ? l * w + i : i * w + l; }

    private static RuntimeShader rs;
    private static boolean err;
    private static Bitmap hmap;
    private static final Matrix HM = new Matrix(), WM = new Matrix(), TM = new Matrix(), FM = new Matrix();
    private static final Path[] GP = {new Path(), new Path(), new Path(), new Path()};
    private static final Path DOT = new Path();
    private static final RectF R = new RectF(), TR = new RectF();
    private static final float[] KEY = new float[9], MV = new float[9];
    private static int keyD = -1, keyMask = -1; private static float keyB;
    private static Bitmap lastWall; private static BitmapShader wallSh;
    private static final Paint P = new Paint(Paint.ANTI_ALIAS_FLAG), HP = new Paint(Paint.ANTI_ALIAS_FLAG), RP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final float HS = 0.5f, HS_MOVE = 0.2f;
    private static float hsNow = HS, hpBlurR; private static long lastChange, rebuildMax; private static int rebuilds;
    private static BlurMaskFilter hpBlur;
    private static final Path TP = new Path();
    private static final Runnable SETTLE = new Runnable() { public void run() { WallDim.pump(); } };   // one frame to refine             // height map resolution (of surface px)

    static boolean on() { return CosClock.gOn && Lucent.g("aodwp_cos_clock_glass_real", 1) == 1 && !err; }

    /** @param m local (clock) -> surface px; the canvas is in surface px. False = not drawn (caller draws flat glass). */
    static boolean draw(Canvas c, CosClock sc, Matrix m, Bitmap wall, Rect frame, float dimMul, float alpha) {
        if (err || wall == null || wall.isRecycled() || sc.bounds.isEmpty() || alpha <= 0.004f) return false;
        if (!c.isHardwareAccelerated()) return false;
        try {
            float dp = android.content.res.Resources.getSystem().getDisplayMetrics().density;
            float blur = Math.max(2f, Lucent.g("aodwp_cos_clock_glass_soft", 4) * dp);          // surface px
            m.getValues(MV);
            boolean same = sc.layoutKey() == keyD && sc.mask == keyMask && blur == keyB;
            for (int i = 0; i < 9 && same; i++) same = MV[i] == KEY[i];
            long now = android.os.SystemClock.uptimeMillis();
            if (!same) {
                lastChange = now;
                try { if (WallDim.H != null) { WallDim.H.removeCallbacks(SETTLE); WallDim.H.postDelayed(SETTLE, 140); } } catch (Throwable ignored) {}
            }
            // v112b: while the clock moves (wake stretch, wake/sleep), a coarse height map (a few ms); once it rests for
            // 120 ms, one fine rebuild. The fine one at every frame cost 10-20 ms: the AOD -> lock stretch looked stiff.
            float hsWant = now - lastChange < 120 ? HS_MOVE : HS;
            if (!same || hmap == null || (hsWant != hsNow && now - lastChange >= 120)) {
                hsNow = hsWant;
                long t0 = now;
                System.arraycopy(MV, 0, KEY, 0, 9); keyD = sc.layoutKey(); keyMask = sc.mask; keyB = blur;
                for (int i = 0; i < 4; i++) { GP[i].set(sc.glyph[i]); GP[i].transform(m); }
                DOT.reset();
                if (sc.dotA() > 0f) { RectF d = sc.dotRect(); float r = d.width() * 0.5f; DOT.addRoundRect(d, r, r, Path.Direction.CW); DOT.transform(m); }
                R.set(sc.bounds); m.mapRect(R); R.inset(-blur * 3f, -blur * 3f);
                float HSc = hsNow;
                int w = Math.max(1, (int) Math.ceil(R.width() * HSc)), h = Math.max(1, (int) Math.ceil(R.height() * HSc));
                if (hmap == null || hmap.getWidth() != w || hmap.getHeight() != h) {
                    if (hmap != null) hmap.recycle();
                    hmap = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8);
                } else hmap.eraseColor(0);
                Canvas hc = new Canvas(hmap);
                TM.setTranslate(-R.left, -R.top); TM.postScale(HSc, HSc);
                HP.setColor(0xFFFFFFFF);
                float br = Math.max(1f, blur * HSc);
                if (hpBlur == null || br != hpBlurR) { hpBlur = new BlurMaskFilter(br, BlurMaskFilter.Blur.NORMAL); hpBlurR = br; }
                HP.setMaskFilter(hpBlur);
                for (int i = 0; i < 4; i++) {
                    if ((sc.mask >> i & 1) == 0) continue;
                    TP.set(GP[i]); TP.transform(TM); hc.drawPath(TP, HP);
                }
                HM.setScale(1f / HSc, 1f / HSc); HM.postTranslate(R.left, R.top);
                long dt = android.os.SystemClock.uptimeMillis() - t0;
                if (dt > rebuildMax) rebuildMax = dt;
                if (++rebuilds % 200 == 0 || dt > 12) Hook.log("clock glass: height map " + w + "x" + h + " in " + dt + " ms (max " + rebuildMax + ", n " + rebuilds + ")");
            }
            if (rs == null) rs = new RuntimeShader(SRC);
            if (wall != lastWall || wallSh == null) { wallSh = new BitmapShader(wall, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR); wallSh.setFilterMode(BitmapShader.FILTER_MODE_LINEAR); lastWall = wall; }
            WM.setRectToRect(new RectF(0, 0, wall.getWidth(), wall.getHeight()), new RectF(frame), Matrix.ScaleToFit.FILL);
            wallSh.setLocalMatrix(WM);
            BitmapShader hs = new BitmapShader(hmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            hs.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);   // smooth slopes (nearest gave stair steps on the curves)
            hs.setLocalMatrix(HM);
            rs.setInputShader("wall", wallSh);
            rs.setInputShader("hgt", hs);
            frostFor(wall, frame);
            Bitmap fb = frostOf == wall ? frostBmp : null;
            if (fb != null) {
                if (frostSh == null || frostShOf != fb) { frostSh = new BitmapShader(fb, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR); frostSh.setFilterMode(BitmapShader.FILTER_MODE_LINEAR); frostShOf = fb; }
                FM.setRectToRect(new RectF(0, 0, fb.getWidth(), fb.getHeight()), new RectF(frame), Matrix.ScaleToFit.FILL);
                frostSh.setLocalMatrix(FM);
            }
            rs.setInputShader("frost", fb != null ? frostSh : wallSh);
            rs.setFloatUniform("frostK", fb != null ? Lucent.g("aodwp_cos_clock_glass_frost", 100) / 100f : 0f);
            rs.setFloatUniform("refr", Lucent.g("aodwp_cos_clock_glass_refr", 10) * dp / 3f);
            rs.setFloatUniform("rimW", Math.max(0.6f, CosClock.gRimW / 0.005f * 0.43f * dp));
            rs.setFloatUniform("lift", CosClock.gFill * 0.25f);
            rs.setFloatUniform("off", Lucent.g("aodwp_cos_clock_glass_offx", 28) * dp, Lucent.g("aodwp_cos_clock_glass_offy", -11) * dp);
            rs.setFloatUniform("rimA", Math.min(1f, CosClock.gRim * 0.44f));
            rs.setFloatUniform("dim", dimMul);
            rs.setFloatUniform("st", Math.max(1f, 1f / hsNow));
            P.setShader(rs);
            P.setAlpha(Math.round(255 * Math.max(0f, Math.min(1f, alpha))));
            for (int i = 0; i < 4; i++) if ((sc.mask >> i & 1) != 0) c.drawPath(GP[i], P);
            if (!DOT.isEmpty() && (sc.mask & 16) != 0) c.drawPath(DOT, P);
            P.setShader(null);
            // v117: the edge is a true hairline along the outline (the height map only gives the soft glow inside it)
            RP.setStyle(Paint.Style.STROKE); RP.setStrokeJoin(Paint.Join.ROUND);
            RP.setStrokeWidth(Math.max(1f, CosClock.gRimW / 0.005f * 0.53f * dp));
            RP.setBlendMode(android.graphics.BlendMode.PLUS);
            int ra = Math.round(255 * Math.max(0f, Math.min(1f, alpha)) * dimMul * Math.min(1f, CosClock.gRim * 0.185f));
            RP.setColor(android.graphics.Color.argb(Math.max(0, Math.min(255, ra)), 255, 255, 255));
            for (int i = 0; i < 4; i++) if ((sc.mask >> i & 1) != 0) c.drawPath(GP[i], RP);
            return true;
        } catch (Throwable t) { err = true; Hook.log("glass fx: " + t); return false; }
    }
}
