package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.View;

import java.io.ByteArrayOutputStream;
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

/**
 * v52 depth clock: the lock clock goes behind the wallpaper's subject.
 * A background thread captures the wallpaper layer (static or live, via the existing mirror capture in Clock), runs
 * Depth Anything V2 Small (assets/da2s_q8.onnx, int8, ONNX Runtime + XNNPACK; 252 px wide still / 196 live), keeps what is
 * nearer than the background (Otsu cut), refines the edges with a guided filter against the captured frame, and
 * publishes an ALPHA_8 subject mask in screen space. CosClock.drawLock cuts the clock with it
 * (DST_OUT), ramped by the AOD->lock spring, so on AOD the clock is in front and it slides behind as it stretches.
 * Static wallpapers: one inference, then a cheap change check every ~0.8 s. Live wallpapers: continuous, as fast as the net runs (~4-8 fps),
 * only while the lock screen is visible. Never runs on AOD or with the screen off.
 * Keys (Settings.Global): aodwp_clock_depth (0 off / 1 on), _depth_scale (capture downscale, 4), _depth_ms (min ms
 * between live inferences, 66), _depth_cut (% of Otsu, 50), _depth_band (x100, 4), _depth_w / _depth_live_w (252/196), _depth_r (guided radius px, 4),
 * _depth_smooth (live temporal blend %, 45), _depth_fade (ms mask fade-in, 260), _depth_thr (threads, 2), _depth_xnn (0).
 */
final class DepthClock {
    static int g(String k, int d) { return Lucent.g(k, d); }
    static boolean on() { return g("aodwp_clock_depth", 0) == 1; }
    static float cl(float x) { return x < 0f ? 0f : (x > 1f ? 1f : x); }

    // masks: ALPHA_8, screen space / scale
    static volatile Bitmap mask, mPrev;            // continuous: newest + previous, crossfaded over curIv ms from curAt
    static volatile long curAt; static volatile int curIv = 300;
    static volatile Bitmap[] tlM;                  // v57: the wake animation, recorded once, baked once, replayed at frame rate
    static volatile long[] tlT;                    //      keyframe times in ms since the first awake frame
    static volatile boolean tlOk;
    static boolean tlLive, tlLiveN;
    static float[] tlSig;
    static volatile float sx = 1f, sy = 1f;
    static volatile long readyAt, wakeAt;          // first mask ever (fade-in) / first awake frame of this wake
    static volatile boolean running, broken;
    static WeakReference<View> view;
    static Handler h;
    static OrtEnvironment env;
    static OrtSession sess;
    static String inName;
    static long lastPub, seenWake, recFor;
    static float[] sig, prev, recSig;
    static int pw, ph, still, recStill;
    static boolean live, liveWp;
    static volatile float cover;
    static final java.util.ArrayList<Bitmap> recF = new java.util.ArrayList<>();
    static final java.util.ArrayList<Long> recT = new java.util.ArrayList<>();
    static final java.util.ArrayList<float[]> recS = new java.util.ArrayList<>();
    static float recMax;
    static final Bitmap[] RING = new Bitmap[3];
    static int ring;
    // v57 readability: the lock clock is stretched less when the subject would hide too much of it
    static volatile float gL, gR, gTop, gSize, gHA, gHL;
    static volatile boolean gDirty;
    static volatile float lockH = -1f;
    static float[] rdM; static int rdW, rdH; static boolean rdNew; static long rdAt;
    static final Paint LP = new Paint(), P0 = new Paint(Paint.FILTER_BITMAP_FLAG), P1 = new Paint(Paint.FILTER_BITMAP_FLAG), MP = new Paint(Paint.FILTER_BITMAP_FLAG);
    static {
        LP.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
        MP.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
        P1.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));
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
        catch (Throwable t) { Hook.log("depth status: " + t); }
    }

    // ---------- draw side (UI thread) ----------

    /** Every lock-clock frame. wake = CosClock's 0 (AOD) .. 1 (lock) spring, unlock = 0..1 to home. */
    static float amount(View v, float wake, float unlock, boolean awake) {
        if (!on()) { broken = false; return 0f; }   // toggling off/on retries after a failure
        if (broken) return 0f;
        long now = SystemClock.uptimeMillis();
        if (awake) { if (wakeAt == 0) wakeAt = now; request(v); } else wakeAt = 0;
        if (mask == null && !tlOk) return 0f;
        if (readyAt == 0) readyAt = now;
        float f = cl((now - readyAt) / (float) Math.max(1, g("aodwp_clock_depth_fade", 260)));
        float w = cl(wake);
        w = w * w * (3f - 2f * w);
        float a = w * f * (1f - cl(unlock));
        if (a > 0f && (f < 1f || moving(now))) v.postInvalidateOnAnimation();
        return a;
    }

    static boolean moving(long now) {
        long wa = wakeAt; long[] T = tlT;
        if (tlOk && T != null && wa != 0 && now - wa < T[T.length - 1] + 20) return true;
        return mPrev != null && now - curAt < curIv;
    }

    /** Mask pair for this frame: K0 blended towards K1 by KT. */
    static Bitmap K0, K1; static float KT;
    static void pick(long now) {
        K1 = null; KT = 0f;
        long wa = wakeAt; long[] T = tlT; Bitmap[] M = tlM;
        if (tlOk && T != null && M != null && wa != 0) {
            long dt = now - wa; int n = T.length;
            if (dt < T[n - 1]) {
                if (dt <= T[0]) { K0 = M[0]; return; }
                int k = 0; while (T[k + 1] <= dt) k++;
                K0 = M[k]; K1 = M[k + 1]; KT = (dt - T[k]) / (float) Math.max(1, T[k + 1] - T[k]);
                return;
            }
        }
        Bitmap m = mask, p = mPrev;
        K0 = m;
        if (p != null && p != m) { float t = (now - curAt) / (float) Math.max(1, curIv); if (t < 1f) { K0 = p; K1 = m; KT = cl(t); } }
    }

    /** Inside the saveLayer that holds the clock: punch the subject out of it (two masks crossfaded on the GPU). */
    static void cut(View v, Canvas cv, float a) {
        if (a <= 0f) return;
        pick(SystemClock.uptimeMillis());
        Bitmap m0 = K0, m1 = K1; float t = KT;
        if (m0 == null) return;
        if (m1 != null && t >= 0.998f) { m0 = m1; m1 = null; }
        else if (m1 != null && t <= 0.002f) m1 = null;
        v.getLocationOnScreen(LOC);
        if (m1 == null) {
            int sc = cv.save();
            cv.translate(-LOC[0], -LOC[1]); cv.scale(sx, sy);
            MP.setAlpha(Math.round(255 * a));
            cv.drawBitmap(m0, 0, 0, MP);
            cv.restoreToCount(sc);
            return;
        }
        LP.setAlpha(Math.round(255 * a));
        int sc = cv.saveLayer(null, LP);                 // layer = lerp(m0, m1, t), then DST_OUT into the clock
        cv.translate(-LOC[0], -LOC[1]); cv.scale(sx, sy);
        P0.setAlpha(Math.round(255 * (1f - t)));
        cv.drawBitmap(m0, 0, 0, P0);
        P1.setAlpha(Math.round(255 * t));
        cv.drawBitmap(m1, 0, 0, P1);
        cv.restoreToCount(sc);
    }

    /** Lock-pose clock rectangle on screen (CosClock.pose), for the readability limit. */
    static void geom(float l, float r, float top, float size, float ha, float hl) {
        if (Math.abs(l - gL) + Math.abs(r - gR) + Math.abs(top - gTop) + Math.abs(size - gSize) + Math.abs(ha - gHA) + Math.abs(hl - gHL) > 4f) {
            gL = l; gR = r; gTop = top; gSize = size; gHA = ha; gHL = hl; gDirty = true;
        }
    }
    /** HGHT the lock clock should stretch to (hl when depth is off or the subject leaves it readable). */
    static float lockHght(float hl) {
        if (!on()) return hl;
        float x = lockH;
        return x < 0f ? hl : Math.min(hl, x);
    }

    // ---------- worker ----------

    static void request(View v) {
        if (running || broken) return;
        if (!v.isShown()) return;
        view = new WeakReference<>(v);
        if (sctx == null) sctx = v.getContext().getApplicationContext();
        if (h == null) { HandlerThread t = new HandlerThread("aodwp-depthnn"); t.start(); h = new Handler(t.getLooper()); }
        running = true;
        if (sess == null && mask == null && !tlOk) status("starting");
        h.post(TICK);
    }

    static final Runnable TICK = new Runnable() { public void run() {
        View v = view == null ? null : view.get();
        boolean ia = v != null && Clock.interactive(v);
        if (v == null || !v.isShown() || !ia || !on()) {
            if (!ia) wakeAt = 0;
            running = false; live = false; still = 0; recFor = 0; dropRec();
            h.removeCallbacks(RELEASE); h.postDelayed(RELEASE, 120000);   // free the net's memory when idle; masks stay
            return;
        }
        h.removeCallbacks(RELEASE);
        long wa = wakeAt, delay = 800;
        if (wa == 0) { h.postDelayed(this, 16); return; }
        try {
            DisplayMetrics dm = v.getResources().getDisplayMetrics();
            int s = Math.max(2, g("aodwp_clock_depth_scale", 4));
            Rect scr = new Rect(0, 0, dm.widthPixels, dm.heightPixels);
            long dt = SystemClock.uptimeMillis() - wa;
            if (wa != seenWake) {                       // a new wake: record its animation unless it is already baked
                seenWake = wa; dropRec(); recFor = 0;
                if (!tlOk && !liveWp && g("aodwp_clock_depth_replay", 1) == 1) { recFor = wa; recStill = 0; recMax = 0f; }
            }
            long end = tlOk ? tlT[tlT.length - 1] + 300 : 0;
            if (recFor == wa) delay = record(v, dm, scr, s, dt);
            else if (tlOk && dt < end) delay = end - dt;  // replaying: nothing to compute
            else if (tlOk && !tlLive) {
                {
                    Bitmap fr = Clock.captureScaled(scr, 1f / s);
                    if (fr != null) {
                        if (diff(sigOf(fr), tlSig) > 2f) {
                            tlOk = false; tlM = null; tlT = null; liveWp = false; prev = null; sig = null;
                            status("wallpaper changed: new mask now, wake animation re-recorded on the next wake");
                            delay = 0;
                        }
                        fr.recycle();
                    }
                }
            } else {
                Bitmap fr = Clock.captureScaled(scr, 1f / s);
                if (fr == null) { delay = 500; status("no wallpaper capture (see LSPosed log: 'depth capture')"); }
                else {
                    float[] q = sigOf(fr);
                    boolean changed = sig == null || diff(q, sig) > 1.2f;
                    sig = q;
                    if (changed) { still = 0; if (mask != null) live = true; } else if (++still > 4) live = false;
                    if (changed || mask == null) {
                        if (sess == null && !init(v.getContext())) { running = false; fr.recycle(); return; }
                        long t0 = SystemClock.uptimeMillis();
                        Bitmap nm = compute(fr, dm, live, live, true);
                        long t1 = SystemClock.uptimeMillis();
                        curIv = (int) Math.max(120, Math.min(900, lastPub == 0 ? 300 : t1 - lastPub));
                        mPrev = mask; curAt = t1; mask = nm; lastPub = t1;
                        status("mask ok, " + (t1 - t0) + " ms, " + (live ? "live" : "still") + ", subject " + Math.round(cover * 100) + "% of screen");
                        v.postInvalidateOnAnimation();
                    }
                    fr.recycle();
                    delay = live ? Math.max(0, g("aodwp_clock_depth_ms", 66) - (SystemClock.uptimeMillis() - lastPub)) : 800;
                }
            }
            long now = SystemClock.uptimeMillis();
            if ((gDirty || rdNew) && now - rdAt > (live ? 2000 : 0)) { readable(); rdAt = now; rdNew = false; v.postInvalidateOnAnimation(); }
        } catch (Throwable t) {
            status("error: " + t);
            if (t instanceof LinkageError) { broken = true; running = false; return; }
            delay = 1000;
        }
        h.postDelayed(this, Math.max(0, delay));
    }};

    /** One recording step of the wake animation; bakes every keyframe once the wallpaper settles. Returns the delay. */
    static long record(View v, DisplayMetrics dm, Rect scr, int s, long t) throws Throwable {
        int key = Math.max(16, g("aodwp_clock_depth_key_ms", 50));
        Bitmap fr = Clock.captureScaled(scr, 1f / s);
        if (fr == null) { recFor = 0; dropRec(); status("no wallpaper capture (see LSPosed log: 'depth capture')"); return 500; }
        float[] q = sigOf(fr);
        // v58: settled = no change against the frame ~250 ms earlier (slow zooms move little per frame), after >= 0.8 s
        int back = Math.max(1, Math.round(250f / key));
        float d = recS.size() >= back ? diff(q, recS.get(recS.size() - back)) : 1e9f;
        if (recS.size() > 0) recMax = Math.max(recMax, diff(q, recS.get(recS.size() - 1)));
        recS.add(q);
        Bitmap f2 = fr.copy(Bitmap.Config.RGB_565, false); fr.recycle();
        recF.add(f2); recT.add(t);
        if (t > g("aodwp_clock_depth_rec_min", 800) && d < 0.5f) recStill++; else recStill = 0;
        boolean settled = recStill >= 3, tooLong = t > g("aodwp_clock_depth_rec_ms", 4000),
                full = recF.size() >= g("aodwp_clock_depth_keys", 80);
        if (!(settled || tooLong || full)) {
            status("recording the wake animation, " + recF.size() + " frames");
            return Math.max(0, key - (SystemClock.uptimeMillis() - recFor - t));
        }
        recFor = 0;
        tlLiveN = !settled;                             // still moving after the wake part: continuous masks afterwards
        int n = recF.size() - (settled ? 2 : 0);       // the last two frames repeat the settled one
        if (n < 1) { dropRec(); return 800; }
        if (sess == null && !init(v.getContext())) { dropRec(); running = false; return 800; }
        long b0 = SystemClock.uptimeMillis();
        Bitmap[] M = new Bitmap[n]; long[] T = new long[n];
        for (int i = 0; i < n; i++) T[i] = recT.get(i);
        M[n - 1] = compute(recF.get(n - 1), dm, false, false, false);   // the settled pose first: usable right away
        float[] fm = rdM; int fw = rdW, fh = rdH;
        tlOk = false; mPrev = null; mask = M[n - 1];
        status("baking the wake animation: 1/" + n);
        v.postInvalidateOnAnimation();
        for (int i = 0; i < n - 1; i++) {
            M[i] = compute(recF.get(i), dm, false, false, false);
            status("baking the wake animation: " + (i + 2) + "/" + n);
        }
        rdM = fm; rdW = fw; rdH = fh; rdNew = true;
        tlSig = sigOf(recF.get(n - 1));
        tlM = M; tlT = T; tlLive = tlLiveN; tlOk = true;
        dropRec();
        status("mask ok, wake animation baked: " + n + " masks over " + T[n - 1] + " ms, motion " + Math.round(recMax * 10) / 10f + " (" + (SystemClock.uptimeMillis() - b0) / 1000 + " s), subject " + Math.round(cover * 100) + "% of screen");
        return 800;
    }

    static void dropRec() {
        for (Bitmap b : recF) b.recycle();
        recF.clear(); recT.clear(); recS.clear(); recSig = null;
    }

    static final Runnable RELEASE = new Runnable() { public void run() {
        if (running) return;
        try { if (sess != null) sess.close(); } catch (Throwable ignored) {}
        sess = null; prev = null;
        Hook.log("depth session released (idle)");
    }};

    /** Cheap 24x48 luminance signature. */
    static float[] sigOf(Bitmap fr) {
        Bitmap sm = Bitmap.createScaledBitmap(fr, 24, 48, true);
        int[] px = new int[24 * 48];
        sm.getPixels(px, 0, 24, 0, 0, 24, 48);
        sm.recycle();
        float[] q = new float[px.length];
        for (int i = 0; i < px.length; i++) { int c = px[i]; q[i] = 0.3f * ((c >> 16) & 255) + 0.59f * ((c >> 8) & 255) + 0.11f * (c & 255); }
        return q;
    }
    static float diff(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) return 1e9f;
        float d = 0; for (int i = 0; i < a.length; i++) d += Math.abs(a[i] - b[i]);
        return d / a.length;
    }

    /** Picks the tallest lock HGHT (down to the AOD one) whose clock box is at most _depth_read % covered by the subject. */
    static void readable() {
        gDirty = false;
        float[] m = rdM;
        int lim = g("aodwp_clock_depth_read", 25);
        float size = gSize;
        if (m == null || lim >= 100 || size <= 0f) { lockH = -1f; return; }
        int w = rdW, hh = rdH;
        float hl = gHL, ha = Math.min(gHA, hl);
        int x0 = Math.max(0, Math.min(w - 1, (int) (gL / sx))), x1 = Math.max(x0 + 1, Math.min(w, (int) Math.ceil(gR / sx)));
        float top = gTop / sy;
        float[] row = new float[hh];
        for (int y = 0; y < hh; y++) { float a = 0; for (int x = x0; x < x1; x++) a += m[y * w + x]; row[y] = a / (x1 - x0); }
        float best = ha;
        for (float hg = hl; hg >= ha; hg -= 10f) {
            int y0 = Math.max(0, (int) top), y1 = Math.min(hh, (int) (top + CosClock.em(hg) * size / sy));
            if (y1 <= y0) { best = hg; break; }
            double a = 0; for (int y = y0; y < y1; y++) a += row[y];
            if (a / (y1 - y0) * 100 <= lim) { best = hg; break; }
        }
        lockH = best >= hl - 0.5f ? -1f : best;
        Hook.log("depth readability: lock height " + (int) best + " (of " + (int) hl + ")");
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
                } catch (Throwable e) { Hook.log("depth xnnpack: " + e); }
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

    /** fr: wallpaper frame at screen/scale. Runs the depth net, cuts near-vs-far, refines, publishes the mask. */
    static Bitmap compute(Bitmap fr, DisplayMetrics dm, boolean fast, boolean smooth, boolean inRing) throws Throwable {
        int w = fr.getWidth(), hh = fr.getHeight();
        // --- input: Depth Anything V2 wants multiples of 14; smaller while the wallpaper moves (live), sharper when still
        int iw = fast ? g("aodwp_clock_depth_live_w", 196) : g("aodwp_clock_depth_w", 252);
        iw = Math.max(70, iw / 14 * 14);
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
        // relative inverse depth -> 0..1 (1 = nearest)
        float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
        for (float f : out) { if (f < lo) lo = f; if (f > hi) hi = f; }
        float rg = Math.max(1e-6f, hi - lo);
        for (int i = 0; i < n; i++) out[i] = (out[i] - lo) / rg;
        // near/far cut: a fraction of Otsu's threshold (the background - sky, far walls - sits below it), soft band
        float cut = otsu(out) * g("aodwp_clock_depth_cut", 50) / 100f, band = g("aodwp_clock_depth_band", 4) / 100f;
        for (int i = 0; i < n; i++) { float x = (out[i] - (cut - band)) / Math.max(1e-3f, 2 * band); x = x < 0 ? 0 : (x > 1 ? 1 : x); out[i] = x * x * (3 - 2 * x); }
        int N_W = iw, N_H = ih;
        // --- upsample to the frame (bilinear) and refine with a guided filter on the frame's luminance
        float[] m = resize(out, N_W, N_H, w, hh);
        int[] fp = new int[w * hh];
        fr.getPixels(fp, 0, w, 0, 0, w, hh);
        float[] I = new float[w * hh];
        for (int i = 0; i < fp.length; i++) { int c = fp[i]; I[i] = (0.3f * ((c >> 16) & 255) + 0.59f * ((c >> 8) & 255) + 0.11f * (c & 255)) / 255f; }
        m = guided(I, m, w, hh, Math.max(1, g("aodwp_clock_depth_r", 4)), 1e-3f);
        for (int i = 0; i < m.length; i++) m[i] = m[i] < 0 ? 0 : (m[i] > 1 ? 1 : m[i]);
        // --- live: temporal smoothing against flicker
        if (smooth && prev != null && pw == w && ph == hh) {
            float b = g("aodwp_clock_depth_smooth", 45) / 100f;
            for (int i = 0; i < m.length; i++) m[i] = m[i] * (1 - b) + prev[i] * b;
        }
        prev = m; pw = w; ph = hh;
        double cv = 0; for (float f : m) cv += f; cover = (float) (cv / m.length);
        // --- publish into a ring of ALPHA_8 bitmaps (the UI thread may still be drawing the previous one)
        byte[] bytes = new byte[w * hh];
        for (int i = 0; i < m.length; i++) bytes[i] = (byte) Math.round(Math.max(0f, Math.min(1f, m[i])) * 255);
        Bitmap bm;
        if (inRing) {
            ring = (ring + 1) % RING.length;
            bm = RING[ring];
            if (bm == null || bm.getWidth() != w || bm.getHeight() != hh) { bm = Bitmap.createBitmap(w, hh, Bitmap.Config.ALPHA_8); RING[ring] = bm; }
        } else bm = Bitmap.createBitmap(w, hh, Bitmap.Config.ALPHA_8);
        int stride = bm.getRowBytes();
        if (stride == w) bm.copyPixelsFromBuffer(ByteBuffer.wrap(bytes));
        else { byte[] pad = new byte[stride * hh]; for (int y = 0; y < hh; y++) System.arraycopy(bytes, y * w, pad, y * stride, w); bm.copyPixelsFromBuffer(ByteBuffer.wrap(pad)); }
        sx = dm.widthPixels / (float) w; sy = dm.heightPixels / (float) hh;
        if (!fast) { rdM = m; rdW = w; rdH = hh; rdNew = true; }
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
