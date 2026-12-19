# AOD Wallpaper Hook

An LSPosed / Vector (Xposed) module for a rooted **Nothing Phone (4a) Pro** (Nothing OS, Android 17). It reworks
the lock screen, always-on display (AOD) and home-screen transitions: one smooth timeline from the power press,
a stretchy variable-weight lock clock that morphs into the home clock, glass surfaces, weather effects and an
Apple-style settings screen.

Package `com.adrien.aodwallpaper2`, log tag `AODWP29`. Hooked processes: `com.android.systemui`,
`com.nothing.launcher`, `android` (system_server), `com.nothing.wallpaper`.

## Repository layout

```
src/com/adrien/aodwallpaper2/   module sources (Java 8, no lambdas)
manifest/                        AndroidManifest.xml + apktool.yml used by the build
build/build.sh                   compile, dex, package and sign (env-configured, see docs/BUILDING.md)
assets/                          only the open-licence font; the rest is supplied locally (assets/README.md)
docs/
  INSTALL.md                     install, restart, logs, presets
  BUILDING.md                    toolchain and how to build
  ARCHITECTURE.md                how it works and what was found in the system code
  SETTINGS.md                    every aodwp_* setting, default and where it is used (generated)
  CHANGELOG.md                   version notes
  notes/                         implementation notes for the launcher/unlock/glass/icon hooks
  history/                       the original v1 hook and the first fix plan
tools/
  gen_settings_doc.py            regenerates docs/SETTINGS.md
  digits/                        generator for the custom clock digits (ClockDigits.java)
  pc/                            PowerShell helpers for a Windows PC with adb
```

Git history holds source snapshots tagged `v66 v70 v76 v77d v77j v87h v97 v119`.

## Source map

| Area | Classes |
|---|---|
| Entry, settings UI, logging | `Hook` (all hooks), `Picker` (settings screen), `Probe`, `Frame` (frame pacing), `OSpring` |
| Lock → AOD → wake timeline | `WallDim`, `WallClock`, `ShadeDim`, `Stage`, `Scene`, `Curtain` (older, switchable), `LockFx` |
| Lock clock | `CosClock` (variable font, stretch springs), `ClockDigits` (generated outline digits), `ClockEdit`, `ClockGlass`, `ClockFx`, `FxRender`, `DepthClock` (depth-matted clock) |
| Home clock and unlock | `HomeClock`, `CosUnlock`, `HyperUnlock`, `HyperTrans` (launcher open/close springs) |
| Home folders and icons | `CosFolder`, `HyperIcons`, `Tone` |
| Glass and materials | `Glass`, `BigGlass`, `HyperGlass`, `GlassFx`, `WallFrost`, `Mat`, `MatGen` |
| Weather | `Weather`, `RainSim`, `LightMap`, `SceneLight` |
| Misc | `FpDrop` (fingerprint unlock animation), `EKey` (hardware key), `WpCrop` |

## Status

`v119` is the newest source. The last version tested on the phone is `v112e`; `v113` to `v119` were built but
not yet installed (see `docs/CHANGELOG.md`).

## What is not in this repo

Signing keys, built APKs, and OEM-derived artwork or models (icon packs, an alternate clock font, the depth model,
ONNX Runtime). No vendor source code is included: what was learned from the system code is written up in prose in
`docs/ARCHITECTURE.md`.
