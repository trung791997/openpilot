#!/bin/bash
set -eo pipefail
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export PATH="$JAVA_HOME/bin:$HOME/Library/Android/sdk/build-tools/36.0.0:$PATH"
cd "$(dirname "$0")"
BT=$HOME/Library/Android/sdk/build-tools/36.0.0
AJ=$HOME/Library/Android/sdk/platforms/android-36/android.jar
rm -rf out && mkdir -p out/classes out/dex
javac -source 8 -target 8 -Xlint:-options -bootclasspath "$AJ" -d out/classes $(find src -name '*.java')
"$BT/d8" --min-api 26 --lib "$AJ" --output out/dex $(find out/classes -name '*.class')
"$BT/aapt" package -f -M AndroidManifest.xml -S res -I "$AJ" -F out/unsigned.apk
(cd out/dex && "$BT/aapt" add ../unsigned.apk classes.dex >/dev/null)
"$BT/zipalign" -f 4 out/unsigned.apk out/aligned.apk
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android -keypass android -alias clustercast -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=ClusterCast" >/dev/null 2>&1
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android --v1-signing-enabled true --v2-signing-enabled true --min-sdk-version 26 --out out/ClusterCast.apk out/aligned.apk
"$BT/apksigner" verify --min-sdk-version 26 out/ClusterCast.apk
ls -lh out/ClusterCast.apk
