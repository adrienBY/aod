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
    static final String ACTION = "fr.adrien.aodwp.SCENE";
    static final int FLAG_APPEAR_A = 0x800, FLAG_APPEAR_B = 0x8000;

    static volatile long stampAt;          // power press (system_server uptime), 0 = none
    static volatile long startedAt, endedAt;
    static volatile Run cur;               // the running scene (shell thread)
    static volatile SurfaceControl heldMask;
    static volatile float heldAlpha;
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
        } catch (Throwable t) { Hook.log("scene receiver: " + t); }
    }

    static void onStamp(final Context c, long at) {
        if (!owner()) return;
        long n = now();
        if (at <= 0 || n - at > 1500 || at > n) at = n;
        stampAt = at;
        startedAt = 0;
        // v77c: the AOD clock timeline starts with the scene (Run.begin), or at the press if SystemUI cannot run it
        Hook.log("scene: power press stamp, broadcast lag " + (n - at) + " ms (t=" + n + ")");
        final long st = at;
        MAIN.postDelayed(new Runnable() { public void run() {
            try {
                if (startedAt >= st || stampAt != st) return;
                Hook.log("scene: no keyguard-appearing transition " + g("aodwp_scene_force_ms", 350) + " ms after the press -> launcher fades itself");
                try { CosClock.sceneAt = st; } catch (Throwable ignored) {}
                Intent i = new Intent(Home.ACTION_OUT).setPackage("com.nothing.launcher").putExtra("force", true);
                c.sendBroadcast(i);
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
        boolean appear = (flags & FLAG_APPEAR_A) != 0 || (flags & FLAG_APPEAR_B) != 0;
        java.util.List<?> changes = (java.util.List<?>) XposedHelpers.callMethod(info, "getChanges");
        long n = now();
        boolean inter = interactive();
        Hook.log("scene: KeyguardTransitionHandler.startAnimation type=" + type + " flags=" + hex(flags) + " appearing=" + appear
            + " changes=" + changes.size() + " interactive=" + inter + " stampAge=" + (stampAt == 0 ? -1 : n - stampAt) + " t=" + n);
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

    static void forceLauncher() {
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
            t0 = n; try { CosClock.sceneAt = n; } catch (Throwable ignored) {}   // AOD clock: 60 ms after the scene's own start
            dur = Math.max(200, g("aodwp_scene_ms", 700));
            int d = g("aodwp_aod_dim", 50);
            dim = (d >= 0 && d < 100) ? d / 100f : 0f;
            int mm = g("aodwp_scene_mask", 1);
            boolean useMask = dim > 0f && mm != 0 && (mm == 2 || !AodDim.superWallpaper()) && (!walls.isEmpty() || rootLeash != null);
            Looper lp = Looper.myLooper();
            h = new Handler(lp != null ? lp : Looper.getMainLooper());
            if (useMask) try { mask = makeMask(); } catch (Throwable t) { Hook.log("scene mask: " + t); mask = null; }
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
            setAt(1f - a, dim * a);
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
            if (mask != null) { heldMask = mask; heldAlpha = dim; MAIN.postDelayed(FAILSAFE, 6000); }
            endedAt = now();
            if (cur == this) cur = null;
            try {
                Method m = cbI.getMethod("onTransitionFinished", Class.forName("android.window.WindowContainerTransaction"));
                m.invoke(realCb, runnerWct);
                Hook.log("scene: shell finish called (" + why + ") held mask=" + (mask != null) + " t=" + endedAt);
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
                    try { if (recent() && p.args.length > 0 && p.args[0] instanceof Enum) Hook.log("scene dbg doze -> " + ((Enum<?>) p.args[0]).name() + " t=" + now()); } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable t) { Hook.log("scene dbg doze: " + t); }
    }

    // ---------------------------------------------------------------- hand-over to the AOD scrim
    static final Runnable FAILSAFE = new Runnable() { public void run() { release("failsafe 6 s"); } };

    static boolean maskLive() { return heldMask != null; }

    /** AOD ScrimState.prepare ran: the scrim jumps straight to the dim (caller zeroes its animation); drop our layer after a few frames. */
    static void handover() {
        if (heldMask == null) return;
        Hook.log("scene: AOD scrim took over at dim " + heldAlpha + " (t=" + now() + "), removing dim layer in " + g("aodwp_scene_hand", 3) + " frames");
        MAIN.removeCallbacks(FAILSAFE);
        final int n = Math.max(0, g("aodwp_scene_hand", 3));
        final Choreographer c = Choreographer.getInstance();
        c.postFrameCallback(new Choreographer.FrameCallback() {
            int k = 0;
            @Override public void doFrame(long ns) {
                if (++k > n) release("AOD scrim handover"); else c.postFrameCallback(this);
            }
        });
    }

    static synchronized void release(String why) {
        SurfaceControl m = heldMask;
        if (m == null) return;
        heldMask = null;
        MAIN.removeCallbacks(FAILSAFE);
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
        try { CosClock.sceneAt = 0; } catch (Throwable ignored) {}
        stampAt = 0;
        release(why);
    }
}
