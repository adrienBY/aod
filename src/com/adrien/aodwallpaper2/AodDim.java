package com.adrien.aodwallpaper2;

import android.content.Context;
import android.app.WallpaperManager;
import android.os.SystemClock;

/** v74 (SystemUI): is the current wallpaper a MIUI "super" wallpaper (which dims itself for the AOD)? Cached 2 s. */
final class AodDim {
    static long at; static boolean sup;
    static boolean superWallpaper() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - at < 2000 && at != 0) return sup;
        at = now;
        try {
            Context c = (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
            android.app.WallpaperInfo wi = c == null ? null : android.app.WallpaperManager.getInstance(c).getWallpaperInfo();
            sup = wi != null && wi.getPackageName() != null && wi.getPackageName().startsWith("com.miui.miwallpaper");
        } catch (Throwable t) { sup = true; }   // unknown -> keep the old behaviour
        return sup;
    }
    /** Sets a field (int / long / float...) declared on o's class or a superclass. */
    static void set(Object o, String name, Object val) throws Exception {
        for (Class<?> k = o.getClass(); k != null; k = k.getSuperclass()) {
            try { java.lang.reflect.Field f = k.getDeclaredField(name); f.setAccessible(true); f.set(o, val); return; }
            catch (NoSuchFieldException e) { }
        }
        throw new NoSuchFieldException(name);
    }
}
