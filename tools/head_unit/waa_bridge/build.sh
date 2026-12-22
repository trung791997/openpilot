#!/bin/bash
set -eo pipefail
cd "$(dirname "$0")"
if ! javac -version >/dev/null 2>&1 && [ -x /opt/homebrew/opt/openjdk@17/bin/javac ]; then
  export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
  export PATH="/opt/homebrew/opt/openjdk@17/bin:$PATH"
fi
SDK=${SDK:-$HOME/Library/Android/sdk}
BT="${BT:-$( (ls -d "$SDK"/build-tools/34.0.0 "$SDK"/build-tools/* 2>/dev/null || true) | head -n 1)}"
AJ="${AJ:-$( (ls -d "$SDK"/platforms/android-17/android.jar "$SDK"/platforms/android-*/android.jar 2>/dev/null || true) | head -n 1)}"
export PATH="$BT:$PATH"

# Rebuild native relay (prefer Rust no_std when cargo is available).
# shortcut: keep C fallback in native/ only until Rust libwaarelay.so is verified on the physical Civic HU.
if [ -x "$HOME/.cargo/bin/cargo" ] || command -v cargo >/dev/null 2>&1; then
  if [ ! -f native/libs/armeabi-v7a/libwaarelay.so ] || [ ! -f native/libs/arm64-v8a/libwaarelay.so ] \
      || [ -n "$(find native_rs -maxdepth 2 \( -name '*.rs' -o -name 'Cargo.toml' \) -newer native/libs/armeabi-v7a/libwaarelay.so 2>/dev/null)" ]; then
    ./native_rs/build.sh
  fi
elif [ ! -f native/libs/armeabi-v7a/libwaarelay.so ] || [ ! -f native/libs/arm64-v8a/libwaarelay.so ] \
    || [ -n "$(find native -maxdepth 1 \( -name '*.c' -o -name '*.h' \) -newer native/libs/armeabi-v7a/libwaarelay.so 2>/dev/null)" ]; then
  ./native/build.sh
fi

rm -rf out; mkdir -p out/classes out/dex out/pkg/lib/armeabi-v7a out/pkg/lib/arm64-v8a
javac -source 8 -target 8 -bootclasspath "$AJ" -d out/classes $(find src -name '*.java') > out/javac.log 2>&1 \
  || { grep -v "bootstrap\|^warning\|^1 warning" out/javac.log || true; echo "build.sh: javac FAILED" >&2; exit 1; }
grep -v "bootstrap\|^warning\|^1 warning" out/javac.log || true
"$BT/d8" --min-api 17 --lib "$AJ" --output out/dex $(find out/classes -name '*.class')
aapt package -f -M AndroidManifest.xml -S res -I "$AJ" -F out/unsigned.apk
(cd out/dex && aapt add ../unsigned.apk classes.dex >/dev/null)
cp native/libs/armeabi-v7a/libwaarelay.so out/pkg/lib/armeabi-v7a/libwaarelay.so
cp native/libs/arm64-v8a/libwaarelay.so out/pkg/lib/arm64-v8a/libwaarelay.so
(cd out/pkg && aapt add ../unsigned.apk lib/armeabi-v7a/libwaarelay.so lib/arm64-v8a/libwaarelay.so >/dev/null)
zipalign -f 4 out/unsigned.apk out/aligned.apk
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android -keypass android -alias waabridge -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=waabridge" >/dev/null 2>&1
apksigner sign --ks debug.keystore --ks-pass pass:android --v1-signing-enabled true --v2-signing-enabled true --min-sdk-version 17 --out out/waabridge.apk out/aligned.apk
apksigner verify --min-sdk-version 17 out/waabridge.apk && ls -l out/waabridge.apk
