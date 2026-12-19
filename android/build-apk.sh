#!/usr/bin/env bash
# Packages the built Rust library and the Java glue into a signed APK — no Gradle needed.
#
# Prereqs (all from this workspace's android-sdk):
#   - cargo ndk output at  app/src/main/jniLibs/<abi>/libytm_rs.so
# Env:
#   ANDROID_SDK_ROOT   the SDK (aapt2, d8, zipalign, apksigner, android.jar)
#   ANDROID_BUILD_TOOLS  build-tools version, default 34.0.0
#   KEYSTORE, KEY_ALIAS, KEY_PASS  an existing keystore to sign with (the beta key in
#                      CI); one is generated in build/ when KEYSTORE is not set
# Steps: javac (classes) -> aapt2 (resources + manifest) -> d8 (dex) -> zip -> zipalign
#        -> apksigner.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-/home/user/android-sdk}"
BT="$SDK/build-tools/${ANDROID_BUILD_TOOLS:-34.0.0}"
AAPT2="$BT/aapt2"
D8="$BT/d8"
ZIPALIGN="$BT/zipalign"
APKSIGNER="$BT/apksigner"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
JAVAC="${JAVAC:-javac}"

BUILD="$HERE/build"
OUT_APK="${1:?usage: build-apk.sh out.apk}"

rm -rf "$BUILD"
mkdir -p "$BUILD/compiled-res" "$BUILD/dex" "$BUILD/classes"

# ---- java classes ----
"$JAVAC" --release 8 -nowarn \
    -classpath "$ANDROID_JAR" \
    -d "$BUILD/classes" \
    $(find "$HERE/app/src/main/java" -name '*.java')

# ---- manifest (aapt2 needs a package attribute; Gradle reads none here) ----
MANIFEST="$BUILD/AndroidManifest.xml"
sed 's|<manifest |<manifest package="app.ytrs.mobile" |' \
    "$HERE/app/src/main/AndroidManifest.xml" > "$MANIFEST"

# ---- resources ----
"$AAPT2" compile --dir "$HERE/app/src/main/res" -o "$BUILD/compiled-res/"
FLATS=()
for flat in "$BUILD/compiled-res"/*.flat; do
    FLATS+=(-R "$flat")
done
"$AAPT2" link \
    -o "$BUILD/app-unsigned.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$MANIFEST" \
    --min-sdk-version 26 \
    --target-sdk-version 34 \
    "${FLATS[@]}" \
    --auto-add-overlay

# ---- dex ----
# No --release: R8 8.2's optimizer crashes on these classes; plain desugaring works.
"$D8" --lib "$ANDROID_JAR" --output "$BUILD/dex" $(find "$BUILD/classes" -name '*.class')
cp "$BUILD/dex/classes.dex" "$BUILD/classes.dex"

# ---- assemble ----
(cd "$BUILD" && zip -q -j app-unsigned.apk classes.dex)
# The Rust side's shared library, at lib/<abi>/ inside the APK.
for so in "$HERE"/app/src/main/jniLibs/*/libytm_rs.so; do
    abi="$(basename "$(dirname "$so")")"
    mkdir -p "$BUILD/lib/$abi"
    cp "$so" "$BUILD/lib/$abi/"
done
(cd "$BUILD" && zip -q -r app-unsigned.apk lib)

# ---- align + sign ----
"$ZIPALIGN" -f -p 4 "$BUILD/app-unsigned.apk" "$BUILD/app-aligned.apk"
KS="${KEYSTORE:-$BUILD/ytrs.keystore}"
KEY_ALIAS="${KEY_ALIAS:-ytrs}"
KEY_PASS="${KEY_PASS:-ytrs-mobile-beta}"
if [ ! -f "$KS" ]; then
    # No key given (local build): make a throwaway one.
    keytool -genkeypair -keystore "$KS" -alias "$KEY_ALIAS" \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass "$KEY_PASS" -keypass "$KEY_PASS" \
        -dname "CN=YTRS Mobile, OU=App, O=YTRS, L=Internet, S=Internet, C=ID" >/dev/null 2>&1
fi
"$APKSIGNER" sign \
    --ks "$KS" --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$KEY_PASS" --key-pass "pass:$KEY_PASS" \
    --out "$OUT_APK" "$BUILD/app-aligned.apk"
"$APKSIGNER" verify --print-certs "$OUT_APK" >/dev/null
echo "APK ready: $OUT_APK"
