# Assets

Committed here: `GlassClock.ttf` + `GlassClock_OFL.txt` (open-licence font used by the lock clock).

**Not committed** (OEM-derived artwork or large binaries; supply them locally and point `ASSETS_DIR` / `LIBS_DIR`
at them when you build, see `docs/BUILDING.md`):

| What | Where it goes | Notes |
|---|---|---|
| ColorOS/OxygenOS icon-pack glyphs (`uxm_*.png`) | `assets/` | used by the home icon plates (`HyperIcons`) |
| App/wallpaper icons (`*_icon.webp`, `*_press.webp`) | `assets/` | folder and tile artwork |
| `OPPOSans4.0No.ttf` | `assets/` | text of the lock widgets |
| `OPPOBigClock06.ttf` | `assets/` | optional alternative clock face |
| `da2s_q8.onnx` | `assets/` | depth model for the depth clock (`DepthClock`) |
| `libonnxruntime.so`, `libonnxruntime4j_jni.so` | `LIBS_DIR/arm64-v8a/` | ONNX Runtime for the depth model |
| `ort-desugared.jar` | `EXTRA_JARS` | ONNX Runtime Java API, desugared for Java 8 |

Which feature needs which file is listed above. I have not checked that every feature degrades cleanly when one is missing.
