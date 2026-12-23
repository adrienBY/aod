package com.adrien.aodwallpaper2;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.app.WallpaperManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.WindowManager;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

// Lucent (frosted widgets/folders) with any live wallpaper. Nothing only feeds its frosted
// backdrop for its own Atmosphere wallpaper; for every other live wallpaper the source returns
// null. Wrap the backdrop source: when it returns null, capture the wallpaper layer ourselves
// (same mirror + captureLayers trick Nothing uses for Atmosphere) and hand that back.
class Lucent {
    static final String ATMO = "com.nothing.wallpaper/com.nothing.blurwallpaper.AtmosphereWallpaperService";
    static Class<?> prov, iface;
    static boolean launcher;
    static volatile java.lang.ref.WeakReference<Object> provRef;
    static volatile android.graphics.Bitmap cache;
    static volatile boolean usingSnap;
    // While the wallpaper animates (unlock landing, wake zoom) a snapshot of the end scene looks
    // wrong: show the plain frosted tint instead (what Nothing does for Atmosphere), then
    // capture once the scene has settled.
    static volatile boolean animating;
    static final android.os.Handler H = new android.os.Handler(android.os.Looper.getMainLooper());
    static final Runnable SETTLE = new Runnable() { public void run() { animating = false; refresh("settled"); } };
    static void animStart(String why, int settleMs) {
        if (g("aodwp_lucent", 1) != 1) return;
        H.removeCallbacks(SETTLE);
        if (!animating) { animating = true; refresh(why); }
        H.postDelayed(SETTLE, settleMs);
    }

    static volatile Context cctx;
    static Context ctx() {
        Context c = cctx;
        if (c != null) return c;
        try { c = (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null); }
        catch (Throwable t) { return null; }
        if (c != null) cctx = c;
        return c;
    }
    /** Cached settings read (see Cfg). */
    static int g(String k, int d) { return Cfg.g(k, d); }

    static boolean otherLive(Context c) {
        try {
            android.app.WallpaperInfo wi = WallpaperManager.getInstance(c).getWallpaperInfo();
            return wi != null && !ATMO.equals(wi.getComponent().flattenToString());
        } catch (Throwable t) { return false; }
    }

    static boolean locked(Context c) {
        try { return c.getSystemService(android.app.KeyguardManager.class).isKeyguardLocked(); } catch (Throwable t) { return false; }
    }

    static android.graphics.Bitmap capture(int display, android.graphics.Rect r) {
        Object mirror = null; android.view.SurfaceControl root = null;
        try {
            Object wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null);
            mirror = wmg.getClass().getMethod("mirrorWallpaperSurface", int.class).invoke(wmg, display);
            if (mirror == null) { Hook.log("lucent: no mirror"); return null; }
            android.view.SurfaceControl m = (android.view.SurfaceControl) mirror;
            root = new android.view.SurfaceControl.Builder().setName("AODWP-lucent").build();
            android.view.SurfaceControl.Transaction t = new android.view.SurfaceControl.Transaction();
            t.reparent(m, root).setLayer(m, 0);
            android.view.SurfaceControl.Transaction.class.getMethod("apply", boolean.class).invoke(t, true);
            Class<?> sci = Class.forName("android.window.ScreenCaptureInternal");
            Object buf = sci.getMethod("captureLayers", android.view.SurfaceControl.class, android.graphics.Rect.class, float.class)
                .invoke(null, root, r, 1f);
            if (buf == null) { Hook.log("lucent: capture null"); return null; }
            android.graphics.Bitmap hw = (android.graphics.Bitmap) buf.getClass().getMethod("asBitmap").invoke(buf);
            if (hw == null) return null;
            android.graphics.Bitmap b = hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
            hw.recycle();
            // Reject an empty capture (wallpaper hidden): keep the last good one instead.
            int w = b.getWidth(), h = b.getHeight(), seen = 0;
            for (int i = 1; i < 6; i++) for (int j = 1; j < 6; j++) {
                int px = b.getPixel(w * i / 6, h * j / 6);
                if ((px >>> 24) != 0 && (px & 0xffffff) != 0) seen++;
            }
            if (seen < 3) { Hook.log("lucent: empty capture"); b.recycle(); return null; }
            return b;
        } catch (Throwable t) {
            Hook.log("lucent capture: ", t); return null;
        } finally {
            try { if (mirror != null) ((android.view.SurfaceControl) mirror).release(); } catch (Throwable ignored) {}
            try { if (root != null) root.release(); } catch (Throwable ignored) {}
        }
    }

    static Object wrap(final Object orig) {
        if (orig == null || iface == null || java.lang.reflect.Proxy.isProxyClass(orig.getClass())) return orig;
        return java.lang.reflect.Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface},
            new java.lang.reflect.InvocationHandler() {
                public Object invoke(Object self, java.lang.reflect.Method m, Object[] a) throws Throwable {
                    Object r;
                    try { r = m.invoke(orig, a); } catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 1 && pt[0] == android.graphics.Rect.class
                            && android.graphics.drawable.Drawable.class.isAssignableFrom(m.getReturnType())) {
                        usingSnap = false;
                        if (r != null || g("aodwp_lucent", 1) != 1) return r;
                        Context c = ctx();
                        if (c == null || !otherLive(c)) return r;
                        android.graphics.Bitmap b = null;
                        if (!(launcher && locked(c)) || g("aodwp_lucent_force", 0) == 1) {
                            long t0 = SystemClock.uptimeMillis();
                            b = capture(0, (android.graphics.Rect) a[0]);
                            if (b != null) {
                                cache = b;
                                Hook.log("lucent snap " + b.getWidth() + "x" + b.getHeight() + " in " + (SystemClock.uptimeMillis() - t0) + "ms");
                            }
                        }
                        if (b == null) b = cache;
                        if (b == null) return null;
                        usingSnap = true;
                        // The provider recycles what it is given: always hand over a copy.
                        android.graphics.Bitmap copy = b.copy(android.graphics.Bitmap.Config.ARGB_8888, true);
                        copy.setDensity(android.graphics.Bitmap.DENSITY_NONE);
                        return new android.graphics.drawable.BitmapDrawable(c.getResources(), copy);
                    }
                    if (pt.length == 0 && m.getReturnType() == boolean.class && m.getName().contains("TintOnly")
                            && animating && g("aodwp_lucent", 1) == 1 && !live()) {
                        Context c = ctx();
                        if (c != null && otherLive(c)) return true;
                    }
                    // Wallpaper scale: the capture is already what is on screen (no zoom applied).
                    if (pt.length == 0 && m.getReturnType() == float.class && usingSnap)
                        return g("aodwp_lucent_scale", 100) / 100f;
                    return r;
                }
            });
    }

    static void install(ClassLoader cl, boolean isLauncher) {
        launcher = isLauncher;
        try {
            prov = XposedHelpers.findClassIfExists("com.nothing.cardhost.frosted.FrostedBackdropProvider", cl);
            if (prov == null) { Hook.log("lucent: no provider class"); return; }
            java.lang.reflect.Field srcField = null;
            for (java.lang.reflect.Field f : prov.getDeclaredFields()) {
                Class<?> t = f.getType();
                if (!t.isInterface()) continue;
                for (java.lang.reflect.Method m : t.getDeclaredMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 1 && pt[0] == android.graphics.Rect.class
                            && android.graphics.drawable.Drawable.class.isAssignableFrom(m.getReturnType())) { srcField = f; break; }
                }
                if (srcField != null) break;
            }
            if (srcField == null) { Hook.log("lucent: no source field"); return; }
            iface = srcField.getType();
            final java.lang.reflect.Field sf = srcField; sf.setAccessible(true);
            int n = 0;
            java.util.List<java.lang.reflect.Method> ms = new java.util.ArrayList<>(java.util.Arrays.asList(prov.getDeclaredMethods()));
            for (Class<?> in : prov.getDeclaredClasses()) ms.addAll(java.util.Arrays.asList(in.getDeclaredMethods()));
            for (java.lang.reflect.Method m : ms) {
                final Class<?>[] pt = m.getParameterTypes();
                int idx = -1;
                for (int i = 0; i < pt.length; i++) if (pt[i] == iface) idx = i;
                if (idx < 0) continue;
                final int k = idx;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) { p.args[k] = wrap(p.args[k]); }
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (p.getResult() != null && prov.isInstance(p.getResult()))
                            provRef = new java.lang.ref.WeakReference<>(p.getResult());
                    }
                });
                n++;
            }
            XposedBridge.hookAllConstructors(prov, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    provRef = new java.lang.ref.WeakReference<>(p.thisObject);
                    try { sf.set(p.thisObject, wrap(sf.get(p.thisObject))); } catch (Throwable ignored) {}
                    registerReceiver();
                }
            });
            StringBuilder sb = new StringBuilder();
            for (java.lang.reflect.Method m : prov.getDeclaredMethods())
                if (m.getParameterTypes().length == 0 && m.getReturnType() == void.class) sb.append(m.getName()).append(' ');
            Hook.log("lucent void(): " + sb);
            Hook.log("lucent hooks ok (" + n + " entry points, src=" + sf.getName() + ")");
            hookDraw(cl);
        } catch (Throwable t) { Hook.log("lucent install: ", t); }
    }

    // Wallpaper & style: keep the Lucent tab (and the choice) with third-party live wallpapers.
    static void picker(ClassLoader cl) {
        try {
            Class<?> vm = XposedHelpers.findClassIfExists("com.nothing.wallpaper.picker.themestyle.ui.h", cl);
            if (vm == null) { Hook.log("lucent picker: no view model"); return; }
            int n = 0;
            for (java.lang.reflect.Method m : vm.getDeclaredMethods()) {
                if (!"i".equals(m.getName()) || m.getParameterTypes().length != 0 || m.getReturnType() != boolean.class) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (g("aodwp_lucent", 1) == 1) p.setResult(true);
                    }
                });
                n++;
            }
            Hook.log("lucent picker hooks: " + n);
        } catch (Throwable t) { Hook.log("lucent picker: ", t); }
    }


    // ---- Live blur (v19): SurfaceFlinger blurs whatever is behind the window, every frame. ----
    static Boolean blurOk;
    static boolean live() {
        if (g("aodwp_lucent_live", 1) != 1) return false;
        if (blurOk == null || !blurOk) {
            try {
                Context c = ctx();
                android.view.WindowManager wm = c.getSystemService(android.view.WindowManager.class);
                blurOk = (Boolean) android.view.WindowManager.class.getMethod("isCrossWindowBlurEnabled").invoke(wm);
            } catch (Throwable t) { blurOk = false; }
        }
        return blurOk;
    }
    static final java.util.WeakHashMap<Object, android.graphics.drawable.Drawable> BLUR = new java.util.WeakHashMap<>();
    static java.lang.reflect.Field fRadius, fTint, fPaint;
    static java.lang.reflect.Method mRadius, mCorner, mColor;
    static boolean loggedLive;

    static java.lang.reflect.Field fld(Class<?> c, String name) {
        try { java.lang.reflect.Field f = c.getDeclaredField(name); f.setAccessible(true); return f; } catch (Throwable t) { return null; }
    }

    static void hookDraw(ClassLoader cl) {
        try {
            Class<?> d = XposedHelpers.findClassIfExists("com.nothing.commBase.frosted.stdview.FrostedBackdropDrawable", cl);
            if (d == null) { Hook.log("live: no drawable class"); return; }
            fRadius = fld(d, "clipRadius"); fTint = fld(d, "tintPaint"); fPaint = fld(d, "paint");
            XposedBridge.hookMethod(d.getDeclaredMethod("draw", android.graphics.Canvas.class), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        try { if (HyperGlass.on()) return; } catch (Throwable ignored) {}
                        if (!usingSnap || !live()) return;
                        android.graphics.Canvas cv = (android.graphics.Canvas) p.args[0];
                        if (!cv.isHardwareAccelerated()) return;
                        android.graphics.drawable.Drawable self = (android.graphics.drawable.Drawable) p.thisObject;
                        android.graphics.drawable.Drawable b = blurFor(self);
                        if (b == null) return;
                        b.setBounds(self.getBounds());
                        float r = fRadius == null ? 0f : fRadius.getFloat(self);
                        mCorner.invoke(b, r);
                        mRadius.invoke(b, g("aodwp_lucent_live_radius", 90));
                        int tint = 0;
                        if (fTint != null) tint = ((android.graphics.Paint) fTint.get(self)).getColor();
                        int ov = g("aodwp_lucent_live_tint", -1);
                        if (ov != -1) tint = ov;
                        mColor.invoke(b, tint);
                        int a = fPaint == null ? 255 : ((android.graphics.Paint) fPaint.get(self)).getAlpha();
                        b.setAlpha(a);
                        b.draw(cv);
                        p.setResult(null);
                        if (!loggedLive) { loggedLive = true; Hook.log("live blur drawing r=" + r + " tint=" + Integer.toHexString(tint)); }
                    } catch (Throwable t) { Hook.log("live draw: ", t); }
                }
            });
            Hook.log("live draw hook ok");
        } catch (Throwable t) { Hook.log("live hook: ", t); }
    }

    static android.graphics.drawable.Drawable blurFor(android.graphics.drawable.Drawable self) throws Throwable {
        android.graphics.drawable.Drawable b = BLUR.get(self);
        if (b != null) return b;
        Object cb = self.getCallback();
        while (cb instanceof android.graphics.drawable.Drawable) cb = ((android.graphics.drawable.Drawable) cb).getCallback();
        if (!(cb instanceof android.view.View)) return null;
        Object vri = android.view.View.class.getMethod("getViewRootImpl").invoke(cb);
        if (vri == null) return null;
        b = (android.graphics.drawable.Drawable) vri.getClass().getMethod("createBackgroundBlurDrawable").invoke(vri);
        if (mRadius == null) {
            Class<?> bc = b.getClass();
            mRadius = bc.getMethod("setBlurRadius", int.class);
            mCorner = bc.getMethod("setCornerRadius", float.class);
            mColor = bc.getMethod("setColor", int.class);
        }
        BLUR.put(self, b);
        return b;
    }

    static boolean recv;
    static void registerReceiver() {
        if (recv) return;
        final Context c = ctx(); if (c == null) return;
        recv = true;
        try {
            IntentFilter f = new IntentFilter("fr.adrien.aodwp.LUCENT_REFRESH");
            f.addAction(launcher ? Intent.ACTION_USER_PRESENT : Intent.ACTION_SCREEN_ON);
            final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            c.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context x, final Intent i) {
                    if ("fr.adrien.aodwp.LUCENT_REFRESH".equals(i.getAction())) { animating = false; refresh("manual"); return; }
                    animStart(i.getAction(), launcher ? g("aodwp_lucent_delay", 2600) : g("aodwp_lucent_wake_delay", 1500));
                }
            }, f, Context.RECEIVER_EXPORTED);
            Hook.log("lucent receiver ok");
        } catch (Throwable t) { Hook.log("lucent receiver: ", t); }
    }

    // Re-capture now (e.g. once the wallpaper has settled on the home screen after unlocking).
    static void refresh(String why) {
        final Object p = provRef == null ? null : provRef.get();
        if (p == null || g("aodwp_lucent", 1) != 1) return;
        Context c = ctx(); if (c == null || !otherLive(c)) return;
        try {
            if (Settings.Secure.getInt(c.getContentResolver(), "nt_theme_style", 0) != 2) return;
        } catch (Throwable t) { return; }
        // The provider's "rebuild if Lucent is on" entry: void, no args, calls w(). In the
        // launcher build it is G(); look for it by name first, then fall back to w().
        for (String name : new String[]{"G", "notifyBackdropSourceChanged", "w", "buildBlurredBitmap"}) {
            try {
                java.lang.reflect.Method m = prov.getDeclaredMethod(name);
                if (m.getReturnType() != void.class) continue;
                m.setAccessible(true); m.invoke(p);
                Hook.log("lucent refresh (" + why + ") via " + name);
                return;
            } catch (Throwable ignored) {}
        }
        Hook.log("lucent refresh: no entry");
    }
}
