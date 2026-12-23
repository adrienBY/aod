#!/usr/bin/env bash
# Build and sign the Xposed module APK from this repo.
#
#   build/build.sh <label> [out-dir]      ->  <out-dir>/<label>.apk   (out-dir defaults to ./out)
#
# Required environment (nothing is bundled, see docs/BUILDING.md):
#   ANDROID_JAR   android.jar of the target API level
#   XPOSED_API    folder or jar with the Xposed API classes (compile-time only)
#   DEX_LIB       folder with dex-tools' lib/*.jar (its dx command is used, min-sdk 26)
#   APKTOOL       apktool.jar
#   UAS           uber-apk-signer.jar
#   KEYSTORE KS_ALIAS KS_PASS [KS_KEY_PASS]   signing key. Keep the SAME key between builds:
#                 `adb install -r` refuses an APK signed with a different one.
# Optional:
#   ASSETS_DIR    extra assets folder (default: ./assets); see assets/README.md
#   LIBS_DIR      native libs, arch folders inside (e.g. arm64-v8a/)  -> lib/
#   RES_DIR       extra Android resources (icons)               -> res/
#   EXTRA_JARS    colon-separated jars merged into classes.dex
#   SCOPE         comma list of recommended-scope packages
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
LABEL=${1:?usage: build/build.sh <label> [out-dir]}; OUT=${2:-$ROOT/out}
for v in ANDROID_JAR XPOSED_API DEX_LIB APKTOOL UAS KEYSTORE KS_ALIAS KS_PASS; do : "${!v:?set $v (see header of build/build.sh)}"; done
KS_KEY_PASS=${KS_KEY_PASS:-$KS_PASS}
SCOPE=${SCOPE:-com.android.systemui,com.nothing.launcher,system,com.nothing.wallpaper}
ENTRY=com.adrien.aodwallpaper2.Hook
ASSETS_DIR=${ASSETS_DIR:-$ROOT/assets}

W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
CP="$ANDROID_JAR:$XPOSED_API${EXTRA_JARS:+:$EXTRA_JARS}"

# 1. compile (Java 8 source level, no lambdas) and fail loudly
mkdir -p "$W/cls"
javac --release 8 -nowarn -cp "$CP" -d "$W/cls" $(find "$ROOT/src" -name '*.java')

# 2. merge extra jars, dex
for j in ${EXTRA_JARS//:/ }; do (cd "$W/cls" && unzip -o -q "$j" -x 'META-INF/*'); done
(cd "$W/cls" && jar cf ../h.jar .)
java -cp "$DEX_LIB/*" com.android.dx.command.Main --dex --min-sdk-version=26 --output="$W/classes.dex" "$W/h.jar"

# 3. assemble the apktool project
P=$W/proj; mkdir -p "$P/res/values" "$P/assets"
cp "$W/classes.dex" "$P/"
echo "$ENTRY" > "$P/assets/xposed_init"
[ -d "$ASSETS_DIR" ] && cp -r "$ASSETS_DIR"/. "$P/assets/"
[ -n "${LIBS_DIR:-}" ] && mkdir -p "$P/lib" && cp -r "$LIBS_DIR"/. "$P/lib/"
[ -n "${RES_DIR:-}" ] && cp -r "$RES_DIR"/. "$P/res/"
sed "s/AOD Wallpaper Hook v2/$LABEL/" "$ROOT/manifest/AndroidManifest.xml" > "$P/AndroidManifest.xml"
printf '<?xml version="1.0" encoding="utf-8"?><resources><string name="app_name">%s</string><string-array name="module_scope">%s</string-array></resources>' \
  "$LABEL" "$(for s in ${SCOPE//,/ }; do printf '<item>%s</item>' "$s"; done)" > "$P/res/values/strings.xml"
cp "$ROOT/manifest/apktool.yml" "$P/"

# 4. pack and sign
java -jar "$APKTOOL" b "$P" -o "$W/u.apk" >/dev/null
java -jar "$UAS" -a "$W/u.apk" --ks "$KEYSTORE" --ksAlias "$KS_ALIAS" --ksPass "$KS_PASS" --ksKeyPass "$KS_KEY_PASS" -o "$W/s" >/dev/null
mkdir -p "$OUT"; cp "$W"/s/*-signed.apk "$OUT/$LABEL.apk"
echo "built $OUT/$LABEL.apk"
