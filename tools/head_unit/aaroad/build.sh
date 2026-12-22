#!/bin/bash
set -eo pipefail
cd "$(dirname "$0")"
# SDK (build-tools 34.0.0 + platforms;android-17) and the Xposed API jar; override with SDK=... XPOSED_JAR=...
SDK=${SDK:-$HOME/Library/Android/sdk}
BT=${BT:-$( (ls -d $SDK/build-tools/34.0.0 $SDK/build-tools/* 2>/dev/null || true) | head -n 1)}
AJ=${AJ:-$( (ls -d $SDK/platforms/android-17/android.jar $SDK/platforms/android-*/android.jar 2>/dev/null || true) | head -n 1)}
XPOSED_JAR=${XPOSED_JAR:-/tmp/hu/api-82.jar}; export PATH="/opt/homebrew/opt/openjdk@17/bin:$BT:$PATH"  # aapt, zipalign, apksigner from build-tools
if [ ! -f native/libs/armeabi-v7a/libaaroad_neon.so ] || [ ! -f native/libs/arm64-v8a/libaaroad_neon.so ] \
    || [ -n "$(find native -maxdepth 1 \( -name '*.c' -o -name '*.h' \) -newer native/libs/armeabi-v7a/libaaroad_neon.so 2>/dev/null)" ]; then
  ./native/build.sh
fi
if [ -x "$HOME/.cargo/bin/cargo" ] || command -v cargo >/dev/null 2>&1; then
  if [ ! -f native/libs/armeabi-v7a/libaaroad_feed_rs.so ] || [ ! -f native/libs/arm64-v8a/libaaroad_feed_rs.so ] \
      || [ -n "$(find native_feed_rs -maxdepth 2 \( -name '*.rs' -o -name 'Cargo.toml' -o -name 'build.sh' \) -newer native/libs/armeabi-v7a/libaaroad_feed_rs.so 2>/dev/null)" ]; then
    ./native_feed_rs/build.sh
  fi
fi
rm -rf out; mkdir -p out/classes out/dex out/pkg/lib/armeabi-v7a out/pkg/lib/arm64-v8a
# javac's exit status decides; its warning noise is filtered (grep exiting 1 on no output is not an error)
javac -source 8 -target 8 -bootclasspath $AJ -cp "$XPOSED_JAR" -d out/classes $(find src -name '*.java') > out/javac.log 2>&1 \
  || { grep -v "bootstrap\|^warning\|^1 warning" out/javac.log || true; echo "build.sh: javac FAILED" >&2; exit 1; }
grep -v "bootstrap\|^warning\|^1 warning" out/javac.log || true
$BT/d8 --min-api 17 --lib $AJ --classpath "$XPOSED_JAR" --output out/dex $(find out/classes -name '*.class')
# the turn card's arrows are the StarPilot Auto car screen's own (the files its manifest lists), copied in at build
# time so the two screens cannot drift apart; NavArrow reads them from assets/nav/
NAV=${NAV:-../../../openpilot/starpilot/ui}
cp -r assets out/assets && mkdir -p out/assets/nav
python3 -c 'import json,sys; print("\n".join(f["file"] for f in json.load(open(sys.argv[1]))["files"]))' $NAV/navigation-assets.json \
  | while read -r f; do cp "$NAV/assets/navigation/$f" out/assets/nav/; done
aapt package -f -M AndroidManifest.xml -S res -A out/assets -I $AJ -F out/unsigned.apk
(cd out/dex && aapt add ../unsigned.apk classes.dex >/dev/null)
cp native/libs/armeabi-v7a/libaaroad_neon.so out/pkg/lib/armeabi-v7a/libaaroad_neon.so
cp native/libs/arm64-v8a/libaaroad_neon.so out/pkg/lib/arm64-v8a/libaaroad_neon.so
SO_LIST="lib/armeabi-v7a/libaaroad_neon.so lib/arm64-v8a/libaaroad_neon.so"
if [ -f native/libs/armeabi-v7a/libaaroad_feed_rs.so ] && [ -f native/libs/arm64-v8a/libaaroad_feed_rs.so ]; then
  cp native/libs/armeabi-v7a/libaaroad_feed_rs.so out/pkg/lib/armeabi-v7a/libaaroad_feed_rs.so
  cp native/libs/arm64-v8a/libaaroad_feed_rs.so out/pkg/lib/arm64-v8a/libaaroad_feed_rs.so
  SO_LIST="$SO_LIST lib/armeabi-v7a/libaaroad_feed_rs.so lib/arm64-v8a/libaaroad_feed_rs.so"
fi
(cd out/pkg && aapt add ../unsigned.apk $SO_LIST >/dev/null)
zipalign -f 4 out/unsigned.apk out/aligned.apk
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android -keypass android -alias aaroad -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=aaroad" >/dev/null 2>&1
apksigner sign --ks debug.keystore --ks-pass pass:android --v1-signing-enabled true --v2-signing-enabled true --min-sdk-version 17 --out out/aaroad.apk out/aligned.apk
apksigner verify --min-sdk-version 17 out/aaroad.apk && ls -l out/aaroad.apk
