#!/usr/bin/env bash
#
# build-apk.sh — build a signed Slot Switch APK with nothing but the Android SDK
# build-tools (aapt2 / javac / d8 / zipalign / apksigner). No Gradle, no network,
# no Maven. Handy for building on-device (Termux + a Linux container) where a
# full Gradle run is heavy.
#
# For a normal desktop build just open the project in Android Studio, or run
# `./gradlew assembleRelease`.
#
# Env knobs (all optional):
#   ANDROID_SDK_ROOT   path to the SDK (default: $HOME/android-sdk)
#   BUILD_TOOLS        build-tools version (default: highest installed)
#   PLATFORM           compile platform dir name (default: highest android-NN)
#   KEYSTORE           signing keystore (default: debug keystore, auto-created)

set -euo pipefail

PKG="rw.dc.slotswitch"
MIN_SDK=26
TARGET_SDK=34

here="$(cd "$(dirname "$0")" && pwd)"
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/android-sdk}}"
[ -d "$sdk" ] || { echo "error: SDK not found at '$sdk' (set ANDROID_SDK_ROOT)"; exit 1; }

bt="${BUILD_TOOLS:-$(ls "$sdk/build-tools" | sort -V | tail -1)}"
plat="${PLATFORM:-$(ls "$sdk/platforms" | sort -V | tail -1)}"
BT="$sdk/build-tools/$bt"
ANDROID_JAR="$sdk/platforms/$plat/android.jar"
echo ">> build-tools $bt · platform $plat"

out="$here/out"
rm -rf "$out"
mkdir -p "$out/gen" "$out/classes" "$out/dex"

# aapt2 needs a 'package' on <manifest>; the checked-in manifest leaves it to
# the Gradle 'namespace'. Inject it into a throwaway copy.
manifest="$out/AndroidManifest.xml"
sed "s|<manifest |<manifest package=\"$PKG\" |" \
    "$here/app/src/main/AndroidManifest.xml" > "$manifest"

echo ">> compiling resources"
"$BT/aapt2" compile --dir "$here/app/src/main/res" -o "$out/res.zip"

echo ">> linking resources + manifest"
"$BT/aapt2" link \
    -o "$out/base.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$manifest" \
    --java "$out/gen" \
    --min-sdk-version "$MIN_SDK" \
    --target-sdk-version "$TARGET_SDK" \
    --version-code 1 \
    --version-name 1.0 \
    "$out/res.zip"

echo ">> compiling Java"
mapfile -t srcs < <(find "$here/app/src/main/java" "$out/gen" -name '*.java')
javac --release 17 -classpath "$ANDROID_JAR" -d "$out/classes" "${srcs[@]}"

echo ">> dexing"
mapfile -t classes < <(find "$out/classes" -name '*.class')
# Prefer the r8.jar bundled with cmdline-tools: some build-tools d8 builds
# (e.g. 34.0.0's 8.2.2-dev) crash dexing enums compiled by JDK 21.
r8jar="$(ls "$sdk"/cmdline-tools/*/lib/r8.jar 2>/dev/null | sort -V | tail -1 || true)"
if [ -n "$r8jar" ]; then
    echo "   using $r8jar"
    java -cp "$r8jar" com.android.tools.r8.D8 \
        --release --min-api "$MIN_SDK" --lib "$ANDROID_JAR" \
        --output "$out/dex" "${classes[@]}"
else
    "$BT/d8" --release --min-api "$MIN_SDK" --lib "$ANDROID_JAR" \
        --output "$out/dex" "${classes[@]}"
fi

echo ">> packaging dex"
cp "$out/base.apk" "$out/unsigned.apk"
( cd "$out/dex" && "$BT/aapt" add -k "$out/unsigned.apk" classes.dex >/dev/null )

echo ">> zipalign"
"$BT/zipalign" -f -p 4 "$out/unsigned.apk" "$out/aligned.apk"

# Signing key: reuse an existing debug keystore, or mint one.
ks="${KEYSTORE:-$HOME/.android/debug.keystore}"
if [ ! -f "$ks" ]; then
    echo ">> creating debug keystore at $ks"
    mkdir -p "$(dirname "$ks")"
    keytool -genkeypair -keystore "$ks" -storepass android -keypass android \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

echo ">> signing"
"$BT/apksigner" sign \
    --ks "$ks" --ks-pass pass:android --key-pass pass:android \
    --min-sdk-version "$MIN_SDK" \
    --out "$here/SlotSwitch.apk" "$out/aligned.apk"
"$BT/apksigner" verify --print-certs "$here/SlotSwitch.apk" >/dev/null

echo ""
echo ">> done: $here/SlotSwitch.apk"
ls -l "$here/SlotSwitch.apk"
