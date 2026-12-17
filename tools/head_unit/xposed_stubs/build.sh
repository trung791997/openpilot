#!/bin/bash
set -eo pipefail
cd "$(dirname "$0")"
if ! javac -version >/dev/null 2>&1 && [ -x /opt/homebrew/opt/openjdk@17/bin/javac ]; then
  export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
  export PATH="/opt/homebrew/opt/openjdk@17/bin:$PATH"
fi
SDK=${SDK:-$HOME/Library/Android/sdk}; AJ=$SDK/platforms/android-17/android.jar
rm -rf out && mkdir -p out/classes
javac -source 8 -target 8 -bootclasspath "$AJ" -d out/classes $(find src -name '*.java')
jar cf out/xposed-stubs.jar -C out/classes .
ls -l out/xposed-stubs.jar
