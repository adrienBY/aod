package com.adrien.aodwallpaper2;

import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.Settings;

import java.util.concurrent.ConcurrentHashMap;

/**
 * The module's settings (Settings.Global ints), read from hot draw paths in every hooked process.
 *
 * A key is read from the system once; after that g() is a map lookup: no clock, no lock, no provider call. A
 * ContentObserver re-reads a key on its own thread when it changes, so a draw never waits for the settings provider.
 * (Until v158 every key expired after 30 s, all of them in the same frame: a frame with ~80 settings reads.)
 *
 * Android delays observers by up to 10 s for a process in the background (the launcher under another app), so the
 * launcher also calls reload() when it resumes. Code that needs a value written a moment ago by another process
 * (HomeClock's pose, system_server) reads Settings.Global directly instead.
 */
final class Cfg {
    private Cfg() {}

    private static final class E { volatile boolean set; volatile int v; }

    private static final ConcurrentHashMap<String, E> MAP = new ConcurrentHashMap<>(512);
    private static volatile Handler bg;
    private static volatile boolean live;          // the observer is registered
    private static volatile long retryAt;

    static int g(String k, int d) {
        E e = MAP.get(k);
        if (e == null) {
            Context c = Lucent.ctx();
            if (c == null) return d;               // too early in the process: nothing is cached yet
            if (!live && !watch(c)) return direct(c, k, d);
            // the entry goes in before the read: a change that lands in between finds it and reads again
            E n = new E(), o = MAP.putIfAbsent(k, n);
            e = o != null ? o : n;
            load(c.getContentResolver(), k, e);
        }
        return e.set ? e.v : d;
    }

    static int direct(Context c, String k, int d) {
        try { return Settings.Global.getInt(c.getContentResolver(), k, d); } catch (Throwable t) { return d; }
    }

    private static void load(ContentResolver cr, String k, E e) {
        synchronized (e) {                         // the later read always wins
            try {
                String s = Settings.Global.getString(cr, k);
                if (s == null) { e.set = false; return; }
                e.v = Integer.parseInt(s);
                e.set = true;
            } catch (NumberFormatException x) { e.set = false; }
            catch (Throwable ignored) {}           // provider unavailable: keep what we have
        }
    }

    /** Registers the observer (once). False = not possible yet: callers read directly, retried every 2 s. */
    private static synchronized boolean watch(final Context c) {
        if (live) return true;
        long now = SystemClock.uptimeMillis();
        if (now < retryAt) return false;
        retryAt = now + 2000;
        try {
            if (bg == null) {
                HandlerThread ht = new HandlerThread("aodwp-settings", android.os.Process.THREAD_PRIORITY_BACKGROUND);
                ht.start();
                bg = new Handler(ht.getLooper());
            }
            final ContentResolver cr = c.getContentResolver();
            cr.registerContentObserver(Settings.Global.CONTENT_URI, true, new ContentObserver(bg) {
                @Override public void onChange(boolean self, Uri u) {
                    String k = u == null ? null : u.getLastPathSegment();
                    if (k == null || "global".equals(k)) { loadAll(cr); return; }
                    E e = MAP.get(k);
                    if (e != null) load(cr, k, e);
                    if (k.startsWith("aodwp_wx")) try { Weather.settingsChanged(); } catch (Throwable ignored) {}   // (not loadable in the settings app)
                }
            });
            live = true;
        } catch (Throwable t) { try { Hook.log("settings observer: ", t); } catch (Throwable ignored) {} }
        return live;
    }

    private static void loadAll(ContentResolver cr) {
        for (java.util.Map.Entry<String, E> e : MAP.entrySet()) load(cr, e.getKey(), e.getValue());
    }

    /** Re-reads every known key on the settings thread. */
    static void reload() {
        final Context c = Lucent.ctx(); Handler h = bg;
        if (c == null || h == null) return;
        h.post(new Runnable() { @Override public void run() { loadAll(c.getContentResolver()); } });
    }
}
