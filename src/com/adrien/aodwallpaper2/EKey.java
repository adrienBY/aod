package com.adrien.aodwallpaper2;

import android.content.ContentResolver;
import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

/**
 * v90 (system_server): the Essential Key turns the weather effect on and off.
 *
 * The key reaches Android as KEYCODE_UNKNOWN (0) with its own scan code (that's why remapping apps see "unknown
 * keycode 0"). We catch it where every key enters the window policy, before Nothing's handler: the first such key is
 * learned (aodwp_ekey_scan) so no other unknown key ever matches. Down, repeats and up are all consumed, so the
 * key no longer opens Essential Space while this is on (aodwp_ekey_wx, default on; off gives the key back).
 * A press toggles aodwp_wx: off <-> the last effect used (aodwp_wx_last, rain by default), with a haptic tick.
 */
final class EKey {
    static volatile long lastToggle;
    static Handler bg;

    static Context context(Object o) {
        try { Object c = de.robv.android.xposed.XposedHelpers.getObjectField(o, "mContext"); if (c instanceof Context) return (Context) c; } catch (Throwable ignored) {}
        try {
            Object s = de.robv.android.xposed.XposedHelpers.getObjectField(o, "mService");
            Object c = de.robv.android.xposed.XposedHelpers.getObjectField(s, "mContext");
            if (c instanceof Context) return (Context) c;
        } catch (Throwable ignored) {}
        return null;
    }

    /** True if the event is the Essential Key and was handled (caller returns 0: not passed on). Runs on the input thread: keep it light. */
    static boolean handle(Object thiz, Object[] args) {
        if (args == null || args.length < 1 || !(args[0] instanceof KeyEvent)) return false;
        KeyEvent e = (KeyEvent) args[0];
        if (e.getKeyCode() != KeyEvent.KEYCODE_UNKNOWN) return false;
        int sc = e.getScanCode();
        if (sc == 0 || e.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD) return false;
        if ((e.getFlags() & KeyEvent.FLAG_VIRTUAL_HARD_KEY) != 0) return false;
        final Context c = context(thiz);
        if (c == null) return false;
        final ContentResolver cr = c.getContentResolver();
        if (Settings.Global.getInt(cr, "aodwp_ekey_wx", 1) != 1) return false;
        int want = Settings.Global.getInt(cr, "aodwp_ekey_scan", 0);
        if (want != 0 && want != sc) return false;
        if (want == 0) {
            // learning: only from a built-in key device, never a fingerprint / touch sensor or an external keyboard
            String name = "?";
            try {
                android.view.InputDevice d = android.view.InputDevice.getDevice(e.getDeviceId());
                if (d != null) {
                    name = String.valueOf(d.getName()).toLowerCase(java.util.Locale.ROOT);
                    if (d.isExternal()) return false;
                    for (String bad : new String[]{"finger", "fpc", "goodix", "fp_", "_fp", "touch", "_ts", "-ts", "mouse", "stylus"})
                        if (name.contains(bad)) return false;
                }
            } catch (Throwable ignored) {}
            final String nm = name;
            final int s = sc, dev = e.getDeviceId();   // the event is recycled once we return: copy what we log
            post(new Runnable() { public void run() {
                try { Settings.Global.putInt(cr, "aodwp_ekey_scan", s); } catch (Throwable ignored) {}
                Hook.log("ekey: learned scan code " + s + " (device " + dev + " \"" + nm + "\")");
            }});
        }
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
            long now = SystemClock.uptimeMillis();
            if (now - lastToggle > 350) { lastToggle = now; post(new Runnable() { public void run() { toggle(c); } }); }
        }
        return true;
    }

    static void post(Runnable r) {
        try {
            if (bg == null) { HandlerThread t = new HandlerThread("aodwp-ekey"); t.start(); bg = new Handler(t.getLooper()); }
            bg.post(r);
        } catch (Throwable t) { Hook.log("ekey post: " + t); }
    }

    static void toggle(Context c) {
        try {
            ContentResolver cr = c.getContentResolver();
            int wx = Settings.Global.getInt(cr, "aodwp_wx", 0);
            boolean on;
            if (wx != 0) {
                Settings.Global.putInt(cr, "aodwp_wx_last", wx);
                Settings.Global.putInt(cr, "aodwp_wx", 0);
                on = false;
            } else {
                int last = Settings.Global.getInt(cr, "aodwp_wx_last", 2);
                if (last < 1 || last > 3) last = 2;
                Settings.Global.putInt(cr, "aodwp_wx", last);
                on = true;
            }
            try {
                Vibrator v = c.getSystemService(Vibrator.class);
                if (v != null) v.vibrate(VibrationEffect.createPredefined(on ? VibrationEffect.EFFECT_CLICK : VibrationEffect.EFFECT_TICK));
            } catch (Throwable ignored) {}
            Hook.log("ekey: weather " + (on ? "on (" + Settings.Global.getInt(cr, "aodwp_wx", 0) + ")" : "off"));
        } catch (Throwable t) { Hook.log("ekey toggle: " + t); }
    }
}
