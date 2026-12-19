package com.adrien.aodwallpaper2;

import android.view.Choreographer;
import android.view.Display;
import android.view.View;

/**
 * v88 frame pacing. Animations step on the vsync timestamp of the frame being drawn, not on the wall clock read
 * inside onDraw: uptimeMillis() has 1 ms steps (8 / 9 / 8 ms at 120 Hz = 12 % speed jitter) and also moves with
 * however late the draw started. The step is then snapped to whole refresh periods, so motion advances by exactly
 * one period per frame and by a clean multiple when a frame is dropped.
 */
final class Frame {
    /** Vsync stamp of the latest frame, recorded by a frame callback (they run before the draw of the same frame). */
    static volatile long last;
    /** Vsync time of the frame being drawn, in ns on the uptimeMillis clock (System.nanoTime() if no stamp is fresh). */
    static long nanos() {
        long l = last, now = System.nanoTime();
        return l != 0 && now - l < 30000000L && now >= l ? l : now;
    }
    /** Redraws v on the next vsync and records that vsync's time first. Use instead of postInvalidateOnAnimation(). */
    static final class Driver implements Choreographer.FrameCallback {
        final View v; boolean posted;
        Driver(View v) { this.v = v; }
        void next() { if (posted) return; posted = true; try { Choreographer.getInstance().postFrameCallback(this); } catch (Throwable t) { posted = false; v.postInvalidateOnAnimation(); } }
        @Override public void doFrame(long ns) { posted = false; last = ns; v.invalidate(); }
    }

    static float per = 1f / 120f; static long perAt;
    /** Current refresh period in seconds, re-read once a second (LTPO panels switch modes). */
    static float period(View v) {
        long now = System.nanoTime();
        if (now - perAt > 1000000000L) {
            perAt = now;
            try { Display d = v.getDisplay(); float hz = d == null ? 0f : d.getRefreshRate(); if (hz >= 20f && hz <= 240f) per = 1f / hz; } catch (Throwable ignored) {}
        }
        return per;
    }

    /** Seconds between two vsyncs, snapped to n periods when within a quarter period of that; clamped for pauses. */
    static float dt(long prevNs, long nowNs, float period) {
        if (prevNs == 0 || nowNs <= prevNs) return period;
        float raw = (nowNs - prevNs) / 1e9f;
        if (raw > 0.25f) return period;              // coming back from a pause: one clean step, no jump
        int n = Math.round(raw / period);
        if (n >= 1 && Math.abs(raw - n * period) < period * 0.25f) raw = n * period;
        return Math.min(raw, 0.05f);
    }
}
