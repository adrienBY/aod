package com.adrien.aodwallpaper2;

import android.os.SystemClock;

/**
 * v105 Phase 0 probes (log only, aodwp_probe=0 silences them). One lock cycle answers what the custom lock layer needs:
 * which doze states and display power states the phone goes through, and whether the wallpaper and the clock view
 * still draw (and how often) in each of them - i.e. can the wallpaper own the clock on the AOD.
 * A line on every doze/display change with the draw counts of the state just left, plus the first draws of each state
 * and one line per minute while dozing.
 */
final class Probe {
    private Probe() {}

    static boolean on() { return Lucent.g("aodwp_probe", 1) == 1; }

    private static volatile String doze = "?";
    private static volatile int disp = -1;
    private static volatile long since;
    private static int wp, view;
    private static long lastWpLog, lastViewLog;

    private static String dname(int s) {
        switch (s) { case 1: return "OFF"; case 2: return "ON"; case 3: return "DOZE"; case 4: return "DOZE_SUSPEND";
            case 5: return "VR"; case 6: return "ON_SUSPEND"; default: return String.valueOf(s); }
    }
    private static String tag() { return doze + "/" + dname(disp) + " +" + (SystemClock.uptimeMillis() - since) + "ms"; }

    /** DozeMachine.transitionTo (main thread). */
    static void doze(String st) {
        if (!on()) return;
        Hook.log("probe doze " + doze + " -> " + st + " (left after " + (SystemClock.uptimeMillis() - since) + " ms: wallpaper draws " + wp + ", clock view draws " + view + ")");
        doze = st; since = SystemClock.uptimeMillis(); wp = 0; view = 0; lastWpLog = 0; lastViewLog = 0;
    }

    /** DozeScreenState applying a display state (main thread). */
    static void display(int st) {
        if (!on() || st == disp) return;
        Hook.log("probe display " + dname(disp) + " -> " + dname(st) + " in " + doze + " (wallpaper draws " + wp + ", clock view draws " + view + ")");
        disp = st;
    }

    /** Every wallpaper frame (wallpaper thread). */
    static void wallDraw() {
        if (!on() || doze.equals("?") || doze.equals("FINISH") || doze.equals("UNINITIALIZED")) return;
        wp++;
        long now = SystemClock.uptimeMillis();
        if (wp <= 3 || now - lastWpLog > 60000) { lastWpLog = now; Hook.log("probe wallpaper draw #" + wp + " in " + tag()); }
    }

    /** Every lock clock view draw while not interactive (main thread). */
    static void viewDraw(boolean awake) {
        if (!on() || awake) return;
        view++;
        long now = SystemClock.uptimeMillis();
        if (view <= 3 || now - lastViewLog > 60000) { lastViewLog = now; Hook.log("probe clock view draw #" + view + " in " + tag()); }
    }
}
