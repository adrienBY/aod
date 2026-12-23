package com.adrien.aodwallpaper2;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.app.WallpaperManager;
import android.os.IBinder;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.WindowManager;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

// v3: keep SystemUI's own screen-off path (no black flash) but make the light-reveal scrim
// see-through; force the wallpaper on the AOD; tell the MIUI super wallpaper the instant an
// unlock starts ("android.wallpaper.keyguardgoingaway"), which Nothing OS never sends.
public class Hook implements IXposedHookLoadPackage {
    static volatile long sleepAt;
    static final ThreadLocal<Object> BLANK = new ThreadLocal<>();
    static final String TAG = "AODWP29: ";
    static final int FLAG_SHOW_WALLPAPER = 0x100000;
    static final String KEY = "doze_always_on_wallpaper_enabled";
    static final String CMD_GOING_AWAY = "android.wallpaper.keyguardgoingaway";
    static volatile Object nswc;          // NotificationShadeWindowControllerImpl
    static volatile long lastSent;
    static boolean installed;

    // Status lines are written while a process starts (its first 30 s: which hooks went in) and after that only with
    // aodwp_debug = 1. Errors are always written, a repeating one at most every 10 s.
    static final long START = SystemClock.uptimeMillis();
    static volatile boolean server;                // system_server: always logs (a few lines per lock), never uses Cfg
    static boolean dbg() { return Cfg.g("aodwp_debug", 0) == 1; }
    static void log(String s) {
        if (!server && SystemClock.uptimeMillis() - START > 30000 && !dbg()) return;
        XposedBridge.log(TAG + s);
    }
    private static final java.util.HashMap<String, Long> ERR = new java.util.HashMap<>();
    static void log(String where, Throwable t) { log(where, t, ""); }
    static void log(String where, Throwable t, String more) {
        long now = SystemClock.uptimeMillis();
        synchronized (ERR) {
            Long at = ERR.get(where);
            if (at != null && now - at < 10000) return;
            if (ERR.size() > 200) ERR.clear();
            ERR.put(where, now);
        }
        StringBuilder b = new StringBuilder(TAG).append(where).append(t).append(more);
        try { StackTraceElement[] st = t.getStackTrace(); for (int i = 0; i < Math.min(3, st.length); i++) b.append(" < ").append(st[i]); } catch (Throwable ignored) {}
        XposedBridge.log(b.toString());
    }

    static void sendGoingAway(String why) {
        try { WallClock.unlockArm(why); } catch (Throwable t) { log("wclock unlock: ", t); }   // v101: before onUnlock (the view must hold still)
        try { Fp.unlocked(); } catch (Throwable ignored) {}
        try { CosClock.onUnlock(); } catch (Throwable ignored) {}
        try { Scene.abortAll("going away: " + why); } catch (Throwable ignored) {}
        long now = SystemClock.uptimeMillis();
        if (now - lastSent < 1500) return;
        try {
            Object c = nswc;
            if (c == null) { log("no shade controller yet (" + why + ")"); return; }
            View root = (View) XposedHelpers.getObjectField(c, "mWindowRootView");
            IBinder token = root.getWindowToken();
            if (token == null) { log("no window token (" + why + ")"); return; }
            WallpaperManager.getInstance(root.getContext())
                .sendWallpaperCommand(token, CMD_GOING_AWAY, 0, 0, 0, null);
            lastSent = now;
            homeBroadcast(root.getContext(), Home.ACTION_IN);
            log("going-away sent: " + why);
        } catch (Throwable t) { log("send failed (" + why + "): ", t); }
    }

    static void homeBroadcast(Context c, String action) {
        try {
            c.sendBroadcast(new Intent(action).setPackage("com.nothing.launcher")
                .putExtra("drop", FpDrop.active).putExtra("wpu", Home.ACTION_IN.equals(action) && WallClock.unlockArmed())
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND));
        } catch (Throwable t) { log("broadcast " + action + ": ", t); }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if ("com.nothing.launcher".equals(lp.packageName)) { Home.install(lp.classLoader); Lucent.install(lp.classLoader, true);
            try { HyperTrans.install(lp.classLoader); } catch (Throwable t) { log("trans: ", t); }
            try { HyperGlass.install(lp.classLoader); } catch (Throwable t) { log("glass: ", t); }
            try { HyperIcons.install(lp.classLoader); } catch (Throwable t) { log("icons: ", t); }
            try { HomeClock.install(lp.classLoader); } catch (Throwable t) { log("hclock: ", t); }
            try { Weather.installHome(lp.classLoader); } catch (Throwable t) { log("wx: ", t); }
            return; }
        if (lp.packageName.startsWith("com.miui.miwallpaper")) { Wp.install(lp.classLoader); return; }
        if ("android".equals(lp.packageName)) { server = true; Sys.install(lp.classLoader); return; }
        if ("com.nothing.wallpaper".equals(lp.packageName)) { Lucent.picker(lp.classLoader); return; }
        if (!"com.android.systemui".equals(lp.packageName) || installed) return;
        final ClassLoader cl = lp.classLoader;
        if (XposedHelpers.findClassIfExists(
                "com.android.systemui.shade.NotificationShadeWindowControllerImpl", cl) == null) return;
        installed = true;
        Lucent.install(cl, false);
        Clock.install(cl);
        Fp.install(cl);
        FpDrop.install(cl);
        try { Weather.installLock(cl); } catch (Throwable t) { log("wx lock: ", t); }

        // 1) Keep the AOD-wallpaper secure setting on.
        try {
            XposedHelpers.findAndHookMethod("android.app.Instrumentation", cl,
                "callApplicationOnCreate", "android.app.Application", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            Application app = (Application) p.args[0];
                            Shot.register(app);
                            try { Scene.register(app); } catch (Throwable t) { log("scene reg: ", t); }
                            try { ShadeDim.register(app); } catch (Throwable t) { log("shadedim reg: ", t); }
                            FpDrop.boot(app);
                            if (Settings.Secure.getInt(app.getContentResolver(), KEY, 0) != 1)
                                Settings.Secure.putInt(app.getContentResolver(), KEY, 1);
                        } catch (Throwable t) { log("setting: ", t); }
                    }
                });
        } catch (Throwable t) { log("hook setting: ", t); }

        // 2) Locking from an unlocked screen takes the lock-screen path: no Nothing screen-off
        //    animation (keyguard shows at once), and SystemUI keeps controlling screen-off so the
        //    display stays on and fades into the AOD (no power-manager blanking = no black flash).
        for (String c : new String[]{
                "com.android.systemui.statusbar.phone.UnlockedScreenOffAnimationController"}) {
            try {
                XposedHelpers.findAndHookMethod(c, cl, "shouldPlayUnlockedScreenOffAnimation",
                    XC_MethodReplacement.returnConstant(Boolean.FALSE));
                log("unlocked screen-off anim off");
            } catch (Throwable t) { log("hook unlocked anim: ", t); }
        }
        try {
            XposedHelpers.findAndHookMethod("com.android.systemui.statusbar.phone.DozeParameters", cl,
                "setControlScreenOffAnimation", boolean.class, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            Object aod = XposedHelpers.callMethod(p.thisObject, "getAlwaysOn");
                            if (aod instanceof Boolean && (Boolean) aod && !(Boolean) p.args[0]) {
                                p.args[0] = Boolean.TRUE;
                            }
                        } catch (Throwable t) { log("controlScreenOff: ", t); }
                    }
                });
            log("control screen-off hook ok");
        } catch (Throwable t) { log("hook controlScreenOff: ", t); }

        // 3) Wallpaper window stays shown while dozing with AOD on; remember the controller.
        try {
            XposedHelpers.findAndHookMethod(
                "com.android.systemui.shade.NotificationShadeWindowControllerImpl", cl,
                "applyKeyguardFlags", "com.android.systemui.shade.NotificationShadeWindowState",
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        nswc = p.thisObject;
                        try {
                            Object s = p.args[0];
                            if (!XposedHelpers.getBooleanField(s, "dozing")) return;
                            if (XposedHelpers.getBooleanField(s, "mediaBackdropShowing")) return;
                            Object dp = XposedHelpers.getObjectField(p.thisObject, "mDozeParameters");
                            Object aod = XposedHelpers.callMethod(dp, "getAlwaysOn");
                            if (!(aod instanceof Boolean) || !((Boolean) aod)) return;
                            WindowManager.LayoutParams lpc = (WindowManager.LayoutParams)
                                XposedHelpers.getObjectField(p.thisObject, "mLpChanged");
                            lpc.flags |= FLAG_SHOW_WALLPAPER;
                        } catch (Throwable t) { log("applyKeyguardFlags: ", t); }
                    }
                });
            log("flag hook ok");
        } catch (Throwable t) { log("hook applyKeyguardFlags: ", t); }

        // 4a) Biometric unlock: fire as soon as SystemUI decides to unlock (before waking from AOD).
        try {
            XposedHelpers.findAndHookMethod("com.android.systemui.statusbar.phone.BiometricUnlockController", cl,
                "startWakeAndUnlock", int.class,
                "com.android.systemui.keyguard.shared.model.BiometricUnlockSource", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        int m = (Integer) p.args[0];
                        // v37: unlock from the visible lock screen -> liquid drop (falls back to stock on any failure)
                        if (m == 5 && FpDrop.tryStart(p)) { sendGoingAway("biometric mode 5 (drop)"); return; }
                        // 1 wake&unlock, 2 pulsing, 5 unlock collapsing, 6 dismiss bouncer, 7 from dream
                        if (m == 1 || m == 2 || m == 5 || m == 6 || m == 7) sendGoingAway("biometric mode " + m);
                    }
                });
            log("biometric hook ok");
        } catch (Throwable t) { log("hook biometric: ", t); }

        // 4b) Any unlock (PIN, swipe, Smart Lock): keyguard going away.
        try {
            XposedHelpers.findAndHookMethod("com.android.systemui.statusbar.policy.KeyguardStateControllerImpl", cl,
                "notifyKeyguardGoingAway", boolean.class, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        if ((Boolean) p.args[0]) sendGoingAway("keyguard going away");
                    }
                });
            log("going-away hook ok");
        } catch (Throwable t) { log("hook going-away: ", t); }
        // 5) Premium lock: tell the launcher to zoom/fade out the moment sleep starts (unlocked only).
        try {
            XposedHelpers.findAndHookMethod("com.android.systemui.keyguard.KeyguardViewMediator", cl,
                "onStartedGoingToSleep", int.class, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (XposedHelpers.getBooleanField(p.thisObject, "mShowing")) return;
                            homeBroadcast((Context) XposedHelpers.getObjectField(p.thisObject, "mContext"), Home.ACTION_OUT);
                        } catch (Throwable t) { log("sleep: ", t); }
                    }
                });
            log("sleep hook ok");
        } catch (Throwable t) { log("hook sleep: ", t); }

        // 7) Lock from home: WM is told the lockscreen is visible only when "awake || concealed",
        //    and "concealed" waited for Nothing's black light-reveal. Treat sleep as concealed at once,
        //    so keyguard + wallpaper take over immediately instead of ~600 ms of black.
        int m = 0;
        Class<?> pairC = XposedHelpers.findClassIfExists("kotlin.Pair", cl);
        for (int i = 1; i <= 15 && pairC != null; i++) {
            Class<?> mc = XposedHelpers.findClassIfExists(
                "com.android.systemui.keyguard.domain.interactor.WindowManagerLockscreenVisibilityInteractor$special$$inlined$map$" + i + "$2", cl);
            if (mc == null) continue;
            final Class<?> pc = pairC;
            try {
                XposedBridge.hookAllMethods(mc, "emit", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            Object o = p.args[0];
                            if (o == null || !pc.isInstance(o)) return;
                            Object a = XposedHelpers.getObjectField(o, "first"), b = XposedHelpers.getObjectField(o, "second");
                            if (a == null || !a.getClass().getName().endsWith("WakefulnessModel")) return;
                            if (!(b instanceof Boolean) || (Boolean) b) return;
                            p.args[0] = pc.getConstructor(Object.class, Object.class).newInstance(a, Boolean.TRUE);
                        } catch (Throwable t) { log("conceal: ", t); }
                    }
                });
                m++;
            } catch (Throwable ignored) {}
        }
        log("conceal maps hooked: " + m);

        // 8) Keyguard appearing (screen still on during our power sequence): shell's finish
        //    transaction hides the TO_BACK wallpaper for one frame before the keyguard becomes
        //    the wallpaper target -> one black frame. Keep the wallpaper leash shown.
        try {
            Class<?> kth = XposedHelpers.findClass("com.android.wm.shell.keyguard.KeyguardTransitionHandler", cl);
            XposedBridge.hookAllMethods(kth, "startAnimation", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args.length < 4 || p.args[1] == null || !p.args[1].getClass().getName().equals("android.window.TransitionInfo")) return;
                        Object info = p.args[1];
                        int ifl = (Integer) XposedHelpers.callMethod(info, "getFlags");
                        // v77: Android 16 shell: KeyguardTransitionHandler.isKeyguardAppearing = flags & 0x800 (TRANSIT_FLAG_KEYGUARD_APPEARING) or 0x8000.
                        // (0x40 was wrong: that is the "keyguard locked" flag used for occlude / unocclude.)
                        if ((ifl & 0x800) == 0 && (ifl & 0x8000) == 0) return;
                        if (Scene.owner()) return;                    // SystemUI owns the scene (Scene.java) and keeps the wallpaper itself
                        log("kg appear (old path): type=" + XposedHelpers.callMethod(info, "getType") + " flags=0x" + Integer.toHexString(ifl));
                        if (Home.g("aodwp_kgwp", 1) != 1) return;
                        android.view.SurfaceControl.Transaction ft = null;
                        for (int i = p.args.length - 1; i >= 0; i--) if (p.args[i] instanceof android.view.SurfaceControl.Transaction) { ft = (android.view.SurfaceControl.Transaction) p.args[i]; break; }
                        if (ft == null) return;
                        int k = 0;
                        for (Object ch : (java.util.List<?>) XposedHelpers.callMethod(info, "getChanges")) {
                            int md = (Integer) XposedHelpers.callMethod(ch, "getMode"), fl = (Integer) XposedHelpers.callMethod(ch, "getFlags");
                            android.view.SurfaceControl l = (android.view.SurfaceControl) XposedHelpers.callMethod(ch, "getLeash");
                            if ((fl & 2) != 0 && (md == 2 || md == 4) && l != null) { XposedHelpers.callMethod(ft, "show", l); XposedHelpers.callMethod(ft, "setAlpha", l, 1f); k++; }
                        }
                        if (k > 0) log("kg appear: kept wallpaper x" + k);
                    } catch (Throwable t) { log("kgwp: ", t); }
                }
            });
            log("kg appear wallpaper hook ok");
        } catch (Throwable t) { log("kgwp hook: ", t); }
        // 8b) v77: SystemUI owns the whole screen-off scene (home fade + wallpaper dim + finish), see Scene.java
        try { Scene.install(cl); } catch (Throwable t) { log("scene install: ", t); }
        try { ShadeDim.install(cl); } catch (Throwable t) { log("shadedim install: ", t); }
        try { WallDim.install(cl); } catch (Throwable t) { log("walldim install: ", t); }
        try { Scene.installScrim(cl); } catch (Throwable t) { log("scene scrim: ", t); }
        try { WallClock.installScrim(cl); } catch (Throwable t) { log("wclock scrim: ", t); }
        try { WallClock.installBurnIn(cl); } catch (Throwable t) { log("wclock burnin: ", t); }
        try { WallClock.installReveal(cl); } catch (Throwable t) { log("wclock reveal: ", t); }
        try { WallClock.installDate(cl); } catch (Throwable t) { log("wclock date: ", t); }
        try { WallClock.installBehindScrim(cl); } catch (Throwable t) { log("wclock behind: ", t); }
        try { Scene.installDebug(cl); } catch (Throwable t) { log("scene dbg: ", t); }

        // 9) Debug (aodwp_dbg=1): scrim colours + light reveal amount, deduped.
        try {
            final java.util.HashMap<Object, String> last = new java.util.HashMap<>();
            Class<?> scC = XposedHelpers.findClass("com.android.systemui.statusbar.phone.ScrimController", cl);
            XposedBridge.hookAllMethods(scC, "updateScrimColor", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (Home.g("aodwp_dbg", 0) != 1 || p.args.length < 3) return;
                    String id = "?"; try { id = ((android.view.View) p.args[0]).getResources().getResourceEntryName(((android.view.View) p.args[0]).getId()); } catch (Throwable ignored) {}
                    String v = String.format("%.2f #%08x", (Float) p.args[1], (Integer) p.args[2]);
                    if (v.equals(last.get(p.args[0]))) return; last.put(p.args[0], v);
                    log("dbg scrim " + id + " " + v);
                }
            });
            XposedBridge.hookAllMethods(scC, "transitionTo", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (Home.g("aodwp_dbg", 0) == 1 && p.args.length > 0 && p.args[0] instanceof Enum) log("dbg scrim -> " + ((Enum<?>) p.args[0]).name());
                }
            });
            Class<?> lrs = XposedHelpers.findClassIfExists("com.android.systemui.statusbar.LightRevealScrim", cl);
            if (lrs != null) XposedBridge.hookAllMethods(lrs, "setRevealAmount", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (Home.g("aodwp_dbg", 0) != 1) return;
                    String v = String.format("%.1f", (Float) p.args[0]);
                    if (v.equals(last.get(p.thisObject))) return; last.put(p.thisObject, v);
                    log("dbg reveal " + v + " vis=" + ((android.view.View) p.thisObject).getVisibility());
                }
            });
        } catch (Throwable t) { log("dbg hooks: ", t); }

        // 10) Nothing's AODClockCover: an opaque black SurfaceFlinger layer shown over everything above
        //     the fingerprint sensor on finger-down in AOD (released ~0.5 s later on wake). On a black AOD it's
        //     invisible; over the Earth AOD it's the "clock flicker". Keep it hidden.
        try {
            Class<?> cc = XposedHelpers.findClassIfExists("com.nothing.systemui.doze.AODClockCoverController", cl);
            if (cc != null) {
                XposedBridge.hookAllMethods(cc, "showSurface", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        if (Home.g("aodwp_nocover", 1) == 1) p.setResult(Boolean.TRUE);
                    }
                });
                // The fingerprint HAL itself flips SurfaceFlinger's cover flag on finger-down, so also make
                // both cover layers fully transparent (clock cover + full-screen wake mask).
                XC_MethodHook zero = new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        if (Home.g("aodwp_nocover", 1) != 1) return;
                        for (int i = 0; i < p.args.length; i++) if (p.args[i] instanceof Float && (Float) p.args[i] > 0f) p.args[i] = 0f;
                    }
                };
                XposedBridge.hookAllMethods(cc, "attachSurface", zero);
                XposedBridge.hookAllMethods(cc, "setAlpha", zero);
                log("aod cover hook ok");
            }
        } catch (Throwable t) { log("cover hook: ", t); }

        // 12) Keep the panel in its normal (120 Hz, full brightness) state until the earth's AOD
        //     zoom has finished, then enter DOZE (30 Hz). Without it the last third ran at 30 Hz.
        try {
            Class<?> kvm = XposedHelpers.findClassIfExists("com.android.systemui.keyguard.KeyguardViewMediator", cl);
            if (kvm != null) XposedBridge.hookAllMethods(kvm, "onStartedGoingToSleep", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) { sleepAt = android.os.SystemClock.uptimeMillis(); }
            });
            Class<?> dss = XposedHelpers.findClassIfExists("com.android.systemui.doze.DozeScreenState", cl);
            if (dss != null) XposedBridge.hookAllMethods(dss, "applyPendingScreenState", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        int st = XposedHelpers.getIntField(p.thisObject, "mPendingScreenState");
                        try { Probe.display(st); } catch (Throwable ignored) {}
                        if (st != 3 && st != 4) return; // Display.STATE_DOZE / DOZE_SUSPEND
                        long left = sleepAt + Home.g("aodwp_doze_hold", 750) - android.os.SystemClock.uptimeMillis();
                        if (left <= 5 || left > 3000) return;
                        android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(p.thisObject, "mHandler");
                        Runnable r = (Runnable) XposedHelpers.getObjectField(p.thisObject, "mApplyPendingScreenState");
                        h.removeCallbacks(r); h.postDelayed(r, left);
                        p.setResult(null);
                        log("doze held " + left + "ms");
                    } catch (Throwable t) { log("doze hold: ", t); }
                }
            });
            log("doze hold hook ok");
        } catch (Throwable t) { log("doze hold hook: ", t); }

        // 11) No "unlocked screen-off" light-reveal: it blacks the screen for 500ms and delays the
        // keyguard, so sleeping from home sometimes went home -> black -> AOD instead of the smooth path.
        try {
            Class<?> uso = XposedHelpers.findClassIfExists("com.android.systemui.statusbar.phone.UnlockedScreenOffAnimationController", cl);
            if (uso != null) {
                XC_MethodHook no = new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        if (Home.g("aodwp_nouso", 1) != 1) return;
                        if ("startAnimation".equals(p.method.getName())) {
                            try { XposedHelpers.setObjectField(p.thisObject, "decidedToAnimateGoingToSleep", Boolean.FALSE); } catch (Throwable ignored) {}
                            log("screen-off reveal skipped");
                        }
                        p.setResult(Boolean.FALSE);
                    }
                };
                for (String um : new String[]{"startAnimation", "shouldPlayUnlockedScreenOffAnimation", "getShouldPlayAnimation",
                        "shouldDelayKeyguardShow", "shouldDelayDisplayDozeTransition", "overrideNotificationsDozeAmount"})
                    XposedBridge.hookAllMethods(uso, um, no);
                log("screen-off reveal hook ok");
            }
        } catch (Throwable t) { log("uso hook: ", t); }

        // 6) No black front scrim on the AOD: the MIUI wallpaper dims itself for AOD.
        int n = 0;
        for (int i = 1; i <= 20; i++) {
            Class<?> sc = XposedHelpers.findClassIfExists("com.android.systemui.statusbar.phone.ScrimState$" + i, cl);
            if (sc == null) continue;
            try {
                XposedBridge.hookAllMethods(sc, "prepare", new XC_MethodHook() {
                    // Waking from our (non-black) AOD: stock blanks the whole display with an opaque black
                    // scrim until the panel is on (invisible on a black AOD, a visible black flash here).
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args.length < 1 || !(p.args[0] instanceof Enum) || !"AOD".equals(((Enum<?>) p.args[0]).name())) return;
                            String me = ((Enum<?>) p.thisObject).name();
                            if ("AOD".equals(me) || "PULSING".equals(me) || Home.g("aodwp_noblank", 1) != 1) return;
                            if (XposedHelpers.getBooleanField(p.thisObject, "mDisplayRequiresBlanking")) {
                                XposedHelpers.setBooleanField(p.thisObject, "mDisplayRequiresBlanking", false);
                                BLANK.set(p.thisObject);
                                log("no blank: AOD -> " + me);
                            }
                        } catch (Throwable t) { log("noblank: ", t); }
                    }
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (BLANK.get() == p.thisObject) { BLANK.set(null); try { XposedHelpers.setBooleanField(p.thisObject, "mDisplayRequiresBlanking", true); } catch (Throwable ignored) {} }
                        try {
                            String st = ((Enum<?>) p.thisObject).name();
                            // v77f: while our in-shade dim is live it IS the wallpaper dim: the keyguard/AOD behind scrim stays clear
                            if ((ShadeDim.active() || WallDim.active()) && ("KEYGUARD".equals(st) || "AOD".equals(st))) {
                                XposedHelpers.setFloatField(p.thisObject, "mBehindAlpha", 0f);
                                try { AodDim.set(p.thisObject, "mAnimationDuration", Long.valueOf(0L)); } catch (Throwable ignored) {}
                                log("shadedim: " + st + " behind scrim -> 0 (shade dim " + ShadeDim.level + ")");
                                if ("KEYGUARD".equals(st)) return;
                            }
                            if (!"AOD".equals(st)) return;
                            float f = XposedHelpers.getFloatField(p.thisObject, "mFrontAlpha");
                            if (f != 0f) { log("AOD front scrim " + f + " -> 0"); XposedHelpers.setFloatField(p.thisObject, "mFrontAlpha", 0f); }
                            // v74: locking from an unlocked screen: no momentary black blank of the display (the black flash)
                            if (Lucent.g("aodwp_noblank_sleep", 1) == 1) {
                                try { if (XposedHelpers.getBooleanField(p.thisObject, "mBlankScreen")) { XposedHelpers.setBooleanField(p.thisObject, "mBlankScreen", false); log("no blank: -> AOD"); } } catch (Throwable ignored) {}
                            }
                            // v74: non-super wallpapers just DIM on the AOD (stock puts an opaque black behind-scrim over them)
                            int dim = Lucent.g("aodwp_aod_dim", 50);
                            if (ShadeDim.active() || WallDim.active()) { /* v77f/v79: the dim lives in the shade / the wallpaper */ }
                            else if (dim >= 0 && dim < 100 && !AodDim.superWallpaper()) {
                                log("AOD dim via behind scrim " + dim + "%");
                                XposedHelpers.setFloatField(p.thisObject, "mBehindAlpha", dim / 100f);
                                try { AodDim.set(p.thisObject, "mBehindTint", Integer.valueOf(0xff000000)); } catch (Throwable ignored) {}
                                long dur = Math.max(0, Lucent.g("aodwp_aod_dim_ms", 700));
                                if (Scene.maskLive()) {   // v77: our dim layer is already at this dim: jump straight to it, then drop the layer
                                    dur = 0;
                                    try { AodDim.set(p.thisObject, "mAnimateChange", Boolean.FALSE); } catch (Throwable ignored) {}
                                    Scene.handover();
                                }
                                try { AodDim.set(p.thisObject, "mAnimationDuration", Long.valueOf(dur)); } catch (Throwable ignored) {}
                            }
                        } catch (Throwable t) { log("scrim: ", t); }
                    }
                });
                n++;
            } catch (Throwable ignored) {}
        }
        log("scrim states hooked: " + n);
    }
}
