#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

SDK="${SDK:-$HOME/Library/Android/sdk}"
BT="${BT:-$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -n 1)}"
AJ="${AJ:-$(ls "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1)}"
export PATH="/opt/homebrew/opt/openjdk@17/bin:$BT:$PATH"

rm -rf out
mkdir -p out/classes out/dex

javac -source 8 -target 8 -bootclasspath "$AJ" -d out/classes $(find src -name '*.java') > out/javac.log 2>&1 \
  || { grep -v "bootstrap\|^warning\|^1 warning" out/javac.log || true; echo "build.sh: javac FAILED" >&2; exit 1; }
grep -v "bootstrap\|^warning\|^1 warning" out/javac.log || true

"$BT/d8" --min-api 26 --lib "$AJ" --output out/dex $(find out/classes -name '*.class')
aapt package -f -M AndroidManifest.xml -S res -I "$AJ" -F out/unsigned.apk
(cd out/dex && aapt add ../unsigned.apk classes.dex >/dev/null)
zipalign -f 4 out/unsigned.apk out/aligned.apk
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android -keypass android -alias waatunephone -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=WaaTunePhone" >/dev/null 2>&1
apksigner sign --ks debug.keystore --ks-pass pass:android --v1-signing-enabled true --v2-signing-enabled true --min-sdk-version 26 --out out/WaaTunePhone.apk out/aligned.apk
apksigner verify --min-sdk-version 26 out/WaaTunePhone.apk && ls -lh out/WaaTunePhone.apk
