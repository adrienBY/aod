package com.adrien.aodwallpaper2;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.view.animation.PathInterpolator;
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

    static void log(String s) { XposedBridge.log(TAG + s); }

    static void sendGoingAway(String why) {
        try { WallClock.unlockArm(why); } catch (Throwable t) { log("wclock unlock: " + t); }   // v101: before onUnlock (the view must hold still)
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
        } catch (Throwable t) { log("send failed (" + why + "): " + t); }
    }

    static void homeBroadcast(Context c, String action) {
        try {
            c.sendBroadcast(new Intent(action).setPackage("com.nothing.launcher")
                .putExtra("drop", FpDrop.active).putExtra("wpu", Home.ACTION_IN.equals(action) && WallClock.unlockArmed())
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND));
        } catch (Throwable t) { log("broadcast " + action + ": " + t); }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if ("com.nothing.launcher".equals(lp.packageName)) { Home.install(lp.classLoader); Lucent.install(lp.classLoader, true);
            try { HyperTrans.install(lp.classLoader); } catch (Throwable t) { log("trans: " + t); }
            try { HyperGlass.install(lp.classLoader); } catch (Throwable t) { log("glass: " + t); }
            try { HyperIcons.install(lp.classLoader); } catch (Throwable t) { log("icons: " + t); }
            try { HomeClock.install(lp.classLoader); } catch (Throwable t) { log("hclock: " + t); }
            try { Weather.installHome(lp.classLoader); } catch (Throwable t) { log("wx: " + t); }
            return; }
        if (lp.packageName.startsWith("com.miui.miwallpaper")) { Wp.install(lp.classLoader); return; }
        if ("android".equals(lp.packageName)) { Sys.install(lp.classLoader); return; }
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
        try { Weather.installLock(cl); } catch (Throwable t) { log("wx lock: " + t); }

        // 1) Keep the AOD-wallpaper secure setting on.
        try {
            XposedHelpers.findAndHookMethod("android.app.Instrumentation", cl,
                "callApplicationOnCreate", "android.app.Application", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            Application app = (Application) p.args[0];
                            Shot.register(app);
                            try { Scene.register(app); } catch (Throwable t) { log("scene reg: " + t); }
                            try { ShadeDim.register(app); } catch (Throwable t) { log("shadedim reg: " + t); }
                            FpDrop.boot(app);
                            if (Settings.Secure.getInt(app.getContentResolver(), KEY, 0) != 1)
                                Settings.Secure.putInt(app.getContentResolver(), KEY, 1);
                        } catch (Throwable t) { log("setting: " + t); }
                    }
                });
        } catch (Throwable t) { log("hook setting: " + t); }

        // 2) Locking from an unlocked screen takes the lock-screen path: no Nothing screen-off
        //    animation (keyguard shows at once), and SystemUI keeps controlling screen-off so the
        //    display stays on and fades into the AOD (no power-manager blanking = no black flash).
        for (String c : new String[]{
                "com.android.systemui.statusbar.phone.UnlockedScreenOffAnimationController"}) {
            try {
                XposedHelpers.findAndHookMethod(c, cl, "shouldPlayUnlockedScreenOffAnimation",
                    XC_MethodReplacement.returnConstant(Boolean.FALSE));
                log("unlocked screen-off anim off");
            } catch (Throwable t) { log("hook unlocked anim: " + t); }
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
                        } catch (Throwable t) { log("controlScreenOff: " + t); }
                    }
                });
            log("control screen-off hook ok");
        } catch (Throwable t) { log("hook controlScreenOff: " + t); }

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
                        } catch (Throwable t) { log("applyKeyguardFlags: " + t); }
                    }
                });
            log("flag hook ok");
        } catch (Throwable t) { log("hook applyKeyguardFlags: " + t); }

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
        } catch (Throwable t) { log("hook biometric: " + t); }

        // 4b) Any unlock (PIN, swipe, Smart Lock): keyguard going away.
        try {
            XposedHelpers.findAndHookMethod("com.android.systemui.statusbar.policy.KeyguardStateControllerImpl", cl,
                "notifyKeyguardGoingAway", boolean.class, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        if ((Boolean) p.args[0]) sendGoingAway("keyguard going away");
                    }
                });
            log("going-away hook ok");
        } catch (Throwable t) { log("hook going-away: " + t); }
        // 5) Premium lock: tell the launcher to zoom/fade out the moment sleep starts (unlocked only).
        try {
            XposedHelpers.findAndHookMethod("com.android.systemui.keyguard.KeyguardViewMediator", cl,
                "onStartedGoingToSleep", int.class, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (XposedHelpers.getBooleanField(p.thisObject, "mShowing")) return;
                            homeBroadcast((Context) XposedHelpers.getObjectField(p.thisObject, "mContext"), Home.ACTION_OUT);
                        } catch (Throwable t) { log("sleep: " + t); }
                    }
                });
            log("sleep hook ok");
        } catch (Throwable t) { log("hook sleep: " + t); }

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
                        } catch (Throwable t) { log("conceal: " + t); }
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
                    } catch (Throwable t) { log("kgwp: " + t); }
                }
            });
            log("kg appear wallpaper hook ok");
        } catch (Throwable t) { log("kgwp hook: " + t); }
        // 8b) v77: SystemUI owns the whole screen-off scene (home fade + wallpaper dim + finish), see Scene.java
        try { Scene.install(cl); } catch (Throwable t) { log("scene install: " + t); }
        try { ShadeDim.install(cl); } catch (Throwable t) { log("shadedim install: " + t); }
        try { WallDim.install(cl); } catch (Throwable t) { log("walldim install: " + t); }
        try { Scene.installScrim(cl); } catch (Throwable t) { log("scene scrim: " + t); }
        try { WallClock.installScrim(cl); } catch (Throwable t) { log("wclock scrim: " + t); }
        try { WallClock.installBurnIn(cl); } catch (Throwable t) { log("wclock burnin: " + t); }
        try { WallClock.installReveal(cl); } catch (Throwable t) { log("wclock reveal: " + t); }
        try { WallClock.installDate(cl); } catch (Throwable t) { log("wclock date: " + t); }
        try { WallClock.installBehindScrim(cl); } catch (Throwable t) { log("wclock behind: " + t); }
        try { Scene.installDebug(cl); } catch (Throwable t) { log("scene dbg: " + t); }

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
        } catch (Throwable t) { log("dbg hooks: " + t); }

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
        } catch (Throwable t) { log("cover hook: " + t); }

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
                    } catch (Throwable t) { log("doze hold: " + t); }
                }
            });
            log("doze hold hook ok");
        } catch (Throwable t) { log("doze hold hook: " + t); }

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
        } catch (Throwable t) { log("uso hook: " + t); }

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
                        } catch (Throwable t) { log("noblank: " + t); }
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
                        } catch (Throwable t) { log("scrim: " + t); }
                    }
                });
                n++;
            } catch (Throwable ignored) {}
        }
        log("scrim states hooked: " + n);
    }
}

// Launcher side: HyperOS-style zoom/fade of the whole home screen window.
class Home {
    static final String ACTION_OUT = "fr.adrien.aodwp.HOME_OUT";
    static final String ACTION_IN = "fr.adrien.aodwp.HOME_IN";
    static java.lang.ref.WeakReference<Activity> ref;
    static boolean hidden;
    static long inAt;

    // Cached (1 s) through Lucent.g: called per scroll frame from the launcher, and from SystemUI hooks
    // (where Home.ref is null: the old direct read always returned the default there, so those keys were dead).
    static int g(String k, int d) { return Lucent.g(k, d); }

    static View root() {
        Activity a = ref == null ? null : ref.get();
        if (a == null) return null;
        try { return a.getWindow().getDecorView(); } catch (Throwable t) { return null; }
    }

    static void out() { out(false); }

    /** force: SystemUI could not run the scene (no keyguard transition) -> the launcher fades itself as in v76. */
    static void out(boolean force) {
        View v = root(); if (v == null || (hidden && !force)) return;
        hidden = true;
        LockFx.force = force;
        try { if (LockFx.out(v)) { Hook.log("home out (lockfx)"); return; } } catch (Throwable t) { Hook.log("lockfx: " + t); }
        try { if (HyperUnlock.on() && HyperUnlock.out(v)) { Hook.log("home out (hyper)"); return; } } catch (Throwable t) { Hook.log("hunlock out: " + t); }
        final float small = g("aodwp_home_scale", 90) / 100f;
        v.animate().cancel();
        v.setPivotX(v.getWidth() / 2f); v.setPivotY(v.getHeight() / 2f);
        v.animate().scaleX(small).scaleY(small).alpha(0f).setStartDelay(0).setDuration(g("aodwp_home_out_ms", 320))
            .setInterpolator(new PathInterpolator(0.4f, 0f, 0.2f, 1f)).start();
        Hook.log("home out");
    }

    static void in() {
        View v = root(); if (v == null) return;
        LockFx.reset();
        try { BigGlass.unlocking(); } catch (Throwable t) { }
        inAt = android.os.SystemClock.uptimeMillis();
        hidden = false;
        try { if (HyperUnlock.on() && HyperUnlock.in(v)) { Hook.log("home in (hyper)"); Lucent.animStart("home in", g("aodwp_lucent_delay", 2600)); return; } } catch (Throwable t) { Hook.log("hunlock in: " + t); }
        final float small = g("aodwp_home_scale", 90) / 100f;
        v.animate().cancel();
        v.setPivotX(v.getWidth() / 2f); v.setPivotY(v.getHeight() / 2f);
        v.setScaleX(small); v.setScaleY(small); v.setAlpha(0f);
        v.animate().scaleX(1f).scaleY(1f).alpha(1f).setStartDelay(g("aodwp_home_in_delay", 180)).setDuration(g("aodwp_home_in_ms", 500))
            .setInterpolator(new PathInterpolator(0.05f, 0.7f, 0.1f, 1f)).start();
        Hook.log("home in");
        Lucent.animStart("home in", g("aodwp_lucent_delay", 2600));
    }

    /** v37: SystemUI's liquid drop is revealing home: show it at rest at once (the drop is the animation). */
    static void dropIn() {
        View v = root(); if (v == null) return;
        LockFx.reset();
        try { BigGlass.unlocking(); } catch (Throwable t) { }
        inAt = android.os.SystemClock.uptimeMillis();
        hidden = false;
        try { HyperUnlock.instant(); } catch (Throwable t) { Hook.log("hunlock instant: " + t); }
        v.animate().cancel();
        v.setScaleX(1f); v.setScaleY(1f); v.setAlpha(1f);
        Hook.log("home in (drop)");
        Lucent.animStart("home in", g("aodwp_lucent_delay", 2600));
    }

    static void restoreIfStuck() {
        View v = root(); if (v == null) return;
        if (hidden) { in(); return; }
        if (LockFx.active) LockFx.reset();
        if (v.getAlpha() >= 1f) return;
        if (android.os.SystemClock.uptimeMillis() - inAt < 1500) return;
        Hook.log("home restore (no unlock signal)");
        hidden = false; v.animate().cancel();
        v.setScaleX(1f); v.setScaleY(1f); v.setAlpha(1f);
    }

    static void install(ClassLoader cl) {
        try { // page scroll -> wallpaper offset (globe rotation); launcher pins it to page 0 otherwise
            Class<?> woi = XposedHelpers.findClass("com.android.launcher3.util.WallpaperOffsetInterpolator", cl);
            XposedBridge.hookAllMethods(woi, "wallpaperOffsetForScroll", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (g("aodwp_pagerot", 1) == 1) XposedHelpers.setBooleanField(p.thisObject, "mLockedToDefaultPage", false);
                }
            });
            Hook.log("page offset hook ok");
        } catch (Throwable t) { Hook.log("page offset: " + t); }
        try {
            XposedHelpers.findAndHookMethod("com.android.launcher3.Launcher", cl, "onCreate",
                "android.os.Bundle", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        final Activity a = (Activity) p.thisObject;
                        ref = new java.lang.ref.WeakReference<>(a);
                        IntentFilter f = new IntentFilter(); f.addAction(ACTION_OUT); f.addAction(ACTION_IN);
                        a.registerReceiver(new BroadcastReceiver() {
                            @Override public void onReceive(Context c, Intent i) {
                                if (ACTION_OUT.equals(i.getAction())) { LockFx.seq = i.getBooleanExtra("seq", false) || i.hasExtra("at"); out(i.getBooleanExtra("force", false)); } else if (i.getBooleanExtra("drop", false)) dropIn(); else in();
                            }
                        }, f, Context.RECEIVER_EXPORTED);
                        Hook.log("launcher receiver ok");
                    }
                });
            XposedHelpers.findAndHookMethod("com.android.launcher3.Launcher", cl, "onResume",
                new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        View v = root(); if (v != null) v.postDelayed(new Runnable() {
                            public void run() { restoreIfStuck(); } }, 250);
                    }
                });
        } catch (Throwable t) { Hook.log("launcher hooks: " + t); }
        Fx.launcher(cl);
    }
}

// Inside the MIUI super wallpaper: lock from home plays desk -> lock (reverse unlock) -> AOD,
// and Unity gets a couple of frames after resuming before an animated event (no time jump).
class Wp {
    static final String SW = "com.miui.miwallpaper.basesuperwallpaper.SuperWallpaper";
    static boolean done, paused, resending;
    static long resumedAt;
    static Runnable pendingAod, deferred;
    static Object engine;
    static long holdUntil, lockAnimUntil, earlyAodUntil, offT;
    static float ema; static android.os.Handler offH; static int sendErr;
    static volatile String pendingRefresh;
    static void flushRefresh(Object w) {
        String r = pendingRefresh; if (r == null) return; pendingRefresh = null;
        resending = true;
        try { call(w, "sendUnityMessage", r); Hook.log("refresh flushed: " + r); } catch (Throwable t) { Hook.log("flush: " + t); }
        resending = false;
    }

    static int revMs() {
        try {
            Context c = (Context) Wp.call(engine == null ? null : XposedHelpers.getObjectField(engine, "this$0"), "getApplicationContext");
            return android.provider.Settings.Global.getInt(c.getContentResolver(), "aodwp_rev_ms", 1150);
        } catch (Throwable t) { return 1150; }
    }

    // Defer an AOD request until the reversed unlock (desk -> lock) has finished.
    static XC_MethodHook holdAod(final String what) {
        return new XC_MethodHook() {
            @Override protected void beforeHookedMethod(final MethodHookParam p) {
                if (resending) return;
                long now = android.os.SystemClock.uptimeMillis();
                if (now < earlyAodUntil) { p.setResult(null); Hook.log("dropped duplicate " + what); return; }
                if (now >= holdUntil) return;
                try {
                    Object w = p.thisObject.getClass().getName().endsWith("Engine") ? XposedHelpers.getObjectField(p.thisObject, "this$0") : p.thisObject;
                    android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(w, "mHandler");
                    if (deferred != null) h.removeCallbacks(deferred);
                    final Object o = p.thisObject; final Object[] a = p.args.clone();
                    deferred = new Runnable() { public void run() {
                        deferred = null; resending = true;
                        try { Wp.call(o, what, a); } catch (Throwable t) { Hook.log("deferred " + what + ": " + t); }
                        resending = false;
                    } };
                    h.postDelayed(deferred, holdUntil - now);
                    p.setResult(null);
                    Hook.log("held " + what + " " + (holdUntil - now) + "ms");
                } catch (Throwable t) { Hook.log("hold: " + t); }
            }
        };
    }

    // Power pressed on the home screen (system_server tells us before showing the keyguard):
    // desk -> lock pose now; the real sleep comes from the lock screen a moment later.
    static void lockFromDesk() {
        try {
            final Object e = engine; if (e == null) return;
            if (!"show_desk".equals(XposedHelpers.getObjectField(e, "mWallpaperState"))) return;
            Object w = XposedHelpers.getObjectField(e, "this$0");
            int mode = wpg(w, "aodwp_wplock", 2);
            if (mode == 2) {
                // Start the AOD animation now, straight from the desk pose (day -> night -> globe, one move).
                android.os.Handler hh = (android.os.Handler) XposedHelpers.getObjectField(w, "mHandler");
                XposedHelpers.setBooleanField(w, "mHadUnLocked", false);
                call(w, "unityResume");
                long since = android.os.SystemClock.uptimeMillis() - resumedAt;
                final Object fe = e;
                hh.postDelayed(new Runnable() { public void run() {
                    resending = true;
                    try { call(fe, "goToAodState", 0); } catch (Throwable t) { Hook.log("early aod: " + t); }
                    resending = false;
                } }, since < 90 ? 90 - since : 0);
                holdUntil = 0;
                earlyAodUntil = android.os.SystemClock.uptimeMillis() + 2500;
                lockAnimUntil = android.os.SystemClock.uptimeMillis() + 2500;
                Hook.log("power on home: early AOD");
                return;
            }
            if (mode != 1) { Hook.log("power on home: Lock pose skipped"); return; }
            android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(w, "mHandler");
            h.removeMessages(1);
            h.sendEmptyMessageDelayed(1, 4000);
            XposedHelpers.setBooleanField(w, "mHadUnLocked", false);
            call(w, "unityResume");
            call(w, "sendUnityMessage", "Lock");
            XposedHelpers.setObjectField(e, "mWallpaperState", "show_lock");
            holdUntil = android.os.SystemClock.uptimeMillis() + revMs();
            lockAnimUntil = android.os.SystemClock.uptimeMillis() + 2500;
            Hook.log("power on home: desk -> Lock (reverse)");
        } catch (Throwable t) { Hook.log("lockFromDesk: " + t); }
    }

    // Reflection cache: class -> name -> methods indexed by arg count (first match up the hierarchy, as before).
    private static final java.util.HashMap<Class<?>, java.util.HashMap<String, java.lang.reflect.Method[]>> MC = new java.util.HashMap<>();
    private static java.lang.reflect.Method findM(Class<?> k0, String name, int n) {
        synchronized (MC) {
            java.util.HashMap<String, java.lang.reflect.Method[]> byName = MC.get(k0);
            if (byName == null) { byName = new java.util.HashMap<>(); MC.put(k0, byName); }
            java.lang.reflect.Method[] arr = byName.get(name);
            if (n < 8 && arr != null && arr[n] != null) return arr[n];
            for (Class<?> c = k0; c != null; c = c.getSuperclass()) {
                for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(name) && m.getParameterTypes().length == n) {
                        try { m.setAccessible(true); } catch (Throwable ignored) {}
                        if (n < 8) { if (arr == null) { arr = new java.lang.reflect.Method[8]; byName.put(name, arr); } arr[n] = m; }
                        return m;
                    }
                }
            }
        }
        return null;
    }

    static Object call(Object o, String name, Object... args) {
        java.lang.reflect.Method m = findM(o.getClass(), name, args.length);
        if (m == null) throw new RuntimeException("no method " + name + " in " + o.getClass());
        try { return m.invoke(o, args); }
        catch (Throwable t) { throw new RuntimeException(name + ": " + t); }
    }

    // Read on every Offset_ message (one per scroll frame): cached 1 s, never a Settings read on the hot path.
    private static final java.util.HashMap<String, long[]> WG = new java.util.HashMap<>();
    static int wpg(Object w, String k, int d) {
        long now = android.os.SystemClock.uptimeMillis();
        synchronized (WG) { long[] e = WG.get(k); if (e != null && e[2] == d && now - e[1] < 1000) return (int) e[0]; }
        int v;
        try { v = android.provider.Settings.Global.getInt(((Context) Wp.call(w, "getApplicationContext")).getContentResolver(), k, d); }
        catch (Throwable t) { return d; }
        synchronized (WG) { long[] e = WG.get(k); if (e == null) WG.put(k, new long[]{v, now, d}); else { e[0] = v; e[1] = now; e[2] = d; } }
        return v;
    }

    static int lockMs(Context c) {
        try { return android.provider.Settings.Global.getInt(c.getContentResolver(), "aodwp_lock_ms", 650); }
        catch (Throwable t) { return 650; }
    }

    static void install(ClassLoader cl) {
        if (done) return;
        final Class<?> sw = XposedHelpers.findClassIfExists(SW, cl);
        if (sw == null) return;
        done = true;
        final Class<?> eng = XposedHelpers.findClassIfExists(SW + "$SuperWallpaperEngine", cl);
        try {
            XposedBridge.hookAllMethods(sw, "unityPause", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) { paused = true; }
            });
            XposedBridge.hookAllMethods(sw, "unityResume", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (paused) { paused = false; resumedAt = android.os.SystemClock.uptimeMillis(); }
                }
            });
            XposedBridge.hookAllMethods(sw, "sendUnityMessage", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(final MethodHookParam p) {
                    try { onSend(p); } catch (Throwable t) { if (sendErr++ < 3) Hook.log("sendUnity hook: " + t); }
                }
                private void onSend(final MethodHookParam p) {
                    if (resending || p.args.length != 1 || !(p.args[0] instanceof String)) return;
                    final String m = (String) p.args[0];
                    if (m.startsWith("Offset_")) {
                        try {
                            final Object w = p.thisObject;
                            int k = wpg(w, "aodwp_pagerot_pct", 100), lead = wpg(w, "aodwp_pagerot_lead", 0);
                            float out = 50f + (Float.parseFloat(m.substring(7)) - 50f) * k / 100f;
                            Fx.base = out;
                            long now = android.os.SystemClock.uptimeMillis();
                            if (lead > 0) {
                                ema = (now - offT > 200) ? out : ema + (out - ema) * 0.35f;
                                final float target = out;
                                out = out + (out - ema) * lead / 100f;
                                if (offH == null) offH = new android.os.Handler(android.os.Looper.getMainLooper());
                                offH.removeCallbacksAndMessages(null);
                                offH.postDelayed(new Runnable() { public void run() { ema = target; resending = true;
                                    try { call(w, "sendUnityMessage", "Offset_" + (Math.round((target + Fx.tilt) * 10f) / 10f)); } catch (Throwable ignored) {}
                                    resending = false; } }, 70);
                            }
                            offT = now;
                            out += Fx.tilt; Fx.lastSent = out;
                            p.args[0] = "Offset_" + (Math.round(out * 10f) / 10f);
                        } catch (Throwable ignored) {}
                        return;
                    }
                    if (m.startsWith("Refresh_")) {
                        long now = android.os.SystemClock.uptimeMillis();
                        if ("Refresh_30".equals(m) || now >= lockAnimUntil) { pendingRefresh = null; Hook.log("unity " + m); return; }
                        // Don't drop it (that left Unity stuck at 30 fps after a quick lock/unlock): defer it.
                        pendingRefresh = m; p.setResult(null);
                        final Object w = p.thisObject;
                        final android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(w, "mHandler");
                        h.postDelayed(new Runnable() { public void run() {
                            long left = lockAnimUntil - android.os.SystemClock.uptimeMillis();
                            if (left > 0) h.postDelayed(this, left + 20); else flushRefresh(w);
                        } }, lockAnimUntil - now + 20);
                        return;
                    }
                    if ("Lock".equals(m) || m.startsWith("AOD") || m.startsWith("ForceAOD") || "ForceLock".equals(m)) Fx.leavingDesk();
                    if ("Desk".equals(m) || m.startsWith("AOD") || m.startsWith("ForceAOD")) Fx.stopTilt();
                    if ("Lock".equals(m) || "ForceLock".equals(m)) {
                        try { ((android.os.Handler) XposedHelpers.getObjectField(p.thisObject, "mHandler")).postDelayed(new Runnable() {
                            public void run() { Fx.startTilt(); } }, 400); } catch (Throwable ignored) {}
                    }
                    if ("Desk".equals(m)) earlyAodUntil = 0;
                    if ("Desk".equals(m) && pendingRefresh != null) { lockAnimUntil = 0; flushRefresh(p.thisObject); }
                    if (!("Lock".equals(m) || "Desk".equals(m))) return;
                    long since = android.os.SystemClock.uptimeMillis() - resumedAt;
                    if (since >= 90) return;
                    p.setResult(null);
                    android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(p.thisObject, "mHandler");
                    h.postDelayed(new Runnable() { public void run() {
                        resending = true;
                        try { Wp.call(p.thisObject, "sendUnityMessage", m); } catch (Throwable t) { Hook.log("resend: " + t); }
                        resending = false;
                    } }, 90 - since);
                    Hook.log("deferred " + m + " by " + (90 - since) + "ms after resume");
                }
            });
            XposedBridge.hookAllMethods(sw, "onCreate", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Context c = (Context) p.thisObject;
                        c.registerReceiver(new BroadcastReceiver() {
                            @Override public void onReceive(Context cc, Intent i) { lockFromDesk(); }
                        }, new IntentFilter(Sys.ACTION_WP_LOCK), Context.RECEIVER_EXPORTED);
                    } catch (Throwable t) { Hook.log("wp receiver: " + t); }
                    Fx.onWpCreate(p.thisObject);
                }
            });
            if (eng != null) {
                XC_MethodHook grab = new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Object w = XposedHelpers.getObjectField(p.thisObject, "this$0");
                            if (!XposedHelpers.getBooleanField(w, "mIsPreview")) engine = p.thisObject;
                        } catch (Throwable ignored) {}
                    }
                };
                XposedBridge.hookAllMethods(eng, "onVisibilityChanged", grab);
                XposedBridge.hookAllMethods(eng, "onVisibilityChanged", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            if (p.thisObject != engine || p.args.length < 1) return;
                            Fx.vis = Boolean.TRUE.equals(p.args[0]);
                            if (Fx.vis) {
                                ((android.os.Handler) XposedHelpers.getObjectField(XposedHelpers.getObjectField(p.thisObject, "this$0"), "mHandler"))
                                    .postDelayed(new Runnable() { public void run() { Fx.startTilt(); } }, 400);
                            } else { Fx.leavingDesk(); Fx.stopTilt(); }
                        } catch (Throwable ignored) {}
                    }
                });
                XposedBridge.hookAllMethods(eng, "onCommand", grab);
                XposedBridge.hookAllMethods(eng, "onCommand", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            Object a = p.args.length > 0 ? p.args[0] : null;
                            if (!(a instanceof String) || !((String) a).startsWith(Fx.CMD + "Zoom")) return;
                            if (p.thisObject == engine) Fx.zoom(((String) a).substring(Fx.CMD.length()));
                            p.setResult(null);
                        } catch (Throwable t) { Hook.log("wp onCommand: " + t); }
                    }
                });
                XposedBridge.hookAllMethods(eng, "onGoingToSleep", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            final Object e = p.thisObject;
                            if (!"show_desk".equals(XposedHelpers.getObjectField(e, "mWallpaperState"))) return;
                            final Object w = XposedHelpers.getObjectField(e, "this$0");
                            if (XposedHelpers.getBooleanField(w, "mIsPreview")) return;
                            if (wpg(w, "aodwp_wplock", 2) == 0 || android.os.SystemClock.uptimeMillis() < earlyAodUntil) { Hook.log("sleep from desk: direct AOD"); return; }
                            final Context ctx = (Context) XposedHelpers.getObjectField(e, "mContext");
                            XposedHelpers.setBooleanField(w, "mHadUnLocked", false);
                            XposedHelpers.setBooleanField(w, "mScreenOn", false);
                            final int ms = revMs();
                            holdUntil = android.os.SystemClock.uptimeMillis() + ms;
                            android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(w, "mHandler");
                            h.removeMessages(1);
                            h.sendEmptyMessageDelayed(1, 2600 + ms);
                            Wp.call(w, "unityResume");
                            Wp.call(w, "sendUnityMessage", "Lock");
                            XposedHelpers.setObjectField(e, "mWallpaperState", "show_lock");
                            if (pendingAod != null) h.removeCallbacks(pendingAod);
                            pendingAod = new Runnable() { public void run() {
                                pendingAod = null; holdUntil = 0;
                                try {
                                    if (XposedHelpers.getBooleanField(w, "mScreenOn")) return;
                                    boolean ev = (Boolean) Wp.call(w, "isSupportEventStartedGoingToSleep", ctx);
                                    int y = ev ? -1 : XposedHelpers.getIntField(w, "mAodYPos");
                                    Wp.call(e, "goToAodState", y);
                                } catch (Throwable t) { Hook.log("aod after lock: " + t); }
                            } };
                            h.postDelayed(pendingAod, ms);
                            p.setResult(null);
                            Hook.log("sleep from desk: Lock, AOD in " + ms + "ms");
                        } catch (Throwable t) { Hook.log("wp sleep: " + t); }
                    }
                });
                XposedBridge.hookAllMethods(eng, "goToAodState", holdAod("goToAodState"));
                XposedBridge.hookAllMethods(sw, "gotoAod", holdAod("gotoAod"));
                XposedBridge.hookAllMethods(eng, "onAmbientModeChanged", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) { try { if (pendingAod != null) p.setResult(null); } catch (Throwable ignored) {} }
                });
                XposedBridge.hookAllMethods(eng, "onWakeUp", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        holdUntil = 0;
                        try {
                            if (deferred != null) {
                                Object w0 = XposedHelpers.getObjectField(p.thisObject, "this$0");
                                ((android.os.Handler) XposedHelpers.getObjectField(w0, "mHandler")).removeCallbacks(deferred);
                                deferred = null;
                            }
                        } catch (Throwable ignored) {}
                        if (pendingAod == null) return;
                        try {
                            Object w = XposedHelpers.getObjectField(p.thisObject, "this$0");
                            ((android.os.Handler) XposedHelpers.getObjectField(w, "mHandler")).removeCallbacks(pendingAod);
                        } catch (Throwable ignored) {}
                        pendingAod = null;
                    }
                });
            }
            Hook.log("wallpaper hooks ok");
        } catch (Throwable t) { Hook.log("wallpaper hooks: " + t); }
    }
}

// system_server: power press on an unlocked screen with AOD on -> zoom the home out, show the
// lock screen while still awake, then sleep from the lock screen (the smooth path).
class Sys {
    static final String ACTION_WP_LOCK = "fr.adrien.aodwp.WP_LOCK";
    static boolean done, bypass, busy;
    static long busyAt;                       // watchdog: a stuck "busy" would swallow every power press
    static volatile long pressAt;             // v77l: last power press handled by our sequence
    static volatile Context pressCtx;
    static final java.util.WeakHashMap<Object, Float> LAST_BRT = new java.util.WeakHashMap<>();
    static volatile long wpKeepUntil;
    static volatile Runnable pendingSleep;
    static boolean doneReg;

    /** v77e: SystemUI tells us when its screen-off scene has ended; the real sleep follows (the timer is only the cap). */
    static void doneReceiver(Context c, final android.os.Handler h) {
        if (doneReg) return; doneReg = true;
        try {
            c.registerReceiver(new android.content.BroadcastReceiver() {
                @Override public void onReceive(Context cc, Intent i) {
                    try {
                        Runnable r = pendingSleep;
                        int w = Math.max(0, Math.min(1500, i.getIntExtra("wait", 30)));
                        Hook.log("SCENE_DONE received, pendingSleep=" + (r != null) + " -> sleep in " + w + " ms (t=" + android.os.SystemClock.uptimeMillis() + ")");
                        if (r == null) return;
                        h.removeCallbacks(r);
                        h.postDelayed(r, w);
                    } catch (Throwable t) { Hook.log("scene done recv: " + t); }
                }
            }, new IntentFilter(Scene.ACTION_DONE), Context.RECEIVER_EXPORTED);
            Hook.log("SCENE_DONE receiver ok");
        } catch (Throwable t) { doneReg = false; Hook.log("scene done reg: " + t); }
    }

    static int g(Context c, String k, int d) {
        try { return android.provider.Settings.Global.getInt(c.getContentResolver(), k, d); } catch (Throwable t) { return d; }
    }

    static void install(ClassLoader cl) {
        if (done) return; done = true;
        // v90: Essential Key -> weather on/off. InputManagerCallback is the one entry every key takes into the policy
        // (whatever subclass Nothing uses for PhoneWindowManager); fall back to PhoneWindowManager itself.
        try {
            Class<?> imc = XposedHelpers.findClassIfExists("com.android.server.wm.InputManagerCallback", cl);
            if (imc == null) imc = XposedHelpers.findClass("com.android.server.policy.PhoneWindowManager", cl);
            int n = XposedBridge.hookAllMethods(imc, "interceptKeyBeforeQueueing", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try { if (EKey.handle(p.thisObject, p.args)) p.setResult(0); } catch (Throwable t) { Hook.log("ekey: " + t); }
                }
            }).size();
            Hook.log("ekey hooks=" + n + " on " + imc.getName());
        } catch (Throwable t) { Hook.log("ekey hook: " + t); }
        try {
            Class<?> pwm = XposedHelpers.findClass("com.android.server.policy.PhoneWindowManager", cl);
            XposedBridge.hookAllMethods(pwm, "sleepDefaultDisplayFromPowerButton", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(final MethodHookParam p) {
                    if (bypass) return;
                    try {
                        final Object o = p.thisObject;
                        if (busy && android.os.SystemClock.uptimeMillis() - busyAt < 3000) { p.setResult(Boolean.TRUE); return; }
                        if ((Boolean) Wp.call(o, "isKeyguardShowing")) return;
                        final Context c = (Context) XposedHelpers.getObjectField(o, "mContext");
                        if (android.provider.Settings.Secure.getInt(c.getContentResolver(), "doze_always_on", 0) != 1) return;
                        if (g(c, "aodwp_power_seq", 1) != 1) return;
                        final boolean own = g(c, "aodwp_lock_owner", 1) == 1;
                        final int kgMs = g(c, "aodwp_kg_ms", own ? 20 : 370), sleepMs = own ? g(c, "aodwp_sleep_cap_ms", 1500) : g(c, "aodwp_sleep_ms", 430);   // owner: SystemUI says when the scene is over (SCENE_DONE); this is the cap
                        wpKeepUntil = g(c, "aodwp_wpkeep", 1) == 1 ? android.os.SystemClock.uptimeMillis() + sleepMs + 700 : 0;
                        final Object[] args = p.args.clone();
                        android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(o, "mHandler");
                        busy = true; busyAt = android.os.SystemClock.uptimeMillis(); pressAt = busyAt; pressCtx = c;
                        if (g(c, "aodwp_shot", 0) == 1) send(c, Shot.ACTION_SEQ, "com.android.systemui");
                        if (own) sendAt(c, Scene.ACTION, "com.android.systemui", android.os.SystemClock.uptimeMillis());
                        sendAt(c, Home.ACTION_OUT, "com.nothing.launcher", android.os.SystemClock.uptimeMillis());
                        Hook.log("power press t=" + android.os.SystemClock.uptimeMillis() + " owner=" + own);
                        for (String pk : new String[]{"com.miui.miwallpaper.earth", "com.miui.miwallpaper.snowmountain", "com.miui.miwallpaper.geometry"})
                            send(c, ACTION_WP_LOCK, pk);
                        h.postDelayed(new Runnable() { public void run() {
                            try { Hook.log("lockNow t=" + android.os.SystemClock.uptimeMillis()); Wp.call(o, "lockNow", (Object) null); } catch (Throwable t) { Hook.log("lockNow: " + t); }
                        } }, kgMs);
                        final android.os.Handler hh = h;
                        pendingSleep = new Runnable() { public void run() {
                            pendingSleep = null;
                            if (wpKeepUntil != 0) wpKeepUntil = android.os.SystemClock.uptimeMillis() + 700;
                            busy = false; bypass = true;
                            try {
                                args[0] = android.os.SystemClock.uptimeMillis();
                                Hook.log("real sleep t=" + args[0]);
                                Wp.call(o, "sleepDefaultDisplayFromPowerButton", args);
                            } catch (Throwable t) { Hook.log("sleep: " + t); }
                            bypass = false;
                        } };
                        h.postDelayed(pendingSleep, sleepMs);
                        if (own) doneReceiver(c, hh);
                        p.setResult(Boolean.TRUE);
                        Hook.log("power seq: kg " + kgMs + "ms, sleep " + sleepMs + "ms");
                    } catch (Throwable t) { busy = false; Hook.log("power hook: " + t); }
                }
            });
            Hook.log("system power hook ok");
            // v77l: the AOD's backlight drop (e.g. 39 -> 5 nits) after our lock scene was instant: on the panel it reads as a
            // black overlay over everything. Shortly after our power sequence, ramp brightness DEcreases slowly instead.
            try {
                Class<?> dpc = XposedHelpers.findClass("com.android.server.display.DisplayPowerController", cl);
                XposedBridge.hookAllMethods(dpc, "animateScreenBrightness", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args.length < 3 || !(p.args[0] instanceof Float) || !(p.args[2] instanceof Float)) return;
                            float tgt = (Float) p.args[0];
                            Float last = LAST_BRT.get(p.thisObject);
                            LAST_BRT.put(p.thisObject, tgt);
                            Context c = pressCtx;
                            long age = android.os.SystemClock.uptimeMillis() - pressAt;
                            if (c == null || pressAt == 0 || age > g(c, "aodwp_doze_ramp_window", 4000)) return;
                            if (last == null || !(tgt < last - 0.001f)) return;          // only decreases
                            float rate = g(c, "aodwp_doze_ramp", 35) / 100f;               // brightness units / s
                            if (rate <= 0f) return;
                            float r0 = (Float) p.args[2];
                            if (r0 == 0f || r0 > rate) {
                                p.args[2] = rate;
                                if (p.args.length > 3 && p.args[3] instanceof Boolean) p.args[3] = Boolean.TRUE;   // ignore animation limits
                                Hook.log("doze ramp: " + last + " -> " + tgt + " at " + rate + "/s (was " + r0 + "), " + age + " ms after press");
                            }
                        } catch (Throwable t) { Hook.log("doze ramp: " + t); }
                    }
                });
                Hook.log("doze ramp hook ok");
            } catch (Throwable t) { Hook.log("doze ramp hook: " + t); }
            // Keyguard appearing while awake: its transition ends before the shade owns the wallpaper,
            // so core hides the wallpaper (TO_BACK) for ~20ms -> black frame. Keep it during our sequence.
            try {
                Class<?> wwt = XposedHelpers.findClass("com.android.server.wm.WallpaperWindowToken", cl);
                XposedBridge.hookAllMethods(wwt, "setVisible", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args.length == 1 && Boolean.FALSE.equals(p.args[0]) && android.os.SystemClock.uptimeMillis() < wpKeepUntil) {
                                p.setResult(null);
                                Hook.log("kept wallpaper client-visible (power seq)");
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                XposedBridge.hookAllMethods(wwt, "commitVisibility", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args.length == 1 && Boolean.FALSE.equals(p.args[0]) && android.os.SystemClock.uptimeMillis() < wpKeepUntil) {
                                p.setResult(null);
                                Hook.log("kept wallpaper visible (power seq)");
                            }
                        } catch (Throwable ignored) {}
                    }
                });
                Hook.log("wallpaper keep hook ok");
            } catch (Throwable t) { Hook.log("wpkeep: " + t); }
        } catch (Throwable t) { Hook.log("system hooks: " + t); }
    }

    static void sendAt(Context c, String action, String pkg, long at) {
        try {
            Intent i = new Intent(action).setPackage(pkg).addFlags(Intent.FLAG_RECEIVER_FOREGROUND).putExtra("at", at);
            Wp.call(c, "sendBroadcastAsUser", i, android.os.Process.myUserHandle());
        } catch (Throwable t) {
            try { c.sendBroadcast(new Intent(action).setPackage(pkg).putExtra("at", at)); } catch (Throwable ignored) {}
        }
    }

    static void send(Context c, String action, String pkg) {
        try {
            Intent i = new Intent(action).setPackage(pkg).addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            Wp.call(c, "sendBroadcastAsUser", i, android.os.Process.myUserHandle());
        } catch (Throwable t) {
            try { c.sendBroadcast(new Intent(action).setPackage(pkg)); } catch (Throwable ignored) {}
        }
    }
}

// SystemUI: instant screenshot of the home screen shown on top, shrinking/fading away while the
// lock screen + Unity globe load behind it (hides the wallpaper's dark desk->lock gap).
class Shot {
    static final String ACTION_SEQ = "fr.adrien.aodwp.LOCK_SEQ";
    static boolean registered;

    static void register(final Application app) {
        if (registered) return; registered = true;
        try {
            app.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) { show(app); }
            }, new IntentFilter(ACTION_SEQ), Context.RECEIVER_EXPORTED);
            Hook.log("shot receiver ok");
        } catch (Throwable t) { Hook.log("shot receiver: " + t); }
    }

    static int g(Context c, String k, int d) { return Sys.g(c, k, d); }

    static android.graphics.Bitmap capture() throws Throwable {
        Class<?> sci = Class.forName("android.window.ScreenCaptureInternal");
        Object b = Class.forName("android.window.ScreenCaptureInternal$CaptureArgs$Builder").getConstructor().newInstance();
        Object args = Wp.call(b, "build");
        Object listener = sci.getMethod("createSyncCaptureListener").invoke(null);
        Object wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
        Wp.call(wm, "captureDisplay", 0, args, listener);
        Object buf = Wp.call(listener, "getBuffer");
        return buf == null ? null : (android.graphics.Bitmap) Wp.call(buf, "asBitmap");
    }

    static void show(final Context c) {
        try {
            long t0 = android.os.SystemClock.uptimeMillis();
            android.graphics.Bitmap bmp = capture();
            if (bmp == null) { Hook.log("shot: no bitmap"); return; }
            final android.view.WindowManager wmgr = c.getSystemService(android.view.WindowManager.class);
            final android.widget.ImageView iv = new android.widget.ImageView(c);
            iv.setImageBitmap(bmp);
            iv.setScaleType(android.widget.ImageView.ScaleType.FIT_XY);
            android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(
                -1, -1, 2036 /* TYPE_SCREENSHOT */,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                    | android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                android.graphics.PixelFormat.TRANSLUCENT);
            lp.layoutInDisplayCutoutMode = 3;
            lp.setFitInsetsTypes(0);
            lp.windowAnimations = 0;
            lp.setTitle("AODWP-shot");
            wmgr.addView(iv, lp);
            final int total = g(c, "aodwp_shot_ms", 750), hold = g(c, "aodwp_shot_hold_ms", 300);
            final float small = g(c, "aodwp_shot_scale", 86) / 100f;
            iv.animate().scaleX(small).scaleY(small).setDuration(total)
                .setInterpolator(new PathInterpolator(0.25f, 0.1f, 0.1f, 1f)).start();
            final android.animation.ValueAnimator a = android.animation.ValueAnimator.ofFloat(1f, 0f);
            a.setStartDelay(hold); a.setDuration(Math.max(100, total - hold));
            a.setInterpolator(new PathInterpolator(0.4f, 0f, 0.6f, 1f));
            a.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
                public void onAnimationUpdate(android.animation.ValueAnimator va) { iv.setAlpha((Float) va.getAnimatedValue()); }
            });
            a.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(android.animation.Animator an) {
                    try { wmgr.removeViewImmediate(iv); } catch (Throwable ignored) {}
                }
            });
            a.start();
            // Safety: never leave the overlay up.
            iv.postDelayed(new Runnable() { public void run() {
                try { if (iv.isAttachedToWindow()) wmgr.removeViewImmediate(iv); } catch (Throwable ignored) {}
            } }, total + 1500);
            Hook.log("shot shown in " + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
        } catch (Throwable t) { Hook.log("shot: " + t); }
    }
}

// Lucent (frosted widgets/folders) with any live wallpaper. Nothing only feeds its frosted
// backdrop for its own Atmosphere wallpaper; for every other live wallpaper the source returns
// null. Wrap the backdrop source: when it returns null, capture the wallpaper layer ourselves
// (same mirror + captureLayers trick Nothing uses for Atmosphere) and hand that back.
class Lucent {
    static final String ATMO = "com.nothing.wallpaper/com.nothing.blurwallpaper.AtmosphereWallpaperService";
    static Class<?> prov, iface;
    static boolean launcher;
    static volatile java.lang.ref.WeakReference<Object> provRef;
    static volatile android.graphics.Bitmap cache;
    static volatile boolean usingSnap;
    // While the wallpaper animates (unlock landing, wake zoom) a snapshot of the end scene looks
    // wrong: show the plain frosted tint instead (what Nothing does for Atmosphere), then
    // capture once the scene has settled.
    static volatile boolean animating;
    static final android.os.Handler H = new android.os.Handler(android.os.Looper.getMainLooper());
    static final Runnable SETTLE = new Runnable() { public void run() { animating = false; refresh("settled"); } };
    static void animStart(String why, int settleMs) {
        if (g("aodwp_lucent", 1) != 1) return;
        H.removeCallbacks(SETTLE);
        if (!animating) { animating = true; refresh(why); }
        H.postDelayed(SETTLE, settleMs);
    }

    static volatile Context cctx;
    static Context ctx() {
        Context c = cctx;
        if (c != null) return c;
        try { c = (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null); }
        catch (Throwable t) { return null; }
        if (c != null) cctx = c;
        return c;
    }
    // Settings are read from hot draw paths: cache each key for 1 s (cheap, and changes still apply within a second).
    static final java.util.HashMap<String, long[]> GC = new java.util.HashMap<>();
    // v88: a ContentObserver drops a key the moment it changes, so a cached value can live 30 s instead of 1 s:
    // draw threads no longer stall on a settings read every second (one of the periodic hitches).
    static volatile boolean watching; static volatile long ttl = 1000;
    static void watch(Context c) {
        if (watching) return;
        watching = true;
        try {
            android.os.HandlerThread ht = new android.os.HandlerThread("aodwp-settings"); ht.start();
            c.getContentResolver().registerContentObserver(Settings.Global.CONTENT_URI, true, new android.database.ContentObserver(new android.os.Handler(ht.getLooper())) {
                @Override public void onChange(boolean self, android.net.Uri u) {
                    String k = u == null ? null : u.getLastPathSegment();
                    synchronized (GC) { if (k == null) GC.clear(); else GC.remove(k); }
                }
            });
            ttl = 30000;
        } catch (Throwable t) { ttl = 1000; }
    }
    static int g(String k, int d) {
        long now = android.os.SystemClock.uptimeMillis();
        synchronized (GC) { long[] e = GC.get(k); if (e != null && e[2] == d && now - e[1] < ttl) return (int) e[0]; }
        Context c = ctx(); if (c == null) return d;
        if (!watching) watch(c);
        int v;
        try { v = Settings.Global.getInt(c.getContentResolver(), k, d); } catch (Throwable t) { return d; }
        synchronized (GC) { long[] e = GC.get(k); if (e == null) GC.put(k, new long[]{v, now, d}); else { e[0] = v; e[1] = now; e[2] = d; } }
        return v;
    }

    static boolean otherLive(Context c) {
        try {
            android.app.WallpaperInfo wi = WallpaperManager.getInstance(c).getWallpaperInfo();
            return wi != null && !ATMO.equals(wi.getComponent().flattenToString());
        } catch (Throwable t) { return false; }
    }

    static boolean locked(Context c) {
        try { return c.getSystemService(android.app.KeyguardManager.class).isKeyguardLocked(); } catch (Throwable t) { return false; }
    }

    static android.graphics.Bitmap capture(int display, android.graphics.Rect r) {
        Object mirror = null; android.view.SurfaceControl root = null;
        try {
            Object wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null);
            mirror = wmg.getClass().getMethod("mirrorWallpaperSurface", int.class).invoke(wmg, display);
            if (mirror == null) { Hook.log("lucent: no mirror"); return null; }
            android.view.SurfaceControl m = (android.view.SurfaceControl) mirror;
            root = new android.view.SurfaceControl.Builder().setName("AODWP-lucent").build();
            android.view.SurfaceControl.Transaction t = new android.view.SurfaceControl.Transaction();
            t.reparent(m, root).setLayer(m, 0);
            android.view.SurfaceControl.Transaction.class.getMethod("apply", boolean.class).invoke(t, true);
            Class<?> sci = Class.forName("android.window.ScreenCaptureInternal");
            Object buf = sci.getMethod("captureLayers", android.view.SurfaceControl.class, android.graphics.Rect.class, float.class)
                .invoke(null, root, r, 1f);
            if (buf == null) { Hook.log("lucent: capture null"); return null; }
            android.graphics.Bitmap hw = (android.graphics.Bitmap) buf.getClass().getMethod("asBitmap").invoke(buf);
            if (hw == null) return null;
            android.graphics.Bitmap b = hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
            hw.recycle();
            // Reject an empty capture (wallpaper hidden): keep the last good one instead.
            int w = b.getWidth(), h = b.getHeight(), seen = 0;
            for (int i = 1; i < 6; i++) for (int j = 1; j < 6; j++) {
                int px = b.getPixel(w * i / 6, h * j / 6);
                if ((px >>> 24) != 0 && (px & 0xffffff) != 0) seen++;
            }
            if (seen < 3) { Hook.log("lucent: empty capture"); b.recycle(); return null; }
            return b;
        } catch (Throwable t) {
            Hook.log("lucent capture: " + t); return null;
        } finally {
            try { if (mirror != null) ((android.view.SurfaceControl) mirror).release(); } catch (Throwable ignored) {}
            try { if (root != null) root.release(); } catch (Throwable ignored) {}
        }
    }

    static Object wrap(final Object orig) {
        if (orig == null || iface == null || java.lang.reflect.Proxy.isProxyClass(orig.getClass())) return orig;
        return java.lang.reflect.Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface},
            new java.lang.reflect.InvocationHandler() {
                public Object invoke(Object self, java.lang.reflect.Method m, Object[] a) throws Throwable {
                    Object r;
                    try { r = m.invoke(orig, a); } catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 1 && pt[0] == android.graphics.Rect.class
                            && android.graphics.drawable.Drawable.class.isAssignableFrom(m.getReturnType())) {
                        usingSnap = false;
                        if (r != null || g("aodwp_lucent", 1) != 1) return r;
                        Context c = ctx();
                        if (c == null || !otherLive(c)) return r;
                        android.graphics.Bitmap b = null;
                        if (!(launcher && locked(c)) || g("aodwp_lucent_force", 0) == 1) {
                            long t0 = SystemClock.uptimeMillis();
                            b = capture(0, (android.graphics.Rect) a[0]);
                            if (b != null) {
                                cache = b;
                                Hook.log("lucent snap " + b.getWidth() + "x" + b.getHeight() + " in " + (SystemClock.uptimeMillis() - t0) + "ms");
                            }
                        }
                        if (b == null) b = cache;
                        if (b == null) return null;
                        usingSnap = true;
                        // The provider recycles what it is given: always hand over a copy.
                        android.graphics.Bitmap copy = b.copy(android.graphics.Bitmap.Config.ARGB_8888, true);
                        copy.setDensity(android.graphics.Bitmap.DENSITY_NONE);
                        return new android.graphics.drawable.BitmapDrawable(c.getResources(), copy);
                    }
                    if (pt.length == 0 && m.getReturnType() == boolean.class && m.getName().contains("TintOnly")
                            && animating && g("aodwp_lucent", 1) == 1 && !live()) {
                        Context c = ctx();
                        if (c != null && otherLive(c)) return true;
                    }
                    // Wallpaper scale: the capture is already what is on screen (no zoom applied).
                    if (pt.length == 0 && m.getReturnType() == float.class && usingSnap)
                        return g("aodwp_lucent_scale", 100) / 100f;
                    return r;
                }
            });
    }

    static void install(ClassLoader cl, boolean isLauncher) {
        launcher = isLauncher;
        try {
            prov = XposedHelpers.findClassIfExists("com.nothing.cardhost.frosted.FrostedBackdropProvider", cl);
            if (prov == null) { Hook.log("lucent: no provider class"); return; }
            java.lang.reflect.Field srcField = null;
            for (java.lang.reflect.Field f : prov.getDeclaredFields()) {
                Class<?> t = f.getType();
                if (!t.isInterface()) continue;
                for (java.lang.reflect.Method m : t.getDeclaredMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 1 && pt[0] == android.graphics.Rect.class
                            && android.graphics.drawable.Drawable.class.isAssignableFrom(m.getReturnType())) { srcField = f; break; }
                }
                if (srcField != null) break;
            }
            if (srcField == null) { Hook.log("lucent: no source field"); return; }
            iface = srcField.getType();
            final java.lang.reflect.Field sf = srcField; sf.setAccessible(true);
            int n = 0;
            java.util.List<java.lang.reflect.Method> ms = new java.util.ArrayList<>(java.util.Arrays.asList(prov.getDeclaredMethods()));
            for (Class<?> in : prov.getDeclaredClasses()) ms.addAll(java.util.Arrays.asList(in.getDeclaredMethods()));
            for (java.lang.reflect.Method m : ms) {
                final Class<?>[] pt = m.getParameterTypes();
                int idx = -1;
                for (int i = 0; i < pt.length; i++) if (pt[i] == iface) idx = i;
                if (idx < 0) continue;
                final int k = idx;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) { p.args[k] = wrap(p.args[k]); }
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (p.getResult() != null && prov.isInstance(p.getResult()))
                            provRef = new java.lang.ref.WeakReference<>(p.getResult());
                    }
                });
                n++;
            }
            XposedBridge.hookAllConstructors(prov, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    provRef = new java.lang.ref.WeakReference<>(p.thisObject);
                    try { sf.set(p.thisObject, wrap(sf.get(p.thisObject))); } catch (Throwable ignored) {}
                    registerReceiver();
                }
            });
            StringBuilder sb = new StringBuilder();
            for (java.lang.reflect.Method m : prov.getDeclaredMethods())
                if (m.getParameterTypes().length == 0 && m.getReturnType() == void.class) sb.append(m.getName()).append(' ');
            Hook.log("lucent void(): " + sb);
            Hook.log("lucent hooks ok (" + n + " entry points, src=" + sf.getName() + ")");
            hookDraw(cl);
        } catch (Throwable t) { Hook.log("lucent install: " + t); }
    }

    // Wallpaper & style: keep the Lucent tab (and the choice) with third-party live wallpapers.
    static void picker(ClassLoader cl) {
        try {
            Class<?> vm = XposedHelpers.findClassIfExists("com.nothing.wallpaper.picker.themestyle.ui.h", cl);
            if (vm == null) { Hook.log("lucent picker: no view model"); return; }
            int n = 0;
            for (java.lang.reflect.Method m : vm.getDeclaredMethods()) {
                if (!"i".equals(m.getName()) || m.getParameterTypes().length != 0 || m.getReturnType() != boolean.class) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (g("aodwp_lucent", 1) == 1) p.setResult(true);
                    }
                });
                n++;
            }
            Hook.log("lucent picker hooks: " + n);
        } catch (Throwable t) { Hook.log("lucent picker: " + t); }
    }


    // ---- Live blur (v19): SurfaceFlinger blurs whatever is behind the window, every frame. ----
    static Boolean blurOk;
    static boolean live() {
        if (g("aodwp_lucent_live", 1) != 1) return false;
        if (blurOk == null || !blurOk) {
            try {
                Context c = ctx();
                android.view.WindowManager wm = c.getSystemService(android.view.WindowManager.class);
                blurOk = (Boolean) android.view.WindowManager.class.getMethod("isCrossWindowBlurEnabled").invoke(wm);
            } catch (Throwable t) { blurOk = false; }
        }
        return blurOk;
    }
    static final java.util.WeakHashMap<Object, android.graphics.drawable.Drawable> BLUR = new java.util.WeakHashMap<>();
    static java.lang.reflect.Field fRadius, fTint, fPaint;
    static java.lang.reflect.Method mRadius, mCorner, mColor;
    static boolean loggedLive;

    static java.lang.reflect.Field fld(Class<?> c, String name) {
        try { java.lang.reflect.Field f = c.getDeclaredField(name); f.setAccessible(true); return f; } catch (Throwable t) { return null; }
    }

    static void hookDraw(ClassLoader cl) {
        try {
            Class<?> d = XposedHelpers.findClassIfExists("com.nothing.commBase.frosted.stdview.FrostedBackdropDrawable", cl);
            if (d == null) { Hook.log("live: no drawable class"); return; }
            fRadius = fld(d, "clipRadius"); fTint = fld(d, "tintPaint"); fPaint = fld(d, "paint");
            XposedBridge.hookMethod(d.getDeclaredMethod("draw", android.graphics.Canvas.class), new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        try { if (HyperGlass.on()) return; } catch (Throwable ignored) {}
                        if (!usingSnap || !live()) return;
                        android.graphics.Canvas cv = (android.graphics.Canvas) p.args[0];
                        if (!cv.isHardwareAccelerated()) return;
                        android.graphics.drawable.Drawable self = (android.graphics.drawable.Drawable) p.thisObject;
                        android.graphics.drawable.Drawable b = blurFor(self);
                        if (b == null) return;
                        b.setBounds(self.getBounds());
                        float r = fRadius == null ? 0f : fRadius.getFloat(self);
                        mCorner.invoke(b, r);
                        mRadius.invoke(b, g("aodwp_lucent_live_radius", 90));
                        int tint = 0;
                        if (fTint != null) tint = ((android.graphics.Paint) fTint.get(self)).getColor();
                        int ov = g("aodwp_lucent_live_tint", -1);
                        if (ov != -1) tint = ov;
                        mColor.invoke(b, tint);
                        int a = fPaint == null ? 255 : ((android.graphics.Paint) fPaint.get(self)).getAlpha();
                        b.setAlpha(a);
                        b.draw(cv);
                        p.setResult(null);
                        if (!loggedLive) { loggedLive = true; Hook.log("live blur drawing r=" + r + " tint=" + Integer.toHexString(tint)); }
                    } catch (Throwable t) { Hook.log("live draw: " + t); }
                }
            });
            Hook.log("live draw hook ok");
        } catch (Throwable t) { Hook.log("live hook: " + t); }
    }

    static android.graphics.drawable.Drawable blurFor(android.graphics.drawable.Drawable self) throws Throwable {
        android.graphics.drawable.Drawable b = BLUR.get(self);
        if (b != null) return b;
        Object cb = self.getCallback();
        while (cb instanceof android.graphics.drawable.Drawable) cb = ((android.graphics.drawable.Drawable) cb).getCallback();
        if (!(cb instanceof android.view.View)) return null;
        Object vri = android.view.View.class.getMethod("getViewRootImpl").invoke(cb);
        if (vri == null) return null;
        b = (android.graphics.drawable.Drawable) vri.getClass().getMethod("createBackgroundBlurDrawable").invoke(vri);
        if (mRadius == null) {
            Class<?> bc = b.getClass();
            mRadius = bc.getMethod("setBlurRadius", int.class);
            mCorner = bc.getMethod("setCornerRadius", float.class);
            mColor = bc.getMethod("setColor", int.class);
        }
        BLUR.put(self, b);
        return b;
    }

    static boolean recv;
    static void registerReceiver() {
        if (recv) return;
        final Context c = ctx(); if (c == null) return;
        recv = true;
        try {
            IntentFilter f = new IntentFilter("fr.adrien.aodwp.LUCENT_REFRESH");
            f.addAction(launcher ? Intent.ACTION_USER_PRESENT : Intent.ACTION_SCREEN_ON);
            final android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            c.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context x, final Intent i) {
                    if ("fr.adrien.aodwp.LUCENT_REFRESH".equals(i.getAction())) { animating = false; refresh("manual"); return; }
                    animStart(i.getAction(), launcher ? g("aodwp_lucent_delay", 2600) : g("aodwp_lucent_wake_delay", 1500));
                }
            }, f, Context.RECEIVER_EXPORTED);
            Hook.log("lucent receiver ok");
        } catch (Throwable t) { Hook.log("lucent receiver: " + t); }
    }

    // Re-capture now (e.g. once the wallpaper has settled on the home screen after unlocking).
    static void refresh(String why) {
        final Object p = provRef == null ? null : provRef.get();
        if (p == null || g("aodwp_lucent", 1) != 1) return;
        Context c = ctx(); if (c == null || !otherLive(c)) return;
        try {
            if (Settings.Secure.getInt(c.getContentResolver(), "nt_theme_style", 0) != 2) return;
        } catch (Throwable t) { return; }
        // The provider's "rebuild if Lucent is on" entry: void, no args, calls w(). In the
        // launcher build it is G(); look for it by name first, then fall back to w().
        for (String name : new String[]{"G", "notifyBackdropSourceChanged", "w", "buildBlurredBitmap"}) {
            try {
                java.lang.reflect.Method m = prov.getDeclaredMethod(name);
                if (m.getReturnType() != void.class) continue;
                m.setAccessible(true); m.invoke(p);
                Hook.log("lucent refresh (" + why + ") via " + name);
                return;
            } catch (Throwable ignored) {}
        }
        Hook.log("lucent refresh: no entry");
    }
}

// HyperOS "oversize B" lock-screen clock (Humane Regular Mono digit outlines from HyperOS 3.1), drawn in place of
// the selected Nothing clock face. Hours white, minutes tinted; planet depth mask from a live wallpaper capture;
// morphs into a small centered clock on the AOD.
class Clock {
    static final String[] GLYPH = {
        "M20.87,10.42V89.24C20.87,95.69 18.03,98.78 12.87,98.78C7.84,98.78 5,95.69 5,89.24V10.42C5,4.1 8.1,1 12.87,1C17.77,1 20.87,4.1 20.87,10.42ZM14.29,90.14V9.51C14.29,8.1 14.03,7.06 12.87,7.06C11.84,7.06 11.58,8.1 11.58,9.51V90.14C11.58,91.82 11.97,92.72 13,92.72C14.03,92.72 14.29,91.82 14.29,90.14Z",
        "M11.03,2H16.32V91.91H20.19V98.11H6V91.91H9.87V14.38H6V9.22C10.13,9.22 11.03,8.06 11.03,2Z",
        "M5,98.01V89.24C5,71.69 14.68,56.34 14.68,34.8V9.51C14.68,7.71 14.16,7.06 13.26,7.06C12.22,7.06 11.84,7.71 11.84,9.51V32.99H5.26V10.68C5.26,3.97 8.1,1 13.26,1C18.55,1 21.13,3.97 21.13,10.68V32.35C21.13,54.92 11.71,73.37 11.71,89.36V91.94H21.13V98.01H5Z",
        "M11.58,9.64V32.99H5V10.55C5,4.35 7.84,1 13.13,1C18.29,1 21,4.35 21,10.55V41.89C21,46.41 20.09,48.08 16.87,49.63V49.89C20.09,51.44 21,53.12 21,57.63V89.36C21,95.56 18.29,98.78 13,98.78C7.71,98.78 5,95.56 5,89.36V66.92H11.58V90.27C11.58,91.94 11.84,92.72 13,92.72C14.03,92.72 14.42,91.94 14.42,90.27V57.63C14.42,54.66 13.64,53.37 11.45,53.37H8.74V46.15H11.45C13.39,46.15 14.42,44.86 14.42,41.89V9.64C14.42,7.97 14.03,7.06 13,7.06C11.84,7.06 11.58,7.97 11.58,9.64Z",
        "M14.71,46.64H21.16V98.12H14.71V82.9H4V79.28L8.26,2H14.58L10.71,76.45H14.71V46.64Z",
        "M11.58,45.6V47.41H5V2H20.22V8.19H11.58L11.45,39.28H11.71C12.74,37.22 14.16,36.31 16.22,36.31C19.19,36.31 21,38.89 21,44.96L20.74,89.07C20.74,95.27 18.29,98.88 12.74,98.88C6.81,98.88 5,95.27 5,89.07V67.02H11.58V90.24C11.58,91.53 11.58,92.82 12.87,92.82C14.16,92.82 14.16,91.53 14.16,90.24V45.6C14.16,43.92 13.9,43.02 12.87,43.02C11.71,43.02 11.58,43.92 11.58,45.6Z",
        "M11.58,9.64V43.18H11.84C13,41.38 14.42,40.47 16.35,40.47C19.58,40.47 21,43.44 21,49.5V88.85C21,95.04 18.67,98.78 13,98.78C7.06,98.78 5,95.04 5,88.85V10.93C5,4.61 7.32,1 13,1C18.67,1 21,4.61 21,10.93V32.99H14.42V9.64C14.42,8.1 14.16,7.06 13,7.06C11.84,7.06 11.58,8.1 11.58,9.64ZM11.58,49.63V90.14C11.58,91.94 11.84,92.72 13,92.72C14.03,92.72 14.42,91.94 14.42,90.14V49.63C14.42,47.83 14.16,46.92 13,46.92C11.84,46.92 11.58,47.83 11.58,49.63Z",
        "M21.9,2V8.19L14.55,98.11H7.97L15.32,8.45L15.06,8.19H5V2H21.9Z",
        "M13,1C18.03,1 20.87,4.22 20.87,10.42V39.7C20.87,43.96 20.09,45.12 17.9,46.54V46.79C20.09,48.21 20.87,49.38 20.87,53.63V89.49C20.87,95.94 18.03,98.78 13,98.78C7.71,98.78 5,95.94 5,89.49V53.63C5,49.38 6.03,48.21 8.23,46.79V46.54C6.03,45.12 5,43.96 5,39.7V10.42C5,4.22 7.71,1 13,1ZM11.58,9.64V40.86C11.58,42.41 11.84,43.31 13,43.31C14.16,43.31 14.29,42.41 14.29,40.86V9.64C14.29,8.1 14.16,7.06 13,7.06C11.84,7.06 11.58,8.1 11.58,9.64ZM13,92.72C14.03,92.72 14.29,91.82 14.29,90.27V52.21C14.29,50.92 14.16,49.76 13,49.76C11.71,49.76 11.58,50.92 11.58,52.21V90.27C11.58,91.82 11.84,92.72 13,92.72Z",
        "M14.42,90.14V55.31H14.16C13,57.12 11.58,58.02 9.64,58.02C6.42,58.02 5,55.05 5,48.99V10.93C5,4.74 7.32,1 13,1C18.93,1 21,4.74 21,10.93V88.85C21,95.17 18.67,98.78 13,98.78C7.32,98.78 5,95.17 5,88.85V69.76H11.58V90.14C11.58,91.69 11.84,92.72 13,92.72C14.16,92.72 14.42,91.69 14.42,90.14ZM14.42,48.86V9.64C14.42,7.84 14.16,7.06 13,7.06C11.97,7.06 11.58,7.84 11.58,9.64V48.86C11.58,50.67 11.84,51.57 13,51.57C14.16,51.57 14.42,50.67 14.42,48.86Z"
    };
    static final android.graphics.Path[] PATHS = new android.graphics.Path[10];
    static final java.util.WeakHashMap<android.view.View, Float> DOZE = new java.util.WeakHashMap<>();
    static final java.util.HashSet<java.lang.reflect.Member> HOOKED = new java.util.HashSet<>();
    static Class<?> base;
    static final android.graphics.Paint P = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    static final android.graphics.Paint MP = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);
    static final android.graphics.Matrix M = new android.graphics.Matrix();
    static final android.graphics.Path TMP = new android.graphics.Path();
    static volatile android.graphics.Bitmap mask;
    static volatile long maskAt;
    static volatile boolean capturing;
    static android.os.Handler bg;
    static final java.lang.ref.WeakReference<?>[] lastView = new java.lang.ref.WeakReference<?>[1];
    static boolean logged;
    static volatile float[] circle;
    static boolean loggedC;

    static double[] fit(java.util.List<float[]> p) {
        if (p.size() < 6) return null;
        double sxx=0,sxy=0,syy=0,sx=0,sy=0,sxz=0,syz=0,sz=0; int n=p.size();
        for (float[] q : p) { double x=q[0], y=q[1], z=x*x+y*y;
            sxx+=x*x; sxy+=x*y; syy+=y*y; sx+=x; sy+=y; sxz+=x*z; syz+=y*z; sz+=z; }
        // Solve [2sxx 2sxy sx; 2sxy 2syy sy; 2sx 2sy n] [a b c] = [sxz syz sz]
        double[][] A = {{2*sxx,2*sxy,sx,sxz},{2*sxy,2*syy,sy,syz},{2*sx,2*sy,n,sz}};
        for (int i=0;i<3;i++){ int mx=i; for(int r=i+1;r<3;r++) if(Math.abs(A[r][i])>Math.abs(A[mx][i])) mx=r;
            double[] t=A[i]; A[i]=A[mx]; A[mx]=t; if (Math.abs(A[i][i])<1e-9) return null;
            for(int r=0;r<3;r++) if(r!=i){ double f=A[r][i]/A[i][i]; for(int k=i;k<4;k++) A[r][k]-=f*A[i][k]; } }
        double a=A[0][3]/A[0][0], b=A[1][3]/A[1][1], cc=A[2][3]/A[2][2];
        double r2 = cc + a*a + b*b; if (r2 <= 0) return null;
        return new double[]{a, b, Math.sqrt(r2)};
    }

    static int g(String k, int d) { return Lucent.g(k, d); }
    static boolean on() { return g("aodwp_clock", 1) == 1; }
    static float lerp(float a, float b, float t) { return a + (b - a) * t; }

    // Minimal SVG path parser (absolute M L H V C Z only - all the glyphs use).
    static android.graphics.Path parse(String d) {
        android.graphics.Path p = new android.graphics.Path();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[MLHVCZmlhvcz]|-?\\d*\\.?\\d+(?:e-?\\d+)?").matcher(d);
        java.util.ArrayList<String> t = new java.util.ArrayList<>();
        while (m.find()) t.add(m.group());
        char cmd = 'M'; float x = 0, y = 0; int i = 0;
        while (i < t.size()) {
            String s = t.get(i);
            if (Character.isLetter(s.charAt(0))) { cmd = s.charAt(0); i++; if (cmd == 'Z' || cmd == 'z') { p.close(); } continue; }
            switch (cmd) {
                case 'M': x = f(t, i); y = f(t, i + 1); p.moveTo(x, y); i += 2; cmd = 'L'; break;
                case 'L': x = f(t, i); y = f(t, i + 1); p.lineTo(x, y); i += 2; break;
                case 'H': x = f(t, i); p.lineTo(x, y); i += 1; break;
                case 'V': y = f(t, i); p.lineTo(x, y); i += 1; break;
                case 'C': p.cubicTo(f(t, i), f(t, i + 1), f(t, i + 2), f(t, i + 3), f(t, i + 4), f(t, i + 5));
                          x = f(t, i + 4); y = f(t, i + 5); i += 6; break;
                default: i++;
            }
        }
        return p;
    }
    static float f(java.util.ArrayList<String> t, int i) { return Float.parseFloat(t.get(i)); }
    static android.graphics.Path glyph(int n) {
        if (PATHS[n] == null) PATHS[n] = parse(GLYPH[n]);
        return PATHS[n];
    }

    static void install(ClassLoader cl) {
        try {
            base = XposedHelpers.findClassIfExists("com.nothing.systemui.shared.clocks.view.NTClockView", cl);
            if (base == null) { Hook.log("clock: no NTClockView"); return; }
            XposedBridge.hookAllConstructors(base, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) { hookClass(p.thisObject.getClass()); }
            });
            android.os.HandlerThread ht = new android.os.HandlerThread("aodwp-depth"); ht.start();
            bg = new android.os.Handler(ht.getLooper());
            Hook.log("clock hooks ok (oversize B)");
        } catch (Throwable t) { Hook.log("clock install: " + t); }
    }

    static java.lang.reflect.Method find(Class<?> c, String n, Class<?>... pt) {
        for (Class<?> k = c; k != null; k = k.getSuperclass())
            try { java.lang.reflect.Method m = k.getDeclaredMethod(n, pt); m.setAccessible(true); return m; } catch (NoSuchMethodException ignored) {}
        return null;
    }
    static Object fv(Object o, String n) {
        try { java.lang.reflect.Field f = base.getDeclaredField(n); f.setAccessible(true); return f.get(o); } catch (Throwable t) { return null; }
    }
    static synchronized void hook(java.lang.reflect.Method m, XC_MethodHook h) {
        if (m == null || HOOKED.contains(m)) return;
        HOOKED.add(m); XposedBridge.hookMethod(m, h);
    }

    static void hookClass(Class<?> c) {
        hook(find(c, "onDraw", android.graphics.Canvas.class), new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (!on()) return;
                try { draw((android.view.View) p.thisObject, (android.graphics.Canvas) p.args[0]); p.setResult(null); }
                catch (Throwable t) { Hook.log("clock draw: " + t); }
            }
        });
        hook(find(c, "getClockHeight"), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (!on()) return;
                try {
                    android.view.View v = (android.view.View) p.thisObject;
                    float d = doze(v);
                    if (CosClock.lockOn()) {
                        try { p.setResult(CosClock.lockHeight(v, digits(v.getContext()), d)); return; }
                        catch (Throwable t) { Hook.log("cos clock height: " + t); }
                    }
                    p.setResult(Math.round(lerp(geom(v, 0f)[4], geom(v, 1f)[4], d)));
                } catch (Throwable t) { Hook.log("clock height: " + t); }
            }
        });
        hook(find(c, "onDozeAmountChanged", float.class, float.class), new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                android.view.View v = (android.view.View) p.thisObject;
                Float old = DOZE.put(v, (Float) p.args[1]);
                if (!on() || (old != null && old.floatValue() == (Float) p.args[1])) return;
                if ((Float) p.args[1] < 0.999f && g("aodwp_clock_mask", 0) == 1) { requestMask(v); }
                v.requestLayout(); v.invalidate();
            }
        });
    }

    static float doze(android.view.View v) {
        Float f = DOZE.get(v);
        if (f != null) return Math.max(0f, Math.min(1f, f));
        return Boolean.TRUE.equals(fv(v, "isDoze")) ? 1f : 0f;
    }

    static int[] digits(android.content.Context c) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        int h = cal.get(java.util.Calendar.HOUR_OF_DAY);
        if (!android.text.format.DateFormat.is24HourFormat(c)) { h = h % 12; if (h == 0) h = 12; }
        int m = cal.get(java.util.Calendar.MINUTE);
        return new int[]{h / 10, h % 10, m / 10, m % 10};
    }

    // {x0, top, advance, cellW(=glyph scale x), totalHeight, cellH}
    static float[] geom(android.view.View v, float d) {
        float dp = v.getResources().getDisplayMetrics().density;
        int W = v.getWidth() > 0 ? v.getWidth() : v.getResources().getDisplayMetrics().widthPixels;
        boolean normal = !Boolean.FALSE.equals(fv(v, "normalSize"));
        // HyperOS: digit cell 130x498dp, 40dp overlap -> advance 90dp; we fit the four cells to the view width.
        float fit = g("aodwp_clock_w", 100) / 100f;
        float advLock = W * fit / (3f + 130f / 90f);
        if (!normal) advLock *= 150f / 643f * 1.6f;         // notifications: HyperOS notify size
        float advAod = advLock * (normal ? 225f / 643f : 1f) * g("aodwp_clock_aod_scale", 100) / 100f;
        float adv = lerp(advLock, advAod, d);
        float cellW = adv * 130f / 90f, cellH = cellW * 100f / 26f;
        float total = 3 * adv + cellW;
        float xLock = normal ? (W - 3 * advLock - advLock * 130f / 90f) / 2f : 0f;
        float xAod = (W - total) / 2f;
        float x0 = normal ? lerp(xLock, xAod, d) : (W - total) / 2f * d;
        float top = lerp(g("aodwp_clock_top", 40) * dp * (normal ? 1f : 0.3f), 20 * dp, d);
        float h = top + cellH + g("aodwp_clock_bottom", 12) * dp;
        return new float[]{x0, top, adv, cellW, h, cellH};
    }

    static void draw(android.view.View v, android.graphics.Canvas cv) {
        float d = doze(v);
        boolean cos = CosClock.lockOn();          // ColorOS 17 big clock (aodwp_cos_clock, default on)
        float[] gm = cos ? null : geom(v, d);
        int[] dg = digits(v.getContext());
        int hourCol = g("aodwp_clock_color", 0xFFFFFFFF);
        int minCol = g("aodwp_clock_minute_color", 0xFFA9B4C8);
        float alpha = lerp(g("aodwp_clock_alpha", 255) / 255f, 0.85f, d);
        boolean awake = interactive(v);
        boolean useMask = g("aodwp_clock_mask", 0) == 1 && (awake || d < 0.999f);
        if (useMask && awake && cLast == null) {
            requestMask(v);
            if (SystemClock.uptimeMillis() - loopStart < 250) { v.postInvalidateOnAnimation(); return; }
        }
        int layer = -1;
        if (useMask) layer = cv.saveLayer(0, 0, v.getWidth(), v.getHeight(), null);
        boolean drawn = false;
        if (cos) {
            try { CosClock.drawLock(v, cv, dg, d); drawn = true; }
            catch (Throwable t) { if (!loggedCos) { loggedCos = true; Hook.log("cos clock draw: " + t); } }
            try { Weather.lock(v); } catch (Throwable t) { }
            try { LockWidgets.tick(v, d, awake); } catch (Throwable t) { }   // v139: ColorOS lock widgets
            if (!drawn) gm = geom(v, d);
        }
        if (!drawn) for (int i = 0; i < 4; i++) {
            M.setScale(gm[3] / 26f, gm[5] / 100f);
            M.postTranslate(gm[0] + i * gm[2], gm[1]);
            TMP.set(glyph(dg[i])); TMP.transform(M);
            P.setColor(i < 2 ? hourCol : minCol);
            P.setAlpha(Math.round(255 * alpha));
            cv.drawPath(TMP, P);
        }
        if (useMask) {
            double[] c = circleNow();
            if (c != null) {
                int[] loc = new int[2]; v.getLocationOnScreen(loc);
                float cx = (float) c[0] - loc[0], cy = (float) c[1] - loc[1], r = (float) c[2];
                float fe = g("aodwp_clock_mask_feather_px", 28);
                float outer = Math.max(1f, r + fe), inner = Math.max(0f, Math.min(outer, r - fe));
                int a0 = awake ? 255 : Math.round(255 * (1f - d));
                MP.setShader(new android.graphics.RadialGradient(cx, cy, outer,
                    new int[]{a0 << 24, a0 << 24, 0}, new float[]{0f, inner / outer, 1f}, android.graphics.Shader.TileMode.CLAMP));
                MP.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT));
                cv.drawRect(0, 0, v.getWidth(), v.getHeight(), MP);
                MP.setShader(null);
            }
            cv.restoreToCount(layer);
            requestMask(v);
            if (moving) v.postInvalidateOnAnimation();
        }
        if (!logged) { logged = true; Hook.log("clock B drawing w=" + v.getWidth() + " doze=" + d + (gm != null ? " cellH=" + gm[5] : " (cos)")); }
    }
    static boolean loggedCos;

    // Live depth mask: capture the wallpaper at low resolution, find the planet's edge (sub-pixel), fit a circle,
    // and draw that circle as a vector mask. Captures run every frame while the planet moves, with the motion
    // extrapolated to the draw time; when still, the fit is low-pass filtered so the edge does not shimmer.
    static java.lang.ref.WeakReference<android.view.View> maskView;
    static volatile boolean loop, moving;
    static volatile double[] cPrev, cLast, cSmooth; static volatile long tPrev, tLast;
    static int stillCount;

    static void requestMask(final android.view.View v) {
        if (!v.isShown() || DepthClock.on()) return;   // v52: the NN depth mode owns the wallpaper capture
        maskView = new java.lang.ref.WeakReference<>(v);
        if (loop || bg == null) return;
        loop = true; loopStart = SystemClock.uptimeMillis();
        bg.post(TICK);
    }

    static double[] circleNow() {
        double[] l = cLast, p = cPrev;
        if (l == null) return null;
        if (!moving || p == null || tLast <= tPrev) return cSmooth != null ? cSmooth : l;
        double dt = Math.min((System.nanoTime() - tLast) / 1e9 + g("aodwp_clock_mask_lead", 16) / 1000.0, 0.06);
        double span = (tLast - tPrev) / 1e9, k = dt / span;
        double sp = (Math.abs(l[0] - p[0]) + Math.abs(l[1] - p[1]) + Math.abs(l[2] - p[2])) / span;   // px/s
        double pad = Math.min(sp * g("aodwp_clock_mask_pad_ms", 30) / 1000.0, 120);
        return new double[]{l[0] + (l[0] - p[0]) * k, l[1] + (l[1] - p[1]) * k, l[2] + (l[2] - p[2]) * k + pad};
    }

    static final Runnable TICK = new Runnable() { public void run() {
        android.view.View v = maskView == null ? null : maskView.get();
        if (dbg < 0 && v != null) { dbg++; Hook.log("tick " + SystemClock.uptimeMillis() % 100000 + " d=" + doze(v) + " shown=" + v.isShown() + " c=" + (cLast == null ? "-" : (int) cLast[0] + "," + (int) cLast[1] + "," + (int) cLast[2])); }
        if (v == null || !v.isShown() || !interactive(v) || !on() || g("aodwp_clock_mask", 0) != 1) {
            loop = false; moving = false; cLast = cPrev = cSmooth = null; return; }
        long t = System.nanoTime();
        try {
            android.util.DisplayMetrics dm = v.getResources().getDisplayMetrics();
            float s = g("aodwp_clock_mask_scale", 6);
            android.graphics.Bitmap b = captureScaled(new android.graphics.Rect(0, 0, dm.widthPixels, dm.heightPixels), 1f / s);
            double[] c = null;
            if (b != null) { c = estimate(b); b.recycle(); }
            if (c != null) {
                fails = 0; capN++; capMs += (System.nanoTime() - t) / 1e6;
                if (capN == 60) { Hook.log("depth capture avg " + (int) (capMs / capN) + "ms"); }
                c[0] *= s; c[1] *= s; c[2] *= s;
                double[] l = cLast;
                double dist = l == null ? 1e9 : Math.abs(c[0] - l[0]) + Math.abs(c[1] - l[1]) + Math.abs(c[2] - l[2]);
                if (dist > g("aodwp_clock_mask_move_px", 6)) { stillCount = 0; moving = true; }
                else if (++stillCount > 3) moving = false;
                cPrev = l; tPrev = tLast; cLast = c; tLast = t;
                double[] sm = cSmooth;
                if (moving || sm == null) cSmooth = c;
                else { double a = 0.25; cSmooth = new double[]{sm[0] + (c[0] - sm[0]) * a, sm[1] + (c[1] - sm[1]) * a, sm[2] + (c[2] - sm[2]) * a}; }
                if (!logged2) { logged2 = true; Hook.log("depth circle " + (int) c[0] + "," + (int) c[1] + " r=" + (int) c[2] + " capture " + (System.nanoTime() - t) / 1000000 + "ms"); }
                v.postInvalidateOnAnimation();
            } else { cLast = cPrev = cSmooth = null; moving = false; v.postInvalidate(); if (++fails > 5) { releaseMirror(); fails = 0; } }
        } catch (Throwable e) { Hook.log("mask: " + e); }
        bg.postDelayed(this, moving ? 8 : g("aodwp_clock_mask_ms", 500));
    }};
    static int dbg; static volatile long loopStart;
    static android.os.PowerManager pm;
    static boolean interactive(android.view.View v) {
        try { if (pm == null) pm = v.getContext().getSystemService(android.os.PowerManager.class); return pm.isInteractive(); }
        catch (Throwable t) { return true; }
    }
    static boolean logged2; static int fails, capN; static double capMs;

    static android.view.SurfaceControl mMirror, mRoot; static long mirrorAt;
    static void releaseMirror() {
        try { if (mMirror != null) mMirror.release(); } catch (Throwable ignored) {}
        try { if (mRoot != null) mRoot.release(); } catch (Throwable ignored) {}
        mMirror = mRoot = null;
    }
    static synchronized android.graphics.Bitmap captureScaled(android.graphics.Rect r, float scale) {
        try {
            if (mRoot == null) {
                releaseMirror();
                Object wmg = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null);
                mMirror = (android.view.SurfaceControl) wmg.getClass().getMethod("mirrorWallpaperSurface", int.class).invoke(wmg, 0);
                if (mMirror == null) return null;
                mRoot = new android.view.SurfaceControl.Builder().setName("AODWP-depth").build();
                android.view.SurfaceControl.Transaction t = new android.view.SurfaceControl.Transaction();
                t.reparent(mMirror, mRoot).setLayer(mMirror, 0);
                android.view.SurfaceControl.Transaction.class.getMethod("apply", boolean.class).invoke(t, true);
                mirrorAt = SystemClock.uptimeMillis();
            }
            Class<?> sci = Class.forName("android.window.ScreenCaptureInternal");
            Object buf = sci.getMethod("captureLayers", android.view.SurfaceControl.class, android.graphics.Rect.class, float.class).invoke(null, mRoot, r, scale);
            if (buf == null) { releaseMirror(); return null; }
            android.graphics.Bitmap hw = (android.graphics.Bitmap) buf.getClass().getMethod("asBitmap").invoke(buf);
            if (hw == null) return null;
            android.graphics.Bitmap bm = hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
            hw.recycle();
            return bm;
        } catch (Throwable t) { Hook.log("depth capture: " + t); releaseMirror(); return null; }
    }

    static double[] estimate(android.graphics.Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int[] px = new int[w * h]; b.getPixels(px, 0, w, 0, 0, w, h);
        float[] lum = new float[w * h];
        for (int i = 0; i < px.length; i++) { int c = px[i]; lum[i] = 0.3f * ((c >> 16) & 255) + 0.59f * ((c >> 8) & 255) + 0.11f * (c & 255); }
        float[] tmp = new float[w * h], bl = new float[w * h]; int R = 1;
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { float s = 0; int n = 0;
            for (int k = -R; k <= R; k++) { int xx = x + k; if (xx >= 0 && xx < w) { s += lum[y * w + xx]; n++; } } tmp[y * w + x] = s / n; }
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) { float s = 0; int n = 0;
            for (int k = -R; k <= R; k++) { int yy = y + k; if (yy >= 0 && yy < h) { s += tmp[yy * w + x]; n++; } } bl[y * w + x] = s / n; }
        float lo = g("aodwp_clock_mask_lo", 10), hi = g("aodwp_clock_mask_hi", 26), mid = (lo + hi) / 2f;
        java.util.ArrayList<float[]> pts = new java.util.ArrayList<>();
        for (int x = 1; x < w - 1; x++) for (int y = 1; y < h - 10; y++) {      // top limb, scanning down
            if (bl[y * w + x] < hi) continue;
            boolean ok = true; for (int k = 1; k <= 10; k++) if (bl[(y + k) * w + x] < lo) { ok = false; break; }
            if (ok) { int yy = y; while (yy > 0 && bl[(yy - 1) * w + x] >= mid) yy--;
                float a0 = bl[(yy - 1 < 0 ? 0 : yy - 1) * w + x], a1 = bl[yy * w + x];
                float fy = yy - (a1 - mid) / Math.max(1e-3f, a1 - a0);
                pts.add(new float[]{x + 0.5f, fy}); }
            break;
        }
        for (int y = 1; y < h - 1; y++) for (int x = w - 2; x > 10; x--) {      // right limb, scanning left
            if (bl[y * w + x] < hi) continue;
            boolean ok = true; for (int k = 1; k <= 10; k++) if (bl[y * w + x - k] < lo) { ok = false; break; }
            if (ok && x < w - 3) { int xx = x; while (xx < w - 1 && bl[y * w + xx + 1] >= mid) xx++;
                float a0 = bl[y * w + Math.min(w - 1, xx + 1)], a1 = bl[y * w + xx];
                float fx = xx + (a1 - mid) / Math.max(1e-3f, a1 - a0);
                pts.add(new float[]{fx + 0.5f, y + 0.5f}); }
            break;
        }
        double[] c = fit(pts);
        for (int it = 0; it < 2 && c != null; it++) {
            final double[] cc = c;
            java.util.Collections.sort(pts, new java.util.Comparator<float[]>() { public int compare(float[] a, float[] q) {
                return Double.compare(Math.abs(Math.hypot(a[0] - cc[0], a[1] - cc[1]) - cc[2]), Math.abs(Math.hypot(q[0] - cc[0], q[1] - cc[1]) - cc[2])); } });
            pts = new java.util.ArrayList<>(pts.subList(0, Math.max(6, pts.size() * 7 / 10)));
            c = fit(pts);
        }
        if (c == null || c[2] < 8 || pts.size() < 10) return null;
        c[2] += g("aodwp_clock_mask_grow", 0) / 10.0;
        return c;
    }
}

// OxygenOS 16 "LY" fingerprint effect: press animation in its own pass-through window around the sensor
// (with a clear hole over the sensor so the illumination is never dimmed) + the LY resting icon.
class Fp {
    static final String MOD = "com.adrien.aodwallpaper2";
    static final java.util.Set<Object> ICONS = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<Object, Boolean>());
    static android.graphics.Bitmap icon;
    static android.content.res.AssetManager assets;
    static android.view.WindowManager wm;
    static AnimView view;
    static android.view.WindowManager.LayoutParams lp;
    static volatile android.graphics.drawable.Drawable next;
    static android.os.Handler bg;
    static final android.graphics.Paint IP = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);

    /**
     * v91: colour of the fingerprint symbol (aodwp_fp_color, -1 = its own colours; aodwp_fp_color_wp = 1 matches the
     * wallpaper). A colour matrix that keeps each pixel's brightness and alpha and gives it the chosen hue: glows, shading
     * and materials keep their depth, only the colour changes. Same filter on the icon, the character and the animations.
     */
    static android.graphics.ColorFilter colorCf; static int colorKey = Integer.MIN_VALUE; static long colorAt;
    static android.graphics.ColorFilter colorFilter() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - colorAt < 500 && colorKey != Integer.MIN_VALUE) return colorCf;
        colorAt = now;
        int c = Lucent.g("aodwp_fp_color", -1);
        if (Lucent.g("aodwp_fp_color_wp", 0) == 1) {
            try {
                float[] h = Tone.wall(null, true);
                if (h != null) c = android.graphics.Color.HSVToColor(new float[]{h[0], Math.max(0.25f, Math.min(0.6f, h[1] * 1.1f)), 1f});
            } catch (Throwable ignored) {}
        }
        if (c == colorKey) return colorCf;
        colorKey = c;
        colorCf = c == -1 ? null : new android.graphics.ColorMatrixColorFilter(tintMatrix(c));
        return colorCf;
    }
    /** out = luminance(in) x colour (scaled so white maps to the colour at full brightness), alpha kept. */
    static float[] tintMatrix(int c) {
        float r = ((c >> 16) & 255) / 255f, g = ((c >> 8) & 255) / 255f, b = (c & 255) / 255f;
        float m = Math.max(r, Math.max(g, b));
        if (m < 0.05f) { r = g = b = 0.05f; m = 0.05f; }
        float k = 1f / m;                      // keep the brightest part bright: the colour's own value is a hue choice here
        r *= k; g *= k; b *= k;
        float lr = 0.2126f, lg = 0.7152f, lb = 0.0722f;
        float v = Math.max(0.35f, m);          // darker picks still dim the symbol a little
        return new float[]{
            r * lr * v, r * lg * v, r * lb * v, 0, 0,
            g * lr * v, g * lg * v, g * lb * v, 0, 0,
            b * lr * v, b * lg * v, b * lb * v, 0, 0,
            0, 0, 0, 1, 0};
    }

    static boolean on() { return Lucent.g("aodwp_fp", 1) == 1; }
    /** v40: aodwp_fp_style = index into STYLES (0 LY, 1 Halo default, ...), set by the module app's picker. */
    static final String[] STYLES = {"ly", "halo", "fy", "hy", "jd", "melodicstream", "qy", "sw", "xw", "zf"};
    static String style() { int i = Lucent.g("aodwp_fp_style", 1); return STYLES[i < 0 || i >= STYLES.length ? 1 : i]; }
    static volatile String iconStyle, nextStyle;

    static android.content.res.AssetManager assets(android.content.Context c) {
        if (assets == null) try { assets = c.createPackageContext(MOD, 0).getAssets(); } catch (Throwable t) { Hook.log("fp assets: " + t); }
        return assets;
    }

    static void install(ClassLoader cl) {
        try {
            Class<?> uv = XposedHelpers.findClassIfExists("com.nothing.systemui.biometrics.NTUdfpsView", cl);
            if (uv != null) {
                XposedHelpers.findAndHookMethod(uv, "startScanningAnimation", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) { if (on()) p.setResult(null); }
                });
                XposedHelpers.findAndHookMethod(uv, "onFingerDown", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        if (!on()) return;
                        try { if (!XposedHelpers.getBooleanField(p.thisObject, "isFingerDown")) play((android.view.View) p.thisObject); }
                        catch (Throwable t) { Hook.log("fp play: " + t); }
                    }
                });
                XposedHelpers.findAndHookMethod(uv, "onAttachedToWindow", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) { prepare(((android.view.View) p.thisObject).getContext()); }
                });
            }
            Class<?> dv = XposedHelpers.findClassIfExists("com.android.systemui.keyguard.ui.view.DeviceEntryIconView", cl);
            Class<?> ld = XposedHelpers.findClassIfExists("com.airbnb.lottie.LottieDrawable", cl);
            if (dv != null && ld != null) {
                XposedBridge.hookAllConstructors(dv, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try { ICONS.add(XposedHelpers.getObjectField(p.thisObject, "ntFpDrawable")); } catch (Throwable t) { Hook.log("fp icon field: " + t); }
                        HOSTS.put(p.thisObject, Boolean.TRUE);
                    }
                });
                XposedHelpers.findAndHookMethod(ld, "draw", android.graphics.Canvas.class, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        if (!on() || Lucent.g("aodwp_fp_icon", 1) != 1 || !ICONS.contains(p.thisObject)) return;
                        android.graphics.drawable.Drawable d = (android.graphics.drawable.Drawable) p.thisObject;
                        android.graphics.Bitmap b = icon;
                        if (b == null) { loadIcon(); return; }
                        if (!iconKey().equals(iconStyle)) loadIcon();   // keeps drawing the old one until the new one is ready
                        android.graphics.Rect r = d.getBounds();
                        float sc = Lucent.g("aodwp_fp_icon_scale", 100) / 100f;
                        if (sc > 1f) {                           // v82: a bigger icon draws past its view: don't cut its glow square
                            unclip(d.getCallback());
                            synchronized (HOSTS) { for (Object h : HOSTS.keySet()) unclip(h); }
                        }
                        float half = Math.min(r.width(), r.height()) * sc / 2f;
                        android.graphics.RectF dst = new android.graphics.RectF(r.exactCenterX() - half, r.exactCenterY() - half, r.exactCenterX() + half, r.exactCenterY() + half);
                        IP.setAlpha(d.getAlpha());
                        IP.setColorFilter(colorFilter());                // v91: the symbol's colour
                        ((android.graphics.Canvas) p.args[0]).drawBitmap(b, null, dst, IP);
                        p.setResult(null);
                    }
                });
            }
            android.os.HandlerThread ht = new android.os.HandlerThread("aodwp-fp"); ht.start(); bg = new android.os.Handler(ht.getLooper());
            Hook.log("fp hooks ok (udfps=" + (uv != null) + " icon=" + (dv != null && ld != null) + ")");
        } catch (Throwable t) { Hook.log("fp install: " + t); }
    }

    static final java.util.WeakHashMap<Object, Boolean> UNCLIPPED = new java.util.WeakHashMap<>();
    /** Lets the lock-screen fingerprint icon draw outside its view (and the few containers around it). Once per view. */
    static final java.util.WeakHashMap<Object, Boolean> HOSTS = new java.util.WeakHashMap<>();
    static void unclip(Object host) {
        if (!(host instanceof android.view.View) || UNCLIPPED.containsKey(host)) return;
        if (!((android.view.View) host).isAttachedToWindow()) return;
        UNCLIPPED.put(host, Boolean.TRUE);
        try {
            android.view.View x = (android.view.View) host;
            StringBuilder sb = new StringBuilder();
            if (x instanceof android.view.ViewGroup) {           // its own children (the icon image) too
                android.view.ViewGroup hg = (android.view.ViewGroup) x;
                hg.setClipChildren(false); hg.setClipToPadding(false);
                for (int i = 0; i < hg.getChildCount(); i++) {
                    android.view.View ch = hg.getChildAt(i);
                    ch.setClipToOutline(false); ch.setClipBounds(null);
                    if (ch instanceof android.view.ViewGroup) { ((android.view.ViewGroup) ch).setClipChildren(false); ((android.view.ViewGroup) ch).setClipToPadding(false); }
                    sb.append(" [").append(ch.getClass().getSimpleName()).append(' ').append(ch.getWidth()).append('x').append(ch.getHeight()).append(']');
                }
            }
            sb.append(" <- ").append(x.getClass().getSimpleName()).append(' ').append(x.getWidth()).append('x').append(x.getHeight());
            x.setClipToOutline(false);
            x.setClipBounds(null);
            if (x instanceof android.widget.ImageView) ((android.widget.ImageView) x).setCropToPadding(false);
            for (int i = 0; i < 5; i++) {
                Object p = x.getParent();
                if (!(p instanceof android.view.ViewGroup)) break;
                android.view.ViewGroup g = (android.view.ViewGroup) p;
                g.setClipChildren(false); g.setClipToPadding(false); g.setClipToOutline(false);
                sb.append(" <- ").append(g.getClass().getSimpleName()).append(' ').append(g.getWidth()).append('x').append(g.getHeight());
                x = g;
            }
            Hook.log("fp icon: unclipped" + sb);
        } catch (Throwable t) { Hook.log("fp unclip: " + t); }
    }

    /** v39: the unlock went through: fade the press animation out instead of letting it linger over home. */
    static void unlocked() {
        final AnimView v = view;
        if (v == null || v.d == null) return;
        v.post(new Runnable() { public void run() {
            if (v.d == null) return;
            v.animate().cancel();
            v.animate().alpha(0f).setStartDelay(Lucent.g("aodwp_fp_fade_delay", 120)).setDuration(Lucent.g("aodwp_fp_fade", 200))
                .withEndAction(new Runnable() { public void run() { v.stop(); v.setAlpha(1f); } }).start();
        }});
    }

    /** v41: aodwp_fp_char = a character drawn instead of the fingerprint icon (default 桜, "none" = style icon). */
    static String chr = "\u685c"; static long chrAt;
    static String chr() {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - chrAt > 1000) {
            chrAt = now;
            try {
                android.content.Context c = Lucent.ctx();
                String v = c == null ? null : android.provider.Settings.Global.getString(c.getContentResolver(), "aodwp_fp_char");
                chr = v == null ? "\u685c" : ("none".equals(v.trim()) ? "" : v.trim());
            } catch (Throwable ignored) {}
        }
        return chr;
    }
    static String iconKey() { String t = chr(); return t.isEmpty() ? style() : "txt:" + t + "|" + Mat.id(Mat.FP) + ":" + Math.round(Mat.amt(Mat.FP) * 100); }

    static android.graphics.Bitmap textIcon(String t) {
        int n = 256;
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas cv = new android.graphics.Canvas(b);
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFFFFFFFF);
        p.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, 700, false));
        p.setTextAlign(android.graphics.Paint.Align.CENTER);
        p.setShadowLayer(7f, 0f, 2f, 0x55000000);
        float size = 190f;
        p.setTextSize(size);
        float w = p.measureText(t);
        if (w > n * 0.86f) { size *= n * 0.86f / w; p.setTextSize(size); }
        android.graphics.Rect r = new android.graphics.Rect();
        p.getTextBounds(t, 0, t.length(), r);
        int mat = 0;
        try { mat = Mat.id(Mat.FP); } catch (Throwable ignored) {}
        if (mat != 0) {                     // v89: the character as a bevelled object made of the material, with its own contact shadow
            try {
                p.clearShadowLayer();
                b.eraseColor(0);
                cv.drawText(t, n / 2f, n / 2f - r.exactCenterY(), p);
                int[] m = new int[n * n];
                b.getPixels(m, 0, n, 0, 0, n, n);
                int[] o = MatGen.object(m, n, mat, MatGen.TONES[mat][0], 11, Mat.amt(Mat.FP));
                return android.graphics.Bitmap.createBitmap(o, n, n, android.graphics.Bitmap.Config.ARGB_8888);
            } catch (Throwable e) { Hook.log("fp mat: " + e); b.eraseColor(0); p.setShadowLayer(7f, 0f, 2f, 0x55000000); }
        }
        cv.drawText(t, n / 2f, n / 2f - r.exactCenterY(), p);
        return b;
    }

    static void loadIcon() {
        if (bg == null) return;
        bg.post(new Runnable() { public void run() {
            try {
                android.content.Context c = Lucent.ctx();
                String t = chr(), key = iconKey();
                if (!t.isEmpty()) icon = textIcon(t);
                else {
                    java.io.InputStream in = assets(c).open(style() + "_icon.webp");
                    icon = android.graphics.BitmapFactory.decodeStream(in); in.close();
                }
                iconStyle = key;
            } catch (Throwable t) { Hook.log("fp icon: " + t); }
        }});
    }

    // Decode the next animation off the main thread so a press never waits on it.
    static void prepare(final android.content.Context c) {
        if (icon == null || !iconKey().equals(iconStyle)) loadIcon();
        if (next != null && !style().equals(nextStyle)) next = null;
        if (next != null || bg == null) return;
        bg.post(new Runnable() { public void run() {
            try {
                String st = style();
                android.graphics.ImageDecoder.Source src = android.graphics.ImageDecoder.createSource(assets(c), st + "_press.webp");
                next = android.graphics.ImageDecoder.decodeDrawable(src);
                nextStyle = st;
            } catch (Throwable t) { Hook.log("fp decode: " + t); }
        }});
    }

    static void play(android.view.View udfps) {
        android.content.Context c = udfps.getContext();
        if (next != null && !style().equals(nextStyle)) next = null;
        android.graphics.drawable.Drawable d = next; next = null;
        if (d == null) {   // style just changed (or first press): decode now, it only parses the header
            try { d = android.graphics.ImageDecoder.decodeDrawable(android.graphics.ImageDecoder.createSource(assets(c), style() + "_press.webp")); }
            catch (Throwable t) { Hook.log("fp decode now: " + t); prepare(c); return; }
        }
        int[] loc = new int[2]; udfps.getLocationOnScreen(loc);
        int cx = loc[0] + udfps.getWidth() / 2, cy = loc[1] + udfps.getHeight() / 2;
        float hole = 0;
        try {
            android.graphics.Rect sb = (android.graphics.Rect) XposedHelpers.callMethod(XposedHelpers.callMethod(udfps, "getOverlayParams"), "getSensorBounds");
            hole = sb.width() / 2f;
        } catch (Throwable ignored) {}
        if (hole <= 0) hole = 70;
        int size = Math.round(Lucent.g("aodwp_fp_size", 700) * c.getResources().getDisplayMetrics().widthPixels / 1260f);
        if (wm == null) {
            wm = c.getSystemService(android.view.WindowManager.class);
            view = new AnimView(c);
            lp = new android.view.WindowManager.LayoutParams(size, size, 2024 /* NAVIGATION_BAR_PANEL */,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | android.view.WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, android.graphics.PixelFormat.TRANSLUCENT);
            lp.gravity = android.view.Gravity.TOP | android.view.Gravity.LEFT;
            lp.layoutInDisplayCutoutMode = 3;
            lp.setTitle("AODWP-FP");
            lp.x = cx - size / 2; lp.y = cy - size / 2;
            wm.addView(view, lp);
        } else if (lp.x != cx - size / 2 || lp.y != cy - size / 2 || lp.width != size) {
            lp.width = lp.height = size; lp.x = cx - size / 2; lp.y = cy - size / 2;
            wm.updateViewLayout(view, lp);
        }
        // LY covers the sensor, so it needs a clear hole; Halo's centre is a soft glow (cutting it leaves a black disc).
        String st = style();
        boolean ring = "halo".equals(st) || "hy".equals(st);   // thin rings with a soft centre: no hole
        view.start(d, hole * Lucent.g("aodwp_fp_hole_" + st, ring ? 0 : Lucent.g("aodwp_fp_hole", 115)) / 100f);
        prepare(c);
    }

    static class AnimView extends android.view.View {
        android.graphics.drawable.Drawable d; float hole; android.graphics.ColorFilter appliedCf;
        final android.graphics.Paint hp = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        AnimView(android.content.Context c) { super(c); }
        void start(android.graphics.drawable.Drawable dr, float h) {
            if (d instanceof android.graphics.drawable.AnimatedImageDrawable) ((android.graphics.drawable.AnimatedImageDrawable) d).stop();
            d = dr; hole = h; appliedCf = null;
            animate().cancel(); setAlpha(1f);
            d.setCallback(this);
            if (d instanceof android.graphics.drawable.AnimatedImageDrawable) {
                android.graphics.drawable.AnimatedImageDrawable a = (android.graphics.drawable.AnimatedImageDrawable) d;
                a.setRepeatCount(0);
                a.registerAnimationCallback(new android.graphics.drawable.Animatable2.AnimationCallback() {
                    @Override public void onAnimationEnd(android.graphics.drawable.Drawable x) { if (x == d) { d = null; setVisibility(GONE); } }
                });
                a.start();
            }
            setVisibility(VISIBLE);
            invalidate();
        }
        void stop() {
            if (d instanceof android.graphics.drawable.AnimatedImageDrawable) ((android.graphics.drawable.AnimatedImageDrawable) d).stop();
            d = null; setVisibility(GONE);
        }
        @Override protected boolean verifyDrawable(android.graphics.drawable.Drawable who) { return who == d || super.verifyDrawable(who); }
        @Override protected void onDraw(android.graphics.Canvas c) {
            if (d == null) return;
            int w = getWidth(), h = getHeight();
            int layer = c.saveLayer(0, 0, w, h, null);
            d.setBounds(0, 0, w, h);
            android.graphics.ColorFilter cf = Fp.colorFilter();   // v91: the press animation takes the symbol's colour
            if (cf != appliedCf) { d.setColorFilter(cf); appliedCf = cf; }
            d.draw(c);
            if (hole <= 0.5f) { c.restoreToCount(layer); return; }
            float fe = Math.max(8f, hole * 0.25f);
            hp.setShader(new android.graphics.RadialGradient(w / 2f, h / 2f, hole + fe, new int[]{0xFF000000, 0xFF000000, 0},
                new float[]{0f, hole / (hole + fe), 1f}, android.graphics.Shader.TileMode.CLAMP));
            hp.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT));
            c.drawCircle(w / 2f, h / 2f, hole + fe, hp);
            c.restoreToCount(layer);
        }
    }
}

// v33: (1) folders / app drawer -> globe ZoomIn/ZoomOut (Earth's built-in folder zoom, never sent by Nothing's launcher)
//      (2) gyro tilt parallax -> extra Offset_ on top of the page offset, home screen only.
class Fx {
    static final String ACTION = "fr.adrien.aodwp.WP_FX";
    static final String CMD = "fr.adrien.aodwp.";
    static final String[] WPS = {"com.miui.miwallpaper.earth", "com.miui.miwallpaper.snowmountain", "com.miui.miwallpaper.geometry"};

    // ---------- launcher side ----------
    static boolean folderOpen, drawerOpen, sentIn;

    static void push(Context c) {
        boolean want = (folderOpen && Home.g("aodwp_fx_folder", 1) == 1) || (drawerOpen && Home.g("aodwp_fx_drawer", 1) == 1);
        if (want == sentIn) return;
        sentIn = want;
        String m = want ? "ZoomIn" : "ZoomOut";
        boolean ok = false;
        try { // straight to the wallpaper engine (oneway binder), no broadcast queue
            IBinder tok = ((Activity) c).getWindow().getDecorView().getWindowToken();
            if (tok != null) { WallpaperManager.getInstance(c).sendWallpaperCommand(tok, CMD + m, 0, 0, 0, null); ok = true; }
        } catch (Throwable t) { Hook.log("fx cmd: " + t); }
        if (!ok) for (String pk : WPS) {
            try { c.sendBroadcast(new Intent(ACTION).setPackage(pk).putExtra("m", m).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)); } catch (Throwable ignored) {}
        }
        Hook.log("fx " + (want ? "ZoomIn" : "ZoomOut") + " folder=" + folderOpen + " drawer=" + drawerOpen);
    }

    static Object allAppsV;
    static Object allApps(Class<?> ls) throws Exception {
        if (allAppsV == null) { java.lang.reflect.Field f = ls.getDeclaredField("ALL_APPS"); f.setAccessible(true); allAppsV = f.get(null); }
        return allAppsV;
    }
    static Context ctx() { Activity a = Home.ref == null ? null : Home.ref.get(); return a; }

    static int hookNames(Class<?> c, XC_MethodHook h, String... names) {
        int n = 0;
        for (String s : names) { try { n += XposedBridge.hookAllMethods(c, s, h).size(); } catch (Throwable ignored) {} }
        return n;
    }

    static void launcher(ClassLoader cl) {
        try {
            Class<?> folder = XposedHelpers.findClass("com.android.launcher3.folder.Folder", cl);
            int a = hookNames(folder, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    folderOpen = true; Context c = ctx(); if (c != null) push(c);
                }
            }, "animateOpen");
            int b = hookNames(folder, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (!folderOpen) return;
                    folderOpen = false; Context c = ctx(); if (c != null) push(c);
                }
            }, "handleClose", "closeComplete");
            Hook.log("fx folder hooks open=" + a + " close=" + b);
        } catch (Throwable t) { Hook.log("fx folder: " + t); }
        try {
            final Class<?> ls = XposedHelpers.findClass("com.android.launcher3.LauncherState", cl);
            Class<?> la = XposedHelpers.findClass("com.android.launcher3.Launcher", cl);
            int n = hookNames(la, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object st = p.args.length > 0 ? p.args[0] : null; if (st == null) return;
                        boolean all = st == allApps(ls);
                        if (all == drawerOpen) return;
                        drawerOpen = all; push((Context) p.thisObject);
                    } catch (Throwable ignored) {}
                }
            }, "onStateSetStart");
            hookNames(la, new XC_MethodHook() { // leaving the launcher (app opened): release the zoom
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    folderOpen = false; drawerOpen = false; push((Context) p.thisObject);
                }
            }, "onPause");
            Hook.log("fx drawer hooks=" + n);
        } catch (Throwable t) { Hook.log("fx drawer: " + t); }
        pinHook();
    }

    // ---------- pinned widgets (launcher side) ----------
    static boolean pinReset = true; static long prefT; static int pinOn = 1, pinR = 150, pinD = 20, pinS = 5;
    static final java.util.HashMap<Class<?>, Boolean> wsCls = new java.util.HashMap<>();

    static boolean isWorkspace(Object o) {
        Class<?> c = o.getClass(); Boolean b = wsCls.get(c);
        if (b == null) {
            boolean r = false;
            for (Class<?> k = c; k != null; k = k.getSuperclass()) if ("Workspace".equals(k.getSimpleName())) { r = true; break; }
            b = r; wsCls.put(c, b);
        }
        return b;
    }

    static void pinHook() {
        try {
            XposedBridge.hookAllMethods(View.class, "onScrollChanged", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try { if (isWorkspace(p.thisObject)) pin((android.view.ViewGroup) p.thisObject); } catch (Throwable t) { Hook.log("pin: " + t); }
                }
            });
            Hook.log("pin hook ok");
        } catch (Throwable t) { Hook.log("pin hook: " + t); }
    }

    static void pin(android.view.ViewGroup ws) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - prefT > 400) {
            prefT = now;
            pinOn = Home.g("aodwp_pin", 1); pinR = Home.g("aodwp_pin_ratio", 150);
            pinD = Home.g("aodwp_pin_depth", 20); pinS = Home.g("aodwp_pin_scale", 5);
        }
        boolean ident = pinOn != 1 || Math.abs(ws.getScaleX() - 1f) > 0.01f || ws.getWidth() == 0;
        if (ident && pinReset) return;
        pinReset = ident;
        float W = ws.getWidth(), H = Math.max(1, ws.getHeight()), cx = ws.getScrollX() + W / 2f;
        float r = (pinR - 100) / 100f, d = pinD / 100f, s = pinS / 100f;
        ws.setClipChildren(false);
        for (int i = 0; i < ws.getChildCount(); i++) {
            View pg = ws.getChildAt(i);
            if (!(pg instanceof android.view.ViewGroup)) continue;
            android.view.ViewGroup pv = (android.view.ViewGroup) pg; pv.setClipChildren(false);
            float off = W == 0 ? 0 : ((pg.getLeft() + pg.getWidth() / 2f) - cx) / W;
            float sc = ident ? 1f : 1f - s * Math.min(1f, Math.abs(off));
            pg.setScaleX(sc); pg.setScaleY(sc);
            View c0 = pv.getChildCount() > 0 ? pv.getChildAt(0) : null;
            if (!(c0 instanceof android.view.ViewGroup)) continue;
            android.view.ViewGroup box = (android.view.ViewGroup) c0; box.setClipChildren(false);
            for (int j = 0; j < box.getChildCount(); j++) {
                View c = box.getChildAt(j);
                if (ident) { c.setTranslationX(0f); continue; }
                float cy = (c.getTop() + c.getHeight() / 2f) / H;
                c.setTranslationX((r + d * (0.5f - cy)) * off * W);
            }
        }
    }

    // ---------- wallpaper side ----------
    static Object w; static boolean zoomed;
    static float base = 50f, tilt, lastSent = -999f; static long lastT, lastSendT, lastChk;
    static volatile boolean vis = true;     // wallpaper engine visible (false = screen off / covered: no sensor)
    static android.hardware.SensorManager sm; static android.hardware.SensorEventListener lis;
    static java.lang.reflect.Method sendM;

    static boolean desk() {
        try { return Wp.engine != null && "show_desk".equals(XposedHelpers.getObjectField(Wp.engine, "mWallpaperState")); } catch (Throwable t) { return false; }
    }

    static boolean lockScr() {
        try { return Wp.engine != null && "show_lock".equals(XposedHelpers.getObjectField(Wp.engine, "mWallpaperState")); } catch (Throwable t) { return false; }
    }

    static void send(String m) {
        if (w == null) return;
        Wp.resending = true;
        try {
            if (sendM == null) {
                for (Class<?> c = w.getClass(); c != null && sendM == null; c = c.getSuperclass())
                    for (java.lang.reflect.Method mm : c.getDeclaredMethods())
                        if (mm.getName().equals("sendUnityMessage") && mm.getParameterTypes().length == 1) { mm.setAccessible(true); sendM = mm; break; }
            }
            sendM.invoke(w, m);
        } catch (Throwable t) { Hook.log("fx send: " + t); }
        Wp.resending = false;
    }

    static void zoom(String m) {
        boolean in = "ZoomIn".equals(m);
        if (in && !desk()) return;
        if (in == zoomed) return;
        zoomed = in; send(m);
    }

    static void onWpCreate(final Object wp) {
        w = wp;
        try {
            ((Context) wp).registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    String m = i.getStringExtra("m"); if (m == null) return;
                    zoom(m); Hook.log("fx wp bc " + m);
                }
            }, new IntentFilter(ACTION), Context.RECEIVER_EXPORTED);
        } catch (Throwable t) { Hook.log("fx wp receiver: " + t); }
    }

    // Called from the sendUnityMessage hook for messages that leave the home screen.
    static void leavingDesk() {
        if (zoomed) { zoomed = false; send("ZoomOut"); }
    }

    static int gi(String k, int d) { return w == null ? d : Wp.wpg(w, k, d); }

    // page offset (already scaled) from the launcher; returns what Unity should get (page + tilt)
    static float withTilt(float pageOut) { base = pageOut; return pageOut + tilt; }

    static void startTilt() {
        if (lis != null || w == null || !vis || gi("aodwp_tilt", 1) != 1 || !lockScr()) return;
        try {
            sm = (android.hardware.SensorManager) ((Context) w).getSystemService(Context.SENSOR_SERVICE);
            android.hardware.Sensor gy = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE);
            if (gy == null) return;
            final float k = gi("aodwp_tilt_pct", 100) / 100f, tau = Math.max(200, gi("aodwp_tilt_tau", 1400)) / 1000f, lim = gi("aodwp_tilt_max", 12);
            tilt = 0; lastT = 0; lastChk = 0;
            lis = new android.hardware.SensorEventListener() {
                public void onAccuracyChanged(android.hardware.Sensor s, int a) {}
                public void onSensorChanged(android.hardware.SensorEvent e) {
                    long t = e.timestamp;
                    // state check (reflection) only every ~0.5 s, not on each sensor event
                    if (t - lastChk > 500000000L || lastChk == 0) { lastChk = t; if (!vis || !lockScr()) { stopTilt(); return; } } if (lastT == 0) { lastT = t; return; }
                    float dt = Math.min(0.1f, (t - lastT) / 1e9f); lastT = t;
                    // leaky integration of the turn rate (y = turning the phone left/right, z = twisting it):
                    // the globe follows the motion, then eases back to the page position on its own.
                    float rate = (float) Math.toDegrees(-e.values[1] - 0.5f * e.values[2]);
                    tilt = tilt * (1f - dt / tau) + rate * dt * 0.6f * k;
                    if (tilt > lim) tilt = lim; else if (tilt < -lim) tilt = -lim;
                    long now = android.os.SystemClock.uptimeMillis();
                    float out = base + tilt;
                    if (now - lastSendT < 33 || Math.abs(out - lastSent) < 0.15f) return;
                    lastSendT = now; lastSent = out;
                    send("Offset_" + (Math.round(out * 10f) / 10f));
                }
            };
            android.os.Handler h = (android.os.Handler) XposedHelpers.getObjectField(w, "mHandler");
            sm.registerListener(lis, gy, android.hardware.SensorManager.SENSOR_DELAY_GAME, h);
            Hook.log("fx tilt on");
        } catch (Throwable t) { lis = null; Hook.log("fx tilt: " + t); }
    }

    static void stopTilt() {
        if (lis == null) return;
        try { sm.unregisterListener(lis); } catch (Throwable ignored) {}
        lis = null;
        if (Math.abs(tilt) > 0.05f) { tilt = 0; send("Offset_" + (Math.round(base * 10f) / 10f)); }
        tilt = 0;
        Hook.log("fx tilt off");
    }
}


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
