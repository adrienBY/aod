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

import java.util.ArrayList;

/**
 * Port of HyperOS 3.1 MiuiHome UserPresentAnimationCompatPhone / UserPresentAnimationCompatBase / CameraLite.
 * Every home item (icons, widgets, dock) is a point in a pseudo-3D scene seen by a 120deg-FOV camera.
 * On unlock each item springs from z' (close to the camera: huge, blurred, transparent) to z = 0.
 * See /home/claude/study/hunlock_impl.md.
 */
class HyperUnlock {
    static boolean on() { return Lucent.g("aodwp_hunlock", 1) == 1; }

    private static ValueAnimator anim;
    private static final ArrayList<View> items = new ArrayList<>();
    private static final ArrayList<float[]> geo = new ArrayList<>(); // dx, dy, z0, zStart
    private static int[] lastBlur = new int[0];
    private static float camDis;
    private static float blurPx;
    private static boolean fx = true;
    private static final int[] LOC = new int[2];
    private static final PosScratch S = new PosScratch();

    private static class PosScratch { float tx, ty, sc; }

    // ---------------------------------------------------------------- camera (CameraLite)
    private static float sw, sh, fovX = 120f;

    private static float fovY() {
        return (float) (Math.toDegrees(Math.atan(Math.tan(Math.toRadians(fovX / 2f)) / (sw / sh))) * 2.0);
    }
    private static float distByWidth(float w) { return (float) ((w / 2f) / Math.tan(Math.toRadians(fovX) / 2.0)); }
    private static float distByHeight(float h) { return (float) ((h / 2f) / Math.tan(Math.toRadians(fovY()) / 2.0)); }

    /** projects (dx,dy,z): out tx,ty (translation) and scale. Returns false if behind camera. */
    private static boolean project(float dx, float dy, float z) {
        float d = z + camDis;
        if (d <= 0f) return false;
        float k = camDis / d;
        S.sc = k;
        S.tx = dx * k - dx;
        S.ty = dy * k - dy;
        return true;
    }

    // ---------------------------------------------------------------- item discovery
    private static void collect(View v, ArrayList<View> out, int depth) {
        if (!(v instanceof ViewGroup) || depth > 14) return;
        ViewGroup g = (ViewGroup) v;
        String n = g.getClass().getSimpleName();
        if (n.equals("ShortcutAndWidgetContainer")) {
            if (g.getWidth() <= 0 || g.getVisibility() != View.VISIBLE) return;
            if (!onScreen(g)) return;
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                if (c.getVisibility() == View.VISIBLE && c.getWidth() > 0) out.add(c);
            }
            return;
        }
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c.getVisibility() != View.VISIBLE) continue;
            collect(c, out, depth + 1);
        }
    }

    private static boolean onScreen(View v) {
        int[] l = LOC;
        v.getLocationOnScreen(l);
        return l[0] < sw && l[0] + v.getWidth() > 0 && l[1] < sh && l[1] + v.getHeight() > 0;
    }

    private static void resetView(View v) {
        v.setTranslationX(0f); v.setTranslationY(0f);
        v.setScaleX(1f); v.setScaleY(1f);
        v.setAlpha(1f);
        setBlur(v, 0);
    }

    // blur effects are immutable and shared: one per 6 px step instead of one per item per step
    private static final RenderEffect[] BLUR = new RenderEffect[64];
    private static void setBlur(View v, int r) {
        if (!fx) return;
        try {
            if (r <= 0) { v.setRenderEffect(null); return; }
            int k = r / 6;
            RenderEffect e = k > 0 && k < BLUR.length ? BLUR[k] : null;
            if (e == null) {
                e = RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP);
                if (k > 0 && k < BLUR.length) BLUR[k] = e;
            }
            v.setRenderEffect(e);
        } catch (Throwable t) { fx = false; }
    }

    private static void resetAll() {
        try { CosUnlock.cancel(); } catch (Throwable t) { }
        for (View v : items) { try { resetView(v); } catch (Throwable t) { } }
    }

    /** v37: show every item at rest now (SystemUI's drop does the unlock animation). */
    static void instant() { cancel(); resetAll(); pendingIn = false; }

    private static void cancel() {
        inActive = false;
        try { CosUnlock.cancel(); } catch (Throwable t) { }
        ValueAnimator a = anim; anim = null;
        if (a != null) { a.removeAllListeners(); a.cancel(); }
    }

    /** Builds items + geometry. Returns false when nothing animatable. */
    private static boolean prepare(View root) {
        cancel();
        resetAll();
        items.clear(); geo.clear();
        DisplayMetrics dm = root.getResources().getDisplayMetrics();
        sw = dm.widthPixels; sh = dm.heightPixels;
        fovX = Lucent.g("aodwp_hu_fov", 120);
        camDis = distByWidth(sw);
        blurPx = Lucent.g("aodwp_hu_blur_dp", 10) * dm.density;
        aFrom = Lucent.g("aodwp_hu_from", 72) / 100f; aTo = Math.max(aFrom + 0.05f, Lucent.g("aodwp_hu_to", 97) / 100f);
        ArrayList<View> found = new ArrayList<>();
        collect(root, found, 0);
        // reset transforms of everything first so measured positions are the resting ones
        for (View v : found) { try { resetView(v); } catch (Throwable t) { } }
        if (found.isEmpty()) return false;

        float px = sw / 2f, py = sh / 3f;
        float cellsX = 4, cellsY = 7;
        float n = (float) (int) Math.sqrt(cellsX * cellsX + cellsY * cellsY);
        float zmul = Lucent.g("aodwp_hu_zmul", 100) / 100f;
        float eff = (float) (Math.exp(1) - 1.0);
        float minDis = Float.MAX_VALUE;
        int[] loc = new int[2];
        for (View v : found) {
            v.getLocationOnScreen(loc);
            float cx = loc[0] + v.getWidth() / 2f, cy = loc[1] + v.getHeight() / 2f;
            if (cx < -sw || cx > 2 * sw || cy < -sh || cy > 2 * sh) continue;
            float dx = cx - px, dy = cy - py;
            float mult = v.getClass().getSimpleName().equals("SearchBar") ? 3f : 4f;
            double dist = Math.sqrt((double) dx * dx + (double) dy * dy);
            float z0 = (float) (-(mult * zmul * eff * (dist + 0.5)) / n) * 2f;
            float need = Math.max((-z0 - camDis) + distByWidth(Math.abs(dx) * 2f),
                                  (-z0 - camDis) + distByHeight(Math.abs(dy) * 2f));
            minDis = Math.min(minDis, need);
            items.add(v);
            geo.add(new float[]{dx, dy, z0, 0f});
        }
        if (items.isEmpty()) return false;
        for (float[] g : geo) g[3] = g[2] + minDis;
        lastBlur = new int[items.size()];
        java.util.Arrays.fill(lastBlur, -1);
        for (View v : items) { v.setPivotX(v.getWidth() / 2f); v.setPivotY(v.getHeight() / 2f); }
        return true;
    }

    /** z = fraction p of the way from zStart (p=0) to 0 (p=1) -> apply. */
    static volatile boolean pendingIn, inActive;
    static float aFrom = 0.72f, aTo = 0.97f;
    static long lastInAt;
    private static void apply(float p) {
        float cam = camDis;
        for (int i = 0; i < items.size(); i++) {
            View v = items.get(i);
            float[] g = geo.get(i);
            float z = g[3] * (1f - p);
            if (!project(g[0], g[1], z)) {
                v.setScaleX(0f); v.setScaleY(0f); v.setAlpha(0f);
                continue;
            }
            v.setTranslationX(S.tx); v.setTranslationY(S.ty);
            v.setScaleX(S.sc); v.setScaleY(S.sc);
            // Items stay invisible for most of the flight and only fade in over the last part of the spring,
            // so nothing hangs large in the middle of the screen.
            float a = (p - aFrom) / (aTo - aFrom);
            a = a < 0f ? 0f : (a > 1f ? 1f : a);
            a = a * a * (3f - 2f * a);
            v.setAlpha(a);
            if (a <= 0f) continue;                       // invisible: skip the blur work entirely
            int r = ((int) ((1f - a) * blurPx) / 6) * 6;
            if (r != lastBlur[i]) { lastBlur[i] = r; setBlur(v, r); }
        }
    }

    // ---------------------------------------------------------------- spring (mass 1, x: 0 -> 1, v0 = 0)
    private static float spring(float t, float zeta, float w) {
        if (zeta < 1f) {
            float wd = (float) (w * Math.sqrt(1 - zeta * zeta));
            float e = (float) Math.exp(-zeta * w * t);
            return 1f - e * (float) (Math.cos(wd * t) + (zeta * w / wd) * Math.sin(wd * t));
        } else if (zeta == 1f) {
            float e = (float) Math.exp(-w * t);
            return 1f - e * (1f + w * t);
        } else {
            float s = (float) Math.sqrt(zeta * zeta - 1);
            float r1 = w * (-zeta + s), r2 = w * (-zeta - s);
            float c2 = (r1) / (r1 - r2), c1 = 1f - c2;
            return 1f - (c1 * (float) Math.exp(r1 * t) + c2 * (float) Math.exp(r2 * t));
        }
    }

    static void run(final float zeta, final float w, final int totalMs, final int delay, final boolean forward) {
        final ValueAnimator va = ValueAnimator.ofFloat(0f, 1f);
        va.setInterpolator(new LinearInterpolator());
        va.setDuration(totalMs);
        va.setStartDelay(delay);
        va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override public void onAnimationUpdate(ValueAnimator a) {
                try {
                    float t = a.getAnimatedFraction() * totalMs / 1000f;
                    float x = forward ? spring(t, zeta, w) : easeOut(a.getAnimatedFraction());
                    apply(forward ? x : 1f - x);
                } catch (Throwable e) { Hook.log("hunlock tick: " + e); }
            }
        });
        va.addListener(new AnimatorListenerAdapter() {
            boolean cancelled;
            @Override public void onAnimationCancel(Animator an) { cancelled = true; }
            @Override public void onAnimationEnd(Animator an) {
                if (cancelled) return;
                try {
                    if (forward) { resetAll(); items.clear(); geo.clear(); }
                    else apply(0f); // lock: stay hidden at the start pose until in()
                } catch (Throwable e) { }
                if (anim == va) anim = null;
            }
        });
        if (forward) {
            inActive = true;
            va.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator an) { inActive = false; }
                @Override public void onAnimationCancel(Animator an) { inActive = false; }
            });
        }
        anim = va;
        va.start();
    }

    private static float easeOut(float f) { float u = 1f - f; return 1f - u * u * u; }

    // ---------------------------------------------------------------- API
    /** Unlock: home items spring from the camera to their place. */
    static boolean in(View root) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastInAt < 1200 && (inActive || pendingIn)) return true;   // duplicate unlock signal: keep the running one
        lastInAt = now;
        try {
            root.animate().cancel();
            root.setScaleX(1f); root.setScaleY(1f); root.setAlpha(1f);
            try { root.setRenderEffect(null); } catch (Throwable t) { }
            if (CosUnlock.on()) { instant(); return CosUnlock.in(root); }   // v42: undo out()'s item fade first (left home empty)
            if (!prepare(root)) return false;
            float damp = Lucent.g("aodwp_hu_damp", 85) / 100f;
            float resp = Lucent.g("aodwp_hu_resp", 60) / 100f;
            float w = (float) (2 * Math.PI / resp);
            // settle time: |1-x| < 0.002 (cap 2s)
            int ms = 2000;
            for (int i = 20; i <= 2000; i += 10) {
                if (Math.abs(1f - spring(i / 1000f, damp, w)) < 0.002f && i > resp * 1000f / 2) { ms = i; break; }
            }
            apply(0f);
            // HyperOS (UnlockAnimationStateMachine): items wait in the start pose and showPresent() runs
            // when the launcher window gains focus after the keyguard is gone. No extra delay.
            final float fd = damp, fw = w; final int fms = ms; final int extra = Lucent.g("aodwp_hu_delay", 0);
            final View fr = root;
            final boolean[] started = {false};
            pendingIn = true;
            final Runnable go = new Runnable() { public void run() {
                if (started[0]) return; started[0] = true; pendingIn = false;
                try { HyperUnlock.run(fd, fw, fms, extra, true); }
                catch (Throwable t) { Hook.log("hunlock go: " + t); try { cancel(); resetAll(); } catch (Throwable e) { } }   // never leave items hidden
            }};
            if (root.hasWindowFocus()) go.run();
            else {
                final android.view.ViewTreeObserver.OnWindowFocusChangeListener[] l = new android.view.ViewTreeObserver.OnWindowFocusChangeListener[1];
                l[0] = new android.view.ViewTreeObserver.OnWindowFocusChangeListener() {
                    @Override public void onWindowFocusChanged(boolean has) {
                        if (!has) return;
                        try { fr.getViewTreeObserver().removeOnWindowFocusChangeListener(l[0]); } catch (Throwable ignored) {}
                        try { go.run(); } catch (Throwable t) { Hook.log("hunlock focus: " + t); }
                    }
                };
                root.getViewTreeObserver().addOnWindowFocusChangeListener(l[0]);
                root.postDelayed(new Runnable() { public void run() {     // safety: never leave items hidden
                    try { fr.getViewTreeObserver().removeOnWindowFocusChangeListener(l[0]); } catch (Throwable ignored) {}
                    try { go.run(); } catch (Throwable t) { Hook.log("hunlock timeout: " + t); }
                }}, Lucent.g("aodwp_hu_focus_timeout", 1500));
            }
            return true;
        } catch (Throwable t) {
            Hook.log("hunlock in: " + t);
            try { cancel(); resetAll(); } catch (Throwable e) { }
            return false;
        }
    }

    /** Lock: the reverse flight (items back toward the camera, fading + blurring). */
    static boolean out(View root) {
        if (CosUnlock.on() && Lucent.g("aodwp_lock_reverse", 1) == 1) {     // v79: the real reverse of the unlock
            try { root.animate().cancel(); root.setScaleX(1f); root.setScaleY(1f); root.setAlpha(1f); } catch (Throwable ignored) {}
            pendingIn = false;
            if (CosUnlock.out(root)) return true;
        }
        int ms = Lucent.g("aodwp_hu_fade_ms", 200);
        if (ms <= 0) return true;                        // no lock animation at all
        try {
            root.animate().cancel();
            root.setScaleX(1f); root.setScaleY(1f); root.setAlpha(1f);
            pendingIn = false;
            if (!prepare(root)) return false;
            final java.util.ArrayList<View> its = new java.util.ArrayList<>(items);
            final ValueAnimator va = ValueAnimator.ofFloat(1f, 0f);
            va.setDuration(ms);
            va.setInterpolator(new android.view.animation.PathInterpolator(0.33f, 0f, 0.67f, 1f));
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator x) {
                    try {
                        float f = 1f - x.getAnimatedFraction();              // ofFloat(1, 0) through the interpolator
                        for (int i = 0; i < its.size(); i++) its.get(i).setAlpha(f);
                    } catch (Throwable e) { Hook.log("hunlock out tick: " + e); }
                }
            });
            va.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator an) { if (anim == va) anim = null; }
            });
            anim = va;
            va.start();
            return true;
        } catch (Throwable t) {
            Hook.log("hunlock out: " + t);
            try { cancel(); resetAll(); } catch (Throwable e) { }
            return false;
        }
    }

}
