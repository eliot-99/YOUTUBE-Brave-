#!/bin/bash
# Build YouTube-Brave.apk without Gradle. Requires JDK + Android SDK build-tools 34 + platform 34.
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_SDK:-$HOME/workspace/tools/android-build/sdk}"
JDK="${JAVA_HOME:-$HOME/workspace/tools/android-build/jdk}"
export PATH="$JDK/bin:$PATH"
BT="$SDK/build-tools/34.0.0"; JAR="$SDK/platforms/android-34/android.jar"
rm -rf build/classes build/gen build/dex; mkdir -p build/classes build/gen build/dex dist
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/app-unsigned.apk -I "$JAR" --manifest AndroidManifest.xml \
  --java build/gen --min-sdk-version 26 --target-sdk-version 34 build/res.zip
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$JAR" -d build/classes \
  $(find src build/gen -name '*.java') 2>/dev/null || \
javac -encoding UTF-8 -source 8 -target 8 -cp "$JAR" -d build/classes $(find src build/gen -name '*.java')
"$BT/d8" --lib "$JAR" --min-api 26 --output build/dex $(find build/classes -name '*.class')
cd build
# classes.dex must be at apk root
cp dex/classes.dex classes.dex && zip -q app-unsigned.apk classes.dex && rm classes.dex && cd ..
"$BT/zipalign" -f 4 build/app-unsigned.apk build/app-aligned.apk
if [ ! -f build/debug.keystore ]; then
  keytool -genkeypair -keystore build/debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Alieno,O=Alieno,C=IN" >/dev/null 2>&1
fi
"$BT/apksigner" sign --min-sdk-version 21 --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true --ks build/debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out dist/YouTube-Brave.apk build/app-aligned.apk
"$BT/apksigner" verify dist/YouTube-Brave.apk && ls -lh dist/YouTube-Brave.apk
