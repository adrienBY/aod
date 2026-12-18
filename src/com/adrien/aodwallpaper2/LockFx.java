package com.adrien.aodwallpaper2;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.WallpaperInfo;
import android.app.WallpaperManager;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;

/**
 * v73 OxygenOS / ColorOS-style lock transition (launcher side), played when the screen goes to sleep from the home screen:
 * the reverse of the ColorOS unlock (CosUnlock) - the home screen zooms gently toward the viewer (pivot: page centre,
 * top of grid row 2, like the unlock), picks up a depth blur and fades away. On non-super wallpapers the wallpaper fades
 * to black behind it so the black AOD follows seamlessly; SystemUI's AOD clock then settles in (CosClock).
 * Keys: aodwp_lockfx (1 on), _ms (320), _scale (% end scale, 118), _blur (dp, 18), _black (0 default: the wallpaper is only
 * dimmed, by SystemUI's AOD scrim - aodwp_aod_dim; 1/2 = old fade to black on non-super / all wallpapers).
 * Everything is undone by reset(), which Home calls before any "in"/restore path.
 */
final class LockFx {
    static int g(String k, int d) { return Lucent.g(k, d); }
    static boolean on() { return g("aodwp_lockfx", 1) == 1; }

    static ValueAnimator anim;
    static View content;              // the decor's content child (scaled / blurred / faded)
    static View decor;
    static Drawable decorBg; static boolean bgSaved, active;
    static ColorDrawable black;
    static int lastBlur = -1;
    /** v77: the OUT broadcast came from the power sequence (seq) / SystemUI could not run the scene (force). */
    static boolean seq, force;
    static boolean ownerOn() { return g("aodwp_lock_owner", 1) == 1; }

    /** Super ("MIUI") wallpapers do their own AOD dim / zoom: no black fade for them. */
    static boolean superWallpaper(View v) {
        try {
            WallpaperInfo wi = WallpaperManager.getInstance(v.getContext()).getWallpaperInfo();
            return wi != null && wi.getPackageName() != null && (wi.getPackageName().startsWith("com.miui.miwallpaper") || "com.adrien.aodwallpaper2.LiveWall".equals(wi.getServiceName()));
        } catch (Throwable t) { return false; }
    }

    /** Returns false if it could not run (caller falls back to the old out animation). */
    static boolean out(final View root) {
        try {
            if (!on() || !(root instanceof ViewGroup) || ((ViewGroup) root).getChildCount() == 0) return false;
            if (seq && !force && ownerOn() && Lucent.g("aodwp_lock_reverse", 1) == 1) return false;   // v79: Home.out -> reverse unlock
            if (seq && !force && ownerOn()) {
                // v77: SystemUI owns the whole scene (the closing home leash fades there): the launcher view stays untouched
                Hook.log("lockfx out: SystemUI owns the scene, launcher view untouched (t=" + android.os.SystemClock.uptimeMillis() + ")");
                return true;
            }
            cancel();
            final ViewGroup d = (ViewGroup) root;
            final View c = d.getChildAt(0);
            decor = d; content = c; active = true;
            final int W = c.getWidth(), H = c.getHeight();
            if (W <= 0 || H <= 0) return false;
            final float dens = c.getResources().getDisplayMetrics().density;
            // pivot as in the ColorOS unlock: horizontal centre of the page, upper part of the grid
            c.setPivotX(W / 2f); c.setPivotY(H * 0.30f);
            // v76: style 1 (default) = the real OxygenOS 16 "screen off from unlocked" scene (PanoramicScreenOffAnimFromUnlock +
            // the keyguard-appear remote runner): the home just fades out, 700 ms on a critically damped spring (stiffness 320),
            // no zoom and no blur; SystemUI dims the wallpaper to 50 % and brings the clock in. Style 0 = v73 zoom + blur.
            final boolean oos = g("aodwp_lockfx_style", 1) == 1;
            final float endS = oos ? 1f : Math.max(0.5f, Math.min(3f, g("aodwp_lockfx_scale", 118) / 100f));
            final float maxBlur = oos ? 0f : Math.max(0f, g("aodwp_lockfx_blur", 18) * dens);
            int bm = g("aodwp_lockfx_black", 0);   // v74: off - SystemUI dims the wallpaper (AOD scrim) instead
            final boolean toBlack = bm == 2 || (bm == 1 && !superWallpaper(root));
            if (toBlack) {
                if (!bgSaved) { decorBg = d.getBackground(); bgSaved = true; }
                if (black == null) black = new ColorDrawable(0xff000000);
                black.setAlpha(0);
                d.setBackground(black);
            }
            lastBlur = -1;
            final ValueAnimator va = ValueAnimator.ofFloat(0f, 1f);
            va.setDuration(Math.max(80, g("aodwp_lockfx_ms", oos ? 700 : 320)));
            va.setInterpolator(oos ? (android.animation.TimeInterpolator) OSpring.ALPHA : new PathInterpolator(0.3f, 0f, 0.2f, 1f));
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator x) {
                    try {
                        float e = (Float) x.getAnimatedValue();
                        if (!oos) { float s = 1f + (endS - 1f) * e; c.setScaleX(s); c.setScaleY(s); }
                        // style 0: fade completes before the zoom settles; style 1: the spring itself is the fade
                        float fa = oos ? Math.max(0f, Math.min(1f, e)) : Math.max(0f, Math.min(1f, e / 0.7f));
                        c.setAlpha(1f - fa);
                        int b = Math.round(maxBlur * e);
                        if (maxBlur > 0f && b != lastBlur && android.os.Build.VERSION.SDK_INT >= 31) {
                            lastBlur = b;
                            c.setRenderEffect(b < 1 ? null : RenderEffect.createBlurEffect(b, b, Shader.TileMode.DECAL));
                        }
                        if (toBlack && black != null) black.setAlpha(Math.round(255 * Math.min(1f, e * 1.15f)));
                    } catch (Throwable t) { }
                }
            });
            va.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator a) { if (anim == va) anim = null; }
            });
            anim = va;
            va.start();
            Hook.log("lockfx out oos=" + oos + " black=" + toBlack);
            return true;
        } catch (Throwable t) {
            Hook.log("lockfx out: " + t);
            reset();
            return false;
        }
    }

    static void cancel() {
        ValueAnimator a = anim; anim = null;
        if (a != null) try { a.cancel(); } catch (Throwable t) { }
    }

    /** Undo everything (called before any home "in" / restore path). Safe to call any time. */
    static void reset() {
        cancel();
        try {
            View c = content;
            if (c != null) {
                c.setScaleX(1f); c.setScaleY(1f); c.setAlpha(1f);
                if (android.os.Build.VERSION.SDK_INT >= 31) c.setRenderEffect(null);
            }
            View d = decor;
            if (d != null && bgSaved) { d.setBackground(decorBg); }
        } catch (Throwable t) { Hook.log("lockfx reset: " + t); }
        bgSaved = false; decorBg = null; active = false; lastBlur = -1;
    }
}
