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

Git history holds one commit per source snapshot: v66, v70, v76, v77d, v77j, v87h, v97, v119, v158, v159.

## Source map

| Area | Classes |
|---|---|
| Entry point | `Hook` (package dispatch, SystemUI hooks, logging) |
| Per-process hooks | `Home` + `Fx` (launcher), `Sys` + `Shot` + `EKey` (system_server: power press, sleep, hardware key), `Wp` + `AodDim` (super wallpapers), `Lucent` (Nothing's frosted surfaces) |
| Shared services | `Cfg` (settings cache), `Frame` (frame pacing), `OSpring`, `WpCrop` (wallpaper crop on screen), `Probe` (diagnostics) |
| Settings screen | `Picker`, `ClockEdit` |
| Lock → AOD → wake timeline | `WallDim`, `WallClock`, `ShapeMorph`, `ShadeDim`, `Stage`, `Scene`, `LockFx`, `Curtain` (older, off by default) |
| Lock clock | `Clock` (hooks), `CosClock` (variable font, stretch springs), `Adapt` (colours from the wallpaper), `ClockDigits` (generated outlines), `ClockGlass`, `ClockFx`, `FxRender`, `DepthClock` |
| Lock widgets | `LockWidgets` |
| Home clock and unlock | `HomeClock`, `CosUnlock`, `HyperUnlock`, `HyperTrans` (launcher open/close springs) |
| Home folders and icons | `CosFolder`, `HyperIcons`, `Tone` |
| Glass and materials | `ShaderGlass` (static wallpaper), `LiveBlur` (live wallpaper), `BigGlass`, `HyperGlass`, `WallFrost` (wallpaper textures), `Mat`, `MatGen` |
| Weather | `Weather`, `RainSim`, `Glass` + `GlassFx` (water on the screen), `LightMap`, `SceneLight` |
| Fingerprint | `Fp`, `FpDrop` (off by default) |

## Status

`v159` is the newest source. It is a cleanup and performance build: compiled, **not yet tested on the phone**.
`v158` is the last build that ran on it. See `docs/CHANGELOG.md`.

## What is not in this repo

Signing keys, built APKs, and OEM-derived artwork or models (icon packs, an alternate clock font, the depth model,
ONNX Runtime). No vendor source code is included: what was learned from the system code is written up in prose in
`docs/ARCHITECTURE.md`.
