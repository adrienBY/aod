package com.adrien.aodwallpaper2;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.SurfaceControl;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;

/**
 * v77 "one owner": SystemUI plays the whole OxygenOS 16 "screen off from unlocked" scene (PanoramicScreenOffAnimFromUnlock).
 * It hooks WM Shell's KeyguardTransitionHandler (the keyguard-appearing transition, flag 0x800 / 0x8000) and, while the display
 * is still on during our power sequence:
 *   - the closing home/app leashes fade alpha 1 -> 0 on OSpring.ALPHA (700 ms),
 *   - the wallpaper leash stays shown at alpha 1 and a black colour layer (child of the wallpaper leash) goes 0 -> dim (50 %)
 *     on the same spring, from the same t0,
 *   - the Shell finish callback is held back until the scene is over (the stock appear runner still runs and its finish is
 *     just remembered), then finishT keeps the wallpaper shown and resets the faded leashes' alpha,
 *   - the colour layer outlives the transition until the AOD scrim state has taken over at the same dim (handover()).
 * Merge / consume / any exception: jump to the end state and finish (never leaves the transition hanging).
 * Keys: aodwp_lock_owner (1 = SystemUI owns it; 0 = old behaviour: launcher fades its own view), aodwp_scene_ms (700),
 * aodwp_scene_mask (1 = dim layer on non-super wallpapers, 2 = always, 0 = none), aodwp_scene_any (1 = also when the
 * keyguard appears while interactive without our power-press stamp), aodwp_scene_hand (3 = frames to wait after the AOD scrim
 * took over before removing the dim layer), aodwp_scene_force_ms (350 = no transition by then: launcher fades itself).
 */
final class Scene {
    static final String ACTION = "fr.adrien.aodwp.SCENE", ACTION_DONE = "fr.adrien.aodwp.SCENE_DONE";
    static final int FLAG_APPEAR_A = 0x800, FLAG_APPEAR_B = 0x8000;

    static volatile long stampAt;          // power press (system_server uptime), 0 = none
    static volatile long startedAt, endedAt;
    static volatile Run cur;               // the running scene (shell thread)
    static volatile SurfaceControl maskSC;         // our SurfaceControl dim layer (early part of the scene, until the scrim view takes over)
    static volatile float floorAlpha;              // v77e: minimum alpha forced on the shade's scrim_behind view (the AOD dim lives there)
    static volatile float rawBehind;               // last alpha the ScrimController itself set on scrim_behind
    static volatile boolean aodPending;
    static java.lang.ref.WeakReference<android.view.View> behindRef;
    static final java.util.WeakHashMap<android.view.View, Boolean> NOT_BEHIND = new java.util.WeakHashMap<>();
    static final Handler MAIN = new Handler(Looper.getMainLooper());

    static int g(String k, int d) { return Lucent.g(k, d); }
    static boolean owner() { return g("aodwp_lock_owner", 1) == 1; }
    static long now() { return SystemClock.uptimeMillis(); }
    static String hex(int v) { return "0x" + Integer.toHexString(v); }

    /** True for ~6 s around a scene: extra scrim / doze logging. */
    static boolean recent() {
        long n = now();
        long a = Math.max(Math.max(stampAt, startedAt), endedAt);
        return a != 0 && n - a < 6000;
    }

    // ---------------------------------------------------------------- stamp from system_server (power press)
    static boolean registered;
    static void register(final Application app) {
        if (registered) return; registered = true;
        try {
            app.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    try { onStamp(c, i.getLongExtra("at", 0)); } catch (Throwable t) { Hook.log("scene stamp: " + t); }
                }
            }, new IntentFilter(ACTION), Context.RECEIVER_EXPORTED);
            Hook.log("scene receiver ok");
            try { Curtain.init(app); } catch (Throwable t) { Hook.log("curtain init: " + t); }
        } catch (Throwable t) { Hook.log("scene receiver: " + t); }
    }

    static void onStamp(final Context c, long at) {
        if (!owner()) return;
        long n = now();
        if (at <= 0 || n - at > 1500 || at > n) at = n;
        stampAt = at;
        try { WallDim.lock(n); } catch (Throwable t) { Hook.log("walldim lock: " + t); }
        try { Curtain.begin(); } catch (Throwable t) { Hook.log("curtain begin: " + t); }
        startedAt = 0;
        // v77c: the AOD clock timeline starts with the scene (Run.begin), or at the press if SystemUI cannot run it
        Hook.log("scene: power press stamp, broadcast lag " + (n - at) + " ms (t=" + n + ")");
        final long st = at;
        MAIN.postDelayed(new Runnable() { public void run() {
            try {
                if (startedAt >= st || stampAt != st) return;
                Hook.log("scene: no keyguard-appearing transition " + g("aodwp_scene_force_ms", 350) + " ms after the press -> launcher fades itself");
                try { CosClock.sceneAt = st; } catch (Throwable ignored) {}
                forceLauncher();
            } catch (Throwable t) { Hook.log("scene force: " + t); }
        } }, Math.max(100, g("aodwp_scene_force_ms", 350)));
    }

    // ---------------------------------------------------------------- hooks on the shell's KeyguardTransitionHandler
    static boolean installed;
    static void install(final ClassLoader cl) {
        if (installed) return; installed = true;
        try {
            final Class<?> kth = XposedHelpers.findClass("com.android.wm.shell.keyguard.KeyguardTransitionHandler", cl);
            final Class<?> cbI = XposedHelpers.findClass("com.android.wm.shell.transition.Transitions$TransitionFinishCallback", cl);
            XposedBridge.hookAllMethods(kth, "startAnimation", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try { start1(p, cl, cbI); } catch (Throwable t) { Hook.log("scene start: " + t); abortStart(); }
                }
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try { start2(p); } catch (Throwable t) { Hook.log("scene start2: " + t); Run r = cur; if (r != null) r.endNow("exception"); }
                }
            });
            // v77m: Nothing's A16 lock screen is a compose "scene": Gone -> Lockscreen runs a ~600 ms built-in transition and
            // the lock-screen content only shows at its end (the clock appearing late). For our power-press lock, snap the
            // scene instead; ShadeDim.kgStart then fades the content in on the OxygenOS alpha spring from +60 ms.
            try {
                Class<?> si = XposedHelpers.findClassIfExists("com.android.systemui.scene.domain.interactor.SceneInteractor", cl);
                if (si != null) {
                    for (final java.lang.reflect.Method m : si.getDeclaredMethods()) {
                        if (!m.getName().equals("changeScene") || m.getParameterTypes().length != 6) continue;
                        final Class<?>[] pt = m.getParameterTypes();
                        XposedBridge.hookMethod(m, new XC_MethodHook() {
                            @Override protected void beforeHookedMethod(MethodHookParam p) {
                                try {
                                    if (g("aodwp_scene_snap", 0) != 1 || p.args[0] == null) return;
                                    long age = now() - stampAt;
                                    if (stampAt == 0 || age > g("aodwp_scene_snap_window", 1200)) return;
                                    if (!String.valueOf(p.args[0]).contains("Lockscreen")) return;
                                    java.lang.reflect.Method snap = p.thisObject.getClass().getMethod("snapToScene", pt[0], pt[1], pt[5], pt[3]);
                                    snap.invoke(p.thisObject, p.args[0], p.args[1] + " (aodwp snap)", p.args[5], p.args[3]);
                                    p.setResult(null);
                                    Hook.log("scene: Lockscreen scene SNAPPED (no 600 ms transition), " + age + " ms after the press");
                                } catch (Throwable t) { Hook.log("scene snap: " + t); }
                            }
                        });
                        Hook.log("scene snap hook ok");
                    }
                }
            } catch (Throwable t) { Hook.log("scene snap hook: " + t); }
            XposedBridge.hookAllMethods(kth, "mergeAnimation", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Run r = cur;
                        if (r == null || p.args.length < 5) return;
                        Object info = p.args[1];
                        Hook.log("scene: mergeAnimation while playing (type=" + (info == null ? "?" : String.valueOf(XposedHelpers.callMethod(info, "getType")))
                            + " flags=" + (info == null ? "?" : hex((Integer) XposedHelpers.callMethod(info, "getFlags"))) + ") -> end now");
                        if (p.args[4] == r.token) r.merging = true;
                    } catch (Throwable t) { Hook.log("scene merge: " + t); }
                }
            });
            XposedBridge.hookAllMethods(kth, "onTransitionConsumed", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Run r = cur;
                        if (r != null && p.args.length > 0 && p.args[0] == r.token) { r.merging = true; Hook.log("scene: transition consumed -> end now"); }
                    } catch (Throwable t) { Hook.log("scene consumed: " + t); }
                }
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try { Run r = cur; if (r != null && r.merging && p.args.length > 0 && p.args[0] == r.token) r.endNow("consumed"); } catch (Throwable t) { }
                }
            });
            Hook.log("scene hooks ok (KeyguardTransitionHandler)");
        } catch (Throwable t) { Hook.log("scene hooks: " + t); }
    }

    static final ThreadLocal<Run> PENDING = new ThreadLocal<>();
    static void abortStart() { Run r = PENDING.get(); PENDING.set(null); if (r != null && cur == r) cur = null; }

    static boolean interactive() {
        try {
            Context c = Lucent.ctx();
            return c != null && ((android.os.PowerManager) c.getSystemService(Context.POWER_SERVICE)).isInteractive();
        } catch (Throwable t) { return false; }
    }

    static void start1(XC_MethodHook.MethodHookParam p, ClassLoader cl, Class<?> cbI) throws Throwable {
        // v77b: startAnimation has nested overloads and hookAllMethods catches both: never touch the outer call's PENDING here
        if (p.args.length != 5 || p.args[1] == null || !p.args[1].getClass().getName().equals("android.window.TransitionInfo")) return;
        Object info = p.args[1];
        int type = (Integer) XposedHelpers.callMethod(info, "getType"), flags = (Integer) XposedHelpers.callMethod(info, "getFlags");
        boolean appear = ((flags & FLAG_APPEAR_A) != 0 || (flags & FLAG_APPEAR_B) != 0) && (flags & 0x100) == 0;   // 0x100 = going away (an unlock is 0x900): never ours
        java.util.List<?> changes = (java.util.List<?>) XposedHelpers.callMethod(info, "getChanges");
        long n = now();
        boolean inter = interactive();
        Hook.log("scene: KeyguardTransitionHandler.startAnimation type=" + type + " flags=" + hex(flags) + " appearing=" + appear
            + " changes=" + changes.size() + " interactive=" + inter + " stampAge=" + (stampAt == 0 ? -1 : n - stampAt) + " t=" + n);
        if ((flags & 0x100) != 0) { try { Stage.gone = true; Stage.die("keyguard going away"); } catch (Throwable ignored) {} }
        if ((flags & 0x100) != 0 && WallClock.unlockArmed()) {   // v101: going away = the keyguard vanishes now
            boolean home = false, app = false; StringBuilder roles = new StringBuilder();
            for (int i = 0; i < changes.size(); i++) {
                Object ch = changes.get(i);
                int md = (Integer) XposedHelpers.callMethod(ch, "getMode"), fl = (Integer) XposedHelpers.callMethod(ch, "getFlags");
                int at = -1;
                try { Object ti = XposedHelpers.callMethod(ch, "getTaskInfo"); if (ti != null) at = (Integer) XposedHelpers.callMethod(ti, "getActivityType"); } catch (Throwable ignored) {}
                boolean opening = md == 1 || md == 3;           // TRANSIT_OPEN / TRANSIT_TO_FRONT
                if (opening && ((fl & 2) != 0 || at == 2)) home = true;   // the wallpaper, or the home task
                if (opening && at == 1) app = true;              // an app task (unlocking into an app)
                roles.append(i == 0 ? "" : " ").append("m").append(md).append("/f").append(hex(fl)).append("/a").append(at);
            }
            try { WallClock.unlockGo(n, home, app, roles.toString()); } catch (Throwable t) { Hook.log("wclock unlock go: " + t); }
        }
        if (cur != null && (cur.finished || n - cur.pre > 4000)) cur = null;   // stale run (never started) must not block later locks
        if (!appear || !owner() || cur != null) return;
        boolean stamped = stampAt != 0 && n - stampAt < 2000;
        if (!stamped && !(inter && g("aodwp_scene_any", 1) == 1)) { Hook.log("scene: not ours (no stamp, not interactive)"); return; }
        ArrayList<SurfaceControl> homes = new ArrayList<>(), walls = new ArrayList<>();
        Rect wallB = null;
        for (int i = 0; i < changes.size(); i++) {
            Object ch = changes.get(i);
            int md = (Integer) XposedHelpers.callMethod(ch, "getMode"), fl = (Integer) XposedHelpers.callMethod(ch, "getFlags");
            SurfaceControl l = (SurfaceControl) XposedHelpers.callMethod(ch, "getLeash");
            Object ti = XposedHelpers.callMethod(ch, "getTaskInfo");
            String who = "-";
            try { if (ti != null) who = "task#" + XposedHelpers.getIntField(ti, "taskId") + " " + XposedHelpers.callMethod(ti, "getActivityType")
                + " " + ((android.content.ComponentName) XposedHelpers.getObjectField(ti, "topActivity")); } catch (Throwable ignored) {}
            boolean wall = (fl & 2) != 0;
            Object par = XposedHelpers.callMethod(ch, "getParent");
            boolean parIsTask = false;
            try { if (par != null) { Object pc = XposedHelpers.callMethod(info, "getChange", par); parIsTask = pc != null && XposedHelpers.callMethod(pc, "getTaskInfo") != null; } } catch (Throwable ignored) {}
            String role = "ignored";
            if (l != null && l.isValid()) {
                if (wall) { walls.add(l); role = "wallpaper(keep+dim)"; try { wallB = (Rect) XposedHelpers.callMethod(ch, "getEndAbsBounds"); } catch (Throwable ignored) {} }
                else if ((md == 2 || md == 4) && (ti != null || !parIsTask)) { homes.add(l); role = "closing(fade)"; }
            }
            Hook.log("scene:   change[" + i + "] mode=" + md + " flags=" + hex(fl) + " " + who + " parentIsTask=" + parIsTask + " -> " + role);
        }
        if (homes.isEmpty()) {
            if (stampAt != 0 && startedAt >= stampAt) { Hook.log("scene: empty follow-up transition (scene already played)"); return; }
            Hook.log("scene: no closing leash -> stock transition, launcher fades itself"); forceLauncher(); return;
        }
        Run r = new Run();
        r.homes = homes; r.walls = walls; r.wallBounds = wallB; r.token = p.args[0]; r.info = info;
        try {
            Object root = XposedHelpers.callMethod(info, "getRoot", 0);
            r.rootLeash = root == null ? null : (SurfaceControl) XposedHelpers.callMethod(root, "getLeash");
        } catch (Throwable t) { try { r.rootLeash = (SurfaceControl) XposedHelpers.callMethod(info, "getRootLeash"); } catch (Throwable t2) { r.rootLeash = null; } }
        r.finishT = p.args[3] instanceof SurfaceControl.Transaction ? (SurfaceControl.Transaction) p.args[3] : null;
        r.realCb = p.args[4]; r.cbI = cbI;
        final Run rr = r;
        p.args[4] = Proxy.newProxyInstance(cl, new Class<?>[]{cbI}, new InvocationHandler() {
            @Override public Object invoke(Object proxy, Method m, Object[] a) {
                String nm = m.getName();
                if ("onTransitionFinished".equals(nm)) { rr.onShellFinish(a != null && a.length > 0 ? a[0] : null); return null; }
                if ("hashCode".equals(nm)) return System.identityHashCode(proxy);
                if ("equals".equals(nm)) return proxy == a[0];
                if ("toString".equals(nm)) return "aodwp-scene-finish";
                return null;
            }
        });
        r.t0 = n;                                     // v77c: start at the transition, not the press (first frame was jumping to f=0.17)
        r.pre = n;
        r.param = p;
        PENDING.set(r);
        cur = r;
    }

    static void start2(XC_MethodHook.MethodHookParam p) {
        Run r = PENDING.get();
        if (r == null || r.param != p) return;            // an inner overload returning: not the call that set the scene up
        PENDING.set(null); r.param = null;
        if (!Boolean.TRUE.equals(p.getResult())) {
            Hook.log("scene: handler refused / threw (result=" + p.getResult() + ") -> stock, launcher fades itself");
            if (cur == r) cur = null;
            forceLauncher();
            return;
        }
        r.begin();
    }

    static boolean freshStamp() { return stampAt != 0 && now() - stampAt < 2500; }

    /** SystemUI -> system_server: the scene is over, the real sleep may follow after waitMs. */
    static void sendDone(int waitMs, String why) {
        try {
            Context c = Lucent.ctx();
            if (c == null) return;
            c.sendBroadcast(new Intent(ACTION_DONE).putExtra("wait", waitMs));
            Hook.log("scene: SCENE_DONE sent to system_server (" + why + ", sleep in " + waitMs + " ms) t=" + now());
        } catch (Throwable t) { Hook.log("scene done: " + t); }
    }

    static void forceLauncher() {
        if (!freshStamp()) { Hook.log("scene: no fresh power-press stamp -> launcher left alone"); return; }
        sendDone(g("aodwp_scene_fallback_sleep_ms", 750), "launcher fallback");
        try {
            Context c = Lucent.ctx();
            if (c != null) c.sendBroadcast(new Intent(Home.ACTION_OUT).setPackage("com.nothing.launcher").putExtra("force", true));
        } catch (Throwable t) { Hook.log("scene forceLauncher: " + t); }
    }

    // ---------------------------------------------------------------- the scene
    static final class Run {
        ArrayList<SurfaceControl> homes, walls;
        Rect wallBounds;
        Object token, info, realCb, runnerWct;
        XC_MethodHook.MethodHookParam param;
        Class<?> cbI;
        SurfaceControl.Transaction finishT;
        final SurfaceControl.Transaction tx = new SurfaceControl.Transaction();
        SurfaceControl mask, rootLeash;
        long t0, pre;
        float dur = 700f, dim = 0.5f;
        boolean merging, runnerDone, sceneDone, finished, failed;
        Handler h;
        Choreographer ch;
        Choreographer.FrameCallback fc;
        int frames; long lastFrameLog;

        void begin() {
            long n = now();
            startedAt = n; endedAt = 0;
            t0 = n; try { if (!Curtain.active()) CosClock.sceneAt = n; } catch (Throwable ignored) {}   // AOD clock: 60 ms after the scene's own start
            dur = Math.max(200, g("aodwp_scene_ms", 700));
            int d = g("aodwp_scene_dim", 43);
            dim = (d >= 0 && d < 100) ? d / 100f : 0f;
            int mm = g("aodwp_scene_mask", 1);
            boolean dimOn = dim > 0f && mm != 0 && (mm == 2 || !AodDim.superWallpaper()) && !WallDim.handles();   // v79: the wallpaper dims itself
            boolean shade = dimOn && ShadeDim.on() && walls.isEmpty();   // v77h: a wallpaper-borne mask carries the dim by itself
            if (shade) ShadeDim.start(n, dur, dim);
            try { ShadeDim.kgStart(n); } catch (Throwable t) { Hook.log("kgfade: " + t); }
            maskDim = dim; maskOnWall = !walls.isEmpty();
            boolean useMask = dimOn && (!walls.isEmpty() || rootLeash != null);   // v77g: always: it carries the dim until the shade shows
            Looper lp = Looper.myLooper();
            h = new Handler(lp != null ? lp : Looper.getMainLooper());
            if (useMask) try { mask = makeMask(); maskSC = mask; } catch (Throwable t) { Hook.log("scene mask: " + t); mask = null; }
            floorAlpha = 0f; aodPending = false; maskReleased = false; releasedFloor = false;
            if (dimOn && !shade) startPump(dimOn);
            try {
                for (SurfaceControl w : walls) if (w.isValid()) { XposedHelpers.callMethod(tx, "show", w); tx.setAlpha(w, 1f); }
                tx.apply();
            } catch (Throwable t) { Hook.log("scene wallpaper keep: " + t); }
            Hook.log("scene: START homes=" + homes.size() + " walls=" + walls.size() + " mask=" + (mask != null) + " dim=" + dim + " dur=" + dur
                + " t0 offset=" + (n - t0) + " ms (before start), handler setup " + (n - pre) + " ms, t=" + n);
            h.postDelayed(new Runnable() { public void run() {
                if (!finished && !failed) { Hook.log("scene: watchdog -> end now"); endNow("watchdog"); }
            } }, (long) dur + 1200);
            h.post(new Runnable() { public void run() {
                try {
                    ch = Choreographer.getInstance();
                    fc = new Choreographer.FrameCallback() {
                        @Override public void doFrame(long ns) {
                            if (finished || failed) return;
                            try { frame(ns / 1000000L); } catch (Throwable t) { Hook.log("scene frame: " + t); endNow("frame exception"); return; }
                            if (!sceneDone) ch.postFrameCallback(this);
                        }
                    };
                    ch.postFrameCallback(fc);
                } catch (Throwable t) { Hook.log("scene choreographer: " + t); endNow("no choreographer"); }
            } });
        }

        SurfaceControl makeMask() throws Throwable {
            boolean under = !walls.isEmpty();
            SurfaceControl parent = under ? walls.get(0) : rootLeash;
            Object b = new SurfaceControl.Builder();
            XposedHelpers.callMethod(b, "setName", "aodwp-dim");
            XposedHelpers.callMethod(b, "setParent", parent);
            try { XposedHelpers.callMethod(b, "setColorLayer"); } catch (Throwable t) { Hook.log("scene setColorLayer: " + t); throw t; }
            try { XposedHelpers.callMethod(b, "setCallsite", "aodwp"); } catch (Throwable ignored) {}
            SurfaceControl m = (SurfaceControl) XposedHelpers.callMethod(b, "build");
            int w = 0, hh = 0;
            if (wallBounds != null) { w = wallBounds.width(); hh = wallBounds.height(); }
            if (w <= 0 || hh <= 0) {
                android.util.DisplayMetrics dm = Lucent.ctx().getResources().getDisplayMetrics();
                w = dm.widthPixels; hh = dm.heightPixels;
            }
            XposedHelpers.callMethod(tx, "setColor", m, new float[]{0f, 0f, 0f});
            tx.setAlpha(m, 0f);
            tx.setLayer(m, under ? 1000 : -10000);     // in the root: below the fading home, above the wallpaper
            try { XposedHelpers.callMethod(tx, "setCrop", m, new Rect(0, 0, w, hh)); } catch (Throwable t) { Hook.log("scene setCrop: " + t); }
            XposedHelpers.callMethod(tx, "show", m);
            tx.apply();
            Hook.log("scene: dim layer created " + w + "x" + hh + (under ? " under wallpaper leash" : " at the bottom of the transition root"));
            return m;
        }

        void frame(long frameMs) {
            float f = (frameMs - t0) / dur;
            if (f >= 1f) { sceneDone = true; applyEnd(); Hook.log("scene: animation end t=" + now() + " frames=" + frames); maybeFinish(); return; }
            float a = OSpring.ALPHA.getInterpolation(f < 0f ? 0f : f);
            setAt(Lucent.g("aodwp_lock_reverse", 1) == 1 ? 1f : 1f - a, dim * a);
            frames++;
            if (frames == 1) Hook.log("scene: first frame f=" + f + " t=" + now());
        }

        void setAt(float homeAlpha, float maskAlpha) {
            for (int i = 0; i < homes.size(); i++) { SurfaceControl l = homes.get(i); if (l.isValid()) tx.setAlpha(l, homeAlpha); }
            if (mask != null && mask.isValid()) tx.setAlpha(mask, maskAlpha);
            tx.apply();
        }

        void applyEnd() { try { setAt(0f, dim); } catch (Throwable t) { Hook.log("scene applyEnd: " + t); } }

        /** Shell's finish callback (stock appear runner finished, or the merge / consume path cancelled it). */
        void onShellFinish(final Object wct) {
            Runnable r = new Runnable() { public void run() {
                try {
                    runnerWct = wct; runnerDone = true;
                    Hook.log("scene: stock appear runner finished (merging=" + merging + ", sceneDone=" + sceneDone + ") t=" + now());
                    if (merging) endNow("merge/consume");
                    else maybeFinish();
                } catch (Throwable t) { Hook.log("scene onShellFinish: " + t); endNow("exception"); }
            } };
            if (h != null && Looper.myLooper() != h.getLooper()) h.post(r); else r.run();
        }

        void maybeFinish() { if (sceneDone && runnerDone) doFinish("normal"); }

        void endNow(String why) {
            if (finished) return;
            Hook.log("scene: end now (" + why + ") t=" + now());
            sceneDone = true; applyEnd(); runnerDone = true; doFinish(why);
        }

        void doFinish(String why) {
            if (finished) return;
            finished = true;
            try { if (ch != null && fc != null) ch.removeFrameCallback(fc); } catch (Throwable ignored) {}
            try {
                // The transition's own finish transaction: closing leashes go back to alpha 1 (they are hidden by the same
                // transaction, so the next time home opens it is not at alpha 0), the wallpaper stays shown.
                if (finishT != null) {
                    for (SurfaceControl l : homes) if (l.isValid()) finishT.setAlpha(l, 1f);
                    for (SurfaceControl w : walls) if (w.isValid()) { XposedHelpers.callMethod(finishT, "show", w); finishT.setAlpha(w, 1f); }
                }
            } catch (Throwable t) { Hook.log("scene finishT: " + t); }
            MAIN.removeCallbacks(FAILSAFE); MAIN.postDelayed(FAILSAFE, 2500 + 700);
            sendDone(Math.max(0, g("aodwp_scene_sleep_after_ms", 30)), "scene end");
            if (aodPending) { aodPending = false; handover(); }
            endedAt = now();
            if (cur == this) cur = null;
            try {
                Method m = cbI.getMethod("onTransitionFinished", Class.forName("android.window.WindowContainerTransaction"));
                m.invoke(realCb, runnerWct);
                Hook.log("scene: shell finish called (" + why + ") mask=" + (mask != null) + " floor=" + floorAlpha + " t=" + endedAt);
            } catch (Throwable t) { Hook.log("scene shell finish: " + t); }
        }
    }

    // ---------------------------------------------------------------- diagnostics (only for ~6 s around a scene)
    static void installDebug(ClassLoader cl) {
        final java.util.HashMap<Object, String> last = new java.util.HashMap<>();
        try {
            Class<?> sc = XposedHelpers.findClass("com.android.systemui.statusbar.phone.ScrimController", cl);
            XposedBridge.hookAllMethods(sc, "updateScrimColor", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (!recent() || p.args.length < 3) return;
                        String id = "?";
                        try { android.view.View v = (android.view.View) p.args[0]; id = v.getResources().getResourceEntryName(v.getId()); } catch (Throwable ignored) {}
                        String v = String.format("%.2f #%08x", (Float) p.args[1], (Integer) p.args[2]);
                        if (v.equals(last.get(p.args[0]))) return;
                        last.put(p.args[0], v);
                        long a = stampAt != 0 ? stampAt : startedAt;
                        Hook.log("scene dbg scrim " + id + " " + v + " t=" + now() + " (+" + (now() - a) + " ms)");
                    } catch (Throwable ignored) {}
                }
            });
            for (String ln : new String[]{"lambda$new$0", "lambda$new$1", "lambda$new$3"}) {
                final String lname = ln;
                XposedBridge.hookAllMethods(sc, ln, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (!recent() || p.args.length < 1) return;
                            String k = lname + " " + p.args[0];
                            if (k.equals(last.get(lname))) return;
                            last.put(lname, k);
                            Hook.log("scene dbg scrim flow " + k + " t=" + now());
                        } catch (Throwable ignored) {}
                    }
                });
            }
            XposedBridge.hookAllMethods(sc, "transitionTo", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try { if (recent() && p.args.length > 0 && p.args[0] instanceof Enum) Hook.log("scene dbg scrim state -> " + ((Enum<?>) p.args[0]).name() + " t=" + now()); } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable t) { Hook.log("scene dbg scrim: " + t); }
        try {
            Class<?> dm = XposedHelpers.findClassIfExists("com.android.systemui.doze.DozeMachine", cl);
            if (dm != null) XposedBridge.hookAllMethods(dm, "transitionTo", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try { if (p.args.length > 0 && p.args[0] instanceof Enum) ShadeDim.onDoze(((Enum<?>) p.args[0]).name()); } catch (Throwable ignored) {}
                    try { if (recent() && p.args.length > 0 && p.args[0] instanceof Enum) Hook.log("scene dbg doze -> " + ((Enum<?>) p.args[0]).name() + " t=" + now()); } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable t) { Hook.log("scene dbg doze: " + t); }
    }

    // ---------------------------------------------------------------- the dim: scrim_behind floor + early SurfaceControl layer
    static boolean maskReleased, pumpOn;

    static android.view.View behind() { java.lang.ref.WeakReference<android.view.View> r = behindRef; return r == null ? null : r.get(); }

    static boolean isBehind(android.view.View v) {
        java.lang.ref.WeakReference<android.view.View> r = behindRef;
        if (r != null && r.get() == v) return true;
        if (NOT_BEHIND.containsKey(v)) return false;
        boolean b = false;
        try { b = "scrim_behind".equals(v.getResources().getResourceEntryName(v.getId())); } catch (Throwable ignored) {}
        if (b) { behindRef = new java.lang.ref.WeakReference<>(v); Hook.log("scene: scrim_behind view found " + v.getWidth() + "x" + v.getHeight()); }
        else NOT_BEHIND.put(v, Boolean.TRUE);
        return b;
    }

    static void installScrim(ClassLoader cl) {
        try {
            Class<?> sv = XposedHelpers.findClass("com.android.systemui.scrim.ScrimView", cl);
            XposedBridge.hookAllMethods(sv, "setViewAlpha", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args.length != 1 || !(p.args[0] instanceof Float)) return;
                        android.view.View v = (android.view.View) p.thisObject;
                        if (!isBehind(v)) return;
                        float a = (Float) p.args[0];
                        if (a != rawBehind && recent() && g("aodwp_dbg", 0) != 2) {
                            long o = stampAt != 0 ? stampAt : startedAt;
                            Hook.log("scene dbg scrim_behind raw alpha " + String.format("%.3f", a) + " floor " + String.format("%.3f", floorAlpha) + " t=" + now() + " (+" + (now() - o) + ")");
                        }
                        if (!pushing) rawBehind = a;
                        float fl = floorAlpha;
                        if (fl > a) p.args[0] = fl;
                    } catch (Throwable ignored) {}
                }
            });
            XposedBridge.hookAllMethods(sv, "onDraw", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (floorAlpha <= 0.02f || maskSC == null || maskReleased) return;
                        android.view.View v = (android.view.View) p.thisObject;
                        if (!isBehind(v)) return;
                        float applied = (Float) XposedHelpers.callMethod(v, "getViewAlpha");
                        if (applied < floorAlpha * 0.9f) return;
                        maskReleased = true;
                        final int n = Math.max(0, g("aodwp_scene_hand", 2));
                        Hook.log("scene: scrim_behind drawn at alpha " + applied + " (first shade frame, t=" + now() + ") -> dim layer removed in " + n + " frames");
                        afterFrames(n, new Runnable() { public void run() { releaseMask("scrim_behind visible"); } });
                    } catch (Throwable ignored) {}
                }
            });
            Hook.log("scene scrim hooks ok");
        } catch (Throwable t) { Hook.log("scene scrim hooks: " + t); }
    }

    static volatile boolean pushing;
    /** Re-applies the controller's alpha through our floor (main thread). */
    static void push() {
        android.view.View v = behind();
        if (v == null) return;
        try {
            pushing = true;
            XposedHelpers.callMethod(v, "setViewAlpha", rawBehind);
        } catch (Throwable t) { Hook.log("scene push: " + t); }
        finally { pushing = false; }
    }

    static void afterFrames(final int n, final Runnable r) {
        MAIN.post(new Runnable() { public void run() {
            final Choreographer c = Choreographer.getInstance();
            c.postFrameCallback(new Choreographer.FrameCallback() {
                int k = 0;
                @Override public void doFrame(long ns) { if (++k > n) r.run(); else c.postFrameCallback(this); }
            });
        } });
    }

    /** Main-thread frame pump: same spring and t0 as the SurfaceControl side; drives the scrim floor + probes. */
    static void startPump(boolean dimOn) {
        final Run r = cur;
        if (r == null) return;
        MAIN.post(new Runnable() { public void run() {
            final Choreographer c = Choreographer.getInstance();
            pumpOn = true;
            c.postFrameCallback(new Choreographer.FrameCallback() {
                long lastProbe;
                @Override public void doFrame(long ns) {
                    long ms = ns / 1000000L;
                    float f = (ms - r.t0) / r.dur;
                    boolean over = f >= 1f || r.finished;
                    float a = over ? 1f : OSpring.ALPHA.getInterpolation(f < 0f ? 0f : f);
                    if (floorAlpha != 0f || f > -1f) {
                        if (!releasedFloor) { floorAlpha = r.dim * a; push(); }
                    }
                    if (ms - lastProbe >= 50 || over) { lastProbe = ms; probe(f, over); }
                    if (!over) c.postFrameCallback(this);
                }
            });
        } });
    }

    static boolean releasedFloor;
    static void probe(float f, boolean over) {
        try {
            android.view.View v = behind();
            String s = "scene probe f=" + String.format("%.2f", f) + " floor=" + String.format("%.3f", floorAlpha) + " raw=" + String.format("%.3f", rawBehind);
            if (v != null) s += " behind[applied=" + XposedHelpers.callMethod(v, "getViewAlpha") + " shown=" + v.isShown() + " winVis=" + v.getWindowVisibility() + " rootVis=" + v.getRootView().getVisibility() + "]";
            else s += " behind=?";
            android.view.View cv = CosClock.lockView == null ? null : CosClock.lockView.get();
            if (cv != null) s += " clock[shown=" + cv.isShown() + " vis=" + cv.getVisibility() + " a=" + cv.getAlpha() + " win=" + cv.getWindowVisibility() + "]";
            SurfaceControl m = maskSC;
            s += " mask=" + (m != null && m.isValid()) + " t=" + now();
            Hook.log(s);
        } catch (Throwable t) { Hook.log("scene probe: " + t); }
    }

    static final Runnable FAILSAFE = new Runnable() { public void run() { releaseMask("failsafe"); releaseFloor("failsafe"); } };

    static boolean maskLive() { return floorAlpha > 0f || maskSC != null; }

    /** AOD ScrimState.prepare ran: the scrim jumps straight to its dim (caller zeroes its animation); our floor can go once it has. */
    static void handover() {
        if (!maskLive()) return;
        Run r = cur;
        if (r != null && !r.sceneDone) { aodPending = true; Hook.log("scene: AOD scrim state came during the scene (t=" + now() + "), handover deferred"); return; }
        Hook.log("scene: AOD scrim state took over (t=" + now() + "), raw=" + rawBehind + " floor=" + floorAlpha);
        MAIN.removeCallbacks(FAILSAFE);
        MAIN.post(new Runnable() { public void run() {
            final Choreographer c = Choreographer.getInstance();
            c.postFrameCallback(new Choreographer.FrameCallback() {
                int k = 0;
                @Override public void doFrame(long ns) {
                    k++;
                    if ((rawBehind >= floorAlpha - 0.02f && k >= Math.max(1, g("aodwp_scene_hand", 2))) || k > 60) {
                        Hook.log("scene: handover done after " + k + " frames, raw=" + rawBehind + " floor=" + floorAlpha);
                        releaseMask("AOD handover"); releaseFloor("AOD handover");
                    } else c.postFrameCallback(this);
                }
            });
        } });
    }

    static void releaseFloor(String why) {
        if (floorAlpha == 0f && !pumpOn) return;
        releasedFloor = true; floorAlpha = 0f; pumpOn = false;
        MAIN.post(new Runnable() { public void run() { push(); } });
        Hook.log("scene: scrim floor released (" + why + ") raw=" + rawBehind + " t=" + now());
    }

    static volatile float maskDim; static volatile boolean maskOnWall;

    /** v77h: DOZE_AOD: Nothing's AOD dim fades in (~130 ms): fade our wallpaper-borne mask out in step, then remove it. */
    static void fadeMaskOut(final long ms) {
        final SurfaceControl m = maskSC;
        if (m == null || !maskOnWall) return;
        final long a0 = now() + Math.max(0, g("aodwp_scene_mask_aod_delay", 170));   // Nothing's AOD dim starts ~120 ms after DOZE_AOD
        final float from = maskDim;
        final SurfaceControl.Transaction tx = new SurfaceControl.Transaction();
        Hook.log("scene: mask fade-out over " + ms + " ms (AOD dim takes over)");
        MAIN.post(new Runnable() { public void run() {
            Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
                @Override public void doFrame(long ns) {
                    try {
                        if (maskSC != m || !m.isValid()) return;
                        float f = ms <= 0 ? 1f : (now() - a0) / (float) ms;
                        float a = from * (1f - ShadeDim.OUT.getInterpolation(Math.max(0f, Math.min(1f, f))));
                        tx.setAlpha(m, a); tx.apply();
                        if (f >= 1f) releaseMask("AOD dim took over");
                        else Choreographer.getInstance().postFrameCallback(this);
                    } catch (Throwable t) { Hook.log("scene mask fade: " + t); releaseMask("fade error"); }
                }
            });
        } });
    }

    static synchronized void releaseMask(String why) {
        SurfaceControl m = maskSC;
        if (m == null) return;
        maskSC = null;
        try {
            SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            try { XposedHelpers.callMethod(t, "remove", m); }
            catch (Throwable e) { t.reparent(m, null); }
            t.apply();
            try { m.release(); } catch (Throwable ignored) {}
            Hook.log("scene: dim layer removed (" + why + ") t=" + now());
        } catch (Throwable t) { Hook.log("scene release: " + t); }
    }

    /** Keyguard going away / wake: drop everything that is still around. */
    static void abortAll(String why) {
        try { WallDim.wake(why); } catch (Throwable ignored) {}
        try { Curtain.abort(why); } catch (Throwable ignored) {}
        try { ShadeDim.kgRestore(why); } catch (Throwable ignored) {}
        try { ShadeDim.release(Math.max(0, g("aodwp_scene_dim_out_ms", 260))); } catch (Throwable ignored) {}
        try { CosClock.sceneAt = 0; } catch (Throwable ignored) {}
        stampAt = 0; aodPending = false;
        MAIN.removeCallbacks(FAILSAFE);
        releaseMask(why);
        releaseFloor(why);
    }
}
