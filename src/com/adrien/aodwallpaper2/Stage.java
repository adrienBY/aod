package com.adrien.aodwallpaper2;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.View;

/**
 * v105 "stage", step 1 of the custom lock layer (off by default: aodwp_stage=1 turns it on).
 *
 * While the screen is awake on the lock screen, the clock's pixels move into the wallpaper. Nothing's clock view keeps
 * laying the clock out and running every animation (CosClock.drawLock: wake stretch, small clock, fades, pin) but
 * publishes the finished frame here instead of drawing it; the wallpaper thread draws that frame (same CosClock build,
 * same effects through FxRender) on the next vsync. With the clock already in the wallpaper, the unlock morph (WallClock)
 * starts on the very surface that was showing it, in the same frame - no copy hidden under the keyguard.
 *
 * Hand-offs between the view and the stage never leave a frame without a clock: the view keeps drawing until the
 * wallpaper has drawn a frame of its own (handshake), and when the stage stops the view is invalidated at once.
 * The lock screen's 20 % wallpaper dim (LockscreenBehindScrimViewModel) would now cover the clock: while the stage owns
 * the clock that scrim is held at 0 and the same dim is drawn by the wallpaper, under the clock.
 * Not yet: the AOD (Phase 0 decides whether the wallpaper may draw there), depth mode (falls back to the view).
 */
final class Stage {
    private Stage() {}

    static boolean enabled() { return Lucent.g("aodwp_stage", 0) == 1; }   // v146: the view draws the glaze itself now

    private static final class Snap {
        final float[] in = new float[11];
        final int[] dg = new int[4];
        final Matrix m = new Matrix();
        final float[] pos = new float[2];
        final ClockFx.P p = new ClockFx.P();
        int top, bot, red;
        float matK, aMain, aRed, dep, doze;
        boolean fx;
        long seq;
        void copyFrom(Snap o) {
            System.arraycopy(o.in, 0, in, 0, in.length); System.arraycopy(o.dg, 0, dg, 0, 4);
            m.set(o.m); pos[0] = o.pos[0]; pos[1] = o.pos[1];
            p.sheenPos = o.p.sheenPos; p.sheenAmt = o.p.sheenAmt; p.glowA = o.p.glowA; p.glowR = o.p.glowR;
            p.len = o.p.len; p.ca = o.p.ca; p.scene = o.p.scene;
            top = o.top; bot = o.bot; red = o.red; matK = o.matK; dep = o.dep; aMain = o.aMain; aRed = o.aRed; fx = o.fx; seq = o.seq; doze = o.doze;
        }
    }
    private static final Object LOCK = new Object();
    private static final Snap PUB = new Snap(), DRAW = new Snap();     // main thread writes PUB, wallpaper thread copies to DRAW
    private static final CosClock SC = new CosClock();
    private static final Matrix LM2 = new Matrix();
    private static final android.graphics.RectF LR = new android.graphics.RectF();
    private static final FxRender FX = new FxRender("aodwp-stage");
    private static java.lang.ref.WeakReference<View> viewRef;
    private static android.content.Context ctx;

    static volatile boolean alive;               // the stage owns the clock right now
    static volatile boolean gone;                // v108: the lock screen went away: no stage until the screen sleeps
    static volatile long pubSeq, drawnSeq, handSeq;
    static volatile float behind;                // the lock screen's wallpaper dim, folded into the wallpaper
    private static volatile long aliveAt;
    private static int frames; private static long lastDraw, maxGap;

    /** May the stage own the view's clock on this frame? (main thread, from CosClock.drawLock) */
    private static String blocker(boolean awake) {
        if (!enabled()) return "off";
        if (!awake) { gone = false; return "asleep"; }
        if (gone) return "lock screen gone";
        if (!WallDim.handles()) return "wallpaper not drawable";
        if (WallClock.phase != 0 || WallClock.locking) return "AOD clock session";
        if (WallClock.uPhase != 0) return null;                 // the unlock session draws it; stay alive until the transition
        return null;
    }

    /**
     * The view's finished frame (main thread). local = the view canvas transform at the draw (pin, grow, sub-step);
     * returns true when the view must NOT draw the clock itself.
     */
    static boolean publish(View v, CosClock.St s, CosClock cc, float aMain, float aRed, float d, Matrix local, boolean awake, float dep) {
        String no = blocker(awake);
        if (no != null) { if (alive) die("view: " + no); return false; }
        try {
            float ea = CosClock.effAlpha(v);
            synchronized (LOCK) {
                cc.inputs(PUB.in);
                cc.digitsOf(PUB.dg);
                PUB.top = cc.colTop(); PUB.bot = cc.colBot(); PUB.red = cc.colRed(); PUB.matK = cc.matK;
                CosClock.screenMatrix(v, PUB.m);
                PUB.m.preConcat(local);
                PUB.pos[0] = s.pos[0]; PUB.pos[1] = s.pos[1];
                PUB.aMain = aMain * ea; PUB.aRed = aRed * ea; PUB.dep = dep; PUB.doze = d;
                PUB.fx = ClockFx.on() && !ClockGlaze.on();
                if (PUB.fx) ClockFx.params(v, s, d, s.pxRange, PUB.p);
                PUB.seq = ++pubSeq;
                lastPub = SystemClock.uptimeMillis();
            }
            if (!alive) {
                try { WallClock.prewarm(v, s); } catch (Throwable ignored) {}
                handSeq = pubSeq; alive = true; aliveAt = SystemClock.uptimeMillis(); frames = 0; lastDraw = 0; maxGap = 0;
                viewRef = new java.lang.ref.WeakReference<>(v); ctx = v.getContext();
                Hook.log("stage: owns the clock (handshake at #" + handSeq + ") alpha " + ea + " at " + PUB.m);
            }
            WallDim.pump();
            return drawnSeq >= handSeq;                         // until the wallpaper drew one frame, the view draws too
        } catch (Throwable t) { Hook.log("stage publish: " + t); die("error"); return false; }
    }

    /** v108: the published frames are changing (the view animates): the wallpaper asks for 120 Hz meanwhile. */
    static boolean moving() { return alive && SystemClock.uptimeMillis() - lastPub < 120; }
    private static volatile long lastPub;

    /** Hand the clock back to the view (any thread). */
    static void die(String why) {
        if (!alive) return;
        alive = false; behind = 0f;
        Hook.log("stage: released (" + why + ") after " + (SystemClock.uptimeMillis() - aliveAt) + " ms, frames=" + frames + " maxGap=" + maxGap + "ms");
        try { WallDim.pump(); } catch (Throwable ignored) {}
        final java.lang.ref.WeakReference<View> r = viewRef;
        Scene.MAIN.post(new Runnable() { public void run() { View v = r == null ? null : r.get(); if (v != null) v.invalidate(); } });
    }

    /** LockscreenBehindScrimViewModel.getAlpha (main thread): true = keep this dim for the wallpaper, report 0. */
    static boolean foldBehind(float a) {
        if (!alive) return false;
        if (Math.abs(a - behind) > 0.002f) { behind = a; WallDim.pump(); }
        return true;
    }
    static float dim() { return alive ? Math.max(0f, Math.min(1f, behind)) : 0f; }

    /** v144: flat fill (0) -> glaze (1): follows the wake (1 - doze), and ramps in after the stage takes the clock
     *  (aodwp_cos_adapt_glaze_in ms), so the AOD's flat clock never pops into the glaze. */

    /** Wallpaper frame (wallpaper thread, engine locks held), after the dims and WallClock. */
    private static final android.graphics.Matrix GM = new android.graphics.Matrix(), SCR = new android.graphics.Matrix();
    static void draw(Canvas c, Rect surf, Object engine) {
        if (!alive || WallClock.uPhase != 0) return;            // the unlock session has the clock
        View vw = viewRef == null ? null : viewRef.get();       // read-only peek: the view left the lock screen without a last frame
        if (vw == null || !vw.isAttachedToWindow() || !vw.isShown() || vw.getWindowVisibility() != View.VISIBLE) { die("clock view gone"); return; }
        long t1 = SystemClock.uptimeMillis();
        synchronized (LOCK) { DRAW.copyFrom(PUB); }
        if (DRAW.seq == 0 || ctx == null) return;
        float[] in = DRAW.in;
        SC.xs = in[8]; SC.fitL = in[9]; SC.fitW = in[10];
        SC.build(ctx, DRAW.dg, (int) in[0], (int) in[1], in[2], in[3], in[4], in[5], in[6], in[7], DRAW.top, DRAW.bot, DRAW.red);
        SC.matK = DRAW.matK;
        int layer = -1;
        if (DRAW.dep > 0.004f) {                                // v107: behind the subject (depth), cut like the view does
            int s0 = c.save();
            WallClock.toScreen(c, surf, engine); c.concat(DRAW.m); c.getMatrix(LM2);
            c.restoreToCount(s0);
            float mg = (DRAW.p.glowR + 16f) * 3f;
            LR.set(SC.bounds); LR.inset(-mg, -mg); LM2.mapRect(LR);
            LR.intersect(surf.left, surf.top, surf.right, surf.bottom);
            if (!LR.isEmpty()) layer = c.saveLayer(LR, null);
        }
        boolean glass = false;
        if (ClockGlass.on()) {                                     // v112: real glass - the wallpaper refracted through the digits
            int s1 = c.save();
            WallClock.toScreen(c, surf, engine); c.concat(DRAW.m); c.getMatrix(GM);
            c.restoreToCount(s1);
            android.graphics.Bitmap wb = null;
            try { wb = (android.graphics.Bitmap) de.robv.android.xposed.XposedHelpers.getObjectField(engine, "mBitmap"); } catch (Throwable ignored) {}
            float dim = (1f - Math.min(1f, WallDim.level)) * (1f - Math.min(1f, dim()));
            SC.mask = 31;
            glass = ClockGlass.draw(c, SC, GM, wb, surf, dim, DRAW.aMain);
        }
        boolean glazed = false;
        int save = c.save();
        if (!glass && !glazed) try {
            WallClock.toScreen(c, surf, engine);
            c.getMatrix(SCR);                                       // v151: the screen canvas for the shared glaze
            c.concat(DRAW.m);
            if (!Glaze.draw(c, SCR, SC, DRAW.aMain, DRAW.aRed, ctx)
                && !(DRAW.fx && FX.draw(c, SC, DRAW.p, DRAW.aMain, DRAW.aRed, DRAW.pos, 1f))) SC.draw(c, DRAW.aMain, DRAW.aRed);
        } finally { c.restoreToCount(save); }
        else c.restoreToCount(save);
        if (layer >= 0) { WallClock.cutSubject(c, surf, DRAW.dep); c.restoreToCount(layer); }
        boolean first = drawnSeq < handSeq;
        drawnSeq = DRAW.seq;
        frames++;
        if (lastDraw != 0) maxGap = Math.max(maxGap, t1 - lastDraw);
        lastDraw = t1;
        if (first) {                                            // the view can stop drawing now: make it redraw without the clock
            final java.lang.ref.WeakReference<View> r = viewRef;
            Scene.MAIN.post(new Runnable() { public void run() { View v = r == null ? null : r.get(); if (v != null) v.invalidate(); } });
        }
    }
}
