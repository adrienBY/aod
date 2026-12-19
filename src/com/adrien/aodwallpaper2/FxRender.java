package com.adrien.aodwallpaper2;

import android.graphics.Canvas;
import android.graphics.RecordingCanvas;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.RuntimeShader;
import android.graphics.Shader;

/**
 * v105: ClockFx's look (liquid-metal fill + sheen, bloom, motion smear, scene light) drawn from a ClockFx.P snapshot
 * with this instance's own nodes, shaders and scratch arrays - so the wallpaper thread can draw exactly what the view
 * would, while the view keeps its own ClockFx state. Same steps as ClockFx.draw0; the scene light is the wallpaper
 * variant (SceneLight.effectWp), which samples the same snapshot.
 */
final class FxRender {
    private final RenderNode raw, content, glow;
    private RuntimeShader fillMain, fillRed, smear;
    private RenderEffect smearEff;
    private float sTop = Float.NaN, sHgt, sLen, sCa, lastR = -1f;
    private boolean warm, dead;
    private final float[] c0 = new float[4], c1 = new float[4], box = new float[4], boxn = new float[4];
    private final RectF r = new RectF();

    FxRender(String name) {
        raw = new RenderNode(name + "-raw");
        content = new RenderNode(name);
        glow = new RenderNode(name + "-glow");
    }

    /**
     * Draws cc (built, in its own coordinates) on cv. pos = the clock view's origin on screen (scene light sampling);
     * light scales the scene light (1 = as the view). False: draw the plain clock instead.
     */
    boolean draw(Canvas cv, CosClock cc, ClockFx.P p, float aMain, float aRed, float[] pos, float light) {
        if (dead || !cv.isHardwareAccelerated()) return false;
        try {
            RectF b = cc.bounds;
            if (b.isEmpty()) return false;
            if (fillMain == null) {
                fillMain = new RuntimeShader(ClockFx.FILL);
                fillRed = new RuntimeShader(ClockFx.FILL);
                smear = new RuntimeShader(ClockFx.SMEAR);
            }
            float dp = android.content.res.Resources.getSystem().getDisplayMetrics().density;
            box[0] = b.left; box[1] = b.top; box[2] = b.right; box[3] = b.bottom;
            rgba(cc.colTop(), c0); rgba(cc.colBot(), c1); set(fillMain, p.sheenPos, p.sheenAmt);
            rgba(cc.colRed(), c0); rgba(CosClock.shade(cc.colRed(), 0.80f), c1); set(fillRed, p.sheenPos, p.sheenAmt * 0.6f);

            float m = p.glowR * 2.5f + p.len + 8 * dp;
            r.set(b); r.inset(-m, -m);
            int l = (int) Math.floor(r.left), t = (int) Math.floor(r.top), rr = (int) Math.ceil(r.right), bt = (int) Math.ceil(r.bottom);
            raw.setPosition(l, t, rr, bt);
            RecordingCanvas rc = raw.beginRecording();
            try { rc.translate(-l, -t); cc.drawWith(rc, aMain, aRed, fillMain, fillRed); } finally { raw.endRecording(); }

            float m2 = p.len + 8 * dp;
            boolean scene = p.scene && light > 0.002f;
            if (scene) m2 = Math.max(m2, p.len + SceneLight.shadowOff(dp) * 1.8f + 6 * dp);
            r.set(b); r.inset(-m2, -m2);
            int cl = (int) Math.floor(r.left), ct = (int) Math.floor(r.top), cr = (int) Math.ceil(r.right), cb = (int) Math.ceil(r.bottom);
            content.setPosition(cl, ct, cr, cb);
            RecordingCanvas cc2 = content.beginRecording();
            try { cc2.translate(-cl, -ct); cc2.drawRenderNode(raw); } finally { content.endRecording(); }

            RenderEffect eff = null;
            if (p.len > 0.75f || !warm) {
                float sl = p.len > 0.75f ? p.len : 0f, sc = p.len > 0.75f ? p.ca : 0f;
                float st = b.top - ct, sh = b.height();
                if (smearEff == null || st != sTop || sh != sHgt || sl != sLen || sc != sCa) {
                    smear.setFloatUniform("top", st); smear.setFloatUniform("hgt", sh);
                    smear.setFloatUniform("len", sl); smear.setFloatUniform("ca", sc);
                    smearEff = RenderEffect.createRuntimeShaderEffect(smear, "content");
                    sTop = st; sHgt = sh; sLen = sl; sCa = sc;
                }
                eff = smearEff;
            }
            if (scene && pos != null) {
                boxn[0] = b.left - cl; boxn[1] = b.top - ct; boxn[2] = b.right - cl; boxn[3] = b.bottom - ct;
                RuntimeShader ls = SceneLight.effectWp(dp, cl, ct, pos, boxn, light);
                if (ls != null) {
                    RenderEffect le = RenderEffect.createRuntimeShaderEffect(ls, "content");
                    eff = eff == null ? le : RenderEffect.createChainEffect(le, eff);
                }
            }
            content.setRenderEffect(eff);

            if (p.glowA > 0.005f || !warm) {
                int gw = Math.max(1, (rr - l) / 4), gh = Math.max(1, (bt - t) / 4);
                glow.setPosition(0, 0, gw, gh);
                RecordingCanvas gc = glow.beginRecording();
                try { gc.scale(0.25f, 0.25f); gc.translate(-l, -t); gc.drawRenderNode(raw); } finally { glow.endRecording(); }
                float gr = Math.max(1f, p.glowR / 4f);
                if (Math.abs(gr - lastR) > 0.4f) {
                    glow.setRenderEffect(RenderEffect.createBlurEffect(gr, gr, Shader.TileMode.DECAL));
                    lastR = gr;
                }
                glow.setAlpha(p.glowA > 0.005f ? Math.min(1f, p.glowA) : 0.003f);
                cv.save(); cv.translate(l, t); cv.scale(4f, 4f); cv.drawRenderNode(glow); cv.restore();
            }
            warm = true;
            cv.drawRenderNode(content);
            return true;
        } catch (Throwable e) {
            dead = true;
            Hook.log("fx render off: " + e);
            return false;
        }
    }

    private static void rgba(int c, float[] o) {
        o[0] = ((c >> 16) & 255) / 255f; o[1] = ((c >> 8) & 255) / 255f; o[2] = (c & 255) / 255f; o[3] = 1f;
    }
    private void set(RuntimeShader sh, float sheenPos, float amt) {
        sh.setFloatUniform("c0", c0); sh.setFloatUniform("c1", c1); sh.setFloatUniform("box", box);
        sh.setFloatUniform("sheen", sheenPos); sh.setFloatUniform("amt", Math.max(0f, amt));
    }
}
