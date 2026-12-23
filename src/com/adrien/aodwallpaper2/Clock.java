package com.adrien.aodwallpaper2;

import android.content.Context;
import android.os.SystemClock;
import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

// HyperOS "oversize B" lock-screen clock (Humane Regular Mono digit outlines from HyperOS 3.1), drawn in place of
// the selected Nothing clock face. Hours white, minutes tinted; planet depth mask from a live wallpaper capture;
// morphs into a small centered clock on the AOD.
class Clock {
    static final String[] GLYPH = {
        "M20.87,10.42V89.24C20.87,95.69 18.03,98.78 12.87,98.78C7.84,98.78 5,95.69 5,89.24V10.42C5,4.1 8.1,1 12.87,1C17.77,1 20.87,4.1 20.87,10.42ZM14.29,90.14V9.51C14.29,8.1 14.03,7.06 12.87,7.06C11.84,7.06 11.58,8.1 11.58,9.51V90.14C11.58,91.82 11.97,92.72 13,92.72C14.03,92.72 14.29,91.82 14.29,90.14Z",
        "M11.03,2H16.32V91.91H20.19V98.11H6V91.91H9.87V14.38H6V9.22C10.13,9.22 11.03,8.06 11.03,2Z",
        "M5,98.01V89.24C5,71.69 14.68,56.34 14.68,34.8V9.51C14.68,7.71 14.16,7.06 13.26,7.06C12.22,7.06 11.84,7.71 11.84,9.51V32.99H5.26V10.68C5.26,3.97 8.1,1 13.26,1C18.55,1 21.13,3.97 21.13,10.68V32.35C21.13,54.92 11.71,73.37 11.71,89.36V91.94H21.13V98.01H5Z",
        "M11.58,9.64V32.99H5V10.55C5,4.35 7.84,1 13.13,1C18.29,1 21,4.35 21,10.55V41.89C21,46.41 20.09,48.08 16.87,49.63V49.89C20.09,51.44 21,53.12 21,57.63V89.36C21,95.56 18.29,98.78 13,98.78C7.71,98.78 5,95.56 5,89.36V66.92H11.58V90.27C11.58,91.94 11.84,92.72 13,92.72C14.03,92.72 14.42,91.94 14.42,90.27V57.63C14.42,54.66 13.64,53.37 11.45,53.37H8.74V46.15H11.45C13.39,46.15 14.42,44.86 14.42,41.89V9.64C14.42,7.97 14.03,7.06 13,7.06C11.84,7.06 11.58,7.97 11.58,9.64Z",
        "M14.71,46.64H21.16V98.12H14.71V82.9H4V79.28L8.26,2H14.58L10.71,76.45H14.71V46.64Z",
        "M11.58,45.6V47.41H5V2H20.22V8.19H11.58L11.45,39.28H11.71C12.74,37.22 14.16,36.31 16.22,36.31C19.19,36.31 21,38.89 21,44.96L20.74,89.07C20.74,95.27 18.29,98.88 12.74,98.88C6.81,98.88 5,95.27 5,89.07V67.02H11.58V90.24C11.58,91.53 11.58,92.82 12.87,92.82C14.16,92.82 14.16,91.53 14.16,90.24V45.6C14.16,43.92 13.9,43.02 12.87,43.02C11.71,43.02 11.58,43.92 11.58,45.6Z",
        "M11.58,9.64V43.18H11.84C13,41.38 14.42,40.47 16.35,40.47C19.58,40.47 21,43.44 21,49.5V88.85C21,95.04 18.67,98.78 13,98.78C7.06,98.78 5,95.04 5,88.85V10.93C5,4.61 7.32,1 13,1C18.67,1 21,4.61 21,10.93V32.99H14.42V9.64C14.42,8.1 14.16,7.06 13,7.06C11.84,7.06 11.58,8.1 11.58,9.64ZM11.58,49.63V90.14C11.58,91.94 11.84,92.72 13,92.72C14.03,92.72 14.42,91.94 14.42,90.14V49.63C14.42,47.83 14.16,46.92 13,46.92C11.84,46.92 11.58,47.83 11.58,49.63Z",
        "M21.9,2V8.19L14.55,98.11H7.97L15.32,8.45L15.06,8.19H5V2H21.9Z",
        "M13,1C18.03,1 20.87,4.22 20.87,10.42V39.7C20.87,43.96 20.09,45.12 17.9,46.54V46.79C20.09,48.21 20.87,49.38 20.87,53.63V89.49C20.87,95.94 18.03,98.78 13,98.78C7.71,98.78 5,95.94 5,89.49V53.63C5,49.38 6.03,48.21 8.23,46.79V46.54C6.03,45.12 5,43.96 5,39.7V10.42C5,4.22 7.71,1 13,1ZM11.58,9.64V40.86C11.58,42.41 11.84,43.31 13,43.31C14.16,43.31 14.29,42.41 14.29,40.86V9.64C14.29,8.1 14.16,7.06 13,7.06C11.84,7.06 11.58,8.1 11.58,9.64ZM13,92.72C14.03,92.72 14.29,91.82 14.29,90.27V52.21C14.29,50.92 14.16,49.76 13,49.76C11.71,49.76 11.58,50.92 11.58,52.21V90.27C11.58,91.82 11.84,92.72 13,92.72Z",
        "M14.42,90.14V55.31H14.16C13,57.12 11.58,58.02 9.64,58.02C6.42,58.02 5,55.05 5,48.99V10.93C5,4.74 7.32,1 13,1C18.93,1 21,4.74 21,10.93V88.85C21,95.17 18.67,98.78 13,98.78C7.32,98.78 5,95.17 5,88.85V69.76H11.58V90.14C11.58,91.69 11.84,92.72 13,92.72C14.16,92.72 14.42,91.69 14.42,90.14ZM14.42,48.86V9.64C14.42,7.84 14.16,7.06 13,7.06C11.97,7.06 11.58,7.84 11.58,9.64V48.86C11.58,50.67 11.84,51.57 13,51.57C14.16,51.57 14.42,50.67 14.42,48.86Z"
    };
    static final android.graphics.Path[] PATHS = new android.graphics.Path[10];
    static final java.util.WeakHashMap<android.view.View, Float> DOZE = new java.util.WeakHashMap<>();
    static final java.util.HashSet<java.lang.reflect.Member> HOOKED = new java.util.HashSet<>();
    static Class<?> base;
    static final android.graphics.Paint P = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    static final android.graphics.Paint MP = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);
    static final android.graphics.Matrix M = new android.graphics.Matrix();
    static final android.graphics.Path TMP = new android.graphics.Path();
    static volatile android.graphics.Bitmap mask;
    static android.os.Handler bg;
    static boolean logged;
    static volatile float[] circle;

    static double[] fit(java.util.List<float[]> p) {
        if (p.size() < 6) return null;
        double sxx=0,sxy=0,syy=0,sx=0,sy=0,sxz=0,syz=0,sz=0; int n=p.size();
        for (float[] q : p) { double x=q[0], y=q[1], z=x*x+y*y;
            sxx+=x*x; sxy+=x*y; syy+=y*y; sx+=x; sy+=y; sxz+=x*z; syz+=y*z; sz+=z; }
        // Solve [2sxx 2sxy sx; 2sxy 2syy sy; 2sx 2sy n] [a b c] = [sxz syz sz]
        double[][] A = {{2*sxx,2*sxy,sx,sxz},{2*sxy,2*syy,sy,syz},{2*sx,2*sy,n,sz}};
        for (int i=0;i<3;i++){ int mx=i; for(int r=i+1;r<3;r++) if(Math.abs(A[r][i])>Math.abs(A[mx][i])) mx=r;
            double[] t=A[i]; A[i]=A[mx]; A[mx]=t; if (Math.abs(A[i][i])<1e-9) return null;
            for(int r=0;r<3;r++) if(r!=i){ double f=A[r][i]/A[i][i]; for(int k=i;k<4;k++) A[r][k]-=f*A[i][k]; } }
        double a=A[0][3]/A[0][0], b=A[1][3]/A[1][1], cc=A[2][3]/A[2][2];
        double r2 = cc + a*a + b*b; if (r2 <= 0) return null;
        return new double[]{a, b, Math.sqrt(r2)};
    }

    static int g(String k, int d) { return Lucent.g(k, d); }
    static boolean on() { return g("aodwp_clock", 1) == 1; }
    static float lerp(float a, float b, float t) { return a + (b - a) * t; }

    // Minimal SVG path parser (absolute M L H V C Z only - all the glyphs use).
    static android.graphics.Path parse(String d) {
        android.graphics.Path p = new android.graphics.Path();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[MLHVCZmlhvcz]|-?\\d*\\.?\\d+(?:e-?\\d+)?").matcher(d);
        java.util.ArrayList<String> t = new java.util.ArrayList<>();
        while (m.find()) t.add(m.group());
        char cmd = 'M'; float x = 0, y = 0; int i = 0;
        while (i < t.size()) {
            String s = t.get(i);
            if (Character.isLetter(s.charAt(0))) { cmd = s.charAt(0); i++; if (cmd == 'Z' || cmd == 'z') { p.close(); } continue; }
            switch (cmd) {
                case 'M': x = f(t, i); y = f(t, i + 1); p.moveTo(x, y); i += 2; cmd = 'L'; break;
                case 'L': x = f(t, i); y = f(t, i + 1); p.lineTo(x, y); i += 2; break;
                case 'H': x = f(t, i); p.lineTo(x, y); i += 1; break;
                case 'V': y = f(t, i); p.lineTo(x, y); i += 1; break;
                case 'C': p.cubicTo(f(t, i), f(t, i + 1), f(t, i + 2), f(t, i + 3), f(t, i + 4), f(t, i + 5));
                          x = f(t, i + 4); y = f(t, i + 5); i += 6; break;
                default: i++;
            }
        }
        return p;
    }
    static float f(java.util.ArrayList<String> t, int i) { return Float.parseFloat(t.get(i)); }
    static android.graphics.Path glyph(int n) {
        if (PATHS[n] == null) PATHS[n] = parse(GLYPH[n]);
        return PATHS[n];
    }

    static void install(ClassLoader cl) {
        try {
            base = XposedHelpers.findClassIfExists("com.nothing.systemui.shared.clocks.view.NTClockView", cl);
            if (base == null) { Hook.log("clock: no NTClockView"); return; }
            XposedBridge.hookAllConstructors(base, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) { hookClass(p.thisObject.getClass()); }
            });
            android.os.HandlerThread ht = new android.os.HandlerThread("aodwp-depth"); ht.start();
            bg = new android.os.Handler(ht.getLooper());
            Hook.log("clock hooks ok (oversize B)");
        } catch (Throwable t) { Hook.log("clock install: ", t); }
    }

    static java.lang.reflect.Method find(Class<?> c, String n, Class<?>... pt) {
        for (Class<?> k = c; k != null; k = k.getSuperclass())
            try { java.lang.reflect.Method m = k.getDeclaredMethod(n, pt); m.setAccessible(true); return m; } catch (NoSuchMethodException ignored) {}
        return null;
    }
    static Object fv(Object o, String n) {
        try { java.lang.reflect.Field f = base.getDeclaredField(n); f.setAccessible(true); return f.get(o); } catch (Throwable t) { return null; }
    }
    static synchronized void hook(java.lang.reflect.Method m, XC_MethodHook h) {
        if (m == null || HOOKED.contains(m)) return;
        HOOKED.add(m); XposedBridge.hookMethod(m, h);
    }

    static void hookClass(Class<?> c) {
        hook(find(c, "onDraw", android.graphics.Canvas.class), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (!on()) return;
                try { draw((android.view.View) p.thisObject, (android.graphics.Canvas) p.args[0]); p.setResult(null); }
                catch (Throwable t) { Hook.log("clock draw: ", t); }
            }
        });
        hook(find(c, "getClockHeight"), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (!on()) return;
                try {
                    android.view.View v = (android.view.View) p.thisObject;
                    float d = doze(v);
                    if (CosClock.lockOn()) {
                        try { p.setResult(CosClock.lockHeight(v, digits(v.getContext()), d)); return; }
                        catch (Throwable t) { Hook.log("cos clock height: ", t); }
                    }
                    p.setResult(Math.round(lerp(geom(v, 0f)[4], geom(v, 1f)[4], d)));
                } catch (Throwable t) { Hook.log("clock height: ", t); }
            }
        });
        hook(find(c, "onDozeAmountChanged", float.class, float.class), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                android.view.View v = (android.view.View) p.thisObject;
                Float old = DOZE.put(v, (Float) p.args[1]);
                if (!on() || (old != null && old.floatValue() == (Float) p.args[1])) return;
                if ((Float) p.args[1] < 0.999f && g("aodwp_clock_mask", 0) == 1) { requestMask(v); }
                v.requestLayout(); v.invalidate();
            }
        });
    }

    static float doze(android.view.View v) {
        Float f = DOZE.get(v);
        if (f != null) return Math.max(0f, Math.min(1f, f));
        return Boolean.TRUE.equals(fv(v, "isDoze")) ? 1f : 0f;
    }

    static int[] digits(android.content.Context c) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        int h = cal.get(java.util.Calendar.HOUR_OF_DAY);
        if (!android.text.format.DateFormat.is24HourFormat(c)) { h = h % 12; if (h == 0) h = 12; }
        int m = cal.get(java.util.Calendar.MINUTE);
        return new int[]{h / 10, h % 10, m / 10, m % 10};
    }

    // {x0, top, advance, cellW(=glyph scale x), totalHeight, cellH}
    static float[] geom(android.view.View v, float d) {
        float dp = v.getResources().getDisplayMetrics().density;
        int W = v.getWidth() > 0 ? v.getWidth() : v.getResources().getDisplayMetrics().widthPixels;
        boolean normal = !Boolean.FALSE.equals(fv(v, "normalSize"));
        // HyperOS: digit cell 130x498dp, 40dp overlap -> advance 90dp; we fit the four cells to the view width.
        float fit = g("aodwp_clock_w", 100) / 100f;
        float advLock = W * fit / (3f + 130f / 90f);
        if (!normal) advLock *= 150f / 643f * 1.6f;         // notifications: HyperOS notify size
        float advAod = advLock * (normal ? 225f / 643f : 1f) * g("aodwp_clock_aod_scale", 100) / 100f;
        float adv = lerp(advLock, advAod, d);
        float cellW = adv * 130f / 90f, cellH = cellW * 100f / 26f;
        float total = 3 * adv + cellW;
        float xLock = normal ? (W - 3 * advLock - advLock * 130f / 90f) / 2f : 0f;
        float xAod = (W - total) / 2f;
        float x0 = normal ? lerp(xLock, xAod, d) : (W - total) / 2f * d;
        float top = lerp(g("aodwp_clock_top", 40) * dp * (normal ? 1f : 0.3f), 20 * dp, d);
        float h = top + cellH + g("aodwp_clock_bottom", 12) * dp;
        return new float[]{x0, top, adv, cellW, h, cellH};
    }

    static void draw(android.view.View v, android.graphics.Canvas cv) {
        float d = doze(v);
        boolean cos = CosClock.lockOn();          // ColorOS 17 big clock (aodwp_cos_clock, default on)
        float[] gm = cos ? null : geom(v, d);
        int[] dg = digits(v.getContext());
        int hourCol = g("aodwp_clock_color", 0xFFFFFFFF);
        int minCol = g("aodwp_clock_minute_color", 0xFFA9B4C8);
        float alpha = lerp(g("aodwp_clock_alpha", 255) / 255f, 0.85f, d);
        boolean awake = interactive(v);
        boolean useMask = g("aodwp_clock_mask", 0) == 1 && (awake || d < 0.999f);
        if (useMask && awake && cLast == null) {
            requestMask(v);
            if (SystemClock.uptimeMillis() - loopStart < 250) { v.postInvalidateOnAnimation(); return; }
        }
        int layer = -1;
        if (useMask) layer = cv.saveLayer(0, 0, v.getWidth(), v.getHeight(), null);
        boolean drawn = false;
        if (cos) {
            try { CosClock.drawLock(v, cv, dg, d); drawn = true; }
            catch (Throwable t) { if (!loggedCos) { loggedCos = true; Hook.log("cos clock draw: ", t); } }
            try { Weather.lock(v); } catch (Throwable t) { }
            try { LockWidgets.tick(v, d, awake); } catch (Throwable t) { }   // v139: ColorOS lock widgets
            if (!drawn) gm = geom(v, d);
        }
        if (!drawn) for (int i = 0; i < 4; i++) {
            M.setScale(gm[3] / 26f, gm[5] / 100f);
            M.postTranslate(gm[0] + i * gm[2], gm[1]);
            TMP.set(glyph(dg[i])); TMP.transform(M);
            P.setColor(i < 2 ? hourCol : minCol);
            P.setAlpha(Math.round(255 * alpha));
            cv.drawPath(TMP, P);
        }
        if (useMask) {
            double[] c = circleNow();
            if (c != null) {
                int[] loc = new int[2]; v.getLocationOnScreen(loc);
                float cx = (float) c[0] - loc[0], cy = (float) c[1] - loc[1], r = (float) c[2];
                float fe = g("aodwp_clock_mask_feather_px", 28);
                float outer = Math.max(1f, r + fe), inner = Math.max(0f, Math.min(outer, r - fe));
                int a0 = awake ? 255 : Math.round(255 * (1f - d));
                MP.setShader(new android.graphics.RadialGradient(cx, cy, outer,
                    new int[]{a0 << 24, a0 << 24, 0}, new float[]{0f, inner / outer, 1f}, android.graphics.Shader.TileMode.CLAMP));
                MP.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT));
                cv.drawRect(0, 0, v.getWidth(), v.getHeight(), MP);
                MP.setShader(null);
            }
            cv.restoreToCount(layer);
            requestMask(v);
            if (moving) v.postInvalidateOnAnimation();
        }
        if (!logged) { logged = true; Hook.log("clock B drawing w=" + v.getWidth() + " doze=" + d + (gm != null ? " cellH=" + gm[5] : " (cos)")); }
    }
    static boolean loggedCos;

    // Live depth mask: capture the wallpaper at low resolution, find the planet's edge (sub-pixel), fit a circle,
    // and draw that circle as a vector mask. Captures run every frame while the planet moves, with the motion
    // extrapolated to the draw time; when still, the fit is low-pass filtered so the edge does not shimmer.
    static java.lang.ref.WeakReference<android.view.View> maskView;
    static volatile boolean loop, moving;
    static volatile double[] cPrev, cLast, cSmooth; static volatile long tPrev, tLast;
    static int stillCount;

    static void requestMask(final android.view.View v) {
        if (!v.isShown() || DepthClock.on()) return;   // v52: the NN depth mode owns the wallpaper capture
        maskView = new java.lang.ref.WeakReference<>(v);
        if (loop || bg == null) return;
        loop = true; loopStart = SystemClock.uptimeMillis();
        bg.post(TICK);
    }

    static double[] circleNow() {
        double[] l = cLast, p = cPrev;
        if (l == null) return null;
        if (!moving || p == null || tLast <= tPrev) return cSmooth != null ? cSmooth : l;
        double dt = Math.min((System.nanoTime() - tLast) / 1e9 + g("aodwp_clock_mask_lead", 16) / 1000.0, 0.06);
        double span = (tLast - tPrev) / 1e9, k = dt / span;
        double sp = (Math.abs(l[0] - p[0]) + Math.abs(l[1] - p[1]) + Math.abs(l[2] - p[2])) / span;   // px/s
        double pad = Math.min(sp * g("aodwp_clock_mask_pad_ms", 30) / 1000.0, 120);
        return new double[]{l[0] + (l[0] - p[0]) * k, l[1] + (l[1] - p[1]) * k, l[2] + (l[2] - p[2]) * k + pad};
    }

    static final Runnable TICK = new Runnable() { public void run() {
        android.view.View v = maskView == null ? null : maskView.get();
        if (dbg < 0 && v != null) { dbg++; Hook.log("tick " + SystemClock.uptimeMillis() % 100000 + " d=" + doze(v) + " shown=" + v.isShown() + " c=" + (cLast == null ? "-" : (int) cLast[0] + "," + (int) cLast[1] + "," + (int) cLast[2])); }
        if (v == null || !v.isShown() || !interactive(v) || !on() || g("aodwp_clock_mask", 0) != 1) {
            loop = false; moving = false; cLast = cPrev = cSmooth = null; return; }
        long t = System.nanoTime();
        try {
            android.util.DisplayMetrics dm = v.getResources().getDisplayMetrics();
            float s = g("aodwp_clock_mask_scale", 6);
            android.graphics.Bitmap b = captureScaled(new android.graphics.Rect(0, 0, dm.widthPixels, dm.heightPixels), 1f / s);
            double[] c = null;
            if (b != null) { c = estimate(b); b.recycle(); }
            if (c != null) {
                fails = 0; capN++; capMs += (System.nanoTime() - t) / 1e6;
                if (capN == 60) { Hook.log("depth capture avg " + (int) (capMs / capN) + "ms"); }
                c[0] *= s; c[1] *= s; c[2] *= s;
                double[] l = cLast;
                double dist = l == null ? 1e9 : Math.abs(c[0] - l[0]) + Math.abs(c[1] - l[1]) + Math.abs(c[2] - l[2]);
                if (dist > g("aodwp_clock_mask_move_px", 6)) { stillCount = 0; moving = true; }
                else if (++stillCount > 3) moving = false;
                cPrev = l; tPrev = tLast; cLast = c; tLast = t;
                double[] sm = cSmooth;
                if (moving || sm == null) cSmooth = c;
                else { double a = 0.25; cSmooth = new double[]{sm[0] + (c[0] - sm[0]) * a, sm[1] + (c[1] - sm[1]) * a, sm[2] + (c[2] - sm[2]) * a}; }
                if (!logged2) { logged2 = true; Hook.log("depth circle " + (int) c[0] + "," + (int) c[1] + " r=" + (int) c[2] + " capture " + (System.nanoTime() - t) / 1000000 + "ms"); }
                v.postInvalidateOnAnimation();
            } else { cLast = cPrev = cSmooth = null; moving = false; v.postInvalidate(); if (++fails > 5) { releaseMirror(); fails = 0; } }
        } catch (Throwable e) { Hook.log("mask: ", e); }
        bg.postDelayed(this, moving ? 8 : g("aodwp_clock_mask_ms", 500));
    }};
    static int dbg; static volatile long loopStart;
    static android.os.PowerManager pm;
    static boolean interactive(android.view.View v) {
        try { if (pm == null) pm = v.getContext().getSystemService(android.os.PowerManager.class); return pm.isInteractive(); }
        catch (Throwable t) { return true; }
    }
    static boolean logged2; static int fails, capN; static double capMs;

    static android.view.SurfaceControl mMirror, mRoot; static long mirrorAt;
    static void releaseMirror() {
        try { if (mMirror != null) mMirror.release(); } catch (Throwable ignored) {}
        try { if (mRoot != null) mRoot.release(); } catch (Throwable ignored) {}
        mMirror = mRoot = null;
    }
    static synchronized android.graphics.Bitmap captureScaled(android.graphics.Rect r, float scale) {
        try {
            if (mRoot == null) {
                releaseMirror();
                Object wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null);
                mMirror = (android.view.SurfaceControl) wmg.getClass().getMethod("mirrorWallpaperSurface", int.class).invoke(wmg, 0);
                if (mMirror == null) return null;
                mRoot = new android.view.SurfaceControl.Builder().setName("AODWP-depth").build();
                android.view.SurfaceControl.Transaction t = new android.view.SurfaceControl.Transaction();
                t.reparent(mMirror, mRoot).setLayer(mMirror, 0);
                android.view.SurfaceControl.Transaction.class.getMethod("apply", boolean.class).invoke(t, true);
                mirrorAt = SystemClock.uptimeMillis();
            }
            Class<?> sci = Class.forName("android.window.ScreenCaptureInternal");
            Object buf = sci.getMethod("captureLayers", android.view.SurfaceControl.class, android.graphics.Rect.class, float.class).invoke(null, mRoot, r, scale);
            if (buf == null) { releaseMirror(); return null; }
            android.graphics.Bitmap hw = (android.graphics.Bitmap) buf.getClass().getMethod("asBitmap").invoke(buf);
            if (hw == null) return null;
            android.graphics.Bitmap bm = hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
            hw.recycle();
            return bm;
        } catch (Throwable t) { Hook.log("depth capture: ", t); releaseMirror(); return null; }
    }

    static double[] estimate(android.graphics.Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int[] px = new int[w * h]; b.getPixels(px, 0, w, 0, 0, w, h);
        float[] lum = new float[w * h];
        for (int i = 0; i < px.length; i++) { int c = px[i]; lum[i] = 0.3f * ((c >> 16) & 255) + 0.59f * ((c >> 8) & 255) + 0.11f * (c & 255); }
        float[] tmp = new float[w * h], bl = new float[w * h]; int R = 1;
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { float s = 0; int n = 0;
            for (int k = -R; k <= R; k++) { int xx = x + k; if (xx >= 0 && xx < w) { s += lum[y * w + xx]; n++; } } tmp[y * w + x] = s / n; }
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { float s = 0; int n = 0;
            for (int k = -R; k <= R; k++) { int yy = y + k; if (yy >= 0 && yy < h) { s += tmp[yy * w + x]; n++; } } bl[y * w + x] = s / n; }
        float lo = g("aodwp_clock_mask_lo", 10), hi = g("aodwp_clock_mask_hi", 26), mid = (lo + hi) / 2f;
        java.util.ArrayList<float[]> pts = new java.util.ArrayList<>();
        for (int x = 1; x < w - 1; x++) for (int y = 1; y < h - 10; y++) {      // top limb, scanning down
            if (bl[y * w + x] < hi) continue;
            boolean ok = true; for (int k = 1; k <= 10; k++) if (bl[(y + k) * w + x] < lo) { ok = false; break; }
            if (ok) { int yy = y; while (yy > 0 && bl[(yy - 1) * w + x] >= mid) yy--;
                float a0 = bl[(yy - 1 < 0 ? 0 : yy - 1) * w + x], a1 = bl[yy * w + x];
                float fy = yy - (a1 - mid) / Math.max(1e-3f, a1 - a0);
                pts.add(new float[]{x + 0.5f, fy}); }
            break;
        }
        for (int y = 1; y < h - 1; y++) for (int x = w - 2; x > 10; x--) {      // right limb, scanning left
            if (bl[y * w + x] < hi) continue;
            boolean ok = true; for (int k = 1; k <= 10; k++) if (bl[y * w + x - k] < lo) { ok = false; break; }
            if (ok && x < w - 3) { int xx = x; while (xx < w - 1 && bl[y * w + xx + 1] >= mid) xx++;
                float a0 = bl[y * w + Math.min(w - 1, xx + 1)], a1 = bl[y * w + xx];
                float fx = xx + (a1 - mid) / Math.max(1e-3f, a1 - a0);
                pts.add(new float[]{fx + 0.5f, y + 0.5f}); }
            break;
        }
        double[] c = fit(pts);
        for (int it = 0; it < 2 && c != null; it++) {
            final double[] cc = c;
            java.util.Collections.sort(pts, new java.util.Comparator<float[]>() { public int compare(float[] a, float[] q) {
                return Double.compare(Math.abs(Math.hypot(a[0] - cc[0], a[1] - cc[1]) - cc[2]), Math.abs(Math.hypot(q[0] - cc[0], q[1] - cc[1]) - cc[2])); } });
            pts = new java.util.ArrayList<>(pts.subList(0, Math.max(6, pts.size() * 7 / 10)));
            c = fit(pts);
        }
        if (c == null || c[2] < 8 || pts.size() < 10) return null;
        c[2] += g("aodwp_clock_mask_grow", 0) / 10.0;
        return c;
    }
}
