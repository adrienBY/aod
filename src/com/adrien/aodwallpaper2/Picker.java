package com.adrien.aodwallpaper2;

import android.app.Activity;
import android.content.ContentResolver;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Typeface;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

/** v40: the module app's screen: pick the fingerprint style (all play live) and tune ring / icon size. */
public class Picker extends Activity {
    // Same order as Fp.STYLES in Hook.java (the setting stores the index).
    static final String[] FILES = {"ly", "halo", "fy", "hy", "jd", "melodicstream", "qy", "sw", "xw", "zf"};
    static final String[] NAMES = {"LY", "Halo", "FY", "HY", "JD", "Melodic Stream", "QY", "SW", "XW", "ZF"};
    static final int[] ORDER = {1, 0, 3, 8, 7, 2, 6, 4, 9, 5};   // display order: rings first, particles last

    final FrameLayout[] cards = new FrameLayout[FILES.length];
    final java.util.ArrayList<AnimatedImageDrawable> anims = new java.util.ArrayList<>();
    int sel;

    float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    int get(String k, int d) { return Settings.Global.getInt(getContentResolver(), k, d); }

    /** Global settings need WRITE_SECURE_SETTINGS (adb pm grant) or root; try both. */
    boolean put(String k, int v) {
        ContentResolver cr = getContentResolver();
        try { if (Settings.Global.putInt(cr, k, v)) return true; } catch (Throwable ignored) {}
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"su", "-c", "settings put global " + k + " " + v});
            return p.waitFor() == 0;
        } catch (Throwable t) { return false; }
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        sel = Math.max(0, Math.min(FILES.length - 1, get("aodwp_fp_style", 1)));

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.BLACK);
        sv.setFitsSystemWindows(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) dp(18);
        root.setPadding(pad, (int) dp(28), pad, (int) dp(40));
        sv.addView(root);

        root.addView(iconsBox());
        root.addView(depthBox());

        TextView title = new TextView(this);
        title.setText("Fingerprint style");
        title.setTextColor(Color.WHITE);
        title.setTextSize(30);
        title.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        root.addView(title);
        TextView sub = new TextView(this);
        sub.setText("Tap a style to use it. It plays on your next fingerprint press.");
        sub.setTextColor(0xFF8A8A90);
        sub.setTextSize(14);
        sub.setPadding(0, (int) dp(4), 0, (int) dp(18));
        root.addView(sub);

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int gap = (int) dp(12);
        int cell = (screenW - 2 * pad - gap) / 2;
        LinearLayout row = null;
        for (int n = 0; n < ORDER.length; n++) {
            final int i = ORDER[n];
            if (n % 2 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, cell);
                rl.bottomMargin = gap;
                root.addView(row, rl);
            }
            FrameLayout card = new FrameLayout(this);
            cards[i] = card;
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int ip = (int) dp(6);
            iv.setPadding(ip, ip, ip, ip);
            try {
                Drawable d = ImageDecoder.decodeDrawable(ImageDecoder.createSource(getAssets(), FILES[i] + "_press.webp"));
                if (d instanceof AnimatedImageDrawable) {
                    AnimatedImageDrawable a = (AnimatedImageDrawable) d;
                    a.setRepeatCount(AnimatedImageDrawable.REPEAT_INFINITE);
                    anims.add(a);
                }
                iv.setImageDrawable(d);
            } catch (Throwable t) { iv.setBackgroundColor(0xFF331111); }
            card.addView(iv, new FrameLayout.LayoutParams(-1, -1));
            TextView name = new TextView(this);
            name.setText(NAMES[i]);
            name.setTextColor(Color.WHITE);
            name.setTextSize(13);
            name.setPadding((int) dp(12), 0, 0, (int) dp(10));
            card.addView(name, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START));
            card.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { choose(i); }
            });
            LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0, -1, 1f);
            if (n % 2 == 0) cl.rightMargin = gap;
            row.addView(card, cl);
        }

        root.addView(charRow());
        root.addView(slider("Ring size", "aodwp_fp_size", 1000, 500, 1400));
        root.addView(slider("Icon size", "aodwp_fp_icon_scale", 120, 60, 200));

        setContentView(sv);
        paint();
    }

    /** v60: ColorOS 17 home icon pack (OPPO monochrome glyphs on frosted light tiles), aodwp_hicons. */
    LinearLayout iconsBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, 0, 0, (int) dp(26));
        TextView h = new TextView(this);
        h.setText("Home icons");
        h.setTextColor(Color.WHITE);
        h.setTextSize(30);
        h.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        box.addView(h);
        TextView sub = new TextView(this);
        sub.setText("ColorOS 17 icon pack: OPPO's monochrome glyphs on frosted light tiles. Applies within a second.");
        sub.setTextColor(0xFF8A8A90);
        sub.setTextSize(14);
        sub.setPadding(0, (int) dp(4), 0, (int) dp(14));
        box.addView(sub);
        box.addView(seg("aodwp_hicons", new String[]{"Stock", "ColorOS icons"}, 1));
        box.addView(slider("Glyph size in tile (%)", "aodwp_cos_icon_fill", 60, 35, 85));
        box.addView(seg("aodwp_bglass", new String[]{"Dark folders", "Glass folders"}, 1));
        return box;
    }

    /** v52: lock clock depth mode (aodwp_clock_depth): clock in front, or behind the wallpaper's subject. */
    LinearLayout depthBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, 0, 0, (int) dp(26));
        TextView h = new TextView(this);
        h.setText("Lock clock");
        h.setTextColor(Color.WHITE);
        h.setTextSize(30);
        h.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        box.addView(h);
        TextView sub = new TextView(this);
        sub.setText("Depth effect: on the lock screen the clock slides behind the wallpaper's subject. On AOD it stays in front.");
        sub.setTextColor(0xFF8A8A90);
        sub.setTextSize(14);
        sub.setPadding(0, (int) dp(4), 0, (int) dp(14));
        box.addView(sub);
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        final TextView[] opt = new TextView[2];
        final String[] names = {"In front", "Depth"};
        for (int i = 0; i < 2; i++) {
            final int v = i;
            TextView o = new TextView(this);
            o.setText(names[i]);
            o.setTextSize(16);
            o.setGravity(Gravity.CENTER);
            o.setPadding(0, (int) dp(14), 0, (int) dp(14));
            o.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) {
                    if (!put("aodwp_clock_depth", v)) { Toast.makeText(Picker.this, "Couldn't save: grant the permission (see below)", Toast.LENGTH_LONG).show(); return; }
                    paintSeg(opt, v);
                }
            });
            opt[i] = o;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (i == 0) lp.rightMargin = (int) dp(10);
            seg.addView(o, lp);
        }
        paintSeg(opt, get("aodwp_clock_depth", 0) == 1 ? 1 : 0);
        box.addView(seg);
        depthStatus = new TextView(this);
        depthStatus.setTextColor(0xFF8A8A90);
        depthStatus.setTextSize(12);
        depthStatus.setTypeface(Typeface.MONOSPACE);
        depthStatus.setPadding(0, (int) dp(10), 0, 0);
        box.addView(depthStatus);
        refreshStatus();
        box.addView(slider("Depth cut (lower = more goes behind)", "aodwp_clock_depth_cut", 50, 15, 95));
        box.addView(slider("Keep readable: max % hidden (100 = off)", "aodwp_clock_depth_read", 25, 5, 100));
        // v59 scene lighting
        TextView sl = new TextView(this);
        sl.setText("Scene lighting: the wallpaper tints the clock, bleeds onto its edges and lights it from its bright side, with a soft shadow.");
        sl.setTextColor(0xFF8A8A90);
        sl.setTextSize(14);
        sl.setPadding(0, (int) dp(26), 0, (int) dp(14));
        box.addView(sl);
        box.addView(seg("aodwp_clock_scene", new String[]{"Off", "Scene lighting"}));
        box.addView(slider("Colour match", "aodwp_clock_scene_tint", 55, 0, 100));
        box.addView(slider("Light wrap", "aodwp_clock_scene_wrap", 35, 0, 100));
        box.addView(slider("Light direction + shadow", "aodwp_clock_scene_dir", 60, 0, 100));
        return box;
    }

    /** On/off segmented control for an int setting (0/1). */
    LinearLayout seg(final String key, String[] names) { return seg(key, names, 0); }
    LinearLayout seg(final String key, String[] names, int def) {
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        final TextView[] opt = new TextView[names.length];
        for (int i = 0; i < names.length; i++) {
            final int v = i;
            TextView o = new TextView(this);
            o.setText(names[i]);
            o.setTextSize(16);
            o.setGravity(Gravity.CENTER);
            o.setPadding(0, (int) dp(14), 0, (int) dp(14));
            o.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) {
                    if (!put(key, v)) { Toast.makeText(Picker.this, "Couldn't save: grant the permission (see below)", Toast.LENGTH_LONG).show(); return; }
                    paintSeg(opt, v);
                }
            });
            opt[i] = o;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (i < names.length - 1) lp.rightMargin = (int) dp(10);
            seg.addView(o, lp);
        }
        paintSeg(opt, Math.max(0, Math.min(names.length - 1, get(key, def))));
        return seg;
    }

    TextView depthStatus;
    void refreshStatus() {
        if (depthStatus == null) return;
        String st = Settings.Global.getString(getContentResolver(), "aodwp_clock_depth_status");
        depthStatus.setText("Status: " + (st == null ? "not started yet (lock the phone once with Depth on)" : st));
    }

    void paintSeg(TextView[] opt, int on) {
        for (int i = 0; i < opt.length; i++) {
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setCornerRadius(dp(16));
            boolean s = i == on;
            bg.setColor(s ? 0xFFEDEDF0 : 0xFF1C1C1F);
            if (!s) bg.setStroke((int) Math.max(1, dp(1)), 0xFF333338);
            opt[i].setBackground(bg);
            opt[i].setTextColor(s ? 0xFF111114 : 0xFFCFCFD4);
        }
    }

    /** Character shown instead of the fingerprint icon (empty = the style's fingerprint icon). */
    LinearLayout charRow() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, (int) dp(14), 0, 0);
        TextView t = new TextView(this);
        t.setText("Lock-screen icon: a character instead of the fingerprint (empty = fingerprint)");
        t.setTextColor(0xFFCFCFD4);
        t.setTextSize(15);
        box.addView(t);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        final android.widget.EditText e = new android.widget.EditText(this);
        String cur = Settings.Global.getString(getContentResolver(), "aodwp_fp_char");
        e.setText(cur == null ? "\u685c" : ("none".equals(cur) ? "" : cur));
        e.setTextColor(Color.WHITE);
        e.setTextSize(30);
        e.setSingleLine(true);
        e.setTypeface(Typeface.create(Typeface.SANS_SERIF, 700, false));
        row.addView(e, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView ok = new TextView(this);
        ok.setText("Apply");
        ok.setTextColor(Color.BLACK);
        ok.setTextSize(15);
        int ph = (int) dp(18), pv = (int) dp(10);
        ok.setPadding(ph, pv, ph, pv);
        GradientDrawable g = new GradientDrawable(); g.setColor(Color.WHITE); g.setCornerRadius(dp(20));
        ok.setBackground(g);
        ok.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String s = e.getText().toString().trim();
                boolean done;
                try { done = Settings.Global.putString(getContentResolver(), "aodwp_fp_char", s.isEmpty() ? "none" : s); }
                catch (Throwable x) { done = false; }
                Toast.makeText(Picker.this, done ? (s.isEmpty() ? "Fingerprint icon back" : s + " set") : "Couldn't save (permission)", Toast.LENGTH_SHORT).show();
            }
        });
        row.addView(ok);
        box.addView(row);
        return box;
    }

    LinearLayout slider(String label, final String key, int def, final int min, int max) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, (int) dp(18), 0, 0);
        final TextView t = new TextView(this);
        t.setTextColor(0xFFCFCFD4);
        t.setTextSize(15);
        box.addView(t);
        final String lbl = label;
        int cur = get(key, def);
        t.setText(lbl + "  " + cur);
        SeekBar sb = new SeekBar(this);
        sb.setMax(max - min);
        sb.setProgress(Math.max(0, Math.min(max - min, cur - min)));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) { t.setText(lbl + "  " + (p + min)); }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {
                if (!put(key, s.getProgress() + min)) Toast.makeText(Picker.this, "Couldn't save: grant the permission (see below)", Toast.LENGTH_LONG).show();
            }
        });
        box.addView(sb);
        return box;
    }

    void choose(int i) {
        if (put("aodwp_fp_style", i)) {
            sel = i;
            put("aodwp_fp", 1);
            paint();
            Toast.makeText(this, NAMES[i] + " set", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "Couldn't save. Run: adb shell pm grant com.adrien.aodwallpaper2 android.permission.WRITE_SECURE_SETTINGS", Toast.LENGTH_LONG).show();
        }
    }

    void paint() {
        for (int i = 0; i < cards.length; i++) {
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(22));
            g.setColor(0xFF111114);
            if (i == sel) g.setStroke((int) dp(2.5f), Color.WHITE);
            else g.setStroke((int) dp(1), 0xFF26262B);
            cards[i].setBackground(g);
        }
    }

    @Override protected void onResume() { super.onResume(); refreshStatus(); for (AnimatedImageDrawable a : anims) a.start(); }
    @Override protected void onPause() { super.onPause(); for (AnimatedImageDrawable a : anims) a.stop(); }
}
