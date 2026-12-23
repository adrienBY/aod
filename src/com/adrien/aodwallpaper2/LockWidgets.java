package com.adrien.aodwallpaper2;

import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Calendar;
import java.util.Locale;

/**
 * v139: ColorOS 16/17 lock screen widgets (SystemUI).
 *
 * A row of glass cards under the big lock clock, on the ColorOS grid (KeyguardStyleWidget WidgetCellSizeCalculator:
 * 4 columns of 80 dp cells, no spacing, card = cell - 2 x 10 dp margin (remote_view_container_marigin), so a 1x1 card is
 * 60 dp and a 2x1 card 140 x 60 dp; InstantCardView corner 12.67 dp).
 *
 * Glass: the same material as the ColorOS folders (ShaderGlass: blur + vibrancy + glass-slab rim). On the lock screen it
 * samples a small copy of the bitmap the ImageWallpaper engine really draws (lock-only wallpapers too), mapped through the
 * engine's crop, page offset and the WM's wallpaper zoom, so it lines up with what is behind. The lock dim is added on top.
 * Fallbacks: the live per-surface blur layer (LiveBlur), then a plain tint.
 *
 * Cards (aodwp_lw_set, digits left to right): 1 weather 2x1, 2 battery, 3 next alarm (date when none), 4 date,
 * 5 weather 1x1. Default 123.
 * Weather: Open-Meteo (no key), every aodwp_lw_wx_min minutes (30) while the lock screen is up. Location: aodwp_lw_lat /
 * aodwp_lw_lon (x 10000) if set, else the system's last known location, else IP geolocation. Cached in SystemUI's cache dir.
 *
 * Keys (Settings.Global ints): aodwp_lw (1 on), _set (123), _y (dp offset, 0), _push (1: the clock reports a taller height
 * so notifications move below the row), _glass (0 auto, 1 shader only, 2 live blur only), _corner (dp x100, 1267),
 * _wx_min (30), _lat / _lon (x10000, 0 = auto), _scale (% start scale of the fade-in, 94).
 */
final class LockWidgets {
    static int g(String k, int d) { return Lucent.g(k, d); }
    static boolean on() { return g("aodwp_lw", 1) == 1; }
    static void log(String s, Throwable t) { Hook.log("lw: " + s, t); }
    static void log(String s) { try { Hook.log("lw: " + s); } catch (Throwable ignored) {} }
    static final Handler MAIN = new Handler(Looper.getMainLooper());

    // ================================================================ from the lock clock's draw (UI thread)
    static volatile float doze = 1f;
    static volatile boolean awake;
    static WeakReference<View> clockRef;
    static volatile int baseH;            // CosClock.lockHeight without our row, lock pose (view px)
    static Host host;
    static long attachTry;

    static void tick(View clock, float d, boolean aw) {
        if (!on()) { if (host != null) { Weather.detach(host); host = null; } return; }
        doze = d; awake = aw;
        if (clockRef == null || clockRef.get() != clock) clockRef = new WeakReference<>(clock);
        Host h = host;
        if (h != null && h.isAttachedToWindow() && h.getParent() != null) { h.kick(); return; }
        long now = SystemClock.uptimeMillis();
        if (now - attachTry < 2000) return;
        attachTry = now;
        ViewGroup root = Weather.keyguardRoot(clock);
        if (root == null) { log("no keyguard root"); return; }
        try {
            Weather.detach(h);
            h = new Host(root.getContext());
            root.addView(h, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h.rowPx()));
            host = h;
            log("row attached in " + root.getClass().getSimpleName());
        } catch (Throwable t) { log("attach: ", t); }
    }

    /** Extra clock height so Nothing lays the notifications out below the row (lock pose only). */
    static int reservePx(View v, float d) {
        if (!on() || g("aodwp_lw_push", 1) != 1 || cells(slots()) == 0) return 0;
        float dp = v.getResources().getDisplayMetrics().density;
        float k = 1f - Math.max(0f, Math.min(1f, d));
        return Math.round((80f + g("aodwp_lw_y", 0)) * dp * k);
    }

    // ================================================================ slots
    static final int WX2 = 1, BAT = 2, ALARM = 3, DATE = 4, WX1 = 5;
    static int[] slotsC; static int slotsK = -1;
    static int[] slots() {
        int k = g("aodwp_lw_set", 123);
        if (k == slotsK && slotsC != null) return slotsC;
        String s = String.valueOf(Math.abs(k));
        int[] o = new int[s.length()]; int n = 0, used = 0;
        for (int i = 0; i < s.length(); i++) {
            int c = s.charAt(i) - '0';
            if (c < 1 || c > 5) continue;
            int sp = c == WX2 ? 2 : 1;
            if (used + sp > 4) break;
            o[n++] = c; used += sp;
        }
        int[] r = new int[n]; System.arraycopy(o, 0, r, 0, n);
        slotsC = r; slotsK = k;
        return r;
    }
    static int span(int kind) { return kind == WX2 ? 2 : 1; }
    static int cells(int[] s) { int n = 0; for (int k : s) n += span(k); return n; }

    // ================================================================ lock wallpaper texture (wallpaper thread -> bg)
    static volatile Bitmap tex;           // small unblurred copy of the bitmap the engine draws
    static volatile int texBw, texBh;     // size of the bitmap it was made from
    static volatile WeakReference<Object> texEng;
    static volatile Rect wallF;
    static WeakReference<Bitmap> texSrc; static int texGen; static volatile boolean texBusy;
    static WeakReference<Object> lockEng, whichE; static int whichV;

    /** From WallDim.draw, right after the engine's bitmap was drawn into surface frame f. */
    static void wall(Bitmap b, Rect f, Object e) {
        if (!on() || b == null || f == null || e == null) return;
        int w;
        if (whichE != null && whichE.get() == e) w = whichV;
        else { w = WpCrop.which(e); whichE = new WeakReference<>(e); whichV = w; }
        if (w == android.app.WallpaperManager.FLAG_LOCK) lockEng = new WeakReference<>(e);
        Object le = lockEng != null ? lockEng.get() : null;
        if (le != null && le != e) return;                       // a lock-only wallpaper: that is what the keyguard shows
        Rect wf = wallF;
        if (wf == null || !wf.equals(f)) wallF = new Rect(f);
        Object te = texEng != null ? texEng.get() : null;
        if (te != e) texEng = new WeakReference<>(e);
        Bitmap ls = texSrc != null ? texSrc.get() : null;
        if (ls == b && texGen == b.getGenerationId() && tex != null) return;
        if (texBusy) return;
        texBusy = true; texSrc = new WeakReference<>(b); texGen = b.getGenerationId();
        final Bitmap fb = b;
        Thread th = new Thread(new Runnable() { @Override public void run() {
            Bitmap tmp = null;
            try {
                int bw = fb.getWidth(), bh = fb.getHeight();
                float k = Math.max(1f, Math.max(bw, bh) / 640f);
                int tw = Math.max(1, Math.round(bw / k)), th2 = Math.max(1, Math.round(bh / k));
                Bitmap src = fb;
                if (fb.getConfig() == Bitmap.Config.HARDWARE) { tmp = fb.copy(Bitmap.Config.ARGB_8888, false); src = tmp; }
                Bitmap s = Bitmap.createScaledBitmap(src, tw, th2, true);
                texBw = bw; texBh = bh; tex = s;
                log("lock glass texture " + tw + "x" + th2 + " from " + bw + "x" + bh + " " + fb.getConfig());
                MAIN.post(INV);
            } catch (Throwable t) { log("texture: ", t); }
            finally { if (tmp != null) try { tmp.recycle(); } catch (Throwable ignored) {} texBusy = false; }
        } }, "aodwp-lw-tex");
        th.setPriority(Thread.MIN_PRIORITY + 1);
        th.start();
    }

    static final Runnable INV = new Runnable() { @Override public void run() { Host h = host; if (h != null) { h.dirty = true; h.invalidate(); } } };

    static java.lang.reflect.Field fXo, fYo, fZoom;
    static float fget(Object e, String n, float d, int which) {
        try {
            java.lang.reflect.Field f = which == 0 ? fXo : which == 1 ? fYo : fZoom;
            if (f == null || !f.getDeclaringClass().isInstance(e)) {
                f = null;
                for (Class<?> k = e.getClass(); k != null && f == null; k = k.getSuperclass()) {
                    try { f = k.getDeclaredField(n); } catch (NoSuchFieldException ignored) {}
                }
                if (f == null) return d;
                f.setAccessible(true);
                if (which == 0) fXo = f; else if (which == 1) fYo = f; else fZoom = f;
            }
            return f.getFloat(e);
        } catch (Throwable t) { return d; }
    }
    static final float[] MAP = new float[3];
    static int scrW, scrH;
    /** texel -> screen for the current engine state. */
    static boolean extMap(Context c, Matrix out) {
        Bitmap t = tex; Rect f = wallF; Object e = texEng != null ? texEng.get() : null;
        int bw = texBw, bh = texBh;
        if (t == null || f == null || e == null || bw <= 0 || bh <= 0 || f.width() <= 0) return false;
        if (scrW <= 0) {
            try {
                Rect r = c.getSystemService(android.view.WindowManager.class).getMaximumWindowMetrics().getBounds();
                scrW = Math.min(r.width(), r.height()); scrH = Math.max(r.width(), r.height());
            } catch (Throwable x) { android.util.DisplayMetrics m = c.getResources().getDisplayMetrics(); scrW = m.widthPixels; scrH = m.heightPixels; }
        }
        float xo = fget(e, "mPendingXOffset", 0.5f, 0), yo = fget(e, "mPendingYOffset", 0.5f, 1), zoom = fget(e, "mZoom", 0f, 2);
        WpCrop.map(e, f, scrW, scrH, xo, yo, MAP);
        float ws = 1f + (WallClock.maxScale() - 1f) * (1f - Math.max(0f, Math.min(1f, zoom)));
        out.setScale(bw / (float) t.getWidth(), bh / (float) t.getHeight());
        out.postScale(f.width() / (float) bw, f.height() / (float) bh);
        out.postTranslate(f.left, f.top);
        out.postScale(MAP[0], MAP[0]);
        out.postTranslate(-MAP[1], -MAP[2]);
        if (ws > 0.5f && ws != 1f) out.postScale(ws, ws, scrW / 2f, scrH / 2f);
        return true;
    }

    // ================================================================ data: battery, alarm, date
    static volatile int batLvl = -1; static volatile boolean batChg;
    static final BroadcastReceiver BAT_R = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { readBat(i); MAIN.post(INV); }
    };
    static boolean batReg;
    static void readBat(Intent i) {
        if (i == null) return;
        int l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), s = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        int st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        if (l >= 0 && s > 0) batLvl = Math.round(l * 100f / s);
        batChg = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL;
    }
    static void regBat(Context c) {
        if (batReg) return; batReg = true;
        IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent st;
        try { st = c.registerReceiver(BAT_R, f, null, MAIN); } catch (Throwable t) { st = null; log("battery: ", t); }
        readBat(st);
    }
    static long alarmAt; static long alarmReadAt;
    static long nextAlarm(Context c) {
        long now = SystemClock.uptimeMillis();
        if (now - alarmReadAt < 30000) return alarmAt;
        alarmReadAt = now;
        try {
            AlarmManager am = c.getSystemService(AlarmManager.class);
            AlarmManager.AlarmClockInfo a = am != null ? am.getNextAlarmClock() : null;
            alarmAt = a != null ? a.getTriggerTime() : 0;
        } catch (Throwable t) { alarmAt = 0; }
        return alarmAt;
    }
    static boolean fr() { return "fr".equals(Locale.getDefault().getLanguage()); }

    // ================================================================ data: weather (Open-Meteo)
    static final class Wx { float t, hi, lo; int code; boolean day; String city = ""; long at; }
    static volatile Wx wx; static volatile int wxGen; static volatile boolean wxBusy, wxFailed, wxLoaded;
    static long wxNext;
    static File cacheFile(Context c) { return new File(c.getCacheDir(), "aodwp_lw_wx.json"); }

    static void maybeFetch(final Context c) {
        if (!wxLoaded) { wxLoaded = true; loadCache(c); }
        if (wxBusy) return;
        long now = System.currentTimeMillis();
        if (now < wxNext) return;
        Wx w = wx;
        long every = Math.max(10, g("aodwp_lw_wx_min", 30)) * 60000L;
        if (w != null && now - w.at < every && w.at <= now) return;
        wxBusy = true; wxNext = now + 5 * 60000L;
        Thread th = new Thread(new Runnable() { @Override public void run() {
            try { android.net.TrafficStats.setThreadStatsTag(0xA0D2); } catch (Throwable ignored) {}
            try { fetch(c); wxFailed = false; }
            catch (Throwable t) { wxFailed = true; log("weather: ", t); }
            finally { wxBusy = false; MAIN.post(INV); }
        } }, "aodwp-lw-wx");
        th.setPriority(Thread.MIN_PRIORITY + 1);
        th.start();
    }

    static String http(String u) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(u).openConnection();
        try {
            h.setConnectTimeout(8000); h.setReadTimeout(8000);
            h.setRequestProperty("User-Agent", "aodwp-lockwidgets");
            int code = h.getResponseCode();
            if (code != 200) throw new java.io.IOException("http " + code + " " + u.substring(0, Math.min(40, u.length())));
            InputStream in = h.getInputStream();
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096]; int n;
            while ((n = in.read(buf)) > 0) { o.write(buf, 0, n); if (o.size() > 256 * 1024) break; }
            in.close();
            return o.toString("UTF-8");
        } finally { h.disconnect(); }
    }

    static double ipLat, ipLon; static String ipCity = ""; static long ipAt;
    static void fetch(Context c) throws Exception {
        double lat = 0, lon = 0; String city = ""; boolean have = false; String src = "";
        int sl = g("aodwp_lw_lat", 0), so = g("aodwp_lw_lon", 0);
        if (sl != 0 || so != 0) { lat = sl / 10000.0; lon = so / 10000.0; have = true; src = "setting"; }
        if (!have) {
            try {
                android.location.LocationManager lm = c.getSystemService(android.location.LocationManager.class);
                android.location.Location best = null;
                for (String p : new String[]{"fused", "network", "gps", "passive"}) {
                    try {
                        android.location.Location l = lm.getLastKnownLocation(p);
                        if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                    } catch (Throwable ignored) {}
                }
                if (best != null) { lat = best.getLatitude(); lon = best.getLongitude(); have = true; src = "system"; }
            } catch (Throwable t) { log("location: ", t); }
        }
        if (have) {
            try {
                android.location.Geocoder gc = new android.location.Geocoder(c, Locale.getDefault());
                @SuppressWarnings("deprecation") java.util.List<android.location.Address> a = gc.getFromLocation(lat, lon, 1);
                if (a != null && !a.isEmpty()) {
                    String l = a.get(0).getLocality();
                    if (l == null || l.isEmpty()) l = a.get(0).getSubAdminArea();
                    if (l != null) city = l;
                }
            } catch (Throwable t) { log("geocoder: ", t); }
        } else {
            long now = System.currentTimeMillis();
            if (ipAt == 0 || now - ipAt > 6 * 3600000L) {
                JSONObject j;
                try { j = new JSONObject(http("https://ipapi.co/json/")); ipLat = j.getDouble("latitude"); ipLon = j.getDouble("longitude"); ipCity = j.optString("city", ""); }
                catch (Throwable t) { j = new JSONObject(http("https://ipwho.is/")); ipLat = j.getDouble("latitude"); ipLon = j.getDouble("longitude"); ipCity = j.optString("city", ""); }
                ipAt = now;
            }
            lat = ipLat; lon = ipLon; city = ipCity; src = "ip";
        }
        String u = String.format(Locale.US, "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f"
                + "&current=temperature_2m,weather_code,is_day&daily=temperature_2m_max,temperature_2m_min&timezone=auto&forecast_days=1", lat, lon);
        JSONObject j = new JSONObject(http(u));
        JSONObject cur = j.getJSONObject("current"), d = j.getJSONObject("daily");
        Wx w = new Wx();
        w.t = (float) cur.getDouble("temperature_2m");
        w.code = cur.getInt("weather_code");
        w.day = cur.optInt("is_day", 1) == 1;
        w.hi = (float) d.getJSONArray("temperature_2m_max").getDouble(0);
        w.lo = (float) d.getJSONArray("temperature_2m_min").getDouble(0);
        w.city = city == null ? "" : city;
        w.at = System.currentTimeMillis();
        wx = w; wxGen++;
        log("weather " + Math.round(w.t) + "C code " + w.code + " day " + w.day + " " + w.city + " (" + src + ")");
        try {
            JSONObject o = new JSONObject();
            o.put("t", w.t); o.put("hi", w.hi); o.put("lo", w.lo); o.put("code", w.code); o.put("day", w.day); o.put("city", w.city); o.put("at", w.at);
            FileOutputStream fo = new FileOutputStream(cacheFile(c)); fo.write(o.toString().getBytes("UTF-8")); fo.close();
        } catch (Throwable t) { log("cache write: ", t); }
    }
    static void loadCache(Context c) {
        try {
            File f = cacheFile(c);
            if (!f.exists()) return;
            byte[] b = new byte[(int) Math.min(f.length(), 8192)];
            FileInputStream in = new FileInputStream(f); int n = in.read(b); in.close();
            JSONObject o = new JSONObject(new String(b, 0, Math.max(0, n), "UTF-8"));
            Wx w = new Wx();
            w.t = (float) o.getDouble("t"); w.hi = (float) o.getDouble("hi"); w.lo = (float) o.getDouble("lo");
            w.code = o.getInt("code"); w.day = o.optBoolean("day", true); w.city = o.optString("city", ""); w.at = o.getLong("at");
            wx = w; wxGen++;
        } catch (Throwable t) { log("cache read: ", t); }
    }

    // ================================================================ weather text and icon kinds
    static final int I_SUN = 0, I_MOON = 1, I_PSUN = 2, I_PMOON = 3, I_CLOUD = 4, I_RAIN = 5, I_DRIZZLE = 6, I_SNOW = 7, I_THUNDER = 8, I_FOG = 9;
    static int iconOf(int code, boolean day) {
        if (code == 0) return day ? I_SUN : I_MOON;
        if (code == 1 || code == 2) return day ? I_PSUN : I_PMOON;
        if (code == 3) return I_CLOUD;
        if (code == 45 || code == 48) return I_FOG;
        if (code >= 51 && code <= 57) return I_DRIZZLE;
        if ((code >= 61 && code <= 67) || (code >= 80 && code <= 82)) return I_RAIN;
        if ((code >= 71 && code <= 77) || code == 85 || code == 86) return I_SNOW;
        if (code >= 95) return I_THUNDER;
        return I_CLOUD;
    }
    static String condOf(int code, boolean day) {
        boolean f = fr();
        switch (code) {
            case 0: return day ? (f ? "Ensoleillé" : "Sunny") : (f ? "Dégagé" : "Clear");
            case 1: return f ? "Peu nuageux" : "Mostly clear";
            case 2: return f ? "Éclaircies" : "Partly cloudy";
            case 3: return f ? "Couvert" : "Cloudy";
            case 45: case 48: return f ? "Brouillard" : "Fog";
            case 51: case 53: case 55: return f ? "Bruine" : "Drizzle";
            case 56: case 57: return f ? "Bruine verglaçante" : "Freezing drizzle";
            case 61: return f ? "Pluie faible" : "Light rain";
            case 63: return f ? "Pluie" : "Rain";
            case 65: return f ? "Forte pluie" : "Heavy rain";
            case 66: case 67: return f ? "Pluie verglaçante" : "Freezing rain";
            case 71: return f ? "Neige faible" : "Light snow";
            case 73: return f ? "Neige" : "Snow";
            case 75: return f ? "Forte neige" : "Heavy snow";
            case 77: return f ? "Grésil" : "Snow grains";
            case 80: case 81: return f ? "Averses" : "Showers";
            case 82: return f ? "Fortes averses" : "Heavy showers";
            case 85: case 86: return f ? "Averses de neige" : "Snow showers";
            case 95: return f ? "Orage" : "Thunderstorm";
            case 96: case 99: return f ? "Orage et grêle" : "Hail storm";
        }
        return f ? "Météo" : "Weather";
    }

    // ================================================================ card content (software bitmaps, rebuilt on change)
    static Typeface numTf, txtTf; static boolean tfTried;
    static void fonts(Context c) {
        if (tfTried) return; tfTried = true;
        try {
            numTf = new Typeface.Builder(c.createPackageContext(CosClock.MOD, 0).getAssets(), "OPPOSans4.0No.ttf")
                    .setFontVariationSettings("'wght' 560").build();
        } catch (Throwable t) { log("digit font: ", t); }
        try { txtTf = Typeface.create(Typeface.SANS_SERIF, 500, false); } catch (Throwable t) { txtTf = Typeface.DEFAULT_BOLD; }
        if (numTf == null) numTf = txtTf;
    }

    static final TextPaint TP = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    static final Paint FP = new Paint(Paint.ANTI_ALIAS_FLAG);
    static float U;   // px per dp while building

    static void text(Canvas c, CharSequence s, float x, float y, float size, int col, Paint.Align al, Typeface tf) {
        TP.setTypeface(tf); TP.setTextSize(size); TP.setColor(col); TP.setTextAlign(al);
        TP.setShadowLayer(1.4f * U, 0, 0.5f * U, 0x38000000);
        c.drawText(s, 0, s.length(), x, y, TP);
    }
    static boolean numCh(char ch) { return (ch >= '0' && ch <= '9') || ch == ':'; }
    /** Width of a number string: digits in OPPO Sans, the rest (°, -, /) in the text face. */
    static float numW(String s, float size) {
        float w = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            TP.setTypeface(numCh(ch) ? numTf : txtTf); TP.setTextSize(ch == '°' ? size * 0.9f : size);
            w += TP.measureText(s, i, i + 1);
        }
        return w;
    }
    static float num(Canvas c, String s, float x, float y, float size, int col, Paint.Align al) {
        float w = numW(s, size);
        float cx = al == Paint.Align.LEFT ? x : al == Paint.Align.RIGHT ? x - w : x - w / 2f;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            Typeface tf = numCh(ch) ? numTf : txtTf; float sz = ch == '°' ? size * 0.9f : size;
            String one = s.substring(i, i + 1);
            text(c, one, cx, y, sz, col, Paint.Align.LEFT, tf);
            TP.setTypeface(tf); TP.setTextSize(sz);
            cx += TP.measureText(one);
        }
        return w;
    }
    static String deg(float t) { return Math.round(t) + "°"; }
    static CharSequence fit(String s, float size, float w, Typeface tf) {
        TP.setTypeface(tf); TP.setTextSize(size);
        return TextUtils.ellipsize(s, TP, Math.max(0f, w), TextUtils.TruncateAt.END);
    }

    static final class Card {
        int kind; final RectF r = new RectF(); Bitmap bm; String key = "";
    }

    static String keyOf(Context c, int kind) {
        Wx w = wx;
        switch (kind) {
            case WX2: case WX1: return "w" + wxGen + (w == null ? (wxFailed ? "f" : "n") : "") + fr();
            case BAT: return "b" + batLvl + batChg;
            case ALARM: { long a = nextAlarm(c); return a == 0 ? "d" + dayKey() : "a" + a + android.text.format.DateFormat.is24HourFormat(c); }
            case DATE: return "d" + dayKey() + fr();
        }
        return "";
    }
    static int dayKey() { Calendar k = Calendar.getInstance(); return k.get(Calendar.YEAR) * 1000 + k.get(Calendar.DAY_OF_YEAR); }

    static Bitmap build(Context c, int kind, int w, int h, float u) {
        fonts(c);
        U = u;
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        switch (kind) {
            case WX2: wx2(cv, w, h, u); break;
            case WX1: wx1(cv, w, h, u); break;
            case BAT: bat(cv, w, h, u); break;
            case ALARM: if (nextAlarm(c) != 0) alarm(c, cv, w, h, u); else date(cv, w, h, u); break;
            case DATE: date(cv, w, h, u); break;
        }
        TP.clearShadowLayer();
        return b;
    }

    static final int WHITE = 0xFFFFFFFF, SUB = 0xD9FFFFFF, DIM = 0x99FFFFFF;

    static void wx2(Canvas c, int w, int h, float u) {
        Wx x = wx; float pad = 11 * u;
        if (x == null) {
            icon(c, I_CLOUD, pad, 9 * u, 20 * u);
            text(c, wxFailed ? (fr() ? "Météo indisponible" : "No weather") : (fr() ? "Chargement…" : "Loading…"), pad + 25 * u, 23 * u, 11.5f * u, SUB, Paint.Align.LEFT, txtTf);
            num(c, "--°", pad, 51 * u, 27 * u, WHITE, Paint.Align.LEFT);
            return;
        }
        icon(c, iconOf(x.code, x.day), pad - u, 8 * u, 21 * u);
        text(c, fit(condOf(x.code, x.day), 11.5f * u, w - pad * 2 - 25 * u, txtTf), pad + 25 * u, 23 * u, 11.5f * u, SUB, Paint.Align.LEFT, txtTf);
        float tw = num(c, deg(x.t), pad, 51 * u, 27 * u, WHITE, Paint.Align.LEFT);
        float room = w - pad * 2 - tw - 6 * u;
        String hl = deg(x.hi) + " / " + deg(x.lo);
        float hlw = numW(hl, 11.5f * u);
        if (hlw <= room) num(c, hl, w - pad, 51 * u, 11.5f * u, SUB, Paint.Align.RIGHT);
        if (x.city != null && !x.city.isEmpty())
            text(c, fit(x.city, 10.5f * u, room, txtTf), w - pad, 37 * u, 10.5f * u, DIM, Paint.Align.RIGHT, txtTf);
    }
    static void wx1(Canvas c, int w, int h, float u) {
        Wx x = wx; float pad = 9 * u;
        icon(c, x == null ? I_CLOUD : iconOf(x.code, x.day), pad - u, 7 * u, 22 * u);
        num(c, x == null ? "--°" : deg(x.t), pad + u, 50 * u, 21 * u, WHITE, Paint.Align.LEFT);
    }
    static void bat(Canvas c, int w, int h, float u) {
        int l = batLvl; boolean chg = batChg;
        float cx = w / 2f, cy = h / 2f, r = 20.5f * u, sw = 3.6f * u;
        FP.setShader(null); FP.setStyle(Paint.Style.STROKE); FP.setStrokeWidth(sw); FP.setStrokeCap(Paint.Cap.ROUND);
        FP.setColor(0x33FFFFFF); c.drawCircle(cx, cy, r, FP);
        int col = chg ? 0xFF4CD964 : (l >= 0 && l <= 15 ? 0xFFFF5A4F : WHITE);
        if (l > 0) { FP.setColor(col); c.drawArc(cx - r, cy - r, cx + r, cy + r, -90f, 360f * Math.min(100, l) / 100f, false, FP); }
        FP.setStyle(Paint.Style.FILL);
        num(c, l < 0 ? "--" : String.valueOf(l), cx, cy + 5.4f * u, 15f * u, WHITE, Paint.Align.CENTER);
        if (chg) bolt(c, cx, cy - 11.5f * u, 7.5f * u, 0xFF4CD964);
    }
    static void alarm(Context ctx, Canvas c, int w, int h, float u) {
        long a = nextAlarm(ctx); float pad = 9 * u;
        Calendar k = Calendar.getInstance(); k.setTimeInMillis(a);
        boolean h24 = android.text.format.DateFormat.is24HourFormat(ctx);
        int hr = k.get(Calendar.HOUR_OF_DAY), mn = k.get(Calendar.MINUTE);
        String ap = "";
        if (!h24) { ap = hr < 12 ? "AM" : "PM"; hr = hr % 12; if (hr == 0) hr = 12; }
        String t = (h24 && hr < 10 ? "0" : "") + hr + ":" + (mn < 10 ? "0" : "") + mn;
        clockIcon(c, pad, 8.5f * u, 12.5f * u);
        String day = new java.text.SimpleDateFormat("EEE", Locale.getDefault()).format(k.getTime());
        if (day.endsWith(".")) day = day.substring(0, day.length() - 1);
        text(c, ap.isEmpty() ? day : day + " " + ap, w - pad, 18.5f * u, 10f * u, DIM, Paint.Align.RIGHT, txtTf);
        float sz = 19f * u, tw = numW(t, sz), max = w - 2 * pad;
        if (tw > max) sz *= max / tw;
        num(c, t, w / 2f, 46.5f * u, sz, WHITE, Paint.Align.CENTER);
    }
    static void date(Canvas c, int w, int h, float u) {
        Calendar k = Calendar.getInstance();
        String wd = new java.text.SimpleDateFormat("EEE", Locale.getDefault()).format(k.getTime()).toUpperCase(Locale.getDefault());
        if (wd.endsWith(".")) wd = wd.substring(0, wd.length() - 1);
        text(c, wd, w / 2f, 20.5f * u, 11f * u, 0xFFFF6B5E, Paint.Align.CENTER, txtTf);
        num(c, String.valueOf(k.get(Calendar.DAY_OF_MONTH)), w / 2f, 48.5f * u, 25f * u, WHITE, Paint.Align.CENTER);
    }

    // ---------------------------------------------------------------- icons (ColorOS weather style: soft colour, light depth)
    static final Path PA = new Path(), PB = new Path();
    static void icon(Canvas c, int k, float x, float y, float s) {
        switch (k) {
            case I_SUN: sun(c, x + .5f * s, y + .5f * s, s); break;
            case I_MOON: moon(c, x + .5f * s, y + .5f * s, s); break;
            case I_PSUN: sun(c, x + .64f * s, y + .34f * s, s * .78f); cloud(c, x - .04f * s, y + .2f * s, s * .86f, 0xFFFFFFFF, 0xFFDCE4EE); break;
            case I_PMOON: moon(c, x + .64f * s, y + .34f * s, s * .78f); cloud(c, x - .04f * s, y + .2f * s, s * .86f, 0xFFF4F6FA, 0xFFCDD6E2); break;
            case I_CLOUD: cloud(c, x, y + .02f * s, s, 0xFFFFFFFF, 0xFFD3DCE8); break;
            case I_FOG: fog(c, x, y, s); break;
            case I_RAIN: case I_DRIZZLE: {
                cloud(c, x, y - .1f * s, s, 0xFFF2F5F9, 0xFFC4CEDA);
                int n = k == I_RAIN ? 3 : 2;
                FP.setShader(null); FP.setStyle(Paint.Style.STROKE); FP.setStrokeCap(Paint.Cap.ROUND); FP.setStrokeWidth(.075f * s); FP.setColor(0xFF4FB4FF);
                for (int i = 0; i < n; i++) {
                    float dx = n == 3 ? (.33f + i * .17f) : (.41f + i * .18f), l = k == I_RAIN ? .17f : .1f;
                    c.drawLine(x + dx * s, y + .76f * s, x + (dx - .05f) * s, y + (.76f + l) * s, FP);
                }
                FP.setStyle(Paint.Style.FILL);
                break;
            }
            case I_SNOW: {
                cloud(c, x, y - .1f * s, s, 0xFFFFFFFF, 0xFFD3DCE8);
                FP.setShader(null); FP.setStyle(Paint.Style.FILL); FP.setColor(0xFFFFFFFF);
                c.drawCircle(x + .35f * s, y + .84f * s, .05f * s, FP);
                c.drawCircle(x + .52f * s, y + .93f * s, .05f * s, FP);
                c.drawCircle(x + .69f * s, y + .84f * s, .05f * s, FP);
                break;
            }
            case I_THUNDER: cloud(c, x, y - .1f * s, s, 0xFFC9D1DC, 0xFF8995A6); bolt(c, x + .52f * s, y + .84f * s, .3f * s, 0xFFFFC93C); break;
        }
    }
    static void sun(Canvas c, float cx, float cy, float s) {
        FP.setStyle(Paint.Style.FILL);
        FP.setShader(new RadialGradient(cx, cy, .44f * s, new int[]{0x66FFC845, 0x00FFC845}, new float[]{.5f, 1f}, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, .44f * s, FP);
        FP.setShader(new RadialGradient(cx - .07f * s, cy - .08f * s, .3f * s, 0xFFFFE680, 0xFFFFAE21, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, .25f * s, FP);
        FP.setShader(null);
    }
    static void moon(Canvas c, float cx, float cy, float s) {
        PA.reset(); PB.reset();
        PA.addCircle(cx, cy, .27f * s, Path.Direction.CW);
        PB.addCircle(cx + .13f * s, cy - .11f * s, .22f * s, Path.Direction.CW);
        PA.op(PB, Path.Op.DIFFERENCE);
        FP.setStyle(Paint.Style.FILL);
        FP.setShader(new LinearGradient(cx - .27f * s, cy - .27f * s, cx + .2f * s, cy + .27f * s, 0xFFFFF4C4, 0xFFF2CF6B, Shader.TileMode.CLAMP));
        c.drawPath(PA, FP);
        FP.setShader(null);
    }
    static void cloud(Canvas c, float x, float y, float s, int top, int bot) {
        PA.reset();
        PA.addCircle(x + .31f * s, y + .6f * s, .19f * s, Path.Direction.CW);
        PA.addCircle(x + .53f * s, y + .46f * s, .25f * s, Path.Direction.CW);
        PA.addCircle(x + .75f * s, y + .61f * s, .17f * s, Path.Direction.CW);
        PA.addRoundRect(x + .12f * s, y + .55f * s, x + .92f * s, y + .78f * s, .115f * s, .115f * s, Path.Direction.CW);
        PA.setFillType(Path.FillType.WINDING);
        FP.setStyle(Paint.Style.FILL);
        FP.setShader(new LinearGradient(0, y + .25f * s, 0, y + .78f * s, top, bot, Shader.TileMode.CLAMP));
        FP.setShadowLayer(.06f * s, 0, .03f * s, 0x30000000);
        c.drawPath(PA, FP);
        FP.clearShadowLayer(); FP.setShader(null);
    }
    static void fog(Canvas c, float x, float y, float s) {
        FP.setShader(null); FP.setStyle(Paint.Style.STROKE); FP.setStrokeCap(Paint.Cap.ROUND); FP.setStrokeWidth(.085f * s); FP.setColor(0xE6FFFFFF);
        c.drawLine(x + .22f * s, y + .36f * s, x + .78f * s, y + .36f * s, FP);
        c.drawLine(x + .14f * s, y + .53f * s, x + .86f * s, y + .53f * s, FP);
        c.drawLine(x + .26f * s, y + .7f * s, x + .7f * s, y + .7f * s, FP);
        FP.setStyle(Paint.Style.FILL);
    }
    /** Lightning bolt, top centre at (cx, top), height hgt. */
    static void bolt(Canvas c, float cx, float top, float hgt, int col) {
        float k = hgt;
        PA.reset();
        PA.moveTo(cx + .08f * k, top);
        PA.lineTo(cx - .3f * k, top + .58f * k);
        PA.lineTo(cx - .02f * k, top + .58f * k);
        PA.lineTo(cx - .12f * k, top + k);
        PA.lineTo(cx + .3f * k, top + .38f * k);
        PA.lineTo(cx + .02f * k, top + .38f * k);
        PA.close();
        FP.setShader(null); FP.setStyle(Paint.Style.FILL); FP.setColor(col);
        c.drawPath(PA, FP);
    }
    static void clockIcon(Canvas c, float x, float y, float s) {
        FP.setShader(null); FP.setColor(0xE6FFFFFF);
        FP.setStyle(Paint.Style.STROKE); FP.setStrokeWidth(.13f * s); FP.setStrokeCap(Paint.Cap.ROUND);
        float cx = x + .5f * s, cy = y + .56f * s;
        c.drawCircle(cx, cy, .36f * s, FP);
        c.drawLine(cx, cy, cx, cy - .2f * s, FP);
        c.drawLine(cx, cy, cx + .14f * s, cy + .08f * s, FP);
        c.drawLine(x + .08f * s, y + .2f * s, x + .24f * s, y + .06f * s, FP);
        c.drawLine(x + .92f * s, y + .2f * s, x + .76f * s, y + .06f * s, FP);
        FP.setStyle(Paint.Style.FILL);
    }

    // ================================================================ the row
    static final class Host extends View {
        final float dp;
        final int[] LC = new int[2], LH = new int[2];
        Card[] cards = new Card[0]; int[] cardsFor;
        boolean dirty = true; long keysAt;
        final Matrix ext = new Matrix(), extLast = new Matrix();
        boolean extOk;
        final Paint BP = new Paint(Paint.FILTER_BITMAP_FLAG), TINT = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Rect RI = new Rect();
        boolean logged;
        final ViewTreeObserver.OnPreDrawListener pre = new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() { try { update(); } catch (Throwable t) { log("update: ", t); } return true; }
        };

        Host(Context c) {
            super(c);
            dp = c.getResources().getDisplayMetrics().density;
            setClickable(false); setFocusable(false); setLongClickable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            setWillNotDraw(false);
            setAlpha(0f);
        }
        int rowPx() { return Math.round(80f * dp); }
        @Override public boolean dispatchTouchEvent(MotionEvent e) { return false; }
        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            getViewTreeObserver().addOnPreDrawListener(pre);
            regBat(getContext().getApplicationContext() != null ? getContext().getApplicationContext() : getContext());
        }
        @Override protected void onDetachedFromWindow() {
            try { getViewTreeObserver().removeOnPreDrawListener(pre); } catch (Throwable ignored) {}
            for (Card k : cards) LiveBlur.drop(k);
            super.onDetachedFromWindow();
        }
        void kick() { if (dirty) invalidate(); }

        void update() {
            View clock = clockRef != null ? clockRef.get() : null;
            float vis = 0f;
            if (clock != null && clock.isAttachedToWindow() && baseH > 0 && awake) {
                float d = Math.max(0f, Math.min(1f, doze));
                float pa = clock.getParent() instanceof View ? CosClock.alphaChain((View) clock.getParent()) : 1f;
                vis = (1f - d) * (1f - d) * Weather.lockUiAmount() * pa;
                clock.getLocationOnScreen(LC);
                getLocationOnScreen(LH);
                float want = LC[1] + baseH + g("aodwp_lw_y", 0) * dp;
                float ty = getTranslationY() + (want - LH[1]);
                if (Math.abs(ty - getTranslationY()) > 0.5f) setTranslationY(ty);
            }
            vis = Math.max(0f, Math.min(1f, vis));
            if (Math.abs(getAlpha() - vis) > 0.002f || (vis == 0f && getAlpha() != 0f)) setAlpha(vis);
            float s0 = g("aodwp_lw_scale", 94) / 100f, sc = s0 + (1f - s0) * vis;
            if (Math.abs(getScaleX() - sc) > 0.0005f) { setPivotX(getWidth() / 2f); setPivotY(0f); setScaleX(sc); setScaleY(sc); }
            if (vis <= 0f) return;
            Context c = getContext();
            maybeFetch(c.getApplicationContext() != null ? c.getApplicationContext() : c);
            long now = SystemClock.uptimeMillis();
            if (now - keysAt > 1000 || dirty) {
                keysAt = now;
                if (layoutCards()) dirty = true;
                for (Card k : cards) if (!keyOf(c, k.kind).equals(k.key)) dirty = true;
            }
            int gm = g("aodwp_lw_glass", 0);
            boolean eo = gm != 2 && extMap(c, ext);
            if (eo != extOk || (eo && !ext.equals(extLast))) { extOk = eo; extLast.set(ext); dirty = true; }
            if (dirty) invalidate();
        }

        /** Places the cards on the 80 dp grid, centred. True if anything changed. */
        boolean layoutCards() {
            int[] s = slots();
            boolean ch = false;
            if (cardsFor != s || cards.length != s.length) {
                for (Card k : cards) LiveBlur.drop(k);
                cards = new Card[s.length];
                for (int i = 0; i < s.length; i++) { cards[i] = new Card(); cards[i].kind = s[i]; }
                cardsFor = s; ch = true;
            }
            float cell = 80f * dp, m = 10f * dp;
            float x = (getWidth() - cells(s) * cell) / 2f;
            for (Card k : cards) {
                float w = span(k.kind) * cell;
                float l = Math.round(x + m), t = Math.round(m), r = Math.round(x + w - m), b = Math.round(cell - m);
                if (k.r.left != l || k.r.top != t || k.r.right != r || k.r.bottom != b) { k.r.set(l, t, r, b); ch = true; k.key = ""; }
                x += w;
            }
            return ch;
        }

        @Override protected void onDraw(Canvas cv) {
            dirty = false;
            int sv = cv.save();
            try { drawCards(cv); } catch (Throwable t) { log("draw: ", t); ShaderGlass.extTex = null; }
            finally { cv.restoreToCount(sv); }
        }

        void drawCards(Canvas cv) {
            if (cards.length == 0 || getAlpha() <= 0f) return;
            Context c = getContext();
            int gm = g("aodwp_lw_glass", 0);
            float corner = g("aodwp_lw_corner", 1267) / 100f * dp;
            boolean nt = HyperGlass.night(c);
            int col = HyperGlass.blurColor(HyperGlass.F, nt);
            int sr = Math.round(g("aodwp_hglass_fradius", 30) * dp);
            float dim = Math.max(0f, Math.min(0.85f, WallDim.level + Stage.dim()));
            Bitmap t = tex;
            for (Card k : cards) {
                String key = keyOf(c, k.kind);
                if (k.bm == null || !key.equals(k.key)) {
                    try {
                        Bitmap nb = build(c, k.kind, Math.round(k.r.width()), Math.round(k.r.height()), dp);
                        if (k.bm != null) k.bm.recycle();
                        k.bm = nb; k.key = key;
                    } catch (Throwable e) { log("card " + k.kind + ": ", e); }
                }
                RI.set(Math.round(k.r.left), Math.round(k.r.top), Math.round(k.r.right), Math.round(k.r.bottom));
                boolean drawn = false, sg = false;
                if (gm != 2 && extOk && t != null && ShaderGlass.on()) {
                    ShaderGlass.extTex = t; ShaderGlass.EXT.set(ext);
                    try { drawn = sg = ShaderGlass.draw(cv, this, RI, corner, col, 1f, sr); }
                    finally { ShaderGlass.extTex = null; }
                    if (sg) LiveBlur.drop(k);
                }
                if (!drawn && gm != 1 && cv.isHardwareAccelerated() && LiveBlur.on()) {
                    if (LiveBlur.track(k, this, cv, RI, corner, sr, 1f)) {
                        TINT.setShader(null); TINT.setColor(col);
                        cv.drawRoundRect(k.r, corner, corner, TINT);
                        drawn = true;
                    }
                }
                if (!drawn) {
                    TINT.setShader(null);
                    TINT.setColor((col & 0xffffff) | (Math.max(Color.alpha(col), 0xb3) << 24));
                    cv.drawRoundRect(k.r, corner, corner, TINT);
                }
                if (sg && dim > 0.003f) {          // the lock dim sits on the wallpaper, under the glass
                    TINT.setShader(null); TINT.setColor(Math.round(255 * dim) << 24);
                    cv.drawRoundRect(k.r, corner, corner, TINT);
                }
                if (!sg && g("aodwp_cos_edge", 1) == 1) HyperGlass.drawEdge(cv, RI, corner, 255, dp);
                if (k.bm != null) cv.drawBitmap(k.bm, k.r.left, k.r.top, BP);
                if (!logged) { logged = true; log("drawing " + cards.length + " cards glass=" + (sg ? "shader" : drawn ? "live/tint" : "fallback") + " tex=" + (t != null) + " ext=" + extOk + " y=" + getTranslationY()); }
            }
        }
    }
}
