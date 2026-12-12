#!/bin/bash
set -e
export JAVA_HOME=~/tools/jdk-17.0.21.1+2
export PATH=$JAVA_HOME/bin:$PATH
SDK=~/android-sdk
BT=$SDK/build-tools/30.0.3
AJAR=$SDK/platforms/android-30/android.jar
rm -rf build && mkdir -p build/classes build/dex
# compile stubs + module (stubs are compile-time only, excluded from dex below via separate dir)
mkdir -p build/stubclasses
javac -encoding UTF-8 -source 8 -target 8 -nowarn -cp "$AJAR" -d build/stubclasses $(find stubs -name '*.java')
javac -encoding UTF-8 -source 8 -target 8 -nowarn -cp "$AJAR:build/stubclasses" -d build/classes $(find src -name '*.java')
# dex only the module classes
$BT/d8 --lib "$AJAR" --output build/dex $(find build/classes -name '*.class')
# resources + manifest
$BT/aapt2 compile --dir res -o build/res.zip
$BT/aapt2 link -o build/unsigned.apk -I "$AJAR" --manifest AndroidManifest.xml build/res.zip
# add dex + xposed_init
cd build
mkdir -p assets && cp ../assets/xposed_init assets/
cp dex/classes.dex .
zip -q unsigned.apk classes.dex assets/xposed_init
cd ..
$BT/zipalign -f 4 build/unsigned.apk build/aligned.apk
# debug key
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
# unique output name every build (same-name APK downloads fail on Zen's phone)
VN=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' AndroidManifest.xml | head -1)
OUT="build/Zen-${VN}-$(date +%Y%m%d-%H%M%S).apk"
$BT/apksigner sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out "$OUT" build/aligned.apk
$BT/apksigner verify --print-certs "$OUT" | head -2
ls -la "$OUT"
