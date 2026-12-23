package com.adrien.aodwallpaper2;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.view.View;
import android.view.ViewTreeObserver;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.WeakHashMap;

/**
 * v121 "ShaderGlass": our own frosted glass material (AGSL), ColorOS-like.
 *
 * The wallpaper (static) is kept as a small UNBLURRED texture (WallFrost.bmClear, 1/16 of the screen, the part the WM shows).
 * The shader blurs it itself, per pixel, every frame: 24-tap gaussian-weighted golden-angle disk with a per-pixel rotation
 * (the residual turns into fine grain, like real frost), then:
 *   saturation boost (ColorOS' vibrancy, which the system blur cannot do), brightness lift, tint (SRC_OVER),
 *   a little grain, and a lens bend near the rim (the background is pulled inward in a thin band along the edge).
 * Because it is ordinary view content it fades, scales and moves with its surface for free; while the surface moves on
 * screen it is re-recorded (pre-draw check of its window transform) so the background stays put behind it.
 * Live wallpapers / no texture: callers fall back to LiveBlur (system blur layer).
 *
 * Keys (Settings.Global ints): aodwp_sglass (1 on), _sat (% saturation, 160), _bright (% brightness, 104), _noise (x1000, 18),
 * _bend (dp x10, 60), _bendw (dp, 12), _blur (dp, 0 = same radius as the system path).
 */
final class ShaderGlass {
    static int g(String k, int d) { return Lucent.g(k, d); }
    static volatile boolean broken; static int fails;   // a failed draw falls back for that frame; the third disables
    static boolean on() { return !broken && g("aodwp_sglass", 1) == 1 && android.os.Build.VERSION.SDK_INT >= 33; }
    /** Static-wallpaper texture available (else: use the system blur path). */
    static boolean ready(android.content.Context c) {
        if (!WallFrost.inited) WallFrost.init(c);
        return WallFrost.state == WallFrost.READY && WallFrost.bmClear != null;
    }

    // v126: physical glass slab edge. Circular bevel of width u_bendw; per pixel a 3D normal, the view ray is refracted
    // through a slab of thickness u_bend (Snell, n=1.5) to pick the background, per-channel n for dispersion,
    // Schlick Fresnel mixes in a reflected environment, and two speculars (key light top-left, internal bounce bottom-right).
    static final String SRC =
            "uniform shader wall;"
            + "uniform float2 u_size;uniform float u_corner;uniform float u_sigma;"
            + "uniform float u_sat;uniform float u_bright;uniform float4 u_tint;uniform float u_noise;"
            + "uniform float u_bend;uniform float u_bendw;uniform float u_alpha;uniform float u_rim;uniform float u_disp;"
            + "uniform float u_mode;uniform float4 u_bl;uniform float4 u_mx;uniform float u_spec;"
            + "float RBox(float2 p,float2 b,float r){float2 q=abs(p)-b+r;return min(max(q.x,q.y),0.)+length(max(q,0.))-r;}"
            + "float3 blur24(float2 sp,float rot,float sg){float3 acc=float3(0.);float ws=0.;float s2=2.*sg*sg;"
            + "for(int i=0;i<24;i++){float fi=float(i);float rr=sqrt((fi+0.5)/24.)*2.5*sg;float a=fi*2.39996323+rot;"
            + "float w=exp(-rr*rr/s2);acc+=wall.eval(sp+rr*float2(cos(a),sin(a))).rgb*w;ws+=w;}return acc/ws;}"
            + "float3 blur8(float2 sp,float rot){float3 acc=float3(0.);float ws=0.;float s2=2.*u_sigma*u_sigma;"
            + "for(int i=0;i<8;i++){float fi=float(i);float rr=sqrt((fi+0.5)/8.)*2.2*u_sigma;float a=fi*2.39996323+rot;"
            + "float w=exp(-rr*rr/s2);acc+=wall.eval(sp+rr*float2(cos(a),sin(a))).rgb*w;ws+=w;}return acc/ws;}"
            + "float2 refr(float3 N,float eta){float3 R=refract(float3(0.,0.,-1.),N,eta);return R.xy/max(-R.z,0.25)*u_bend;}"
            + "half4 main(float2 fc){"
            + "float2 hs=u_size*0.5;float2 p=fc-hs;float r=min(u_corner,min(hs.x,hs.y));"
            + "float d=RBox(p,hs,r);"
            + "if(d>0.75)return half4(0.);"
            + "float2 e=float2(0.75,0.);"
            + "float2 n=float2(RBox(p+e.xy,hs,r)-RBox(p-e.xy,hs,r),RBox(p+e.yx,hs,r)-RBox(p-e.yx,hs,r));"
            + "n=n/max(length(n),1e-4);"
            + "float x=clamp(1.+d/max(u_bendw,1.),0.,1.);"
            + "float sl=x/sqrt(max(1.-x*x,0.03));"
            + "float3 N=normalize(float3(n*sl,1.));"
            + "float rot=fract(sin(dot(fc,float2(12.9898,78.233)))*43758.5453)*6.2831853;"
            + "float sg=max(1.,u_sigma*mix(1.,0.3,x*x));"
            + "float3 c=blur24(fc+refr(N,0.6667),rot,sg);"
            + "if(x>0.02&&u_disp>0.){"
            + "float cr=blur8(fc+refr(N,1./(1.5-0.03*u_disp)),rot).r;float cb=blur8(fc+refr(N,1./(1.5+0.03*u_disp)),rot).b;"
            + "c.r=mix(c.r,cr,x);c.b=mix(c.b,cb,x);}"
            + "float l=dot(c,float3(0.2126,0.7152,0.0722));"
            + "c=mix(float3(l),c,u_sat)*u_bright;"
            + "float3 dg=min(c/max(1.-u_bl.rgb,0.02),1.);"
            + "float3 ov=mix(2.*u_bl.rgb*c,1.-2.*(1.-u_bl.rgb)*(1.-c),step(0.5,c));"
            + "c=mix(c,mix(dg,ov,u_mode),u_bl.a);"
            + "c=mix(c,u_mx.rgb,u_mx.a);"
            + "c=mix(c,u_tint.rgb,u_tint.a);"
            + "c+=(fract(sin(dot(fc,float2(39.346,11.135)))*91532.53)-0.5)*u_noise;"
            // reflection: Fresnel-weighted environment (brighter sky above), key + bounce speculars
            // v127 polished glass: reflection = the real surroundings (background just outside the rim, brightened),
            // razor-thin speculars, dark hairline at the cut edge
            + "float3 Rv=reflect(float3(0.,0.,-1.),N);"
            + "float F=0.04+0.96*pow(1.-clamp(N.z,0.,1.),5.);"
            + "float3 rc=blur8(fc+n*(u_bendw*1.5),rot)*1.3+0.04;"
            + "c=mix(c,rc,clamp(F*u_rim,0.,0.85));"
            + "float sk=pow(max(dot(Rv,normalize(float3(-0.45,-0.75,0.5))),0.),90.);"
            + "float sb=pow(max(dot(Rv,normalize(float3(0.45,0.75,0.5))),0.),140.)*0.45;"
            + "c+=(sk+sb)*u_rim*u_spec*1.1*step(0.02,x);"
            + "c*=1.-0.28*u_rim*smoothstep(-1.4,-0.2,d);"
            + "float m=clamp(0.5-d,0.,1.)*u_alpha;"
            + "return half4(half3(clamp(c,0.,1.)*m),half(m));}";

    /** v139: optional texture + texel -> screen matrix set by the caller around draw() (LockWidgets, SystemUI only). */
    static Bitmap extTex; static final Matrix EXT = new Matrix();
    static RuntimeShader RS;
    static BitmapShader BS; static Bitmap bsFor;
    static final Paint SP = new Paint();
    static final Matrix M = new Matrix(), INV = new Matrix(), TM = new Matrix(), CHAIN = new Matrix();
    static boolean logged;

    /**
     * Draws the glass (blur + vibrancy + tint + grain + rim bend) into bounds b (canvas coords), clipped to its rounded rect.
     * tint = ARGB drawn over the blurred background (0 = none). alpha = the surface's own alpha 0..1. Returns false if not drawn.
     */
    static boolean draw(Canvas cv, View v, Rect b, float corner, int tint, float alpha, float blurPx) {
        if (!on() || v == null || !cv.isHardwareAccelerated() || b.width() <= 0 || b.height() <= 0) return false;
        Bitmap tex = extTex; final boolean ext = tex != null; boolean pan = false;
        if (!ext) {
            tex = WallFrost.bmPan; pan = tex != null && g("aodwp_sglass_pan", 1) == 1;
            if (!pan) tex = WallFrost.bmClear;
            if (tex == null || WallFrost.state != WallFrost.READY) return false;
        }
        try {
            if (RS == null) RS = new RuntimeShader(SRC);
            if (BS == null || bsFor != tex) { BS = new BitmapShader(tex, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP); bsFor = tex; }
            // texel -> screen -> drawing space (inverse of: drawing -> canvas (cm) -> view chain -> window)
            cv.getMatrix(TM);
            WallFrost.chain(v, CHAIN);
            M.setTranslate(b.left, b.top); M.postConcat(TM); M.postConcat(CHAIN);
            if (!M.invert(INV)) return false;
            if (ext) TM.set(EXT);   // v139: caller's texture (SystemUI lock widgets: the lock wallpaper), texel -> screen
            else if (pan) {   // texel -> displayed wallpaper -> screen at the launcher's current offset
                float pw = WallFrost.panW, ph = WallFrost.panH;
                TM.setScale(pw / tex.getWidth(), ph / tex.getHeight());
                TM.postTranslate(-WallFrost.xo * Math.max(0f, pw - WallFrost.scrW), -WallFrost.yo * Math.max(0f, ph - WallFrost.scrH));
            } else TM.setScale(WallFrost.scrW / (float) tex.getWidth(), WallFrost.scrH / (float) tex.getHeight());
            TM.postConcat(INV);
            BS.setLocalMatrix(TM);
            RS.setInputShader("wall", BS);
            float den = v.getResources().getDisplayMetrics().density;
            int ob = g("aodwp_sglass_blur", 9);   // v122: clear glass, background stays readable
            float sigma = (ob > 0 ? ob * den : blurPx) / 2f;
            RS.setFloatUniform("u_size", b.width(), b.height());
            RS.setFloatUniform("u_corner", corner);
            RS.setFloatUniform("u_sigma", Math.max(1f, sigma));
            RS.setFloatUniform("u_sat", g("aodwp_sglass_sat", 114) / 100f);
            RS.setFloatUniform("u_bright", g("aodwp_sglass_bright", 100) / 100f);
            RS.setFloatUniform("u_tint", Color.red(tint) / 255f, Color.green(tint) / 255f, Color.blue(tint) / 255f, Color.alpha(tint) / 255f * g("aodwp_sglass_tint", 0) / 100f);
            RS.setFloatUniform("u_noise", g("aodwp_sglass_noise", 0) / 1000f);
            RS.setFloatUniform("u_bend", g("aodwp_sglass_bend", 120) / 10f * den);
            RS.setFloatUniform("u_bendw", g("aodwp_sglass_bendw", 7) * den);
            RS.setFloatUniform("u_alpha", Math.max(0f, Math.min(1f, alpha)));
            boolean dark = (v.getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES;
            int md = g("aodwp_sglass_mat", dark ? 2 : 1);              // 0 none, 1 light (dodge), 2 dark (overlay)
            int bl = md == 1 ? 0xFF37393E : md == 2 ? 0xA3737373 : 0;   // blend layer colour (ARGB)
            int mx = md == 1 ? 0x3D2E3033 : md == 2 ? 0x33999999 : 0;   // mix layer colour (ARGB)
            float bs = g("aodwp_sglass_dodge", 55) / 100f;
            RS.setFloatUniform("u_mode", md == 2 ? 1f : 0f);
            RS.setFloatUniform("u_bl", Color.red(bl) / 255f, Color.green(bl) / 255f, Color.blue(bl) / 255f, Color.alpha(bl) / 255f * bs);
            RS.setFloatUniform("u_mx", Color.red(mx) / 255f, Color.green(mx) / 255f, Color.blue(mx) / 255f, Color.alpha(mx) / 255f * g("aodwp_sglass_mix", 70) / 100f);
            RS.setFloatUniform("u_rim", g("aodwp_sglass_rim", 100) / 100f);
            RS.setFloatUniform("u_spec", g("aodwp_sglass_spec", 0) / 100f);   // v145: the white specular streak, off by default
            RS.setFloatUniform("u_disp", g("aodwp_sglass_disp", 100) / 100f);
            SP.setShader(RS);
            int s = cv.save();
            try { cv.translate(b.left, b.top); cv.drawRect(0, 0, b.width(), b.height(), SP); }
            finally { cv.restoreToCount(s); SP.setShader(null); }
            watch(v);
            if (!logged) { logged = true; Hook.log("sglass drawing b=" + b.toShortString() + " tex=" + tex.getWidth() + "x" + tex.getHeight() + " pan=" + pan + " xo=" + WallFrost.xo + " sigma=" + sigma); }
            return true;
        } catch (Throwable t) { if (++fails >= 3) broken = true; RS = null; BS = null; Hook.log("sglass " + fails + ": ", t); return false; }
    }

    // ---- keep the sampled background in place while the surface moves: re-record when its window transform changes ----
    static final WeakHashMap<View, float[]> LAST = new WeakHashMap<>();
    static final WeakHashMap<ViewTreeObserver, Boolean> VTOS = new WeakHashMap<>();
    static final ArrayList<View> TMP = new ArrayList<>();
    static final ViewTreeObserver.OnPreDrawListener PRE = new ViewTreeObserver.OnPreDrawListener() {
        @Override public boolean onPreDraw() {
            try {
                TMP.clear(); TMP.addAll(LAST.keySet());
                for (int i = 0; i < TMP.size(); i++) {
                    View v = TMP.get(i);
                    if (v == null) continue;
                    if (!v.isAttachedToWindow()) { LAST.remove(v); continue; }
                    float[] l = LAST.get(v);
                    if (l == null) continue;
                    boolean off = l[9] != WallFrost.offGen; l[9] = WallFrost.offGen;
                    if (WallFrost.moved(v, l) | off) v.invalidate();
                }
                TMP.clear();
            } catch (Throwable t) { Hook.log("sglass pre: ", t); }
            return true;
        }
    };
    /** wallpaper offset changed (any thread): redraw every live glass surface, also ones that did not move (dock, hotseat) */
    static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
    static volatile boolean offPosted;
    static final Runnable OFF = new Runnable() { @Override public void run() {
        offPosted = false;
        try {
            TMP.clear(); TMP.addAll(LAST.keySet());
            for (int i = 0; i < TMP.size(); i++) { View v = TMP.get(i); if (v != null && v.isAttachedToWindow()) v.invalidate(); }
            TMP.clear();
        } catch (Throwable ignored) {}
    } };
    static void offsetChanged() {
        if (offPosted) return; offPosted = true;
        MAIN.postAtFrontOfQueue(OFF);
    }
    static void watch(View v) {
        float[] l = LAST.get(v);
        if (l == null) { l = new float[10]; LAST.put(v, l); }
        l[9] = WallFrost.offGen;
        WallFrost.moved(v, l);                       // store the transform this recording was made with
        ViewTreeObserver o = v.getViewTreeObserver();
        if (o.isAlive() && !VTOS.containsKey(o)) { o.addOnPreDrawListener(PRE); VTOS.put(o, Boolean.TRUE); }
    }
}
