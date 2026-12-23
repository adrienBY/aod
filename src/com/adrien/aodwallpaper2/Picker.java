package com.adrien.aodwallpaper2;

import android.animation.LayoutTransition;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;

/**
 * v88: the module's settings app, rebuilt in the style of iOS Settings: a root list with large title, pushed pages,
 * inset grouped cells, and switch / segmented / slider controls drawn natively (no per-frame allocation).
 * Same Settings.Global keys and defaults as before. Long-press a slider or a control row to reset just that one.
 */
public class Picker extends Activity {
    // Same order as Fp.STYLES in Hook.java (the setting stores the index).
    static final String[] FILES = {"ly", "halo", "fy", "hy", "jd", "melodicstream", "qy", "sw", "xw", "zf"};
    static final String[] NAMES = {"LY", "Halo", "FY", "HY", "JD", "Melodic Stream", "QY", "SW", "XW", "ZF"};
    static final int[] ORDER = {1, 0, 3, 8, 7, 2, 6, 4, 9, 5};   // rings first, particles last

    // iOS dark palette
    static final int BG = 0xFF000000, CELL = 0xFF1C1C1E, PRESS = 0xFF2C2C2E, SEP = 0xFF38383A, LABEL = 0xFFFFFFFF,
            SEC = 0xFF8E8E93, TER = 0xFF5A5A5F, ACCENT = 0xFF0A84FF, RED = 0xFFFF453A, GREEN = 0xFF30D158,
            FILL = 0xFF2C2C30, THUMB = 0xFF636366, TRACK = 0xFF3A3A3C;
    static final Interpolator EASE = new PathInterpolator(0.32f, 0.72f, 0f, 1f);

    float dp(float v) { return v * getResources().getDisplayMetrics().density; }
    int dpi(float v) { return Math.round(dp(v)); }
    static Typeface tf(int w) { return Typeface.create(Typeface.SANS_SERIF, w, false); }

    int get(String k, int d) { return Settings.Global.getInt(getContentResolver(), k, d); }
    String getS(String k) { try { return Settings.Global.getString(getContentResolver(), k); } catch (Throwable t) { return null; } }

    /** Global settings need WRITE_SECURE_SETTINGS (adb pm grant) or root; try both. */
    boolean put(String k, int v) {
        if (quick(k, v)) return true;
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "settings put global " + k + " " + v});
            return p.waitFor() == 0;
        } catch (Throwable t) { return false; }
    }
    boolean quick(String k, int v) {
        ContentResolver cr = getContentResolver();
        try { return Settings.Global.putInt(cr, k, v); } catch (Throwable ignored) { return false; }
    }
    void fail() { Toast.makeText(this, "Couldn't save. Grant WRITE_SECURE_SETTINGS to the app.", Toast.LENGTH_LONG).show(); }

    // ================================================================ pages
    final class Page {
        final FrameLayout root = new FrameLayout(Picker.this);
        final ScrollView sv = new ScrollView(Picker.this);
        final LinearLayout body = new LinearLayout(Picker.this);
        final ArrayList<Runnable> resets = new ArrayList<>();
        TextView navTitle; View navBg, hair;
        Runnable onShow, onHide;
    }
    FrameLayout stack;
    final ArrayList<Page> pages = new ArrayList<>();
    final ArrayList<Runnable> allResets = new ArrayList<>();
    Page building;   // controls register their reset here
    boolean animating;

    Page page(String title, String back) {
        final Page p = new Page();
        p.root.setBackgroundColor(BG);
        p.body.setOrientation(LinearLayout.VERTICAL);
        p.body.setPadding(dpi(16), dpi(44), dpi(16), dpi(48));
        LayoutTransition lt = new LayoutTransition();
        lt.enableTransitionType(LayoutTransition.CHANGING);
        lt.setDuration(260);
        p.body.setLayoutTransition(lt);
        p.sv.setVerticalScrollBarEnabled(false);
        p.sv.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        p.sv.addView(p.body);
        p.root.addView(p.sv, new FrameLayout.LayoutParams(-1, -1));

        TextView large = text(title, 34, LABEL, 700);
        large.setPadding(0, dpi(2), 0, dpi(6));
        large.setLetterSpacing(0.01f);
        p.body.addView(large);

        // nav bar: back button, centered title that fades in once the large title scrolls under it
        FrameLayout nav = new FrameLayout(this);
        p.navBg = new View(this); p.navBg.setBackgroundColor(0xF2121214); p.navBg.setAlpha(0f);
        nav.addView(p.navBg, new FrameLayout.LayoutParams(-1, -1));
        p.navTitle = text(title, 17, LABEL, 600); p.navTitle.setAlpha(0f);
        nav.addView(p.navTitle, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        if (back != null) {
            LinearLayout b = new LinearLayout(this);
            b.setGravity(Gravity.CENTER_VERTICAL);
            b.setPadding(dpi(8), 0, dpi(12), 0);
            b.addView(new Glyph(this, Glyph.BACK, ACCENT), new LinearLayout.LayoutParams(dpi(13), dpi(22)));
            TextView bt = text(back, 17, ACCENT, 400); bt.setPadding(dpi(5), 0, 0, 0);
            b.addView(bt);
            b.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { pop(); } });
            b.setOnTouchListener(dimOnPress());
            nav.addView(b, new FrameLayout.LayoutParams(-2, -1, Gravity.START));
        }
        p.hair = new View(this); p.hair.setBackgroundColor(SEP); p.hair.setAlpha(0f);
        nav.addView(p.hair, new FrameLayout.LayoutParams(-1, 1, Gravity.BOTTOM));
        p.root.addView(nav, new FrameLayout.LayoutParams(-1, dpi(44), Gravity.TOP));
        final float k0 = dp(26), k1 = dp(14);
        p.sv.setOnScrollChangeListener(new View.OnScrollChangeListener() {
            public void onScrollChange(View v, int x, int y, int ox, int oy) {
                float a = Math.max(0f, Math.min(1f, (y - k0) / k1));
                p.navTitle.setAlpha(a); p.navBg.setAlpha(a); p.hair.setAlpha(a);
            }
        });
        return p;
    }

    void push(final Page p) {
        if (animating) return;
        final Page top = pages.get(pages.size() - 1);
        pages.add(p);
        stack.addView(p.root, new FrameLayout.LayoutParams(-1, -1));
        float w = stack.getWidth();
        animating = true;
        p.root.setTranslationX(w);
        p.root.setElevation(dp(6));
        p.root.animate().translationX(0).setDuration(430).setInterpolator(EASE).withLayer()
            .withEndAction(new Runnable() { public void run() { animating = false; top.root.setVisibility(View.INVISIBLE); } }).start();
        top.root.animate().translationX(-w * 0.3f).alpha(0.55f).setDuration(430).setInterpolator(EASE).withLayer().start();
        if (top.onHide != null) top.onHide.run();
        if (p.onShow != null) p.onShow.run();
    }

    void pop() {
        if (animating || pages.size() < 2) return;
        final Page p = pages.remove(pages.size() - 1), under = pages.get(pages.size() - 1);
        hideKeyboard(p.root);
        animating = true;
        under.root.setVisibility(View.VISIBLE);
        under.root.animate().translationX(0).alpha(1f).setDuration(380).setInterpolator(EASE).withLayer().start();
        p.root.animate().translationX(stack.getWidth()).setDuration(380).setInterpolator(EASE).withLayer()
            .withEndAction(new Runnable() { public void run() { stack.removeView(p.root); animating = false; } }).start();
        if (p.onHide != null) p.onHide.run();
        if (under.onShow != null) under.onShow.run();
    }

    @Override public void onBackPressed() { if (pages.size() > 1) pop(); else super.onBackPressed(); }

    // ================================================================ building blocks
    TextView text(String s, float sp, int color, int weight) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(sp); t.setTextColor(color); t.setTypeface(tf(weight));
        t.setIncludeFontPadding(false);
        return t;
    }

    /** Section: small grey header, rounded card, optional footer. Returns the card to add rows to. */
    LinearLayout group(Page p, String header, String footer) {
        if (header != null) {
            TextView h = text(header.toUpperCase(), 13, SEC, 400);
            h.setLetterSpacing(0.03f);
            h.setPadding(dpi(16), dpi(26), dpi(16), dpi(7));
            p.body.addView(h);
        } else {
            View s = new View(this); p.body.addView(s, new LinearLayout.LayoutParams(-1, dpi(22)));
        }
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable(); g.setColor(CELL); g.setCornerRadius(dp(12));
        card.setBackground(g); card.setClipToOutline(true);
        LayoutTransition lt = new LayoutTransition(); lt.enableTransitionType(LayoutTransition.CHANGING); lt.setDuration(260);
        card.setLayoutTransition(lt);
        p.body.addView(card, new LinearLayout.LayoutParams(-1, -2));
        if (footer != null) p.body.addView(footer(footer));
        return card;
    }
    TextView footer(String s) {
        TextView f = text(s, 13, SEC, 400);
        f.setLineSpacing(dp(2), 1f);
        f.setPadding(dpi(16), dpi(7), dpi(16), 0);
        return f;
    }

    /** Adds a row to a card with an inset hairline above it (inset past the icon when the row has one). */
    void add(LinearLayout card, View row, boolean icon) {
        if (card.getChildCount() > 0) {
            FrameLayout sep = new FrameLayout(this);
            View line = new View(this); line.setBackgroundColor(SEP);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, 1);
            lp.leftMargin = dpi(icon ? 59 : 16);
            sep.addView(line, lp);
            card.addView(sep, new LinearLayout.LayoutParams(-1, 1));
        }
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    Drawable pressable() {
        StateListDrawable s = new StateListDrawable();
        s.setExitFadeDuration(280);
        s.addState(new int[]{android.R.attr.state_pressed}, new ColorDrawable(PRESS));
        s.addState(new int[]{}, new ColorDrawable(0));
        return s;
    }
    View.OnTouchListener dimOnPress() {
        return new View.OnTouchListener() {
            public boolean onTouch(View v, MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) v.animate().alpha(0.35f).setDuration(60).start();
                else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) v.animate().alpha(1f).setDuration(220).start();
                return false;
            }
        };
    }

    LinearLayout baseRow(int icon, int iconColor, String title) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinimumHeight(dpi(48));
        r.setPadding(dpi(icon >= 0 ? 14 : 16), dpi(11), dpi(16), dpi(11));
        if (icon >= 0) {
            Tile t = new Tile(this, icon, iconColor);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dpi(30), dpi(30));
            lp.rightMargin = dpi(15);
            r.addView(t, lp);
        }
        TextView tv = text(title, 17, LABEL, 400);
        r.addView(tv, new LinearLayout.LayoutParams(0, -2, 1f));
        return r;
    }

    /** Row that opens a page: icon tile, title, grey detail, chevron. */
    TextView navRow(LinearLayout card, int icon, int color, String title, final Runnable open) {
        LinearLayout r = baseRow(icon, color, title);
        TextView d = text("", 17, SEC, 400);
        d.setPadding(dpi(8), 0, dpi(10), 0);
        r.addView(d);
        r.addView(new Glyph(this, Glyph.CHEVRON, TER), new LinearLayout.LayoutParams(dpi(8), dpi(14)));
        r.setBackground(pressable());
        r.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { open.run(); } });
        add(card, r, icon >= 0);
        return d;
    }

    void actionRow(LinearLayout card, String title, int color, final Runnable act) {
        LinearLayout r = baseRow(-1, 0, title);
        ((TextView) r.getChildAt(0)).setTextColor(color);
        r.setBackground(pressable());
        r.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { act.run(); } });
        add(card, r, false);
    }

    void reg(Runnable reset) { allResets.add(reset); if (building != null) building.resets.add(reset); }

    void resetRow(final Page p, String what) {
        LinearLayout card = group(p, null, null);
        actionRow(card, "Reset " + what, RED, new Runnable() { public void run() {
            confirm("Reset " + what + "?", "These settings go back to their defaults.", "Reset", new Runnable() { public void run() {
                for (Runnable r : p.resets) try { r.run(); } catch (Throwable ignored) {}
                Toast.makeText(Picker.this, what + " reset", Toast.LENGTH_SHORT).show();
            }});
        }});
    }

    void confirm(String title, String msg, String ok, final Runnable yes) {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title).setMessage(msg)
            .setPositiveButton(ok, new android.content.DialogInterface.OnClickListener() { public void onClick(android.content.DialogInterface d, int w) { yes.run(); } })
            .setNegativeButton("Cancel", null).show();
    }

    // ---------------------------------------------------------------- controls
    void switchRow(LinearLayout card, String title, final String key, final int def, final Runnable after) {
        LinearLayout r = baseRow(-1, 0, title);
        final Switch sw = new Switch(this);
        sw.set(get(key, def) == 1, false);
        sw.listener = new Switch.Listener() { public void changed(boolean on) {
            if (!put(key, on ? 1 : 0)) { fail(); sw.set(!on, true); return; }
            if (after != null) after.run();
        }};
        r.addView(sw, new LinearLayout.LayoutParams(dpi(51), dpi(31)));
        r.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { sw.toggle(); } });
        Runnable reset = new Runnable() { public void run() { put(key, def); sw.set(def == 1, true); if (after != null) after.run(); } };
        reg(reset); longReset(r, reset);
        add(card, r, false);
    }

    /** Segmented control; with a title it sits on the right of the row, without one it fills the cell. */
    Segmented segRow(LinearLayout card, String title, final String key, String[] names, final int[] vals, final int def, final Runnable after) {
        final Segmented s = new Segmented(this, names);
        int cur = get(key, def), sel = 0, di = 0;
        for (int i = 0; i < vals.length; i++) { if (vals[i] == cur) sel = i; if (vals[i] == def) di = i; }
        s.set(sel, false);
        s.listener = new Segmented.Listener() { public void changed(int i) {
            if (!put(key, vals[i])) { fail(); return; }
            if (after != null) after.run();
        }};
        View row;
        if (title == null) {
            FrameLayout f = new FrameLayout(this);
            f.setPadding(dpi(12), dpi(10), dpi(12), dpi(10));
            f.addView(s, new FrameLayout.LayoutParams(-1, dpi(32)));
            row = f;
        } else {
            LinearLayout r = baseRow(-1, 0, title);
            r.addView(s, new LinearLayout.LayoutParams(dpi(Math.min(240, 70 * names.length)), dpi(32)));
            row = r;
        }
        final int fdi = di;
        Runnable reset = new Runnable() { public void run() { put(key, def); s.set(fdi, true); if (after != null) after.run(); } };
        reg(reset); longReset(row, reset);
        add(card, row, false);
        return s;
    }
    static int[] seq(int n) { int[] a = new int[n]; for (int i = 0; i < n; i++) a[i] = i; return a; }

    static final int RAW = 0, PCT = 1, PERMILLE = 2, SIGNED = 3;
    String fmt(int v, int f) {
        if (f == PCT) return v + "%";
        if (f == PERMILLE) return Math.round(v / 10f) + "%";
        if (f == SIGNED) return v > 0 ? "+" + v : String.valueOf(v);
        return String.valueOf(v);
    }

    void sliderRow(LinearLayout card, String title, final String key, final int def, final int min, final int max, final int f) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dpi(16), dpi(12), dpi(16), dpi(6));
        LinearLayout top = new LinearLayout(this);
        top.addView(text(title, 17, LABEL, 400), new LinearLayout.LayoutParams(0, -2, 1f));
        final TextView val = text("", 17, SEC, 400);
        top.addView(val);
        box.addView(top);
        final Slider sl = new Slider(this, min, max);
        sl.set(Math.max(min, Math.min(max, get(key, def))), false);
        val.setText(fmt(sl.value, f));
        sl.listener = new Slider.Listener() {
            long at; boolean direct = true;
            public void changing(int v) {
                val.setText(fmt(v, f));
                long now = SystemClock.uptimeMillis();   // live preview: the module picks changes up at once
                if (direct && now - at > 90) { at = now; direct = quick(key, v); }
            }
            public void done(int v) { val.setText(fmt(v, f)); if (!put(key, v)) fail(); }
        };
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dpi(36));
        lp.topMargin = dpi(4);
        box.addView(sl, lp);
        Runnable reset = new Runnable() { public void run() { put(key, def); sl.set(def, true); val.setText(fmt(def, f)); } };
        reg(reset); longReset(box, reset);
        add(card, box, false);
    }

    void longReset(View row, final Runnable reset) {
        row.setOnLongClickListener(new View.OnLongClickListener() { public boolean onLongClick(View v) {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            reset.run();
            Toast.makeText(Picker.this, "Back to default", Toast.LENGTH_SHORT).show();
            return true;
        }});
    }

    /**
     * Colour row: swatch on the right; tapping opens a picker (saturation/brightness square + hue bar), a
     * "Match Wallpaper" switch (key + "_wp" = 1: the module takes the tone from the wallpaper) and "Use Default".
     * shown = colour displayed for the default value (-1 means "stock" for the icon tint).
     */
    void colorRow(LinearLayout card, final String title, final String key, final int def, final int shown) {
        final LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        LinearLayout r = baseRow(-1, 0, title);
        final TextView det = text("", 17, SEC, 400);
        det.setPadding(0, 0, dpi(10), 0);
        r.addView(det);
        final View sw = new View(this);
        r.addView(sw, new LinearLayout.LayoutParams(dpi(26), dpi(26)));
        r.setBackground(pressable());
        wrap.addView(r);

        final LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setVisibility(View.GONE);
        final ColorPick cp = new ColorPick(this);
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(-1, dpi(200));
        cl.setMargins(dpi(16), dpi(4), dpi(16), dpi(12));
        panel.addView(cp, cl);
        LinearLayout mw = baseRow(-1, 0, "Match Wallpaper");
        final Switch ms = new Switch(this);
        mw.addView(ms, new LinearLayout.LayoutParams(dpi(51), dpi(31)));
        panel.addView(hairline(16));
        panel.addView(mw);
        panel.addView(hairline(16));
        LinearLayout dr = baseRow(-1, 0, "Use Default");
        ((TextView) dr.getChildAt(0)).setTextColor(ACCENT);
        dr.setBackground(pressable());
        panel.addView(dr);
        wrap.addView(panel);

        final String wkey = key + "_wp";
        final Runnable show = new Runnable() { public void run() {
            int v = get(key, def);
            boolean wp = get(wkey, 0) == 1;
            int c = v == -1 ? shown : v;
            GradientDrawable g = new GradientDrawable(); g.setShape(GradientDrawable.OVAL); g.setColor(c);
            g.setStroke(Math.max(1, dpi(1)), 0x55FFFFFF);
            sw.setBackground(g);
            det.setText(wp ? "Wallpaper" : v == def ? "Default" : String.format("#%06X", c & 0xFFFFFF));
            cp.set(c);
            cp.setAlpha(wp ? 0.35f : 1f);
            ms.set(wp, true);
        }};
        r.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            panel.setVisibility(panel.getVisibility() == View.GONE ? View.VISIBLE : View.GONE);
        }});
        cp.listener = new ColorPick.Listener() { public void changed(int c, boolean done) {
            GradientDrawable g = new GradientDrawable(); g.setShape(GradientDrawable.OVAL); g.setColor(c);
            sw.setBackground(g);
            if (!done) return;
            if (!put(key, c) || !put(wkey, 0)) { fail(); return; }
            show.run();
        }};
        ms.listener = new Switch.Listener() { public void changed(boolean on) {
            if (!put(wkey, on ? 1 : 0)) { fail(); return; }
            show.run();
        }};
        mw.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { ms.toggle(); } });
        dr.setOnClickListener(new View.OnClickListener() { public void onClick(View x) {
            if (!put(key, def) || !put(wkey, 0)) { fail(); return; }
            show.run();
        }});
        show.run();
        Runnable reset = new Runnable() { public void run() { put(key, def); put(wkey, 0); show.run(); } };
        reg(reset); longReset(r, reset);
        add(card, wrap, false);
    }
    View hairline(int inset) {
        FrameLayout sep = new FrameLayout(this);
        View line = new View(this); line.setBackgroundColor(SEP);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, 1); lp.leftMargin = dpi(inset);
        sep.addView(line, lp);
        sep.setLayoutParams(new LinearLayout.LayoutParams(-1, 1));
        return sep;
    }

    void hideKeyboard(View v) {
        try { ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(v.getWindowToken(), 0); } catch (Throwable ignored) {}
    }

    // ================================================================ screens
    TextView dClock, dFp, dIcons, dWx, dMat;
    final ArrayList<AnimatedImageDrawable> anims = new ArrayList<>();
    final FrameLayout[] cards = new FrameLayout[FILES.length];
    final View[] checks = new View[FILES.length];
    int sel;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().setBackgroundDrawable(new ColorDrawable(BG));
        sel = Math.max(0, Math.min(FILES.length - 1, get("aodwp_fp_style", 1)));

        stack = new FrameLayout(this);
        stack.setBackgroundColor(BG);
        stack.setFitsSystemWindows(true);

        final Page home = page("Customize", null);
        pages.add(home);
        stack.addView(home.root, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout lock = group(home, "Lock Screen", null);
        dClock = navRow(lock, Tile.CLOCK, 0xFF5E5CE6, "Clock", new Runnable() { public void run() { push(clockPage()); } });
        dFp = navRow(lock, Tile.PRINT, 0xFFFF375F, "Fingerprint", new Runnable() { public void run() { push(fpPage()); } });
        LinearLayout hs = group(home, "Home Screen", null);
        dIcons = navRow(hs, Tile.GRID, 0xFF0A84FF, "Icons & Folders", new Runnable() { public void run() { push(iconsPage()); } });
        LinearLayout fx = group(home, "Effects", "Settings apply within a second. Long-press any control to put it back to its default.");
        dWx = navRow(fx, Tile.CLOUD, 0xFF32ADE6, "Weather", new Runnable() { public void run() { push(weatherPage()); } });
        dMat = navRow(fx, Tile.WEAVE, 0xFFA2845E, "Materials", new Runnable() { public void run() { push(materialsPage()); } });
        LinearLayout rs = group(home, null, null);
        actionRow(rs, "Reset All Settings", RED, new Runnable() { public void run() {
            confirm("Reset all settings?", "Every setting in this app goes back to its default.", "Reset All", new Runnable() { public void run() {
                buildAll();
                for (Runnable r : allResets) try { r.run(); } catch (Throwable ignored) {}
                try { Settings.Global.putString(getContentResolver(), "aodwp_fp_char", null); } catch (Throwable ignored) {}
                put("aodwp_fp_style", 1); sel = 1;
                details();
                Toast.makeText(Picker.this, "All settings back to default", Toast.LENGTH_SHORT).show();
            }});
        }});
        home.onShow = new Runnable() { public void run() { details(); } };
        details();
        setContentView(stack);
    }

    /** Builds every page once (off screen) so "Reset All" reaches each control's reset. */
    boolean builtAll;
    void buildAll() {
        if (builtAll) return;
        builtAll = true;
        if (clockP == null) clockPage();
        if (fpP == null) fpPage();
        if (iconsP == null) iconsPage();
        if (wxP == null) weatherPage();
        if (matP == null) materialsPage();
    }

    void details() {
        if (dClock == null) return;
        dClock.setText(get("aodwp_clock_depth", 0) == 1 ? "Depth" : "In Front");
        dFp.setText(NAMES[Math.max(0, Math.min(NAMES.length - 1, get("aodwp_fp_style", 1)))]);
        dIcons.setText(get("aodwp_hicons", 1) == 1 ? "ColorOS" : "Stock");
        int w = get("aodwp_wx", 0);
        dWx.setText(new String[]{"Off", "Snow", "Rain", "Glass"}[Math.max(0, Math.min(3, w))]);
        int on = 0; for (String k : Mat.KEY) if (get(k, 0) != 0) on++;
        dMat.setText(on == 0 ? "Off" : on + " On");
        for (Runnable r : matDetails) r.run();
    }

    // ---------------------------------------------------------------- lock clock
    Page clockP; TextView depthStatus;
    Page clockPage() {
        if (clockP != null) { resetPos(clockP); return clockP; }
        final Page p = page("Clock", "Customize");
        building = p;
        LinearLayout c = group(p, "Depth Effect", null);
        segRow(c, null, "aodwp_clock_depth", new String[]{"In Front", "Behind Subject"}, seq(2), 0, null);
        sliderRow(c, "Depth Cut", "aodwp_clock_depth_cut", 50, 15, 95, PCT);
        depthStatus = footer("");
        p.body.addView(depthStatus);
        TextView ex = footer("On still wallpapers the clock slides behind the photo's subject on the lock screen and stays in front on the AOD. Lower cut puts more of the clock behind.");
        p.body.addView(ex);
        refreshStatus();

        LinearLayout l = group(p, "Layout", null);
        navRow(l, -1, 0, "Place and Stretch", new Runnable() { public void run() {
            try { openClockEditor(); } catch (Throwable t) { Toast.makeText(Picker.this, "Editor failed: " + t, Toast.LENGTH_LONG).show(); }
        }});
        sliderRow(l, "Size", "aodwp_cos_clock_size", CosClock.SIZE_PERMILLE, 100, 700, RAW);
        sliderRow(l, "Height", "aodwp_cos_clock_hght", CosClock.H_LOCK, 60, 1000, RAW);
        sliderRow(l, "Width", "aodwp_cos_clock_xs", 1000, 400, 2500, PERMILLE);
        reg(new Runnable() { public void run() { put("aodwp_cos_clock_dx", 0); put("aodwp_cos_clock_top", 128); } });

        LinearLayout hc = group(p, "Home Screen", "The clock also sits at the top of your first home page. Unlocking shrinks the lock-screen clock into it.");
        switchRow(hc, "Home Screen Clock", "aodwp_cos_hclock", 0, null);
        sliderRow(hc, "Home Clock Height", "aodwp_cos_hclock_hght", HomeClock.H_HOME, 1, 600, RAW);

        LinearLayout st = group(p, "Style", "Glass is the HyperOS 4 look: tall thin digits you can see through, with a bright edge. Adaptive is Solid, coloured from the wallpaper behind the clock (dark digits on light wallpapers), like ColorOS.");
        segRow(st, null, "aodwp_cos_clock_style", new String[]{"Solid", "Glass", "Adaptive"}, seq(3), 0, new Runnable() { public void run() {
            // the HyperOS 4 proportions (measured on the reference: digits ~4.5x taller than wide, edge to edge, touching)
            String[] k = {"aodwp_cos_clock_wght", "aodwp_cos_clock_hght", "aodwp_cos_clock_xs", "aodwp_cos_clock_track", "aodwp_cos_clock_size"};
            int[] glass = {900, 1000, 1000, 0, 250};      // v117: the module's own glass digits, sized on the reference
            int[] solid = {560, CosClock.H_LOCK, 1000, 0, CosClock.SIZE_PERMILLE};
            boolean g = get("aodwp_cos_clock_style", 0) == 1;
            // v140: Adaptive is the Solid clock (own colours): restore the solid proportions only when leaving Glass
            boolean was = get("aodwp_cos_clock_style_was", -1) == 1 || (get("aodwp_cos_clock_style_was", -1) == -1 && get("aodwp_cos_clock_wght", 560) == glass[0] && get("aodwp_cos_clock_hght", CosClock.H_LOCK) == glass[1]);
            for (int i = 0; i < k.length; i++) {
                if (g) { if (!was) put(k[i] + "_solid", get(k[i], solid[i])); put(k[i], glass[i]); }
                else if (was) put(k[i], get(k[i] + "_solid", solid[i]));
            }
            put("aodwp_cos_clock_style_was", g ? 1 : 0);
        }});
        sliderRow(st, "Weight", "aodwp_cos_clock_wght", 560, 1, 1000, RAW);
        sliderRow(st, "Spacing", "aodwp_cos_clock_track", 0, -400, 200, SIGNED);
        switchRow(st, "Red First Digit (Glass)", "aodwp_cos_clock_glass_accent", 0, null);
        switchRow(st, "Real Glass", "aodwp_cos_clock_glass_real", 1, null);
        sliderRow(st, "Refraction", "aodwp_cos_clock_glass_refr", 10, 0, 40, RAW);
        sliderRow(st, "Glass Fill", "aodwp_cos_clock_glass_fill", 40, 0, 100, PCT);
        sliderRow(st, "Glass Edge", "aodwp_cos_clock_glass_rim", 55, 0, 100, PCT);
        sliderRow(st, "Edge Width", "aodwp_cos_clock_glass_w", 50, 10, 200, RAW);

        LinearLayout gz = group(p, "Adaptive & Glaze", "For the Adaptive style. Glaze shows the wallpaper frosted through the digits, like ColorOS 17, on the AOD, lock and home clocks.");
        switchRow(gz, "Glaze", "aodwp_cos_adapt_glaze", 1, null);
        sliderRow(gz, "Wallpaper Detail", "aodwp_cos_adapt_glaze_t", 71, 0, 200, PCT);
        sliderRow(gz, "Frost", "aodwp_cos_adapt_glaze_frost", 31, 5, 150, RAW);
        sliderRow(gz, "Edge Glow", "aodwp_cos_adapt_glaze_rim", 7, 0, 50, PCT);
        sliderRow(gz, "Digit Opacity", "aodwp_cos_adapt_glaze_a", 90, 30, 100, PCT);
        sliderRow(gz, "Dark Digit Opacity", "aodwp_cos_adapt_alpha_dark", 93, 30, 100, PCT);
        sliderRow(gz, "Light Sweep", "aodwp_cos_adapt_sweep", 60, 0, 100, PCT);
        sliderRow(gz, "Halo", "aodwp_cos_adapt_shadow", 0, 0, 200, PCT);

        LinearLayout col = group(p, "Colour", null);
        colorRow(col, "First Digit", "aodwp_cos_clock_accent", CosClock.RED, CosClock.RED);
        colorRow(col, "Other Digits", "aodwp_cos_clock_main", -1, 0xFFF4F4F6);
        matRow(col, Mat.CLOCK, "Material");

        LinearLayout sc = group(p, "Scene Lighting", "The wallpaper tints the clock, bleeds onto its edges and lights it from its bright side, with a soft shadow.");
        switchRow(sc, "Scene Lighting", "aodwp_clock_scene", 0, null);
        sliderRow(sc, "Colour Match", "aodwp_clock_scene_tint", 55, 0, 100, PCT);
        sliderRow(sc, "Light Wrap", "aodwp_clock_scene_wrap", 35, 0, 100, PCT);
        sliderRow(sc, "Direction & Shadow", "aodwp_clock_scene_dir", 60, 0, 100, PCT);
        resetRow(p, "Clock Settings");
        p.onShow = new Runnable() { public void run() { refreshStatus(); } };
        building = null;
        clockP = p;
        return p;
    }
    void resetPos(Page p) { p.root.setTranslationX(0); p.root.setAlpha(1f); p.root.setVisibility(View.VISIBLE); p.sv.scrollTo(0, 0); }

    void refreshStatus() {
        if (depthStatus == null) return;
        String st = getS("aodwp_clock_depth_status");
        depthStatus.setText("Status: " + (st == null ? "not started (lock once with the depth effect on)" : st));
    }

    // ---------------------------------------------------------------- fingerprint
    Page fpP;
    Page fpPage() {
        if (fpP != null) { resetPos(fpP); return fpP; }
        final Page p = page("Fingerprint", "Customize");
        building = p;
        TextView h = text("ANIMATION", 13, SEC, 400);
        h.setLetterSpacing(0.03f);
        h.setPadding(dpi(16), dpi(26), dpi(16), dpi(9));
        p.body.addView(h);

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int gap = dpi(12), cell = (screenW - dpi(32) - gap) / 2;
        LinearLayout row = null;
        for (int n = 0; n < ORDER.length; n++) {
            final int i = ORDER[n];
            if (n % 2 == 0) {
                row = new LinearLayout(this);
                LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, -2);
                rl.bottomMargin = dpi(14);
                p.body.addView(row, rl);
            }
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            FrameLayout card = new FrameLayout(this);
            cards[i] = card;
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int ip = dpi(8); iv.setPadding(ip, ip, ip, ip);
            try {
                Drawable d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(getAssets(), FILES[i] + "_press.webp"));
                if (d instanceof AnimatedImageDrawable) {
                    AnimatedImageDrawable a = (AnimatedImageDrawable) d;
                    a.setRepeatCount(AnimatedImageDrawable.REPEAT_INFINITE);
                    anims.add(a);
                }
                iv.setImageDrawable(d);
            } catch (Throwable t) { }
            card.addView(iv, new FrameLayout.LayoutParams(-1, -1));
            View chk = new Check(this);
            checks[i] = chk;
            FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(dpi(24), dpi(24), Gravity.TOP | Gravity.END);
            cp.setMargins(0, dpi(10), dpi(10), 0);
            card.addView(chk, cp);
            card.setClipToOutline(true);
            col.addView(card, new LinearLayout.LayoutParams(cell, cell));
            TextView name = text(NAMES[i], 13, LABEL, 500);
            name.setPadding(0, dpi(8), 0, 0);
            col.addView(name);
            col.setOnTouchListener(new View.OnTouchListener() { public boolean onTouch(View v, MotionEvent e) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(120).setInterpolator(EASE).start();
                else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) v.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(EASE).start();
                return false;
            }});
            col.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); choose(i); } });
            LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0, -2, 1f);
            if (n % 2 == 0) cl.rightMargin = gap;
            row.addView(col, cl);
        }
        paintCards();

        LinearLayout ic = group(p, "Lock Screen Icon", "A character shown instead of the fingerprint icon. Leave it empty to use the style's own icon.");
        charRow(ic);
        colorRow(ic, "Colour", "aodwp_fp_color", -1, 0xFFFFFFFF);
        matRow(ic, Mat.FP, "Material");
        LinearLayout sz = group(p, "Size", null);
        sliderRow(sz, "Ring", "aodwp_fp_size", 1000, 500, 1400, PERMILLE);
        sliderRow(sz, "Icon", "aodwp_fp_icon_scale", 120, 60, 200, PCT);
        reg(new Runnable() { public void run() { if (put("aodwp_fp_style", 1)) { sel = 1; paintCards(); } } });
        resetRow(p, "Fingerprint Settings");
        p.onShow = new Runnable() { public void run() { for (AnimatedImageDrawable a : anims) a.start(); } };
        p.onHide = new Runnable() { public void run() { for (AnimatedImageDrawable a : anims) a.stop(); } };
        building = null;
        fpP = p;
        return p;
    }

    void charRow(LinearLayout card) {
        LinearLayout r = baseRow(-1, 0, "Character");
        final EditText e = new EditText(this);
        String cur = getS("aodwp_fp_char");
        e.setText(cur == null ? "\u685c" : ("none".equals(cur) ? "" : cur));
        e.setHint("Fingerprint");
        e.setHintTextColor(TER);
        e.setTextColor(SEC);
        e.setTextSize(17);
        e.setTypeface(tf(400));
        e.setBackground(null);
        e.setPadding(0, 0, 0, 0);
        e.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_TEXT);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        r.addView(e, new LinearLayout.LayoutParams(dpi(150), -2));
        final Runnable save = new Runnable() { public void run() {
            String s = e.getText().toString().trim();
            boolean done;
            try { done = Settings.Global.putString(getContentResolver(), "aodwp_fp_char", s.isEmpty() ? "none" : s); } catch (Throwable x) { done = false; }
            if (!done) fail();
        }};
        e.setOnEditorActionListener(new TextView.OnEditorActionListener() { public boolean onEditorAction(TextView v, int a, KeyEvent k) {
            save.run(); hideKeyboard(v); v.clearFocus(); return true;
        }});
        e.setOnFocusChangeListener(new View.OnFocusChangeListener() { public void onFocusChange(View v, boolean f) { if (!f) save.run(); } });
        r.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
            e.requestFocus(); e.setSelection(e.getText().length());
            try { ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(e, 0); } catch (Throwable ignored) {}
        }});
        reg(new Runnable() { public void run() {
            try { Settings.Global.putString(getContentResolver(), "aodwp_fp_char", null); } catch (Throwable ignored) {}
            e.setText("\u685c");
        }});
        add(card, r, false);
    }

    void choose(int i) {
        if (put("aodwp_fp_style", i)) { sel = i; put("aodwp_fp", 1); paintCards(); }
        else Toast.makeText(this, "Couldn't save. Run: adb shell pm grant com.adrien.aodwallpaper2 android.permission.WRITE_SECURE_SETTINGS", Toast.LENGTH_LONG).show();
    }

    void paintCards() {
        for (int i = 0; i < cards.length; i++) {
            if (cards[i] == null) continue;
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(18));
            g.setColor(CELL);
            if (i == sel) g.setStroke(dpi(3), ACCENT);
            cards[i].setBackground(g);
            final View c = checks[i];
            if (i == sel) { c.setScaleX(0.4f); c.setScaleY(0.4f); c.setAlpha(0f); c.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(320).setInterpolator(new android.view.animation.OvershootInterpolator(2f)).start(); }
            else { c.animate().cancel(); c.setAlpha(0f); }
        }
    }

    // ---------------------------------------------------------------- home icons
    Page iconsP;
    Page iconsPage() {
        if (iconsP != null) { resetPos(iconsP); return iconsP; }
        Page p = page("Icons & Folders", "Customize");
        building = p;
        LinearLayout a = group(p, "Icon Pack", "ColorOS 17 icons: OPPO's monochrome glyphs on frosted tiles.");
        switchRow(a, "ColorOS Icons", "aodwp_hicons", 1, null);
        sliderRow(a, "Glyph Size", "aodwp_cos_icon_fill", 60, 35, 85, PCT);
        sliderRow(a, "Frosted Blur", "aodwp_cos_tile_blur", 0, 0, 100, PCT);
        LinearLayout c = group(p, "Colours", null);
        colorRow(c, "Icon Tint", "aodwp_hicons_tint", -1, 0xff3a3c42);
        colorRow(c, "Tile", "aodwp_cos_tile_color", -1, 0xffe9eaee);
        matRow(c, Mat.TILE, "Tile Material");
        LinearLayout f = group(p, "Folders", null);
        segRow(f, null, "aodwp_bglass", new String[]{"Dark", "Glass"}, seq(2), 1, null);
        matRow(f, Mat.FOLD, "Glass Material");
        resetRow(p, "Icon Settings");
        building = null;
        iconsP = p;
        return p;
    }

    // ---------------------------------------------------------------- weather
    Page wxP;
    Page weatherPage() {
        if (wxP != null) { resetPos(wxP); return wxP; }
        Page p = page("Weather", "Customize");
        building = p;
        final LinearLayout opts = new LinearLayout(this);
        LinearLayout m = group(p, "Effect", "Snow settles on the clock, notifications, icons and widgets. Rain streaks past and splashes on them. Glass runs drops down the screen and refracts what's behind.");
        final Runnable enable = new Runnable() { public void run() {
            boolean on = get("aodwp_wx", 0) != 0;
            opts.animate().alpha(on ? 1f : 0.35f).setDuration(220).start();
            setEnabledDeep(opts, on);
        }};
        segRow(m, null, "aodwp_wx", new String[]{"Off", "Snow", "Rain", "Glass"}, seq(4), 0, new Runnable() { public void run() {
            enable.run();
            int w = get("aodwp_wx", 0);
            if (w != 0) put("aodwp_wx_last", w);        // the Essential Key brings back the last effect picked
        }});
        opts.setOrientation(LinearLayout.VERTICAL);
        p.body.addView(opts);
        // the option groups live in opts, dimmed and disabled while the effect is off
        LinearLayout w = groupInto(opts, "Where");
        segRow(w, null, "aodwp_wx_where", new String[]{"Lock", "Home", "Both"}, new int[]{1, 2, 3}, 3, null);
        LinearLayout s = groupInto(opts, "Look");
        sliderRow(s, "Intensity", "aodwp_wx_amt", 55, 5, 100, PCT);
        sliderRow(s, "Wind", "aodwp_wx_wind", 6, -50, 50, SIGNED);
        switchRow(s, "Snow Piles Up", "aodwp_wx_pile", 1, null);
        switchRow(s, "Depth Layers", "aodwp_wx_depth", 1, null);
        switchRow(s, "Refractive Drops", "aodwp_wx_refract", 1, null);
        opts.addView(footer("Depth layers put far flakes and streaks behind the UI and out-of-focus ones in front. Refractive drops bend the light of what's behind them on the GPU, like real water: turn it off for plain drops. Negative wind blows from the right."));
        LinearLayout ek = group(p, "Essential Key", "A press turns the effect on or off: the last one you used, rain by default, with a tap of haptics. While this is on, the key no longer opens Essential Space. Takes effect after a reboot.");
        switchRow(ek, "Toggle Weather", "aodwp_ekey_wx", 1, null);
        LinearLayout ad = group(p, "Always-On Display", "Now and then a single drop slides down the clock on the AOD while it rains. It's only drawn while it moves.");
        switchRow(ad, "Drops on the Clock", "aodwp_wx_aod", 1, null);
        enable.run();
        resetRow(p, "Weather Settings");
        building = null;
        wxP = p;
        return p;
    }
    LinearLayout groupInto(LinearLayout parent, String header) {
        TextView h = text(header.toUpperCase(), 13, SEC, 400);
        h.setLetterSpacing(0.03f);
        h.setPadding(dpi(16), dpi(26), dpi(16), dpi(7));
        parent.addView(h);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable g = new GradientDrawable(); g.setColor(CELL); g.setCornerRadius(dp(12));
        card.setBackground(g); card.setClipToOutline(true);
        parent.addView(card, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }
    static void setEnabledDeep(View v, boolean on) {
        v.setEnabled(on);
        if (v instanceof ViewGroup) { ViewGroup g = (ViewGroup) v; for (int i = 0; i < g.getChildCount(); i++) setEnabledDeep(g.getChildAt(i), on); }
    }

    // ---------------------------------------------------------------- clock editor (full screen)
    void openClockEditor() {
        final android.app.Dialog dlg = new android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        final FrameLayout fl = new FrameLayout(this);
        fl.setBackgroundColor(0xFF0E0F12);
        final TextView info = text("", 13, SEC, 400);
        info.setGravity(Gravity.CENTER);
        final ClockEdit ed = new ClockEdit(this, new ClockEdit.Store() {
            public int get(String k, int d) { return Picker.this.get(k, d); }
            public boolean put(String k, int v) { return Picker.this.put(k, v); }
            public void changed(String r) { info.setText(r); }
        });
        fl.addView(ed, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setPadding(dpi(16), 0, dpi(16), dpi(18));
        bar.addView(info, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout row = new LinearLayout(this);
        row.setPadding(0, dpi(12), 0, 0);
        TextView reset = pill("Reset", CELL, RED), done = pill("Done", ACCENT, LABEL);
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(0, dpi(50), 1f);
        l1.rightMargin = dpi(12);
        row.addView(reset, l1);
        row.addView(done, new LinearLayout.LayoutParams(0, dpi(50), 1f));
        bar.addView(row);
        fl.addView(bar, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        reset.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { ed.reset(); } });
        done.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { dlg.dismiss(); } });
        info.setText("Drag the clock · side handles stretch · corner or pinch scales");
        dlg.setContentView(fl);
        dlg.show();
    }
    TextView pill(String t, int bg, int fg) {
        TextView b = text(t, 17, fg, 600);
        b.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable(); g.setCornerRadius(dp(14)); g.setColor(bg);
        b.setBackground(g);
        b.setOnTouchListener(dimOnPress());
        return b;
    }

    @Override protected void onResume() {
        super.onResume();
        refreshStatus(); details();
        if (fpP != null && pages.contains(fpP) && pages.get(pages.size() - 1) == fpP) for (AnimatedImageDrawable a : anims) a.start();
    }
    @Override protected void onPause() { super.onPause(); for (AnimatedImageDrawable a : anims) a.stop(); }

    // ================================================================ materials (v89)
    final ArrayList<Runnable> matDetails = new ArrayList<>();
    static final String[] SURF = {"Icon Tiles", "Glass Folders", "Clock Digits", "Fingerprint Character"};
    static final String[] SURF_FOOT = {
        "Baked into each icon tile, over the glyph too, so it reads as printed on the material. Every app gets its own patch of grain. No cost per frame.",
        "Laid on the frosted glass of folders and their previews.",
        "The digits pick up the grain like ink on stock. It fades out as the phone goes to the AOD.",
        "The character becomes a bevelled object made of the material, lit from the top left, with a soft contact shadow."};
    final java.util.concurrent.ExecutorService WORK = java.util.concurrent.Executors.newFixedThreadPool(3);
    final android.graphics.Bitmap[][] swatches = new android.graphics.Bitmap[MatGen.NAMES.length][2];
    final android.graphics.Bitmap[] overlays = new android.graphics.Bitmap[MatGen.NAMES.length];
    static int clampId(int v) { return v < 0 || v >= MatGen.NAMES.length ? 0 : v; }

    /** Row that opens a surface's material choice, showing the current material. */
    void matRow(LinearLayout card, final int where, String title) {
        final TextView d = navRow(card, -1, 0, title, new Runnable() { public void run() { push(choicePage(where)); } });
        Runnable upd = new Runnable() { public void run() { d.setText(MatGen.NAMES[clampId(get(Mat.KEY[where], 0))]); } };
        upd.run();
        matDetails.add(upd);
        reg(new Runnable() { public void run() { put(Mat.KEY[where], 0); put(Mat.AMT[where], Mat.AMT_DEF[where]); } });
    }

    Page matP;
    Page materialsPage() {
        if (matP != null) { resetPos(matP); return matP; }
        Page p = page("Materials", "Customize");
        building = p;
        // a strip of every material, true to size (grain at the screen's own pixel density)
        android.widget.HorizontalScrollView hsv = new android.widget.HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setClipToPadding(false);
        LinearLayout strip = new LinearLayout(this);
        strip.setPadding(0, dpi(14), 0, 0);
        for (int i = 1; i < MatGen.NAMES.length; i++) {
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            ImageView iv = swatchView(i, (i & 1) == 0 ? 1 : 0, 76, 18);
            col.addView(iv, new LinearLayout.LayoutParams(dpi(76), dpi(76)));
            TextView t = text(MatGen.NAMES[i], 12, SEC, 500);
            t.setPadding(0, dpi(7), 0, 0);
            col.addView(t);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.rightMargin = dpi(12);
            strip.addView(col, lp);
        }
        hsv.addView(strip);
        p.body.addView(hsv);

        LinearLayout h = group(p, "Home Screen", null);
        matRow(h, Mat.TILE, "Icon Tiles");
        matRow(h, Mat.FOLD, "Glass Folders");
        LinearLayout l = group(p, "Lock Screen", null);
        matRow(l, Mat.CLOCK, "Clock Digits");
        matRow(l, Mat.FP, "Fingerprint Character");
        LinearLayout w = group(p, "Wallpaper", "Wallpapers are made on the phone at your screen's exact resolution, so every grain lands on a real pixel. Your current wallpaper is saved first and can be restored.");
        navRow(w, -1, 0, "Material Wallpaper", new Runnable() { public void run() { push(wallPage()); } });
        navRow(w, -1, 0, "Print My Wallpaper", new Runnable() { public void run() { push(printPage()); } });
        actionRow(w, "Restore Original Wallpaper", ACCENT, new Runnable() { public void run() { restoreWallpaper(); } });
        p.body.addView(footer("Materials are generated on the phone and lit from the top left, like the tiles and the clock. Long-press a row's strength slider to reset it."));
        resetRow(p, "Materials");
        building = null;
        matP = p;
        return p;
    }

    /** iOS-style single choice list with a live preview of the surface on top, and the strength slider. */
    Page choicePage(final int where) {
        final Page p = page(SURF[where], "Back");
        final ImageView prev = new ImageView(this);
        prev.setScaleType(ImageView.ScaleType.FIT_CENTER);
        GradientDrawable pg = new GradientDrawable(); pg.setCornerRadius(dp(12)); pg.setColor(CELL);
        prev.setBackground(pg); prev.setClipToOutline(true);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, dpi(170));
        plp.topMargin = dpi(16);
        p.body.addView(prev, plp);
        final Runnable refresh = new Runnable() { public void run() { previewInto(prev, where); } };

        LinearLayout c = group(p, "Material", SURF_FOOT[where]);
        final View[] ticks = new View[MatGen.NAMES.length];
        final int cur = clampId(get(Mat.KEY[where], 0));
        for (int i = 0; i < MatGen.NAMES.length; i++) {
            final int id = i;
            LinearLayout r = new LinearLayout(this);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setMinimumHeight(dpi(58));
            r.setPadding(dpi(14), dpi(9), dpi(16), dpi(9));
            ImageView sw = swatchView(i, 0, 36, 9);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dpi(36), dpi(36)); slp.rightMargin = dpi(14);
            r.addView(sw, slp);
            LinearLayout tx = new LinearLayout(this); tx.setOrientation(LinearLayout.VERTICAL);
            tx.addView(text(MatGen.NAMES[i], 17, LABEL, 400));
            if (i > 0) { TextView b = text(MatGen.BLURB[i], 13, SEC, 400); b.setPadding(0, dpi(3), 0, 0); tx.addView(b); }
            r.addView(tx, new LinearLayout.LayoutParams(0, -2, 1f));
            Glyph tk = new Glyph(this, Glyph.TICK, ACCENT);
            tk.setVisibility(i == cur ? View.VISIBLE : View.INVISIBLE);
            ticks[i] = tk;
            r.addView(tk, new LinearLayout.LayoutParams(dpi(18), dpi(14)));
            r.setBackground(pressable());
            r.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                if (!put(Mat.KEY[where], id)) { fail(); return; }
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                for (int k = 0; k < ticks.length; k++) ticks[k].setVisibility(k == id ? View.VISIBLE : View.INVISIBLE);
                refresh.run();
            }});
            addInset(c, r, 64);
        }
        LinearLayout st = group(p, "Strength", null);
        sliderRowL(st, "Strength", Mat.AMT[where], Mat.AMT_DEF[where], 0, 100, PCT, refresh);
        p.onHide = new Runnable() { public void run() { details(); } };
        refresh.run();
        return p;
    }
    void addInset(LinearLayout card, View row, int insetDp) {
        if (card.getChildCount() > 0) card.addView(hairline(insetDp));
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }
    /** sliderRow + a callback after each saved change (live preview). */
    void sliderRowL(LinearLayout card, String title, String key, int def, int min, int max, int f, final Runnable after) {
        sliderRow(card, title, key, def, min, max, f);
        View box = card.getChildAt(card.getChildCount() - 1);
        final Slider sl = findSlider(box);
        if (sl == null) return;
        final Slider.Listener inner = sl.listener;
        sl.listener = new Slider.Listener() {
            public void changing(int v) { inner.changing(v); }
            public void done(int v) { inner.done(v); after.run(); }
        };
    }
    static Slider findSlider(View v) {
        if (v instanceof Slider) return (Slider) v;
        if (v instanceof ViewGroup) { ViewGroup g = (ViewGroup) v; for (int i = 0; i < g.getChildCount(); i++) { Slider s = findSlider(g.getChildAt(i)); if (s != null) return s; } }
        return null;
    }

    /** Rounded swatch of a material at true grain size (rendered 1:1 for its on-screen pixel size). */
    ImageView swatchView(final int id, final int tone, int sizeDp, float radDp) {
        final ImageView iv = new ImageView(this);
        GradientDrawable g = new GradientDrawable(); g.setCornerRadius(dp(radDp)); g.setColor(0xFF2C2C2E);
        g.setStroke(Math.max(1, dpi(0.5f)), 0x33FFFFFF);
        iv.setBackground(g); iv.setClipToOutline(true);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (id == 0) {
            final int n = dpi(sizeDp);
            android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            Paint pp = new Paint(Paint.ANTI_ALIAS_FLAG); pp.setColor(0xFF636366); pp.setStrokeWidth(dp(1.5f));
            c.drawLine(n * 0.28f, n * 0.72f, n * 0.72f, n * 0.28f, pp);
            iv.setImageBitmap(b);
            return iv;
        }
        android.graphics.Bitmap have = swatches[id][tone];
        if (have != null && have.getWidth() == dpi(sizeDp)) { iv.setImageBitmap(have); return iv; }
        final int n = dpi(sizeDp);
        WORK.execute(new Runnable() { public void run() {
            try {
                MatGen.Surf s = MatGen.make(id, n, n, 3);
                final android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(MatGen.colour(s, MatGen.TONES[id][tone], 1), n, n, android.graphics.Bitmap.Config.ARGB_8888);
                swatches[id][tone] = b;
                runOnUiThread(new Runnable() { public void run() { iv.setImageBitmap(b); iv.setAlpha(0f); iv.animate().alpha(1f).setDuration(220).start(); } });
            } catch (Throwable t) { }
        }});
        return iv;
    }

    synchronized android.graphics.Bitmap overlay(int id) {
        if (overlays[id] == null) {
            MatGen.Surf s = MatGen.make(id, 512, 512, 1);
            overlays[id] = android.graphics.Bitmap.createBitmap(MatGen.overlay(s, 1f, 1f, 5), 512, 512, android.graphics.Bitmap.Config.ARGB_8888);
        }
        return overlays[id];
    }

    volatile int previewGen;
    /** Live preview of a surface with its current material (made on the worker, 1:1 pixels). */
    void previewInto(final ImageView iv, final int where) {
        final int gen = ++previewGen;
        final int id = clampId(get(Mat.KEY[where], 0));
        final float amt = Math.max(0, Math.min(100, get(Mat.AMT[where], Mat.AMT_DEF[where]))) / 100f;
        final int tileCol = get("aodwp_cos_tile_color", -1), tint = get("aodwp_hicons_tint", -1);
        final int accent = get("aodwp_cos_clock_accent", CosClock.RED), main = get("aodwp_cos_clock_main", -1);
        final String chr0 = getS("aodwp_fp_char");
        final int w = Math.max(dpi(200), getResources().getDisplayMetrics().widthPixels - dpi(32)), h = dpi(170);
        WORK.execute(new Runnable() { public void run() {
            try {
                if (gen != previewGen) return;
                final android.graphics.Bitmap b = makePreview(where, id, amt, w, h, tileCol, tint, accent, main, chr0);
                runOnUiThread(new Runnable() { public void run() { if (gen == previewGen) iv.setImageBitmap(b); } });
            } catch (Throwable t) { }
        }});
    }

    android.graphics.Bitmap makePreview(int where, int id, float amt, int w, int h, int tileCol, int tint, int accent, int main, String chr0) {
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new android.graphics.LinearGradient(0, 0, w, h, new int[]{0xFF2B3C4F, 0xFF1A2230, 0xFF0D1015}, null, android.graphics.Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(new android.graphics.RadialGradient(w * 0.2f, h * 0.1f, w * 0.6f, 0x332F8FA8, 0x002F8FA8, android.graphics.Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
        Paint mp = null;
        if (id != 0) {
            android.graphics.BitmapShader sh = new android.graphics.BitmapShader(overlay(id), android.graphics.Shader.TileMode.REPEAT, android.graphics.Shader.TileMode.REPEAT);
            mp = new Paint(Paint.ANTI_ALIAS_FLAG); mp.setShader(sh); mp.setAlpha(Math.round(255 * amt));
        }
        float d = dp(1);
        if (where == Mat.TILE) {
            float s = 62 * d, gap = 22 * d, x0 = (w - (3 * s + 2 * gap)) / 2f, y0 = (h - s) / 2f - 8 * d;
            int body = tileCol == -1 ? 0xFFE9EAEE : (tileCol | 0xFF000000), gl = tint == -1 ? 0xFF3A3C42 : (tint | 0xFF000000);
            for (int i = 0; i < 3; i++) {
                RectF r = new RectF(x0 + i * (s + gap), y0, x0 + i * (s + gap) + s, y0 + s);
                float rad = s * 0.3f;
                p.setColor(0xFF000000); p.setShadowLayer(s * 0.06f, 0, s * 0.03f, 0x55000000);
                c.drawRoundRect(r, rad, rad, p); p.clearShadowLayer();
                p.setColor(body); c.drawRoundRect(r, rad, rad, p);
                p.setColor(gl); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(s * 0.07f); p.setStrokeCap(Paint.Cap.ROUND);
                float cx = r.centerX(), cy = r.centerY(), q = s * 0.2f;
                if (i == 0) c.drawCircle(cx, cy, q, p);
                else if (i == 1) { c.drawRoundRect(new RectF(cx - q, cy - q, cx + q, cy + q), q * 0.3f, q * 0.3f, p); }
                else { c.drawLine(cx - q, cy + q * 0.6f, cx, cy - q * 0.8f, p); c.drawLine(cx, cy - q * 0.8f, cx + q, cy + q * 0.6f, p); }
                p.setStyle(Paint.Style.FILL);
                if (mp != null) { int sv = c.save(); android.graphics.Path clip = new android.graphics.Path(); clip.addRoundRect(r, rad, rad, android.graphics.Path.Direction.CW); c.clipPath(clip); c.drawRect(r, mp); c.restoreToCount(sv); }
                Paint lp = new Paint(Paint.ANTI_ALIAS_FLAG); lp.setTextSize(12 * getResources().getDisplayMetrics().scaledDensity); lp.setColor(0xDDFFFFFF); lp.setTextAlign(Paint.Align.CENTER);
                c.drawText(new String[]{"Camera", "Notes", "Maps"}[i], r.centerX(), r.bottom + 18 * d, lp);
            }
        } else if (where == Mat.FOLD) {
            RectF r = new RectF(w / 2f - 46 * d, h / 2f - 52 * d, w / 2f + 46 * d, h / 2f + 40 * d);
            float rad = 22 * d;
            p.setColor(0x47FFFFFF); c.drawRoundRect(r, rad, rad, p);
            if (mp != null) { int sv = c.save(); android.graphics.Path clip = new android.graphics.Path(); clip.addRoundRect(r, rad, rad, android.graphics.Path.Direction.CW); c.clipPath(clip); c.drawRect(r, mp); c.restoreToCount(sv); }
            p.setColor(0xCCFFFFFF);
            float s = 26 * d, g = 9 * d, ox = r.centerX() - s - g / 2, oy = r.top + 16 * d;
            for (int i = 0; i < 4; i++) { RectF q = new RectF(ox + (i % 2) * (s + g), oy + (i / 2) * (s + g), ox + (i % 2) * (s + g) + s, oy + (i / 2) * (s + g) + s); c.drawRoundRect(q, s * 0.3f, s * 0.3f, p); }
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(1.2f * d); p.setColor(0x66FFFFFF); c.drawRoundRect(r, rad, rad, p); p.setStyle(Paint.Style.FILL);
            Paint lp = new Paint(Paint.ANTI_ALIAS_FLAG); lp.setTextSize(12 * getResources().getDisplayMetrics().scaledDensity); lp.setColor(0xDDFFFFFF); lp.setTextAlign(Paint.Align.CENTER);
            c.drawText("Utilities", r.centerX(), r.bottom + 18 * d, lp);
        } else if (where == Mat.CLOCK) {
            Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
            tp.setTypeface(Typeface.create(Typeface.SANS_SERIF, 800, false));
            tp.setTextSize(h * 0.72f);
            String a = "1", rest = "0:45";
            float wa = tp.measureText(a), wr = tp.measureText(rest), x = (w - wa - wr) / 2f, base = h * 0.78f;
            int[] mc = main == -1 ? new int[]{0xFFF4F4F6, 0xFFB4B8C1} : Tone.pair(main);
            tp.setShader(new android.graphics.LinearGradient(0, base - h * 0.55f, 0, base, accent, accent, android.graphics.Shader.TileMode.CLAMP));
            c.drawText(a, x, base, tp);
            tp.setShader(new android.graphics.LinearGradient(0, base - h * 0.55f, 0, base, mc[0], mc[1], android.graphics.Shader.TileMode.CLAMP));
            c.drawText(rest, x + wa, base, tp);
            if (mp != null) { mp.setTypeface(tp.getTypeface()); mp.setTextSize(tp.getTextSize()); c.drawText(a, x, base, mp); c.drawText(rest, x + wa, base, mp); }
        } else {
            String t = chr0 == null ? "\u685c" : ("none".equals(chr0) || chr0.trim().isEmpty() ? "\u685c" : chr0.trim());
            int n = Math.round(h * 0.92f);
            android.graphics.Bitmap m = android.graphics.Bitmap.createBitmap(n, n, android.graphics.Bitmap.Config.ARGB_8888);
            Canvas mc = new Canvas(m);
            Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG); tp.setColor(Color.WHITE);
            tp.setTypeface(Typeface.create(Typeface.SANS_SERIF, 700, false)); tp.setTextAlign(Paint.Align.CENTER);
            float size = n * 0.74f; tp.setTextSize(size);
            float tw = tp.measureText(t); if (tw > n * 0.86f) { size *= n * 0.86f / tw; tp.setTextSize(size); }
            android.graphics.Rect rb = new android.graphics.Rect(); tp.getTextBounds(t, 0, t.length(), rb);
            mc.drawText(t, n / 2f, n / 2f - rb.exactCenterY(), tp);
            android.graphics.Bitmap obj;
            if (id == 0) { tp.setShadowLayer(n * 0.027f, 0, n * 0.008f, 0x55000000); m.eraseColor(0); mc.drawText(t, n / 2f, n / 2f - rb.exactCenterY(), tp); obj = m; }
            else {
                int[] px = new int[n * n]; m.getPixels(px, 0, n, 0, 0, n, n);
                obj = android.graphics.Bitmap.createBitmap(MatGen.object(px, n, id, MatGen.TONES[id][0], 11, amt), n, n, android.graphics.Bitmap.Config.ARGB_8888);
            }
            c.drawBitmap(obj, (w - n) / 2f, (h - n) / 2f, null);
        }
        return b;
    }

    // ---------------------------------------------------------------- wallpapers
    static final int[] WALL_MATS = {MatGen.PAPER, MatGen.LINEN, MatGen.CANVAS, MatGen.FELT, MatGen.LEATHER, MatGen.STONE, MatGen.ALU};
    static final int[] PRINT_MATS = {MatGen.PAPER, MatGen.CANVAS, MatGen.LINEN};

    Page wallPage() {
        Page p = page("Material Wallpaper", "Back");
        TextView intro = footer("Tap one to set it on the home and lock screens.");
        intro.setPadding(dpi(16), dpi(14), dpi(16), dpi(4));
        p.body.addView(intro);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int gap = dpi(12), cw = (screenW - dpi(32) - gap) / 2, chh = Math.round(cw * 2.05f);
        LinearLayout row = null; int n = 0;
        for (final int id : WALL_MATS) for (int tone = 0; tone < 2; tone++) {
            final int tn = tone;
            if (n % 2 == 0) { row = new LinearLayout(this); LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, -2); rl.topMargin = dpi(14); p.body.addView(row, rl); }
            LinearLayout col = new LinearLayout(this); col.setOrientation(LinearLayout.VERTICAL);
            final ImageView iv = new ImageView(this);
            GradientDrawable g = new GradientDrawable(); g.setCornerRadius(dp(16)); g.setColor(0xFF2C2C2E);
            iv.setBackground(g); iv.setClipToOutline(true); iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            col.addView(iv, new LinearLayout.LayoutParams(cw, chh));
            TextView t = text(MatGen.NAMES[id], 15, LABEL, 600); t.setPadding(dpi(4), dpi(8), 0, 0); col.addView(t);
            TextView s = text(MatGen.TONE_NAMES[id][tone], 13, SEC, 400); s.setPadding(dpi(4), dpi(2), 0, 0); col.addView(s);
            final int fcw = cw, fch = chh;
            WORK.execute(new Runnable() { public void run() {
                try {
                    MatGen.Surf sf = MatGen.make(id, fcw, fch, 4);
                    final android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(MatGen.colour(sf, MatGen.TONES[id][tn], 2), fcw, fch, android.graphics.Bitmap.Config.ARGB_8888);
                    runOnUiThread(new Runnable() { public void run() { iv.setImageBitmap(b); iv.setAlpha(0f); iv.animate().alpha(1f).setDuration(260).start(); } });
                } catch (Throwable x) { }
            }});
            col.setOnTouchListener(pressScale());
            col.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                confirm("Set " + MatGen.NAMES[id] + " (" + MatGen.TONE_NAMES[id][tn] + ")?", "It becomes your home and lock screen wallpaper. Your current wallpaper is saved so you can restore it.", "Set Wallpaper", new Runnable() { public void run() { applyMaterialWallpaper(id, tn); } });
            }});
            LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0, -2, 1f);
            if (n % 2 == 0) cl.rightMargin = gap;
            row.addView(col, cl);
            n++;
        }
        return p;
    }

    volatile android.graphics.Bitmap printSrc;   // read once per visit (su), reused while the strength changes
    Page printPage() {
        printSrc = null;
        final Page p = page("Print My Wallpaper", "Back");
        p.body.addView(footer("Your wallpaper as if printed on the material: ink-soft blacks, the stock's tone, and its relief at true scale."));
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int gap = dpi(10), cw = (screenW - dpi(32) - 2 * gap) / 3, chh = Math.round(cw * 2.1f);
        LinearLayout row = new LinearLayout(this);
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, -2); rl.topMargin = dpi(16);
        p.body.addView(row, rl);
        final ImageView[] ivs = new ImageView[PRINT_MATS.length];
        for (int i = 0; i < PRINT_MATS.length; i++) {
            final int id = PRINT_MATS[i];
            LinearLayout col = new LinearLayout(this); col.setOrientation(LinearLayout.VERTICAL); col.setGravity(Gravity.CENTER_HORIZONTAL);
            ImageView iv = new ImageView(this);
            GradientDrawable g = new GradientDrawable(); g.setCornerRadius(dp(14)); g.setColor(0xFF2C2C2E);
            iv.setBackground(g); iv.setClipToOutline(true); iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            ivs[i] = iv;
            col.addView(iv, new LinearLayout.LayoutParams(cw, chh));
            TextView t = text(MatGen.NAMES[id], 14, LABEL, 600); t.setPadding(0, dpi(8), 0, 0); col.addView(t);
            col.setOnTouchListener(pressScale());
            col.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                confirm("Print on " + MatGen.NAMES[id] + "?", "Your current wallpaper is saved first, so you can restore it.", "Print", new Runnable() { public void run() { applyPrint(id); } });
            }});
            LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0, -2, 1f);
            if (i < PRINT_MATS.length - 1) cl.rightMargin = gap;
            row.addView(col, cl);
        }
        LinearLayout st = group(p, "Strength", null);
        final int fcw = cw, fch = chh;
        final Runnable previews = new Runnable() { public void run() {
            final float amt = get("aodwp_mat_print_amt", 80) / 100f;
            WORK.execute(new Runnable() { public void run() {
                try {
                    android.graphics.Bitmap src = printSrc;
                    if (src == null) { src = sourceWallpaper(false); if (src == null) src = samplePhoto(fcw, fch); printSrc = src; }
                    android.graphics.Bitmap small = cropTo(src, fcw, fch);
                    for (int i = 0; i < PRINT_MATS.length; i++) {
                        int[] px = new int[fcw * fch]; small.getPixels(px, 0, fcw, 0, 0, fcw, fch);
                        MatGen.finish(px, MatGen.make(PRINT_MATS[i], fcw, fch, 6), MatGen.TONES[PRINT_MATS[i]][0], amt);
                        final android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(px, fcw, fch, android.graphics.Bitmap.Config.ARGB_8888);
                        final ImageView iv = ivs[i];
                        runOnUiThread(new Runnable() { public void run() { iv.setImageBitmap(b); } });
                    }
                } catch (Throwable x) { }
            }});
        }};
        sliderRowL(st, "Strength", "aodwp_mat_print_amt", 80, 20, 100, PCT, previews);
        previews.run();
        return p;
    }

    /** Stand-in photo for previews (dusk sky, sun, hills) when the real wallpaper can't be read. */
    static android.graphics.Bitmap samplePhoto(int w, int h) {
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new android.graphics.LinearGradient(0, 0, 0, h, new int[]{0xFF1E3A5F, 0xFF6C5B7B, 0xFFE8A87C, 0xFFF6D8AE}, new float[]{0f, 0.45f, 0.72f, 0.8f}, android.graphics.Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(new android.graphics.RadialGradient(w * 0.62f, h * 0.7f, w * 0.5f, 0xCCFFF1D0, 0x00FFF1D0, android.graphics.Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        p.setShader(null);
        android.graphics.Path hill = new android.graphics.Path();
        hill.moveTo(0, h * 0.78f); hill.cubicTo(w * 0.3f, h * 0.70f, w * 0.6f, h * 0.86f, w, h * 0.74f); hill.lineTo(w, h); hill.lineTo(0, h); hill.close();
        p.setColor(0xFF2B2A3A); c.drawPath(hill, p);
        android.graphics.Path h2 = new android.graphics.Path();
        h2.moveTo(0, h * 0.88f); h2.cubicTo(w * 0.4f, h * 0.82f, w * 0.7f, h * 0.95f, w, h * 0.86f); h2.lineTo(w, h); h2.lineTo(0, h); h2.close();
        p.setColor(0xFF15141E); c.drawPath(h2, p);
        return b;
    }

    View.OnTouchListener pressScale() {
        return new View.OnTouchListener() { public boolean onTouch(View v, MotionEvent e) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(120).setInterpolator(EASE).start();
            else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) v.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(EASE).start();
            return false;
        }};
    }

    int[] screen() {
        android.util.DisplayMetrics m = new android.util.DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(m);
        return new int[]{Math.min(m.widthPixels, m.heightPixels), Math.max(m.widthPixels, m.heightPixels)};
    }
    static android.graphics.Bitmap cropTo(android.graphics.Bitmap src, int w, int h) {
        android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        float sc = Math.max(w / (float) src.getWidth(), h / (float) src.getHeight());
        float dw = src.getWidth() * sc, dh = src.getHeight() * sc;
        c.drawBitmap(src, null, new RectF((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f), new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG));
        return out;
    }

    /** Reads a root-only file (the system's wallpaper files) through su. */
    static byte[] suRead(String path) {
        try {
            Process pr = Runtime.getRuntime().exec(new String[]{"su", "-c", "cat '" + path + "'"});
            java.io.InputStream in = pr.getInputStream();
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536]; int r;
            while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            in.close();
            int ex = pr.waitFor();
            return ex == 0 && bo.size() > 0 ? bo.toByteArray() : null;
        } catch (Throwable t) { return null; }
    }
    java.io.File orig(boolean lock) { return new java.io.File(getFilesDir(), lock ? "orig_lock.img" : "orig_sys.img"); }
    android.content.SharedPreferences prefs() { return getSharedPreferences("mat", MODE_PRIVATE); }

    /** Saves the user's own wallpaper(s) before the first change; never overwrites them with one we made. */
    void saveOriginal() throws Exception {
        int sys = wpId(android.app.WallpaperManager.FLAG_SYSTEM), lock = wpId(android.app.WallpaperManager.FLAG_LOCK);
        boolean ours = sys == prefs().getInt("ours_sys", Integer.MIN_VALUE) && orig(false).exists();
        if (ours) return;
        if (sys == Integer.MIN_VALUE && orig(false).exists()) return;   // can't tell: never risk overwriting the saved original
        byte[] a = suRead("/data/system/users/0/wallpaper");
        if (a == null) throw new Exception("couldn't read the current wallpaper (root)");
        write(orig(false), a);
        byte[] b = lock > 0 ? suRead("/data/system/users/0/wallpaper_lock") : null;
        if (b != null) write(orig(true), b); else orig(true).delete();
    }
    int wpId(int which) {
        try { return android.app.WallpaperManager.getInstance(this).getWallpaperId(which); } catch (Throwable t) { return Integer.MIN_VALUE; }
    }
    static void write(java.io.File f, byte[] d) throws Exception { java.io.FileOutputStream o = new java.io.FileOutputStream(f); o.write(d); o.close(); }
    static android.graphics.Bitmap decode(byte[] d) { return d == null ? null : android.graphics.BitmapFactory.decodeByteArray(d, 0, d.length); }
    static byte[] readAll(java.io.File f) { try { byte[] d = new byte[(int) f.length()]; java.io.FileInputStream in = new java.io.FileInputStream(f); int n = 0; while (n < d.length) { int r = in.read(d, n, d.length - n); if (r < 0) break; n += r; } in.close(); return d; } catch (Throwable t) { return null; } }

    /** The photo to print: the saved original if the current wallpaper is one we made, else the current one. */
    android.graphics.Bitmap sourceWallpaper(boolean lock) {
        int sys = wpId(android.app.WallpaperManager.FLAG_SYSTEM);
        boolean ours = (sys == prefs().getInt("ours_sys", Integer.MIN_VALUE) || sys == Integer.MIN_VALUE) && orig(false).exists();
        if (ours && orig(lock).exists()) return decode(readAll(orig(lock)));
        if (ours && lock) return null;
        return decode(suRead(lock ? "/data/system/users/0/wallpaper_lock" : "/data/system/users/0/wallpaper"));
    }

    void setWallpapers(android.graphics.Bitmap sys, android.graphics.Bitmap lock) throws Exception {
        android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(this);
        int id;
        if (lock == null) id = wm.setBitmap(sys, null, true, android.app.WallpaperManager.FLAG_SYSTEM | android.app.WallpaperManager.FLAG_LOCK);
        else { id = wm.setBitmap(sys, null, true, android.app.WallpaperManager.FLAG_SYSTEM); wm.setBitmap(lock, null, true, android.app.WallpaperManager.FLAG_LOCK); }
        prefs().edit().putInt("ours_sys", id).apply();
    }

    /** Full-screen surface; if memory is short, a seamless 1024 px tile repeated (it wraps, so no seams). */
    static MatGen.Surf bigSurf(int id, int w, int h, long seed) {
        try { return MatGen.make(id, w, h, seed); }
        catch (OutOfMemoryError e) {
            System.gc();
            int t = 1024;
            MatGen.Surf small = MatGen.make(id, t, t, seed), s = new MatGen.Surf(w, h);
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) s.k[y * w + x] = small.k[(y % t) * t + (x % t)];
            return s;
        }
    }

    void applyMaterialWallpaper(final int id, final int tone) {
        final View hud = hud("Making your wallpaper");
        WORK.execute(new Runnable() { public void run() {
            String err = null;
            try {
                try { saveOriginal(); } catch (Throwable t) { err = "Saved no copy of the old wallpaper: " + t.getMessage(); }
                int[] wh = screen();
                MatGen.Surf s = bigSurf(id, wh[0], wh[1], 21);
                android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(MatGen.colour(s, MatGen.TONES[id][tone], 9), wh[0], wh[1], android.graphics.Bitmap.Config.ARGB_8888);
                setWallpapers(b, null);
            } catch (Throwable t) { err = "Couldn't set it: " + t; }
            done(hud, err == null ? MatGen.NAMES[id] + " wallpaper set" : err);
        }});
    }

    void applyPrint(final int id) {
        final View hud = hud("Printing on " + MatGen.NAMES[id].toLowerCase());
        final float amt = get("aodwp_mat_print_amt", 80) / 100f;
        WORK.execute(new Runnable() { public void run() {
            String err = null;
            try {
                android.graphics.Bitmap sys = sourceWallpaper(false), lock = sourceWallpaper(true);
                if (sys == null) {                  // no root read: let the user pick the photo instead
                    runOnUiThread(new Runnable() { public void run() {
                        hud.animate().alpha(0f).setDuration(150).withEndAction(new Runnable() { public void run() { stack.removeView(hud); } }).start();
                        Toast.makeText(Picker.this, "Choose the photo to print", Toast.LENGTH_SHORT).show();
                        pickPhoto(id);
                    }});
                    return;
                }
                saveOriginal();
                int[] wh = screen();
                MatGen.Surf s = bigSurf(id, wh[0], wh[1], 23);
                android.graphics.Bitmap a = print(sys, s, id, amt, wh), b = lock == null ? null : print(lock, s, id, amt, wh);
                setWallpapers(a, b);
            } catch (Throwable t) { err = "Couldn't print it: " + t.getMessage(); }
            done(hud, err == null ? "Printed on " + MatGen.NAMES[id].toLowerCase() : err);
        }});
    }
    static android.graphics.Bitmap print(android.graphics.Bitmap src, MatGen.Surf s, int id, float amt, int[] wh) {
        android.graphics.Bitmap c = cropTo(src, wh[0], wh[1]);
        int[] px = new int[wh[0] * wh[1]];
        c.getPixels(px, 0, wh[0], 0, 0, wh[0], wh[1]);
        MatGen.finish(px, s, MatGen.TONES[id][0], amt);
        return android.graphics.Bitmap.createBitmap(px, wh[0], wh[1], android.graphics.Bitmap.Config.ARGB_8888);
    }

    int pendingPrint;
    void pickPhoto(int id) {
        pendingPrint = id;
        try { startActivityForResult(new android.content.Intent(android.content.Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(android.content.Intent.CATEGORY_OPENABLE), 89); }
        catch (Throwable t) { Toast.makeText(this, "No photo picker: " + t, Toast.LENGTH_LONG).show(); }
    }
    @Override protected void onActivityResult(int rq, int rc, android.content.Intent data) {
        super.onActivityResult(rq, rc, data);
        if (rq != 89 || rc != RESULT_OK || data == null || data.getData() == null) return;
        final android.net.Uri uri = data.getData();
        final int id = pendingPrint;
        final float amt = get("aodwp_mat_print_amt", 80) / 100f;
        final View hud = hud("Printing on " + MatGen.NAMES[id].toLowerCase());
        WORK.execute(new Runnable() { public void run() {
            String err = null;
            try {
                android.graphics.Bitmap src = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(getContentResolver(), uri),
                    new android.graphics.ImageDecoder.OnHeaderDecodedListener() { public void onHeaderDecoded(android.graphics.ImageDecoder d, android.graphics.ImageDecoder.ImageInfo i, android.graphics.ImageDecoder.Source s) {
                        d.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE);
                        int mx = Math.max(i.getSize().getWidth(), i.getSize().getHeight());
                        if (mx > 4096) d.setTargetSampleSize(2);
                    }});
                try { saveOriginal(); } catch (Throwable t) { }
                int[] wh = screen();
                setWallpapers(print(src, bigSurf(id, wh[0], wh[1], 23), id, amt, wh), null);
            } catch (Throwable t) { err = "Couldn't print it: " + t.getMessage(); }
            done(hud, err == null ? "Printed on " + MatGen.NAMES[id].toLowerCase() : err);
        }});
    }

    void restoreWallpaper() {
        if (!orig(false).exists()) { Toast.makeText(this, "Nothing to restore: no wallpaper was changed here", Toast.LENGTH_LONG).show(); return; }
        final View hud = hud("Restoring");
        WORK.execute(new Runnable() { public void run() {
            String err = null;
            try {
                android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(Picker.this);
                byte[] a = readAll(orig(false)), b = orig(true).exists() ? readAll(orig(true)) : null;
                if (b == null) wm.setStream(new java.io.ByteArrayInputStream(a), null, true, android.app.WallpaperManager.FLAG_SYSTEM | android.app.WallpaperManager.FLAG_LOCK);
                else { wm.setStream(new java.io.ByteArrayInputStream(a), null, true, android.app.WallpaperManager.FLAG_SYSTEM); wm.setStream(new java.io.ByteArrayInputStream(b), null, true, android.app.WallpaperManager.FLAG_LOCK); }
                orig(false).delete(); orig(true).delete();
                prefs().edit().remove("ours_sys").apply();
            } catch (Throwable t) { err = "Couldn't restore: " + t; }
            done(hud, err == null ? "Original wallpaper restored" : err);
        }});
    }

    /** Progress overlay: dims the app, a rounded card with a spinner and a line of text. Blocks touches. */
    View hud(String msg) {
        FrameLayout f = new FrameLayout(this);
        f.setBackgroundColor(0x80000000);
        f.setClickable(true);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dpi(24), dpi(22), dpi(24), dpi(20));
        GradientDrawable g = new GradientDrawable(); g.setCornerRadius(dp(18)); g.setColor(0xF22C2C2E);
        box.setBackground(g);
        android.widget.ProgressBar pb = new android.widget.ProgressBar(this);
        pb.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(0xFFEBEBF0));
        box.addView(pb, new LinearLayout.LayoutParams(dpi(36), dpi(36)));
        TextView t = text(msg, 15, LABEL, 500);
        t.setPadding(0, dpi(14), 0, 0);
        box.addView(t);
        f.addView(box, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        f.setAlpha(0f);
        stack.addView(f, new FrameLayout.LayoutParams(-1, -1));
        f.setElevation(dp(20));
        f.animate().alpha(1f).setDuration(180).start();
        return f;
    }
    void done(final View hud, final String msg) {
        runOnUiThread(new Runnable() { public void run() {
            hud.animate().alpha(0f).setDuration(200).withEndAction(new Runnable() { public void run() { stack.removeView(hud); } }).start();
            Toast.makeText(Picker.this, msg, Toast.LENGTH_LONG).show();
        }});
    }

    // ================================================================ native controls
    /** iOS switch: 51 x 31, green when on, knob slides with a little squash while pressed. */
    static final class Switch extends View {
        interface Listener { void changed(boolean on); }
        Listener listener;
        boolean on; float pos, press;
        ValueAnimator va;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF r = new RectF();
        final float d;
        Switch(Context c) {
            super(c); d = c.getResources().getDisplayMetrics().density;
            setLayerType(LAYER_TYPE_NONE, null);
        }
        void set(boolean v, boolean anim) {
            on = v;
            if (va != null) va.cancel();
            if (!anim) { pos = v ? 1f : 0f; invalidate(); return; }
            va = ValueAnimator.ofFloat(pos, v ? 1f : 0f);
            va.setDuration(300); va.setInterpolator(EASE);
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() { public void onAnimationUpdate(ValueAnimator a) { pos = (Float) a.getAnimatedValue(); invalidate(); } });
            va.start();
        }
        void toggle() {
            if (!isEnabled()) return;
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            set(!on, true);
            if (listener != null) listener.changed(on);
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) { press = 1f; invalidate(); return true; }
            if (a == MotionEvent.ACTION_UP) { press = 0f; toggle(); return true; }
            if (a == MotionEvent.ACTION_CANCEL) { press = 0f; invalidate(); }
            return true;
        }
        static int mix(int a, int b, float t) {
            int ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255, br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
            return 0xFF000000 | ((int) (ar + (br - ar) * t) << 16) | ((int) (ag + (bg - ag) * t) << 8) | (int) (ab + (bb - ab) * t);
        }
        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), rad = h / 2;
            r.set(0, 0, w, h);
            p.setShadowLayer(0, 0, 0, 0);
            p.setColor(mix(0xFF39393D, GREEN, pos));
            c.drawRoundRect(r, rad, rad, p);
            float kr = rad - 2 * d, kw = kr + press * 4 * d;   // knob stretches a bit while held
            float cx0 = 2 * d + kr, cx1 = w - 2 * d - kr;
            float cx = cx0 + (cx1 - cx0) * pos;
            float left = Math.max(2 * d, cx - kr - (kw - kr) * pos), right = Math.min(w - 2 * d, cx + kr + (kw - kr) * (1 - pos));
            r.set(left, h / 2 - kr, right, h / 2 + kr);
            p.setColor(Color.WHITE);
            p.setShadowLayer(3 * d, 0, 1.5f * d, 0x40000000);
            c.drawRoundRect(r, kr, kr, p);
            p.setShadowLayer(0, 0, 0, 0);
        }
    }

    /** iOS segmented control: grey track, raised thumb that glides between options. */
    static final class Segmented extends View {
        interface Listener { void changed(int i); }
        Listener listener;
        static final Typeface T5 = tf(500), T6 = tf(600);
        final String[] names; int sel; float pos;
        ValueAnimator va;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF r = new RectF();
        final float d;
        Segmented(Context c, String[] names) {
            super(c); this.names = names; d = c.getResources().getDisplayMetrics().density;
            tp.setTextAlign(Paint.Align.CENTER);
            tp.setTextSize(13.5f * c.getResources().getDisplayMetrics().scaledDensity);
            tp.setColor(Color.WHITE);
        }
        void set(int i, boolean anim) {
            sel = i;
            if (va != null) va.cancel();
            if (!anim) { pos = i; invalidate(); return; }
            va = ValueAnimator.ofFloat(pos, i);
            va.setDuration(340); va.setInterpolator(EASE);
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() { public void onAnimationUpdate(ValueAnimator a) { pos = (Float) a.getAnimatedValue(); invalidate(); } });
            va.start();
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) return true;
            if (a == MotionEvent.ACTION_UP) {
                int i = (int) Math.max(0, Math.min(names.length - 1, e.getX() / (getWidth() / (float) names.length)));
                if (i != sel) { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); set(i, true); if (listener != null) listener.changed(i); }
            }
            return true;
        }
        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), sw = w / names.length;
            r.set(0, 0, w, h);
            p.setShadowLayer(0, 0, 0, 0);
            p.setColor(FILL);
            c.drawRoundRect(r, 9 * d, 9 * d, p);
            p.setColor(0x338E8E93);
            for (int i = 1; i < names.length; i++) {          // dividers fade out next to the thumb
                float near = Math.min(Math.abs(i - pos), Math.abs(i - 1 - pos));
                float a = Math.max(0f, Math.min(1f, near * 2f - 0.5f));
                if (a <= 0f) continue;
                p.setAlpha((int) (0x33 * a));
                c.drawRect(i * sw - 0.5f * d, h * 0.28f, i * sw + 0.5f * d, h * 0.72f, p);
            }
            p.setAlpha(255);
            r.set(pos * sw + 2 * d, 2 * d, (pos + 1) * sw - 2 * d, h - 2 * d);
            p.setColor(THUMB);
            p.setShadowLayer(4 * d, 0, 2 * d, 0x33000000);
            c.drawRoundRect(r, 7 * d, 7 * d, p);
            p.setShadowLayer(0, 0, 0, 0);
            float ty = h / 2 - (tp.descent() + tp.ascent()) / 2;
            for (int i = 0; i < names.length; i++) {
                float on = Math.max(0f, 1f - Math.abs(i - pos));
                tp.setTypeface(on > 0.5f ? T6 : T5);
                c.drawText(names[i], (i + 0.5f) * sw, ty, tp);
            }
        }
    }

    /** iOS slider: thin track filled in blue up to a white knob with a soft shadow. */
    static final class Slider extends View {
        interface Listener { void changing(int v); void done(int v); }
        Listener listener;
        final int min, max; int value; float pos;
        ValueAnimator va;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF r = new RectF();
        final float d; boolean drag; float downX, downPos;
        Slider(Context c, int min, int max) { super(c); this.min = min; this.max = max; d = c.getResources().getDisplayMetrics().density; }
        float frac(int v) { return max == min ? 0f : (v - min) / (float) (max - min); }
        void set(int v, boolean anim) {
            value = v;
            if (va != null) va.cancel();
            if (!anim || getWidth() == 0) { pos = frac(v); invalidate(); return; }
            va = ValueAnimator.ofFloat(pos, frac(v));
            va.setDuration(350); va.setInterpolator(EASE);
            va.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() { public void onAnimationUpdate(ValueAnimator a) { pos = (Float) a.getAnimatedValue(); invalidate(); } });
            va.start();
        }
        float knob() { return 14 * d; }
        float downY; int slop;
        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            if (slop == 0) slop = android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
            float k = knob(), span = getWidth() - 2 * k;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getX(); downY = e.getY(); downPos = pos; drag = false;
                    if (Math.abs(e.getX() - (k + pos * span)) < 22 * d) {          // on the knob: grab it now
                        drag = true; if (va != null) va.cancel(); getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!drag && Math.abs(e.getX() - downX) > slop && Math.abs(e.getX() - downX) > Math.abs(e.getY() - downY)) {
                        drag = true; if (va != null) va.cancel(); getParent().requestDisallowInterceptTouchEvent(true);
                        downPos = Math.max(0f, Math.min(1f, (e.getX() - k) / span)); downX = e.getX();
                    }
                    if (drag) upd(Math.max(0f, Math.min(1f, downPos + (e.getX() - downX) / span)));
                    return true;
                case MotionEvent.ACTION_UP:
                    if (drag) { drag = false; if (listener != null) listener.done(value); }
                    else {                                                             // tap on the track
                        float f = Math.max(0f, Math.min(1f, (e.getX() - k) / span));
                        int v = Math.round(min + f * (max - min));
                        set(v, true);
                        if (listener != null) { listener.changing(v); listener.done(v); }
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    if (drag) { drag = false; if (listener != null) listener.done(value); }
                    return true;
            }
            return true;
        }
        void upd(float f) {
            int v = Math.round(min + f * (max - min));
            pos = f;
            if (v != value) {
                if ((v == min || v == max)) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                value = v;
                if (listener != null) listener.changing(v);
            }
            invalidate();
        }
        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), k = knob(), cy = h / 2, th = 2 * d;
            float x = k + pos * (w - 2 * k);
            p.setShadowLayer(0, 0, 0, 0);
            p.setColor(TRACK); r.set(k * 0.3f, cy - th, w - k * 0.3f, cy + th); c.drawRoundRect(r, th, th, p);
            p.setColor(isEnabled() ? ACCENT : 0xFF48484A); r.set(k * 0.3f, cy - th, x, cy + th); c.drawRoundRect(r, th, th, p);
            p.setColor(Color.WHITE);
            p.setShadowLayer(4 * d, 0, 2 * d, 0x4D000000);
            c.drawCircle(x, cy, k, p);
            p.setShadowLayer(0, 0, 0, 0);
        }
    }

    /** Settings-style icon: white glyph on a coloured rounded square. */
    static final class Tile extends View {
        static final int CLOCK = 0, PRINT = 1, GRID = 2, CLOUD = 3, WEAVE = 4;
        final int kind, color; final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG); final RectF r = new RectF();
        Tile(Context c, int kind, int color) { super(c); this.kind = kind; this.color = color; }
        @Override protected void onDraw(Canvas c) {
            float s = getWidth();
            r.set(0, 0, s, s);
            p.setStyle(Paint.Style.FILL); p.setColor(color);
            c.drawRoundRect(r, s * 0.225f, s * 0.225f, p);
            p.setColor(Color.WHITE);
            float cx = s / 2, cy = s / 2;
            if (kind == CLOCK) {
                p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(s * 0.07f); p.setStrokeCap(Paint.Cap.ROUND);
                c.drawCircle(cx, cy, s * 0.3f, p);
                c.drawLine(cx, cy, cx, cy - s * 0.17f, p);
                c.drawLine(cx, cy, cx + s * 0.12f, cy + s * 0.06f, p);
            } else if (kind == PRINT) {
                p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(s * 0.055f); p.setStrokeCap(Paint.Cap.ROUND);
                float[] rr = {0.09f, 0.17f, 0.25f, 0.33f};
                for (int i = 0; i < rr.length; i++) {
                    float k = rr[i] * s;
                    r.set(cx - k, cy - k + s * 0.04f, cx + k, cy + k + s * 0.04f);
                    c.drawArc(r, 190 + i * 6, 160 - i * 18 + (i == 0 ? 150 : 0), false, p);
                }
                c.drawLine(cx, cy + s * 0.04f, cx, cy + s * 0.2f, p);
            } else if (kind == GRID) {
                float g = s * 0.075f, q = s * 0.2f, o = (s - 2 * q - g) / 2;
                for (int i = 0; i < 2; i++) for (int j = 0; j < 2; j++) {
                    r.set(o + i * (q + g), o + j * (q + g), o + i * (q + g) + q, o + j * (q + g) + q);
                    c.drawRoundRect(r, s * 0.06f, s * 0.06f, p);
                }
            } else if (kind == WEAVE) {
                p.setStyle(Paint.Style.STROKE); p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeWidth(s * 0.075f);
                for (int i = 0; i < 3; i++) {
                    float o = s * (0.32f + i * 0.18f);
                    for (int j = 0; j < 3; j++) {
                        float a0 = s * (0.23f + j * 0.18f), a1 = a0 + s * 0.18f;
                        p.setAlpha(((i + j) & 1) == 0 ? 255 : 150);
                        c.drawLine(a0 + s * 0.02f, o, a1 - s * 0.02f, o, p);
                        p.setAlpha(((i + j) & 1) == 1 ? 255 : 150);
                        c.drawLine(o, a0 + s * 0.02f, o, a1 - s * 0.02f, p);
                    }
                }
                p.setAlpha(255);
            } else {
                c.drawCircle(s * 0.40f, s * 0.53f, s * 0.15f, p);
                c.drawCircle(s * 0.56f, s * 0.45f, s * 0.19f, p);
                c.drawCircle(s * 0.70f, s * 0.56f, s * 0.12f, p);
                r.set(s * 0.25f, s * 0.53f, s * 0.82f, s * 0.68f);
                c.drawRoundRect(r, s * 0.075f, s * 0.075f, p);
            }
        }
    }

    /** Chevron (row) or back arrow (nav bar), stroked. */
    static final class Glyph extends View {
        static final int CHEVRON = 0, BACK = 1, TICK = 2;
        final int kind; final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG); final Path path = new Path();
        Glyph(Context c, int kind, int color) {
            super(c); this.kind = kind;
            p.setStyle(Paint.Style.STROKE); p.setColor(color); p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeJoin(Paint.Join.ROUND);
        }
        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), d = getResources().getDisplayMetrics().density;
            p.setStrokeWidth((kind == BACK ? 2.8f : kind == TICK ? 2.4f : 2.2f) * d);
            path.rewind();
            float m = p.getStrokeWidth();
            if (kind == TICK) { path.moveTo(m, h * 0.55f); path.lineTo(w * 0.38f, h - m); path.lineTo(w - m, m); }
            else if (kind == CHEVRON) { path.moveTo(m, m); path.lineTo(w - m, h / 2); path.lineTo(m, h - m); }
            else { path.moveTo(w - m, m); path.lineTo(m, h / 2); path.lineTo(w - m, h - m); }
            c.drawPath(path, p);
        }
    }

    /** Blue check badge on the selected fingerprint card. */
    static final class Check extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG); final Path path = new Path();
        Check(Context c) { super(c); setAlpha(0f); }
        @Override protected void onDraw(Canvas c) {
            float s = getWidth();
            p.setStyle(Paint.Style.FILL); p.setColor(ACCENT); c.drawCircle(s / 2, s / 2, s / 2, p);
            p.setStyle(Paint.Style.STROKE); p.setColor(Color.WHITE); p.setStrokeWidth(s * 0.1f); p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeJoin(Paint.Join.ROUND);
            path.rewind(); path.moveTo(s * 0.29f, s * 0.52f); path.lineTo(s * 0.44f, s * 0.66f); path.lineTo(s * 0.72f, s * 0.36f);
            c.drawPath(path, p);
        }
    }

    /** Saturation/value square on top, hue bar below. */
    static final class ColorPick extends View {
        interface Listener { void changed(int color, boolean done); }
        Listener listener;
        final float[] hsv = {0f, 1f, 1f};
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        final RectF sq = new RectF(), hb = new RectF();
        int drag;   // 0 none, 1 square, 2 hue bar
        final float d;
        android.graphics.Shader hueSh; float hueW;
        ColorPick(Context c) { super(c); d = c.getResources().getDisplayMetrics().density; }
        void set(int c) { Color.colorToHSV(c, hsv); invalidate(); }
        int color() { return Color.HSVToColor(hsv); }
        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), bar = 28 * d, gap = 14 * d, r = 12 * d;
            sq.set(0, 0, w, h - bar - gap);
            hb.set(0, h - bar, w, h);
            int hue = Color.HSVToColor(new float[]{hsv[0], 1f, 1f});
            android.graphics.Shader sat = new android.graphics.LinearGradient(0, 0, w, 0, Color.WHITE, hue, android.graphics.Shader.TileMode.CLAMP);
            android.graphics.Shader val = new android.graphics.LinearGradient(0, 0, 0, sq.bottom, 0x00000000, 0xFF000000, android.graphics.Shader.TileMode.CLAMP);
            p.setStyle(Paint.Style.FILL);
            p.setShader(new android.graphics.ComposeShader(sat, val, android.graphics.PorterDuff.Mode.SRC_OVER));
            c.drawRoundRect(sq, r, r, p);
            if (hueSh == null || hueW != w) {
                int[] hs = new int[7];
                for (int i = 0; i < 7; i++) hs[i] = Color.HSVToColor(new float[]{i * 60f % 360f, 1f, 1f});
                hs[6] = hs[0];
                hueSh = new android.graphics.LinearGradient(0, 0, w, 0, hs, null, android.graphics.Shader.TileMode.CLAMP); hueW = w;
            }
            p.setShader(hueSh);
            c.drawRoundRect(hb, bar / 2, bar / 2, p);
            p.setShader(null);
            float mx = sq.left + hsv[1] * sq.width(), my = sq.top + (1f - hsv[2]) * sq.height();
            ring(c, mx, my, 12 * d, color());
            ring(c, hb.left + bar / 2 + hsv[0] / 360f * (hb.width() - bar), hb.centerY(), bar / 2 + 1 * d, hue);
        }
        void ring(Canvas c, float x, float y, float r, int fill) {
            p.setStyle(Paint.Style.FILL); p.setColor(fill);
            p.setShadowLayer(4 * d, 0, 1.5f * d, 0x59000000);
            c.drawCircle(x, y, r, p);
            p.setShadowLayer(0, 0, 0, 0);
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3 * d); p.setColor(Color.WHITE); c.drawCircle(x, y, r, p);
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX(), y = e.getY();
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                drag = y >= hb.top - 8 * d ? 2 : 1;
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            if (drag == 1) {
                hsv[1] = Math.max(0f, Math.min(1f, (x - sq.left) / sq.width()));
                hsv[2] = Math.max(0f, Math.min(1f, 1f - (y - sq.top) / sq.height()));
            } else if (drag == 2) {
                float bar = hb.height();
                hsv[0] = Math.max(0f, Math.min(359.9f, (x - hb.left - bar / 2) / (hb.width() - bar) * 360f));
            }
            int a = e.getActionMasked();
            boolean done = a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL;
            if (done) drag = 0;
            invalidate();
            if (listener != null) listener.changed(color(), done);
            return true;
        }
    }
}
