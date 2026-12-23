package com.adrien.aodwallpaper2;

import android.content.Context;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.WindowManager;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

// OxygenOS 16 "LY" fingerprint effect: press animation in its own pass-through window around the sensor
// (with a clear hole over the sensor so the illumination is never dimmed) + the LY resting icon.
class Fp {
    static final String MOD = "com.adrien.aodwallpaper2";
    static final java.util.Set<Object> ICONS = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<Object, Boolean>());
    static android.graphics.Bitmap icon;
    static android.content.res.AssetManager assets;
    static android.view.WindowManager wm;
    static AnimView view;
    static android.view.WindowManager.LayoutParams lp;
    static volatile android.graphics.drawable.Drawable next;
    static android.os.Handler bg;
    static final android.graphics.Paint IP = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);

    /**
     * v91: colour of the fingerprint symbol (aodwp_fp_color, -1 = its own colours; aodwp_fp_color_wp = 1 matches the
     * wallpaper). A colour matrix that keeps each pixel's brightness and alpha and gives it the chosen hue: glows, shading
     * and materials keep their depth, only the colour changes. Same filter on the icon, the character and the animations.
     */
    static android.graphics.ColorFilter colorCf; static int colorKey = Integer.MIN_VALUE; static long colorAt;
    static android.graphics.ColorFilter colorFilter() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - colorAt < 500 && colorKey != Integer.MIN_VALUE) return colorCf;
        colorAt = now;
        int c = Lucent.g("aodwp_fp_color", -1);
        if (Lucent.g("aodwp_fp_color_wp", 0) == 1) {
            try {
                float[] h = Tone.wall(null, true);
                if (h != null) c = android.graphics.Color.HSVToColor(new float[]{h[0], Math.max(0.25f, Math.min(0.6f, h[1] * 1.1f)), 1f});
            } catch (Throwable ignored) {}
        }
        if (c == colorKey) return colorCf;
        colorKey = c;
        colorCf = c == -1 ? null : new android.graphics.ColorMatrixColorFilter(tintMatrix(c));
        return colorCf;
    }
    /** out = luminance(in) x colour (scaled so white maps to the colour at full brightness), alpha kept. */
    static float[] tintMatrix(int c) {
        float r = ((c >> 16) & 255) / 255f, g = ((c >> 8) & 255) / 255f, b = (c & 255) / 255f;
        float m = Math.max(r, Math.max(g, b));
        if (m < 0.05f) { r = g = b = 0.05f; m = 0.05f; }
        float k = 1f / m;                      // keep the brightest part bright: the colour's own value is a hue choice here
        r *= k; g *= k; b *= k;
        float lr = 0.2126f, lg = 0.7152f, lb = 0.0722f;
        float v = Math.max(0.35f, m);          // darker picks still dim the symbol a little
        return new float[]{
            r * lr * v, r * lg * v, r * lb * v, 0, 0,
            g * lr * v, g * lg * v, g * lb * v, 0, 0,
            b * lr * v, b * lg * v, b * lb * v, 0, 0,
            0, 0, 0, 1, 0};
    }

    static boolean on() { return Lucent.g("aodwp_fp", 1) == 1; }
    /** v40: aodwp_fp_style = index into STYLES (0 LY, 1 Halo default, ...), set by the module app's picker. */
    static final String[] STYLES = {"ly", "halo", "fy", "hy", "jd", "melodicstream", "qy", "sw", "xw", "zf"};
    static String style() { int i = Lucent.g("aodwp_fp_style", 1); return STYLES[i < 0 || i >= STYLES.length ? 1 : i]; }
    static volatile String iconStyle, nextStyle;

    static android.content.res.AssetManager assets(android.content.Context c) {
        if (assets == null) try { assets = c.createPackageContext(MOD, 0).getAssets(); } catch (Throwable t) { Hook.log("fp assets: ", t); }
        return assets;
    }

    static void install(ClassLoader cl) {
        try {
            Class<?> uv = XposedHelpers.findClassIfExists("com.nothing.systemui.biometrics.NTUdfpsView", cl);
            if (uv != null) {
                XposedHelpers.findAndHookMethod(uv, "startScanningAnimation", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) { if (on()) p.setResult(null); }
                });
                XposedHelpers.findAndHookMethod(uv, "onFingerDown", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        if (!on()) return;
                        try { if (!XposedHelpers.getBooleanField(p.thisObject, "isFingerDown")) play((android.view.View) p.thisObject); }
                        catch (Throwable t) { Hook.log("fp play: ", t); }
                    }
                });
                XposedHelpers.findAndHookMethod(uv, "onAttachedToWindow", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) { prepare(((android.view.View) p.thisObject).getContext()); }
                });
            }
            Class<?> dv = XposedHelpers.findClassIfExists("com.android.systemui.keyguard.ui.view.DeviceEntryIconView", cl);
            Class<?> ld = XposedHelpers.findClassIfExists("com.airbnb.lottie.LottieDrawable", cl);
            if (dv != null && ld != null) {
                XposedBridge.hookAllConstructors(dv, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try { ICONS.add(XposedHelpers.getObjectField(p.thisObject, "ntFpDrawable")); } catch (Throwable t) { Hook.log("fp icon field: ", t); }
                        HOSTS.put(p.thisObject, Boolean.TRUE);
                    }
                });
                XposedHelpers.findAndHookMethod(ld, "draw", android.graphics.Canvas.class, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        if (!on() || Lucent.g("aodwp_fp_icon", 1) != 1 || !ICONS.contains(p.thisObject)) return;
                        android.graphics.drawable.Drawable d = (android.graphics.drawable.Drawable) p.thisObject;
                        android.graphics.Bitmap b = icon;
                        if (b == null) { loadIcon(); return; }
                        if (!iconKey().equals(iconStyle)) loadIcon();   // keeps drawing the old one until the new one is ready
                        android.graphics.Rect r = d.getBounds();
                        float sc = Lucent.g("aodwp_fp_icon_scale", 100) / 100f;
                        if (sc > 1f) {                           // v82: a bigger icon draws past its view: don't cut its glow square
                            unclip(d.getCallback());
                            synchronized (HOSTS) { for (Object h : HOSTS.keySet()) unclip(h); }
                        }
                        float half = Math.min(r.width(), r.height()) * sc / 2f;
                        android.graphics.RectF dst = new android.graphics.RectF(r.exactCenterX() - half, r.exactCenterY() - half, r.exactCenterX() + half, r.exactCenterY() + half);
                        IP.setAlpha(d.getAlpha());
                        IP.setColorFilter(colorFilter());                // v91: the symbol's colour
                        ((android.graphics.Canvas) p.args[0]).drawBitmap(b, null, dst, IP);
                        p.setResult(null);
                    }
                });
            }
            android.os.HandlerThread ht = new android.os.HandlerThread("aodwp-fp"); ht.start(); bg = new android.os.Handler(ht.getLooper());
            Hook.log("fp hooks ok (udfps=" + (uv != null) + " icon=" + (dv != null && ld != null) + ")");
        } catch (Throwable t) { Hook.log("fp install: ", t); }
    }

    static final java.util.WeakHashMap<Object, Boolean> UNCLIPPED = new java.util.WeakHashMap<>();
    /** Lets the lock-screen fingerprint icon draw outside its view (and the few containers around it). Once per view. */
    static final java.util.WeakHashMap<Object, Boolean> HOSTS = new java.util.WeakHashMap<>();
    static void unclip(Object host) {
        if (!(host instanceof android.view.View) || UNCLIPPED.containsKey(host)) return;
        if (!((android.view.View) host).isAttachedToWindow()) return;
        UNCLIPPED.put(host, Boolean.TRUE);
        try {
            android.view.View x = (android.view.View) host;
            StringBuilder sb = new StringBuilder();
            if (x instanceof android.view.ViewGroup) {           // its own children (the icon image) too
                android.view.ViewGroup hg = (android.view.ViewGroup) x;
                hg.setClipChildren(false); hg.setClipToPadding(false);
                for (int i = 0; i < hg.getChildCount(); i++) {
                    android.view.View ch = hg.getChildAt(i);
                    ch.setClipToOutline(false); ch.setClipBounds(null);
                    if (ch instanceof android.view.ViewGroup) { ((android.view.ViewGroup) ch).setClipChildren(false); ((android.view.ViewGroup) ch).setClipToPadding(false); }
                    sb.append(" [").append(ch.getClass().getSimpleName()).append(' ').append(ch.getWidth()).append('x').append(ch.getHeight()).append(']');
                }
            }
            sb.append(" <- ").append(x.getClass().getSimpleName()).append(' ').append(x.getWidth()).append('x').append(x.getHeight());
            x.setClipToOutline(false);
            x.setClipBounds(null);
            if (x instanceof android.widget.ImageView) ((android.widget.ImageView) x).setCropToPadding(false);
            for (int i = 0; i < 5; i++) {
                Object p = x.getParent();
                if (!(p instanceof android.view.ViewGroup)) break;
                android.view.ViewGroup g = (android.view.ViewGroup) p;
                g.setClipChildren(false); g.setClipToPadding(false); g.setClipToOutline(false);
                sb.append(" <- ").append(g.getClass().getSimpleName()).append(' ').append(g.getWidth()).append('x').append(g.getHeight());
                x = g;
            }
            Hook.log("fp icon: unclipped" + sb);
        } catch (Throwable t) { Hook.log("fp unclip: ", t); }
    }

    /** v39: the unlock went through: fade the press animation out instead of letting it linger over home. */
    static void unlocked() {
        final AnimView v = view;
        if (v == null || v.d == null) return;
        v.post(new Runnable() { public void run() {
            if (v.d == null) return;
            v.animate().cancel();
            v.animate().alpha(0f).setStartDelay(Lucent.g("aodwp_fp_fade_delay", 120)).setDuration(Lucent.g("aodwp_fp_fade", 200))
                .withEndAction(new Runnable() { public void run() { v.stop(); v.setAlpha(1f); } }).start();
        }});
    }

    /** v41: aodwp_fp_char = a character drawn instead of the fingerprint icon (default 桜, "none" = style icon). */
    static String chr = "\u685c"; static long chrAt;
    static String chr() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - chrAt > 1000) {
            chrAt = now;
            try {
                android.content.Context c = Lucent.ctx();
                String v = c == null ? null : android.provider.Settings.Global.getString(c.getContentResolver(), "aodwp_fp_char");
                chr = v == null ? "\u685c" : ("none".equals(v.trim()) ? "" : v.trim());
            } catch (Throwable ignored) {}
        }
        return chr;
    }
    static String iconKey() { String t = chr(); return t.isEmpty() ? style() : "txt:" + t + "|" + Mat.id(Mat.FP) + ":" + Math.round(Mat.amt(Mat.FP) * 100); }

    static android.graphics.Bitmap textIcon(String t) {
        int n = 256;
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas cv = new android.graphics.Canvas(b);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFFFFFFFF);
        p.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, 700, false));
        p.setTextAlign(android.graphics.Paint.Align.CENTER);
        p.setShadowLayer(7f, 0f, 2f, 0x55000000);
        float size = 190f;
        p.setTextSize(size);
        float w = p.measureText(t);
        if (w > n * 0.86f) { size *= n * 0.86f / w; p.setTextSize(size); }
        android.graphics.Rect r = new android.graphics.Rect();
        p.getTextBounds(t, 0, t.length(), r);
        int mat = 0;
        try { mat = Mat.id(Mat.FP); } catch (Throwable ignored) {}
        if (mat != 0) {                     // v89: the character as a bevelled object made of the material, with its own contact shadow
            try {
                p.clearShadowLayer();
                b.eraseColor(0);
                cv.drawText(t, n / 2f, n / 2f - r.exactCenterY(), p);
                int[] m = new int[n * n];
                b.getPixels(m, 0, n, 0, 0, n, n);
                int[] o = MatGen.object(m, n, mat, MatGen.TONES[mat][0], 11, Mat.amt(Mat.FP));
                return android.graphics.Bitmap.createBitmap(o, n, n, android.graphics.Bitmap.Config.ARGB_8888);
            } catch (Throwable e) { Hook.log("fp mat: ", e); b.eraseColor(0); p.setShadowLayer(7f, 0f, 2f, 0x55000000); }
        }
        cv.drawText(t, n / 2f, n / 2f - r.exactCenterY(), p);
        return b;
    }

    static void loadIcon() {
        if (bg == null) return;
        bg.post(new Runnable() { public void run() {
            try {
                android.content.Context c = Lucent.ctx();
                String t = chr(), key = iconKey();
                if (!t.isEmpty()) icon = textIcon(t);
                else {
                    java.io.InputStream in = assets(c).open(style() + "_icon.webp");
                    icon = android.graphics.BitmapFactory.decodeStream(in); in.close();
                }
                iconStyle = key;
            } catch (Throwable t) { Hook.log("fp icon: ", t); }
        }});
    }

    // Decode the next animation off the main thread so a press never waits on it.
    static void prepare(final android.content.Context c) {
        if (icon == null || !iconKey().equals(iconStyle)) loadIcon();
        if (next != null && !style().equals(nextStyle)) next = null;
        if (next != null || bg == null) return;
        bg.post(new Runnable() { public void run() {
            try {
                String st = style();
                android.graphics.ImageDecoder.Source src = android.graphics.ImageDecoder.createSource(assets(c), st + "_press.webp");
                next = android.graphics.ImageDecoder.decodeDrawable(src);
                nextStyle = st;
            } catch (Throwable t) { Hook.log("fp decode: ", t); }
        }});
    }

    static void play(android.view.View udfps) {
        android.content.Context c = udfps.getContext();
        if (next != null && !style().equals(nextStyle)) next = null;
        android.graphics.drawable.Drawable d = next; next = null;
        if (d == null) {   // style just changed (or first press): decode now, it only parses the header
            try { d = android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(assets(c), style() + "_press.webp")); }
            catch (Throwable t) { Hook.log("fp decode now: ", t); prepare(c); return; }
        }
        int[] loc = new int[2]; udfps.getLocationOnScreen(loc);
        int cx = loc[0] + udfps.getWidth() / 2, cy = loc[1] + udfps.getHeight() / 2;
        float hole = 0;
        try {
            android.graphics.Rect sb = (android.graphics.Rect) XposedHelpers.callMethod(XposedHelpers.callMethod(udfps, "getOverlayParams"), "getSensorBounds");
            hole = sb.width() / 2f;
        } catch (Throwable ignored) {}
        if (hole <= 0) hole = 70;
        int size = Math.round(Lucent.g("aodwp_fp_size", 700) * c.getResources().getDisplayMetrics().widthPixels / 1260f);
        if (wm == null) {
            wm = c.getSystemService(android.view.WindowManager.class);
            view = new AnimView(c);
            lp = new android.view.WindowManager.LayoutParams(size, size, 2024 /* NAVIGATION_BAR_PANEL */,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, android.graphics.PixelFormat.TRANSLUCENT);
            lp.gravity = android.view.Gravity.TOP | android.view.Gravity.LEFT;
            lp.layoutInDisplayCutoutMode = 3;
            lp.setTitle("AODWP-FP");
            lp.x = cx - size / 2; lp.y = cy - size / 2;
            wm.addView(view, lp);
        } else if (lp.x != cx - size / 2 || lp.y != cy - size / 2 || lp.width != size) {
            lp.width = lp.height = size; lp.x = cx - size / 2; lp.y = cy - size / 2;
            wm.updateViewLayout(view, lp);
        }
        // LY covers the sensor, so it needs a clear hole; Halo's centre is a soft glow (cutting it leaves a black disc).
        String st = style();
        boolean ring = "halo".equals(st) || "hy".equals(st);   // thin rings with a soft centre: no hole
        view.start(d, hole * Lucent.g("aodwp_fp_hole_" + st, ring ? 0 : Lucent.g("aodwp_fp_hole", 115)) / 100f);
        prepare(c);
    }

    static class AnimView extends android.view.View {
        android.graphics.drawable.Drawable d; float hole; android.graphics.ColorFilter appliedCf;
        final android.graphics.Paint hp = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        AnimView(android.content.Context c) { super(c); }
        void start(android.graphics.drawable.Drawable dr, float h) {
            if (d instanceof android.graphics.drawable.AnimatedImageDrawable) ((android.graphics.drawable.AnimatedImageDrawable) d).stop();
            d = dr; hole = h; appliedCf = null;
            animate().cancel(); setAlpha(1f);
            d.setCallback(this);
            if (d instanceof android.graphics.drawable.AnimatedImageDrawable) {
                android.graphics.drawable.AnimatedImageDrawable a = (android.graphics.drawable.AnimatedImageDrawable) d;
                a.setRepeatCount(0);
                a.registerAnimationCallback(new android.graphics.drawable.Animatable2.AnimationCallback() {
                    @Override public void onAnimationEnd(android.graphics.drawable.Drawable x) { if (x == d) { d = null; setVisibility(GONE); } }
                });
                a.start();
            }
            setVisibility(VISIBLE);
            invalidate();
        }
        void stop() {
            if (d instanceof android.graphics.drawable.AnimatedImageDrawable) ((android.graphics.drawable.AnimatedImageDrawable) d).stop();
            d = null; setVisibility(GONE);
        }
        @Override protected boolean verifyDrawable(android.graphics.drawable.Drawable who) { return who == d || super.verifyDrawable(who); }
        @Override protected void onDraw(android.graphics.Canvas c) {
            if (d == null) return;
            int w = getWidth(), h = getHeight();
            int layer = c.saveLayer(0, 0, w, h, null);
            d.setBounds(0, 0, w, h);
            android.graphics.ColorFilter cf = Fp.colorFilter();   // v91: the press animation takes the symbol's colour
            if (cf != appliedCf) { d.setColorFilter(cf); appliedCf = cf; }
            d.draw(c);
            if (hole <= 0.5f) { c.restoreToCount(layer); return; }
            float fe = Math.max(8f, hole * 0.25f);
            hp.setShader(new android.graphics.RadialGradient(w / 2f, h / 2f, hole + fe, new int[]{0xFF000000, 0xFF000000, 0},
                new float[]{0f, hole / (hole + fe), 1f}, android.graphics.Shader.TileMode.CLAMP));
            hp.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT));
            c.drawCircle(w / 2f, h / 2f, hole + fe, hp);
            c.restoreToCount(layer);
        }
    }
}
