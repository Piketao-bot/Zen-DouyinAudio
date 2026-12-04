#!/bin/bash
# Builds the module APK with a plain JDK + Android SDK. No Gradle.
# Requirements: JDK 17 (JAVA_HOME), Android SDK platform android-30 and
# build-tools 30.0.3 (ANDROID_HOME). Signing uses a debug keystore generated
# on first build (debug.keystore in this folder) — keep it if you publish
# updates, so new versions install over old ones.
set -e
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-$HOME/tools/jdk-17}"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="${ANDROID_HOME:-$HOME/android-sdk}"
BT="$SDK/build-tools/30.0.3"
AJAR="$SDK/platforms/android-30/android.jar"
rm -rf build && mkdir -p build/classes build/dex build/stubclasses
# Xposed API stubs are compile-time only and are NOT packaged into the APK.
javac -encoding UTF-8 -source 8 -target 8 -nowarn -cp "$AJAR" -d build/stubclasses $(find stubs -name '*.java')
javac -encoding UTF-8 -source 8 -target 8 -nowarn -cp "$AJAR:build/stubclasses" -d build/classes $(find src -name '*.java')
"$BT/d8" --lib "$AJAR" --output build/dex $(find build/classes -name '*.class')
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/unsigned.apk -I "$AJAR" --manifest AndroidManifest.xml build/res.zip
cd build
mkdir -p assets && cp ../assets/xposed_init assets/
cp dex/classes.dex .
zip -q unsigned.apk classes.dex assets/xposed_init
cd ..
"$BT/zipalign" -f 4 build/unsigned.apk build/aligned.apk
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out build/Zen.apk build/aligned.apk
ls -la build/Zen.apk
