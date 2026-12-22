#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

if ! javac -version >/dev/null 2>&1 && [ -x /opt/homebrew/opt/openjdk@17/bin/javac ]; then
  export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
  export PATH="/opt/homebrew/opt/openjdk@17/bin:$PATH"
fi

SDK=${SDK:-$HOME/Library/Android/sdk}
BT="${BT:-$( (ls -d "$SDK"/build-tools/34.0.0 "$SDK"/build-tools/* 2>/dev/null || true) | head -n 1)}"
AJ="${AJ:-$( (ls -d "$SDK"/platforms/android-17/android.jar "$SDK"/platforms/android-*/android.jar 2>/dev/null || true) | head -n 1)}"
export PATH="$BT:$PATH"

rm -rf out
mkdir -p out/classes out/dex out/test-classes

javac -source 8 -target 8 -bootclasspath "$AJ" -d out/classes $(find src -name '*.java') > out/javac.log 2>&1 \
  || { grep -v "bootstrap\|^warning\|^1 warning" out/javac.log || true; echo "build.sh: javac FAILED" >&2; exit 1; }
grep -v "bootstrap\|^warning\|^1 warning" out/javac.log || true

# Run host JVM unit test on pure model/EQ logic
if [ -d test ]; then
  echo "=== Host JVM tests: DolbyCieloTest ==="
  javac -source 8 -target 8 -d out/test-classes src/com/starpilot/dolbycielo/DolbyState.java src/com/starpilot/dolbycielo/AudioEnginesState.java test/DolbyCieloTest.java
  java -cp out/test-classes DolbyCieloTest
fi

"$BT/d8" --min-api 17 --lib "$AJ" --output out/dex $(find out/classes -name '*.class')
aapt package -f -M AndroidManifest.xml -S res -I "$AJ" -F out/unsigned.apk
(cd out/dex && aapt add ../unsigned.apk classes.dex >/dev/null)
zipalign -f 4 out/unsigned.apk out/aligned.apk
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android -keypass android -alias dolbycielo -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=dolbycielo" >/dev/null 2>&1
apksigner sign --ks debug.keystore --ks-pass pass:android --v1-signing-enabled true --v2-signing-enabled true --min-sdk-version 17 --out out/DolbyCielo.apk out/aligned.apk
apksigner verify --min-sdk-version 17 out/DolbyCielo.apk && ls -lh out/DolbyCielo.apk
