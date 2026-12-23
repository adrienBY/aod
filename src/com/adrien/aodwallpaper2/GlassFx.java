package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RenderEffect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

/**
 * v95: the water on the glass is drawn by one RuntimeShader RenderEffect over the whole screen's views: it reads the
 * live UI the same frame (no screen capture, no lag), magnifies what is under each drop and shows the wallpaper
 * upside down through it, like a real drop on a window.
 *
 * Safety: the first time a process uses the effect it leaves a marker file; if the process dies within a few seconds,
 * the next one finds the marker and draws the drops the plain way instead (for ten minutes).
 */
final class GlassFx {
    static final String AGSL =
        "uniform shader content;\n" +
        "uniform shader hmap;\n" +
        "uniform shader wall;\n" +
        "uniform shader light;\n" +
        "uniform float tex;\n" +
        "uniform float hmax;\n" +
        "uniform float alpha;\n" +
        "uniform float bend;\n" +
        "uniform float wallOn;\n" +
        "\n" +
        "float hash(float2 p) { return fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453); }\n" +
        "half4 main(float2 p) {\n" +
        "    half4 c = content.eval(p);\n" +
        "    if (alpha <= 0.0) { return c; }\n" +
        "    float h = hmap.eval(p).a;\n" +
        "    if (h < 0.004) { return c; }\n" +
        "    float hl = hmap.eval(p - float2(tex, 0.0)).a, hr = hmap.eval(p + float2(tex, 0.0)).a;\n" +
        "    float hu = hmap.eval(p - float2(0.0, tex)).a, hd = hmap.eval(p + float2(0.0, tex)).a;\n" +
        "    float2 g = float2(hr - hl, hd - hu) * (hmax / (2.0 * tex));\n" +
        "    float3 n = normalize(float3(-g, 1.0));\n" +
        "    float th = h * hmax;\n" +
        "    float edge = 1.0 - n.z;\n" +
        "    // what lies on the glass (the UI) is magnified, upright; the world beyond (the wallpaper) is seen upside down\n" +
        "    float2 o = -n.xy;\n" +
        "    half4 ui = content.eval(p + o * (th * 1.4 + 6.0 * tex * edge) * bend);\n" +
        "    half3 bg = wall.eval(p + o * (34.0 * tex) * bend).rgb;\n" +
        "    half3 col = ui.rgb + bg * (1.0 - ui.a) * half(wallOn) ;\n" +
        "    half ca = ui.a + (1.0 - ui.a) * half(wallOn);\n" +
        "    col = col / max(ca, 0.001);\n" +
        "    // thick water dims a little, the rim goes dark where the light escapes\n" +
        "    col *= half(0.97 - 0.28 * pow(edge, 1.6));\n" +
        "    half3 sky = light.eval(p + float2(o.x * 30.0 * tex, -40.0 * tex)).rgb;\n" +
        "    float F = pow(edge, 2.5);\n" +
        "    col += sky * half(F * 0.55 * clamp(0.5 - n.y * 1.2, 0.0, 1.0));\n" +
        "    // light from above gathers in the lower half of the drop\n" +
        "    col += (sky * 0.5 + 0.15) * half(max(0.0, n.y) * edge * 0.9 * smoothstep(0.0, 0.3, h));\n" +
        "    float3 hv = normalize(normalize(float3(-0.4, -0.75, 0.55)) + float3(0.0, 0.0, 1.0));\n" +
        "    float nh = max(dot(n, hv), 0.0);\n" +
        "    col += half(pow(nh, 220.0) * 1.1 + pow(nh, 24.0) * 0.04);\n" +
        "    float a = smoothstep(0.004, 0.05, h) * alpha;\n" +
        "    col += half((hash(p) - 0.5) / 255.0);\n" +
        "    half4 w = half4(clamp(col, 0.0, 1.0), 1.0);\n" +
        "    return mix(c, w, half(a));\n" +
        "}\n";

    static Glass glass;
    static Bitmap bm; static final Bitmap[] BMS = new Bitmap[2]; static int bmI; static java.nio.ByteBuffer buf;
    static RuntimeShader sh; static boolean broken, bad, checked, warmed, warming;
    static java.io.File arm; static long armAt;
    static java.lang.ref.WeakReference<View> host;
    static boolean shown;
    static final Matrix M = new Matrix();
    static final int[] LOC = new int[2];
    static float fx = -1f, fy;
    static int moving;
    static float lastAlpha = -1f, lastBend = -1f, lastWall = -1f; static int lastLx, lastLy; static boolean soft;

    static void log(String s, Throwable t) { Hook.log("wx: glass: " + s, t); }
    static void log(String s) { Weather.log("glass: " + s); }

    /** The one glass of this process, sized to the display so lock and home agree. */
    static Glass glass(Context c) {
        android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
        float W = dm.widthPixels / dm.density, H = dm.heightPixels / dm.density;
        if (glass == null || Math.abs(glass.W - W) > 1f || Math.abs(glass.H - H) > 1f) { glass = new Glass(W, H); bm = null; }
        if (Glass.seeds == null) {
            final android.content.ContentResolver cr = c.getContentResolver();
            Glass.seeds = new Glass.Seeds() {
                public long get() { try { return android.provider.Settings.Global.getLong(cr, "aodwp_wx_seed", -1L); } catch (Throwable t) { return -1L; } }
                public void put(long k0) { try { android.provider.Settings.Global.putLong(cr, "aodwp_wx_seed", k0); } catch (Throwable t) { /* the launcher can't write settings: it joins SystemUI's */ } }
            };
        }
        return glass;
    }

    /** Off-screen: keep the water going on the shared clock (cheap; no drawing). */
    static void idle(Context c, int I, boolean on) {
        try { glass(c).advance(System.nanoTime(), I, on); } catch (Throwable t) { log("idle: ", t); }
    }

    static boolean usable(Context c) {
        if (broken || bad || android.os.Build.VERSION.SDK_INT < 33 || Weather.g("aodwp_wx_glassfx", 1) != 1) return false;
        long now = SystemClock.uptimeMillis();
        if (!checked) {
            checked = true;
            try {
                arm = new java.io.File(c.getFilesDir(), "aodwp_glassfx_armed");
                if (arm.exists() && System.currentTimeMillis() - arm.lastModified() < 600000L) { bad = true; log("the last process died while the glass effect was new: plain drops for now"); return false; }
                java.io.FileOutputStream o = new java.io.FileOutputStream(arm); o.write(1); o.close(); armAt = now;
            } catch (Throwable t) { arm = null; }
        }
        if (arm != null && armAt > 0 && now - armAt > 8000L) { try { arm.delete(); } catch (Throwable ignored) {} arm = null; log("effect ok"); }
        return true;
    }

    static RuntimeShader shader() {
        if (sh == null && !broken) {
            try { sh = new RuntimeShader(AGSL); log("on the GPU"); } catch (Throwable t) { broken = true; log("shader: ", t); }
        }
        return sh;
    }

    /** Points the effect at the screen's views. Returns false to fall back to plain drops. */
    static boolean apply(View hostV, Glass g, int bit, float dp, float alpha, boolean wallOn, boolean refract, long nowNs) {
        try {
            if (!usable(hostV.getContext()) || shader() == null) return false;
            View old = host != null ? host.get() : null;
            if (old != null && old != hostV) old.setRenderEffect(null);
            host = new java.lang.ref.WeakReference<>(hostV);
            if (bm == null) {
                BMS[0] = Bitmap.createBitmap(g.TW, g.TH, Bitmap.Config.ALPHA_8); BMS[1] = Bitmap.createBitmap(g.TW, g.TH, Bitmap.Config.ALPHA_8);
                bm = BMS[0];
                buf = java.nio.ByteBuffer.wrap(g.hm);
                g.dirty = true;
            }
            hostV.getLocationOnScreen(LOC);
            float wl = wallOn && Weather.WALL_FULL[bit] != null ? 1f : 0f, bd = refract ? 1f : 0f, al = Math.min(1f, alpha);
            if (shown && !soft && old == hostV && !g.dirty && g.moving == 0 && al == lastAlpha && wl == lastWall && bd == lastBend && LOC[0] == lastLx && LOC[1] == lastLy) return true;   // nothing changed
            boolean wet = g.raster(nowNs);
            if (!wet || alpha <= 0.003f) { clearSoft(); return true; }
            bmI ^= 1; bm = BMS[bmI];      // double-buffered: the render thread may still be reading last frame's
            buf.rewind(); bm.copyPixelsFromBuffer(buf);
            BitmapShader hs = new BitmapShader(bm, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            hs.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
            M.setScale(dp * Glass.TEX, dp * Glass.TEX); M.postTranslate(-LOC[0], -LOC[1]); hs.setLocalMatrix(M);
            sh.setInputShader("hmap", hs);
            if (cW != Weather.WALL_FULL[bit] || cL != Weather.LIGHT_BM[bit] || cX != LOC[0] || cY != LOC[1]) {
                cW = Weather.WALL_FULL[bit]; cL = Weather.LIGHT_BM[bit]; cX = LOC[0]; cY = LOC[1];
                cWs = screenShader(cW, dp); cLs = screenShader(cL, dp);
            }
            Shader w = cWs, l = cLs;
            sh.setInputShader("wall", w != null ? w : flat());
            sh.setInputShader("light", l != null ? l : flat());
            sh.setFloatUniform("tex", dp * Glass.TEX);
            sh.setFloatUniform("hmax", Glass.HMAX * dp);
            sh.setFloatUniform("alpha", al);
            sh.setFloatUniform("bend", bd);
            sh.setFloatUniform("wallOn", wl);
            hostV.setRenderEffect(RenderEffect.createRuntimeShaderEffect(sh, "content"));
            lastAlpha = al; lastWall = wl; lastBend = bd; lastLx = LOC[0]; lastLy = LOC[1]; soft = false;
            if (!shown) { shown = true; log("drawing on " + hostV.getClass().getSimpleName() + " " + hostV.getWidth() + "x" + hostV.getHeight()); }
            return true;
        } catch (Throwable t) { broken = true; log("apply: ", t); clear(); return false; }
    }

    /** A bitmap covering the screen (any size) as a shader in screen pixels, offset into the host's coordinates. */
    static Shader screenShader(Bitmap b, float dp) {
        if (b == null) return null;
        BitmapShader s = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        View hv = host != null ? host.get() : null;
        android.util.DisplayMetrics dm = hv != null ? hv.getResources().getDisplayMetrics() : null;
        float sw = dm != null ? dm.widthPixels : b.getWidth() * dp, shh = dm != null ? dm.heightPixels : b.getHeight() * dp;
        Matrix m = new Matrix(); m.setScale(sw / b.getWidth(), shh / b.getHeight()); m.postTranslate(-LOC[0], -LOC[1]);
        s.setLocalMatrix(m);
        return s;
    }
    static Bitmap cW, cL; static Shader cWs, cLs; static int cX = -99999, cY;
    static Shader flatSh;
    static Shader flat() {
        if (flatSh == null) { Bitmap b = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888); b.eraseColor(0xFF2A3440); flatSh = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); }
        return flatSh;
    }

    /** Removes the effect (its offscreen pass and memory). Use when the screen goes dark for a while. */
    static void clear() {
        View h = host != null ? host.get() : null;
        if (h != null && shown) { try { h.setRenderEffect(null); } catch (Throwable ignored) {} }
        shown = false; soft = false;
    }
    /**
     * Hides the water but keeps the effect (and its GPU layer) in place, so bringing it back is free: removing and
     * re-adding a RenderEffect reallocates a full-screen image, a hitch right in the middle of a transition.
     */
    static void clearSoft() {
        View h = host != null ? host.get() : null;
        if (h == null || !shown || soft || sh == null) return;
        try { sh.setFloatUniform("alpha", 0f); h.setRenderEffect(RenderEffect.createRuntimeShaderEffect(sh, "content")); soft = true; lastAlpha = 0f; }
        catch (Throwable t) { clear(); }
    }
    /** From the layer's poll: forget the crash marker once the effect has run a while. */
    static void maint() {
        if (arm != null && armAt > 0 && SystemClock.uptimeMillis() - armAt > 8000L) { try { arm.delete(); } catch (Throwable ignored) {} arm = null; log("effect ok"); }
    }

    /**
     * Compiles the effect once, early, on the layer itself (invisible: one transparent pixel), so the ~0.4 s GPU
     * pipeline build does not land on the first unlock. Call from the layer's draw; returns true while warming.
     */
    static boolean warm(View layer, Canvas c) {
        if (warmed) return false;
        try {
            if (warming) { layer.setRenderEffect(null); warmed = true; warming = false; return false; }
            if (!usable(layer.getContext()) || shader() == null) { warmed = true; return false; }
            Bitmap b = Bitmap.createBitmap(4, 4, Bitmap.Config.ALPHA_8);
            BitmapShader hs = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); hs.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
            sh.setInputShader("hmap", hs); sh.setInputShader("wall", flat()); sh.setInputShader("light", flat());
            sh.setFloatUniform("tex", 3f); sh.setFloatUniform("hmax", 27f); sh.setFloatUniform("alpha", 1f); sh.setFloatUniform("bend", 1f); sh.setFloatUniform("wallOn", 1f);
            layer.setRenderEffect(RenderEffect.createRuntimeShaderEffect(sh, "content"));
            Paint p = new Paint(); p.setColor(0x01000000); c.drawRect(0, 0, 1, 1, p);
            warming = true; layer.postInvalidateOnAnimation();
            return true;
        } catch (Throwable t) { warmed = true; warming = false; log("warm: ", t); return false; }
    }
}
