package com.adrien.aodwallpaper2;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;

import java.lang.reflect.Method;
import java.util.ArrayList;

/**
 * ColorOS 17 unlock (port of OplusLauncher KeyGuardDismissedUtils.addUnLockAnim, phone path).
 * - every workspace item scales 6 -> 1 (pivot: horizontal centre of the page, top of grid row 2),
 *   spring OSpringInterpolator(k=120, zeta=0.89, v0=12000/3000=4) stretched over 850 ms;
 * - items are split in 5 rings by cell distance to the point (cols/2, row 2): delays 0/33/50/58/66 ms;
 * - hotseat slides up from below: spring(k=170, zeta=0.89), 850 ms, delay 200 ms;
 * - drag layer (root) alpha 0 -> 1 linear, 200 ms, delay 66 ms;
 * - added (video-matched): one RenderEffect blur on the root, radius follows the scale excess.
 * One ValueAnimator drives everything, no allocation per frame.
 */
class CosUnlock {
    static boolean on() { return Lucent.g("aodwp_cos_unlock", 1) == 1; }

    // OPPO constants (KeyGuardDismissedUtils)
    private static final float SCALE_MAX = 6f;
    private static final int LAYER_MS = 850, HOT_MS = 850, HOT_DELAY = 200, ALPHA_MS = 200, ALPHA_DELAY = 66;
    private static final int[] RING_DELAY = {0, 33, 50, 58, 66};
    private static final int TOTAL_MS = HOT_DELAY + HOT_MS + 16;

    // spring terms: [w0, zeta, wd, B, norm]
    private static final double[] LAYER = spring(120.0, 0.89, 12000.0);
    private static final double[] HOT = spring(170.0, 0.89, 0.0);

    private static double[] spring(double k, double z, double vel) {
        double w0 = Math.sqrt(k), wd = w0 * Math.sqrt(1.0 - z * z);
        double b = (z * w0 - Math.abs(vel) / 3000.0) / wd;
        double[] s = {w0, z, wd, b, 1.0};
        s[4] = raw(s, 1.0);
        return s;
    }
    private static double raw(double[] s, double t) {
        return 1.0 - Math.exp(-s[1] * s[0] * t) * (Math.cos(s[2] * t) + s[3] * Math.sin(s[2] * t));
    }
    /** normalized spring value, 0 -> 1 over t in [0,1]. */
    private static float sp(double[] s, double t) {
        if (t <= 0.0) return 0f;
        if (t >= 1.0) return 1f;
        return (float) (raw(s, t) / s[4]);
    }

    private static final ArrayList<View> items = new ArrayList<>();
    private static final ArrayList<View> docks = new ArrayList<>();
    private static float[] dockDy = new float[0];
    private static int[] ring = new int[0];
    private static final int[] ringCount = new int[5];
    private static final float[] ringScale = new float[5];
    private static ValueAnimator anim;
    private static View rootV;
    private static boolean fx = true;
    private static RenderEffect[] effects = new RenderEffect[0];
    private static float effPx = -1f;
    private static int blurStepPx = 3, lastStep = -1;
    private static float sw, sh;

    // ---------------------------------------------------------------- discovery
    private static boolean isHotseat(View v) {
        View p = v;
        for (int i = 0; i < 4 && p != null; i++) {
            if (p.getClass().getSimpleName().contains("Hotseat")) return true;
            if (!(p.getParent() instanceof View)) break;
            p = (View) p.getParent();
        }
        return false;
    }
    private static View hotseatView(View v) {
        View p = v;
        for (int i = 0; i < 4 && p != null; i++) {
            if (p.getClass().getSimpleName().contains("Hotseat")) return p;
            if (!(p.getParent() instanceof View)) break;
            p = (View) p.getParent();
        }
        return null;
    }
    private static boolean onScreen(View v, int[] l) {
        v.getLocationOnScreen(l);
        return l[0] < sw && l[0] + v.getWidth() > 0 && l[1] < sh && l[1] + v.getHeight() > 0;
    }
    private static final java.util.HashMap<String, Method> CNT = new java.util.HashMap<>();
    private static int cnt(Object o, String m, int def) {
        try {
            String key = o.getClass().getName() + "#" + m;
            Method mm = CNT.get(key);
            if (mm == null) { mm = o.getClass().getMethod(m); CNT.put(key, mm); }
            return ((Number) mm.invoke(o)).intValue();
        } catch (Throwable t) { return def; }
    }
    private static float dist(float px, float py, float x0, float x1, float y0, float y1) {
        if (px >= x0 && px <= x1 && py >= y0 && py <= y1) return 0f;
        float dx = Math.min(Math.abs(px - x0), Math.abs(px - x1));
        float dy = Math.min(Math.abs(py - y0), Math.abs(py - y1));
        if (px >= x0 && px <= x1) return dy;
        if (py >= y0 && py <= y1) return dx;
        return dx + dy;
    }

    private static void collect(View v, int depth, int[] l) {
        if (!(v instanceof ViewGroup) || depth > 14) return;
        ViewGroup g = (ViewGroup) v;
        if (g.getClass().getSimpleName().equals("ShortcutAndWidgetContainer")) {
            if (g.getWidth() <= 0 || g.getVisibility() != View.VISIBLE || !onScreen(g, l)) return;
            if (isHotseat(g)) {
                View h = hotseatView(g);
                if (h != null && !docks.contains(h)) docks.add(h);
                return;
            }
            Object cl = g.getParent();
            int cols = cnt(cl, "getCountX", 4), rows = cnt(cl, "getCountY", 6);
            if (cols < 1) cols = 4;
            if (rows < 1) rows = 6;
            float cw = g.getWidth() / (float) cols, ch = g.getHeight() / (float) rows;
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                if (c.getVisibility() != View.VISIBLE || c.getWidth() <= 0) continue;
                float d = dist(cols / 2f, 2f, c.getLeft() / cw, c.getRight() / cw, c.getTop() / ch, c.getBottom() / ch);
                int r = d < 1f ? 0 : d < 2f ? 1 : d < 3f ? 2 : d < 4f ? 3 : 4;
                c.setPivotX(g.getWidth() / 2f - c.getLeft());
                c.setPivotY(2f * ch - c.getTop());
                items.add(c);
                if (ring.length < items.size()) ring = java.util.Arrays.copyOf(ring, items.size() + 16);
                ring[items.size() - 1] = r;
            }
            return;
        }
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c.getVisibility() == View.VISIBLE) collect(c, depth + 1, l);
        }
    }

    // ---------------------------------------------------------------- state
    private static void setFx(View v, int step) {
        if (!fx || v == null || step == lastStep) return;
        lastStep = step;
        try { v.setRenderEffect(step <= 0 || step >= effects.length ? null : effects[step]); }
        catch (Throwable t) { fx = false; }
    }

    private static void resetAll() {
        for (int i = 0; i < items.size(); i++) {
            View c = items.get(i);
            try {
                c.setScaleX(1f); c.setScaleY(1f);
                c.setPivotX(c.getWidth() / 2f); c.setPivotY(c.getHeight() / 2f);
            } catch (Throwable t) { }
        }
        for (int i = 0; i < docks.size(); i++) { try { docks.get(i).setTranslationY(0f); } catch (Throwable t) { } }
        View r = rootV;
        if (r != null) {
            try { r.setAlpha(1f); } catch (Throwable t) { }
            lastStep = -1; setFx(r, 0);
        }
        items.clear(); docks.clear();
    }

    static void cancel() {
        ValueAnimator a = anim; anim = null;
        if (a != null) { a.removeAllListeners(); a.cancel(); }
        resetAll();
    }

    private static boolean prepare(View root) {
        cancel();
        rootV = root;
        DisplayMetrics dm = root.getResources().getDisplayMetrics();
        sw = dm.widthPixels; sh = dm.heightPixels;
        collect(root, 0, new int[2]);
        if (items.isEmpty() && docks.isEmpty()) return false;
        java.util.Arrays.fill(ringCount, 0);
        for (int i = 0; i < items.size(); i++) ringCount[ring[i]]++;
        int[] l = new int[2];
        if (dockDy.length < docks.size()) dockDy = new float[docks.size()];
        for (int i = 0; i < docks.size(); i++) {
            View h = docks.get(i);
            h.getLocationOnScreen(l);
            h.setTranslationY(0f);
            h.getLocationOnScreen(l);
            dockDy[i] = Math.max(0f, sh - l[1]);        // OPPO: dock height + bottom margin, i.e. fully below the screen
        }
        float bpx = Lucent.g("aodwp_cos_unlock_blur", 12) * dm.density;
        if (bpx != effPx) {
            effPx = bpx;
            int n = bpx <= 0f ? 0 : (int) (bpx / blurStepPx) + 1;
            effects = new RenderEffect[n + 1];
            try {
                for (int i = 1; i <= n; i++) { float r = i * blurStepPx; effects[i] = RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP); }
            } catch (Throwable t) { fx = false; }
        }
        lastStep = -1;
        return true;
    }

    private static void frame(float ms) {
        float maxS = 1f;
        for (int g = 0; g < 5; g++) {
            if (ringCount[g] == 0) { ringScale[g] = 1f; continue; }
            float v = SCALE_MAX + (1f - SCALE_MAX) * sp(LAYER, (ms - RING_DELAY[g]) / (double) LAYER_MS);
            ringScale[g] = v;
            if (v > maxS) maxS = v;
        }
        for (int i = 0; i < items.size(); i++) {
            View c = items.get(i);
            float v = ringScale[ring[i]];
            c.setScaleX(v); c.setScaleY(v);
        }
        float hp = 1f - sp(HOT, (ms - HOT_DELAY) / (double) HOT_MS);
        for (int i = 0; i < docks.size(); i++) docks.get(i).setTranslationY(dockDy[i] * hp);
        View r = rootV;
        if (r != null) {
            float a = (ms - ALPHA_DELAY) / ALPHA_MS;
            r.setAlpha(a < 0f ? 0f : (a > 1f ? 1f : a));
            float s = (maxS - 1f) / (SCALE_MAX - 1f);
            int step = s <= 0f ? 0 : (int) (s * (effects.length - 1) + 0.5f);
            setFx(r, step);
        }
    }

    // ---------------------------------------------------------------- API
    static boolean in(final View root) {
        try {
            if (!prepare(root)) return false;
            frame(0f);                                    // start pose: scale 6, alpha 0, dock below
            HyperUnlock.pendingIn = true;
            final boolean[] started = {false};
            final Runnable go = new Runnable() { public void run() {
                if (started[0]) return; started[0] = true; HyperUnlock.pendingIn = false;
                try { start(); }
                catch (Throwable t) { Hook.log("cosunlock start: " + t); HyperUnlock.inActive = false; try { cancel(); } catch (Throwable e) { } }   // never leave the home hidden
            }};
            if (root.hasWindowFocus()) { go.run(); return true; }
            final android.view.ViewTreeObserver.OnWindowFocusChangeListener[] l = new android.view.ViewTreeObserver.OnWindowFocusChangeListener[1];
            l[0] = new android.view.ViewTreeObserver.OnWindowFocusChangeListener() {
                @Override public void onWindowFocusChanged(boolean has) {
                    if (!has) return;
                    try { root.getViewTreeObserver().removeOnWindowFocusChangeListener(l[0]); } catch (Throwable ignored) { }
                    go.run();                                   // go never throws
                }
            };
            root.getViewTreeObserver().addOnWindowFocusChangeListener(l[0]);
            root.postDelayed(new Runnable() { public void run() {   // safety: never leave the home hidden
                try { root.getViewTreeObserver().removeOnWindowFocusChangeListener(l[0]); } catch (Throwable ignored) { }
                go.run();
            }}, Lucent.g("aodwp_cos_unlock_wait", 120));   // v44: was the 1.5 s focus timeout (icons came in late)
            return true;
        } catch (Throwable t) {
            Hook.log("cosunlock in: " + t);
            try { cancel(); } catch (Throwable e) { }
            return false;
        }
    }

    private static void start() {
        if (items.isEmpty() && docks.isEmpty()) return;
        final ValueAnimator va = ValueAnimator.ofFloat(0f, (float) TOTAL_MS);
        va.setInterpolator(new LinearInterpolator());
        va.setDuration(TOTAL_MS);
        va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                try { frame(a.getAnimatedFraction() * TOTAL_MS); } catch (Throwable e) { Hook.log("cosunlock tick: " + e); }
            }
        });
        va.addListener(new AnimatorListenerAdapter() {
            boolean cancelled;
            @Override public void onAnimationCancel(Animator an) { cancelled = true; HyperUnlock.inActive = false; }
            @Override public void onAnimationEnd(Animator an) {
                HyperUnlock.inActive = false;
                if (cancelled) return;
                try { resetAll(); } catch (Throwable e) { }
                if (anim == va) anim = null;
            }
        });
        anim = va;
        HyperUnlock.inActive = true;
        va.start();
    }

    /** v79: lock = the unlock played backwards (items grow back toward the camera, blur, fade; dock slides down),
     *  the same timeline sped up to aodwp_cos_lock_ms (650). Ends hidden in the unlock's start pose; in() resets. */
    static boolean out(final View root) {
        try {
            if (!prepare(root)) return false;
            final int dur = Math.max(150, Lucent.g("aodwp_cos_lock_ms", 280));
            final ValueAnimator va = ValueAnimator.ofFloat(0f, 1f);
            va.setInterpolator(new LinearInterpolator());
            va.setDuration(dur);
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator a) {
                    try {
                        float p = a.getAnimatedFraction();
                        frame((1f - p) * TOTAL_MS);
                        View r = rootV;                          // v80: fast clean exit - own alpha curve, no blur
                        if (r != null) {
                            float pa = Math.min(1f, p / Math.max(0.2f, Lucent.g("aodwp_cos_lock_fade_pct", 70) / 100f));
                            float q = 1f - pa;
                            r.setAlpha(q * q);
                            if (Lucent.g("aodwp_cos_lock_blur", 0) == 0) setFx(r, 0);
                        }
                    } catch (Throwable e) { Hook.log("cosunlock out tick: " + e); }
                }
            });
            va.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator an) { if (anim == va) anim = null; }
            });
            anim = va;
            frame(TOTAL_MS);
            va.start();
            Hook.log("cosunlock out (reverse, " + dur + " ms)");
            return true;
        } catch (Throwable t) {
            Hook.log("cosunlock out: " + t);
            try { cancel(); } catch (Throwable e) { }
            return false;
        }
    }
}
