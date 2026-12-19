package com.adrien.aodwallpaper2;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.os.UserHandle;
import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * HyperOS 3 style "glass tile" icons for the Nothing launcher (com.nothing.launcher, Launcher3 fork).
 *
 * Hook: com.android.launcher3.icons.FastBitmapDrawable.draw(Canvas) (class + method names are NOT obfuscated
 * in this build; verified in decompiled sources). The drawable's callback is the BubbleTextView
 * (compound drawable top), whose protected field mDisplay tells where it lives
 * (0 workspace/hotseat, 2 folder, 5 taskbar, 1 all-apps ...).
 * Per draw (one blur drawable per FastBitmapDrawable, cached):
 *   1. live BackgroundBlurDrawable (rounded rect, 25dp, #33ffffff)    [fallback: translucent plate]
 *   2. specular top highlight gradient
 *   3. hairline inner stroke (white, brighter at top)
 *   4. mode 1: white monochrome glyph (skip original draw)  /  mode 0: original icon scaled down on the plate
 * Everything is wrapped in try/catch and falls back to the stock draw.
 */
class HyperIcons {
    static final String TAG = "hicons: ";

    // ---- settings (Settings.Global), re-read at most once a second ----
    static volatile int sOn = 1, sMode = 1, sBlur = 1, sApps = 0, sSize = 92, sGlyph = 58, sRadius = 30,
            sBlurDp = 25, sPlateA = 0x33, sHiA = 0x59, sStrokeA = 0x99, sGlyphA = 242, sFg = 1, sShadow = 1,
            sIcon0 = 74, sTint = -1, sCos = 1, sFill = 60, sTileCol = -1, sTileBlur = 0, sMat = 0;
    static long sLast;

    static void refreshPrefs() {
        long now = SystemClock.uptimeMillis();
        if (now - sLast < 1000 && sLast != 0) return;
        sLast = now;
        sOn = Lucent.g("aodwp_hicons", 1);
        sMode = Lucent.g("aodwp_hicons_mode", 1);          // 0 plate+colour icon, 1 plate+white glyph
        sBlur = Lucent.g("aodwp_hicons_blur", 1);          // 1 live blur, 0 translucent plate only
        sApps = Lucent.g("aodwp_hicons_apps", 0);          // 1 also apply to all-apps/search/prediction
        sSize = Lucent.g("aodwp_hicons_size", 92);         // plate size, % of icon bounds (stock icon = 92)
        sGlyph = Lucent.g("aodwp_hicons_glyph", 58);       // glyph size, % of plate
        sRadius = Lucent.g("aodwp_hicons_radius", 30);     // corner radius, % of plate size
        sBlurDp = Lucent.g("aodwp_hicons_blur_dp", 25);
        sPlateA = Lucent.g("aodwp_hicons_plate_alpha", 0x33);   // 0..255 tint over the blur
        sHiA = Lucent.g("aodwp_hicons_hl_alpha", 0x59);         // specular highlight peak alpha
        sStrokeA = Lucent.g("aodwp_hicons_stroke_alpha", 0x99); // stroke peak (top) alpha
        sGlyphA = Lucent.g("aodwp_hicons_glyph_alpha", 242);
        sFg = Lucent.g("aodwp_hicons_fg", 1);              // 1 keep colour of foreground when no monochrome layer
        sShadow = Lucent.g("aodwp_hicons_shadow", 1);      // faint glyph shadow
        sIcon0 = Lucent.g("aodwp_hicons_icon0", 74);       // mode 0: icon size inside plate, % of plate
        sCos = Lucent.g("aodwp_cos_icons", 1);           // 1 ColorOS 17 frosted light tile + dark glyph
        sTint = Tone.icon(sCos == 1);                      // -1 stock, else ARGB glyph tint (picked or wallpaper tone)
        sFill = Lucent.g("aodwp_cos_icon_fill", 60);       // read here once a second, not on every icon draw
        sTileCol = Tone.tile();                            // v82: -1 stock frosted white, else ARGB tile colour
        sTileBlur = Math.max(0, Math.min(100, Lucent.g("aodwp_cos_tile_blur", 0)));   // v82: 0 opaque tile, up to 100 = see-through over a strong blur
        sMat = Mat.sig(Mat.TILE);                          // v89: tile material (baked into the tile bitmaps)
        try { Mat.prewarm(Mat.TILE, Mat.FOLD); } catch (Throwable t) { err("mat", t); }
    }

    /**
     * v68: the launch/return flyer (FloatingIconView) gets a TileDrawable that draws the very same cached tile bitmap as the
     * home icon (no bitmap is composed or allocated at launch time). Below ~1x it draws the 1:1 tile (pixel identical to
     * the home icon), above that a 2x pre-rendered copy so the tile and glyph stay sharp while it grows.
     * Returns null (stock icon) only when no tile exists yet and none can be made.
     */
    static Drawable floatDrawable(View v, Method gIcon) throws Throwable {
        if (v == null || sOn != 1 || sCos != 1) return null;
        if (fDisplay == null || !fDisplay.getDeclaringClass().isInstance(v)) return null;
        Object ic = gIcon.invoke(v);
        if (!(ic instanceof Drawable)) return null;
        Drawable d = (Drawable) ic;
        Entry e = E.get(d);
        if (e == null) return null;
        Rect b = d.getBounds();
        int w = b.width(), h = b.height();
        if (w <= 0 || h <= 0) { w = e.bw; h = e.bh; }
        if (w <= 0 || h <= 0) return null;
        Tile t = e.tile;
        int sg = sig();
        if (t == null || e.cosFor == null || e.cosFor != e.glyph || e.cosSig != sg) {
            Bitmap g = e.glyph;
            if (g == null) return null;
            t = tileFor(g, tileS(Math.min(w, h)), sg, true);     // rare: never drawn yet -> composed here once
        }
        return t == null ? null : new TileDrawable(t, w, h);
    }
    static java.util.function.Supplier<Drawable> supplier(final Drawable fd) {
        return new java.util.function.Supplier<Drawable>() {
            public Drawable get() { return fd.getConstantState() != null ? fd.getConstantState().newDrawable() : fd; }
        };
    }

    /** A composed tile (+shadow pad) at one size; hi = same tile rendered at 2x (async, LRU bounded). */
    static final class Tile {
        final Bitmap lo; final int s, pad;
        volatile Bitmap hi; volatile boolean hiAsked;
        Tile(Bitmap lo, int s, int pad) { this.lo = lo; this.s = s; this.pad = pad; }
    }

    /** Draws a Tile scaled with its bounds (bw x bh = the home icon bounds the tile was made for). Zero allocation per frame. */
    static final class TileDrawable extends Drawable {
        final Tile t; final int bw, bh;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        final RectF dst = new RectF();
        int alpha = 255;
        final RectF CRF = new RectF();
        final Paint FBF = new Paint(Paint.ANTI_ALIAS_FLAG);
        TileDrawable(Tile t, int bw, int bh) { this.t = t; this.bw = bw; this.bh = bh; }
        @Override public void draw(Canvas c) {
            try {
                Rect b = getBounds();
                if (b.isEmpty()) return;
                float kx = b.width() / (float) bw, ky = b.height() / (float) bh;
                Bitmap src = t.lo;
                if (Math.max(kx, ky) > 1.02f) { Bitmap hi = t.hi; if (hi != null) src = hi; }
                float dw = t.lo.getWidth() * kx, dh = t.lo.getHeight() * ky, cx = b.exactCenterX(), cy = b.exactCenterY();
                dst.set(cx - dw / 2f, cy - dh / 2f, cx + dw / 2f, cy + dh / 2f);
                if (bodyA() < 255) {                          // v82: see-through tile while it flies: keep it solid
                    float hs = t.s * kx / 2f, rr = t.s * kx * (sRadius / 100f);
                    CRF.set(cx - hs, cy - hs, cx + hs, cy + hs);
                    FBF.setColor(sTileCol == -1 ? 0xffe9eaee : (sTileCol | 0xff000000));
                    FBF.setAlpha(((255 - bodyA()) * alpha) / 255);
                    c.drawRoundRect(CRF, rr, rr, FBF);
                }
                p.setAlpha(alpha);
                c.drawBitmap(src, null, dst, p);
            } catch (Throwable ignored) {}
        }
        @Override public void setAlpha(int a) { alpha = a; invalidateSelf(); }
        @Override public int getAlpha() { return alpha; }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) { p.setColorFilter(cf); invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Override public ConstantState getConstantState() {
            return new ConstantState() {
                @Override public Drawable newDrawable() { return new TileDrawable(t, bw, bh); }
                @Override public int getChangingConfigurations() { return 0; }
            };
        }
    }

    static int sig() { return ((((sRadius * 31 + sGlyph) * 31 + sTint) * 31 + sTileCol) * 31 + bodyA()) * 31 + sMat; }
    /** v82: tile body opacity (255 = opaque, as before); lower once the frosted blur is on so the blur shows. */
    static int bodyA() { return sTileBlur <= 0 ? 255 : 255 - Math.round(sTileBlur * 1.5f); }
    static int tileS(int minBound) { float half = minBound * (sSize / 100f) * 0.5f; return Math.max(8, Math.round(half * 2f)); }

    static final WeakHashMap<Bitmap, java.util.ArrayList<Tile>> TILES = new WeakHashMap<>();   // glyph -> its tiles (few sizes)
    static final java.util.LinkedHashMap<Tile, Boolean> HI = new java.util.LinkedHashMap<Tile, Boolean>(64, 0.75f, false) {
        @Override protected boolean removeEldestEntry(Map.Entry<Tile, Boolean> eldest) {
            if (size() > 40) { eldest.getKey().hi = null; eldest.getKey().hiAsked = false; return true; }
            return false;
        }
    };

    /** The tile of glyph g at size s: shared by every icon (home, folder, overlay, flyer) with that glyph and size. */
    static Tile tileFor(Bitmap g, int s, int sg, boolean wantHi) {
        Tile t = null;
        synchronized (TILES) {
            java.util.ArrayList<Tile> l = TILES.get(g);
            if (l != null) for (int i = 0; i < l.size(); i++) { Tile x = l.get(i); if (x.s == s && sigOf(x) == sg) { t = x; break; } }
        }
        if (t == null) {
            int pad = Math.max(2, Math.round(s * 0.07f));
            Bitmap lo = composeCos(g, s, pad, 1f);
            if (lo == null) return null;
            t = new Tile(lo, s, pad);
            SIG.put(t, sg);
            synchronized (TILES) {
                java.util.ArrayList<Tile> l = TILES.get(g);
                if (l == null) { l = new java.util.ArrayList<>(); TILES.put(g, l); }
                if (l.size() >= 4) l.remove(0);
                l.add(t);
            }
        }
        if (wantHi && !t.hiAsked && s <= 260) { t.hiAsked = true; hiAsync(t, g); }
        return t;
    }
    static final java.util.Map<Tile, Integer> SIG = java.util.Collections.synchronizedMap(new WeakHashMap<Tile, Integer>());
    static int sigOf(Tile t) { Integer i = SIG.get(t); return i == null ? 0 : i; }

    static void hiAsync(final Tile t, final Bitmap g) {
        EX.execute(new Runnable() { public void run() {
            try {
                Bitmap hi = composeCos(g, t.s * 2, t.pad * 2, 2f);
                if (hi == null) return;
                synchronized (HI) { HI.put(t, Boolean.TRUE); }
                t.hi = hi;
            } catch (Throwable x) { err("hi", x); }
        }});
    }

    // ---- pre-warm: glyph + tile for an item before it is ever drawn / animated ----
    static final java.util.HashSet<String> INFLIGHT = new java.util.HashSet<>();
    static Field fIconSizeF; static boolean iconSizeTried;
    /** Loads the glyph of item tag and renders its tile for icons of boundsPx (0 = glyph only) in the background. */
    static void warm(Object tag, int boundsPx) {
        try {
            if (sOn != 1 || sCos != 1 || tag == null) return;
            final String key = keyOf(tag, sFill);
            if (key == null) return;
            final ComponentName cn = kcn; final UserHandle user = kuser;
            final int s = boundsPx > 0 ? tileS(boundsPx) : 0, sg = sig();
            Object[] hit;
            synchronized (CACHE) { hit = CACHE.get(key); }
            if (hit != null && (hit[0] == NONE || s == 0)) return;
            final String fk = key + "/" + s;
            synchronized (INFLIGHT) { if (!INFLIGHT.add(fk)) return; }
            EX.execute(new Runnable() { public void run() {
                try {
                    Object[] r;
                    synchronized (CACHE) { r = CACHE.get(key); }
                    if (r == null) {
                        r = new Object[]{NONE, Boolean.FALSE};
                        Context c = Lucent.ctx();
                        if (c != null) { Object[] x = loadGlyphCos(c, cn, user); if (x != null) r = x; }
                        synchronized (CACHE) { CACHE.put(key, r); }
                    }
                    if (r[0] != NONE && s > 0) tileFor((Bitmap) r[0], s, sg, true);
                } catch (Throwable t) { err("warm", t); }
                finally { synchronized (INFLIGHT) { INFLIGHT.remove(fk); } }
            }});
        } catch (Throwable t) { err("warm0", t); }
    }

    // ---- reflection ----
    static Field fDisplay;
    static Method mTarget, mGetBadge, mGetScale;
    static Field fUser;
    static boolean reflReady, reflBad;
    static Method mRadius, mCorner, mColor;

    static final class Entry {
        Drawable blur;
        Object tag;
        volatile Bitmap glyph; // 160x160 ARGB, white alpha mask (mono) or colour
        boolean mono;
        volatile boolean pending, failed;
        int fill = -1;
        int save;              // saveCount when mode-0 scaling is active
        float lastH = -1;
        Tile tile;             // composed ColorOS tile (shared, see tileFor)
        int cosS, cosSig, bw, bh;
        Bitmap cosFor;         // glyph the tile was taken for
    }
    static final WeakHashMap<Drawable, Entry> E = new WeakHashMap<>();
        // key -> {Bitmap, Boolean mono}. LRU-bounded (a 160px glyph is 100 KB): entries in use are also held by their Entry.
    static final java.util.LinkedHashMap<String, Object[]> CACHE = new java.util.LinkedHashMap<String, Object[]>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Object[]> eldest) { return size() > 200; }
    };
    static final Object NONE = new Object();
    static final ExecutorService EX = Executors.newSingleThreadExecutor();

    // ---- shared paints (UI thread only) ----
    static final Paint P = new Paint(Paint.ANTI_ALIAS_FLAG);
    static final Paint PH = new Paint(Paint.ANTI_ALIAS_FLAG);    // highlight
    static final Paint PS = new Paint(Paint.ANTI_ALIAS_FLAG);    // stroke
    static final Paint PG = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    static final Matrix M = new Matrix();
    static final RectF R = new RectF();
    static LinearGradient hlShader, strokeShader;
    static int hlA = -1, stA = -1;
    static float density = 0;
    static final PorterDuffColorFilter SHADOWF = new PorterDuffColorFilter(0x40000000, PorterDuff.Mode.SRC_IN);
    static PorterDuffColorFilter tintF;
    static int tintFor = -2;

    static void install(ClassLoader cl) {
        try {
            Class<?> fb = XposedHelpers.findClassIfExists("com.android.launcher3.icons.FastBitmapDrawable", cl);
            Class<?> btv = XposedHelpers.findClassIfExists("com.android.launcher3.BubbleTextView", cl);
            if (fb == null || btv == null) { Hook.log(TAG + "classes missing fb=" + fb + " btv=" + btv); return; }
            try { fDisplay = btv.getDeclaredField("mDisplay"); fDisplay.setAccessible(true); }
            catch (Throwable t) { Hook.log(TAG + "no mDisplay: " + t); }
            try { mGetScale = fb.getMethod("getAnimatedScale"); } catch (Throwable t) { Hook.log(TAG + "no getAnimatedScale"); }
            try { mGetBadge = fb.getMethod("getBadge"); } catch (Throwable t) { Hook.log(TAG + "no getBadge"); }
            XposedBridge.hookMethod(fb.getDeclaredMethod("draw", Canvas.class), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try { before(p); } catch (Throwable t) { err("before", t); }
                }
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try { after(p); } catch (Throwable t) { err("after", t); }
                }
            });
            Hook.log(TAG + "hook ok (FastBitmapDrawable.draw)");
            // v63: the app open/close animation draws its own copy of the icon (FloatingIconView) -> use our tile there too
            try {
                final Class<?> fiv = XposedHelpers.findClassIfExists("com.android.launcher3.views.FloatingIconView", cl);
                if (fiv != null) {
                    final Field fOrig = fiv.getDeclaredField("mOriginalIcon"); fOrig.setAccessible(true);
                    final Method gIcon = btv.getMethod("getIcon");
                    XposedBridge.hookAllMethods(fiv, "setIcon", new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                if (p.args.length < 3) return;
                                Drawable fd = floatDrawable((View) fOrig.get(p.thisObject), gIcon);
                                if (fd == null) return;
                                p.args[0] = fd; p.args[1] = null; p.args[2] = supplier(fd);
                            } catch (Throwable t) { err("float", t); }
                        }
                    });
                    XposedBridge.hookAllMethods(fiv, "setOriginalDrawableBackground", new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                if (p.args.length < 1 || p.args[0] == null) return;
                                Drawable fd = floatDrawable((View) fOrig.get(p.thisObject), gIcon);
                                if (fd != null) p.args[0] = supplier(fd);
                            } catch (Throwable t) { err("floatbg", t); }
                        }
                    });
                    // v68 safety net: whatever the launch/return race does, a home icon the stock code hid for a flyer is shown again
                    // shortly after its last flyer is recycled (rapid open -> home -> open, folder children, cancelled animations).
                    try {
                        Class<?> comp = XposedHelpers.findClassIfExists("com.android.launcher3.views.FloatingIconViewCompanion", cl);
                        if (comp != null) { try { mSetProps = comp.getDeclaredMethod("setPropertiesVisible", View.class, boolean.class); mSetProps.setAccessible(true); } catch (Throwable ignored) {} }
                        fVis = CosFolder.field(btv, "mIsIconVisible");
                        fOrigIcon = fOrig;
                        XposedBridge.hookAllMethods(fiv, "getFloatingIconView", new XC_MethodHook() {
                            @Override protected void afterHookedMethod(MethodHookParam p) {
                                try { Object r = p.getResult(); if (r != null) ACT.put(r, Boolean.TRUE); } catch (Throwable t) { err("act", t); }
                            }
                        });
                        XposedBridge.hookAllMethods(fiv, "recycle", new XC_MethodHook() {
                            @Override protected void beforeHookedMethod(MethodHookParam p) {
                                try {
                                    Object o = fOrigIcon.get(p.thisObject);
                                    ACT.remove(p.thisObject);
                                    if (o instanceof View && o.getClass() != null) {
                                        View ov = (View) o;
                                        ov.postDelayed(new Restore(ov), 140);
                                    }
                                } catch (Throwable t) { err("recycle", t); }
                            }
                        });
                    } catch (Throwable t) { Hook.log(TAG + "safety net: " + t); }
                    Hook.log(TAG + "floating icon hook ok");
                }
                // pre-warm the glyph (and tile) as soon as a launcher icon is bound to its item
                try {
                    try { fIconSizeF = CosFolder.field(btv, "mIconSize"); } catch (Throwable ignored) {}
                    XposedBridge.hookAllMethods(btv, "applyIconAndLabel", new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                if (sOn != 1 || sCos != 1 || p.args.length != 1 || fDisplay == null) return;
                                View v = (View) p.thisObject;
                                if (!displayOk(fDisplay.getInt(v))) return;
                                int sz = fIconSizeF == null ? 0 : fIconSizeF.getInt(v);
                                warm(v.getTag(), sz);
                            } catch (Throwable t) { err("warmhook", t); }
                        }
                    });
                } catch (Throwable t) { Hook.log(TAG + "warm hook: " + t); }
            } catch (Throwable t) { Hook.log(TAG + "floating icon: " + t); }
        } catch (Throwable t) { Hook.log(TAG + "install: " + t); }
    }

    // ---- flyer bookkeeping / visibility safety net ----
    static final WeakHashMap<Object, Boolean> ACT = new WeakHashMap<>();   // live FloatingIconViews
    static Method mSetProps; static Field fVis, fOrigIcon;

    static final class Restore implements Runnable {
        final WeakReference<View> vr;
        Restore(View v) { vr = new WeakReference<>(v); }
        @Override public void run() {
            try {
                View v = vr.get();
                if (v == null || !v.isAttachedToWindow() || fVis == null || !fVis.getDeclaringClass().isInstance(v)) return;
                for (Object f : ACT.keySet()) { if (f != null && fOrigIcon.get(f) == v) return; }   // a flyer still owns it
                if (fVis.getBoolean(v)) return;                                                        // already visible
                if (mSetProps != null) mSetProps.invoke(null, v, Boolean.TRUE);
                else v.getClass().getMethod("setIconVisible", boolean.class).invoke(v, Boolean.TRUE);
                v.invalidate();
                Hook.log(TAG + "restored hidden icon");
            } catch (Throwable t) { err("restore", t); }
        }
    }

    static int errs;
    static void err(String w, Throwable t) { if (errs++ < 6) Hook.log(TAG + w + ": " + t); }

    // Which display types get glass.
    static boolean displayOk(int d) {
        if (d == 0 || d == 2 || d == 5) return true;            // workspace/hotseat, folder, taskbar
        return sApps == 1 && (d == 1 || d == 8 || d == 6 || d == 9 || d == 7);
    }

    static void before(XC_MethodHook.MethodHookParam p) throws Throwable {
        Drawable self = (Drawable) p.thisObject;
        sPend = null;
        refreshPrefs();
        if (sOn != 1) return;
        Canvas cv = (Canvas) p.args[0];
        Object cb = self.getCallback();
        if (!(cb instanceof View)) return;
        View v = (View) cb;
        if (fDisplay == null || !fDisplay.getDeclaringClass().isInstance(v)) return;   // only real BubbleTextViews
        if (!displayOk(fDisplay.getInt(v))) return;
        Rect b = self.getBounds();
        if (b.isEmpty()) return;
        if (density == 0) density = v.getResources().getDisplayMetrics().density;
        Entry e = E.get(self);
        if (e == null) { e = new Entry(); E.put(self, e); }
        e.save = 0; e.bw = b.width(); e.bh = b.height();

        // scale animation (press) handled by the stock draw: replicate
        float sc = 1f;
        if (mGetScale != null) { try { sc = (Float) mGetScale.invoke(self); } catch (Throwable ignored) {} }
        int a = self.getAlpha();
        int sv = cv.save();
        if (sc != 1f) cv.scale(sc, sc, b.exactCenterX(), b.exactCenterY());

        float cx = b.exactCenterX(), cy = b.exactCenterY();
        float half = Math.min(b.width(), b.height()) * (sSize / 100f) * 0.5f;
        R.set(cx - half, cy - half, cx + half, cy + half);
        float rad = half * 2f * (sRadius / 100f);

        if (sCos == 1) {
            Bitmap cg = glyphFor(e, v);
            if (cg != null) {
                if (drawCos(self, cv, v, e, cg, half, cx, cy, a)) {
                    drawBadge(self, cv);
                    cv.restoreToCount(sv);
                    p.setResult(null);
                    return;
                }
            }
        }
        // glyph request (mode 1 only)
        Bitmap glyph = null;
        if (sMode == 1 && sCos != 1) glyph = glyphFor(e, v);

        drawPlate(cv, v, e, a, rad);

        if (sMode == 1 && glyph != null) {
            drawGlyph(cv, e, glyph, a);
            drawBadge(self, cv);
            cv.restoreToCount(sv);
            p.setResult(null);          // skip stock icon (and its shadow layer)
            return;
        }
        // mode 0, or glyph not (yet) available: original icon, shrunk onto the plate
        float k = (sIcon0 / 100f) * (half * 2f) / (Math.min(b.width(), b.height()) * 0.92f);
        cv.scale(k, k, cx, cy);
        e.save = sv;                    // restored in after()
        sPend = e;
    }

    static Entry sPend;                 // entry whose canvas save must be restored in after() (UI thread only)

    static void after(XC_MethodHook.MethodHookParam p) {
        Entry e = sPend;
        if (e == null) return;          // the common case (tile drawn, stock draw skipped): no map lookup
        sPend = null;
        if (e.save == 0) return;
        ((Canvas) p.args[0]).restoreToCount(e.save);
        e.save = 0;
    }

    static void drawBadge(Drawable self, Canvas cv) {
        try {
            if (mGetBadge == null) return;
            Drawable bd = (Drawable) mGetBadge.invoke(self);
            if (bd != null) bd.draw(cv);
        } catch (Throwable ignored) {}
    }

    // ---- plate: blur + tint, highlight, stroke ----
    static void drawPlate(Canvas cv, View v, Entry e, int alpha, float rad) {
        float w = R.width(), h = R.height();
        boolean blurred = false;
        if (sBlur == 1 && cv.isHardwareAccelerated()) {
            try {
                Drawable bl = blurFor(e, v);
                if (bl != null) {
                    bl.setBounds((int) Math.floor(R.left), (int) Math.floor(R.top), (int) Math.ceil(R.right), (int) Math.ceil(R.bottom));
                    mRadius.invoke(bl, (int) (sBlurDp * density));
                    mCorner.invoke(bl, rad);
                    mColor.invoke(bl, (sPlateA << 24) | 0xffffff);
                    bl.setAlpha(alpha);
                    bl.draw(cv);
                    blurred = true;
                }
            } catch (Throwable t) { err("blur", t); e.blur = null; }
        }
        if (!blurred) {                                        // translucent fallback (no blur)
            P.setShader(null);
            P.setStyle(Paint.Style.FILL);
            P.setColor(0xffffff | (Math.min(255, sPlateA + 0x14) << 24));
            P.setAlpha(Math.min(255, (P.getAlpha() * alpha) / 255));
            cv.drawRoundRect(R, rad, rad, P);
        }
        // specular highlight: white peak at the top fading out by ~45% of the height
        if (hlShader == null || hlA != sHiA) {
            hlA = sHiA;
            hlShader = new LinearGradient(0, 0, 0, 1,
                new int[]{(sHiA << 24) | 0xffffff, ((sHiA / 4) << 24) | 0xffffff, 0x00ffffff},
                new float[]{0f, 0.22f, 0.5f}, Shader.TileMode.CLAMP);
        }
        M.setScale(1f, h); M.postTranslate(0, R.top);
        hlShader.setLocalMatrix(M);
        PH.setShader(hlShader); PH.setStyle(Paint.Style.FILL); PH.setAlpha(alpha);
        cv.drawRoundRect(R, rad, rad, PH);
        // hairline inner stroke: bright at top, ~25% mid, faint at bottom
        float sw = Math.max(1f, density * 0.75f);
        if (strokeShader == null || stA != sStrokeA) {
            stA = sStrokeA;
            strokeShader = new LinearGradient(0, 0, 0, 1,
                new int[]{(sStrokeA << 24) | 0xffffff, 0x40ffffff, 0x2effffff, 0x59ffffff},
                new float[]{0f, 0.35f, 0.7f, 1f}, Shader.TileMode.CLAMP);
        }
        M.setScale(1f, h); M.postTranslate(0, R.top);
        strokeShader.setLocalMatrix(M);
        PS.setShader(strokeShader); PS.setStyle(Paint.Style.STROKE); PS.setStrokeWidth(sw); PS.setAlpha(alpha);
        float in = sw * 0.5f;
        R.inset(in, in);
        cv.drawRoundRect(R, rad - in, rad - in, PS);
        R.inset(-in, -in);
    }

    static Drawable blurFor(Entry e, View v) throws Throwable {
        if (e.blur != null) return e.blur;
        Object vri = View.class.getMethod("getViewRootImpl").invoke(v);
        if (vri == null) return null;
        Drawable b = (Drawable) vri.getClass().getMethod("createBackgroundBlurDrawable").invoke(vri);
        if (mRadius == null) {
            Class<?> bc = b.getClass();
            mRadius = bc.getMethod("setBlurRadius", int.class);
            mCorner = bc.getMethod("setCornerRadius", float.class);
            mColor = bc.getMethod("setColor", int.class);
        }
        e.blur = b;
        return b;
    }

    // ---- glyph ----
    static void drawGlyph(Canvas cv, Entry e, Bitmap g, int alpha) {
        float gs = R.width() * (sGlyph / 100f);
        float cx = R.centerX(), cy = R.centerY() + R.height() * 0.005f;
        Rect dst = new Rect();   // tiny alloc; glyph draw is not the hot path (24 icons)
        dst.set(Math.round(cx - gs / 2), Math.round(cy - gs / 2), Math.round(cx + gs / 2), Math.round(cy + gs / 2));
        int ga = (sGlyphA * alpha) / 255;
        if (e.mono) {
            if (tintF == null || tintFor != sTint) {
                tintFor = sTint;
                tintF = new PorterDuffColorFilter(sTint == -1 ? 0xffffffff : sTint, PorterDuff.Mode.SRC_IN);
            }
            PG.setColorFilter(tintF);
        } else PG.setColorFilter(null);
        if (sShadow == 1 && e.mono) {
            PG.setColorFilter(SHADOWF);
            PG.setAlpha(alpha);
            float o = Math.max(1f, density);
            dst.offset(0, Math.round(o));
            cv.drawBitmap(g, null, dst, PG);
            dst.offset(0, -Math.round(o));
            PG.setColorFilter(tintF);
        }
        PG.setAlpha(ga);
        cv.drawBitmap(g, null, dst, PG);
        PG.setColorFilter(null);
    }

    /** Returns the cached glyph for the view's item, or kicks off an async load and returns null. */
    static Bitmap glyphFor(final Entry e, final View v) {
        Object tag = v.getTag();
        int fillNow = sFill;
        if (tag != e.tag || fillNow != e.fill) { e.tag = tag; e.fill = fillNow; e.glyph = null; e.tile = null; e.pending = false; e.failed = false; }
        if (e.glyph != null) return e.glyph;
        if (tag == null || e.pending || e.failed) return null;
        final String key = keyOf(tag, fillNow);
        if (key == null) return null;
        final ComponentName cn = kcn;
        final UserHandle user = kuser;
        Object[] hit;
        synchronized (CACHE) { hit = CACHE.get(key); }
        if (hit != null) {
            if (hit[0] == NONE) return null;
            e.glyph = (Bitmap) hit[0]; e.mono = (Boolean) hit[1];
            return e.glyph;
        }
        e.pending = true;
        final WeakReference<View> vr = new WeakReference<>(v);
        final boolean keepColor = sFg == 1;
        final boolean cos = sCos == 1;
        EX.execute(new Runnable() { public void run() {
            Object[] res = null;
            synchronized (CACHE) { res = CACHE.get(key); }       // a warm-up may have loaded it meanwhile: keep ONE bitmap per glyph
            if (res == null) {
                res = new Object[]{NONE, Boolean.FALSE};
                try {
                    Context c = Lucent.ctx();
                    if (c != null) {
                        Object[] r = cos ? loadGlyphCos(c, cn, user) : loadGlyph(c, cn, user, keepColor);
                        if (r != null) res = r;
                    }
                } catch (Throwable t) { err("load " + cn, t); }
                synchronized (CACHE) { CACHE.put(key, res); }
            }
            // v61: hand the result to this entry (it stayed 'pending' forever before, so the glyph never showed)
            if (res[0] != NONE) { e.mono = (Boolean) res[1]; e.glyph = (Bitmap) res[0]; }
            e.pending = false; e.failed = res[0] == NONE;
            final View vv = vr.get();
            if (vv != null) vv.postInvalidate();
        }});
        return null;
    }

    // result of keyOf (UI thread only)
    static ComponentName kcn; static UserHandle kuser;
    /** Cache key of the glyph of item tag; also leaves its component / user in kcn / kuser. Null when unknown. */
    static String keyOf(Object tag, int fillNow) {
        kcn = null; kuser = null;
        ComponentName cn; UserHandle user;
        try {
            if (!reflReady) {
                reflReady = true;
                try { mTarget = tag.getClass().getMethod("getTargetComponent"); } catch (Throwable t) { reflBad = true; Hook.log(TAG + "no getTargetComponent"); }
                try { fUser = tag.getClass().getField("user"); } catch (Throwable ignored) {}
            }
            if (reflBad || mTarget == null || !mTarget.getDeclaringClass().isInstance(tag)) return null;
            cn = (ComponentName) mTarget.invoke(tag);
            UserHandle u = null;
            if (fUser != null) { try { u = (UserHandle) fUser.get(tag); } catch (Throwable ignored) {} }
            user = u != null ? u : android.os.Process.myUserHandle();
        } catch (Throwable t) { return null; }
        if (cn == null) return null;
        kcn = cn; kuser = user;
        return cn.flattenToShortString() + "@" + user.hashCode() + (sFg == 1 ? "c" : "w") + (sCos == 1 ? "|cos" + fillNow : "");
    }

    static final int G = 160;   // glyph bitmap size (visible 72dp region of the 108dp adaptive grid)

    static Object[] loadGlyph(Context c, ComponentName cn, UserHandle user, boolean keepColor) throws Throwable {
        Drawable d = null;
        try {
            LauncherApps la = (LauncherApps) c.getSystemService(Context.LAUNCHER_APPS_SERVICE);
            LauncherActivityInfo ai = la.resolveActivity(new Intent().setComponent(cn), user);
            if (ai != null) d = ai.getIcon(0);
        } catch (Throwable ignored) {}
        if (d == null) { try { d = c.getPackageManager().getActivityIcon(cn); } catch (Throwable ignored) {} }
        if (d == null) return null;
        Bitmap out = Bitmap.createBitmap(G, G, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        boolean mono = false;
        if (d instanceof AdaptiveIconDrawable) {
            AdaptiveIconDrawable ad = (AdaptiveIconDrawable) d;
            Drawable layer = null;
            try { layer = ad.getMonochrome(); } catch (Throwable ignored) {}
            if (layer != null) mono = true; else layer = ad.getForeground();
            if (layer == null) return null;
            layer = layer.mutate();
            int full = Math.round(G * 1.5f), off = (full - G) / 2;
            layer.setBounds(-off, -off, G + off, G + off);
            if (mono || !keepColor) layer.setColorFilter(whiteFilter());
            layer.draw(cv);
            mono = mono || !keepColor;
        } else {
            int in = Math.round(G * 0.04f);
            d.setBounds(in, in, G - in, G - in);
            d.draw(cv);
            if (!keepColor) { /* full icon as white blob is useless; keep colour */ }
        }
        return new Object[]{out, mono};
    }

    static ColorMatrixColorFilter whiteFilter() {
        return new ColorMatrixColorFilter(new ColorMatrix(new float[]{
            0, 0, 0, 0, 255,
            0, 0, 0, 0, 255,
            0, 0, 0, 0, 255,
            0, 0, 0, 1, 0}));
    }

    // =====================================================================================
    // ColorOS 17 mode: light frosted glass tile + dark monochrome glyph, composed once per icon
    // =====================================================================================
    static final int COS_TILE = 0xff3a3c42;          // glyph colour (dark grey)
    static final Paint CP = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    static final RectF CR = new RectF();
    static android.content.res.AssetManager sAm;
    static HashMap<String, String> sAlias;

    static boolean drawCos(Drawable self, Canvas cv, View v, Entry e, Bitmap g, float half, float cx, float cy, int alpha) {
        int s = Math.max(8, Math.round(half * 2f));
        int sg = sig();
        if (e.tile == null || e.cosS != s || e.cosFor != g || e.cosSig != sg) {
            e.tile = tileFor(g, s, sg, true);              // shared: composed once per glyph+size (usually pre-warmed)
            e.cosS = s; e.cosFor = g; e.cosSig = sg;
        }
        Tile t = e.tile;
        if (t == null) return false;
        if (sMat != 0) Mat.watch(v);                       // v89: redraw once the material is ready
        Bitmap lo = t.lo;
        if (sTileBlur > 0) frost(cv, v, e, cx, cy, s, alpha);
        CP.setAlpha(alpha);
        cv.drawBitmap(lo, cx - lo.getWidth() / 2f, cy - lo.getHeight() / 2f, CP);
        return true;
    }

    /**
     * v82 frosted tile: a live blur of what is behind the launcher window (the wallpaper) under the see-through tile.
     * Inside folders / where no window blur is possible, an opaque backing keeps the tile solid instead.
     */
    static final Paint FB = new Paint(Paint.ANTI_ALIAS_FLAG), FT = new Paint(Paint.FILTER_BITMAP_FLAG);
    static final float[] FL = new float[9];
    static final android.graphics.Path FP = new android.graphics.Path();
    static final java.util.WeakHashMap<View, Boolean> FROSTED = new java.util.WeakHashMap<>();
    /**
     * v82 frosted tile: a pre-blurred copy of the wallpaper (WallFrost, the same as the glass folders) drawn under the
     * see-through tile, inside the icon itself - no window blur region that could be left on screen when locking.
     * Where the texture can't be mapped (open folder, folder previews) or isn't ready, a solid backing keeps the tile opaque.
     */
    static void frost(Canvas cv, View v, Entry e, float cx, float cy, int s, int alpha) {
        float h = s / 2f, rad = s * (sRadius / 100f);
        CR.set(cx - h, cy - h, cx + h, cy + h);
        boolean ok = false;
        int d = -1;
        try { d = fDisplay.getInt(v); } catch (Throwable ignored) {}
        if ((d == 0 || d == 5) && v != null) {
            try {
                if (!WallFrost.inited) WallFrost.init(v.getContext());
                else if (WallFrost.state == WallFrost.READY && WallFrost.builtIco != sTileBlur) { WallFrost.builtIco = sTileBlur; WallFrost.rebuild("tile blur"); }
                Bitmap tex = WallFrost.bmIco;
                synchronized (FROSTED) { FROSTED.put(v, Boolean.TRUE); }
                if (tex != null && WallFrost.state == WallFrost.READY) {
                    int sv = cv.save();
                    FP.rewind(); FP.addRoundRect(CR, rad, rad, android.graphics.Path.Direction.CW);
                    cv.clipPath(FP);
                    FT.setAlpha(alpha);
                    ok = WallFrost.drawTex(cv, v, FL, FT, tex);
                    cv.restoreToCount(sv);
                }
            } catch (Throwable t) { err("frost", t); }
        }
        if (!ok) {
            FB.setColor(sTileCol == -1 ? 0xffe9eaee : (sTileCol | 0xff000000));
            FB.setAlpha(((255 - bodyA()) * alpha) / 255);
            cv.drawRoundRect(CR, rad, rad, FB);
        }
    }
    /** WallFrost (re)built: redraw the frosted icons. */
    static void invalidateFrost() {
        WallFrost.MAIN.post(new Runnable() { public void run() {
            synchronized (FROSTED) { for (View v : FROSTED.keySet()) if (v != null) v.invalidate(); }
        }});
    }
    static int light(int c, float f) {
        int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
        if (f >= 1f) { r += (int) ((255 - r) * (f - 1f)); g += (int) ((255 - g) * (f - 1f)); b += (int) ((255 - b) * (f - 1f)); }
        else { r = (int) (r * f); g = (int) (g * f); b = (int) (b * f); }
        return 0xff000000 | (Math.min(255, r) << 16) | (Math.min(255, g) << 8) | Math.min(255, b);
    }

    /** Tile of size s (+pad each side for shadow). Glyph g is a white alpha mask. */
    static Bitmap composeCos(Bitmap g, int s, int pad, float mk) {
        try {
            int n = s + pad * 2;
            Bitmap out = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            float rad = s * (sRadius / 100f);
            RectF r = new RectF(pad, pad, pad + s, pad + s);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            // soft drop shadow
            p.setColor(0xff000000);
            p.setShadowLayer(s * 0.05f, 0, s * 0.025f, 0x38000000);
            c.drawRoundRect(r, rad, rad, p);
            p.clearShadowLayer();
            int ba = bodyA();
            if (ba < 255) {                                // v82: see-through body: keep only the shadow outside the tile
                p.setXfermode(new android.graphics.PorterDuffXfermode(PorterDuff.Mode.CLEAR));
                c.drawRoundRect(r, rad, rad, p);
                p.setXfermode(null);
            }
            // body: frosted white (or the picked colour), lighter top-left -> darker bottom-right
            int tc = sTileCol;
            int[] body = tc == -1 ? new int[]{0xfff9f9fb, 0xffe9eaee, 0xffd3d5db}
                                  : new int[]{light(tc, 1.07f), tc | 0xff000000, light(tc, 0.9f)};
            p.setShader(new LinearGradient(r.left, r.top, r.right, r.bottom, body, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
            p.setAlpha(ba);
            c.drawRoundRect(r, rad, rad, p);
            p.setAlpha(255);
            // soft top-left glow
            p.setShader(new android.graphics.RadialGradient(r.left + s * 0.28f, r.top + s * 0.22f, s * 0.75f,
                new int[]{0x66ffffff, 0x00ffffff}, new float[]{0f, 1f}, Shader.TileMode.CLAMP));
            c.drawRoundRect(r, rad, rad, p);
            // bottom-right inner shade
            p.setShader(new android.graphics.RadialGradient(r.right - s * 0.1f, r.bottom - s * 0.05f, s * 0.7f,
                new int[]{0x00000000, 0x1a30323a}, new float[]{0.45f, 1f}, Shader.TileMode.CLAMP));
            c.drawRoundRect(r, rad, rad, p);
            // glyph (dark grey) with a light 1px emboss underneath
            float gs = s * (sGlyph / 58f);   // glyph masks already carry their own margin (OPPO 240px frame)
            float gx = r.centerX(), gy = r.centerY();
            RectF d = new RectF(gx - gs / 2, gy - gs / 2, gx + gs / 2, gy + gs / 2);
            float off = Math.max(1f, s * 0.012f);
            Paint cg = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);   // local: may run on the worker thread
            cg.setColorFilter(new PorterDuffColorFilter(0xb0ffffff, PorterDuff.Mode.SRC_IN));
            d.offset(0, off); c.drawBitmap(g, null, d, cg); d.offset(0, -off);
            cg.setColorFilter(new PorterDuffColorFilter(sTint == -1 ? COS_TILE : sTint, PorterDuff.Mode.SRC_IN));
            c.drawBitmap(g, null, d, cg);
            // v89: the tile's material, over the glyph too (it reads as printed on it); each app gets its own patch of grain
            try {
                android.graphics.Path clip = new android.graphics.Path();
                clip.addRoundRect(r, rad, rad, android.graphics.Path.Direction.CW);
                int hsh = System.identityHashCode(g) * 0x9E3779B1;
                Mat.bake(c, clip, r, Mat.TILE, r.left - ((hsh >>> 7) & 511) * mk, r.top - ((hsh >>> 19) & 511) * mk, mk);
            } catch (Throwable t) { err("mat tile", t); }
            // thin bright rim: white top-left, fading to faint bottom-right
            p.setShader(new LinearGradient(r.left, r.top, r.right, r.bottom,
                new int[]{0xf2ffffff, 0x55ffffff, 0x70ffffff}, new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            p.setStyle(Paint.Style.STROKE);
            float sw = Math.max(1f, s * 0.014f);
            p.setStrokeWidth(sw);
            RectF ri = new RectF(r); ri.inset(sw / 2, sw / 2);
            c.drawRoundRect(ri, rad - sw / 2, rad - sw / 2, p);
            return out;
        } catch (Throwable t) { err("compose", t); return null; }
    }

    static android.content.res.AssetManager am(Context c) {
        if (sAm == null) {
            try { sAm = c.createPackageContext("com.adrien.aodwallpaper2", 0).getAssets(); }
            catch (Throwable t) { err("assets", t); }
        }
        return sAm;
    }

    static String alias(Context c, String pkg) {
        if (sAlias == null) {
            HashMap<String, String> m = new HashMap<>();
            try {
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(am(c).open("uxm_alias.txt")));
                String ln;
                while ((ln = br.readLine()) != null) { int i = ln.indexOf('='); if (i > 0) m.put(ln.substring(0, i).trim(), ln.substring(i + 1).trim()); }
                br.close();
            } catch (Throwable ignored) {}
            sAlias = m;
        }
        String a = sAlias.get(pkg);
        return a != null ? a : pkg;
    }

    /** White alpha mask, 160px. Order: OPPO uxicon monochrome asset, app monochrome layer, derived from the icon. */
    static Object[] loadGlyphCos(Context c, ComponentName cn, UserHandle user) throws Throwable {
        String pkg = cn.getPackageName();
        // 1. OPPO theme glyph
        try {
            android.content.res.AssetManager a = am(c);
            if (a != null) {
                String[] tries = new String[]{pkg, alias(c, pkg)};
                for (int k = 0; k < tries.length; k++) {
                    java.io.InputStream in = null;
                    try { in = a.open("uxm_" + tries[k] + ".png"); } catch (Throwable ignored) {}
                    if (in == null) continue;
                    Bitmap src = android.graphics.BitmapFactory.decodeStream(in);
                    in.close();
                    if (src != null) { Bitmap m = toMask(src, 1f); if (m != null) return new Object[]{m, Boolean.TRUE}; }
                }
            }
        } catch (Throwable t) { err("uxm " + pkg, t); }
        // 2/3. app icon
        Drawable d = null;
        try {
            LauncherApps la = (LauncherApps) c.getSystemService(Context.LAUNCHER_APPS_SERVICE);
            LauncherActivityInfo ai = la.resolveActivity(new Intent().setComponent(cn), user);
            if (ai != null) d = ai.getIcon(0);
        } catch (Throwable ignored) {}
        if (d == null) { try { d = c.getPackageManager().getActivityIcon(cn); } catch (Throwable ignored) {} }
        if (d == null) return null;
        Bitmap raw = Bitmap.createBitmap(G, G, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(raw);
        boolean mono = false;
        if (d instanceof AdaptiveIconDrawable) {
            AdaptiveIconDrawable ad = (AdaptiveIconDrawable) d;
            Drawable layer = null;
            try { layer = ad.getMonochrome(); } catch (Throwable ignored) {}
            if (layer != null) mono = true; else layer = ad.getForeground();
            if (layer == null) return null;
            layer = layer.mutate();
            int full = Math.round(G * 1.5f), off = (full - G) / 2;
            layer.setBounds(-off, -off, G + off, G + off);
            layer.draw(cv);
        } else {
            int in = Math.round(G * 0.04f);
            d.setBounds(in, in, G - in, G - in);
            d.draw(cv);
        }
        Bitmap m = toMask(raw, 0.56f);
        return m == null ? null : new Object[]{m, Boolean.TRUE};
    }

    /** Converts any glyph bitmap to a white alpha mask at G px. Transparent -> use alpha; opaque -> darkness/contrast. */
    static Bitmap toMask(Bitmap src, float frac) {
        Bitmap b = Bitmap.createScaledBitmap(src, G, G, true);
        int[] px = new int[G * G];
        b.getPixels(px, 0, G, 0, 0, G, G);
        int opaque = 0;
        double lsum = 0; int cnt = 0;
        for (int i = 0; i < px.length; i++) {
            int a = px[i] >>> 24;
            if (a > 240) opaque++;
            if (a > 16) { lsum += lum(px[i]); cnt++; }
        }
        if (cnt == 0) return null;
        boolean useAlpha = opaque < px.length * 0.7;
        double mean = lsum / cnt;
        // for opaque tiles (full-bleed art) the glyph is whatever differs from the dominant luminance
        for (int i = 0; i < px.length; i++) {
            int a = px[i] >>> 24;
            int v;
            if (useAlpha) v = a;
            else v = (int) Math.min(255, Math.abs(lum(px[i]) - mean) * 2.2);
            px[i] = (v << 24) | 0xffffff;
        }
        Bitmap full = Bitmap.createBitmap(G, G, Bitmap.Config.ARGB_8888);
        full.setPixels(px, 0, G, 0, 0, G, G);
        // v62: size every glyph from its visible bounds (assets carry different built-in margins): the longer side
        // becomes aodwp_cos_icon_fill % of the tile (reference Find X10 home: ~60%)
        int x0 = G, y0 = G, x1 = -1, y1 = -1;
        for (int y = 0; y < G; y++) for (int x = 0; x < G; x++) {
            if ((px[y * G + x] >>> 24) > 40) { if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y; }
        }
        if (x1 < x0 || y1 < y0) return null;
        float bw = x1 - x0 + 1, bh = y1 - y0 + 1;
        float fill = Math.max(20, Math.min(95, Lucent.g("aodwp_cos_icon_fill", 60))) / 100f;
        float k = G * fill / Math.max(bw, bh);
        float dw = bw * k, dh = bh * k;
        Bitmap out = Bitmap.createBitmap(G, G, Bitmap.Config.ARGB_8888);
        new Canvas(out).drawBitmap(full, new Rect(x0, y0, x1 + 1, y1 + 1),
            new RectF((G - dw) / 2, (G - dh) / 2, (G + dw) / 2, (G + dh) / 2), new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG));
        return out;
    }

    static double lum(int c) {
        return 0.299 * ((c >> 16) & 255) + 0.587 * ((c >> 8) & 255) + 0.114 * (c & 255);
    }
}
