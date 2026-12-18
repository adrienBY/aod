package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

import java.io.InputStream;

/**
 * v86 wheel themes, GPU part. A theme = a photo set as the wallpaper + an aux map made offline on the PC
 * (R = scene nearness from Depth Anything V2, 1 = near; G = surfaces rain splashes on; B = spare).
 * Neon (aodwp_theme = 1): procedural rain in an AGSL shader, three depth slices per layer. A slice is hidden
 * wherever the photo is nearer than it, so far rain goes behind the shop fronts and near rain crosses everything.
 * The back weather layer draws the far slices (behind the clock) plus splash rings on the street and the awning,
 * the front layer draws the near slices. Lightning lights far things more than near ones.
 * The CPU weather sim keeps running for the clock / tile / notification splashes but stops drawing its own streaks.
 */
final class ThemeFx {
    static int g(String k, int d) { return Lucent.g(k, d); }
    static void log(String s) { try { Hook.log("theme: " + s); } catch (Throwable ignored) {} }

    static int theme() { return g("aodwp_theme", 0); }
    static volatile long okAt;
    static boolean gpuOk() { return gpuRain() && SystemClock.uptimeMillis() - okAt < 600; }
    /** GPU rain replaces the CPU streaks when the Neon theme is on and the weather is rain. */
    static boolean gpuRain() { return theme() == 1 && Weather.mode() == 2; }

    static final String[] AUX = {null, "theme_neon_aux.png", "theme_alpine_aux.png", "theme_ink_aux.png", "theme_phase_aux.png"};

    static volatile Bitmap aux; static volatile int auxFor = -1; static volatile boolean loading;
    static RuntimeShader rain; static boolean shaderErr;
    static final Paint P = new Paint();
    static final Matrix M = new Matrix();
    static BitmapShader auxSh; static Bitmap auxShFor; static int shW, shH;

    static Bitmap aux(final Context c, final int th) {
        if (auxFor == th && aux != null) return aux;
        if (loading || th <= 0 || th >= AUX.length) return null;
        loading = true;
        new Thread(new Runnable() { public void run() {
            try {
                Context m = c.createPackageContext("com.adrien.aodwallpaper2", Context.CONTEXT_IGNORE_SECURITY);
                InputStream in = m.getAssets().open(AUX[th]);
                Bitmap b = BitmapFactory.decodeStream(in); in.close();
                aux = b; auxFor = th;
                log("aux " + AUX[th] + " " + (b == null ? "null" : b.getWidth() + "x" + b.getHeight()));
            } catch (Throwable t) { log("aux load: " + t); auxFor = th; }
            loading = false;
        }}, "theme-aux").start();
        return null;
    }

    // ---------------------------------------------------------------- lightning, shared by both layers
    static long nextFlash, flashAt;
    static final java.util.Random R = new java.util.Random();
    static float flash(long now) {
        if (nextFlash == 0) nextFlash = now + 5000 + R.nextInt(6000);
        if (now > nextFlash) { flashAt = now; nextFlash = now + 9000 + R.nextInt(12000); }
        float a = (now - flashAt) / 1000f;
        if (flashAt == 0 || a > 1.3f) return 0f;
        float f = (float) (Math.exp(-a * 16) * 0.9 + (a > 0.13f ? Math.exp(-(a - 0.13f) * 11) * 0.6 : 0) + (a > 0.45f ? Math.exp(-(a - 0.45f) * 7) * 0.3 : 0));
        return Math.min(1f, f);
    }

    static final String RAIN =
        "uniform shader aux;\n" +
        "uniform float2 res; uniform float t; uniform float dp; uniform float amt;\n" +
        "uniform float z0; uniform float z1; uniform float flash; uniform float wind; uniform float splash;\n" +
        "float h11(float p) { p = fract(p * 0.1031); p *= p + 33.33; p *= p + p; return fract(p); }\n" +
        "half4 main(float2 p) {\n" +
        "  half4 ax = aux.eval(p);\n" +
        "  float sd = ax.r;\n" +
        "  float a = 0.0;\n" +
        "  for (int i = 0; i < 3; i++) {\n" +
        "    float z = mix(z0, z1, (float(i) + 0.5) / 3.0);\n" +
        "    float vis = 1.0 - smoothstep(z, z + 0.06, sd);\n" +
        "    float s = mix(0.5, 1.7, z);\n" +
        "    float cw = 11.0 * dp * s;\n" +
        "    float L = 28.0 * dp * s;\n" +
        "    float sp = (950.0 + 1100.0 * z) * dp;\n" +
        "    float x = p.x + p.y * wind;\n" +
        "    float ci = floor(x / cw);\n" +
        "    float y = p.y - t * sp + h11(ci * 1.7 + float(i) * 31.0) * 977.0;\n" +
        "    float per = L * (4.0 + 7.0 * (1.0 - amt));\n" +
        "    float cj = floor(y / per);\n" +
        "    float on = step(h11(ci * 13.1 + cj * 7.7 + float(i) * 3.0), 0.10 + amt * 0.40);\n" +
        "    float fy = fract(y / per) * per;\n" +
        "    float px = (fract(x / cw) - (0.25 + 0.5 * h11(ci + cj * 1.3))) * cw;\n" +
        "    float line = 1.0 - smoothstep(0.0, mix(0.45, 1.2, z) * dp, abs(px));\n" +
        "    float seg = smoothstep(0.0, L * 0.25, fy) * (1.0 - smoothstep(L * 0.55, L, fy));\n" +
        "    a += vis * on * line * seg * mix(0.12, 0.34, z);\n" +
        "  }\n" +
        "  if (splash > 0.5) {\n" +
        "    float gs = 16.0 * dp;\n" +
        "    float2 c = floor(p / gs);\n" +
        "    float rr = h11(c.x * 3.1 + c.y * 17.3);\n" +
        "    float ph = fract(t * (0.8 + rr * 1.2) + rr * 7.0);\n" +
        "    float2 cp = (c + 0.5 + (float2(h11(c.x + c.y * 5.0), h11(c.y + c.x * 3.0)) - 0.5) * 0.7) * gs;\n" +
        "    float gm = aux.eval(cp).g;\n" +
        "    float2 d = p - cp; d.y *= 2.8;\n" +
        "    float rad = (1.0 + ph * 5.5) * dp;\n" +
        "    float ring = 1.0 - smoothstep(0.0, 0.8 * dp, abs(length(d) - rad));\n" +
        "    a += ring * (1.0 - ph) * (1.0 - ph) * gm * step(rr, 0.08 + amt * 0.30) * 0.5;\n" +
        "  }\n" +
        "  a = min(a, 0.85);\n" +
        "  float fl = flash * (0.05 + 0.22 * (1.0 - sd)) * splash;\n" +
        "  half3 col = half3(0.80, 0.86, 0.97) * (1.0 + flash * 1.5);\n" +
        "  return half4(col * a + fl, a + fl);\n" +
        "}\n";

    /** Draw this layer's part of the theme. front = above the clock and the UI. */
    static boolean draw(Canvas c, View v, boolean front) {
        int th = theme();
        if (th != 1 || shaderErr) return false;
        Bitmap a = aux(v.getContext(), th);
        if (a == null) return false;
        int w = v.getWidth(), h = v.getHeight();
        if (w <= 0 || h <= 0) return false;
        try {
            if (rain == null) { rain = new RuntimeShader(RAIN); log("rain shader ok"); }
            if (auxSh == null || auxShFor != a || shW != w || shH != h) {
                auxSh = new BitmapShader(a, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                M.setScale(w / (float) a.getWidth(), h / (float) a.getHeight());
                auxSh.setLocalMatrix(M); auxShFor = a; shW = w; shH = h;
            }
            float dp = v.getResources().getDisplayMetrics().density;
            long now = SystemClock.uptimeMillis();
            float amt = Math.max(0.05f, Math.min(1f, g("aodwp_wx_amt", 60) / 100f));
            rain.setInputShader("aux", auxSh);
            rain.setFloatUniform("res", w, h);
            rain.setFloatUniform("t", (now % 600000L) / 1000f);
            rain.setFloatUniform("dp", dp);
            rain.setFloatUniform("amt", amt);
            rain.setFloatUniform("z0", front ? 0.55f : 0.0f);
            rain.setFloatUniform("z1", front ? 1.0f : 0.55f);
            rain.setFloatUniform("flash", flash(now));
            rain.setFloatUniform("wind", g("aodwp_wx_wind", 6) * 0.004f);
            rain.setFloatUniform("splash", front ? 0f : 1f);
            P.setShader(rain);
            c.drawRect(0, 0, w, h, P);
            okAt = now;
            return true;
        } catch (Throwable t) {
            shaderErr = true; log("rain shader: " + t);
            return false;
        }
    }
}
