package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.DrawableWrapper;
import android.os.Build;
import android.view.View;
import android.view.ViewParent;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * HyperOS 3 style frosted glass for the Nothing launcher (live SurfaceFlinger blur).
 * Third-party widgets: LauncherAppWidgetHostView background is wrapped by GlassBg.
 * Nothing cards + folder icon + open folder: FrostedBackdropDrawable.draw is taken over
 * (before Lucent's own hook, so a surface is never blurred twice).
 * Keys (Settings.Global ints): aodwp_hglass (1), _radius (dp, 50), _corner (dp, 20), _wa (% widget tint, 70),
 * _fa (% folder tint, light 55), _fradius (dp, 30), _stroke (1), _hilite (1), _clip (1), _cards (1),
 * _folder (1), _other (0), _dark (1 = night variant), _tint (ARGB override of widget blur colour, -1 = off).
 * ColorOS 17 (CosFolder.on(), aodwp_cos_folders): folder plate tint aodwp_cos_ftint (-1 = OPPO oplus_folder_bg_dark #66e0e0e0),
 * aodwp_cos_fcorner (dp, 0 = Nothing's radius); aodwp_cos_edge (1): OPPO's AGSL gradient edge stroke (launcher
 * GradientStrokeShader / SystemUI m187: near line a .35, far line a .20, width aodwp_cos_edge_w/10 dp = 2dp) replaces
 * the HyperOS top highlight + 1dp stroke on every glass surface.
 */
class HyperGlass {
    static final int W = 0, F = 1;

    static int g(String k, int d) { return Lucent.g(k, d); }
    static boolean on() { return g("aodwp_hglass", 1) == 1; }

    // ---- BackgroundBlurDrawable plumbing, shared with BigGlass ----
    // vriOf / stateFor / newBlur / blurRadius / setBlurCorner / setBlurColor wrap ViewRootImpl.createBackgroundBlurDrawable()
    // and its setters (reflection cached once per class). Per-frame callers only touch setters when a value changed,
    // using the allocation-free ARG array. The blur region punches a hole and ignores ancestor alpha/scale: callers gate it.
    static Method mVri, mRadius, mCorner, mColor, mCreate;
    static final Object[] NOARGS = new Object[0];
    static Class<?> blurCls;
    static boolean logged;

    static final class St { WeakReference<Object> vri; Drawable blur; int lr = -1, lc = 1; float lk = -1f; }
    static final WeakHashMap<Drawable, St> STATES = new WeakHashMap<>();
    static volatile WeakReference<Object> lastVri;
    static final ThreadLocal<Object> CUR_FOLDER = new ThreadLocal<>();
    static Field fFolderView, fRadiusF, fPaintF;

    static float dp(Context c, float v) { return v * c.getResources().getDisplayMetrics().density; }

    static boolean night(Context c) {
        if (g("aodwp_hglass_dark", 1) != 1) return false;
        try { return (c.getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES; } catch (Throwable t) { return false; }
    }

    static Object vriOf(View v) {
        try {
            if (v == null) return null;
            if (mVri == null) mVri = View.class.getMethod("getViewRootImpl");
            Object o = mVri.invoke(v, NOARGS);
            if (o != null) { WeakReference<Object> l = lastVri; if (l == null || l.get() != o) lastVri = new WeakReference<>(o); } // no per-frame allocation
            return o;
        } catch (Throwable t) { return null; }
    }

    /** SRC_OVER composition of ARGB layers (each alpha scaled by pct/100) into a single ARGB colour. */
    static int compose(int[] layers, int pct) {
        float a = 0, c[] = {0, 0, 0}; // premultiplied accum
        for (int l : layers) {
            float la = Color.alpha(l) / 255f * pct / 100f;
            if (la > 1f) la = 1f;
            a = la + a * (1 - la);
            c[0] = Color.red(l) * la + c[0] * (1 - la);
            c[1] = Color.green(l) * la + c[1] * (1 - la);
            c[2] = Color.blue(l) * la + c[2] * (1 - la);
        }
        if (a <= 0f) return 0;
        return Color.argb(Math.round(a * 255), Math.round(c[0] / a), Math.round(c[1] / a), Math.round(c[2] / a));
    }

    static int blurColor(int kind, boolean night) {
        if (kind == F && CosFolder.on()) {
            int t = g("aodwp_cos_ftint", -1);
            return t != -1 ? t : 0x66e0e0e0; // OplusLauncher colors.xml oplus_folder_bg_dark / folder_bg_dark_wallpaper
        }
        if (kind == F) {
            int[] l = night ? new int[]{0x66777777, 0x33747474, 0x33000000}
                            : new int[]{0xe6747474, 0x99525252, 0x33d1d1d1};
            return compose(l, night ? 100 : g("aodwp_hglass_fa", 55));
        }
        int ov = g("aodwp_hglass_tint", -1);
        if (ov != -1) return ov;
        // HyperOS widget stack: #66e6e6e6 (linear light) + #99ffffff (SRC_OVER); LAB lift (#99c7e000) not reproducible.
        int[] l = night ? new int[]{0x66c8c8cc, 0x99f0f0f4, 0x30000010} : new int[]{0x66e6e6e6, 0x99ffffff};
        return compose(l, g("aodwp_hglass_wa", 70));
    }

    static void blurMethods(Drawable b) throws Throwable {
        if (blurCls != b.getClass() || mRadius == null) {
            blurCls = b.getClass();
            mRadius = blurCls.getMethod("setBlurRadius", int.class);
            mCorner = blurCls.getMethod("setCornerRadius", float.class);
            mColor = blurCls.getMethod("setColor", int.class);
        }
    }

    static St stateFor(Drawable key, St st, Object vri) throws Throwable {
        if (st == null) st = new St();
        Object cur = st.vri == null ? null : st.vri.get();
        if (st.blur == null || cur != vri) {
            if (mCreate == null) mCreate = vri.getClass().getMethod("createBackgroundBlurDrawable");
            Drawable b = (Drawable) mCreate.invoke(vri);
            blurMethods(b);
            st.blur = b;
            st.vri = new WeakReference<>(vri);
            st.lr = -1; st.lc = 1; st.lk = -1f;
        }
        return st;
    }

    // ---- allocation-free setters for per-frame use (CosFolder): boxed ints come from a table, args array reused ----
    static Integer[] INTS;
    static final Object[] ARG = new Object[1];
    static Integer boxed(int v) {
        if (v < 0) v = 0;
        if (INTS == null) { INTS = new Integer[1024]; for (int i = 0; i < INTS.length; i++) INTS[i] = i; }
        return v < INTS.length ? INTS[v] : Integer.valueOf(v);
    }
    /** New BackgroundBlurDrawable for a ViewRootImpl, transparent colour (callers draw their own tint). */
    static Drawable newBlur(Object vri, float corner) throws Throwable {
        if (mCreate == null) mCreate = vri.getClass().getMethod("createBackgroundBlurDrawable");
        Drawable b = (Drawable) mCreate.invoke(vri);
        blurMethods(b);
        mCorner.invoke(b, corner);
        mColor.invoke(b, 0);
        return b;
    }
    static void blurRadius(Drawable b, int px) throws Throwable { ARG[0] = boxed(px); mRadius.invoke(b, ARG); ARG[0] = null; }
    static void setBlurCorner(Drawable b, float px) throws Throwable { ARG[0] = px; mCorner.invoke(b, ARG); ARG[0] = null; }
    static void setBlurColor(Drawable b, int argb) throws Throwable { ARG[0] = argb; mColor.invoke(b, ARG); ARG[0] = null; }

    /** Live glass drawables (Nothing frosted + wrapped widget backgrounds) so CosFolder can re-record them while home fades.
     *  Returns the count, or -needed when out is too small. */
    static final WeakHashMap<Drawable, Boolean> GBS = new WeakHashMap<>();
    static int snapshot(Drawable[] out) {
        int n = 0, need = 0;
        try {
            for (Drawable d : STATES.keySet()) { if (d == null) continue; if (n < out.length) out[n++] = d; need++; }
            for (Drawable d : GBS.keySet()) { if (d == null) continue; if (n < out.length) out[n++] = d; need++; }
        } catch (Throwable t) { Hook.log("glass snapshot: " + t); }
        return need > out.length ? -need : n;
    }

    /** Product of the view's and its ancestors' alpha (only used while CosFolder fades the home screen). */
    static float effAlpha(View v) {
        float a = 1f; Object o = v;
        for (int i = 0; i < 16 && o instanceof View; i++) {
            a *= ((View) o).getAlpha();
            if (a <= 0f) return 0f;
            o = ((View) o).getParent();
        }
        return a;
    }

    // ---- OPPO glass edge highlight: port of the launcher's GradientStrokeShader (RBox corner type) ----
    static final String EDGE_SRC =
            "uniform float2 u_size;uniform float u_corner;uniform float u_ratio;"
            + "uniform float u_nw;uniform float u_na;uniform float2 u_nf;"
            + "uniform float u_fw;uniform float u_fa;uniform float2 u_ff;"
            + "float RBox(float2 p,float2 b,float r){float2 q=abs(p)-b+r;return min(max(q.x,q.y),0.)+length(max(q,0.))-r;}"
            + "half4 main(float2 fc){"
            + "float2 hs=u_size*0.5;float2 pos=fc-hs;"
            + "float2 dr=normalize(pos+float2(0.0001,0.0001));float2 da=abs(dr);"
            + "float2 pn=min(float2(da.xy*hs.yx/max(float2(.001),da.yx)),hs)*sign(dr);"
            + "float2 sym=float2(-hs.y,hs.x);"
            + "float flag=mix(-1.,1.,step(u_ratio,.5))*dot(sym,pn);"
            + "float tot=u_size.x+u_size.y;"
            + "float dpt=tot*min(u_ratio,1.-u_ratio)*2.;"
            + "float2 rr=abs(pn-hs);float dps=rr.x+rr.y;"
            + "float dn=mix(dpt+dps,abs(dpt-dps),step(0.,flag));dn=min(2.*tot-dn,dn);"
            + "float na=u_na*smoothstep((u_nf.x+u_nf.y)*tot,u_nf.x*tot,dn);"
            + "float fa=u_fa*smoothstep((u_ff.x+u_ff.y)*tot,u_ff.x*tot,tot-dn);"
            + "float sdf=RBox(pos,hs,min(u_corner,min(hs.x,hs.y)));"
            + "float nl=1.-smoothstep(0.,-u_nw,sdf);float fl=1.-smoothstep(0.,-u_fw,sdf);"
            + "float a=clamp(na*nl+fa*fl,0.,1.)*smoothstep(0.,-1.5,sdf);"
            + "return half4(a,a,a,a);}";
    static final int EN = 12;
    static final int[] EW = new int[EN], EH = new int[EN];
    static final float[] ER = new float[EN];
    static final Object[] ES = new Object[EN];
    static int eNext; static float eLw = -1f; static boolean edgeBroken;
    static final Paint EP = new Paint();

    /** One compiled shader per distinct (w, h, corner): uniforms never change after creation, alpha goes through the paint. */
    static RuntimeShader edgeShader(int w, int h, float r, float lw) {
        if (lw != eLw) { eLw = lw; for (int i = 0; i < EN; i++) ES[i] = null; }
        for (int i = 0; i < EN; i++) if (ES[i] != null && EW[i] == w && EH[i] == h && ER[i] == r) return (RuntimeShader) ES[i];
        RuntimeShader s = new RuntimeShader(EDGE_SRC);
        float r0 = Math.min(r, Math.min(w, h) / 2f), tot = w + h;
        // AGSLGradientStrokeParam.calculateChangeRatio: ratio = .5 + (w/2)*.5/(w+h); fade = (w-2r)/2(w+h), fade2 = min(5r, ...)/2(w+h)
        float ratio = 0.5f + (w / 2f) * 0.5f / tot;
        float f1 = (w - 2f * r0) * 0.5f / tot;
        float f13 = 5f * r0; if ((w - 2f * r0) + f13 > tot) f13 = tot - (w - 2f * r0);
        float f2 = f13 * 0.5f / tot;
        s.setFloatUniform("u_size", w, h);
        s.setFloatUniform("u_corner", r);
        s.setFloatUniform("u_ratio", ratio);
        s.setFloatUniform("u_nw", lw); s.setFloatUniform("u_na", 0.35f); s.setFloatUniform("u_nf", f1, f2);
        s.setFloatUniform("u_fw", lw); s.setFloatUniform("u_fa", 0.20f); s.setFloatUniform("u_ff", f1, f2);
        int i = eNext; eNext = (eNext + 1) % EN;
        ES[i] = s; EW[i] = w; EH[i] = h; ER[i] = r;
        return s;
    }

    static boolean drawEdge(Canvas cv, Rect bounds, float corner, int alpha, float dens) {
        if (edgeBroken || Build.VERSION.SDK_INT < 33 || !cv.isHardwareAccelerated()) return false;
        try {
            int w = bounds.width(), h = bounds.height();
            RuntimeShader s = edgeShader(w, h, Math.round(corner * 2f) / 2f, g("aodwp_cos_edge_w", 20) / 10f * dens);
            EP.setShader(s);
            EP.setAlpha(alpha);
            int sc = cv.save();
            cv.translate(bounds.left, bounds.top);
            cv.drawRect(0, 0, w, h, EP);
            cv.restoreToCount(sc);
            EP.setShader(null);
            return true;
        } catch (Throwable t) { edgeBroken = true; Hook.log("glass edge: " + t); return false; }
    }

    static final Paint P = new Paint(Paint.ANTI_ALIAS_FLAG);
    static final RectF R = new RectF();

    /**
     * Draws the glass for one surface. Returns false if nothing was drawn (caller should fall back).
     * bounds in canvas space; corner in px; alpha 0..255.
     */
    static boolean paint(Canvas cv, Rect bounds, float corner, int kind, View v, Context c, St[] holder, int alpha, Object key) {
        final int alpha0 = alpha;   // v120: own alpha (the view system adds the ancestors' alpha to what we draw)
        if (CosFolder.FADING && v != null) alpha = Math.round(alpha * effAlpha(v));
        if (bounds.width() <= 0 || bounds.height() <= 0 || alpha <= 0) return true;
        boolean cos = CosFolder.on();
        if (kind == F && cos) { int fc = g("aodwp_cos_fcorner", 0); if (fc > 0) corner = dp(c, fc); }
        boolean nt = night(c);
        float maxC = Math.min(bounds.width(), bounds.height()) / 2f;
        if (corner > maxC) corner = maxC;
        int col = blurColor(kind, nt);
        boolean live = cv.isHardwareAccelerated() && Lucent.live();
        Object vri = live ? (v != null ? vriOf(v) : null) : null;
        if (live && vri == null) { WeakReference<Object> w = lastVri; vri = w == null ? null : w.get(); }
        boolean blurred = false, sg = false;
        // v120: live per-surface blur layer (follows the surface's transform and fade every frame); tint drawn here
        // v121: own shader glass on static wallpapers (blur + vibrancy + grain + rim bend), tint included
        if (v != null && ShaderGlass.on() && ShaderGlass.ready(c)) {
            int sr = Math.round(dp(c, kind == F ? g("aodwp_hglass_fradius", 30) : g("aodwp_hglass_radius", 50)));
            if (ShaderGlass.draw(cv, v, bounds, corner, col, alpha0 / 255f, sr)) { blurred = true; sg = true; if (key != null) LiveBlur.drop(key); }
        }
        if (!blurred && live && v != null && key != null && LiveBlur.on()) {
            int lr = Math.round(dp(c, kind == F ? g("aodwp_hglass_fradius", 30) : g("aodwp_hglass_radius", 50)));
            if (LiveBlur.track(key, v, cv, bounds, corner, lr, alpha0 / 255f)) {
                P.setShader(null); P.setStyle(Paint.Style.FILL);
                P.setColor(Color.argb(Color.alpha(col) * alpha0 / 255, Color.red(col), Color.green(col), Color.blue(col)));
                R.set(bounds); cv.drawRoundRect(R, corner, corner, P);
                blurred = true;
            }
        }
        if (!blurred && vri != null) {
            try {
                St st = stateFor(null, holder[0], vri);
                holder[0] = st;
                Drawable b = st.blur;
                b.setBounds(bounds);
                // only touch the (boxing) reflective setters when a value changes
                if (st.lk != corner) { st.lk = corner; mCorner.invoke(b, corner); }
                int r = Math.round(dp(c, kind == F ? g("aodwp_hglass_fradius", 30) : g("aodwp_hglass_radius", 50)));
                if (st.lr != r) { st.lr = r; blurRadius(b, r); }
                if (st.lc != col) { st.lc = col; mColor.invoke(b, col); }
                b.setAlpha(alpha);
                b.draw(cv);
                blurred = true;
            } catch (Throwable t) { Hook.log("glass blur: " + t); }
        }
        if (!blurred) {
            // fallback: opaque-ish tint like HyperOS' no-blur fallback (#ffffff / #1a1a1b)
            int fb = kind == F ? ((col & 0xffffff) | (Math.max(Color.alpha(col), 0xcc) << 24))
                    : (nt ? 0xd91a1a1b : 0xd9ffffff);
            P.setShader(null); P.setStyle(Paint.Style.FILL);
            P.setColor(Color.argb(Color.alpha(fb) * alpha / 255, Color.red(fb), Color.green(fb), Color.blue(fb)));
            R.set(bounds); cv.drawRoundRect(R, corner, corner, P);
        }
        if (!logged) { logged = true; Hook.log("glass drawing kind=" + kind + " blurred=" + blurred + " col=" + Integer.toHexString(col) + " r=" + corner + " cos=" + cos); }
        float dens = c.getResources().getDisplayMetrics().density;
        if (sg) return true;   // v123: shader glass carries its own rim
        if (cos && g("aodwp_cos_edge", 1) == 1 && drawEdge(cv, bounds, corner, alpha, dens)) return true;
        // soft top highlight
        if (g("aodwp_hglass_hilite", 1) == 1) {
            int ha = (kind == F ? 0x22 : 0x38) * alpha / 255;
            P.setStyle(Paint.Style.FILL);
            P.setShader(new LinearGradient(0, bounds.top, 0, bounds.top + bounds.height() * 0.55f,
                    Color.argb(ha, 255, 255, 255), 0x00ffffff, Shader.TileMode.CLAMP));
            R.set(bounds); cv.drawRoundRect(R, corner, corner, P);
        }
        // 1dp inner stroke, gradient 0x66 -> 0x14 white
        if (g("aodwp_hglass_stroke", 1) == 1) {
            float sw = dens;
            P.setStyle(Paint.Style.STROKE); P.setStrokeWidth(sw);
            P.setShader(new LinearGradient(0, bounds.top, 0, bounds.bottom,
                    Color.argb(0x66 * alpha / 255, 255, 255, 255), Color.argb(0x14 * alpha / 255, 255, 255, 255), Shader.TileMode.CLAMP));
            R.set(bounds); R.inset(sw / 2f, sw / 2f);
            cv.drawRoundRect(R, Math.max(0, corner - sw / 2f), Math.max(0, corner - sw / 2f), P);
        }
        P.setShader(null); P.setStyle(Paint.Style.FILL);
        return true;
    }

    // ---- third-party widgets: wrapped host background ----
    static final class GlassBg extends DrawableWrapper {
        final St[] st = new St[1];
        GlassBg(Drawable inner) { super(inner); }
        @Override public void draw(Canvas c) {
            try {
                if (on() && g("aodwp_hglass_widgets", 1) == 1) {
                    Drawable.Callback cb = getCallback();
                    View v = cb instanceof View ? (View) cb : null;
                    Context ctx = v != null ? v.getContext() : Lucent.ctx();
                    if (ctx != null) {
                        int a = v == null || CosFolder.FADING ? 255 : Math.round(255 * v.getAlpha());
                        paint(c, getBounds(), dp(ctx, g("aodwp_hglass_corner", 20)), W, v, ctx, st, a, this);
                    }
                }
            } catch (Throwable t) { Hook.log("glassbg: " + t); }
            super.draw(c);
        }
    }

    static void ensure(View v) {
        try {
            if (!on() || g("aodwp_hglass_widgets", 1) != 1) return;
            Object tag = v.getTag();
            if (tag == null || !tag.getClass().getName().endsWith("LauncherAppWidgetInfo")) return;
            Drawable bg = v.getBackground();
            if (bg instanceof GlassBg) return;
            GlassBg gb = new GlassBg(bg == null ? new android.graphics.drawable.ColorDrawable(0) : bg);
            v.setBackground(gb);
            GBS.put(gb, Boolean.TRUE);
            vriOf(v);
        } catch (Throwable t) { Hook.log("glass ensure: " + t); }
    }

    static final android.view.ViewOutlineProvider OUT = new android.view.ViewOutlineProvider() {
        @Override public void getOutline(View view, android.graphics.Outline o) {
            o.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(view.getContext(), g("aodwp_hglass_corner", 20)));
        }
    };

    static boolean isFolderish(View v) {
        Object o = v;
        for (int i = 0; i < 12 && o != null; i++) {
            String n = o.getClass().getName();
            if (n.contains("Folder")) return true;
            if (n.contains("CardWidgetHostView")) return false;
            o = (o instanceof View) ? ((View) o).getParent() : null;
        }
        return false;
    }
    static boolean inCard(View v) {
        Object o = v;
        for (int i = 0; i < 14 && o != null; i++) {
            if (o.getClass().getName().contains("CardWidgetHostView")) return true;
            o = (o instanceof View) ? ((View) o).getParent() : null;
        }
        return false;
    }

    static void setPriority(XC_MethodHook h) {
        try {
            Field f = Class.forName("de.robv.android.xposed.callbacks.XCallback").getField("priority");
            f.setInt(h, 10000); // PRIORITY_HIGHEST: run before Lucent's hookDraw
        } catch (Throwable t) { Hook.log("glass prio: " + t); }
    }

    static void install(ClassLoader cl) {
        try {
            // 1) third-party widgets
            Class<?> host = XposedHelpers.findClassIfExists("com.android.launcher3.widget.LauncherAppWidgetHostView", cl);
            if (host != null) {
                XC_MethodHook h = new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) { ensure((View) p.thisObject); }
                };
                XposedBridge.hookMethod(host.getDeclaredMethod("onAttachedToWindow"), h);
                XposedBridge.hookMethod(host.getDeclaredMethod("onLayout", boolean.class, int.class, int.class, int.class, int.class), h);
                Class<?> base = XposedHelpers.findClassIfExists("com.android.launcher3.widget.BaseLauncherAppWidgetHostView", cl);
                if (base != null) {
                    XC_MethodHook clip = new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                View v = (View) p.thisObject;
                                if (on() && g("aodwp_hglass_clip", 1) == 1 && v.getBackground() instanceof GlassBg) {
                                    v.setOutlineProvider(OUT);
                                    v.setClipToOutline(true);
                                }
                            } catch (Throwable t) { Hook.log("glass clip: " + t); }
                        }
                    };
                    for (String m : new String[]{"enforceRoundedCorners", "resetRoundedCorners"}) {
                        try { XposedBridge.hookMethod(base.getDeclaredMethod(m), clip); } catch (Throwable t) { Hook.log("glass no " + m); }
                    }
                }
            } else Hook.log("glass: no LauncherAppWidgetHostView");

            // 2) VRI fallback
            try {
                Class<?> l = XposedHelpers.findClassIfExists("com.android.launcher3.Launcher", cl);
                if (l != null) XposedBridge.hookMethod(l.getDeclaredMethod("onResume"), new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try { vriOf(((android.app.Activity) p.thisObject).getWindow().getDecorView()); } catch (Throwable ignored) {}
                    }
                });
            } catch (Throwable t) { Hook.log("glass resume: " + t); }

            // 3) open-folder panel marker (com.nothing.launcher.folder.j, field f21316n = Folder view)
            try {
                Class<?> j = XposedHelpers.findClassIfExists("com.nothing.launcher.folder.j", cl);
                if (j != null) {
                    fFolderView = j.getDeclaredField("f21316n"); fFolderView.setAccessible(true);
                    XposedBridge.hookMethod(j.getDeclaredMethod("draw", Canvas.class), new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam p) { CUR_FOLDER.set(p.thisObject); }
                        @Override protected void afterHookedMethod(MethodHookParam p) { CUR_FOLDER.remove(); }
                    });
                }
            } catch (Throwable t) { Hook.log("glass folder marker: " + t); }

            // 4) Nothing cards, folder icon, open folder: take over FrostedBackdropDrawable.draw
            Class<?> d = XposedHelpers.findClassIfExists("com.nothing.commBase.frosted.stdview.FrostedBackdropDrawable", cl);
            if (d != null) {
                fRadiusF = d.getDeclaredField("clipRadius"); fRadiusF.setAccessible(true);
                try { fPaintF = d.getDeclaredField("paint"); fPaintF.setAccessible(true); } catch (Throwable ignored) {}
                XC_MethodHook dh = new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (!on()) return;
                            Canvas cv = (Canvas) p.args[0];
                            if (!cv.isHardwareAccelerated()) return;
                            Drawable self = (Drawable) p.thisObject;
                            View v = null; int kind = W; boolean take;
                            Object cb = self.getCallback();
                            while (cb instanceof Drawable) cb = ((Drawable) cb).getCallback();
                            Object folderJ = CUR_FOLDER.get();
                            if (cb instanceof View) {
                                v = (View) cb;
                                if (isFolderish(v)) { kind = F; take = g("aodwp_hglass_folder", 1) == 1; }
                                else if (inCard(v)) take = g("aodwp_hglass_cards", 1) == 1;
                                else take = g("aodwp_hglass_other", 0) == 1;
                            } else if (cb != null) { // PreviewBackground$1 (folder icon) -> this$0.mInvalidateDelegate
                                kind = F; take = g("aodwp_hglass_folder", 1) == 1;
                                try {
                                    Field o = cb.getClass().getDeclaredField("this$0"); o.setAccessible(true);
                                    Object pb = o.get(cb);
                                    Field iv = pb.getClass().getDeclaredField("mInvalidateDelegate"); iv.setAccessible(true);
                                    v = (View) iv.get(pb);
                                } catch (Throwable ignored) {}
                            } else if (folderJ != null) { // open-folder panel
                                kind = F; take = g("aodwp_hglass_folder", 1) == 1;
                                try { v = (View) fFolderView.get(folderJ); } catch (Throwable ignored) {}
                            } else take = false;
                            if (!take) return;
                            if (kind == F && v != null && folderJ == null) CosFolder.notePlate(v, self.getBounds());
                            Context c = v != null ? v.getContext() : Lucent.ctx();
                            if (c == null) return;
                            float r = fRadiusF.getFloat(self);
                            int a = 255;
                            if (fPaintF != null) a = ((Paint) fPaintF.get(self)).getAlpha();
                            St[] h = {STATES.get(self)};
                            if (paint(cv, self.getBounds(), r > 0 ? r : dp(c, g("aodwp_hglass_corner", 20)), kind, v, c, h, a, self)) {
                                STATES.put(self, h[0]);
                                p.setResult(null);
                            }
                        } catch (Throwable t) { Hook.log("glass frosted: " + t); }
                    }
                };
                setPriority(dh);
                XposedBridge.hookMethod(d.getDeclaredMethod("draw", Canvas.class), dh);
            } else Hook.log("glass: no FrostedBackdropDrawable");
            Hook.log("glass hooks ok");
            try { CosFolder.install(cl); } catch (Throwable t) { Hook.log("cosf: " + t); }
            try { BigGlass.install(cl); } catch (Throwable t) { Hook.log("bglass: " + t); }
        } catch (Throwable t) { Hook.log("glass install: " + t); }
    }
}
