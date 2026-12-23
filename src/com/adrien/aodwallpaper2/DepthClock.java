package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.View;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

import de.robv.android.xposed.XposedHelpers;

/**
 * v82 depth clock, still image wallpapers only: the lock clock goes behind the wallpaper's subject.
 * The subject mask is computed ONCE per image, from the ImageWallpaper bitmap itself (not a screen capture), in image
 * space, and cached on disk (SystemUI cache dir), so later locks and SystemUI restarts need no inference at all.
 * Every frame the mask is mapped to the screen exactly like the wallpaper is shown: the page offset you locked from
 * (mPendingX/YOffset of the surface) and the window manager zoom (mZoom), so it stays on the subject on every page
 * and through the wake zoom. Live wallpapers: off (status says so).
 * Keys: aodwp_clock_depth (0/1), _depth_cut (% of Otsu, 50), _depth_band (x100, 4), _depth_w (net input width, 336),
 * _depth_r (guided radius, 4), _depth_fade (ms, 260), _depth_thr (threads, 2), _depth_xnn (0).
 */
final class DepthClock {
    static int g(String k, int d) { return Lucent.g(k, d); }
    static boolean on() { return g("aodwp_clock_depth", 0) == 1; }
    static float cl(float x) { return x < 0f ? 0f : (x > 1f ? 1f : x); }

    static volatile Bitmap mask;                   // ALPHA_8, covers maskCrop (v84: the part of the wallpaper bitmap the WM shows)
    static volatile Rect maskCrop;                 // bitmap pixels
    static volatile Bitmap maskSrc;                // engine bitmap it was made from
    static volatile String maskKey;                // params it was made with
    static volatile long readyAt;
    static volatile boolean running, broken;
    static Handler h;
    static WeakReference<View> view;
    static OrtEnvironment env;
    static OrtSession sess;
    static String inName;
    static final Paint MP = new Paint(Paint.FILTER_BITMAP_FLAG);
    static {
        MP.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT));
    }
    static final int[] LOC = new int[2];

    // ---------- status for the module app (Settings.Global aodwp_clock_depth_status) ----------
    static String lastStatus;
    static Context sctx;
    static void status(String st) {
        if (st.equals(lastStatus)) return;
        lastStatus = st;
        Hook.log("depth: " + st);
        Context c = sctx;
        if (c == null) return;
        try { android.provider.Settings.Global.putString(c.getContentResolver(), "aodwp_clock_depth_status",
                new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date()) + "  " + st); }
        catch (Throwable t) { Hook.log("depth status: ", t); }
    }

    static String params() {
        return g("aodwp_clock_depth_cut", 50) + "_" + g("aodwp_clock_depth_band", 4) + "_" + g("aodwp_clock_depth_r", 4) + "_" + g("aodwp_clock_depth_w", 336);
    }
    static Bitmap engineBitmap() {
        Object e = WallDim.ENG != null ? WallDim.ENG.get() : null;
        if (e == null) return null;
        try { Bitmap b = (Bitmap) XposedHelpers.getObjectField(e, "mBitmap"); return b == null || b.isRecycled() ? null : b; }
        catch (Throwable t) { return null; }
    }

    /** v84: the part of the engine bitmap the window manager actually shows (wide images are cropped to 2x the screen). */
    static Rect curCrop(Bitmap b, Object e) {
        Context c = sctx;
        if (b == null || e == null || c == null) return null;
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        return WpCrop.crop(c, WpCrop.which(e), b.getGenerationId(), b.getWidth(), b.getHeight(), Math.min(dm.widthPixels, dm.heightPixels), Math.max(dm.widthPixels, dm.heightPixels));
    }

    // ---------- draw side (UI thread) ----------

    /** Every lock-clock frame. wake = CosClock's 0 (AOD) .. 1 (lock) spring, unlock = 0..1 to home. */
    static float amount(View v, float wake, float unlock, boolean awake) {
        if (!on()) { broken = false; return 0f; }   // toggling off/on retries after a failure
        if (broken) return 0f;
        if (sctx == null) sctx = v.getContext().getApplicationContext();
        if (!WallDim.handles()) { status("depth works with still image wallpapers only"); return 0f; }
        view = new WeakReference<>(v);
        request();
        Bitmap m = mask;
        Bitmap eb = engineBitmap();
        if (m == null || maskSrc != eb || maskCrop == null || !maskCrop.equals(curCrop(eb, WallDim.ENG.get()))) return 0f;
        long now = SystemClock.uptimeMillis();
        if (readyAt == 0) readyAt = now;
        float f = cl((now - readyAt) / (float) Math.max(1, g("aodwp_clock_depth_fade", 260)));
        float w = cl(wake);
        w = w * w * (3f - 2f * w);
        float a = w * f * (1f - cl(unlock));
        if (a > 0f && f < 1f) v.postInvalidateOnAnimation();
        return a;
    }

    static float lxo = -1, lyo = -1, lws = -1;
    private static final float[] MAPF = new float[7];
    /** Inside the saveLayer that holds the clock: punch the subject out, mapped like the wallpaper is shown now. */
    static void cut(View v, Canvas cv, float a) {
        if (a <= 0f) return;
        Bitmap m = mask;
        Object e = WallDim.ENG != null ? WallDim.ENG.get() : null;
        Rect f = WallDim.lastSurf;
        Rect mr = maskCrop;
        Bitmap ms = maskSrc;
        if (m == null || e == null || f == null || f.isEmpty() || mr == null || ms == null) return;
        DisplayMetrics dm = v.getResources().getDisplayMetrics();
        int W = dm.widthPixels, H = dm.heightPixels;
        float sw = f.width(), sh = f.height();
        float xo = 0.5f, yo = 0.5f, zoom = 1f;
        try { xo = XposedHelpers.getFloatField(e, "mPendingXOffset"); } catch (Throwable ignored) {}
        try { yo = XposedHelpers.getFloatField(e, "mPendingYOffset"); } catch (Throwable ignored) {}
        try { zoom = XposedHelpers.getFloatField(e, "mZoom"); } catch (Throwable ignored) {}
        float ws = 1f + (WallClock.maxScale() - 1f) * (1f - cl(zoom));
        WpCrop.map(e, f, W, H, xo, yo, MAPF);                     // v83: the WM's wallpaper crop, not the whole surface
        float sc = MAPF[0], ox = MAPF[1], oy = MAPF[2];
        if (xo != lxo || yo != lyo || Math.abs(ws - lws) > 1e-4f) {   // the wallpaper moves (wake zoom, page): follow it
            lxo = xo; lyo = yo; lws = ws;
            v.postInvalidateOnAnimation();
        }
        v.getLocationOnScreen(LOC);
        int s = cv.save();
        cv.translate(-LOC[0], -LOC[1]);
        cv.translate(W / 2f, H / 2f); cv.scale(ws, ws); cv.translate(-W / 2f, -H / 2f);
        cv.translate(-ox, -oy);
        cv.scale(sc, sc);                                         // surface px -> screen
        cv.scale(sw / ms.getWidth(), sh / ms.getHeight());       // bitmap px -> surface px
        cv.translate(mr.left, mr.top);                           // v84: the mask covers the shown crop only
        cv.scale(mr.width() / (float) m.getWidth(), mr.height() / (float) m.getHeight());
        MP.setAlpha(Math.round(255 * cl(a)));
        cv.drawBitmap(m, 0, 0, MP);
        cv.restoreToCount(s);
    }

    /** v82: the clock keeps the size the user set (the old readability shrink is gone). */
    static void geom(float l, float r, float top, float size, float ha, float hl) {}
    static float lockHght(float hl) { return hl; }

    // ---------- worker: one mask per image ----------

    static void request() {
        if (running || broken) return;
        Bitmap b = engineBitmap();
        if (b == null) return;
        Object eo = WallDim.ENG != null ? WallDim.ENG.get() : null;
        if (mask != null && maskSrc == b && params().equals(maskKey) && maskCrop != null && maskCrop.equals(curCrop(b, eo))) return;
        if (h == null) { HandlerThread t = new HandlerThread("aodwp-depthnn"); t.start(); h = new Handler(t.getLooper()); }
        running = true;
        h.post(JOB);
    }

    static final Runnable JOB = new Runnable() { public void run() {
        try { make(); }
        catch (Throwable t) {
            status("error: " + t);
            if (t instanceof LinkageError) broken = true;
        } finally {
            running = false;
            try { if (sess != null) sess.close(); } catch (Throwable ignored) {}
            sess = null;                                 // the net is only needed once per image: free its memory
        }
    }};

    static void make() throws Throwable {
        Bitmap b = engineBitmap();
        Context c = sctx;
        if (b == null || c == null) return;
        String pk = params();
        long t0 = SystemClock.uptimeMillis();
        // working frame: only the part of the image the window manager shows (a wide image is cropped to 2x the screen
        // width and slides inside that), at <= 560 px wide. The net then sees the visible content at full detail
        // instead of the whole panorama squeezed into 336 x ~100 px.
        int bw = b.getWidth(), bh = b.getHeight();
        Rect cr0 = curCrop(b, WallDim.ENG != null ? WallDim.ENG.get() : null);
        final Rect cr = cr0 == null ? new Rect(0, 0, bw, bh) : new Rect(cr0);
        float k = Math.min(1f, 560f / cr.width());
        int fw = Math.max(16, Math.round(cr.width() * k)), fh = Math.max(16, Math.round(cr.height() * k));
        Bitmap fr;
        try {
            Bitmap sw0 = b.getConfig() == Bitmap.Config.HARDWARE ? b.copy(Bitmap.Config.ARGB_8888, false) : b;
            Bitmap reg = (cr.left == 0 && cr.top == 0 && cr.width() == bw && cr.height() == bh) ? sw0 : Bitmap.createBitmap(sw0, cr.left, cr.top, cr.width(), cr.height());
            fr = Bitmap.createScaledBitmap(reg, fw, fh, true);
            if (reg != sw0 && reg != fr) reg.recycle();
            if (sw0 != b && sw0 != fr) sw0.recycle();
        }
        catch (Throwable t) { status("can't read the wallpaper: " + t); return; }
        if (fr.getConfig() != Bitmap.Config.ARGB_8888) { Bitmap x = fr.copy(Bitmap.Config.ARGB_8888, false); fr.recycle(); fr = x; }
        String key = bw + "x" + bh + "_" + cr.left + "." + cr.top + "." + cr.right + "." + cr.bottom + "_" + hash(fr) + "_" + pk;
        File cache = new File(c.getCacheDir(), "aodwp_depth_" + key + ".a8");
        Bitmap m = null;
        if (cache.length() > 8) {
            try {
                java.io.DataInputStream in = new java.io.DataInputStream(new java.io.BufferedInputStream(new java.io.FileInputStream(cache)));
                try {
                    int w = in.readInt(), hh = in.readInt();
                    byte[] bytes = new byte[w * hh];
                    in.readFully(bytes);
                    m = a8(bytes, w, hh);
                } finally { in.close(); }
            } catch (Throwable t) { Hook.log("depth cache read: ", t); m = null; }
        }
        boolean cached = m != null;
        if (m == null) {
            if (!init(c)) { fr.recycle(); return; }
            m = compute(fr);
            try {
                File[] old = c.getCacheDir().listFiles();
                if (old != null) for (File f : old) if (f.getName().startsWith("aodwp_depth_") && !f.equals(cache)) f.delete();
                java.io.DataOutputStream os = new java.io.DataOutputStream(new java.io.BufferedOutputStream(new java.io.FileOutputStream(cache)));
                try { os.writeInt(m.getWidth()); os.writeInt(m.getHeight()); os.write(lastBytes); } finally { os.close(); }
            } catch (Throwable t) { Hook.log("depth cache write: ", t); }
        }
        fr.recycle();
        maskCrop = cr; mask = m; maskSrc = b; maskKey = pk; readyAt = 0;
        final View v = view == null ? null : view.get();
        if (v != null) v.postInvalidateOnAnimation();   // show it now, not at the next minute tick
        status("mask ok, " + (cached ? "from cache" : "computed") + " in " + (SystemClock.uptimeMillis() - t0) + " ms");
    }

    static int hash(Bitmap fr) {
        Bitmap s = Bitmap.createScaledBitmap(fr, 16, 16, true);
        int[] px = new int[256];
        s.getPixels(px, 0, 16, 0, 0, 16, 16);
        s.recycle();
        int hsh = 17;
        for (int p : px) hsh = hsh * 31 + ((p >> 4) & 0x0F0F0F);   // coarse: tolerant to re-decoding
        return hsh & 0x7fffffff;
    }

    // ---------- ONNX Runtime ----------

    static boolean init(Context c) {
        try {
            status("loading model...");
            Context mc = c.createPackageContext(Fp.MOD, 0);
            // Load the native libraries BEFORE any ORT class is touched: if OrtEnvironment's static init fails once,
            // the class stays dead (NoClassDefFoundError) for the life of SystemUI.
            String dir = mc.getApplicationInfo().nativeLibraryDir;
            String how;
            try {
                System.loadLibrary("onnxruntime");
                System.loadLibrary("onnxruntime4j_jni");
                how = "loadLibrary";
            } catch (Throwable e) {
                try {
                    System.load(dir + "/libonnxruntime.so");
                    System.load(dir + "/libonnxruntime4j_jni.so");
                    how = "path";
                } catch (Throwable e2) {
                    status("native libs failed: " + e2.getMessage() + " | dir=" + dir + " exists=" + new java.io.File(dir, "libonnxruntime.so").exists());
                    broken = true;
                    return false;
                }
            }
            manualInit();   // mark ORT as initialised so it never calls loadLibrary itself
            env = OrtEnvironment.getEnvironment();
            status("runtime loaded (" + how + ")");
            byte[] model;
            InputStream in = mc.getAssets().open("da2s_q8.onnx");
            try {
                ByteArrayOutputStream bo = new ByteArrayOutputStream(28 << 20);
                byte[] b = new byte[1 << 16]; int n;
                while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                model = bo.toByteArray();
            } finally { in.close(); }
            OrtSession.SessionOptions o = new OrtSession.SessionOptions();
            o.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            o.setIntraOpNumThreads(Math.max(1, g("aodwp_clock_depth_thr", 2)));
            if (g("aodwp_clock_depth_xnn", 0) == 1) {
                try {
                    HashMap<String, String> xo = new HashMap<>();
                    xo.put("intra_op_num_threads", String.valueOf(Math.max(1, g("aodwp_clock_depth_thr", 2))));
                    o.addXnnpack(xo);
                } catch (Throwable e) { Hook.log("depth xnnpack: ", e); }
            }
            long t0 = SystemClock.uptimeMillis();
            try { sess = env.createSession(model, o); }
            catch (Throwable xe) {   // XNNPACK can't build some kernels (bilinear resize): plain CPU EP instead
                status("xnnpack refused, using CPU");
                OrtSession.SessionOptions o2 = new OrtSession.SessionOptions();
                o2.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                o2.setIntraOpNumThreads(Math.max(1, g("aodwp_clock_depth_thr", 2)));
                sess = env.createSession(model, o2);
            }
            inName = sess.getInputNames().iterator().next();
            status("model loaded in " + (SystemClock.uptimeMillis() - t0) + " ms");
            return true;
        } catch (Throwable t) {
            status("model failed: " + t);
            broken = true;
            return false;
        }
    }

    /** Mirror of ai.onnxruntime.OnnxRuntime.init() after the two libraries were loaded with System.load. */
    static void manualInit() throws Throwable {
        Class<?> r = Class.forName("ai.onnxruntime.OnnxRuntime");
        Method base = r.getDeclaredMethod("initialiseAPIBase", int.class); base.setAccessible(true);
        Field fv = r.getDeclaredField("ORT_API_VERSION_14"); fv.setAccessible(true);
        int api = fv.getInt(null);
        long handle = (Long) base.invoke(null, api);
        if (handle == 0) throw new IllegalStateException("ORT api handle 0");
        set(r, "ortApiHandle", handle);
        try {
            Method tr = r.getDeclaredMethod("initialiseTrainingAPIBase", long.class, int.class); tr.setAccessible(true);
            long th = (Long) tr.invoke(null, handle, api);
            set(r, "ortTrainingApiHandle", th);
            set(r, "trainingEnabled", th != 0);
        } catch (Throwable ignored) {}
        Method pr = r.getDeclaredMethod("initialiseProviders", long.class); pr.setAccessible(true);
        set(r, "providers", pr.invoke(null, handle));
        Method ver = r.getDeclaredMethod("initialiseVersion"); ver.setAccessible(true);
        set(r, "version", ver.invoke(null));
        set(r, "loaded", true);
    }
    static void set(Class<?> c, String n, Object v) throws Throwable { Field f = c.getDeclaredField(n); f.setAccessible(true); f.set(null, v); }

    static FloatBuffer IN;
    static int inW, inH;

    /** fr: the wallpaper image (downscaled). Runs the depth net, cuts near-vs-far, refines, returns an ALPHA_8 mask. */
    static Bitmap compute(Bitmap fr) throws Throwable {
        int w = fr.getWidth(), hh = fr.getHeight();
        int iw = Math.max(70, g("aodwp_clock_depth_w", 336) / 14 * 14);
        int ih = Math.max(70, Math.round(iw * (float) hh / w / 14f) * 14);
        Bitmap in = Bitmap.createScaledBitmap(fr, iw, ih, true);
        int[] px = new int[iw * ih];
        in.getPixels(px, 0, iw, 0, 0, iw, ih);
        in.recycle();
        int n = iw * ih;
        if (IN == null || inW != iw || inH != ih) { IN = ByteBuffer.allocateDirect(3 * n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer(); inW = iw; inH = ih; }
        for (int i = 0; i < n; i++) {
            int c = px[i];
            IN.put(i, (((c >> 16) & 255) / 255f - 0.485f) / 0.229f);
            IN.put(n + i, (((c >> 8) & 255) / 255f - 0.456f) / 0.224f);
            IN.put(2 * n + i, ((c & 255) / 255f - 0.406f) / 0.225f);
        }
        IN.rewind();
        float[] out = new float[n];
        OnnxTensor t = OnnxTensor.createTensor(env, IN, new long[]{1, 3, ih, iw});
        try {
            OrtSession.Result r = sess.run(java.util.Collections.singletonMap(inName, t));
            try {
                FloatBuffer ob = ((OnnxTensor) r.get(0)).getFloatBuffer();
                ob.get(out, 0, Math.min(n, ob.remaining()));
            } finally { r.close(); }
        } finally { t.close(); }
        float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
        for (float f : out) { if (f < lo) lo = f; if (f > hi) hi = f; }
        float rg = Math.max(1e-6f, hi - lo);
        for (int i = 0; i < n; i++) out[i] = (out[i] - lo) / rg;
        float cut = otsu(out) * g("aodwp_clock_depth_cut", 50) / 100f, band = g("aodwp_clock_depth_band", 4) / 100f;
        for (int i = 0; i < n; i++) { float x = (out[i] - (cut - band)) / Math.max(1e-3f, 2 * band); x = x < 0 ? 0 : (x > 1 ? 1 : x); out[i] = x * x * (3 - 2 * x); }
        float[] m = resize(out, iw, ih, w, hh);
        int[] fp = new int[w * hh];
        fr.getPixels(fp, 0, w, 0, 0, w, hh);
        float[] I = new float[w * hh];
        for (int i = 0; i < fp.length; i++) { int c = fp[i]; I[i] = (0.3f * ((c >> 16) & 255) + 0.59f * ((c >> 8) & 255) + 0.11f * (c & 255)) / 255f; }
        m = guided(I, m, w, hh, Math.max(1, g("aodwp_clock_depth_r", 4)), 1e-3f);
        byte[] bytes = new byte[w * hh];
        for (int i = 0; i < m.length; i++) bytes[i] = (byte) Math.round(cl(m[i]) * 255);
        lastBytes = bytes;
        double cv = 0; for (float f : m) cv += cl(f);
        Hook.log("depth: subject covers " + Math.round(cv * 100 / m.length) + "% of the image");
        return a8(bytes, w, hh);
    }
    static byte[] lastBytes;
    static Bitmap a8(byte[] bytes, int w, int hh) {
        Bitmap bm = Bitmap.createBitmap(w, hh, Bitmap.Config.ALPHA_8);
        int stride = bm.getRowBytes();
        if (stride == w) bm.copyPixelsFromBuffer(ByteBuffer.wrap(bytes));
        else { byte[] pad = new byte[stride * hh]; for (int y = 0; y < hh; y++) System.arraycopy(bytes, y * w, pad, y * stride, w); bm.copyPixelsFromBuffer(ByteBuffer.wrap(pad)); }
        return bm;
    }

    static float otsu(float[] v) {
        int[] hist = new int[256];
        for (float f : v) hist[Math.max(0, Math.min(255, (int) (f * 255)))]++;
        long total = v.length; double sum = 0; for (int i = 0; i < 256; i++) sum += i * (double) hist[i];
        double sB = 0, best = -1; long wB = 0; int th = 128;
        for (int i = 0; i < 256; i++) {
            wB += hist[i]; if (wB == 0) continue; long wF = total - wB; if (wF == 0) break;
            sB += i * (double) hist[i];
            double mB = sB / wB, mF = (sum - sB) / wF, between = (double) wB * wF * (mB - mF) * (mB - mF);
            if (between > best) { best = between; th = i; }
        }
        return th / 255f;
    }

    static float[] resize(float[] s, int sw, int sh, int dw, int dh) {
        float[] d = new float[dw * dh];
        for (int y = 0; y < dh; y++) {
            float fy = (y + 0.5f) * sh / dh - 0.5f; int y0 = (int) Math.floor(fy); float ty = fy - y0;
            int ya = Math.max(0, Math.min(sh - 1, y0)), yb = Math.max(0, Math.min(sh - 1, y0 + 1));
            for (int x = 0; x < dw; x++) {
                float fx = (x + 0.5f) * sw / dw - 0.5f; int x0 = (int) Math.floor(fx); float tx = fx - x0;
                int xa = Math.max(0, Math.min(sw - 1, x0)), xb = Math.max(0, Math.min(sw - 1, x0 + 1));
                float top = s[ya * sw + xa] * (1 - tx) + s[ya * sw + xb] * tx;
                float bot = s[yb * sw + xa] * (1 - tx) + s[yb * sw + xb] * tx;
                d[y * dw + x] = top * (1 - ty) + bot * ty;
            }
        }
        return d;
    }

    /** He et al. guided filter (grey guide), O(n) box filters. */
    static float[] guided(float[] I, float[] p, int w, int h, int r, float eps) {
        int n = w * h;
        float[] mI = box(I, w, h, r), mP = box(p, w, h, r);
        float[] IP = new float[n], II = new float[n];
        for (int i = 0; i < n; i++) { IP[i] = I[i] * p[i]; II[i] = I[i] * I[i]; }
        float[] mIP = box(IP, w, h, r), mII = box(II, w, h, r);
        float[] a = IP, b = II;   // reuse
        for (int i = 0; i < n; i++) {
            float cov = mIP[i] - mI[i] * mP[i], var = mII[i] - mI[i] * mI[i];
            a[i] = cov / (var + eps);
            b[i] = mP[i] - a[i] * mI[i];
        }
        float[] ma = box(a, w, h, r), mb = box(b, w, h, r);
        float[] q = new float[n];
        for (int i = 0; i < n; i++) q[i] = ma[i] * I[i] + mb[i];
        return q;
    }

    static float[] box(float[] s, int w, int h, int r) {
        float[] t = new float[w * h], d = new float[w * h];
        for (int y = 0; y < h; y++) {
            int o = y * w; float acc = 0; int cnt = 0;
            for (int x = 0; x <= Math.min(r, w - 1); x++) { acc += s[o + x]; cnt++; }
            for (int x = 0; x < w; x++) {
                t[o + x] = acc / cnt;
                int add = x + r + 1, rem = x - r;
                if (add < w) { acc += s[o + add]; cnt++; }
                if (rem >= 0) { acc -= s[o + rem]; cnt--; }
            }
        }
        for (int x = 0; x < w; x++) {
            float acc = 0; int cnt = 0;
            for (int y = 0; y <= Math.min(r, h - 1); y++) { acc += t[y * w + x]; cnt++; }
            for (int y = 0; y < h; y++) {
                d[y * w + x] = acc / cnt;
                int add = y + r + 1, rem = y - r;
                if (add < h) { acc += t[add * w + x]; cnt++; }
                if (rem >= 0) { acc -= t[rem * w + x]; cnt--; }
            }
        }
        return d;
    }
}
