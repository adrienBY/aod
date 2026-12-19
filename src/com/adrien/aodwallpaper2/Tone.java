package com.adrien.aodwallpaper2;

import android.app.WallpaperColors;
import android.app.WallpaperManager;
import android.content.Context;
import android.graphics.Color;
import android.os.SystemClock;

/**
 * v82: colours the user picks in the app, or tones taken from the current wallpaper.
 *  aodwp_cos_clock_accent (ARGB, default red) + aodwp_cos_clock_accent_wp (1 = match wallpaper): first clock digit
 *  aodwp_hicons_tint (ARGB, -1 = stock)      + aodwp_hicons_tint_wp (1 = match wallpaper): icon pack glyphs
 * Wallpaper colours come from WallpaperManager.getWallpaperColors (cached 3 s, so cheap on draw paths).
 */
final class Tone {
    static volatile float[] hsvLock, hsvHome;    // most vivid wallpaper colour, null = greyscale wallpaper
    static volatile long lockAt, homeAt;
    static volatile boolean lockOk, homeOk;

    static int accent(Context c) {
        int pick = c == null ? Lucent.g("aodwp_cos_clock_accent", CosClock.RED) : HomeClock.g(c, "aodwp_cos_clock_accent", CosClock.RED);
        int wp = c == null ? Lucent.g("aodwp_cos_clock_accent_wp", 0) : HomeClock.g(c, "aodwp_cos_clock_accent_wp", 0);
        if (wp != 1) return pick;
        float[] h = wall(c, true);
        if (!lockOk) return pick;
        if (h == null) return 0xFFDCDCE0;                                   // grey wallpaper: soft light grey
        return Color.HSVToColor(new float[]{h[0], Math.max(0.45f, Math.min(0.85f, h[1] * 1.3f)), 0.96f});
    }

    /**
     * v89: colour of the other three digits and the dot: aodwp_cos_clock_main (ARGB, -1 = stock white gradient) +
     * aodwp_cos_clock_main_wp (1 = match wallpaper). Returns {top, bottom} of the digits' vertical gradient.
     */
    static int[] digCache; static long digAt;
    static int[] digits(Context c) {
        if (c == null) {                                  // draw path (SystemUI clock): cached, no allocation per frame
            long now = SystemClock.uptimeMillis();
            int[] k = digCache;
            if (k != null && now - digAt < 500) return k;
            digAt = now;
            return digCache = digits0(null);
        }
        return digits0(c);
    }
    static int[] digits0(Context c) {
        int top = c == null ? Lucent.g("aodwp_cos_clock_color", 0xFFF4F4F6) : HomeClock.g(c, "aodwp_cos_clock_color", 0xFFF4F4F6);
        int bot = c == null ? Lucent.g("aodwp_cos_clock_color2", 0xFFB4B8C1) : HomeClock.g(c, "aodwp_cos_clock_color2", 0xFFB4B8C1);
        int pick = c == null ? Lucent.g("aodwp_cos_clock_main", -1) : HomeClock.g(c, "aodwp_cos_clock_main", -1);
        int wp = c == null ? Lucent.g("aodwp_cos_clock_main_wp", 0) : HomeClock.g(c, "aodwp_cos_clock_main_wp", 0);
        if (wp == 1) {
            float[] h = wall(c, true);
            if (lockOk && h != null) pick = Color.HSVToColor(new float[]{h[0], Math.max(0.10f, Math.min(0.35f, h[1] * 0.8f)), 0.97f});
        }
        return pick == -1 ? new int[]{top, bot} : pair(pick);
    }
    /** A picked colour as the digits' gradient: the colour at the top, ~25 % darker at the bottom (like the stock white). */
    static int[] pair(int c) {
        int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
        int bot = 0xFF000000 | (Math.round(r * 0.76f) << 16) | (Math.round(g * 0.76f) << 8) | Math.round(b * 0.76f);
        return new int[]{c | 0xFF000000, bot};
    }

    /** Icon glyph tint: -1 = stock. cos = ColorOS light tiles (needs a dark tone), else white glyphs (light tone). */
    static int icon(boolean cos) {
        int pick = Lucent.g("aodwp_hicons_tint", -1);
        if (Lucent.g("aodwp_hicons_tint_wp", 0) != 1) return pick;
        float[] h = wall(null, false);
        if (!homeOk || h == null) return -1;
        return cos ? Color.HSVToColor(new float[]{h[0], Math.max(0.35f, Math.min(0.7f, h[1] * 1.2f)), 0.36f})
                   : Color.HSVToColor(new float[]{h[0], Math.min(0.35f, h[1]), 1f});
    }

    /** Icon tile colour: -1 = stock frosted white; match wallpaper gives a pale tint of its tone. */
    static int tile() {
        int pick = Lucent.g("aodwp_cos_tile_color", -1);
        if (Lucent.g("aodwp_cos_tile_color_wp", 0) != 1) return pick;
        float[] h = wall(null, false);
        if (!homeOk || h == null) return -1;
        return Color.HSVToColor(new float[]{h[0], Math.min(0.28f, Math.max(0.12f, h[1] * 0.6f)), 0.93f});
    }

    static float[] wall(Context c, boolean lock) {
        long now = SystemClock.uptimeMillis();
        if (now - (lock ? lockAt : homeAt) < 3000) return lock ? hsvLock : hsvHome;
        float[] r = null; boolean ok = false;
        try {
            Context x = c != null ? c : Lucent.ctx();
            WallpaperManager wm = WallpaperManager.getInstance(x);
            WallpaperColors wc = lock ? wm.getWallpaperColors(WallpaperManager.FLAG_LOCK) : null;
            if (wc == null) wc = wm.getWallpaperColors(WallpaperManager.FLAG_SYSTEM);
            if (wc != null) {
                ok = true;
                Color[] cs = {wc.getPrimaryColor(), wc.getSecondaryColor(), wc.getTertiaryColor()};
                float best = 0.10f;                                         // below this chroma: treat as grey
                for (int i = 0; i < cs.length; i++) {
                    if (cs[i] == null) continue;
                    float[] hsv = new float[3];
                    Color.colorToHSV(cs[i].toArgb(), hsv);
                    float chroma = hsv[1] * hsv[2] * (i == 0 ? 1.15f : 1f);  // favour the dominant colour a little
                    if (chroma > best) { best = chroma; r = hsv; }
                }
            }
        } catch (Throwable t) { Hook.log("tone: " + t); }
        if (lock) { hsvLock = r; lockOk = ok; lockAt = now; } else { hsvHome = r; homeOk = ok; homeAt = now; }
        return r;
    }
}
