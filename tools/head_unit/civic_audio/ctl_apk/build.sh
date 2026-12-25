#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home}"
export PATH="$JAVA_HOME/bin:$PATH"

ANDROID_JAR="${ANDROID_JAR:-$HOME/Library/Android/sdk/platforms/android-37.0/android.jar}"
BT="${BT:-$HOME/Library/Android/sdk/build-tools/36.0.0}"
KEYSTORE="${KEYSTORE:-$HOME/.android/debug.keystore}"

if [[ ! -f "$ANDROID_JAR" ]]; then
  echo "ERROR: android.jar not found at $ANDROID_JAR (set ANDROID_JAR)" >&2
  exit 1
fi
if [[ ! -x "$BT/aapt" || ! -x "$BT/d8" || ! -x "$BT/apksigner" ]]; then
  echo "ERROR: build-tools not found at $BT (set BT)" >&2
  exit 1
fi

if [[ ! -f "$KEYSTORE" ]]; then
  mkdir -p "$(dirname "$KEYSTORE")"
  keytool -genkey -v -keystore "$KEYSTORE" -storepass android \
    -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
fi

BUILD_DIR="$(mktemp -d)"
trap 'rm -rf "$BUILD_DIR"' EXIT

mkdir -p "$BUILD_DIR/cls" "$BUILD_DIR/dex"

javac -source 8 -target 8 -cp "$ANDROID_JAR" -d "$BUILD_DIR/cls" \
  "$SCRIPT_DIR"/src/com/starpilot/civicaudioctl/*.java

"$BT/d8" --min-api 17 --lib "$ANDROID_JAR" --output "$BUILD_DIR/dex" \
  "$BUILD_DIR"/cls/com/starpilot/civicaudioctl/*.class

"$BT/aapt" package -f -M "$SCRIPT_DIR/AndroidManifest.xml" -I "$ANDROID_JAR" \
  -F "$BUILD_DIR/unsigned.apk"
(cd "$BUILD_DIR/dex" && "$BT/aapt" add "$BUILD_DIR/unsigned.apk" classes.dex >/dev/null)

"$BT/zipalign" -f 4 "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/aligned.apk"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android \
  --key-pass pass:android --v1-signing-enabled true --v2-signing-enabled false \
  --v3-signing-enabled false --v4-signing-enabled false \
  --out "$SCRIPT_DIR/CivicAudioCtl.apk" "$BUILD_DIR/aligned.apk"

"$BT/apksigner" verify "$SCRIPT_DIR/CivicAudioCtl.apk"
echo "Built and signed: $SCRIPT_DIR/CivicAudioCtl.apk"
