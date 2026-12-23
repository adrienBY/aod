# Building

The module is plain Java compiled with `javac --release 8` (no lambdas), converted with dex-tools' `dx`, packed
with apktool and signed with uber-apk-signer. There is no Gradle project.

## Toolchain

| Variable | What |
|---|---|
| `ANDROID_JAR` | `android.jar` for the target API level |
| `XPOSED_API` | folder or jar with the Xposed API classes (compile-time only, not packaged) |
| `DEX_LIB` | `lib/` folder of dex-tools 2.4 (`com.android.dx.command.Main`) |
| `APKTOOL` | `apktool.jar` (2.12.1 used) |
| `UAS` | `uber-apk-signer.jar` |
| `KEYSTORE`, `KS_ALIAS`, `KS_PASS` (`KS_KEY_PASS`) | signing key |
| `ASSETS_DIR`, `LIBS_DIR`, `RES_DIR`, `EXTRA_JARS` | optional, see [assets/README.md](../assets/README.md) |

```
build/build.sh v160            # -> out/v160.apk
```

Use the **same signing key for every build**: `adb install -r` rejects an APK signed with a different key, and the
key is deliberately not in this repo. Create one once with `keytool -genkeypair -v -keystore my.keystore -alias <alias> -keyalg RSA -keysize 2048 -validity 36500`
and keep a private backup.

## Quick compile check

```
javac --release 8 -nowarn -cp "$ANDROID_JAR:$XPOSED_API:$EXTRA_JARS" -d /tmp/x $(find src -name '*.java')
```

`build.sh` stops on a compile error.

## Generated files

* `docs/SETTINGS.md`: `python3 tools/gen_settings_doc.py`
* `src/.../ClockDigits.java`: `python3 tools/digits/export.py` (needs `skia-python`; `verify.py` also needs `numpy`).
  The digit outlines are defined in `tools/digits/digits.py`; the export quantises them to 1/16 unit and
  stores them as base64 polygons drawn with an even-odd fill.
