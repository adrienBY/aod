package com.adrien.aodwallpaper2;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * ColorOS 16/17 folders on the Nothing launcher.
 * Tapping a folder no longer opens Nothing's panel: a full-screen frosted overlay (own view in the DragLayer) shows
 * the big centred title and a 3-column grid of large icons (real launcher BubbleTextViews, so icon theming,
 * dots, click handling and the app-launch transition stay stock). Open/close are springs (OPPO COUI bounce/response):
 * items fly from the folder preview to the grid, wallpaper blur ramps in, workspace + dock fade and shrink to 0.92.
 * Long-press on an item hands over to Nothing's own folder (drag, rename, shortcuts).
 * Values: OplusFolderAnimationManager (open trans bounce .15 / response .45, close .10-.16 / .40, icon alpha .30,
 * header .40/.15, text delay 50%), WallpaperUtil.getLauncherContentAnimWithGaussian (workspace alpha 300 ms,
 * scale 0.92 = AnimationConstant.getMinWpScaleForFolderAnim), oplus_user_folder_icon_normalized.xml + dimens
 * (folder_padding_top 115.66dp, folder_title_height 48dp, folder_name_text_size 24sp, folder_content_wrapper_margin_top 14dp,
 * folder_pageview_padding_top 15dp, page margin LR 30dp, numFolderColumns 3 / numFolderRows 4,
 * folder_page_indicator_margin_bottom 80dp, dots #ffffff / #4dffffff).
 * Keys (Settings.Global): aodwp_cos_folders (1), _fblur (dp 50), _fscrim (alpha 77), _fcols (3), _frows (4),
 * _ficon (dp, 0 = 52% of cell), _frow (cell h % of w, 105), _fresp (ms 450), _fbounce (15), _fcresp (400),
 * _fcbounce (13), _fbgresp (400), _fws (1 fade/scale home), _fwscale (92), _fhwl (1 hw layers), _flp (1 long-press handoff).
 */
final class CosFolder {
    static int g(String k, int d) { return Lucent.g(k, d); }
    static boolean on() { return g("aodwp_cos_folders", 1) == 1; }

    /** True while home glass must follow its ancestors' alpha (HyperGlass reads it). */
    static volatile boolean FADING;
    static volatile boolean BYPASS;
    static Panel cur, last;
    static Field fInfo, fIcon, fRank, fTitle, fContainer, fContents, fIconSize, fNormal;
    static Method mContents, sApply, sIconBounds;
    static Class<?> sApplyCls, sApplyItem, sBoundsCls;
    static Object NORMAL;
    static final WeakHashMap<View, Rect> PLATES = new WeakHashMap<>();
    static Object backCb;

    // ---------- reflection helpers (open/close time only, never per frame) ----------
    static Field field(Class<?> c, String n) {
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            try { Field f = k.getDeclaredField(n); f.setAccessible(true); return f; } catch (Throwable ignored) {}
        }
        return null;
    }
    static Method method(Class<?> c, String n, Class<?>... ps) {
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            try { Method m = k.getDeclaredMethod(n, ps); m.setAccessible(true); return m; } catch (Throwable ignored) {}
        }
        return null;
    }
    static Object call(Object o, String n) {
        if (o == null) return null;
        try { Method m = method(o.getClass(), n); return m == null ? null : m.invoke(o); } catch (Throwable t) { return null; }
    }
    static Activity activity(Context c) {
        for (int i = 0; i < 8 && c != null; i++) {
            if (c instanceof Activity) return (Activity) c;
            if (!(c instanceof ContextWrapper)) return null;
            c = ((ContextWrapper) c).getBaseContext();
        }
        return null;
    }
    static float clamp01(float v) { return v < 0f ? 0f : (v > 1f ? 1f : v); }

    /** HyperGlass reports where a folder icon's frosted plate is drawn (view-local bounds). */
    static void notePlate(View v, Rect b) {
        if (v == null || b == null || b.isEmpty()) return;
        try {
            String n = v.getClass().getName();
            if (n.endsWith(".Folder") || n.contains("FolderPagedView")) return;
            Rect r = PLATES.get(v);
            if (r == null) { r = new Rect(); PLATES.put(v, r); }
            r.set(b);
        } catch (Throwable ignored) {}
    }

    static void resetFx() {
        try {
            if (Fx.folderOpen) { Fx.folderOpen = false; Context c = Fx.ctx(); if (c != null) Fx.push(c); }
        } catch (Throwable ignored) {}
    }

    // ---------- hooks ----------
    static void install(ClassLoader cl) {
        try {
            Class<?> folder = XposedHelpers.findClassIfExists("com.android.launcher3.folder.Folder", cl);
            if (folder == null) { Hook.log("cosf: no Folder"); return; }
            fInfo = field(folder, "mInfo");
            fIcon = field(folder, "mFolderIcon");
            XC_MethodHook open = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (BYPASS) return;
                    try {
                        if (!(p.method instanceof Method) || ((Method) p.method).getReturnType() != void.class) return;
                        if (on() && open(p.thisObject)) p.setResult(null);
                    }
                    catch (Throwable t) { Hook.log("cosf open: " + t); }
                }
            };
            prio(open, 40); // after Fx (50): it still pushes the wallpaper zoom-in; we reset it on close
            int n = XposedBridge.hookAllMethods(folder, "animateOpen", open).size();

            Class<?> la = XposedHelpers.findClassIfExists("com.android.launcher3.Launcher", cl);
            int m = 0;
            if (la != null) {
                m += XposedBridge.hookAllMethods(la, "onNewIntent", new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            Panel c = cur;
                            if (c != null && c.act == p.thisObject && c.showing && !c.closing) { c.close(true); p.setResult(null); }
                        } catch (Throwable t) { Hook.log("cosf home: " + t); }
                    }
                }).size();
                XC_MethodHook gone = new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Panel c = cur;
                            if (c != null && c.act == p.thisObject) c.closeNow(true);
                            if (last != null && last.act == p.thisObject && "onDestroy".equals(p.method.getName())) last = null;
                        } catch (Throwable t) { Hook.log("cosf stop: " + t); }
                    }
                };
                m += XposedBridge.hookAllMethods(la, "onResume", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Panel c = cur;
                            if (c != null && c.act == p.thisObject && c.showing) c.hold(700);
                        } catch (Throwable t) { Hook.log("cosf resume: " + t); }
                    }
                }).size();
                m += XposedBridge.hookAllMethods(la, "onStop", gone).size();
                m += XposedBridge.hookAllMethods(la, "onDestroy", gone).size();
                try {
                    Class<?> ls = XposedHelpers.findClassIfExists("com.android.launcher3.LauncherState", cl);
                    fNormal = ls == null ? null : field(ls, "NORMAL");
                    NORMAL = fNormal == null ? null : fNormal.get(null);
                } catch (Throwable ignored) {}
                if (NORMAL != null) m += XposedBridge.hookAllMethods(la, "onStateSetStart", new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Panel c = cur;
                            if (c != null && c.act == p.thisObject && p.args.length > 0 && p.args[0] != NORMAL) c.handover();   // v90: no snap mid-gesture
                        } catch (Throwable t) { Hook.log("cosf state: " + t); }
                    }
                }).size();
                XC_MethodHook back = new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            Panel c = cur;
                            if (c != null && c.act == p.thisObject && c.showing && !c.closing) { c.close(true); p.setResult(null); }
                        } catch (Throwable t) { Hook.log("cosf back: " + t); }
                    }
                };
                m += XposedBridge.hookAllMethods(la, "onBackPressed", back).size();
                m += XposedBridge.hookAllMethods(Activity.class, "onBackPressed", back).size();
            }
            Hook.log("cosf hooks open=" + n + " launcher=" + m);
        } catch (Throwable t) { Hook.log("cosf install: " + t); }
    }

    static void prio(XC_MethodHook h, int v) {
        try { Field f = Class.forName("de.robv.android.xposed.callbacks.XCallback").getField("priority"); f.setAccessible(true); f.setInt(h, v); }
        catch (Throwable t) { Hook.log("cosf prio: " + t); }
    }

    @SuppressWarnings("unchecked")
    static ArrayList<Object> contents(Object info) {
        Object l = null;
        try {
            if (mContents == null && fContents == null) {
                mContents = method(info.getClass(), "getContents");
                if (mContents == null) fContents = field(info.getClass(), "contents");
            }
            l = mContents != null ? mContents.invoke(info) : (fContents != null ? fContents.get(info) : null);
        } catch (Throwable t) { Hook.log("cosf contents: " + t); }
        if (!(l instanceof List)) return null;
        ArrayList<Object> out = new ArrayList<>((List<Object>) l);
        if (!out.isEmpty()) {
            if (fRank == null) fRank = field(out.get(0).getClass(), "rank");
            if (fRank != null) Collections.sort(out, new Comparator<Object>() {
                @Override public int compare(Object a, Object b) {
                    try { return Integer.compare(fRank.getInt(a), fRank.getInt(b)); } catch (Throwable t) { return 0; }
                }
            });
        }
        return out;
    }

    static boolean dragging(Activity a) {
        Object dc = call(a, "getDragController");
        Object r = call(dc, "isDragging");
        return r instanceof Boolean && (Boolean) r;
    }

    static boolean open(Object folder) throws Throwable {
        if (!(folder instanceof View) || fInfo == null || fIcon == null) return false;
        View fv = (View) folder;
        Activity act = activity(fv.getContext());
        if (act == null) return false;
        Object info = fInfo.get(folder);
        Object io = fIcon.get(folder);
        if (info == null || !(io instanceof View)) return false;
        View icon = (View) io;
        if (!icon.isAttachedToWindow() || icon.getWidth() <= 0 || icon.getVisibility() != View.VISIBLE) return false;
        if (fContainer == null) fContainer = field(info.getClass(), "container");
        int container = fContainer == null ? -100 : fContainer.getInt(info);
        if (container != -100 && container != -101) return false; // workspace / hotseat only
        if (dragging(act)) return false;
        Object st = call(call(act, "getStateManager"), "getState");
        if (NORMAL != null && st != null && st != NORMAL) return false;   // edit mode etc.: stock folder
        Object dlo = call(act, "getDragLayer");
        if (!(dlo instanceof ViewGroup)) return false;
        ViewGroup dl = (ViewGroup) dlo;
        if (dl.getWidth() <= 0) return false;
        Panel c = cur;
        if (c != null && c.folder() == folder && c.showing && c.closing) { c.reopen(); return true; }
        if (c != null && c.showing) return true; // already open: swallow
        if (c != null) c.closeNow(true);
        ArrayList<Object> items = contents(info);
        if (items == null || items.isEmpty()) return false;
        if (fTitle == null) fTitle = field(info.getClass(), "title");
        Object t = fTitle == null ? null : fTitle.get(info);
        Panel p = last;
        if (p == null || p.act != act || p.dl != dl || p.folder() != folder) p = new Panel(act, dl, folder);
        last = p;
        if (!p.show(icon, items, t == null ? "" : t.toString())) { Hook.log("cosf: show failed, stock folder"); return false; }
        return true;
    }

    static Object backCallback() {
        if (backCb == null && Build.VERSION.SDK_INT >= 33) {
            backCb = new android.window.OnBackInvokedCallback() {
                @Override public void onBackInvoked() {
                    try { Panel c = cur; if (c != null) c.close(true); } catch (Throwable t) { Hook.log("cosf back cb: " + t); }
                }
            };
        }
        return backCb;
    }

    // ---------- spring (COUI bounce/response: damping = 1 - bounce, stiffness = (2pi/response)^2) ----------
    static final class Spring {
        float x, v, to, k = 200f, c = 28f;
        boolean rest = true;
        void cfg(float resp, float bounce) {
            float w = (float) (2 * Math.PI / Math.max(0.05f, resp));
            k = w * w; c = 2f * Math.max(0.05f, 1f - bounce) * w;
        }
        void go(float t) { if (to != t || !rest) { to = t; rest = false; } }
        void snap(float t) { x = to = t; v = 0; rest = true; }
        boolean step(float dt) {
            if (rest) return false;
            int n = (int) Math.ceil(dt / 0.004f);
            if (n < 1) n = 1; else if (n > 64) n = 64;
            float h = dt / n;
            for (int i = 0; i < n; i++) { float a = -k * (x - to) - c * v; v += a * h; x += v * h; }
            if (Math.abs(x - to) < 0.0015f && Math.abs(v) < 0.02f) { x = to; v = 0; rest = true; }
            return true;
        }
    }

    // ---------- views ----------
    /** Full-screen live blur of the wallpaper (SurfaceFlinger) + scrim; radius and alpha follow the panel progress. */
    static final class Bg extends View {
        Drawable blur; Object vri;
        int r = -1, a = -1, maxR, scrim;
        final Paint fp = new Paint();
        // v65: blur the wallpaper BEHIND the launcher window (SurfaceControl background blur, as Launcher3's DepthController),
        // instead of a BackgroundBlurDrawable: that one is a hole in the window that erased the home screen under it.
        static Method mGetSc, mSetBbr; static boolean bbrBroken;
        android.view.SurfaceControl sc; int scR = -1;
        static android.view.SurfaceControl.Transaction TX;           // reused (UI thread only); apply() clears it
        static final Object[] ARGS = new Object[2];
        static final Integer[] INTS = new Integer[600];
        static { for (int i = 0; i < INTS.length; i++) INTS[i] = i; }
        Bg(Context c) { super(c); }
        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            r = -1; a = -1; scR = -1; sc = null;
        }
        @Override protected void onDetachedFromWindow() { winBlur(0); super.onDetachedFromWindow(); }
        boolean winBlur(int px) {
            if (bbrBroken) return false;
            if (px == scR && sc != null) return true;
            try {
                if (sc == null) {
                    Object v = HyperGlass.vriOf(this);
                    if (v == null) return false;
                    if (mGetSc == null) mGetSc = v.getClass().getMethod("getSurfaceControl");
                    sc = (android.view.SurfaceControl) mGetSc.invoke(v);
                }
                if (sc == null || !sc.isValid()) { sc = null; return false; }
                if (mSetBbr == null) mSetBbr = android.view.SurfaceControl.Transaction.class.getMethod("setBackgroundBlurRadius", android.view.SurfaceControl.class, int.class);
                if (TX == null) TX = new android.view.SurfaceControl.Transaction();
                ARGS[0] = sc; ARGS[1] = px >= 0 && px < INTS.length ? INTS[px] : Integer.valueOf(px);
                mSetBbr.invoke(TX, ARGS);
                ARGS[0] = null;
                TX.apply();
                scR = px;
                return true;
            } catch (Throwable t) { bbrBroken = true; Hook.log("cosf winblur: " + t); return false; }
        }
        /** Window blur back to 0 right now (every exit path of the panel). */
        void off() {
            try { r = -1; a = -1; if (scR != 0) winBlur(0); } catch (Throwable ignored) {}
        }
        void set(float p) {
            int nr = Math.round(p * maxR), na = Math.round(p * 255);
            if (nr != r || na != a) { r = nr; a = na; if (Lucent.live()) winBlur(nr); invalidate(); }
        }
        @Override protected void onDraw(Canvas c) {
            if (a <= 0) return;
            if (Lucent.live() && !bbrBroken && sc != null) {
                fp.setColor((scrim & 0xffffff) | (((scrim >>> 24) * a / 255) << 24));
                c.drawRect(0, 0, getWidth(), getHeight(), fp);
                return;
            }
            fp.setColor(Color.argb(0xe6 * a / 255, 0x16, 0x16, 0x18));
            c.drawRect(0, 0, getWidth(), getHeight(), fp);
        }
    }

    static final class Dots extends View {
        int n, sel; final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG); float d, gap;
        Dots(Context c) { super(c); }
        void set(int n, int sel) { if (n != this.n || sel != this.sel) { this.n = n; this.sel = sel; invalidate(); } }
        @Override protected void onDraw(Canvas c) {
            if (n <= 1) return;
            float tot = n * d + (n - 1) * gap, x = (getWidth() - tot) / 2f, cy = getHeight() / 2f;
            for (int i = 0; i < n; i++) {
                p.setColor(i == sel ? 0xffffffff : 0x4dffffff);
                c.drawCircle(x + i * (d + gap) + d / 2f, cy, d / 2f, p);
            }
        }
    }

    /** Fallback item when the launcher's folder_application layout can't be used. */
    static final class IconView extends View {
        Drawable icon; String label = ""; CharSequence shown = "";
        final TextPaint tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        int iconPx, top, la = 255;
        IconView(Context c) { super(c); }
        @Override protected void onMeasure(int w, int h) {
            int ww = MeasureSpec.getSize(w);
            setMeasuredDimension(ww, top + iconPx + Math.round(tp.getTextSize() * 2.4f));
            shown = TextUtils.ellipsize(label, tp, ww - tp.getTextSize(), TextUtils.TruncateAt.END);
        }
        @Override protected void onDraw(Canvas c) {
            int l = (getWidth() - iconPx) / 2;
            if (icon != null) { icon.setBounds(l, top, l + iconPx, top + iconPx); icon.draw(c); }
            if (la > 0) {
                tp.setColor((la << 24) | 0xffffff);
                float tw = tp.measureText(shown, 0, shown.length());
                c.drawText(shown, 0, shown.length(), (getWidth() - tw) / 2f, top + iconPx + tp.getTextSize() * 1.45f, tp);
            }
        }
    }

    static final class Cell extends ViewGroup {
        View item; TextView label; IconView fb; Object info;
        int lx, ly, ta = -1; float iconTop;
        Cell(Context c) { super(c); setClipChildren(false); }
        @Override protected void onMeasure(int w, int h) {
            int ww = MeasureSpec.getSize(w), hh = MeasureSpec.getSize(h);
            setMeasuredDimension(ww, hh);
            if (item != null) item.measure(MeasureSpec.makeMeasureSpec(ww, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(hh, MeasureSpec.AT_MOST));
        }
        @Override protected void onLayout(boolean ch, int l, int t, int r, int b) {
            if (item != null) item.layout(0, 0, item.getMeasuredWidth(), item.getMeasuredHeight());
        }
        void text(float a) {
            int s = Math.round(a * 16f);
            if (s == ta) return;
            ta = s;
            int al = s * 255 / 16;
            if (label != null) label.setTextColor((al << 24) | 0xffffff);
            else if (fb != null) { fb.la = al; fb.invalidate(); }
        }
    }

    static final class Pager extends ViewGroup {
        int cw, ch;
        Pager(Context c) { super(c); setClipChildren(false); }
        @Override protected void onMeasure(int w, int h) {
            setMeasuredDimension(MeasureSpec.getSize(w), MeasureSpec.getSize(h));
            int ws = MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY), hs = MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY);
            for (int i = 0; i < getChildCount(); i++) getChildAt(i).measure(ws, hs);
        }
        @Override protected void onLayout(boolean c, int l, int t, int r, int b) {
            for (int i = 0; i < getChildCount(); i++) {
                View v = getChildAt(i);
                if (v instanceof Cell) { Cell k = (Cell) v; k.layout(k.lx, k.ly, k.lx + cw, k.ly + ch); }
            }
        }
    }

    static final View.OnLongClickListener LONG = new View.OnLongClickListener() {
        @Override public boolean onLongClick(View v) {
            try {
                Panel p = cur;
                if (p != null && p.showing && !p.closing && g("aodwp_cos_flp", 1) == 1) { p.handoff(); return true; }
            } catch (Throwable t) { Hook.log("cosf long: " + t); }
            return false;
        }
    };

    // ---------- the panel ----------
    static final class Panel extends ViewGroup {
        final Activity act; final ViewGroup dl; final WeakReference<Object> folderRef;
        final float den;
        View icon;
        final Bg bg; final Pager pager; final TextView title; final Dots dots;
        final ArrayList<Object> items = new ArrayList<>();
        Cell[] cells = new Cell[0]; int count;
        float[] sx = new float[0], sy = new float[0], ss = new float[0], ex = new float[0], ey = new float[0];
        boolean[] pv = new boolean[0];
        int cols, rows, per, pages, page, iconPx, W, H, layoutId = -1;
        float cellW, cellH, gridL, gridT, titleY, wsScale, durScale = 1f;
        final RectF plate = new RectF();
        final Spring sBg = new Spring(), sIt = new Spring(), sFa = new Spring(), sPg = new Spring();
        boolean showing, closing, running, needStart, backReg, hwl, handed;
        long lastNs;
        final View[] wv = new View[4]; final float[][] ws = new float[4][5]; final int[] wl = new int[4]; final boolean[] wp = new boolean[4];
        int wn; float iconA0 = 1f, lastFi = -1f, lastP = -1f;
        // Nothing BIG 2x2 folder: the real tiles of its 3x3 preview (null/false for classic folders)
        boolean isBig, moreOk; float mx, my, mz;                       // mx/my/mz: "more" button centre + size (or plate centre)
        View[] rv = new View[0]; float[] ra = new float[0], bx = new float[0], by = new float[0], bz = new float[0];
        boolean[] rok = new boolean[0], rhid = new boolean[0];       // rok: item i maps to a real tile; rhid: that tile is hidden now
        final int[] loc = new int[2], loc2 = new int[2];
        Drawable[] glass = new Drawable[64]; int glassN;
        View.OnClickListener click;
        float downX, downY, baseScroll; boolean drag, tap; int slop; VelocityTracker vt;
        final Rect tmp = new Rect();
        int fixTries;
        long holdNs;                                  // keep the home fade/scale asserted until this frame time (launcher return anim fights it)
        final Runnable relayout = new Runnable() { @Override public void run() { requestLayout(); } };

        final Choreographer.FrameCallback frame = new Choreographer.FrameCallback() {
            @Override public void doFrame(long now) {
                try { onFrame(now); } catch (Throwable t) { Hook.log("cosf frame: " + t); closeNow(true); }
            }
        };

        Panel(Activity a, ViewGroup dl, Object folder) {
            super(a);
            act = a; this.dl = dl; folderRef = new WeakReference<>(folder);
            den = a.getResources().getDisplayMetrics().density;
            setClipChildren(false); setClipToPadding(false);
            bg = new Bg(a); addView(bg);
            pager = new Pager(a); addView(pager);
            title = new TextView(a);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f);           // folder_name_text_size
            title.setTextColor(0xffffffff);                               // oplus_launcher_mainmenu_default_text_color
            title.setSingleLine(true); title.setEllipsize(TextUtils.TruncateAt.END);
            title.setGravity(android.view.Gravity.CENTER);
            title.setMaxWidth(Math.round(dp(228)));                        // folder_name_width
            addView(title);
            dots = new Dots(a); dots.d = dp(6); dots.gap = dp(5);          // folder_page_indicator_item_width / spacing
            addView(dots);
            slop = ViewConfiguration.get(a).getScaledTouchSlop();
        }

        Object folder() { return folderRef.get(); }
        float dp(float v) { return v * den; }

        @Override public void setLayoutParams(ViewGroup.LayoutParams lp) {
            // InsettableFrameLayout pushes system insets into child margins: the panel is full screen.
            if (lp instanceof MarginLayoutParams) {
                MarginLayoutParams m = (MarginLayoutParams) lp;
                m.leftMargin = m.topMargin = m.rightMargin = m.bottomMargin = 0;
                try { Field f = field(lp.getClass(), "ignoreInsets"); if (f != null) f.setBoolean(lp, true); } catch (Throwable ignored) {}
            }
            super.setLayoutParams(lp);
        }

        void metrics(int w, int h) {
            W = w; H = h;
            cols = Math.max(2, Math.min(6, g("aodwp_cos_fcols", 3)));    // device_profiles numFolderColumns
            rows = Math.max(2, Math.min(8, g("aodwp_cos_frows", 4)));    // numFolderRows
            per = cols * rows;
            float side = dp(30);                                          // oplusFolderPageMarginLRDp
            cellW = (w - 2 * side) / cols;
            int ic = g("aodwp_cos_ficon", 0);
            iconPx = Math.round(ic > 0 ? dp(ic) : Math.min(cellW * 0.52f, dp(72)));
            cellH = Math.max(cellW * g("aodwp_cos_frow", 105) / 100f, iconPx + dp(7 + 32 + 6));
            titleY = dp(115.66f + 24f);                                   // folder_padding_top + title_height/2
            gridL = side;
            gridT = dp(115.66f + 48f + 14f + 15f);                        // + wrapper margin + pageview padding
            float maxH = h - dp(80 + 28) - gridT;                         // keep clear of the page dots
            if (rows * cellH > maxH && maxH > 0) cellH = Math.max(iconPx + dp(30), maxH / rows);
        }

        View.OnClickListener clickListener() {
            if (click != null) return click;
            try {
                Method m = method(act.getClass(), "getItemOnClickListener");
                Object l = m == null ? null : m.invoke(act);
                if (l instanceof View.OnClickListener) return click = (View.OnClickListener) l;
            } catch (Throwable ignored) {}
            try {
                Class<?> c = act.getClassLoader().loadClass("com.android.launcher3.touch.ItemClickHandler");
                Object l = c.getField("INSTANCE").get(null);
                if (l instanceof View.OnClickListener) return click = (View.OnClickListener) l;
            } catch (Throwable t) { Hook.log("cosf click: " + t); }
            return null;
        }

        static Method findApply(Class<?> c, Object item) {
            if (sApply != null && sApplyCls == c && sApplyItem == item.getClass()) return sApply;
            Method m = findApply0(c, item);
            if (m != null) { sApply = m; sApplyCls = c; sApplyItem = item.getClass(); }
            return m;
        }
        static Method findApply0(Class<?> c, Object item) {
            for (String n : new String[]{"applyFromWorkspaceItem", "applyFromItemInfoWithIcon"}) {
                for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
                    for (Method m : k.getDeclaredMethods()) {
                        if (m.getName().equals(n) && m.getParameterTypes().length == 1 && m.getParameterTypes()[0].isInstance(item)) {
                            m.setAccessible(true); return m;
                        }
                    }
                }
            }
            return null;
        }

        /** Undo a stock FloatingIconView hide (setIconVisible(false)) left on a reused cell icon. */
        static void showIcon(View v) {
            try {
                if (v == null || HyperIcons.fVis == null || !HyperIcons.fVis.getDeclaringClass().isInstance(v)) return;
                if (HyperIcons.fVis.getBoolean(v)) return;
                if (HyperIcons.mSetProps != null) HyperIcons.mSetProps.invoke(null, v, Boolean.TRUE);
                else v.getClass().getMethod("setIconVisible", boolean.class).invoke(v, Boolean.TRUE);
                v.invalidate();
            } catch (Throwable ignored) {}
        }

        /** Real launcher icon (folder_application BubbleTextView): theming, dots, click + launch transition stay stock. */
        boolean bindItem(Cell c, Object item) {
            c.info = item;
            if (c.label != null) {
                try {
                    Method ap = findApply(c.label.getClass(), item);
                    if (ap != null) {
                        if (fIconSize != null) fIconSize.setInt(c.label, iconPx);
                        ap.invoke(c.label, item);
                        c.ta = -1;
                        return true;
                    }
                } catch (Throwable t) { Hook.log("cosf apply: " + t); }
            }
            try {
                if (layoutId == -1) layoutId = act.getResources().getIdentifier("folder_application", "layout", act.getPackageName());
                if (layoutId > 0) {
                    View v = LayoutInflater.from(act).inflate(layoutId, c, false);
                    if (v instanceof TextView) {
                        Method ap = findApply(v.getClass(), item);
                        if (ap != null) {
                            if (fIconSize == null) fIconSize = field(v.getClass(), "mIconSize");
                            if (fIconSize != null) fIconSize.setInt(v, iconPx);
                            ap.invoke(v, item);
                            TextView tv = (TextView) v;
                            View.OnClickListener cl = clickListener();
                            if (cl != null) v.setOnClickListener(cl);
                            v.setOnLongClickListener(LONG);
                            if (c.item != null) c.removeView(c.item);
                            c.item = v; c.label = tv; c.fb = null; c.ta = -1;
                            c.addView(v);
                            return true;
                        }
                    }
                }
            } catch (Throwable t) { Hook.log("cosf inflate: " + t); }
            // fallback: own icon view (launches through the same click handler)
            IconView f = c.fb != null ? c.fb : new IconView(act);
            f.iconPx = iconPx; f.top = Math.round(dp(7));
            f.tp.setTextSize(dp(12));
            Object t = null;
            try { Field ft = field(item.getClass(), "title"); t = ft == null ? null : ft.get(item); } catch (Throwable ignored) {}
            f.label = t == null ? "" : t.toString();
            f.icon = null;
            try {
                Method ni = method(item.getClass(), "newIcon", Context.class);
                Object d = ni == null ? null : ni.invoke(item, act);
                if (d instanceof Drawable) { f.icon = (Drawable) d; f.icon.setCallback(f); }
            } catch (Throwable ignored) {}
            f.setTag(item);
            View.OnClickListener cl = clickListener();
            if (cl != null) f.setOnClickListener(cl);
            f.setOnLongClickListener(LONG);
            if (c.item != f) { if (c.item != null) c.removeView(c.item); c.item = f; c.label = null; c.fb = f; c.addView(f); }
            c.ta = -1;
            return true;
        }

        boolean sameItems(List<Object> n) {
            if (n.size() != items.size()) return false;
            for (int i = 0; i < n.size(); i++) if (n.get(i) != items.get(i)) return false;
            return true;
        }

        void bind(ArrayList<Object> list) {
            boolean same = sameItems(list) && cells.length == list.size();
            items.clear(); items.addAll(list);
            count = list.size();
            if (!same) {
                pager.removeAllViews();
                Cell[] old = cells;
                cells = new Cell[count];
                for (int i = 0; i < count; i++) {
                    Cell c = i < old.length && old[i] != null ? old[i] : new Cell(act);
                    cells[i] = c;
                    pager.addView(c);
                }
                sx = new float[count]; sy = new float[count]; ss = new float[count];
                ex = new float[count]; ey = new float[count]; pv = new boolean[count];
                rv = new View[count]; ra = new float[count]; bx = new float[count]; by = new float[count]; bz = new float[count];
                rok = new boolean[count]; rhid = new boolean[count];
            }
            for (int i = 0; i < count; i++) {
                bindItem(cells[i], list.get(i));
                showIcon(cells[i].label != null ? cells[i].label : cells[i].fb);   // a previous launch may have left it hidden
                HyperIcons.warm(list.get(i), iconPx);                               // glyph + tile ready before the first frame
            }
            place();
        }

        void place() {
            pages = (count + per - 1) / per;
            pager.cw = Math.round(cellW); pager.ch = Math.round(cellH);
            for (int i = 0; i < count; i++) {
                int pg = i / per, k = i % per;
                Cell c = cells[i];
                c.lx = Math.round(pg * W + gridL + (k % cols) * cellW);
                c.ly = Math.round(gridT + (k / cols) * cellH);
            }
            dots.set(pages, page);
        }

        /** Folder plate (preview) rect in panel coords: HyperGlass-reported frosted bounds, else derived from the icon view. */
        void computePlate() {
            int[] a = new int[2], b = new int[2];
            icon.getLocationInWindow(a); dl.getLocationInWindow(b);
            float ox = a[0] - b[0], oy = a[1] - b[1];
            Rect best = null;
            try {
                for (Map.Entry<View, Rect> e : PLATES.entrySet()) {
                    View v = e.getKey();
                    if (v == null || !v.isAttachedToWindow()) continue;
                    Rect r = new Rect(e.getValue());
                    if (v == icon) { best = r; break; }
                    if (icon instanceof ViewGroup && isDesc(v, icon)) { ((ViewGroup) icon).offsetDescendantRectToMyCoords(v, r); best = r; }
                }
            } catch (Throwable ignored) { best = null; }
            int w = icon.getWidth(), h = icon.getHeight();
            if (best != null && best.width() > w * 0.3f && best.width() <= w * 1.05f && best.height() <= h * 1.05f) {
                float bw = best.width(), bh = best.height();
                float l = (w - bw) / 2f, t = best.top;
                if (t < icon.getPaddingTop() || t + bh > h) t = icon.getPaddingTop();
                plate.set(l, t, l + bw, t + bh);
            } else {
                int lab = 0;
                if (icon instanceof ViewGroup) {
                    ViewGroup vg = (ViewGroup) icon;
                    for (int i = 0; i < vg.getChildCount(); i++) {
                        View ch = vg.getChildAt(i);
                        if (ch instanceof TextView && ch.getVisibility() == View.VISIBLE && ch.getTop() > h / 2) lab = Math.max(lab, h - ch.getTop());
                    }
                }
                if (lab == 0) lab = Math.round(dp(22));
                float side = Math.min(w - dp(8), h - lab - icon.getPaddingTop());
                if (side < dp(24)) side = Math.min(w, h) * 0.8f;
                float l = (w - side) / 2f, t = icon.getPaddingTop();
                plate.set(l, t, l + side, t + side);
            }
            plate.offset(ox, oy);
        }

        static boolean isDesc(View v, View anc) {
            ViewParent p = v.getParent();
            for (int i = 0; i < 12 && p != null; i++) { if (p == anc) return true; p = p.getParent(); }
            return false;
        }

        boolean show(View icon, ArrayList<Object> list, String name) {
            restoreWs(); restoreReal();                                   // nothing of a previous session may stay hidden / faded
            this.icon = icon;
            int w = dl.getWidth(), h = dl.getHeight();
            metrics(w, h);
            bind(list);
            if (count == 0) return false;
            computePlate();
            title.setText(name);
            page = 0; sPg.snap(0); pager.setTranslationX(0);
            dots.set(pages, 0);
            Bg b = bg;
            b.maxR = Math.round(dp(Math.max(0, g("aodwp_cos_fblur", 50))));   // = card glass radius (shared SF blur pass)
            b.scrim = (Math.max(0, Math.min(255, g("aodwp_cos_fscrim", 77))) << 24) | 0x0a0a0c;
            b.r = -1; b.a = -1;
            durScale = 1f;
            try { durScale = ValueAnimator.getDurationScale(); } catch (Throwable ignored) {}
            showing = true; closing = false; drag = false; handed = false;
            animate().cancel();
            iconA0 = icon.getAlpha(); if (iconA0 < 0.05f) iconA0 = 1f; lastFi = -1f; lastP = -1f; holdNs = 0;
            cfgOpen();
            sBg.snap(0); sIt.snap(0); sFa.snap(0);
            saveWs();
            snapshotGlass();
            FADING = true; BigGlass.busy();
            cur = this;
            if (getParent() != dl) {
                if (getParent() instanceof ViewGroup) ((ViewGroup) getParent()).removeView(this);
                dl.addView(this, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }
            setVisibility(View.VISIBLE); setAlpha(1f);
            regBack();
            needStart = true; fixTries = 0;
            requestLayout();
            Hook.log("cosf open n=" + count + " pages=" + pages + " icon=" + iconPx + " plate=" + plate.toShortString());
            return true;
        }

        void cfgOpen() {
            sIt.cfg(g("aodwp_cos_fresp", 450) / 1000f, g("aodwp_cos_fbounce", 15) / 100f);   // OPEN_TRANS_RESPONSE/BOUNCE
            sBg.cfg(g("aodwp_cos_fbgresp", 400) / 1000f, 0f);                                 // HEADER_SPRING_OPEN_RESPONSE
            sFa.cfg(0.30f, 0f);                                                               // ICON_ALPHA_RESPONSE
            sPg.cfg(0.35f, 0f);
        }

        void reopen() {
            closing = false;
            cfgOpen();
            regBack();
            snapshotGlass(); FADING = true;
            sBg.go(1); sIt.go(1); sFa.go(1);
            kick();
        }

        void regBack() {
            if (backReg || Build.VERSION.SDK_INT < 33) return;
            try {
                act.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY, (android.window.OnBackInvokedCallback) backCallback());
                backReg = true;
            } catch (Throwable t) { Hook.log("cosf regBack: " + t); }
        }
        void unregBack() {
            if (!backReg) return;
            backReg = false;
            try { act.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((android.window.OnBackInvokedCallback) backCallback()); }
            catch (Throwable t) { Hook.log("cosf unregBack: " + t); }
        }

        void saveWs() {
            wn = 0;
            if (g("aodwp_cos_fws", 1) != 1) return;
            wsScale = g("aodwp_cos_fwscale", 92) / 100f;                // getMinWpScaleForFolderAnim 0.92
            hwl = g("aodwp_cos_fhwl", 1) == 1;
            Object w = call(act, "getWorkspace"), ht = call(act, "getHotseat");
            Object pi = call(w, "getPageIndicator");
            Object[] cand = {w, ht, pi};
            int[] l = new int[2], d = new int[2];
            dl.getLocationInWindow(d);
            for (Object o : cand) {
                if (!(o instanceof View) || wn >= wv.length) continue;
                View v = (View) o;
                boolean dup = false;
                for (int j = 0; j < wn; j++) if (wv[j] == v) dup = true;
                if (dup) continue;
                float[] s = ws[wn];
                s[0] = v.getAlpha(); s[1] = v.getScaleX(); s[2] = v.getScaleY(); s[3] = v.getPivotX(); s[4] = v.getPivotY();
                // opened while the launcher's own app-return fade/scale was still running: restore the rest state, not that frame
                if (s[0] >= 0.05f && s[0] < 1f) s[0] = 1f;
                if (s[1] > 0.85f && s[1] < 1.15f && Math.abs(s[1] - 1f) > 0.0005f && s[1] < 0.995f) s[1] = 1f;
                if (s[2] > 0.85f && s[2] < 1.15f && Math.abs(s[2] - 1f) > 0.0005f && s[2] < 0.995f) s[2] = 1f;
                wp[wn] = Build.VERSION.SDK_INT >= 28 && v.isPivotSet();
                wl[wn] = v.getLayerType();
                v.getLocationInWindow(l);
                v.setPivotX(W / 2f - (l[0] - d[0]));                    // all scale about the screen centre
                v.setPivotY(H / 2f - (l[1] - d[1]));
                if (hwl && wl[wn] == View.LAYER_TYPE_NONE) v.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                wv[wn++] = v;
            }
        }
        void restoreWs() {
            for (int j = 0; j < wn; j++) {
                View v = wv[j]; float[] s = ws[j];
                if (v == null) continue;
                v.setAlpha(s[0]); v.setScaleX(s[1]); v.setScaleY(s[2]);
                if (Build.VERSION.SDK_INT >= 28 && !wp[j]) v.resetPivot(); else { v.setPivotX(s[3]); v.setPivotY(s[4]); }
                if (v.getLayerType() != wl[j]) v.setLayerType(wl[j], null);
                wv[j] = null;
            }
            wn = 0;
        }

        void snapshotGlass() {
            for (int j = 0; j < glassN; j++) glass[j] = null;
            glassN = HyperGlass.snapshot(glass);
            if (glassN < 0) { glass = new Drawable[-glassN + 16]; glassN = Math.max(0, HyperGlass.snapshot(glass)); }
        }

        void geometry() {
            for (int i = 0; i < count; i++) {
                Cell c = cells[i];
                float it = Math.round(dp(7));
                if (c.label != null) {
                    it = c.label.getPaddingTop();
                    try {
                        if (sBoundsCls != c.label.getClass()) { sBoundsCls = c.label.getClass(); sIconBounds = method(sBoundsCls, "getIconBounds", Rect.class); }
                        if (sIconBounds != null) { tmp.setEmpty(); sIconBounds.invoke(c.label, tmp); if (tmp.height() > 0) it = tmp.top; }
                    } catch (Throwable ignored) {}
                } else if (c.fb != null) it = c.fb.top;
                c.iconTop = it;
                int k = i % per;
                ex[i] = gridL + (k % cols) * cellW + cellW / 2f;
                ey[i] = gridT + (k / cols) * cellH + it + iconPx / 2f;
                c.setPivotX(cellW / 2f);
                c.setPivotY(it + iconPx / 2f);
            }
            captureBig();
            starts(page);
        }

        /** Icon rect of a bubble view in its own coords (falls back to the full view). */
        boolean iconRect(View v, Rect out) {
            try {
                if (sBoundsCls != v.getClass()) { sBoundsCls = v.getClass(); sIconBounds = method(sBoundsCls, "getIconBounds", Rect.class); }
                if (sIconBounds != null) { out.setEmpty(); sIconBounds.invoke(v, out); if (out.width() > 0) return true; }
            } catch (Throwable ignored) {}
            out.set(0, 0, v.getWidth(), v.getHeight());
            return false;
        }

        /**
         * BIG folder: map each visible real tile (child of BigFolderIconContainer) to its item and record its
         * on-screen icon centre/size in panel coords. These are the open start and the close landing.
         */
        void captureBig() {
            isBig = false; moreOk = false;
            for (int i = 0; i < count; i++) { rok[i] = false; rv[i] = null; }
            try {
                View cont = null;
                if (icon instanceof ViewGroup) {
                    ViewGroup ig = (ViewGroup) icon;
                    for (int i = 0; i < ig.getChildCount(); i++)
                        if (ig.getChildAt(i).getClass().getName().endsWith("BigFolderIconContainer")) { cont = ig.getChildAt(i); break; }
                }
                if (!(cont instanceof ViewGroup)) return;
                ViewGroup cg = (ViewGroup) cont;
                isBig = true;
                dl.getLocationInWindow(loc2);
                int order = 0;
                for (int k = 0; k < cg.getChildCount(); k++) {
                    View ch = cg.getChildAt(k);
                    if (ch.getVisibility() != View.VISIBLE || ch.getWidth() <= 0) continue;
                    float sc = ch.getScaleX();                         // accumulated scale up to the drag layer
                    ViewParent vp = ch.getParent();
                    for (int d = 0; d < 12 && vp instanceof View && vp != dl; d++) { sc *= ((View) vp).getScaleX(); vp = vp.getParent(); }
                    ch.getLocationInWindow(loc);
                    boolean ok = iconRect(ch, tmp);
                    float w = (ok ? tmp.width() : ch.getWidth() * 0.92f) * sc;
                    float cx = loc[0] - loc2[0] + (tmp.left + tmp.right) / 2f * sc;
                    float cy = loc[1] - loc2[1] + (tmp.top + tmp.bottom) / 2f * sc;
                    if (ch instanceof android.widget.ImageButton) { moreOk = true; mx = cx; my = cy; mz = w; continue; }
                    // match by ItemInfo tag, else by child order (items are rank-sorted like the tiles)
                    int idx = -1;
                    Object tag = ch.getTag();
                    for (int i = 0; i < count && idx < 0; i++) if (items.get(i) == tag && !rok[i]) idx = i;
                    if (idx < 0) { while (order < count && rok[order]) order++; if (order < count) idx = order; }
                    order++;
                    if (idx < 0) continue;
                    rv[idx] = ch; ra[idx] = ch.getAlpha() < 0.05f ? 1f : ch.getAlpha(); bx[idx] = cx; by[idx] = cy; bz[idx] = w; rok[idx] = true; rhid[idx] = false;
                }
                if (!moreOk) { mx = plate.centerX(); my = plate.centerY(); mz = plate.width() * 0.15f; }
            } catch (Throwable t) { Hook.log("cosf captureBig: " + t); }
        }

        /** Hide (h=true) or restore the real tile of item i; no-op when already in that state. */
        void setReal(int i, boolean h) {
            if (rhid[i] == h) return;
            View v = rv[i];
            if (v == null) return;
            try { v.setAlpha(h ? 0f : ra[i]); rhid[i] = h; } catch (Throwable ignored) {}
        }

        /** Put every hidden real tile back (all abort paths go through closeNow). */
        void restoreReal() {
            for (int i = 0; i < rv.length; i++) {
                try { if (rv[i] != null && rhid[i]) rv[i].setAlpha(ra[i]); } catch (Throwable ignored) {}
                rhid[i] = false; rv[i] = null; rok[i] = false;
            }
            isBig = false;
        }

        /** Where each item of page pg comes from / returns to: its slot in the folder preview (2x2, 4th = mini grid). */
        void starts(int pg) {
            float qw = plate.width() / 2f, qh = plate.height() / 2f;
            float big = Math.min(qw, qh) * 0.80f, mini = big * 0.5f;
            for (int i = 0; i < count; i++) {
                int p = i / per, k = i % per;
                float cx, cy, s;
                if (p != pg) { sx[i] = ex[i]; sy[i] = ey[i]; ss[i] = 1f; pv[i] = false; continue; }
                if (isBig && pg == 0) {
                    // BIG folder: real tile if the item has one, else shrink toward the "more" button / folder centre
                    if (rok[i]) { pv[i] = true; sx[i] = bx[i]; sy[i] = by[i]; ss[i] = Math.max(0.05f, bz[i] / iconPx); }
                    else { pv[i] = false; sx[i] = mx; sy[i] = my; ss[i] = Math.max(0.05f, mz * 0.6f / iconPx); }
                    continue;
                }
                if (pg == 0 && (count <= 4 ? k < 4 : k < 7)) {
                    pv[i] = true;
                    if (count <= 4 || k < 3) {
                        cx = plate.left + qw * (k % 2) + qw / 2f; cy = plate.top + qh * (k / 2) + qh / 2f; s = big;
                    } else {
                        int m = k - 3;
                        cx = plate.left + qw + (qw / 2f) * (m % 2) + qw / 4f;
                        cy = plate.top + qh + (qh / 2f) * (m / 2) + qh / 4f; s = mini;
                    }
                } else {
                    pv[i] = false;
                    cx = plate.left + qw * 1.5f; cy = plate.top + qh * 1.5f; s = mini * 0.6f;
                }
                sx[i] = cx; sy[i] = cy; ss[i] = Math.max(0.05f, s / iconPx);
            }
        }

        @Override protected void onMeasure(int wsp, int hsp) {
            int w = MeasureSpec.getSize(wsp), h = MeasureSpec.getSize(hsp);
            setMeasuredDimension(w, h);
            int ew = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), eh = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY);
            bg.measure(ew, eh); pager.measure(ew, eh);
            title.measure(MeasureSpec.makeMeasureSpec(Math.max(1, w - Math.round(dp(60))), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            dots.measure(ew, MeasureSpec.makeMeasureSpec(Math.round(dp(28)), MeasureSpec.EXACTLY));
        }

        @Override protected void onLayout(boolean ch, int l, int t, int r, int b) {
            int w = r - l, h = b - t;
            bg.layout(0, 0, w, h); pager.layout(0, 0, w, h);
            int tw = title.getMeasuredWidth(), th = title.getMeasuredHeight();
            int tx = (w - tw) / 2, ty = Math.round(titleY - th / 2f);
            title.layout(tx, ty, tx + tw, ty + th);
            int dy = h - Math.round(dp(80 + 28));                         // folder_page_indicator_margin_bottom
            dots.layout(0, dy, w, dy + Math.round(dp(28)));
            if (needStart && showing) {
                if ((w != W || h != H) && fixTries++ < 2) {
                    // insets slipped into our margins: zero them again and lay out once more
                    ViewGroup.LayoutParams lp = getLayoutParams();
                    if (lp != null) setLayoutParams(lp);
                    post(relayout);
                    return;
                }
                needStart = false;
                if (w != W || h != H) { metrics(w, h); place(); pager.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)); pager.layout(0, 0, w, h); }
                geometry();
                apply(true);
                sBg.go(1); sIt.go(1); sFa.go(1);
                kick();
            }
        }

        void kick() {
            if (durScale <= 0f) { // animations off: jump
                sBg.snap(sBg.to); sIt.snap(sIt.to); sFa.snap(sFa.to); sPg.snap(sPg.to);
                apply(true);
                if (closing) closeNow(true);
                return;
            }
            if (!running) { running = true; lastNs = 0; Choreographer.getInstance().postFrameCallback(frame); }
        }

        void onFrame(long now) {
            if (!running) return;
            float dt = lastNs == 0 ? 1f / 120f : (now - lastNs) / 1e9f;
            lastNs = now;
            if (dt <= 0f) dt = 1f / 240f; else if (dt > 0.034f) dt = 0.034f;
            dt /= durScale;
            boolean a = sBg.step(dt), b = sIt.step(dt), c = sFa.step(dt), d = sPg.step(dt);
            apply(false);
            boolean hold = holdNs != 0 && now < holdNs && showing;
            if (hold) enforceWs();
            if (a || b || c || d || hold) Choreographer.getInstance().postFrameCallback(frame);
            else { running = false; holdNs = 0; if (closing) closeNow(true); }
        }

        void apply(boolean force) {
            float p = clamp01(sBg.x), q = sIt.x;
            bg.set(p);
            if (p != lastP || force) {
                float a = 1f - p, s = 1f - (1f - wsScale) * p;
                for (int j = 0; j < wn; j++) {
                    View v = wv[j]; float[] o = ws[j];
                    v.setAlpha(o[0] * a); v.setScaleX(o[1] * s); v.setScaleY(o[2] * s);
                }
                for (int j = 0; j < glassN; j++) { Drawable gd = glass[j]; if (gd != null) gd.invalidateSelf(); }
            }
            float fi = clamp01(1f - q / 0.25f);                                // the preview hands over to the flying icons
            if (!isBig && !handed && fi != lastFi && icon != null) { lastFi = fi; icon.setAlpha(iconA0 * fi); icon.invalidate(); }
            float ta = closing ? clamp01((p - 0.5f) * 2f) : p;               // header: open .40, close fast (.15)
            title.setAlpha(ta); dots.setAlpha(ta);
            float fa = clamp01(sFa.x), txt = clamp01((q - 0.5f) * 2f);       // TEXT_DELAY_PERCENT 0.5
            // the plate the flyers start from / land on is scaled with the workspace (about the screen centre): follow it
            float wk = wn > 0 ? 1f - (1f - wsScale) * p : 1f, cx0 = W / 2f, cy0 = H / 2f;
            for (int i = 0; i < count; i++) {
                Cell c = cells[i];
                if (i / per == page) {
                    float ssi = ss[i], sxi = sx[i], syi = sy[i];
                    if (pv[i] || isBig) { ssi *= wk; sxi = cx0 + (sxi - cx0) * wk; syi = cy0 + (syi - cy0) * wk; }
                    float s = ssi + (1f - ssi) * q;
                    if (s < 0.02f) s = 0.02f;
                    c.setTranslationX((sxi - ex[i]) * (1f - q));
                    c.setTranslationY((syi - ey[i]) * (1f - q));
                    c.setScaleX(s); c.setScaleY(s);
                    if (rok[i]) {
                        // real tile hidden while its flyer flies; handed back (flyer off) once the flyer has landed
                        boolean land = closing && q < 0.01f;
                        setReal(i, !land);
                        c.setAlpha(land ? 0f : 1f);
                    } else c.setAlpha(pv[i] ? (closing ? clamp01(q / 0.15f) : 1f) : fa);
                    c.text(txt);
                } else {
                    c.setTranslationX(0f); c.setTranslationY(0f); c.setScaleX(1f); c.setScaleY(1f);
                    c.setAlpha(p); c.text(p);
                    if (rok[i]) setReal(i, !(closing && p < 0.2f));      // other page showing: restore early, flyer is fading
                }
            }
            pager.setTranslationX(-sPg.x * W);
            lastP = p;
        }

        /** Re-assert the home fade/scale if something else (the launcher's return animation) wrote them. */
        void enforceWs() {
            float p = clamp01(sBg.x), a = 1f - p, s = 1f - (1f - wsScale) * p;
            for (int j = 0; j < wn; j++) {
                View v = wv[j]; float[] o = ws[j];
                if (v == null) continue;
                if (v.getAlpha() != o[0] * a) v.setAlpha(o[0] * a);
                if (v.getScaleX() != o[1] * s) v.setScaleX(o[1] * s);
                if (v.getScaleY() != o[2] * s) v.setScaleY(o[2] * s);
            }
        }

        /** Keep asserting the state for ms (launcher resumed from an app launched out of this overlay). */
        void hold(long ms) {
            if (!showing) return;
            holdNs = System.nanoTime() + ms * 1000000L;
            apply(true);
            if (!running) { running = true; lastNs = 0; Choreographer.getInstance().postFrameCallback(frame); }
        }

        void close(boolean anim) {
            if (!showing) return;
            if (needStart) { closeNow(true); return; }          // never laid out / started: nothing to animate back
            if (!anim || durScale <= 0f) { closeNow(true); return; }
            if (closing) return;
            closing = true;
            unregBack();
            if (vt != null) { vt.recycle(); vt = null; }
            drag = false;
            sPg.snap(page);
            starts(page);
            sIt.cfg(g("aodwp_cos_fcresp", 400) / 1000f, g("aodwp_cos_fcbounce", 13) / 100f); // CLOSE_TRANS_RESPONSE / bounce .10-.16
            sBg.cfg(g("aodwp_cos_fbgresp", 400) / 1000f, 0f);
            sFa.cfg(0.30f, 0f);
            snapshotGlass(); FADING = true;
            sBg.go(0); sIt.go(0); sFa.go(0);
            kick();
        }

        /**
         * v90: the launcher is taking the home screen into another state (a swipe up from the bottom into Overview or
         * the app drawer) while the panel is opening or open. The launcher's animation owns the workspace now, so the
         * panel lets go of it exactly as it is on screen (no snap back to the saved alpha/scale mid-gesture), shows the
         * folder icon again, and fades itself out instead of vanishing.
         */
        void handover() {
            if (!showing) return;
            for (int j = 0; j < wn; j++) {
                View v = wv[j];
                if (v != null && v.getLayerType() != wl[j]) v.setLayerType(wl[j], null);
                wv[j] = null;
            }
            wn = 0; holdNs = 0;
            handed = true;
            if (icon != null) { icon.setAlpha(iconA0); icon.invalidate(); }
            restoreReal();
            if (needStart) { closeNow(true); return; }
            Hook.log("cosf handover (launcher state change while open)");
            close(true);
            animate().cancel();
            animate().alpha(0f).setDuration(180).setInterpolator(new android.view.animation.DecelerateInterpolator())
                .withEndAction(new Runnable() { @Override public void run() { if (showing && handed) closeNow(true); } }).start();
        }

        void closeNow(boolean fx) {
            if (running) { running = false; try { Choreographer.getInstance().removeFrameCallback(frame); } catch (Throwable ignored) {} }
            boolean was = showing;
            showing = false; closing = false; drag = false; needStart = false;
            if (vt != null) { vt.recycle(); vt = null; }
            unregBack();
            holdNs = 0;
            restoreWs();
            restoreReal();
            if (icon != null) { icon.setAlpha(iconA0); icon.invalidate(); }
            bg.off();                                            // window blur radius back to 0 whatever happens next
            ViewParent vp = getParent();
            if (vp instanceof ViewGroup) ((ViewGroup) vp).removeView(this);
            bg.off();
            FADING = false; BigGlass.busy();
            for (int j = 0; j < glassN; j++) { Drawable gd = glass[j]; if (gd != null) gd.invalidateSelf(); glass[j] = null; }
            glassN = 0;
            if (cur == this) cur = null;
            if (fx && was) resetFx();
        }

        /** Long-press: give the user Nothing's own folder (drag out, rename, shortcuts). */
        void handoff() {
            Object f = folder();
            closeNow(false);
            if (f == null) return;
            BYPASS = true;
            try {
                Method m = method(f.getClass(), "animateOpen");
                if (m != null) m.invoke(f);
            } catch (Throwable t) { Hook.log("cosf handoff: " + t); }
            finally { BYPASS = false; }
        }

        // ---- touch: horizontal paging, tap on empty space closes, nothing leaks to the workspace ----
        @Override public boolean dispatchTouchEvent(MotionEvent e) {
            if (!showing || closing) return false;                       // closing: let taps reach the home screen
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN && getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            return super.dispatchTouchEvent(e);
        }

        void track(MotionEvent e) {
            if (vt == null) vt = VelocityTracker.obtain();
            vt.addMovement(e);
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getX(); downY = e.getY(); drag = false; tap = true;
                    if (vt != null) vt.clear();
                    track(e);
                    return false;
                case MotionEvent.ACTION_MOVE: {
                    track(e);
                    float dx = e.getX() - downX, dy = e.getY() - downY;
                    if (pages > 1 && Math.abs(dx) > slop && Math.abs(dx) > Math.abs(dy)) { startDrag(e); return true; }
                    return false;
                }
                default: return false;
            }
        }

        void startDrag(MotionEvent e) {
            drag = true; tap = false;
            baseScroll = sPg.x;
            downX = e.getX();
            sPg.snap(sPg.x);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getX(); downY = e.getY(); tap = true; drag = false;
                    if (vt != null) vt.clear();
                    track(e);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    track(e);
                    float dx = e.getX() - downX, dy = e.getY() - downY;
                    if (!drag && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                        tap = false;
                        if (pages > 1 && Math.abs(dx) > Math.abs(dy)) startDrag(e);
                    }
                    if (drag) {
                        float x = baseScroll - (e.getX() - downX) / Math.max(1, W);
                        if (x < 0) x *= 0.35f; else if (x > pages - 1) x = pages - 1 + (x - (pages - 1)) * 0.35f;
                        sPg.snap(x);
                        pager.setTranslationX(-x * W);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    track(e);
                    if (drag) {
                        float v = 0;
                        if (vt != null) { vt.computeCurrentVelocity(1000); v = vt.getXVelocity(); }
                        int target = Math.round(sPg.x);
                        if (Math.abs(v) > dp(400)) target = v < 0 ? (int) Math.ceil(sPg.x) : (int) Math.floor(sPg.x);
                        target = Math.max(0, Math.min(pages - 1, target));
                        sPg.v = -v / Math.max(1, W);
                        sPg.go(target);
                        if (target != page) {
                            page = target; dots.set(pages, page);
                            // items of the new page sit in place; keep the fly geometry for this page
                            starts(page);
                            apply(true);
                        }
                        kick();
                    } else if (tap && e.getActionMasked() == MotionEvent.ACTION_UP) {
                        close(true);
                    }
                    drag = false; tap = false;
                    if (vt != null) { vt.recycle(); vt = null; }
                    return true;
                }
                default: return true;
            }
        }
    }
}
