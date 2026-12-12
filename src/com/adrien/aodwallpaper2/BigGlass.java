package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.view.View;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * v64: frosted glass "D" (ColorOS-like) for Nothing's big 2x2 home folders (BigFolderIcon).
 * Takes over PreviewBackground.drawBackground for big folders only: live SurfaceFlinger blur of the wallpaper,
 * white frost, soft top highlight, bright-top / dim-bottom rim, and a soft gray-blue drop shadow outside the plate.
 * Keys (Settings.Global ints): aodwp_bglass (1 on), _blur (dp, 40), _tint (% white, 30), _hl (% highlight, 16),
 * _rim (% top rim, 60), _shadow (% shadow, 22).
 */
final class BigGlass {
    static int g(String k, int d) { return Lucent.g(k, d); }
    static boolean on() { return g("aodwp_bglass", 1) == 1; }

    static Field fDelegate, fSkip, fType;
    static Method mOffX, mOffY, mRad, mShape, mAdd;
    static boolean broken, logged;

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
    static final class H {
        final HyperGlass.St[] st = new HyperGlass.St[1];
        final Path path = new Path(); final RectF r = new RectF(); final Rect ri = new Rect();
        Key key; int lw = -1, lh = -1; float corner;
        boolean lastLive; float lastA = -1f; LinearGradient hlG, rimG; float gTop = Float.NaN, gH;
        android.view.ViewTreeObserver.OnPreDrawListener pre;
    }
    static volatile boolean RESUMED = true;

    /** Live SF blur only while the plate is at rest: launcher resumed, no fade/scale on it, no CosFolder animation.
     *  (Blur regions ignore ancestor alpha, so during lock / app-launch / folder animations they would linger as dark squares.) */
    static boolean live(View v, float a) {
        if (!RESUMED || CosFolder.FADING || a < 0.99f || !v.isAttachedToWindow()) return false;
        Object o = v;
        for (int i = 0; i < 16 && o instanceof View; i++) {
            View x = (View) o;
            if (Math.abs(x.getScaleX() - 1f) > 0.004f || Math.abs(x.getScaleY() - 1f) > 0.004f) return false;
            o = x.getParent();
        }
        return true;
    }
    static float alphaOf(View v) { return v.isShown() ? HyperGlass.effAlpha(v) : 0f; }

    /** Redraw the plate whenever its live state or effective alpha changes (ancestor changes don't redraw children). */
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
                    float a = alphaOf(x);
                    boolean lv = live(x, a);
                    if (lv != h.lastLive || Math.abs(a - h.lastA) > 0.01f) x.invalidate();
                } catch (Throwable ignored) {}
                return true;
            }
        };
        v.getViewTreeObserver().addOnPreDrawListener(h.pre);
    }
    static void invalidateAll() {
        try { for (View v : HS.keySet()) if (v != null) v.invalidate(); } catch (Throwable ignored) {}
    }
    static final WeakHashMap<View, H> HS = new WeakHashMap<>();
    static final Paint P = new Paint(Paint.ANTI_ALIAS_FLAG), SP = new Paint(Paint.ANTI_ALIAS_FLAG);
    static BlurMaskFilter mf; static float mfR = -1f;

    static void install(ClassLoader cl) {
        Class<?> pb = XposedHelpers.findClassIfExists("com.android.launcher3.folder.PreviewBackground", cl);
        if (pb == null) { Hook.log("bglass: no PreviewBackground"); return; }
        try {
            fDelegate = CosFolder.field(pb, "mInvalidateDelegate");
            fSkip = CosFolder.field(pb, "mSkipFillForDragCapture");
            fType = CosFolder.field(pb, "circleType");
            mOffX = CosFolder.method(pb, "getOffsetX");
            mOffY = CosFolder.method(pb, "getOffsetY");
            mRad = CosFolder.method(pb, "getScaledRadius");
            mShape = CosFolder.method(pb, "getShape", int.class);
            if (fDelegate == null || fType == null || mOffX == null || mOffY == null || mRad == null || mShape == null) {
                Hook.log("bglass: missing members"); return;
            }
            XposedBridge.hookMethod(pb.getDeclaredMethod("drawBackground", Canvas.class), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (broken || !on()) return;
                    try { if (draw(p.thisObject, (Canvas) p.args[0])) p.setResult(null); }
                    catch (Throwable t) { broken = true; Hook.log("bglass draw: " + t); }
                }
            });
            Class<?> la = XposedHelpers.findClassIfExists("com.android.launcher3.Launcher", cl);
            if (la != null) {
                XposedBridge.hookAllMethods(la, "onResume", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) { RESUMED = true; invalidateAll(); }
                });
                XC_MethodHook off = new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) { RESUMED = false; invalidateAll(); }
                };
                XposedBridge.hookAllMethods(la, "onPause", off);
                XposedBridge.hookAllMethods(la, "onStop", off);
            }
            Hook.log("bglass hooked");
        } catch (Throwable t) { Hook.log("bglass install: " + t); }
    }

    static float dp(Context c, float v) { return v * c.getResources().getDisplayMetrics().density; }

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
        // exact launcher shape
        Object shape = mShape.invoke(pb, fType.getInt(pb));
        int ox = ((Number) mOffX.invoke(pb)).intValue(), oy = ((Number) mOffY.invoke(pb)).intValue();
        int rad = ((Number) mRad.invoke(pb)).intValue();
        if (mAdd == null || mAdd.getDeclaringClass() != shape.getClass()) {
            mAdd = null;
            for (Class<?> k = shape.getClass(); k != null && mAdd == null; k = k.getSuperclass())
                for (Method m : k.getDeclaredMethods())
                    if (m.getName().equals("addToPath") && m.getParameterTypes().length == 4) { m.setAccessible(true); mAdd = m; break; }
            if (mAdd == null) return false;
        }
        h.path.reset();
        Class<?>[] pt = mAdd.getParameterTypes();
        mAdd.invoke(shape, h.path, num(pt[1], ox), num(pt[2], oy), num(pt[3], rad));
        h.path.computeBounds(h.r, true);
        if (h.r.width() < 4 || h.r.height() < 4) return false;
        int w = Math.round(h.r.width()), ht = Math.round(h.r.height());
        if (w != h.lw || ht != h.lh) { h.lw = w; h.lh = ht; h.corner = cornerOf(h.path, h.r); }
        h.r.round(h.ri);

        watch(v, h);
        float a = alphaOf(v);
        boolean lv = live(v, a);
        h.lastLive = lv; h.lastA = a;
        if (a <= 0f) return true;
        float den = c.getResources().getDisplayMetrics().density;

        // 1) soft gray drop shadow, outside the plate only
        int sh = g("aodwp_bglass_shadow", 22);
        if (sh > 0) {
            float br = 10f * den;
            if (mf == null || mfR != br) { mf = new BlurMaskFilter(br, BlurMaskFilter.Blur.NORMAL); mfR = br; }
            SP.setMaskFilter(mf); SP.setStyle(Paint.Style.FILL);
            SP.setColor(android.graphics.Color.argb(Math.round(255 * sh / 100f * a), 69, 74, 92));
            int s = cv.save();
            cv.clipOutPath(h.path);
            cv.translate(0, 4f * den);
            cv.drawPath(h.path, SP);
            cv.restoreToCount(s);
        }
        // 2) live blur of what's behind the window (wallpaper)
        Object vri = HyperGlass.vriOf(v);
        if (vri == null) { WeakReference<Object> lw = HyperGlass.lastVri; vri = lw == null ? null : lw.get(); }
        boolean blurred = false;
        if (vri != null && h.st[0] != null && !lv) { try { h.st[0].blur.setAlpha(0); } catch (Throwable ignored) {} }
        if (vri != null && lv) {
            HyperGlass.St st = HyperGlass.stateFor(null, h.st[0], vri);
            h.st[0] = st;
            Drawable b = st.blur;
            b.setBounds(h.ri);
            if (st.lk != h.corner) { st.lk = h.corner; HyperGlass.mCorner.invoke(b, h.corner); }
            int r = Math.round(dp(c, g("aodwp_bglass_blur", 40)));
            if (st.lr != r) { st.lr = r; HyperGlass.blurRadius(b, r); }
            if (st.lc != 0) { st.lc = 0; HyperGlass.mColor.invoke(b, 0); }
            b.setAlpha(Math.round(255 * a));
            b.draw(cv);
            blurred = true;
        }
        int s = cv.save();
        cv.clipPath(h.path);
        // 3) white frost (denser when there is no live blur)
        int tint = blurred ? g("aodwp_bglass_tint", 30) : g("aodwp_bglass_tint_nb", 42);
        P.setShader(null); P.setStyle(Paint.Style.FILL);
        P.setColor(android.graphics.Color.argb(Math.round(255 * tint / 100f * a), 255, 255, 255));
        cv.drawRect(h.r, P);
        // 4) soft top highlight
        int hl = g("aodwp_bglass_hl", 16);
        if (h.gTop != h.r.top || h.gH != h.r.height()) {
            h.gTop = h.r.top; h.gH = h.r.height();
            h.hlG = new LinearGradient(0, h.r.top, 0, h.r.top + h.r.height() * 0.45f, 0xffffffff, 0x00ffffff, Shader.TileMode.CLAMP);
            h.rimG = new LinearGradient(0, h.r.top, 0, h.r.bottom, 0xffffffff, 0x4dffffff, Shader.TileMode.CLAMP);
        }
        if (hl > 0) {
            P.setShader(h.hlG); P.setAlpha(Math.round(255 * hl / 100f * a));
            cv.drawRect(h.r, P);
        }
        // 5) rim: bright on top, fading toward the bottom (stroke clipped to the inside = 1dp visible)
        int rim = g("aodwp_bglass_rim", 60);
        if (rim > 0) {
            P.setStyle(Paint.Style.STROKE); P.setStrokeWidth(2f * den);
            P.setShader(h.rimG); P.setAlpha(Math.round(255 * rim / 100f * a));
            cv.drawPath(h.path, P);
        }
        P.setShader(null); P.setStyle(Paint.Style.FILL); P.setAlpha(255);
        cv.restoreToCount(s);
        if (!logged) { logged = true; Hook.log("bglass drawing blurred=" + blurred + " r=" + h.r.toShortString() + " corner=" + h.corner); }
        return true;
    }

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
