# Changelog

Only what is known is listed; earlier builds exist as tagged source snapshots (`v66 v70 v76 v77d v77j v87h v97 v119 v158 v159`).

* **v159**: cleanup and performance. Compiled, not yet tested on the phone.
  * Lock / unlock: the wallpaper crop is no longer looked up through system calls on the first frame of every transition.
  * Launcher: the home clock no longer asks system_server for the keyguard state twice per frame; the widget-pinning hook
    sits on the workspace instead of on every view's scroll callback.
  * Settings: cached until they change (they expired together every 30 s); the Adaptive clock no longer writes five
    settings during transitions for the removed glaze.
  * Weather: the layers check every 2 s instead of 8 times a second while the weather is off.
  * Logging: off after start-up unless `aodwp_debug = 1`; repeated errors are limited.
  * Stability: one failed glass frame no longer turns the glass off until the next restart.
  * Fixes: the Adaptive AOD colours assumed a 57 % AOD wallpaper brightness where 26 % is used; the settings screen showed
    fingerprint size defaults that were not the real ones.
  * Removed: the glaze (`Glaze`, `ClockGlaze`, its settings and wallpaper copy) and unused methods. `Hook.java` is split
    into one file per class.
* **v158**: lock morph from a short home clock: the speed stretch is measured at the taller end, so it wobbles less.
* **v157**: glaze switched off: the clock no longer bends the wallpaper.
* **v155**: the lock clock's position is published only after it has held still for 500 ms.
* **v138**: lock and unlock morphs blend two shapes laid out once (`ShapeMorph`).
* **v133 to v135**: lock morph: one drawer while the frame pump runs, start on steady frames, eased speed stretch.
* **v119**: lock-clock digits retraced from the reference photo: the 2 has an S-curve diagonal that tapers and a hairline
  arm, the 0 has constant 54-unit sides and very thin arch apexes, the 3 is two stacked 2-arches, 9/6/7/8 follow the
  same style. The digit pitch is 188 (was 236), so the clock is narrower at the same size. Includes the v118 fix.
  Built, not yet tested on the phone.
* **v118**: wake stretch back to the v80 behaviour: trigger on doze amount only, default wake damping 0.52 (was 0.38 in
  v112e). Fixes the two-step stretch when waking from AOD. Not yet tested on the phone.
* **v113 to v117**: built, not yet installed (the PC link was down).
* **v112e**: last version installed and tested on the phone.
* **v97**: the baseline reinstalled after v98 to v100 were rejected; source tagged `v97`.
* **v81l** (2026-12-13): lock from home to AOD approved: `WallDim` + `WallClock`, clock pinned at its lock-screen spot,
  date above the clock, one smooth dim curve. No source snapshot of this exact build is kept.
