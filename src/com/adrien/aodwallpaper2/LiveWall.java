package com.adrien.aodwallpaper2;

import android.app.KeyguardManager;
import android.content.Context;
import android.database.ContentObserver;
import android.graphics.SurfaceTexture;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.display.DisplayManager;
import android.media.MediaPlayer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.wallpaper.WallpaperService;
import android.view.Choreographer;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * v87 live wallpapers: real 4K stock footage (Pexels, free licence), cropped to the screen, RIFE slow motion and a
 * seamless loop made on the PC, played by the hardware decoder into an OES texture and composed by one GLES2 shader.
 * States, like the HyperOS super wallpapers:
 *   AOD    : only the highlights of the frame glow in the theme's colour, playback paused.
 *   wake   : the colour comes back in a radial sweep from the lower middle, the camera settles from slightly close.
 *   lock   : wide view.  unlock (keyguardgoingaway / keyguard unlocked): the camera pushes in for the home screen.
 *   shade / overview (wallpaper zoom): zooms in and blurs.   Tilt: gyro parallax.
 * Clips live in Android/media/com.adrien.aodwallpaper2/live/<key>.mp4 (+ .json theme, .jpg poster).
 * Setting aodwp_lw_clip (global, string) picks the clip; the engine follows it live.
 */
public class LiveWall extends WallpaperService {
    static void log(String s) { android.util.Log.i("AODWP29", "live: " + s); }

    static File dir(Context c) {
        File[] m = c.getExternalMediaDirs();
        File base = (m != null && m.length > 0 && m[0] != null) ? m[0] : new File("/sdcard/Android/media/com.adrien.aodwallpaper2");
        return new File(base, "live");
    }

    @Override public Engine onCreateEngine() { return new E(); }

    static final String VS = "attribute vec2 a; varying vec2 v; void main(){ v = a * 0.5 + 0.5; gl_Position = vec4(a, 0.0, 1.0); }";
    static final String FS =
        "#extension GL_OES_EGL_image_external : require\n" +
        "precision mediump float;\n" +
        "uniform samplerExternalOES tex; uniform mat4 stm;\n" +
        "uniform vec2 sc; uniform vec2 off; uniform float sat; uniform float con; uniform vec3 tint; uniform vec3 aodTint;\n" +
        "uniform float aod; uniform float rev; uniform float dim; uniform float blur; uniform float asp;\n" +
        "varying vec2 v;\n" +
        "vec3 S(vec2 u) { return texture2D(tex, (stm * vec4(u, 0.0, 1.0)).xy).rgb; }\n" +
        "void main() {\n" +
        "  vec2 u = 0.5 + (v - 0.5) * sc + off;\n" +
        "  vec3 c = S(u);\n" +
        "  if (blur > 0.002) {\n" +
        "    vec2 d = vec2(blur * 0.010, blur * 0.010 / asp);\n" +
        "    c = (c * 2.0 + S(u + d) + S(u - d) + S(u + vec2(d.x, -d.y)) + S(u + vec2(-d.x, d.y)) + S(u + vec2(d.x * 2.0, 0.0)) + S(u - vec2(d.x * 2.0, 0.0))) / 8.0;\n" +
        "  }\n" +
        "  float l = dot(c, vec3(0.299, 0.587, 0.114));\n" +
        "  c = mix(vec3(l), c, sat); c = (c - 0.5) * con + 0.5; c *= tint;\n" +
        "  vec2 q = (v - 0.5) * vec2(1.0, 0.8); c *= 1.0 - dot(q, q) * 0.55;\n" +
        "  c *= dim;\n" +
        "  float hl = smoothstep(0.60, 0.95, l);\n" +
        "  vec3 a = aodTint * hl * hl * 0.55;\n" +
        "  vec2 rp = (v - vec2(0.5, 0.38)) * vec2(1.0, asp);\n" +
        "  float k = max(aod, smoothstep(rev - 0.25, rev, length(rp)));\n" +
        "  gl_FragColor = vec4(clamp(mix(c, a, k), 0.0, 1.0), 1.0);\n" +
        "}\n";

    class E extends Engine implements SurfaceTexture.OnFrameAvailableListener, SensorEventListener, Choreographer.FrameCallback, DisplayManager.DisplayListener {
        HandlerThread th; Handler h; Choreographer chor;
        EGLDisplay dpy = EGL14.EGL_NO_DISPLAY; EGLContext ctx = EGL14.EGL_NO_CONTEXT; EGLSurface surf = EGL14.EGL_NO_SURFACE;
        int prog, oes; SurfaceTexture st; Surface vsurf; MediaPlayer mp; FloatBuffer quad;
        int W = 1, H = 1; boolean visible, ready, pending, frameNew;
        String clip = ""; float vw = 9, vh = 20;
        float sat = 1, con = 1; float[] tint = {1, 1, 1}, aodTint = {0.6f, 0.9f, 1f};
        float aod, aodT, zoom, zoomS, home, homeT, wake = 1, tx, ty, gx, gy; long last, kgAt;
        SensorManager sm; Sensor rot; boolean sensOn; float bp = Float.NaN, br = Float.NaN;
        final float[] rm = new float[9], or = new float[3], stm = new float[16];
        ContentObserver obs; DisplayManager dm; KeyguardManager km;
        long mStart; float mDur; float mSpeed = -1;   // v87b: the footage only moves during transitions

        @Override public void onCreate(SurfaceHolder holder) {
            super.onCreate(holder);
            setTouchEventsEnabled(false);
            th = new HandlerThread("livewall"); th.start(); h = new Handler(th.getLooper());
            h.post(new Runnable() { public void run() { chor = Choreographer.getInstance(); } });
            sm = (SensorManager) getSystemService(SENSOR_SERVICE);
            rot = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
            km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            if (dm != null) dm.registerDisplayListener(this, h);
            obs = new ContentObserver(h) { @Override public void onChange(boolean self) { pickClip(); } };
            try { getContentResolver().registerContentObserver(Settings.Global.getUriFor("aodwp_lw_clip"), false, obs); } catch (Throwable ignored) {}
            // v87g: same pipeline as the super wallpapers: system_server tells us at the power press (before the keyguard shows)
            try {
                lockRx = new android.content.BroadcastReceiver() { @Override public void onReceive(android.content.Context c, android.content.Intent i) {
                    h.post(new Runnable() { public void run() { lockPress(); } }); } };
                android.content.IntentFilter f = new android.content.IntentFilter("fr.adrien.aodwp.WP_LOCK");
                if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(lockRx, f, android.content.Context.RECEIVER_EXPORTED); else registerReceiver(lockRx, f);
            } catch (Throwable t) { log("rx: " + t); }
        }
        android.content.BroadcastReceiver lockRx;
        long pressAt;
        /** Power pressed on home/app: one move home -> AOD look, timed with SystemUI's 700 ms scene. */
        void lockPress() {
            if (SystemClock.uptimeMillis() - pressAt < 1000) return;   // system_server and SystemUI both send it
            pressAt = SystemClock.uptimeMillis(); sleepAt = pressAt;
            log("power press -> aod");
            h.removeCallbacks(toAod);
            homeT = 0; aodT = 1; motion(1.0f); updatePlay(); req();
        }

        @Override public void onDestroy() {
            try { getContentResolver().unregisterContentObserver(obs); } catch (Throwable ignored) {}
            try { if (lockRx != null) unregisterReceiver(lockRx); } catch (Throwable ignored) {}
            if (dm != null) dm.unregisterDisplayListener(this);
            sync(new Runnable() { public void run() { teardown(); } });
            th.quitSafely();
            super.onDestroy();
        }

        void sync(final Runnable r) {
            final boolean[] done = {false};
            h.post(new Runnable() { public void run() { try { r.run(); } finally { synchronized (done) { done[0] = true; done.notifyAll(); } } } });
            synchronized (done) { long end = SystemClock.uptimeMillis() + 1500; while (!done[0]) { long w = end - SystemClock.uptimeMillis(); if (w <= 0) break; try { done.wait(w); } catch (InterruptedException e) { break; } } }
        }

        @Override public void onSurfaceCreated(final SurfaceHolder holder) {
            super.onSurfaceCreated(holder);
            h.post(new Runnable() { public void run() { try { initGL(holder.getSurface()); pickClip(); } catch (Throwable t) { log("init: " + t); } } });
        }
        @Override public void onSurfaceChanged(SurfaceHolder holder, int f, final int w, final int hh) {
            super.onSurfaceChanged(holder, f, w, hh);
            h.post(new Runnable() { public void run() { W = Math.max(1, w); H = Math.max(1, hh); req(); } });
        }
        @Override public void onSurfaceDestroyed(SurfaceHolder holder) {
            sync(new Runnable() { public void run() { teardown(); } });
            super.onSurfaceDestroyed(holder);
        }
        @Override public void onVisibilityChanged(final boolean v) {
            h.post(new Runnable() { public void run() { log("visible " + v); boolean was = visible; visible = v; if (v && !was && aodT < 1 && wake >= 1) motion(1.0f); updatePlay(); sensors(); if (v) { last = 0; req(); } } });
        }
        @Override public void onZoomChanged(final float z) {
            h.post(new Runnable() { public void run() { if (Math.abs(z - zoom) > 0.2f || z == 0f || z == 1f) log("zoom " + z); zoom = 0f; req(); } });   // v87e: no zoom/blur from the system zoom-out
        }
        @Override public Bundle onCommand(final String action, int x, int y, int z, Bundle extras, boolean res) {
            h.post(new Runnable() { public void run() {
                log("cmd " + action);
                if ("android.wallpaper.wakingup".equals(action)) wakeUp();
                else if ("android.wallpaper.goingtosleep".equals(action)) { if (SystemClock.uptimeMillis() - pressAt < 2500) return; sleepAt = SystemClock.uptimeMillis(); homeT = 0; motion(1.0f); h.removeCallbacks(toAod); h.postDelayed(toAod, 450); }
                else if ("android.wallpaper.keyguardgoingaway".equals(action)) {
                    if (SystemClock.uptimeMillis() - wakeAt < 900) { wake = 1f; }   // unlocked straight from AOD: no sweep under the fingerprint ring
                    if (homeT < 1) motion(1.3f); homeT = 1;
                }
                req();
            } });
            return null;
        }

        // ------------------------------------------------ display / keyguard state
        public void onDisplayAdded(int id) {}
        public void onDisplayRemoved(int id) {}
        public void onDisplayChanged(int id) {
            if (id != Display.DEFAULT_DISPLAY || dm == null) return;
            Display d = dm.getDisplay(id); if (d == null) return;
            int s = d.getState();
            log("display " + s + " visible=" + visible);
            boolean doze = s == Display.STATE_DOZE || s == Display.STATE_DOZE_SUSPEND || s == Display.STATE_OFF;
            if (isPreview()) doze = false;
            if (doze && aodT < 1) { aodT = 1; homeT = 0; }
            else if (!doze && aodT > 0) wakeUp();
            updatePlay(); sensors(); req();
        }
        long sleepAt, wakeAt;
        final Runnable toAod = new Runnable() { public void run() { if (sleepAt > wakeAt) { aodT = 1; updatePlay(); req(); } } };
        void wakeUp() { wakeAt = SystemClock.uptimeMillis(); h.removeCallbacks(toAod); aodT = 0; wake = 0; homeT = (km != null && !km.isKeyguardLocked()) ? 1 : 0; motion(1.8f); updatePlay(); }
        void motion(float sec) { mStart = SystemClock.uptimeMillis(); mDur = sec; mSpeed = -1; updatePlay(); req(); }
        boolean moving() { return mDur > 0 && SystemClock.uptimeMillis() - mStart < (long) (mDur * 1000); }

        // ------------------------------------------------ clip + theme
        void pickClip() {
            String want = null;
            try { want = Settings.Global.getString(getContentResolver(), "aodwp_lw_clip"); } catch (Throwable ignored) {}
            File d = dir(LiveWall.this);
            if (want == null || !new File(d, want + ".mp4").exists()) {
                String[] fs = d.list(); want = null;
                if (fs != null) { java.util.Arrays.sort(fs); for (String f : fs) if (f.endsWith(".mp4")) { want = f.substring(0, f.length() - 4); break; } }
            }
            if (want == null) { log("no clips in " + d); return; }
            if (want.equals(clip) && mp != null) return;
            clip = want; loadTheme(new File(d, want + ".json")); startVideo(new File(d, want + ".mp4"));
        }
        void loadTheme(File f) {
            sat = 1; con = 1; tint = new float[]{1, 1, 1}; aodTint = new float[]{0.6f, 0.9f, 1f};
            try {
                FileInputStream in = new FileInputStream(f); byte[] b = new byte[(int) f.length()]; int n = 0; while (n < b.length) { int r = in.read(b, n, b.length - n); if (r < 0) break; n += r; } in.close();
                JSONObject j = new JSONObject(new String(b, "UTF-8")); JSONObject g = j.optJSONObject("grade");
                if (g != null) { sat = (float) g.optDouble("sat", 1); con = (float) g.optDouble("con", 1); JSONArray t = g.optJSONArray("tint"); if (t != null) for (int i = 0; i < 3; i++) tint[i] = (float) t.optDouble(i, 1); }
                JSONArray a = j.optJSONArray("aod"); if (a != null) for (int i = 0; i < 3; i++) aodTint[i] = (float) a.optDouble(i, 1);
                log("theme " + j.optString("name"));
            } catch (Throwable t) { log("theme: " + t); }
        }
        void startVideo(File f) {
            if (!ready) return;
            stopVideo();
            try {
                prepped = false;
                mp = new MediaPlayer();
                mp.setDataSource(f.getAbsolutePath());
                mp.setSurface(vsurf); mp.setLooping(true); mp.setVolume(0f, 0f);
                mp.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() { public void onVideoSizeChanged(MediaPlayer m, int w, int hh) { if (w > 0 && hh > 0) { vw = w; vh = hh; } req(); } });
                mp.setOnPreparedListener(new MediaPlayer.OnPreparedListener() { public void onPrepared(MediaPlayer m) { prepped = true; try { m.seekTo(0, MediaPlayer.SEEK_CLOSEST); } catch (Throwable ignored) {} updatePlay(); } });
                mp.setOnErrorListener(new MediaPlayer.OnErrorListener() { public boolean onError(MediaPlayer m, int a, int b) { log("player error " + a + "/" + b); return true; } });
                mp.prepareAsync();
                log("clip " + f.getName());
            } catch (Throwable t) { log("video: " + t); }
        }
        void stopVideo() { prepped = false; if (mp != null) { try { mp.release(); } catch (Throwable ignored) {} mp = null; } }
        boolean prepped;
        boolean prepared() { return mp != null && prepped; }
        void updatePlay() {
            if (mp == null || !prepared()) return;
            boolean run = visible && aodT < 1 && moving();
            try { if (run && !mp.isPlaying()) mp.start(); else if (!run && mp.isPlaying()) mp.pause(); } catch (Throwable ignored) {}
        }

        // ------------------------------------------------ tilt
        void sensors() {
            boolean want = false;   // v87d: no tilt
            if (want == sensOn) return;
            sensOn = want;
            if (want) sm.registerListener(this, rot, SensorManager.SENSOR_DELAY_GAME, h); else { sm.unregisterListener(this); gx = gy = 0; }
        }
        public void onAccuracyChanged(Sensor s, int a) {}
        public void onSensorChanged(SensorEvent e) {
            SensorManager.getRotationMatrixFromVector(rm, e.values); SensorManager.getOrientation(rm, or);
            float p = or[1], r = or[2];
            if (Float.isNaN(bp)) { bp = p; br = r; }
            bp += (p - bp) * 0.015f; br += (r - br) * 0.015f;      // slowly re-centre on how the phone is held
            gx = Math.max(-1f, Math.min(1f, (r - br) / 0.3f)); gy = Math.max(-1f, Math.min(1f, (p - bp) / 0.3f));
            req();
        }

        // ------------------------------------------------ GL
        void initGL(Surface s) {
            teardown();
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY); int[] ver = new int[2]; EGL14.eglInitialize(dpy, ver, 0, ver, 1);
            int[] at = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE};
            EGLConfig[] cf = new EGLConfig[1]; int[] n = new int[1]; EGL14.eglChooseConfig(dpy, at, 0, cf, 0, 1, n, 0);
            ctx = EGL14.eglCreateContext(dpy, cf[0], EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            surf = EGL14.eglCreateWindowSurface(dpy, cf[0], s, new int[]{EGL14.EGL_NONE}, 0);
            EGL14.eglMakeCurrent(dpy, surf, surf, ctx);
            prog = program(VS, FS);
            int[] t = new int[1]; GLES20.glGenTextures(1, t, 0); oes = t[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            st = new SurfaceTexture(oes); st.setOnFrameAvailableListener(this, h); vsurf = new Surface(st);
            quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer(); quad.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
            for (int i = 0; i < 16; i++) stm[i] = (i % 5 == 0) ? 1 : 0;
            ready = true; clip = "";
            log("gl ready " + W + "x" + H);
        }
        int program(String vs, String fs) {
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs)); GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs));
            GLES20.glLinkProgram(p); int[] ok = new int[1]; GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) log("link: " + GLES20.glGetProgramInfoLog(p));
            return p;
        }
        int shader(int type, String src) {
            int s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, src); GLES20.glCompileShader(s);
            int[] ok = new int[1]; GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) log("shader: " + GLES20.glGetShaderInfoLog(s));
            return s;
        }
        void teardown() {
            ready = false; stopVideo();
            if (sensOn) { sm.unregisterListener(this); sensOn = false; }
            if (vsurf != null) { vsurf.release(); vsurf = null; }
            if (st != null) { st.release(); st = null; }
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
                EGL14.eglTerminate(dpy);
            }
            dpy = EGL14.EGL_NO_DISPLAY; ctx = EGL14.EGL_NO_CONTEXT; surf = EGL14.EGL_NO_SURFACE;
        }

        public void onFrameAvailable(SurfaceTexture s) { frameNew = true; req(); }
        void req() { if (!pending && chor != null && ready) { pending = true; chor.postFrameCallback(this); } }

        static final float BASE = 1.05f;
        public void doFrame(long nanos) {
            pending = false;
            if (!ready || !visible) return;
            long now = SystemClock.uptimeMillis(); float dt = last == 0 ? 0.016f : Math.min(0.05f, (now - last) / 1000f); last = now;
            if (now - kgAt > 300 && km != null) { kgAt = now; if (aodT < 1 && homeT == 0 && !km.isKeyguardLocked()) { homeT = 1; motion(1.3f); } }
            boolean anim = false;
            if (mDur > 0) {   // ease the playback speed down to a stop, then freeze on that frame
                float k = (now - mStart) / (mDur * 1000f);
                if (k >= 1f) { mDur = 0; updatePlay(); }
                else if (mp != null) {
                    float sp = 0.25f + 0.75f * (1f - k) * (1f - k);
                    if (mSpeed < 0 || Math.abs(sp - mSpeed) > 0.06f) { try { if (prepped && mp.isPlaying()) { mp.setPlaybackParams(mp.getPlaybackParams().setSpeed(sp)); mSpeed = sp; } } catch (Throwable ignored) {} }
                    anim = true;
                }
            }
            aod += (aodT - aod) * Math.min(1f, dt * (aodT > aod ? 5f : 9f)); if (Math.abs(aodT - aod) < 0.003f) aod = aodT; else anim = true;
            if (wake < 1) { wake = Math.min(1f, wake + dt / 0.95f); anim = true; }
            home += (homeT - home) * Math.min(1f, dt * 4.5f); if (Math.abs(homeT - home) < 0.002f) home = homeT; else anim = true;
            zoomS += (zoom - zoomS) * Math.min(1f, dt * 12f); if (Math.abs(zoom - zoomS) < 0.002f) zoomS = zoom; else anim = true;
            tx += (gx - tx) * Math.min(1f, dt * 5f); ty += (gy - ty) * Math.min(1f, dt * 5f);
            if (Math.abs(gx - tx) + Math.abs(gy - ty) > 0.004f) anim = true;
            if (frameNew) { frameNew = false; try { st.updateTexImage(); st.getTransformMatrix(stm); } catch (Throwable t) { log("tex: " + t); } }
            float we = 1f - (1f - wake) * (1f - wake) * (1f - wake);
            float he = home * home * (3 - 2 * home);
            float z = BASE * (1f + 0.07f * he) * (1f + 0.05f * (1f - we)) * (1f + 0.06f * zoomS);
            float va = vw / vh, sa = W / (float) H, sx = 1f, sy = 1f;
            if (va > sa) sx = sa / va; else sy = va / sa;
            sx /= z; sy /= z;
            float mx = (1f - sx) * 0.5f * 0.85f, my = (1f - sy) * 0.5f * 0.85f;
            GLES20.glViewport(0, 0, W, H);
            GLES20.glUseProgram(prog);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "tex"), 0);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "stm"), 1, false, stm, 0);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "sc"), sx, sy);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(prog, "off"), tx * mx, -ty * my);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "sat"), sat);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "con"), con);
            GLES20.glUniform3f(GLES20.glGetUniformLocation(prog, "tint"), tint[0], tint[1], tint[2]);
            GLES20.glUniform3f(GLES20.glGetUniformLocation(prog, "aodTint"), aodTint[0], aodTint[1], aodTint[2]);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "aod"), aod);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "rev"), wake >= 1 ? 9f : we * 2.4f);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "dim"), 1f - 0.12f * he);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "blur"), zoomS);
            GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "asp"), H / (float) W);
            int al = GLES20.glGetAttribLocation(prog, "a");
            GLES20.glEnableVertexAttribArray(al); GLES20.glVertexAttribPointer(al, 2, GLES20.GL_FLOAT, false, 0, quad);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            EGL14.eglSwapBuffers(dpy, surf);
            if (anim) req();
        }
    }
}
