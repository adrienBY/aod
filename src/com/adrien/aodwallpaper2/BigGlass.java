package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Matrix;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * v77: default mode is now WallFrost (pre-blurred wallpaper texture, no gating; aodwp_bglass_mode 1); the live-blur path below is kept
 * for mode 0, live wallpapers and failed texture builds.
 * v67: frosted glass "D" (ColorOS-like) for Nothing's big 2x2 home folders (BigFolderIcon).
 * Takes over PreviewBackground.drawBackground for big folders only: live SurfaceFlinger blur of the wallpaper,
 * white frost, soft top highlight, bright-top / dim-bottom rim, and a soft gray-blue drop shadow outside the plate.
 * Keys (Settings.Global ints): aodwp_bglass (1 on), _blur (dp, 40), _tint (% white, 30), _tint_nb (% white without blur, 42),
 * _hl (% highlight, 16), _rim (% top rim, 60), _shadow (% shadow, 22).
 *
 * The SF blur region (BackgroundBlurDrawable) punches a hole and ignores ancestor alpha/scale, so it is only used when that
 * is harmless: launcher resumed, CosFolder not FADING, launcher state NORMAL and nothing being dragged, ancestors not (nearly)
 * invisible nor strongly scaled. Tiny rest-state alpha/scale deviations (parallax, leftovers of the folder overlay) are
 * deliberately ignored, otherwise the plate flickered or stayed unblurred. Switching is debounced (ENTER_MS) and the blur
 * cross-fades with the denser fallback tint (IN_MS / OUT_MS). Pausing / stopping the launcher kills the blur at once.
 * Per frame there is no allocation: shape path, gradients (unit gradient + local matrix) and the shadow bitmap
 * are rebuilt only when the plate geometry changes.
 */
final class BigGlass {
    static int g(String k, int d) { return Lucent.g(k, d); }
    static boolean on() { return g("aodwp_bglass", 1) == 1; }

    static int IN_MS = 160, OUT_MS = 100, ENTER_MS = 60, SETTLE_MS = 120;
    /** v68: after ANY transition event or any motion of the plate's ancestors, the home screen must stay still this long
     *  before the live blur fades back in (rapid open -> home -> open keeps it off the whole time: no toggling). */
    static int HOLD_MS = 140;   // v71: was 380 ms (+120 enter, +200 fade) - felt slow; tunable: aodwp_bglass_hold / _in_ms
    static long tuneAt;
    static void tune(long now) {
        if (now - tuneAt < 1000) return; tuneAt = now;
        HOLD_MS = Math.max(0, g("aodwp_bglass_hold", 140)); IN_MS = Math.max(16, g("aodwp_bglass_in_ms", 160));
    }
    static volatile long busyT;
    /** v73: after an unlock the plates are frosted from the first frame of the home "in" animation: during this window the
     *  hold/debounce/fade are skipped and the live blur just follows the items' own alpha (the unlock is view-level motion). */
    static volatile long unlockUntil;
    static void unlocking() { unlockUntil = SystemClock.uptimeMillis() + Math.max(0, g("aodwp_bglass_unlock_ms", 1800)); }
    /** v75: "follow" mode (default): the live blur stays on through app open/close and unlock and just tracks the home
     *  screen's own alpha every frame (all view-level motion), instead of switching off and fading back after a hold. */
    static boolean unlockWin(long now) { return now < unlockUntil || g("aodwp_bglass_follow", 1) == 1; }
    /** Marks "a transition is (about to be) running / just ended": restarts the settle hold. */
    static void busy() { busyT = SystemClock.uptimeMillis(); }

    // reflection (resolved once in install)
    static Field fDelegate, fSkip, fType, fBaseX, fBaseY, fSize, fScale;
    static Method mShape, mAdd;
    static Class<?> addCls;
    // kill switches: any failure disables only that path and falls back (stock drawing / tint only / no shadow)
    static boolean broken, blurBroken, shadowBroken, logged;

    /** Invalidates its folder view (CosFolder re-records glass while the home screen fades). */
    static final class Key extends Drawable {
        final WeakReference<View> v;
        Key(View v) { this.v = new WeakReference<>(v); }
        @Override public void invalidateSelf() { View x = v.get(); if (x != null) x.invalidate(); }
        @Override public void draw(Canvas c) {}
        @Override public void setAlpha(int a) {}
        @Override public void setColorFilter(ColorFilter cf) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Per-folder state. */
    static final class H {
        final HyperGlass.St[] st = new HyperGlass.St[1];
        final Path path = new Path(); final RectF r = new RectF(); final Rect ri = new Rect();
        final Matrix gm = new Matrix();
        Key key;
        // geometry key (path is rebuilt only when it changes)
        boolean kSet; int kOx, kOy, kRad, kType; long kT; float cornerRatio = -1f; int cornerType = -1; float corner;
        Shader hlG, rimG;
        // blur gating
        boolean aOk = true, want; float a = 1f; long clearSince; float level; long lastT; boolean blurOn; float pA = -1f, pS = -1f;
        // listener bookkeeping (loop-free: compares only with its own previous observation)
        boolean obsWant, obsReady; float sentA = 1f;
        android.view.ViewTreeObserver.OnPreDrawListener pre, fpre;
        final float[] lm = new float[9];
        // cached shadow (ALPHA_8, tinted by the paint colour)
        Bitmap sb; int sbW, sbH, sbPad; float sbDen;
    }

    static int fails;                              // one bad frame draws the stock plate; the third turns this path off
    static volatile boolean RESUMED = true;
    static final WeakHashMap<View, H> HS = new WeakHashMap<>();
    static final Paint P = new Paint(Paint.ANTI_ALIAS_FLAG), SP = new Paint(Paint.FILTER_BITMAP_FLAG), FP = new Paint(Paint.FILTER_BITMAP_FLAG);
    static final Runnable INV_ALL = new Runnable() { @Override public void run() {
        try { for (View v : HS.keySet()) if (v != null) v.invalidate(); } catch (Throwable ignored) {} } };
    /** Redraws every plate (texture ready / wallpaper changed / zoom). Safe from any thread. */
    static void invalidateAll() { try { WallFrost.MAIN.post(INV_ALL); } catch (Throwable ignored) {} }

    /** Frost mode: re-records the plate only when its screen transform changed (ancestors' scroll/scale/translation don't redraw children). */
    static void watchFrost(final View v, final H h) {
        if (h.fpre != null) return;
        final WeakReference<View> wr = new WeakReference<>(v);
        h.fpre = new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                try {
                    View x = wr.get();
                    if (x == null || !x.isAttachedToWindow()) {
                        if (x != null) x.getViewTreeObserver().removeOnPreDrawListener(this);
                        h.fpre = null; return true;
                    }
                    if (WallFrost.ready() && WallFrost.moved(x, h.lm)) x.invalidate();
                } catch (Throwable ignored) {}
                return true;
            }
        };
        v.getViewTreeObserver().addOnPreDrawListener(h.fpre);
    }


    // ---- launcher environment (state NORMAL, dragging), polled at most every 40 ms ----
    static WeakReference<Object> LA;
    static long envT; static boolean envNormal = true, envBroken;
    static Method mSM, mGetState, mDC, mIsDrag; static Object NORMAL;
    static void env(long now) {
        if (envBroken || now - envT < 40) return;
        envT = now;
        try {
            Object la = LA == null ? null : LA.get();
            if (la == null) { envNormal = true; return; }
            if (mSM == null) {
                mSM = CosFolder.method(la.getClass(), "getStateManager");
                mDC = CosFolder.method(la.getClass(), "getDragController");
                Class<?> ls = Class.forName("com.android.launcher3.LauncherState", false, la.getClass().getClassLoader());
                Field f = CosFolder.field(ls, "NORMAL"); if (f != null) NORMAL = f.get(null);
                if (mSM == null || NORMAL == null) { envBroken = true; envNormal = true; Hook.log("bglass: no state gate"); return; }
            }
            Object sm = mSM.invoke(la);
            if (mGetState == null) mGetState = CosFolder.method(sm.getClass(), "getState");
            boolean n = mGetState.invoke(sm) == NORMAL;
            if (n && mDC != null) {
                Object dc = mDC.invoke(la);
                if (dc != null) {
                    if (mIsDrag == null) mIsDrag = CosFolder.method(dc.getClass(), "isDragging");
                    if (mIsDrag != null && mIsDrag.invoke(dc) == Boolean.TRUE) n = false;
                }
            }
            envNormal = n;
        } catch (Throwable t) { envBroken = true; envNormal = true; Hook.log("bglass env: ", t); }
    }

    // ---- ancestor walk: effective alpha (0 if anything is not visible) and "strongly scaled" flag; no allocation ----
    static float wA, wS; static boolean wBad;
    static void walk(View v) {
        float a = 1f, sp = 1f; boolean bad = false; Object o = v;
        for (int i = 0; i < 16 && o instanceof View; i++) {
            View x = (View) o;
            if (x.getVisibility() != View.VISIBLE) { a = 0f; break; }
            a *= x.getAlpha();
            float sx = x.getScaleX(), sy = x.getScaleY();
            if (sx < 0.8f || sx > 1.3f || sy < 0.8f || sy > 1.3f) bad = true;
            sp *= sx * sy;
            o = x.getParent();
        }
        wA = a; wS = sp; wBad = bad;
    }

    /** Updates the gating state of h (hysteresis on alpha, debounce timer). */
    static void eval(View v, H h, long now) {
        walk(v);
        float a = wA;
        boolean ul = unlockWin(now);
        if (ul) h.aOk = a > 0.01f;
        else if (h.aOk) { if (a < 0.6f) h.aOk = false; } else if (a > 0.7f) h.aOk = true;
        // any motion of the ancestors' alpha / scale (launcher fade+scale around launch, return, folder overlay) restarts the hold;
        // a static leftover (parallax, rest offsets) does not
        if (h.pA < 0f || Math.abs(a - h.pA) > 0.002f || Math.abs(wS - h.pS) > 0.0015f) { if (h.pA >= 0f && !ul) busyT = now; h.pA = a; h.pS = wS; }
        boolean envWas = envNormal;
        env(now);
        if (envWas != envNormal && !ul) busyT = now;
        boolean want = RESUMED && !CosFolder.FADING && envNormal && h.aOk && (ul || !wBad) && !blurBroken && v.isAttachedToWindow();
        if (!want) h.clearSince = 0; else if (h.clearSince == 0) h.clearSince = now;
        h.want = want; h.a = a;
    }
    static boolean ready(H h, long now) { tune(now); if (h.want && unlockWin(now)) return true; return h.want && now - h.clearSince >= ENTER_MS && now - busyT >= HOLD_MS; }

    /** Redraw the plate when its gating changes (ancestor changes don't redraw children). Only compares with its own last
     *  observation, so it can never loop even if the plate is not drawn (off-screen page etc.). */
    static void watch(final View v, final H h) {
        if (h.pre != null) return;
        final WeakReference<View> wr = new WeakReference<>(v);
        h.pre = new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                try {
                    View x = wr.get();
                    if (x == null || !x.isAttachedToWindow()) {
                        if (x != null) x.getViewTreeObserver().removeOnPreDrawListener(this);
                        h.pre = null; return true;
                    }
                    long now = SystemClock.uptimeMillis();
                    eval(x, h, now);
                    boolean rd = ready(h, now);
                    boolean ch = h.want != h.obsWant || rd != h.obsReady || (rd && Math.abs(h.a - h.sentA) > 0.02f);
                    h.obsWant = h.want; h.obsReady = rd;
                    if (ch) { h.sentA = h.a; x.invalidate(); }
                } catch (Throwable ignored) {}
                return true;
            }
        };
        v.getViewTreeObserver().addOnPreDrawListener(h.pre);
    }

    /** Immediately remove every live blur region (launcher paused/stopped, lock): alpha 0 and re-record without drawing it. */
    static void killAll(boolean invalidate) {
        try {
            for (java.util.Map.Entry<View, H> e : HS.entrySet()) {
                H h = e.getValue(); if (h == null) continue;
                h.level = 0f; h.lastT = 0; h.clearSince = 0;
                try { if (h.st[0] != null && h.blurOn) h.st[0].blur.setAlpha(0); } catch (Throwable ignored) {}
                h.blurOn = false;
                // v71: drop the blur drawable: after an app was on top its SurfaceFlinger blur region can go dead while
                // the drawable still punches its hole -> plates looked clear. A fresh one is made on the next live draw.
                h.st[0] = null;
                View v = e.getKey(); if (v != null && invalidate) v.invalidate();
            }
        } catch (Throwable ignored) {}
    }

    static void install(ClassLoader cl) {
        Class<?> pb = XposedHelpers.findClassIfExists("com.android.launcher3.folder.PreviewBackground", cl);
        if (pb == null) { Hook.log("bglass: no PreviewBackground"); return; }
        try {
            fDelegate = CosFolder.field(pb, "mInvalidateDelegate");
            fSkip = CosFolder.field(pb, "mSkipFillForDragCapture");
            fType = CosFolder.field(pb, "circleType");
            fBaseX = CosFolder.field(pb, "basePreviewOffsetX");
            fBaseY = CosFolder.field(pb, "basePreviewOffsetY");
            fSize = CosFolder.field(pb, "previewSize");
            fScale = CosFolder.field(pb, "mScale");
            mShape = CosFolder.method(pb, "getShape", int.class);
            if (fDelegate == null || fType == null || fBaseX == null || fBaseY == null || fSize == null || fScale == null || mShape == null) {
                Hook.log("bglass: missing members"); return;
            }
            XposedBridge.hookMethod(pb.getDeclaredMethod("drawBackground", Canvas.class), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (broken || !on()) return;
                    try { if (draw(p.thisObject, (Canvas) p.args[0])) p.setResult(null); }
                    catch (Throwable t) { if (++fails >= 3) broken = true; killAll(false); Hook.log("bglass draw " + fails + ": ", t); }
                }
            });
            Class<?> la = XposedHelpers.findClassIfExists("com.android.launcher3.Launcher", cl);
            WallFrost.hookZoom();
            if (la != null) {
                XposedBridge.hookAllMethods(la, "onCreate", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try { if (WallFrost.mode()) WallFrost.init((Context) p.thisObject); } catch (Throwable ignored) {}
                    }
                });
                XposedBridge.hookAllMethods(la, "onResume", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try { LA = new WeakReference<>(p.thisObject); RESUMED = true; if (!unlockWin(SystemClock.uptimeMillis())) busy(); killAll(true); } catch (Throwable ignored) {}
                    }
                });
                XC_MethodHook off = new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try { RESUMED = false; busy(); killAll(true); } catch (Throwable ignored) {}
                    }
                };
                XposedBridge.hookAllMethods(la, "onPause", off);
                XposedBridge.hookAllMethods(la, "onStop", off);
                // transition starts: the blur must already be fading out on the first frame of the launcher's own fade/scale
                XC_MethodHook start = new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) { try { busy(); } catch (Throwable ignored) {} }
                };
                XposedBridge.hookAllMethods(la, "startActivitySafely", start);
                XposedBridge.hookAllMethods(la, "onNewIntent", start);
                XposedBridge.hookAllMethods(la, "onStateSetStart", start);
                XposedBridge.hookAllMethods(la, "onStateSetEnd", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) { try { busy(); } catch (Throwable ignored) {} }
                });
            }
            // flyer lifecycle: start and end of every app open / close animation (restarts the settle hold)
            Class<?> fiv = XposedHelpers.findClassIfExists("com.android.launcher3.views.FloatingIconView", cl);
            if (fiv != null) {
                XC_MethodHook b0 = new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) { try { busy(); } catch (Throwable ignored) {} }
                };
                XC_MethodHook b1 = new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) { try { busy(); } catch (Throwable ignored) {} }
                };
                XposedBridge.hookAllMethods(fiv, "getFloatingIconView", b0);
                XposedBridge.hookAllMethods(fiv, "onAnimationStart", b0);
                XposedBridge.hookAllMethods(fiv, "onAnimationEnd", b1);
                XposedBridge.hookAllMethods(fiv, "fastFinish", b1);
            }
            Hook.log("bglass hooked");
        } catch (Throwable t) { Hook.log("bglass install: ", t); }
    }

    // ---- cached settings (refreshed every 300 ms) ----
    static long cfgT; static int cBlur = 40, cTint = 30, cTintNb = 42, cHl = 16, cRim = 60, cSh = 22;
    static void cfg(long now) {
        if (now - cfgT < 300) return;
        cfgT = now;
        cBlur = g("aodwp_bglass_blur", 40); cTint = g("aodwp_bglass_tint", 30); cTintNb = g("aodwp_bglass_tint_nb", 42);
        if (WallFrost.builtBlur >= 0 && WallFrost.builtBlur != cBlur && WallFrost.state == WallFrost.READY) WallFrost.rebuild("blur");
        cHl = g("aodwp_bglass_hl", 16); cRim = g("aodwp_bglass_rim", 60); cSh = g("aodwp_bglass_shadow", 22);
    }

    static boolean draw(Object pb, Canvas cv) throws Throwable {
        if (!cv.isHardwareAccelerated()) return false;
        Object dv = fDelegate.get(pb);
        if (!(dv instanceof View)) return false;
        View v = (View) dv;
        if (!v.getClass().getName().endsWith("BigFolderIcon")) return false;
        if (fSkip != null && fSkip.getBoolean(pb)) return false;
        Context c = v.getContext();
        H h = HS.get(v);
        if (h == null) {
            h = new H(); h.key = new Key(v); HS.put(v, h);
            HyperGlass.GBS.put(h.key, Boolean.TRUE);
        }
        long now = SystemClock.uptimeMillis();
        cfg(now);
        float den = c.getResources().getDisplayMetrics().density;

        // geometry (PreviewBackground.getOffsetX/Y/getScaledRadius computed from its fields, no reflection call / boxing)
        int type = fType.getInt(pb);
        int radius = fSize.getInt(pb) / 2;
        int scaled = (int) (fScale.getFloat(pb) * radius);
        int ox = fBaseX.getInt(pb) - (scaled - radius), oy = fBaseY.getInt(pb) - (scaled - radius);
        if (!h.kSet || ox != h.kOx || oy != h.kOy || scaled != h.kRad || type != h.kType) {
            if (!rebuild(pb, h, type, ox, oy, scaled, now)) return false;
        }

        // v121: own shader glass on static wallpapers, clipped to the plate path; white tint/highlight/rim from layers()
        if (ShaderGlass.on() && ShaderGlass.ready(c)) {
            if (cSh > 0 && !shadowBroken) {
                try { drawShadow(cv, h, den, now, 1f, v); } catch (Throwable t) { shadowBroken = true; Hook.log("bglass shadow: ", t); }
            }
            int sc = cv.save();
            boolean ok;
            try { cv.clipPath(h.path); ok = ShaderGlass.draw(cv, v, h.ri, h.corner + 2f * den, 0, 1f, dp(c, cBlur)); }
            finally { cv.restoreToCount(sc); }
            if (ok) {
                LiveBlur.drop(h.key);   // v123: no frost layers on top, the shader is the whole glass
                return true;
            }
        }
        // v120: live per-plate blur layer (LiveBlur) replaces both the pre-blurred WallFrost copy and the gated window blur
        if (LiveBlur.on()) {
            int lr = Math.round(dp(c, cBlur));
            if (LiveBlur.track(h.key, v, cv, h.ri, h.corner, lr, 1f)) {
                if (cSh > 0 && !shadowBroken) {
                    try { drawShadow(cv, h, den, now, 1f, v); } catch (Throwable t) { shadowBroken = true; Hook.log("bglass shadow: ", t); }
                }
                layers(cv, h, den, cTint, 1f, null, null);
                if (!logged) { logged = true; Hook.log("bglass live layer r=" + h.r.toShortString()); }
                return true;
            }
        }
        if (WallFrost.active(c)) {
            try { drawFrost(v, h, cv, c, den, now); return true; }
            catch (Throwable t) { Hook.log("bglass frost: ", t); WallFrost.state = WallFrost.FAILED; }
        }

        watch(v, h);
        eval(v, h, now);
        float a = h.a;
        if (a <= 0f) return true;
        // the view system already applies ancestor alpha to what we draw; only while CosFolder fades home do we follow it
        // v68: the plate's own paint (tint, rim, shadow, highlight) is ALWAYS drawn at full strength and left to the view system:
        // it is in the same layer as the icons on it, so it can never jump in alpha relative to them. Only the live blur (a hole
        // that ignores ancestor alpha) emulates it, below.
        final float ta = 1f;

        // ---- blur level: 0 = fallback tint only, 1 = live blur; eased over IN_MS / OUT_MS ----
        float tgt = ready(h, now) ? 1f : 0f;
        if (!RESUMED) { h.level = 0f; h.lastT = 0; }
        else if (tgt == 1f && unlockWin(now)) { h.level = 1f; h.lastT = 0; }    // unlock: frosted at once, alpha follows the items
        else if (h.level != tgt) {
            long dt = h.lastT == 0 ? 16 : Math.min(50, now - h.lastT);
            h.lastT = now;
            if (tgt > h.level) h.level = Math.min(1f, h.level + dt / (float) IN_MS);
            else h.level = Math.max(0f, h.level - dt / (float) OUT_MS);
        } else h.lastT = 0;
        if (h.want && tgt == 0f) {                        // waiting for the hold to expire: re-check, no busy loop
            long rem = Math.max(ENTER_MS - (now - h.clearSince), HOLD_MS - (now - busyT));
            v.postInvalidateDelayed(Math.max(8L, Math.min(rem, 60L)));
        } else if (h.level != tgt) v.postInvalidateOnAnimation();

        // 1) soft gray drop shadow, outside the plate only (cached bitmap)
        if (cSh > 0 && !shadowBroken) {
            try { drawShadow(cv, h, den, now, ta, v); } catch (Throwable t) { shadowBroken = true; Hook.log("bglass shadow: ", t); }
        }

        // 2) live blur of what's behind the window (wallpaper)
        boolean blurred = false;
        if (h.level > 0.004f && !blurBroken) {
            try {
                Object vri = HyperGlass.vriOf(v);
                if (vri == null) { WeakReference<Object> lw = HyperGlass.lastVri; vri = lw == null ? null : lw.get(); }
                if (vri != null) {
                    HyperGlass.St st = HyperGlass.stateFor(null, h.st[0], vri);
                    h.st[0] = st;
                    Drawable b = st.blur;
                    b.setBounds(h.ri);
                    if (st.lk != h.corner) { st.lk = h.corner; HyperGlass.setBlurCorner(b, h.corner); }
                    int r = Math.round(dp(c, cBlur));
                    if (st.lr != r) { st.lr = r; HyperGlass.blurRadius(b, r); }
                    if (st.lc != 0) { st.lc = 0; HyperGlass.setBlurColor(b, 0); }
                    b.setAlpha(Math.round(255 * a * h.level));  // the blur ignores ancestor alpha: emulate it
                    b.draw(cv);
                    h.blurOn = true; blurred = true;
                }
            } catch (Throwable t) { blurBroken = true; killAll(false); Hook.log("bglass blur: ", t); }
        } else if (h.blurOn) {
            try { if (h.st[0] != null) h.st[0].blur.setAlpha(0); } catch (Throwable ignored) {}
            h.blurOn = false;
        }

        float lv = blurred ? h.level : 0f;
        layers(cv, h, den, cTintNb + (cTint - cTintNb) * lv, ta, null, null);
        if (!logged) { logged = true; Hook.log("bglass drawing blurred=" + blurred + " r=" + h.r.toShortString() + " corner=" + h.corner); }
        return true;
    }

    /** Frost mode: shadow, pre-blurred wallpaper texture (or the denser fallback tint until it exists), tint, highlight, rim. Always on. */
    static void drawFrost(View v, H h, Canvas cv, Context c, float den, long now) {
        watchFrost(v, h);
        if (cSh > 0 && !shadowBroken) {
            try { drawShadow(cv, h, den, now, 1f, v); } catch (Throwable t) { shadowBroken = true; Hook.log("bglass shadow: ", t); }
        }
        layers(cv, h, den, 0f, 1f, v, null);
        if (!logged) { logged = true; Hook.log("bglass frost drawing tex=" + WallFrost.ready() + " r=" + h.r.toShortString()); }
    }

    /** Clipped to the plate: [frost texture] + white tint + top highlight + rim. frostView != null = frost mode (tint chosen by texture presence). */
    static void layers(Canvas cv, H h, float den, float tintPct, float ta, View frostView, Object unused) {
        int s = cv.save();
        try {
            cv.clipPath(h.path);
            if (frostView != null) {
                boolean tex = false;
                try { tex = WallFrost.drawTex(cv, frostView, h.lm, FP); } catch (Throwable t) { Hook.log("bglass tex: ", t); }
                tintPct = tex ? cTint : cTintNb;
            }
            P.setShader(null); P.setStyle(Paint.Style.FILL);
            P.setColor(android.graphics.Color.argb(Math.round(255 * tintPct / 100f * ta), 255, 255, 255));
            cv.drawRect(h.r, P);
            try { Mat.fill(cv, h.r, null, Mat.FOLD, ta, h.r.left, h.r.top, 1f, frostView); } catch (Throwable t) { Hook.log("bglass mat: ", t); }   // v89
            if (cHl > 0) {
                P.setShader(h.hlG); P.setAlpha(Math.round(255 * cHl / 100f * ta));
                cv.drawRect(h.r, P);
            }
            if (cRim > 0) {
                P.setStyle(Paint.Style.STROKE); P.setStrokeWidth(2f * den);
                P.setShader(h.rimG); P.setAlpha(Math.round(255 * cRim / 100f * ta));
                cv.drawPath(h.path, P);
            }
        } finally {
            P.setShader(null); P.setStyle(Paint.Style.FILL); P.setAlpha(255);
            cv.restoreToCount(s);
        }
    }

    /** Recomputes path, bounds, corner and gradient matrices. Runs only when the plate geometry changes (allocation allowed here). */
    static boolean rebuild(Object pb, H h, int type, int ox, int oy, int rad, long now) throws Throwable {
        Object shape = mShape.invoke(pb, type);
        if (shape == null) return false;
        if (mAdd == null || addCls != shape.getClass()) {
            mAdd = null; addCls = shape.getClass();
            for (Class<?> k = addCls; k != null && mAdd == null; k = k.getSuperclass())
                for (Method m : k.getDeclaredMethods())
                    if (m.getName().equals("addToPath") && m.getParameterTypes().length == 4) { m.setAccessible(true); mAdd = m; break; }
            if (mAdd == null) return false;
        }
        h.path.reset();
        Class<?>[] pt = mAdd.getParameterTypes();
        mAdd.invoke(shape, h.path, num(pt[1], ox), num(pt[2], oy), num(pt[3], rad));
        h.path.computeBounds(h.r, true);
        if (h.r.width() < 4 || h.r.height() < 4) return false;
        h.r.round(h.ri);
        // corner radius scales with the plate: measure it once per shape type
        if (h.cornerRatio < 0f || h.cornerType != type) {
            h.cornerType = type;
            h.cornerRatio = cornerOf(h.path, h.r) / Math.min(h.r.width(), h.r.height());
        }
        h.corner = h.cornerRatio * Math.min(h.r.width(), h.r.height());
        // unit gradients (0,0)->(0,1) placed by a local matrix: no allocation when the plate moves / scales
        if (h.hlG == null) {
            h.hlG = new LinearGradient(0, 0, 0, 1, 0xffffffff, 0x00ffffff, Shader.TileMode.CLAMP);
            h.rimG = new LinearGradient(0, 0, 0, 1, 0xffffffff, 0x4dffffff, Shader.TileMode.CLAMP);
        }
        h.gm.setScale(1f, h.r.height() * 0.45f); h.gm.postTranslate(0f, h.r.top); h.hlG.setLocalMatrix(h.gm);
        h.gm.setScale(1f, h.r.height()); h.gm.postTranslate(0f, h.r.top); h.rimG.setLocalMatrix(h.gm);
        h.kSet = true; h.kOx = ox; h.kOy = oy; h.kRad = rad; h.kType = type; h.kT = now;
        return true;
    }

    /** Shadow = the plate path offset 4dp down, blurred 10dp, rendered once into an ALPHA_8 bitmap (software) and drawn tinted.
     *  While the plate scales (press animation) the existing bitmap is stretched; it is re-rendered once the size settles. */
    static void drawShadow(Canvas cv, H h, float den, long now, float ta, View v) {
        int w = Math.round(h.r.width()), ht = Math.round(h.r.height());
        boolean stale = h.sb == null || h.sbDen != den;
        if (h.sb != null && (h.sbW != w || h.sbH != ht)) {
            if (now - h.kT >= SETTLE_MS) stale = true; else v.postInvalidateDelayed(SETTLE_MS - (now - h.kT) + 8);
        }
        if (stale) {
            int pad = Math.round(10f * den * 3f + 4f * den) + 2;
            Bitmap bm = Bitmap.createBitmap(w + 2 * pad, ht + 2 * pad, Bitmap.Config.ALPHA_8);
            Canvas bc = new Canvas(bm);
            Path tp = new Path();
            h.path.offset(pad - h.r.left, pad - h.r.top + 4f * den, tp);
            Paint bp = new Paint(Paint.ANTI_ALIAS_FLAG);
            bp.setMaskFilter(new BlurMaskFilter(10f * den, BlurMaskFilter.Blur.NORMAL));
            bp.setColor(0xff000000);
            bc.drawPath(tp, bp);
            if (h.sb != null) h.sb.recycle();
            h.sb = bm; h.sbW = w; h.sbH = ht; h.sbPad = pad; h.sbDen = den;
        }
        SP.setColor(android.graphics.Color.argb(Math.round(255 * cSh / 100f * ta), 69, 74, 92));
        int s = cv.save();
        try {
            cv.clipOutPath(h.path);
            cv.translate(h.r.left, h.r.top);
            if (h.sbW != w || h.sbH != ht) cv.scale(h.r.width() / h.sbW, h.r.height() / h.sbH);
            cv.drawBitmap(h.sb, -h.sbPad, -h.sbPad, SP);
        } finally { cv.restoreToCount(s); }
    }

    static float dp(Context c, float v) { return v * c.getResources().getDisplayMetrics().density; }

    static Object num(Class<?> t, int v) {
        if (t == float.class || t == Float.class) return (float) v;
        if (t == double.class) return (double) v;
        if (t == long.class) return (long) v;
        return v;
    }

    /** Corner radius of a rounded shape: how far in from the left the top edge starts. */
    static float cornerOf(Path p, RectF r) {
        try {
            float[] pts = p.approximate(0.5f);
            float minX = Float.MAX_VALUE;
            for (int i = 0; i + 2 < pts.length; i += 3) {
                float x = pts[i + 1], y = pts[i + 2];
                if (Math.abs(y - r.top) < 0.75f && x < minX) minX = x;
            }
            if (minX != Float.MAX_VALUE) {
                float cr = minX - r.left;
                if (cr > 0f && cr <= Math.min(r.width(), r.height()) / 2f) return cr;
            }
        } catch (Throwable ignored) {}
        return Math.min(r.width(), r.height()) * 0.122f;
    }
}
