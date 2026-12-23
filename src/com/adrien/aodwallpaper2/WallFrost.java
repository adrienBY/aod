package com.adrien.aodwallpaper2;

import android.app.WallpaperManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.View;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * v77 "WallFrost": a pre-blurred copy of the home wallpaper, used by BigGlass instead of the live window blur.
 * The wallpaper is fetched once in the launcher process (and again on ACTION_WALLPAPER_CHANGED / colors change), centre-cropped to the
 * screen aspect (a static wallpaper is shown centre-cropped at offset 0.5), reduced to 1/8 and box-blurred 3x (~ the live blur radius).
 * BigGlass draws that small bitmap through a matrix = inverse(plate -> screen transform) * (texel -> screen), so the frost always
 * lines up with the wallpaper, whatever the ancestors' alpha/scale/translation.
 * Key: aodwp_bglass_mode (1 = frost, default; 0 = old live blur). Live wallpapers or a failed fetch fall back to the old live blur.
 * aodwp_bglass_zoomk (% of the wallpaper zoom-out value added to the texture scale about the screen centre, default 0).
 */
final class WallFrost {
    static final int NONE = 0, BUILDING = 1, READY = 2, FAILED = 3, LIVE = 4;
    static volatile int state = NONE;
    static volatile Bitmap bm;
    static volatile Bitmap bmClear;
    // v125: the WHOLE scrollable wallpaper as displayed (not just the centre screen), unblurred, 1/8 scale,
    // plus the live offset the launcher sends to the WM, so the shader glass samples exactly what is behind it on every page
    static volatile Bitmap bmPan; static volatile float panW, panH;   // displayed size in screen px
    static volatile float xo = 0.5f, yo = 0.5f; static volatile int offGen;                   // v121: unblurred 1/16 texture, blurred live by ShaderGlass
    static volatile Bitmap bmFull;                    // v154: the whole wallpaper bitmap, <= 384 px (the glaze, mapped like SystemUI)
    static volatile Bitmap bmIco;                     // v82: same texture, blurred at the icon tiles' strength (aodwp_cos_tile_blur)
    static volatile int builtIco = -1;
    static volatile float zoom;                       // last WallpaperManager.setWallpaperZoomOut value seen in this process
    static int texW, texH, scrW, scrH, builtBlur = -1, builtDen;
    static volatile int gen;
    static boolean inited;
    static Context app;
    static final Handler MAIN = new Handler(Looper.getMainLooper());
    static final Matrix MM = new Matrix(), INV = new Matrix(), T = new Matrix();
    static final float[] V = new float[9];
    static long modeT; static boolean modeV = true;
    static long zkT; static float zk;

    static boolean mode() {
        long n = android.os.SystemClock.uptimeMillis();
        if (n - modeT > 500) { modeT = n; modeV = Lucent.g("aodwp_bglass_mode", 1) == 1; zk = Lucent.g("aodwp_bglass_zoomk", 0) / 100f; }
        return modeV;
    }
    /** True when BigGlass should use frost drawing (mode on, wallpaper static, fetch not failed). */
    static boolean active(Context c) {
        if (!mode()) return false;
        if (!inited) init(c);
        int s = state;
        return s == READY || s == BUILDING || s == NONE;
    }
    static boolean ready() { return state == READY && bm != null; }

    static void init(Context c) {
        if (inited) return;
        inited = true;
        try {
            app = c.getApplicationContext(); if (app == null) app = c;
            final WallpaperManager wm = WallpaperManager.getInstance(app);
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override public void onReceive(Context x, Intent i) { rebuild("changed"); }
            };
            IntentFilter f = new IntentFilter(Intent.ACTION_WALLPAPER_CHANGED);
            try { app.registerReceiver(r, f, 2); } catch (Throwable t) {
                try { app.registerReceiver(r, f); } catch (Throwable t2) { Hook.log("wallfrost receiver: " + t2); }
            }
            try {
                wm.addOnColorsChangedListener(new WallpaperManager.OnColorsChangedListener() {
                    @Override public void onColorsChanged(android.app.WallpaperColors colors, int which) { rebuild("colors"); }
                }, MAIN);
            } catch (Throwable t) { Hook.log("wallfrost colors: " + t); }
        } catch (Throwable t) { Hook.log("wallfrost init: " + t); }
        rebuild("init");
    }

    /** Hooks setWallpaperZoomOut so the frost can follow the launcher's depth zoom (only used when aodwp_bglass_zoomk != 0). */
    static void hookZoom() {
        try {   // v125: follow the page scroll (WallpaperOffsetInterpolator may call this off the UI thread)
            XposedBridge.hookAllMethods(WallpaperManager.class, "setWallpaperOffsets", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args.length < 3 || !(p.args[1] instanceof Float) || !(p.args[2] instanceof Float)) return;
                        float x = (Float) p.args[1], y = (Float) p.args[2];
                        if (Math.abs(x - xo) < 0.0005f && Math.abs(y - yo) < 0.0005f) return;
                        xo = x; yo = y; offGen++;
                        ShaderGlass.offsetChanged();
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable t) { Hook.log("wallfrost offset hook: " + t); }
        try {
            XposedBridge.hookAllMethods(WallpaperManager.class, "setWallpaperZoomOut", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object a = p.args.length > 1 ? p.args[1] : null;
                        if (!(a instanceof Float)) return;
                        float z = (Float) a;
                        if (Math.abs(z - zoom) < 0.004f) return;
                        zoom = z;
                        if (zk != 0f) BigGlass.invalidateAll();
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable t) { Hook.log("wallfrost zoom hook: " + t); }
    }

    static void rebuild(String why) {
        final Context c = app; if (c == null) return;
        final int my = ++gen;
        if (state != READY) state = BUILDING;
        Thread th = new Thread(new Runnable() {
            @Override public void run() {
                try { Thread.sleep(150); if (my != gen) return; build(c, my); }
                catch (Throwable t) { state = FAILED; Hook.log("wallfrost build: " + t); BigGlass.invalidateAll(); }
            }
        }, "wallfrost");
        th.setPriority(Thread.MIN_PRIORITY + 1);
        th.start();
    }

    static void build(Context c, int my) throws Throwable {
        WallpaperManager wm = WallpaperManager.getInstance(c);
        boolean live = false;
        try { live = wm.getWallpaperInfo() != null; } catch (Throwable ignored) {}
        if (live) { state = LIVE; bm = null; bmClear = null; bmPan = null; Hook.log("wallfrost: live wallpaper, using live blur"); BigGlass.invalidateAll(); return; }
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        int sw = Math.min(dm.widthPixels, dm.heightPixels), sh = Math.max(dm.widthPixels, dm.heightPixels);
        Bitmap src = fetch(wm);
        if (src == null) { state = FAILED; Hook.log("wallfrost: no wallpaper bitmap"); BigGlass.invalidateAll(); return; }
        try {
            int fw = src.getWidth(), fh = src.getHeight(); float fk = Math.max(1f, Math.max(fw, fh) / 384f);
            bmFull = Bitmap.createScaledBitmap(src, Math.max(1, Math.round(fw / fk)), Math.max(1, Math.round(fh / fk)), true);
            Hook.log("wallfrost: full copy " + bmFull.getWidth() + "x" + bmFull.getHeight() + " of " + fw + "x" + fh);
        } catch (Throwable t) { bmFull = null; }
        int tw = Math.max(8, sw / 8), th = Math.max(8, sh / 8);
        // v83: the part the WM shows: its wallpaper crop (not the whole file) at the launcher's offset
        int iw = src.getWidth(), ih = src.getHeight();
        float[] vr = WpCrop.visible(c, WallpaperManager.FLAG_SYSTEM, iw, ih, sw, sh, null);   // launcher: offset 0.5 (see header)
        int cx = Math.max(0, Math.round(vr[0])), cy = Math.max(0, Math.round(vr[1]));
        int cw = Math.min(iw - cx, Math.round(vr[2])), ch = Math.min(ih - cy, Math.round(vr[3]));
        Bitmap pan = null; float pw = sw, ph = sh;
        try {
            android.graphics.Rect r = WpCrop.crop(c, WallpaperManager.FLAG_SYSTEM, iw, ih, sw, sh);
            int rx = Math.max(0, r.left), ry = Math.max(0, r.top), rw = Math.min(iw - rx, r.width()), rh = Math.min(ih - ry, r.height());
            float sc = Math.max(sw / (float) rw, sh / (float) rh);
            pw = rw * sc; ph = rh * sc;
            Bitmap pc = Bitmap.createBitmap(src, rx, ry, Math.max(1, rw), Math.max(1, rh));
            int pxw = Math.max(8, Math.round(pw / 8f)), pxh = Math.max(8, Math.round(ph / 8f));
            while (pc.getWidth() >= pxw * 2 && pc.getHeight() >= pxh * 2) {
                Bitmap n = Bitmap.createScaledBitmap(pc, Math.max(pxw, pc.getWidth() / 2), Math.max(pxh, pc.getHeight() / 2), true);
                if (pc != src) pc.recycle(); pc = n;
            }
            pan = Bitmap.createScaledBitmap(pc, pxw, pxh, true);
            if (pc != src && pc != pan) pc.recycle();
        } catch (Throwable t) { Hook.log("wallfrost pan: " + t); pan = null; }
        Bitmap cur = Bitmap.createBitmap(src, cx, cy, Math.max(1, cw), Math.max(1, ch));
        if (cur != src) src.recycle();
        while (cur.getWidth() >= tw * 2 && cur.getHeight() >= th * 2) {      // stepwise halving = clean downscale
            Bitmap n = Bitmap.createScaledBitmap(cur, Math.max(tw, cur.getWidth() / 2), Math.max(th, cur.getHeight() / 2), true);
            cur.recycle(); cur = n;
        }
        Bitmap small = Bitmap.createScaledBitmap(cur, tw, th, true);
        if (small != cur) cur.recycle();
        if (!small.isMutable() || small.getConfig() != Bitmap.Config.ARGB_8888) {
            Bitmap m = small.copy(Bitmap.Config.ARGB_8888, true); small.recycle(); small = m;
        }
        Bitmap clr = small.copy(Bitmap.Config.ARGB_8888, false);   // v122: 1/8 res, the lighter blur needs the detail
        if (clr == small) clr = small.copy(Bitmap.Config.ARGB_8888, false);
        int blurDp = Lucent.g("aodwp_bglass_blur", 40);
        // live blur radius R px ~ gaussian sigma R/2; at 1/8 scale sigma' = R/16; 3 box passes of radius ~sigma' approximate it
        float den = dm.density;
        int r = Math.max(1, Math.round(blurDp * den / 2f / 8f));
        int[] px = new int[tw * th];
        small.getPixels(px, 0, tw, 0, 0, tw, th);
        int[] tmp = new int[tw * th];
        int[] pi = px.clone();
        int tb = Math.max(0, Math.min(100, Lucent.g("aodwp_cos_tile_blur", 0)));
        int ri = Math.max(1, Math.round(tb * 0.6f * den / 2f / 8f));
        for (int i = 0; i < 3; i++) { box(pi, tmp, tw, th, ri, true); box(tmp, pi, tw, th, ri, false); }
        for (int i = 0; i < pi.length; i++) pi[i] |= 0xff000000;
        Bitmap ico = Bitmap.createBitmap(pi, tw, th, Bitmap.Config.ARGB_8888);
        for (int i = 0; i < 3; i++) { box(px, tmp, tw, th, r, true); box(tmp, px, tw, th, r, false); }
        for (int i = 0; i < px.length; i++) px[i] |= 0xff000000;
        small.setPixels(px, 0, tw, 0, 0, tw, th);
        if (my != gen) { small.recycle(); return; }
        texW = tw; texH = th; scrW = sw; scrH = sh; builtBlur = blurDp;
        bmIco = ico; builtIco = tb; bmClear = clr; panW = pw; panH = ph; bmPan = pan; Hook.log("wallfrost pan " + (pan == null ? "none" : pan.getWidth() + "x" + pan.getHeight()) + " shown " + Math.round(pw) + "x" + Math.round(ph));
        bm = small; state = READY;
        HyperIcons.invalidateFrost();
        Hook.log("wallfrost ready " + tw + "x" + th + " r=" + r + " from " + iw + "x" + ih);
        BigGlass.invalidateAll();
    }

    static Bitmap fetch(WallpaperManager wm) {
        Drawable d = null;
        try { d = wm.getDrawable(); } catch (Throwable t) { Hook.log("wallfrost getDrawable: " + t); }
        if (d == null) { try { d = wm.peekDrawable(); } catch (Throwable t) { Hook.log("wallfrost peekDrawable: " + t); } }
        Bitmap b = null;
        if (d instanceof BitmapDrawable) b = ((BitmapDrawable) d).getBitmap();
        if (b == null && d != null) {
            try {
                int w = Math.max(1, d.getIntrinsicWidth()), h = Math.max(1, d.getIntrinsicHeight());
                if (w > 3000 || h > 3000) { float k = 3000f / Math.max(w, h); w = Math.round(w * k); h = Math.round(h * k); }
                b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                d.setBounds(0, 0, w, h); d.draw(new Canvas(b));
            } catch (Throwable t) { b = null; }
        }
        if (b == null) {
            try {
                java.lang.reflect.Method m = WallpaperManager.class.getMethod("getBitmapAsUser", int.class, boolean.class, int.class);
                int uid = (Integer) android.os.UserHandle.class.getMethod("myUserId").invoke(null);
                b = (Bitmap) m.invoke(wm, uid, Boolean.FALSE, 1);
            } catch (Throwable t) { Hook.log("wallfrost getBitmapAsUser: " + t); }
        }
        if (b == null) return null;
        if (b.getConfig() == Bitmap.Config.HARDWARE || !b.isMutable() && b.getConfig() != Bitmap.Config.ARGB_8888) {
            try { Bitmap c = b.copy(Bitmap.Config.ARGB_8888, false); if (c != null) b = c; } catch (Throwable ignored) {}
        }
        return b;
    }

    /** One horizontal (h) or vertical box blur pass, radius r, clamped edges, RGB only. */
    static void box(int[] in, int[] out, int w, int h, int r, boolean horiz) {
        int len = horiz ? w : h, lines = horiz ? h : w, stride = horiz ? 1 : w, lstep = horiz ? w : 1;
        int win = 2 * r + 1;
        for (int l = 0; l < lines; l++) {
            int base = l * lstep;
            int p0 = in[base];
            int sr = ((p0 >> 16) & 255) * (r + 1), sg = ((p0 >> 8) & 255) * (r + 1), sb = (p0 & 255) * (r + 1);
            for (int i = 1; i < r; i++) {
                int p = in[base + Math.min(i, len - 1) * stride];
                sr += (p >> 16) & 255; sg += (p >> 8) & 255; sb += p & 255;
            }
            for (int i = 0; i < len; i++) {
                int add = in[base + Math.min(i + r, len - 1) * stride];
                sr += (add >> 16) & 255; sg += (add >> 8) & 255; sb += add & 255;
                out[base + i * stride] = 0xff000000 | ((sr / win) << 16) | ((sg / win) << 8) | (sb / win);
                int rem = in[base + Math.max(i - r, 0) * stride];
                sr -= (rem >> 16) & 255; sg -= (rem >> 8) & 255; sb -= rem & 255;
            }
        }
    }

    /** view-local -> screen matrix by walking the ancestors (own transform, then offset by left/top minus the parent's scroll). No allocation. */
    static void chain(View v, Matrix out) {
        out.reset();
        View x = v;
        for (int i = 0; i < 24; i++) {
            out.postConcat(x.getMatrix());
            Object p = x.getParent();
            float tx = x.getLeft(), ty = x.getTop();
            if (p instanceof View) { View pv = (View) p; tx -= pv.getScrollX(); ty -= pv.getScrollY(); }
            out.postTranslate(tx, ty);
            if (!(p instanceof View)) break;
            x = (View) p;
        }
    }

    /** True if the plate's screen transform differs from the values stored in last[] (and stores the new ones). */
    static boolean moved(View v, float[] last) {
        chain(v, MM);
        MM.getValues(V);
        boolean ch = false;
        for (int i = 0; i < 9; i++) { if (Math.abs(V[i] - last[i]) > 0.01f) ch = true; last[i] = V[i]; }
        return ch;
    }

    /** Draws the frost texture into the current clip (plate path). Returns false if it could not be mapped. */
    static boolean drawTex(Canvas cv, View v, float[] last, android.graphics.Paint p) { return drawTex(cv, v, last, p, bm); }
    static boolean drawTex(Canvas cv, View v, float[] last, android.graphics.Paint p, Bitmap b) {
        if (b == null || state != READY) return false;
        chain(v, MM);
        MM.getValues(V);
        for (int i = 0; i < 9; i++) last[i] = V[i];
        if (!MM.invert(INV)) return false;
        T.setScale(scrW / (float) texW, scrH / (float) texH);
        float z = zk == 0f ? 1f : 1f + zk * zoom;
        if (z != 1f) T.postScale(z, z, scrW * 0.5f, scrH * 0.5f);
        T.postConcat(INV);
        int s = cv.save();
        try { cv.concat(T); cv.drawBitmap(b, 0f, 0f, p); } finally { cv.restoreToCount(s); }
        return true;
    }
}
