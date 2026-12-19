package com.adrien.aodwallpaper2;

import android.graphics.Canvas;
import android.graphics.RecordingCanvas;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;

/**
 * GPU effects for the ColorOS lock clock (API 33+, hardware canvas only, falls back to the plain draw):
 *  - liquid-metal fill: vertical gradient + a soft diagonal specular band that sweeps down with the wake stretch
 *  - bloom: a blurred copy of the digits under them, breathing in on wake, off on AOD
 *  - motion smear + chromatic split while the digits stretch/bounce (proportional to the local speed, 0 at the fixed top)
 */
final class ClockFx {
    static final String FILL =
        "uniform float4 c0; uniform float4 c1; uniform float4 box; uniform float sheen; uniform float amt;\n" +
        "half4 main(float2 p) {\n" +
        "  float t = clamp((p.y - box.y) / max(1.0, box.w - box.y), 0.0, 1.0);\n" +
        "  float3 c = mix(c0.rgb, c1.rgb, t);\n" +
        "  float u = t + 0.32 * (p.x - box.x) / max(1.0, box.z - box.x);\n" +
        "  float b = exp(-((u - sheen) * (u - sheen)) / 0.0072) + 0.35 * exp(-((u - sheen + 0.16) * (u - sheen + 0.16)) / 0.0009);\n" +
        "  c += (1.0 - c * 0.4) * b * amt;\n" +
        "  float n = fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453) - 0.5;\n" +   // dither: no banding
        "  return half4(half3(clamp(c + n / 255.0, 0.0, 1.0)), 1.0);\n" +
        "}\n";
    static final String SMEAR =
        "uniform shader content; uniform float top; uniform float hgt; uniform float len; uniform float ca;\n" +
        "half4 main(float2 p) {\n" +
        "  float f = clamp((p.y - top) / max(1.0, hgt), 0.0, 1.0);\n" +
        "  float L = len * f; float C = ca * f;\n" +
        "  half4 acc = half4(0.0); half rr = 0.0; half bb = 0.0; half ar = 0.0; half ab = 0.0;\n" +
        "  for (int i = 0; i < 6; i++) {\n" +
        "    float k = float(i) / 5.0 - 0.5;\n" +
        "    float2 q = p + float2(0.0, k * L);\n" +
        "    acc += content.eval(q);\n" +
        "    half4 r = content.eval(q - float2(0.0, C)); rr += r.r; ar += r.a;\n" +
        "    half4 b = content.eval(q + float2(0.0, C)); bb += b.b; ab += b.a;\n" +
        "  }\n" +
        "  acc /= 6.0; rr /= 6.0; bb /= 6.0; ar /= 6.0; ab /= 6.0;\n" +
        "  half a = max(acc.a, max(ar, ab));\n" +
        "  return half4(rr, acc.g, bb, a);\n" +
        "}\n";

    static boolean dead;
    static final RectF R = new RectF();
    static final float[] C0 = new float[4], C1 = new float[4], BOX = new float[4], BOXN = new float[4];

    static final class Fx {
        RenderNode content, glow, raw;
        boolean warm; float lastR = -1f;
        RenderEffect lastEff, smearEff;                      // last effect set on the node / cached smear effect
        float sTop = Float.NaN, sHgt, sLen, sCa;             // inputs of smearEff (rebuilt only when they change)
        RuntimeShader fillMain, fillRed, smear;
    }

    static boolean on() { return !dead && Build.VERSION.SDK_INT >= 33 && Lucent.g("aodwp_cos_clock_fx", 1) == 1; }

    /** Draws the clock with effects; false = caller draws the plain clock. */
    static boolean draw(View v, Canvas cv, CosClock.St s, float aMain, float aRed, float d, float pxRange) {
        if (!on() || !cv.isHardwareAccelerated()) return false;
        try {
            return draw0(v, cv, s, aMain, aRed, d, pxRange);
        } catch (Throwable t) {
            dead = true;
            Hook.log("cos clock fx off: " + t);
            return false;
        }
    }

    private static void rgba(int c, float[] o) {
        o[0] = ((c >> 16) & 255) / 255f; o[1] = ((c >> 8) & 255) / 255f; o[2] = (c & 255) / 255f; o[3] = 1f;
    }

    private static boolean draw0(View v, Canvas cv, CosClock.St s, float aMain, float aRed, float d, float pxRange) {
        CosClock cc = s.draw;
        if (cc.bounds.isEmpty()) return false;
        Fx f = (Fx) s.fx;
        if (f == null) {
            f = new Fx();
            f.content = new RenderNode("cosclock");
            f.glow = new RenderNode("cosclock-glow");
            f.raw = new RenderNode("cosclock-raw");
            f.fillMain = new RuntimeShader(FILL);
            f.fillRed = new RuntimeShader(FILL);
            f.smear = new RuntimeShader(SMEAR);
            s.fx = f;
        }
        float dp = v.getResources().getDisplayMetrics().density;
        long now = SystemClock.uptimeMillis();

        // ---- transition timeline (wake only): sheen sweep + bloom pulse
        float tw = s.wTarget && s.wT0 != 0 ? (now - s.wT0) : 1e9f;
        int sheenMs = Math.max(1, Lucent.g("aodwp_cos_clock_sheen_ms", 950));
        float ts = Math.min(1f, tw / sheenMs);
        float sheenPos = CosClock.lerp(-0.35f, 1.4f, 1f - (1f - ts) * (1f - ts) * (1f - ts));
        float sheenAmt = (float) Math.sin(Math.PI * ts) * Lucent.g("aodwp_cos_clock_sheen", 65) / 100f;
        float tp = Math.min(1f, tw / 750f);
        float pulse = (float) Math.sin(Math.PI * tp) * Lucent.g("aodwp_cos_clock_glow_pulse", 30) / 100f;
        float glowA = (1f - d) * (Lucent.g("aodwp_cos_clock_glow", 20) / 100f + pulse);
        s.fxActive = ts < 1f || tp < 1f;

        // ---- fill shaders (also used at rest: gradient + dither)
        RectF b = cc.bounds;
        BOX[0] = b.left; BOX[1] = b.top; BOX[2] = b.right; BOX[3] = b.bottom;
        rgba(cc.colTop(), C0); rgba(cc.colBot(), C1);
        set(f.fillMain, sheenPos, sheenAmt);
        rgba(cc.colRed(), C0); rgba(CosClock.shade(cc.colRed(), 0.80f), C1);
        set(f.fillRed, sheenPos, sheenAmt * 0.6f);

        // ---- content node around the clock (margin for bloom + smear)
        float vel = s.wAnim ? s.wV * pxRange : 0f;                // px/s of the bottom edge
        float len = Math.min(Lucent.g("aodwp_cos_clock_smear_max", 34) * dp,
                             Math.abs(vel) * Lucent.g("aodwp_cos_clock_smear", 22) / 1000f);
        float glowR = Lucent.g("aodwp_cos_clock_glow_r", 26) * dp * (1f + pulse);
        float m = glowR * 2.5f + len + 8 * dp;
        R.set(b); R.inset(-m, -m);
        int l = (int) Math.floor(R.left), t = (int) Math.floor(R.top), r = (int) Math.ceil(R.right), bt = (int) Math.ceil(R.bottom);
        // raw (no effect): the digits with their glow margin
        RenderNode rn = f.raw;
        rn.setPosition(l, t, r, bt);
        RecordingCanvas rc = rn.beginRecording();
        rc.translate(-l, -t);
        cc.drawWith(rc, aMain, aRed, f.fillMain, f.fillRed);
        rn.endRecording();
        // content node: only a small margin for the smear, so the shader runs on few pixels
        float m2 = len + 8 * dp;
        boolean scene = SceneLight.on();
        if (scene) m2 = Math.max(m2, len + SceneLight.shadowOff(dp) * 1.8f + 6 * dp);   // v59: room for the soft shadow
        R.set(b); R.inset(-m2, -m2);
        int cl = (int) Math.floor(R.left), ct = (int) Math.floor(R.top), cr = (int) Math.ceil(R.right), cb = (int) Math.ceil(R.bottom);
        RenderNode cn = f.content;
        cn.setPosition(cl, ct, cr, cb);
        RecordingCanvas cc2 = cn.beginRecording();
        cc2.translate(-cl, -ct);
        cc2.drawRenderNode(rn);
        cn.endRecording();
        boolean warm = f.warm;
        RenderEffect eff = null;
        if (len > 0.75f || !warm) {
            float sl = len > 0.75f ? len : 0f;
            float sc = len > 0.75f ? Math.signum(vel) * len * Lucent.g("aodwp_cos_clock_chroma", 30) / 100f : 0f;
            float st = b.top - ct, sh = b.height();
            if (f.smearEff == null || st != f.sTop || sh != f.sHgt || sl != f.sLen || sc != f.sCa) {
                f.smear.setFloatUniform("top", st);
                f.smear.setFloatUniform("hgt", sh);
                f.smear.setFloatUniform("len", sl);
                f.smear.setFloatUniform("ca", sc);
                f.smearEff = RenderEffect.createRuntimeShaderEffect(f.smear, "content");
                f.sTop = st; f.sHgt = sh; f.sLen = sl; f.sCa = sc;
            }
            eff = f.smearEff;
        }
        if (scene) {                                              // v59: wallpaper lights the digits
            SceneLight.cx = s.pos[0] + b.centerX(); SceneLight.cy = s.pos[1] + b.centerY();
            if (s.fxActive || s.wAnim || s.animating) SceneLight.busyUntil = now + 500;   // no capture while it moves
            BOXN[0] = b.left - cl; BOXN[1] = b.top - ct; BOXN[2] = b.right - cl; BOXN[3] = b.bottom - ct;
            RuntimeShader ls = null;
            try { ls = SceneLight.effect(v, cl, ct, s.pos, BOXN); } catch (Throwable e) { Hook.log("scene light fx: " + e); }
            if (ls != null) {
                RenderEffect le = RenderEffect.createRuntimeShaderEffect(ls, "content");
                eff = eff == null ? le : RenderEffect.createChainEffect(le, eff);
            }
        }
        if (eff != f.lastEff) { cn.setRenderEffect(eff); f.lastEff = eff; }   // identity: skip redundant node dirtying

        // ---- bloom under the digits: quarter-resolution blur (cheap), drawn scaled up
        if (glowA > 0.005f || !warm) {
            RenderNode g = f.glow;
            int gw = Math.max(1, (r - l) / 4), gh = Math.max(1, (bt - t) / 4);
            g.setPosition(0, 0, gw, gh);
            RecordingCanvas gc = g.beginRecording();
            gc.scale(0.25f, 0.25f);
            gc.translate(-l, -t);
            gc.drawRenderNode(rn);
            g.endRecording();
            float gr = Math.max(1f, glowR / 4f);
            if (Math.abs(gr - f.lastR) > 0.4f) {
                g.setRenderEffect(RenderEffect.createBlurEffect(gr, gr, Shader.TileMode.DECAL));
                f.lastR = gr;
            }
            g.setAlpha(glowA > 0.005f ? Math.min(1f, glowA) : 0.003f);
            cv.save();
            cv.translate(l, t);
            cv.scale(4f, 4f);
            cv.drawRenderNode(g);
            cv.restore();
        }
        f.warm = true;
        cv.drawRenderNode(cn);
        return true;
    }

    /** v105: one frame's effect values (main thread), so another thread (the stage) can draw the same look. */
    static final class P { float sheenPos, sheenAmt, glowA, glowR, len, ca; boolean scene; }
    /** Same maths and side effects as draw0's timeline/smear section (call instead of draw(), on the main thread). */
    static void params(View v, CosClock.St s, float d, float pxRange, P o) {
        float dp = v.getResources().getDisplayMetrics().density;
        long now = SystemClock.uptimeMillis();
        float tw = s.wTarget && s.wT0 != 0 ? (now - s.wT0) : 1e9f;
        int sheenMs = Math.max(1, Lucent.g("aodwp_cos_clock_sheen_ms", 950));
        float ts = Math.min(1f, tw / sheenMs);
        o.sheenPos = CosClock.lerp(-0.35f, 1.4f, 1f - (1f - ts) * (1f - ts) * (1f - ts));
        o.sheenAmt = (float) Math.sin(Math.PI * ts) * Lucent.g("aodwp_cos_clock_sheen", 65) / 100f;
        float tp = Math.min(1f, tw / 750f);
        float pulse = (float) Math.sin(Math.PI * tp) * Lucent.g("aodwp_cos_clock_glow_pulse", 30) / 100f;
        o.glowA = (1f - d) * (Lucent.g("aodwp_cos_clock_glow", 20) / 100f + pulse);
        s.fxActive = ts < 1f || tp < 1f;
        float vel = s.wAnim ? s.wV * pxRange : 0f;
        o.len = Math.min(Lucent.g("aodwp_cos_clock_smear_max", 34) * dp, Math.abs(vel) * Lucent.g("aodwp_cos_clock_smear", 22) / 1000f);
        o.ca = o.len > 0.75f ? Math.signum(vel) * o.len * Lucent.g("aodwp_cos_clock_chroma", 30) / 100f : 0f;
        o.glowR = Lucent.g("aodwp_cos_clock_glow_r", 26) * dp * (1f + pulse);
        o.scene = SceneLight.on();
        if (o.scene) {
            RectF b = s.draw.bounds;
            SceneLight.cx = s.pos[0] + b.centerX(); SceneLight.cy = s.pos[1] + b.centerY();
            if (s.fxActive || s.wAnim || s.animating) SceneLight.busyUntil = now + 500;
            try { SceneLight.request(v); } catch (Throwable ignored) {}   // keep the wallpaper snapshot fresh, as effect() does
        }
    }

    private static void set(RuntimeShader sh, float sheenPos, float amt) {
        sh.setFloatUniform("c0", C0);
        sh.setFloatUniform("c1", C1);
        sh.setFloatUniform("box", BOX);
        sh.setFloatUniform("sheen", sheenPos);
        sh.setFloatUniform("amt", Math.max(0f, amt));
    }
}
