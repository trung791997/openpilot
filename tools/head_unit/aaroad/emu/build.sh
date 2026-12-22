#!/bin/bash
# Builds emu/out/aaroad-emu.apk: the real src/ tree + emu/src (EmuActivity) + the XposedBridge shim, same steps as ../build.sh.
set -eo pipefail
cd "$(dirname "$0")"
SDK=${SDK:-$HOME/Library/Android/sdk}
BT=${BT:-$( (ls -d $SDK/build-tools/34.0.0 $SDK/build-tools/* 2>/dev/null || true) | head -n 1)}
AJ=${AJ:-$( (ls -d $SDK/platforms/android-17/android.jar $SDK/platforms/android-*/android.jar 2>/dev/null || true) | head -n 1)}
XPOSED_JAR=${XPOSED_JAR:-$( (ls /tmp/hu/api-82.jar /private/tmp/claude-501/-Users-peternguyen-firmware-analysis-kit/e987e80a-b750-4258-b7fb-fcd259190fcc/scratchpad/xposed_dl/api-82.jar 2>/dev/null || true) | head -n 1)}
export PATH=/opt/homebrew/opt/openjdk@17/bin:$BT:$PATH
OUT=${EMU_OUT:-out}; SRC=${SRC:-../src}
if [ ! -f ../native/libs/armeabi-v7a/libaaroad_neon.so ] || [ ! -f ../native/libs/arm64-v8a/libaaroad_neon.so ] \
    || [ -n "$(find ../native -maxdepth 1 \( -name '*.c' -o -name '*.h' \) -newer ../native/libs/armeabi-v7a/libaaroad_neon.so 2>/dev/null)" ]; then
  ../native/build.sh
fi
if [ -x "$HOME/.cargo/bin/cargo" ] || command -v cargo >/dev/null 2>&1; then
  if [ ! -f ../native/libs/armeabi-v7a/libaaroad_feed_rs.so ] || [ ! -f ../native/libs/arm64-v8a/libaaroad_feed_rs.so ] \
      || [ -n "$(find ../native_feed_rs -maxdepth 2 \( -name '*.rs' -o -name 'Cargo.toml' \) -newer ../native/libs/armeabi-v7a/libaaroad_feed_rs.so 2>/dev/null)" ]; then
    ../native_feed_rs/build.sh
  fi
fi
rm -rf $OUT; mkdir -p $OUT/classes $OUT/dex $OUT/pkg/lib/armeabi-v7a $OUT/pkg/lib/arm64-v8a
# the shim is compiled from source and listed with the app's files; the jar is compile-time only (Hook/Meter name its hook classes)
javac -source 8 -target 8 -bootclasspath $AJ -cp "$XPOSED_JAR" -d $OUT/classes \
  $(find "$SRC" -name '*.java') $(find src shim -name '*.java') > $OUT/javac.log 2>&1 \
  || { grep -v "bootstrap\|^warning\|^1 warning" $OUT/javac.log || true; echo "emu/build.sh: javac FAILED" >&2; exit 1; }
grep -v "bootstrap\|^warning\|^1 warning" $OUT/javac.log || true
# only the shim's XposedBridge goes in the dex; the other Xposed classes (hook classes, never loaded here) stay off the classpath
$BT/d8 --min-api 17 --lib $AJ --classpath "$XPOSED_JAR" --output $OUT/dex $(find $OUT/classes -name '*.class')
NAV=${NAV:-../../../../openpilot/starpilot/ui}
cp -r ../assets $OUT/assets && mkdir -p $OUT/assets/nav
python3 -c 'import json,sys; print("\n".join(f["file"] for f in json.load(open(sys.argv[1]))["files"]))' $NAV/navigation-assets.json \
  | while read -r f; do cp "$NAV/assets/navigation/$f" $OUT/assets/nav/; done
aapt package -f -M AndroidManifest.xml -S res -A $OUT/assets -I $AJ -F $OUT/unsigned.apk
(cd $OUT/dex && aapt add ../unsigned.apk classes.dex >/dev/null)
cp ../native/libs/armeabi-v7a/libaaroad_neon.so $OUT/pkg/lib/armeabi-v7a/libaaroad_neon.so
cp ../native/libs/arm64-v8a/libaaroad_neon.so $OUT/pkg/lib/arm64-v8a/libaaroad_neon.so
SO_LIST="lib/armeabi-v7a/libaaroad_neon.so lib/arm64-v8a/libaaroad_neon.so"
if [ -f ../native/libs/armeabi-v7a/libaaroad_feed_rs.so ] && [ -f ../native/libs/arm64-v8a/libaaroad_feed_rs.so ]; then
  cp ../native/libs/armeabi-v7a/libaaroad_feed_rs.so $OUT/pkg/lib/armeabi-v7a/libaaroad_feed_rs.so
  cp ../native/libs/arm64-v8a/libaaroad_feed_rs.so $OUT/pkg/lib/arm64-v8a/libaaroad_feed_rs.so
  SO_LIST="$SO_LIST lib/armeabi-v7a/libaaroad_feed_rs.so lib/arm64-v8a/libaaroad_feed_rs.so"
fi
(cd $OUT/pkg && aapt add ../unsigned.apk $SO_LIST >/dev/null)
zipalign -f 4 $OUT/unsigned.apk $OUT/aligned.apk
KS=../debug.keystore
apksigner sign --ks $KS --ks-pass pass:android --v1-signing-enabled true --v2-signing-enabled true --min-sdk-version 17 --out $OUT/aaroad-emu.apk $OUT/aligned.apk
apksigner verify --min-sdk-version 17 $OUT/aaroad-emu.apk && ls -l $OUT/aaroad-emu.apk
