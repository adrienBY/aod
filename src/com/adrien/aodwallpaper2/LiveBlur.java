package com.adrien.aodwallpaper2;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.SurfaceControl;
import android.view.View;
import android.view.ViewParent;
import android.view.ViewTreeObserver;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.WeakHashMap;

/**
 * v120 "LiveBlur": real live frosted glass that moves, scales and fades WITH its surface.
 *
 * The old live path (ViewRootImpl.createBackgroundBlurDrawable) is a blur region of the whole window: it ignores the
 * ancestors' alpha / scale, so BigGlass had to gate it during motion (flicker) and v77 replaced it by a pre-blurred copy.
 * Here every glass surface gets its own SurfaceControl EFFECT layer, a child of the launcher window placed BELOW the
 * window's buffer (negative z), with a SurfaceFlinger background blur, crop and corner radius. It blurs whatever is
 * composited under the window (static or live wallpaper, rain, ...), live, every frame.
 *
 * Every view traversal (OnPreDrawListener, UI thread) recomputes the surface's window transform from the view tree
 * (left/top, scroll, getMatrix() of every ancestor; the drawable's canvas matrix captured at draw time) and the
 * effective alpha (product of ancestor alpha, 0 if anything is not VISIBLE), and pushes only what changed through
 * ViewRootImpl.applyTransactionOnDraw, so the layer lands in the same frame as the view content.
 * Whole-window animations (app open/close leash scale/alpha) are inherited by the child layer for free.
 *
 * Keys (Settings.Global ints): aodwp_lblur (1 = on), aodwp_lblur_max (max live layers, 24).
 * Any failure disables only this engine (broken) and callers fall back to the previous paths.
 */
final class LiveBlur {
    static int g(String k, int d) { return Lucent.g(k, d); }
    static volatile boolean broken;
    static boolean on() { return !broken && g("aodwp_lblur", 1) == 1; }

    static final class Item {
        WeakReference<Object> key; WeakReference<View> v;
        final Matrix cm = new Matrix(), m = new Matrix(), vm = new Matrix();
        final Rect b = new Rect();
        float corner; int radius; float factor = 1f;
        SurfaceControl sc; long pn;
        // last applied (change detection)
        final float[] lv = new float[9], cv = new float[9];
        float la = -1f, lc = -1f; int lr = -1, lw = -1, lh = -1; boolean shown, mSet;
    }

    static final ArrayList<Item> LIST = new ArrayList<>();
    static final IdentityHashMap<Object, Item> BY_KEY = new IdentityHashMap<>();
    static final WeakHashMap<ViewTreeObserver, Boolean> VTOS = new WeakHashMap<>();
    static SurfaceControl.Transaction TX;
    static Method mGetSc, mSetMatrix, mBbr, mCorner, mApplyOnDraw, mCrop;
    static Field fNative;
    static boolean logged, loggedFirst;
    static final Object[] A2 = new Object[2], A3 = new Object[3];
    static final Rect CR = new Rect();
    static final float[] CV = new float[9];
    static final Matrix TM = new Matrix();

    static final ViewTreeObserver.OnPreDrawListener PRE = new ViewTreeObserver.OnPreDrawListener() {
        @Override public boolean onPreDraw() {
            try { frame(); } catch (Throwable t) { fail("frame", t); }
            return true;
        }
    };

    static void fail(String w, Throwable t) {
        broken = true; Hook.log("lblur " + w + ": " + t);
        try { releaseAll(); } catch (Throwable ignored) {}
    }

    /**
     * Called from the glass draw code (UI thread, hardware canvas). b = surface rect in canvas coords, corner/radius in px,
     * factor = the surface's own alpha 0..1 (paint alpha; ancestor alpha is added every frame). Returns true when the live
     * layer is (or will be, from this frame) behind the surface: the caller then draws only its tint/rim, no blur.
     */
    static boolean track(Object key, View v, Canvas cv, Rect b, float corner, int radius, float factor) {
        if (!on() || key == null || v == null || cv == null || !cv.isHardwareAccelerated() || !Lucent.live()) return false;
        if (b.width() <= 0 || b.height() <= 0) return false;
        try {
            Item it = BY_KEY.get(key);
            if (it == null) {
                if (LIST.size() >= Math.max(1, g("aodwp_lblur_max", 24))) return false;
                it = new Item(); it.key = new WeakReference<>(key); it.v = new WeakReference<>(v);
                BY_KEY.put(key, it); LIST.add(it);
            } else if (it.v.get() != v) { release(it); it.v = new WeakReference<>(v); }
            cv.getMatrix(TM);                  // recording matrix relative to the view's render node
            // sanity: a drawable recorded into some other canvas (drag preview, snapshot) has a matrix far off the view: skip it
            TM.getValues(CV);
            if (Math.abs(CV[Matrix.MTRANS_X]) > 4f * Math.max(v.getWidth(), 64) + 4f * b.width()
                    || Math.abs(CV[Matrix.MTRANS_Y]) > 4f * Math.max(v.getHeight(), 64) + 4f * b.height()) {
                if (it.sc == null) { LIST.remove(it); BY_KEY.remove(key); }
                return it.sc != null;
            }
            it.cm.set(TM);
            it.b.set(b); it.corner = corner; it.radius = radius; it.factor = factor;
            ViewTreeObserver o = v.getViewTreeObserver();
            if (o.isAlive() && !VTOS.containsKey(o)) { o.addOnPreDrawListener(PRE); VTOS.put(o, Boolean.TRUE); }
            boolean ok = update(it, true);
            if (!loggedFirst) { loggedFirst = true; Hook.log("lblur first item ok=" + ok + " b=" + b.toShortString() + " r=" + radius + " cm=" + it.cm.toShortString()); }
            return ok;
        } catch (Throwable t) { fail("track", t); return false; }
    }

    /** Every traversal: refresh every item, drop dead ones. */
    static void frame() throws Throwable {
        for (int i = LIST.size() - 1; i >= 0; i--) {
            Item it = LIST.get(i);
            Object k = it.key.get();
            View v = it.v.get();
            boolean dead = k == null || v == null || !v.isAttachedToWindow()
                    || (k instanceof Drawable && !(k instanceof BigGlass.Key) && ((Drawable) k).getCallback() == null);
            if (dead) { release(it); LIST.remove(i); if (k != null) BY_KEY.remove(k); else purgeKeys(); continue; }
            update(it, false);
        }
    }
    static void purgeKeys() {
        try { java.util.Iterator<java.util.Map.Entry<Object, Item>> e = BY_KEY.entrySet().iterator();
            while (e.hasNext()) if (!LIST.contains(e.next().getValue())) e.remove(); } catch (Throwable ignored) {}
    }

    /** Recompute transform + alpha, create / reparent the layer, push what changed. */
    static boolean update(Item it, boolean fromDraw) throws Throwable {
        View v = it.v.get();
        if (v == null) return false;
        Object vri = HyperGlass.vriOf(v);
        if (vri == null) { hide(it, null); return false; }
        if (mGetSc == null) mGetSc = vri.getClass().getMethod("getSurfaceControl");
        SurfaceControl parent = (SurfaceControl) mGetSc.invoke(vri);
        if (parent == null || !parent.isValid()) return false;   // window surface gone (stopped): reparented when it is back
        if (TX == null) TX = new SurfaceControl.Transaction();
        long pn = nativeOf(parent);
        if (it.sc == null || !it.sc.isValid()) {
            it.sc = make(parent); it.pn = pn;
            it.la = -1f; it.lc = -1f; it.lr = -1; it.lw = -1; it.lh = -1; it.shown = false; it.mSet = false;
            TX.setLayer(it.sc, -10);
        } else if (pn != it.pn) { TX.reparent(it.sc, parent); it.pn = pn; it.shown = false; }

        // transform: drawable rect -> canvas (cm) -> view -> ... -> window; alpha = product along the way
        it.m.setTranslate(it.b.left, it.b.top);
        it.m.postConcat(it.cm);
        float a = it.factor;
        View x = v;
        for (int i = 0; i < 64; i++) {
            if (x.getVisibility() != View.VISIBLE) { a = 0f; break; }
            a *= x.getAlpha();
            Matrix xm = x.getMatrix();
            if (!xm.isIdentity()) it.m.postConcat(xm);
            it.m.postTranslate(x.getLeft(), x.getTop());
            ViewParent p = x.getParent();
            if (!(p instanceof View)) break;
            View pv = (View) p;
            it.m.postTranslate(-pv.getScrollX(), -pv.getScrollY());
            x = pv;
        }
        if (!Lucent.live()) a = 0f;
        if (a < 0.004f) { hide(it, vri); return true; }

        boolean ch = false;
        int w = it.b.width(), h = it.b.height();
        it.m.getValues(it.cv);
        if (!it.mSet || !java.util.Arrays.equals(it.cv, it.lv)) {
            if (mSetMatrix == null) mSetMatrix = SurfaceControl.Transaction.class.getMethod("setMatrix", SurfaceControl.class, Matrix.class, float[].class);
            it.vm.set(it.m);
            A3[0] = it.sc; A3[1] = it.vm; A3[2] = it.lv;    // fills lv with the matrix values (= cv): change key for next time
            mSetMatrix.invoke(TX, A3);
            A3[0] = null; A3[1] = null; A3[2] = null;
            System.arraycopy(it.cv, 0, it.lv, 0, 9);
            it.mSet = true; ch = true;
        }
        if (w != it.lw || h != it.lh) {
            CR.set(0, 0, w, h);
            if (mCrop == null) mCrop = SurfaceControl.Transaction.class.getMethod("setCrop", SurfaceControl.class, Rect.class);
            A2[0] = it.sc; A2[1] = CR; mCrop.invoke(TX, A2); A2[0] = null; A2[1] = null;
            it.lw = w; it.lh = h; ch = true;
        }
        float c = Math.min(it.corner, Math.min(w, h) / 2f);
        if (c != it.lc) {
            if (mCorner == null) mCorner = SurfaceControl.Transaction.class.getMethod("setCornerRadius", SurfaceControl.class, float.class);
            A2[0] = it.sc; A2[1] = c; mCorner.invoke(TX, A2); A2[0] = null; A2[1] = null;
            it.lc = c; ch = true;
        }
        if (it.radius != it.lr) {
            if (mBbr == null) mBbr = SurfaceControl.Transaction.class.getMethod("setBackgroundBlurRadius", SurfaceControl.class, int.class);
            A2[0] = it.sc; A2[1] = HyperGlass.boxed(it.radius); mBbr.invoke(TX, A2); A2[0] = null; A2[1] = null;
            it.lr = it.radius; ch = true;
        }
        if (Math.abs(a - it.la) > 0.002f) { TX.setAlpha(it.sc, Math.min(1f, a)); it.la = a; ch = true; }
        if (!it.shown) { TX.setVisibility(it.sc, true); it.shown = true; ch = true; }
        if (ch) push(vri);
        return true;
    }

    static void hide(Item it, Object vri) throws Throwable {
        if (it.sc == null || !it.shown || !it.sc.isValid()) return;
        if (TX == null) TX = new SurfaceControl.Transaction();
        TX.setVisibility(it.sc, false); it.shown = false; it.la = -1f;
        if (vri != null) push(vri); else TX.apply();
    }

    /** Merge TX into the window's next drawn frame (same frame as the view content); plain apply if that is not possible. */
    static void push(Object vri) throws Throwable {
        boolean merged = false;
        try {
            if (mApplyOnDraw == null) mApplyOnDraw = vri.getClass().getMethod("applyTransactionOnDraw", SurfaceControl.Transaction.class);
            Object r = mApplyOnDraw.invoke(vri, TX);
            merged = true;
            if (!logged) { logged = true; Hook.log("lblur synced=" + r); }
        } catch (Throwable t) { if (!logged) { logged = true; Hook.log("lblur no applyTransactionOnDraw: " + t); } }
        if (!merged) TX.apply();
        // applyTransactionOnDraw merges (and so empties) TX; the object stays reusable
    }

    static SurfaceControl make(SurfaceControl parent) throws Throwable {
        Object b = new SurfaceControl.Builder();
        de.robv.android.xposed.XposedHelpers.callMethod(b, "setName", "aodwp-glass");
        de.robv.android.xposed.XposedHelpers.callMethod(b, "setParent", parent);
        de.robv.android.xposed.XposedHelpers.callMethod(b, "setEffectLayer");
        try { de.robv.android.xposed.XposedHelpers.callMethod(b, "setCallsite", "aodwp-glass"); } catch (Throwable ignored) {}
        return (SurfaceControl) de.robv.android.xposed.XposedHelpers.callMethod(b, "build");
    }

    static long nativeOf(SurfaceControl s) {
        try {
            if (fNative == null) { fNative = SurfaceControl.class.getDeclaredField("mNativeObject"); fNative.setAccessible(true); }
            return fNative.getLong(s);
        } catch (Throwable t) { return 0L; }
    }

    static void release(Item it) {
        SurfaceControl s = it.sc; it.sc = null; it.shown = false;
        if (s == null) return;
        try {
            SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            if (s.isValid()) t.reparent(s, null);
            t.apply();
            s.release();
        } catch (Throwable ignored) {}
    }

    /** The surface is drawn another way now (ShaderGlass): remove its layer. */
    static void drop(Object key) {
        try { Item it = BY_KEY.remove(key); if (it != null) { release(it); LIST.remove(it); } } catch (Throwable ignored) {}
    }

    static void releaseAll() {
        for (Item it : LIST) release(it);
        LIST.clear(); BY_KEY.clear();
    }
}
