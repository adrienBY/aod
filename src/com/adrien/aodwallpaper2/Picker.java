package com.adrien.aodwallpaper2;

import android.app.Activity;
import android.content.ContentResolver;
import android.graphics.Color;
import android.graphics.BitmapFactory;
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

        root.addView(liveBox());
        root.addView(iconsBox());
        root.addView(depthBox());
        root.addView(weatherBox());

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
        Runnable fpReset = new Runnable() { public void run() { if (put("aodwp_fp_style", 1)) { sel = 1; paint(); } }};
        resets.add(fpReset);
        TextView fr = new TextView(this);
        fr.setText("Fingerprint style: back to the default (Halo)");
        fr.setTextColor(0xFFCFCFD4); fr.setTextSize(15);
        LinearLayout frRow = withReset(fr, fpReset);
        frRow.setPadding(0, (int) dp(18), 0, 0);
        root.addView(frRow);
        LinearLayout.LayoutParams ral = new LinearLayout.LayoutParams(-1, -2);
        ral.topMargin = (int) dp(34);
        root.addView(resetAll(), ral);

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
        box.addView(colorBox("Icon tint", "aodwp_hicons_tint", -1, 0xff3a3c42));
        box.addView(colorBox("Icon background", "aodwp_cos_tile_color", -1, 0xffe9eaee));
        box.addView(slider("Frosted blur (0 = solid tile)", "aodwp_cos_tile_blur", 0, 0, 100));
        return box;
    }


    /** v85: weather on the lock and home screens (Weather.java). */
    /** v87 live wallpapers: real footage clips with their own themes, played by LiveWall. */
    LinearLayout liveBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, 0, 0, (int) dp(26));
        TextView h = new TextView(this);
        h.setText("Live wallpapers");
        h.setTextColor(Color.WHITE); h.setTextSize(30);
        h.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        box.addView(h);
        TextView sub = new TextView(this);
        sub.setText("Real 4K footage in slow motion. The AOD keeps only the glowing highlights, waking brings the colour back in a sweep, unlocking pushes the camera in, and tilting the phone moves the view.");
        sub.setTextColor(0xFF8A8A90); sub.setTextSize(14);
        sub.setPadding(0, (int) dp(4), 0, (int) dp(14));
        box.addView(sub);
        java.io.File d = LiveWall.dir(this);
        String[] fs = d.list();
        java.util.ArrayList<String> keys = new java.util.ArrayList<>();
        if (fs != null) { java.util.Arrays.sort(fs); for (String f : fs) if (f.endsWith(".mp4")) keys.add(f.substring(0, f.length() - 4)); }
        if (keys.isEmpty()) {
            TextView e = new TextView(this); e.setText("No clips yet (" + d + ")"); e.setTextColor(0xFF8A8A90); e.setTextSize(13); box.addView(e); return box;
        }
        String cur = null;
        try { cur = Settings.Global.getString(getContentResolver(), "aodwp_lw_clip"); } catch (Throwable ignored) {}
        boolean ours = false;
        try { android.app.WallpaperInfo wi = android.app.WallpaperManager.getInstance(this).getWallpaperInfo(); ours = wi != null && wi.getServiceName().endsWith(".LiveWall"); } catch (Throwable ignored) {}
        android.widget.GridLayout grid = new android.widget.GridLayout(this);
        grid.setColumnCount(4);
        int cw = (int) ((getResources().getDisplayMetrics().widthPixels - dp(36)) / 4);
        for (final String k : keys) {
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL); col.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
            col.setPadding((int) dp(4), 0, (int) dp(4), (int) dp(12));
            android.widget.ImageView iv = new android.widget.ImageView(this);
            iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setCornerRadius(dp(14)); bg.setColor(0xFF1C1C20);
            boolean sel = ours && k.equals(cur);
            bg.setStroke((int) dp(2), sel ? 0xFFE8E8EC : 0x00000000);
            iv.setBackground(bg); iv.setClipToOutline(true);
            int pd = (int) dp(2); iv.setPadding(pd, pd, pd, pd);
            try {
                BitmapFactory.Options o = new BitmapFactory.Options(); o.inSampleSize = 2;
                iv.setImageBitmap(BitmapFactory.decodeFile(new java.io.File(d, k + ".jpg").getAbsolutePath(), o));
            } catch (Throwable ignored) {}
            col.addView(iv, new LinearLayout.LayoutParams(cw - (int) dp(8), (int) ((cw - dp(8)) * 20 / 9f)));
            String name = k;
            try {
                java.io.File jf = new java.io.File(d, k + ".json");
                byte[] b = new byte[(int) jf.length()]; java.io.FileInputStream in = new java.io.FileInputStream(jf); int n = 0; while (n < b.length) { int r = in.read(b, n, b.length - n); if (r < 0) break; n += r; } in.close();
                name = new org.json.JSONObject(new String(b, "UTF-8")).optString("name", k);
            } catch (Throwable ignored) {}
            TextView t = new TextView(this);
            t.setText(name); t.setTextColor(sel ? Color.WHITE : 0xFFCFCFD4); t.setTextSize(12);
            t.setGravity(android.view.Gravity.CENTER); t.setPadding(0, (int) dp(6), 0, 0);
            col.addView(t);
            final boolean isOurs = ours;
            col.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { pickLive(k, isOurs); } });
            grid.addView(col);
        }
        box.addView(grid);
        return box;
    }

    void pickLive(final String key, boolean ours) {
        boolean ok = false;
        try { ok = Settings.Global.putString(getContentResolver(), "aodwp_lw_clip", key); } catch (Throwable ignored) {}
        if (!ok) try { Runtime.getRuntime().exec(new String[]{"su", "-c", "settings put global aodwp_lw_clip " + key}).waitFor(); } catch (Throwable ignored) {}
        if (!ours) {
            try {
                startActivity(new android.content.Intent(android.app.WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
                    .putExtra(android.app.WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, new android.content.ComponentName(this, LiveWall.class)));
            } catch (Throwable t) { android.widget.Toast.makeText(this, "Open: " + t, android.widget.Toast.LENGTH_LONG).show(); }
        } else recreate();
    }

    /** v86 wheel themes: a photo wallpaper plus its own GPU effect. Neon is the first one. */
    LinearLayout themesBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, 0, 0, (int) dp(26));
        TextView h = new TextView(this);
        h.setText("Themes");
        h.setTextColor(Color.WHITE);
        h.setTextSize(30);
        h.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        box.addView(h);
        final TextView sub = new TextView(this);
        sub.setText("A photo wallpaper with its own effect. Neon Rain: rain falls at real depth in the photo, behind the shop fronts and in front of you, splashes on the street, the awning and the clock, with lightning.");
        sub.setTextColor(0xFF8A8A90);
        sub.setTextSize(14);
        sub.setPadding(0, (int) dp(4), 0, (int) dp(14));
        box.addView(sub);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        final String[] names = {"Off", "Neon Rain", "Alpine Hour", "Ink", "Phase"};
        final String[] files = {null, "theme_neon.jpg", null, null, null};
        final int cur = get("aodwp_theme", 0);
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
            android.widget.ImageView iv = new android.widget.ImageView(this);
            iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setCornerRadius(dp(14)); bg.setColor(0xFF1C1C20);
            bg.setStroke((int) dp(2), i == cur ? 0xFFE8E8EC : 0x00000000);
            iv.setBackground(bg); iv.setClipToOutline(true);
            int pd = (int) dp(2); iv.setPadding(pd, pd, pd, pd);
            if (files[i] != null) {
                try {
                    java.io.InputStream in = getAssets().open(files[i]);
                    BitmapFactory.Options o = new BitmapFactory.Options(); o.inSampleSize = 8;
                    iv.setImageBitmap(BitmapFactory.decodeStream(in, null, o)); in.close();
                } catch (Throwable ignored) {}
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int) dp(58), (int) dp(124));
            col.addView(iv, lp);
            TextView t = new TextView(this);
            t.setText(i == 0 || files[i] != null ? names[i] : names[i] + "\nsoon");
            t.setTextColor(i == 0 || files[i] != null ? 0xFFCFCFD4 : 0xFF5A5A60);
            t.setTextSize(11); t.setGravity(android.view.Gravity.CENTER);
            t.setPadding(0, (int) dp(6), 0, 0);
            col.addView(t);
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, -2, 1f);
            row.addView(col, cp);
            if (i != 0 && files[i] == null) continue;
            col.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { applyTheme(idx, files[idx], sub); } });
        }
        box.addView(row);
        return box;
    }

    void applyTheme(final int idx, final String file, final TextView status) {
        if (idx == 0) {
            put("aodwp_theme", 0); put("aodwp_wx", 0);
            android.widget.Toast.makeText(this, "Theme off (wallpaper kept)", android.widget.Toast.LENGTH_SHORT).show();
            recreate(); return;
        }
        android.widget.Toast.makeText(this, "Applying…", android.widget.Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() { public void run() {
            String err = null;
            try {
                java.io.InputStream in = getAssets().open(file);
                android.app.WallpaperManager.getInstance(Picker.this).setStream(in, null, true,
                    android.app.WallpaperManager.FLAG_SYSTEM | android.app.WallpaperManager.FLAG_LOCK);
                in.close();
            } catch (Throwable t) { err = t.toString(); }
            if (idx == 1) { put("aodwp_wx", 2); put("aodwp_wx_where", 3); put("aodwp_wx_depth", 1); put("aodwp_clock_depth", 0); }
            put("aodwp_theme", idx);
            final String e = err;
            runOnUiThread(new Runnable() { public void run() {
                android.widget.Toast.makeText(Picker.this, e == null ? "Theme applied" : "Wallpaper failed: " + e, android.widget.Toast.LENGTH_LONG).show();
                recreate();
            }});
        }}).start();
    }

    LinearLayout weatherBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, 0, 0, (int) dp(26));
        TextView h = new TextView(this);
        h.setText("Weather");
        h.setTextColor(Color.WHITE);
        h.setTextSize(30);
        h.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
        box.addView(h);
        TextView sub = new TextView(this);
        sub.setText("Snow settles on the clock, notifications, icons and widgets and melts slowly. Rain streaks past and splashes on them. Rain on glass runs down the screen, clears the fog and refracts what's behind it. Applies within a second.");
        sub.setTextColor(0xFF8A8A90);
        sub.setTextSize(14);
        sub.setPadding(0, (int) dp(4), 0, (int) dp(14));
        box.addView(sub);
        box.addView(seg("aodwp_wx", new String[]{"Off", "Snow", "Rain", "Glass"}, 0));
        TextView w = new TextView(this);
        w.setText("Where");
        w.setTextColor(0xFFCFCFD4);
        w.setTextSize(15);
        w.setPadding(0, (int) dp(18), 0, (int) dp(8));
        box.addView(w);
        box.addView(segVals("aodwp_wx_where", new String[]{"Lock", "Home", "Both"}, new int[]{1, 2, 3}, 3));
        box.addView(slider("Intensity", "aodwp_wx_amt", 55, 5, 100));
        box.addView(slider("Wind (negative = from the right)", "aodwp_wx_wind", 6, -50, 50));
        TextView o = new TextView(this);
        o.setText("Snow piles up on objects");
        o.setTextColor(0xFFCFCFD4);
        o.setTextSize(15);
        o.setPadding(0, (int) dp(18), 0, (int) dp(8));
        box.addView(o);
        box.addView(seg("aodwp_wx_pile", new String[]{"Off", "On"}, 1));
        TextView d = new TextView(this);
        d.setText("Depth layers (far flakes behind the UI, out-of-focus ones in front)");
        d.setTextColor(0xFFCFCFD4);
        d.setTextSize(15);
        d.setPadding(0, (int) dp(18), 0, (int) dp(8));
        box.addView(d);
        box.addView(seg("aodwp_wx_depth", new String[]{"Off", "On"}, 1));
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
        sub.setText("Depth effect (still image wallpapers): on the lock screen the clock slides behind the wallpaper's subject. On AOD it stays in front. The subject is found once per image, then it's instant on every page.");
        sub.setTextColor(0xFF8A8A90);
        sub.setTextSize(14);
        sub.setPadding(0, (int) dp(4), 0, (int) dp(14));
        box.addView(sub);
        box.addView(seg("aodwp_clock_depth", new String[]{"In front", "Depth"}, 0));
        depthStatus = new TextView(this);
        depthStatus.setTextColor(0xFF8A8A90);
        depthStatus.setTextSize(12);
        depthStatus.setTypeface(Typeface.MONOSPACE);
        depthStatus.setPadding(0, (int) dp(10), 0, 0);
        box.addView(depthStatus);
        refreshStatus();
        box.addView(slider("Depth cut (lower = more goes behind)", "aodwp_clock_depth_cut", 50, 15, 95));
        box.addView(clockEditorButton());
        box.addView(slider("Clock size", "aodwp_cos_clock_size", CosClock.SIZE_PERMILLE, 100, 700));
        box.addView(slider("Clock height on the lock screen (stretch)", "aodwp_cos_clock_hght", CosClock.H_LOCK, 60, 1000));
        box.addView(slider("Clock width (stretch, permille)", "aodwp_cos_clock_xs", 1000, 400, 2500));
        resets.add(new Runnable() { public void run() { put("aodwp_cos_clock_dx", 0); put("aodwp_cos_clock_top", 128); }});
        box.addView(colorBox("First digit colour", "aodwp_cos_clock_accent", CosClock.RED, CosClock.RED));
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

    /**
     * v82 colour setting: saturation/brightness square + hue bar, a "Default" button (stores def) and a
     * "Match wallpaper" toggle (key + "_wp" = 1: the module takes the tone from the current wallpaper).
     * shown = colour displayed for the default value (-1 means "stock" for the icon tint).
     */
    LinearLayout colorBox(String label, final String key, final int def, final int shown) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, (int) dp(22), 0, 0);
        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        final View sw = new View(this);
        head.addView(sw, new LinearLayout.LayoutParams((int) dp(22), (int) dp(22)));
        final TextView t = new TextView(this);
        t.setTextColor(0xFFCFCFD4);
        t.setTextSize(15);
        t.setPadding((int) dp(10), 0, 0, 0);
        head.addView(t);
        box.addView(head);
        final ColorPick cp = new ColorPick(this);
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(-1, (int) dp(190));
        cl.topMargin = (int) dp(10);
        box.addView(cp, cl);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, (int) dp(10), 0, 0);
        final TextView[] b = {new TextView(this), new TextView(this)};
        b[0].setText("Default"); b[1].setText("Match wallpaper");
        for (int i = 0; i < 2; i++) {
            b[i].setTextSize(15); b[i].setGravity(Gravity.CENTER);
            b[i].setPadding(0, (int) dp(12), 0, (int) dp(12));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (i == 0) lp.rightMargin = (int) dp(10);
            row.addView(b[i], lp);
        }
        box.addView(row);
        final String wkey = key + "_wp";
        final Runnable show = new Runnable() { public void run() {
            int v = get(key, def);
            boolean wp = get(wkey, 0) == 1;
            int c = v == -1 ? shown : v;
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(c);
            g.setStroke((int) Math.max(1, dp(1)), 0xFF55555B);
            sw.setBackground(g);
            t.setText(wp ? label0(key) + "  ·  wallpaper tone" : label0(key) + "  ·  " + (v == def ? "default" : String.format("#%06X", c & 0xFFFFFF)));
            cp.set(c);
            cp.setAlpha(wp ? 0.35f : 1f);
            paintSeg(b, wp ? 1 : (v == def ? 0 : -1));
        }};
        labels.put(key, label);
        cp.listener = new ColorPick.Listener() {
            public void changed(int c, boolean done) {
                GradientDrawable g = new GradientDrawable();
                g.setShape(GradientDrawable.OVAL); g.setColor(c);
                sw.setBackground(g);
                if (!done) return;
                if (!put(key, c) || !put(wkey, 0)) { Toast.makeText(Picker.this, "Couldn't save: grant the permission (see below)", Toast.LENGTH_LONG).show(); return; }
                show.run();
            }
        };
        b[0].setOnClickListener(new View.OnClickListener() { @Override public void onClick(View x) {
            if (!put(key, def) || !put(wkey, 0)) { Toast.makeText(Picker.this, "Couldn't save", Toast.LENGTH_LONG).show(); return; }
            show.run();
        }});
        b[1].setOnClickListener(new View.OnClickListener() { @Override public void onClick(View x) {
            boolean on = get(wkey, 0) == 1;
            if (!put(wkey, on ? 0 : 1)) { Toast.makeText(Picker.this, "Couldn't save", Toast.LENGTH_LONG).show(); return; }
            show.run();
        }});
        show.run();
        resets.add(new Runnable() { public void run() { put(key, def); put(wkey, 0); show.run(); }});
        return box;
    }
    final java.util.HashMap<String, String> labels = new java.util.HashMap<>();
    String label0(String key) { String l = labels.get(key); return l == null ? key : l; }

    /** Saturation/value square on top, hue bar below. */
    static final class ColorPick extends View {
        interface Listener { void changed(int color, boolean done); }
        Listener listener;
        final float[] hsv = {0f, 1f, 1f};
        final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final android.graphics.RectF sq = new android.graphics.RectF(), hb = new android.graphics.RectF();
        int drag;   // 0 none, 1 square, 2 hue bar
        float d;
        ColorPick(android.content.Context c) { super(c); d = c.getResources().getDisplayMetrics().density; }
        void set(int c) { Color.colorToHSV(c, hsv); invalidate(); }
        int color() { return Color.HSVToColor(hsv); }
        @Override protected void onDraw(android.graphics.Canvas c) {
            float w = getWidth(), h = getHeight(), bar = 26 * d, gap = 12 * d, r = 14 * d;
            sq.set(0, 0, w, h - bar - gap);
            hb.set(0, h - bar, w, h);
            int hue = Color.HSVToColor(new float[]{hsv[0], 1f, 1f});
            android.graphics.Shader sat = new android.graphics.LinearGradient(0, 0, w, 0, Color.WHITE, hue, android.graphics.Shader.TileMode.CLAMP);
            android.graphics.Shader val = new android.graphics.LinearGradient(0, 0, 0, sq.bottom, 0x00000000, 0xFF000000, android.graphics.Shader.TileMode.CLAMP);
            p.setStyle(android.graphics.Paint.Style.FILL);
            p.setShader(new android.graphics.ComposeShader(sat, val, android.graphics.PorterDuff.Mode.SRC_OVER));
            c.drawRoundRect(sq, r, r, p);
            int[] hs = new int[7];
            for (int i = 0; i < 7; i++) hs[i] = Color.HSVToColor(new float[]{i * 60f % 360f, 1f, 1f});
            hs[6] = hs[0];
            p.setShader(new android.graphics.LinearGradient(0, 0, w, 0, hs, null, android.graphics.Shader.TileMode.CLAMP));
            c.drawRoundRect(hb, bar / 2, bar / 2, p);
            p.setShader(null);
            // markers
            float mx = sq.left + hsv[1] * sq.width(), my = sq.top + (1f - hsv[2]) * sq.height();
            ring(c, mx, my, 11 * d, color());
            ring(c, hb.left + bar / 2 + hsv[0] / 360f * (hb.width() - bar), hb.centerY(), bar / 2 + 2 * d, hue);
        }
        void ring(android.graphics.Canvas c, float x, float y, float r, int fill) {
            p.setStyle(android.graphics.Paint.Style.FILL); p.setColor(fill); c.drawCircle(x, y, r, p);
            p.setStyle(android.graphics.Paint.Style.STROKE); p.setStrokeWidth(3 * d); p.setColor(Color.WHITE); c.drawCircle(x, y, r, p);
            p.setStrokeWidth(1 * d); p.setColor(0x66000000); c.drawCircle(x, y, r + 2 * d, p);
        }
        @Override public boolean onTouchEvent(android.view.MotionEvent e) {
            float x = e.getX(), y = e.getY();
            if (e.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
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
            boolean done = a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL;
            if (done) drag = 0;
            invalidate();
            if (listener != null) listener.changed(color(), done);
            return true;
        }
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
        final int fdef = def;
        Runnable r = new Runnable() { public void run() { if (!put(key, fdef)) { fail(); return; } paintSeg(opt, fdef); }};
        resets.add(r);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(seg, new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(resetBtn(r));
        return row;
    }

    /** seg() storing vals[i] instead of the index. */
    LinearLayout segVals(final String key, String[] names, final int[] vals, int def) {
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        final TextView[] opt = new TextView[names.length];
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            TextView o = new TextView(this);
            o.setText(names[i]);
            o.setTextSize(16);
            o.setGravity(Gravity.CENTER);
            o.setPadding(0, (int) dp(14), 0, (int) dp(14));
            o.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View x) {
                    if (!put(key, vals[idx])) { Toast.makeText(Picker.this, "Couldn't save: grant the permission (see below)", Toast.LENGTH_LONG).show(); return; }
                    paintSeg(opt, idx);
                }
            });
            opt[i] = o;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (i < names.length - 1) lp.rightMargin = (int) dp(10);
            seg.addView(o, lp);
        }
        int cur = get(key, def), sel = vals.length - 1;
        for (int i = 0; i < vals.length; i++) if (vals[i] == cur) sel = i;
        paintSeg(opt, sel);
        int di = 0; for (int i = 0; i < vals.length; i++) if (vals[i] == def) di = i;
        final int fdef = def, fdi = di;
        Runnable r = new Runnable() { public void run() { if (!put(key, fdef)) { fail(); return; } paintSeg(opt, fdi); }};
        resets.add(r);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(seg, new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(resetBtn(r));
        return row;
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
        Runnable cr = new Runnable() { public void run() {
            try { Settings.Global.putString(getContentResolver(), "aodwp_fp_char", null); } catch (Throwable ignored) {}
            e.setText("\u685c");
        }};
        resets.add(cr);
        row.addView(resetBtn(cr));
        box.addView(row);
        return box;
    }

    final java.util.ArrayList<Runnable> resets = new java.util.ArrayList<>();
    void fail() { Toast.makeText(this, "Couldn't save: grant the permission (see below)", Toast.LENGTH_LONG).show(); }

    /** Small circular-arrow button that restores one setting's default. */
    TextView resetBtn(final Runnable r) {
        TextView b = new TextView(this);
        b.setText("\u21BA");
        b.setTextSize(20);
        b.setTextColor(0xFFCFCFD4);
        b.setGravity(Gravity.CENTER);
        b.setContentDescription("Reset to default");
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(0xFF1C1C1F);
        g.setStroke((int) Math.max(1, dp(1)), 0xFF333338);
        b.setBackground(g);
        b.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            r.run(); Toast.makeText(Picker.this, "Reset to default", Toast.LENGTH_SHORT).show(); }});
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int) dp(40), (int) dp(40));
        lp.leftMargin = (int) dp(10);
        b.setLayoutParams(lp);
        return b;
    }
    LinearLayout withReset(View content, Runnable r) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(content, new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(resetBtn(r));
        return row;
    }

    /** v84: opens the to-scale lock screen where the clock is dragged and stretched with handles. */
    TextView clockEditorButton() {
        TextView b = new TextView(this);
        b.setText("Place and stretch the clock…");
        b.setTextSize(16);
        b.setGravity(Gravity.CENTER);
        b.setTextColor(0xFF2BD9A0);
        b.setPadding(0, (int) dp(14), 0, (int) dp(14));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(16)); g.setColor(0xFF1C1C1F); g.setStroke((int) Math.max(1, dp(1)), 0xFF2A5A4C);
        b.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = (int) dp(14);
        b.setLayoutParams(lp);
        b.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) {
            try { openClockEditor(); }
            catch (Throwable t) { Toast.makeText(Picker.this, "Editor failed: " + t, Toast.LENGTH_LONG).show(); }
        } });
        return b;
    }

    void openClockEditor() {
        final android.app.Dialog dlg = new android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        final FrameLayout fl = new FrameLayout(this);
        fl.setBackgroundColor(0xFF0E0F12);
        final TextView info = new TextView(this);
        info.setTextColor(0xFFB9BDC6);
        info.setTextSize(13);
        info.setTypeface(Typeface.MONOSPACE);
        info.setGravity(Gravity.CENTER);
        final ClockEdit ed = new ClockEdit(this, new ClockEdit.Store() {
            public int get(String k, int d) { return Picker.this.get(k, d); }
            public boolean put(String k, int v) { return Picker.this.put(k, v); }
            public void changed(String r) { info.setText(r); }
        });
        fl.addView(ed, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setPadding((int) dp(16), 0, (int) dp(16), (int) dp(14));
        bar.addView(info, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, (int) dp(10), 0, 0);
        TextView reset = editorBtn("Reset", 0xFFFF6B63), done = editorBtn("Done", 0xFF2BD9A0);
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(0, -2, 1f);
        l1.rightMargin = (int) dp(10);
        row.addView(reset, l1);
        row.addView(done, new LinearLayout.LayoutParams(0, -2, 1f));
        bar.addView(row);
        FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        fl.addView(bar, bl);
        reset.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { ed.reset(); } });
        done.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { dlg.dismiss(); } });
        info.setText("drag the clock · side handles stretch · corner or pinch scales");
        dlg.setContentView(fl);
        dlg.show();
    }

    TextView editorBtn(String t, int col) {
        TextView b = new TextView(this);
        b.setText(t); b.setTextSize(16); b.setGravity(Gravity.CENTER); b.setTextColor(col);
        b.setPadding(0, (int) dp(14), 0, (int) dp(14));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(16)); g.setColor(0xFF1C1C1F); g.setStroke((int) Math.max(1, dp(1)), 0xFF3A3A40);
        b.setBackground(g);
        return b;
    }

    /** Bottom of the page: every setting in the app back to its default (tap twice). */
    TextView resetAll() {
        final TextView b = new TextView(this);
        b.setText("Reset everything to default");
        b.setTextSize(16);
        b.setGravity(Gravity.CENTER);
        b.setTextColor(0xFFFF6B63);
        b.setPadding(0, (int) dp(14), 0, (int) dp(14));
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(16)); g.setColor(0xFF1C1C1F); g.setStroke((int) Math.max(1, dp(1)), 0xFF55302E);
        b.setBackground(g);
        b.setOnClickListener(new View.OnClickListener() {
            long armed;
            @Override public void onClick(View v) {
                long now = android.os.SystemClock.uptimeMillis();
                if (now - armed > 3000) { armed = now; b.setText("Tap again to reset everything"); return; }
                armed = 0;
                for (Runnable r : resets) try { r.run(); } catch (Throwable ignored) {}
                b.setText("Reset everything to default");
                Toast.makeText(Picker.this, "All settings back to default", Toast.LENGTH_SHORT).show();
            }
        });
        return b;
    }

    LinearLayout slider(String label, final String key, int def, final int min, int max) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, (int) dp(18), 0, 0);
        final TextView t = new TextView(this);
        t.setTextColor(0xFFCFCFD4);
        t.setTextSize(15);
        final String lbl = label;
        int cur = get(key, def);
        t.setText(lbl + "  " + cur);
        final SeekBar sb = new SeekBar(this);
        final int fdef = def;
        box.addView(withReset(t, new Runnable() { public void run() {
            if (!put(key, fdef)) { fail(); return; }
            sb.setProgress(Math.max(0, fdef - min)); t.setText(lbl + "  " + fdef);
        }}));
        resets.add(new Runnable() { public void run() { put(key, fdef); sb.setProgress(Math.max(0, fdef - min)); t.setText(lbl + "  " + fdef); }});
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
