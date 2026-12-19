package com.adrien.aodwallpaper2;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.DisplayMetrics;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

/**
 * v84 on-screen clock editor (opened from the app's Lock clock section).
 * A to-scale lock screen with the real clock drawing (CosClock, same build() the lock screen uses):
 *  - drag the clock to place it (x offset, top),
 *  - right handle: stretch the width only, bottom handle: stretch the height only (the font's HGHT axis),
 *  - corner handle or pinch: scale the whole clock.
 * Values are written when you let go: aodwp_cos_clock_dx / _top (dp), _size (permille of the short side),
 * _hght (HGHT axis), _xs (width stretch, permille).
 */
final class ClockEdit extends View {
    interface Store {
        int get(String k, int d);
        boolean put(String k, int v);
        void changed(String readout);
    }

    static final String K_DX = "aodwp_cos_clock_dx", K_TOP = "aodwp_cos_clock_top", K_SIZE = "aodwp_cos_clock_size",
        K_H = "aodwp_cos_clock_hght", K_XS = "aodwp_cos_clock_xs";
    static final int D_DX = 0, D_TOP = 128, D_SIZE = CosClock.SIZE_PERMILLE, D_H = CosClock.H_LOCK, D_XS = 1000;

    private final Store st;
    private final float dp;
    private final int W, H;                    // the real screen, px
    private final CosClock cc = new CosClock();
    private final int[] dg;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private final RectF scr = new RectF(), box = new RectF();
    private final ScaleGestureDetector pinch;
    private Bitmap wall;
    private float k;                           // preview px per real px

    int dx, top, size, hght, xs;               // current values

    private static final int NONE = 0, MOVE = 1, WIDTH = 2, HEIGHT = 3, CORNER = 4;
    private int mode = NONE;
    private float downX, downY, w0, h0;
    private int dx0, top0, size0, hght0, xs0;
    private boolean pinching;

    ClockEdit(Context c, Store store) {
        super(c);
        st = store;
        dp = c.getResources().getDisplayMetrics().density;
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        W = Math.min(dm.widthPixels, dm.heightPixels);
        H = Math.max(dm.widthPixels, dm.heightPixels);
        dg = CosClock.digits(c);
        load();
        pinch = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) { pinching = true; size0 = size; return true; }
            @Override public boolean onScale(ScaleGestureDetector d) {
                size = clampI(Math.round(size * d.getScaleFactor()), 100, 700);
                invalidate(); readout();
                return true;
            }
            @Override public void onScaleEnd(ScaleGestureDetector d) { commit(); }
        });
        loadWallpaper(c);
    }

    void load() {
        dx = st.get(K_DX, D_DX); top = st.get(K_TOP, D_TOP); size = st.get(K_SIZE, D_SIZE);
        hght = st.get(K_H, D_H); xs = st.get(K_XS, D_XS);
    }

    void reset() {
        dx = D_DX; top = D_TOP; size = D_SIZE; hght = D_H; xs = D_XS;
        commit(); invalidate();
    }

    private void loadWallpaper(final Context c) {
        new Thread(new Runnable() { public void run() {
            try {
                android.graphics.drawable.Drawable d = android.app.WallpaperManager.getInstance(c).getDrawable();
                if (d == null) return;
                int tw = 360, th = Math.round(360f * H / W);
                Bitmap b = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
                Canvas cv = new Canvas(b);
                int iw = Math.max(1, d.getIntrinsicWidth()), ih = Math.max(1, d.getIntrinsicHeight());
                float sc = Math.max(tw / (float) iw, th / (float) ih);
                cv.translate((tw - iw * sc) / 2f, (th - ih * sc) / 2f);
                cv.scale(sc, sc);
                d.setBounds(0, 0, iw, ih);
                d.draw(cv);
                wall = b;
                postInvalidate();
            } catch (Throwable ignored) {}
        }}, "clockedit-wall").start();
    }

    static int clampI(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }

    private void readout() {
        st.changed("x " + (dx >= 0 ? "+" : "") + dx + "   top " + top + "   size " + size + "   height " + hght + "   width " + Math.round(xs / 10f) + "%");
    }

    private void commit() {
        boolean ok = st.put(K_DX, dx);
        ok &= st.put(K_TOP, top);
        ok &= st.put(K_SIZE, size);
        ok &= st.put(K_H, hght);
        ok &= st.put(K_XS, xs);
        if (!ok) st.changed("couldn't save: grant the permission (see the app's notes)");
        else readout();
    }

    /** Lays the real clock out on the preview, exactly like CosClock.pose() does for the lock pose. */
    private void layout() {
        float ph = getHeight() - dp * 96, pw = ph * W / H;
        if (pw > getWidth() - dp * 24) { pw = getWidth() - dp * 24; ph = pw * H / W; }
        float x0 = (getWidth() - pw) / 2f, y0 = dp * 12;
        scr.set(x0, y0, x0 + pw, y0 + ph);
        k = pw / W;
        CosClock.fitL = scr.left + 14 * dp * k;
        CosClock.fitW = Math.max(0f, pw - 28 * dp * k);
        float s = W * size / 1000f * k;
        int w = Math.max(1, Math.min(1000, Math.round(st.get("aodwp_cos_clock_wght", 560) / 10f) * 10));
        int h = Math.max(1, Math.min(1000, Math.round(hght / 5f) * 5));
        cc.xs = Math.max(0.3f, Math.min(3f, xs / 1000f));
        cc.build(getContext(), dg, w, h, s, st.get("aodwp_cos_clock_dot", 1) == 1 ? 1f : 0f,
            scr.left + (W / 2f + dx * dp) * k, 0.5f, scr.top + top * dp * k,
            st.get("aodwp_cos_clock_track", 0) / 1000f,
            digits()[0], digits()[1], accent());
        box.set(cc.bounds);
    }

    private int[] digits() {
        int m = st.get("aodwp_cos_clock_main", -1);
        if (st.get("aodwp_cos_clock_main_wp", 0) == 1) { try { return Tone.digits(getContext()); } catch (Throwable ignored) {} }
        return m == -1 ? new int[]{st.get("aodwp_cos_clock_color", 0xFFF4F4F6), st.get("aodwp_cos_clock_color2", 0xFFB4B8C1)} : Tone.pair(m);
    }

    private int accent() {
        int a = st.get("aodwp_cos_clock_accent", CosClock.RED);
        if (st.get("aodwp_cos_clock_accent_wp", 0) == 1) {
            try { a = Tone.accent(getContext()); } catch (Throwable ignored) {}   // the module app has no Xposed classes
        }
        return a;
    }

    private String fail;
    @Override protected void onDraw(Canvas c) {
        try { layout(); } catch (Throwable t) { fail = t.toString(); st.changed("editor error: " + t); return; }
        float r = dp * 22;
        // screen
        clip.reset(); clip.addRoundRect(scr, r, r, Path.Direction.CW);
        int save = c.save();
        c.clipPath(clip);
        if (wall != null) {
            Matrix m = new Matrix();
            m.setRectToRect(new RectF(0, 0, wall.getWidth(), wall.getHeight()), scr, Matrix.ScaleToFit.FILL);
            c.drawBitmap(wall, m, null);
            c.drawColor(0x55000000);
        } else {
            p.setShader(new LinearGradient(0, scr.top, 0, scr.bottom, new int[]{0xFF12574D, 0xFF0B3534, 0xFF040F0F}, null, Shader.TileMode.CLAMP));
            c.drawRect(scr, p); p.setShader(null);
        }
        // fingerprint spot, so you can see what the clock must not touch
        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(dp * 1.5f); p.setColor(0x55FFFFFF);
        c.drawCircle(scr.centerX(), scr.top + scr.height() * 0.855f, scr.width() * 0.085f, p);
        // centre guide
        boolean centred = dx == 0;
        p.setColor(centred ? 0xFF2BD9A0 : 0x33FFFFFF); p.setStrokeWidth(dp);
        p.setPathEffect(new DashPathEffect(new float[]{dp * 5, dp * 5}, 0));
        c.drawLine(scr.centerX(), scr.top, scr.centerX(), scr.bottom, p);
        p.setPathEffect(null);
        cc.draw(c, 1f);
        c.restoreToCount(save);
        // frame
        p.setColor(0x66FFFFFF); p.setStrokeWidth(dp * 2);
        c.drawRoundRect(scr, r, r, p);
        // selection box + handles
        RectF b = new RectF(box); b.inset(-dp * 8, -dp * 8);
        p.setColor(0xFF2BD9A0); p.setStrokeWidth(dp * 1.5f);
        p.setPathEffect(new DashPathEffect(new float[]{dp * 6, dp * 4}, 0));
        c.drawRect(b, p);
        p.setPathEffect(null);
        p.setStyle(Paint.Style.FILL);
        handle(c, b.right, b.centerY());
        handle(c, b.centerX(), b.bottom);
        handle(c, b.right, b.bottom);
    }

    private void handle(Canvas c, float x, float y) {
        p.setColor(0xFF0E0F12); c.drawCircle(x, y, dp * 11, p);
        p.setColor(0xFF2BD9A0); c.drawCircle(x, y, dp * 8, p);
    }

    private boolean near(float x, float y, float hx, float hy) {
        float r = dp * 30;
        return (x - hx) * (x - hx) + (y - hy) * (y - hy) <= r * r;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        pinch.onTouchEvent(e);
        if (pinch.isInProgress()) { mode = NONE; return true; }
        if (pinching) { if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) pinching = false; return true; }
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                RectF b = new RectF(box); b.inset(-dp * 8, -dp * 8);
                mode = NONE;
                if (near(x, y, b.right, b.bottom)) mode = CORNER;
                else if (near(x, y, b.right, b.centerY())) mode = WIDTH;
                else if (near(x, y, b.centerX(), b.bottom)) mode = HEIGHT;
                else if (b.contains(x, y)) mode = MOVE;
                downX = x; downY = y; w0 = Math.max(1f, box.width()); h0 = Math.max(1f, box.height());
                dx0 = dx; top0 = top; size0 = size; hght0 = hght; xs0 = xs;
                if (mode != NONE) getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                float ddx = x - downX, ddy = y - downY;
                if (mode == MOVE) {
                    dx = clampI(Math.round(dx0 + ddx / (k * dp)), -300, 300);
                    if (Math.abs(dx) < 6) dx = 0;                             // snap to the centre
                    top = clampI(Math.round(top0 + ddy / (k * dp)), 0, Math.round(H / dp) - 80);
                } else if (mode == WIDTH) {
                    xs = clampI(Math.round(xs0 * (w0 + 2f * ddx) / w0), 400, 2500);
                } else if (mode == HEIGHT) {
                    float em = CosClock.em(hght0) * (h0 + ddy) / h0;
                    hght = clampI(Math.round(50f + (em - 0.915f) / 0.00325f), 60, 1000);
                } else if (mode == CORNER) {
                    float f = 1f + (2f * ddx / w0 + ddy / h0) / 2f;
                    size = clampI(Math.round(size0 * Math.max(0.2f, f)), 100, 700);
                }
                if (mode != NONE) { invalidate(); readout(); }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (mode != NONE) commit();
                mode = NONE;
                return true;
        }
        return true;
    }
}
