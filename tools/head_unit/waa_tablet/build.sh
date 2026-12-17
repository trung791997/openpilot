#!/bin/bash
set -eo pipefail
cd "$(dirname "$0")"
if ! javac -version >/dev/null 2>&1 && [ -x /opt/homebrew/opt/openjdk@17/bin/javac ]; then
  export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
  export PATH="/opt/homebrew/opt/openjdk@17/bin:$PATH"
fi
SDK=${SDK:-$HOME/Library/Android/sdk}; BT=$SDK/build-tools/36.0.0; AJ=$SDK/platforms/android-36/android.jar
export PATH="$BT:$PATH"
rm -rf out; mkdir -p out/classes out/dex
javac --release 8 -classpath "$AJ" -d out/classes $(find src -name '*.java') > out/javac.log 2>&1 \
  || { cat out/javac.log; echo "build.sh: javac FAILED" >&2; exit 1; }
grep -v "^warning\|^[0-9]* warning\|source value 8\|bootstrap" out/javac.log || true
"$BT/d8" --min-api 31 --lib "$AJ" --output out/dex $(find out/classes -name '*.class')
aapt2 link -o out/unsigned.apk -I "$AJ" --manifest AndroidManifest.xml --min-sdk-version 31 --target-sdk-version 34
(cd out/dex && zip -q ../unsigned.apk classes.dex)
zipalign -f 4 out/unsigned.apk out/aligned.apk
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android -keypass android -alias waatablet -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=waatablet" >/dev/null 2>&1
apksigner sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android --v1-signing-enabled true --v2-signing-enabled true --min-sdk-version 31 --out out/waatablet.apk out/aligned.apk
apksigner verify --min-sdk-version 31 out/waatablet.apk && ls -l out/waatablet.apk
