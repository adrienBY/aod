package com.adrien.aodwallpaper2;

/**
 * v91: the light the rain catches, made from a small copy of the wallpaper (pure Java: shared with desktop tests).
 * Blurred (rain sits in front of the scene, it catches its light, not its detail), colours lifted towards white so
 * rain over dark areas stays faintly visible, a little extra saturation so neon and sunsets tint the streaks, and the
 * alpha follows brightness: streaks glow where the scene is bright and fade where it's dark. Non-premultiplied ARGB.
 */
final class LightMap {
    static int[] process(int[] src, int w, int h) {
        float[] r = new float[w * h], g = new float[w * h], b = new float[w * h];
        for (int i = 0; i < src.length; i++) { int c = src[i]; r[i] = ((c >> 16) & 255) / 255f; g[i] = ((c >> 8) & 255) / 255f; b[i] = (c & 255) / 255f; }
        // light spills: rain picks up the colour of lights around it, not the pixel behind it
        int rad = Math.max(1, Math.round(Math.min(w, h) * 0.035f));
        float[] r2 = MatGen.blur(r, w, h, rad, rad), g2 = MatGen.blur(g, w, h, rad, rad), b2 = MatGen.blur(b, w, h, rad, rad);
        int rad1 = Math.max(1, rad / 4);
        r = MatGen.blur(r, w, h, rad1, rad1); g = MatGen.blur(g, w, h, rad1, rad1); b = MatGen.blur(b, w, h, rad1, rad1);
        int[] out = new int[w * h];
        for (int i = 0; i < out.length; i++) {
            float R = r[i] * 0.4f + r2[i] * 0.6f, G = g[i] * 0.4f + g2[i] * 0.6f, B = b[i] * 0.4f + b2[i] * 0.6f;
            float L = 0.2126f * R + 0.7152f * G + 0.0722f * B;
            float sat = 1.35f;
            R = L + (R - L) * sat; G = L + (G - L) * sat; B = L + (B - L) * sat;
            // the streak is the light, brightened (water scatters it towards white)
            float k = 1.55f, lift = 0.30f;
            R = lift + (1 - lift) * clamp(R * k); G = lift + (1 - lift) * clamp(G * k); B = lift + (1 - lift) * clamp(B * k);
            R = R * 0.93f + 0.07f * 0.85f; G = G * 0.93f + 0.07f * 0.92f; B = B * 0.93f + 0.07f * 1.0f;   // a touch of cool sky
            float a = 0.45f + 0.55f * (float) Math.pow(clamp(L * 1.6f), 0.7f);
            out[i] = ((int) (a * 255 + 0.5f) << 24) | ((int) (clamp(R) * 255 + 0.5f) << 16) | ((int) (clamp(G) * 255 + 0.5f) << 8) | (int) (clamp(B) * 255 + 0.5f);
        }
        return out;
    }
    static float clamp(float v) { return v < 0 ? 0 : v > 1 ? 1 : v; }

    /** Seamless soft mist (alpha only, white): two octaves of wrapped noise, shaped into drifting banks. */
    static int[] mist(int n, long seed) {
        java.util.Random rr = new java.util.Random(seed);
        float[] a = MatGen.noise(n, n, n / 3f, n / 5f, rr);
        float[] b = MatGen.noise(n, n, n / 9f, n / 12f, rr);
        int[] out = new int[n * n];
        for (int i = 0; i < out.length; i++) {
            float v = a[i] * 0.75f + b[i] * 0.35f;
            float m = clamp(0.5f + v * 0.32f);
            m = m * m * (3 - 2 * m);
            out[i] = ((int) (m * 255 + 0.5f) << 24) | 0xFFFFFF;
        }
        return out;
    }
}
