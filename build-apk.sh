#!/usr/bin/env bash
# KD Daily — Gradle-free APK build (aapt2 + kotlinc + d8 + apksigner).
# The app has zero external dependencies, so this produces the same APK
# as the Gradle build. Requires: JDK 17, Android SDK (platform 34,
# build-tools 34), Kotlin compiler. Set JAVA_HOME / ANDROID_HOME /
# KOTLINC_HOME if they are not on PATH.
set -euo pipefail
cd "$(dirname "$0")"

JAVA_HOME="${JAVA_HOME:-$HOME/workspace/android-toolchain/jdk}"
ANDROID_HOME="${ANDROID_HOME:-$HOME/workspace/android-toolchain/sdk}"
KOTLINC_HOME="${KOTLINC_HOME:-$HOME/workspace/android-toolchain/kotlinc}"
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"
BT="$ANDROID_HOME/build-tools/34.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
OUT="app/build/manual"
rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

echo "== aapt2 compile + link =="
"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res.zip"
# aapt2 needs the package attribute; Gradle/AGP takes it from build.gradle,
# so inject it into a temporary copy only.
sed 's|<manifest xmlns:android|<manifest package="com.kuldeep.kddaily" xmlns:android|' \
  app/src/main/AndroidManifest.xml > "$OUT/AndroidManifest.xml"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest "$OUT/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --min-sdk-version 26 --target-sdk-version 34 \
  --version-code 10 --version-name 2.2.2 \
  "$OUT/res.zip"

echo "== kotlinc =="
"$KOTLINC_HOME/bin/kotlinc" \
  -classpath "$ANDROID_JAR" \
  -jvm-target 17 \
  -d "$OUT/classes.jar" \
  $(find app/src/main/java "$OUT/gen" -name '*.kt' -o -name '*.java')

echo "== d8 =="
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$OUT/dex" "$OUT/classes.jar" \
  "$KOTLINC_HOME/lib/kotlin-stdlib.jar"

echo "== package + align + sign =="
cd "$OUT"
zip -q unsigned.apk -j dex/classes.dex
"$BT/zipalign" -f 4 unsigned.apk aligned.apk
if [ "${KD_RELEASE_SIGNING:-0}" = "1" ]; then
  # Permanent release key: credentials live only in signing/ (gitignored).
  # Usage: KD_RELEASE_SIGNING=1 ./build-apk.sh
  set -a; . ../../../signing/release-signing.env; set +a
  echo "Signing with permanent release key (alias $KD_KEY_ALIAS)"
  "$BT/apksigner" sign --ks "$KD_KEYSTORE_FILE" \
    --ks-pass "pass:$KD_KEYSTORE_PASSWORD" \
    --ks-key-alias "$KD_KEY_ALIAS" \
    --key-pass "pass:$KD_KEY_PASSWORD" \
    --out KD-Daily-v2.2.2.apk aligned.apk
else
  # The debug keystore lives in signing/ (gitignored) so every test build is
  # signed with the same key and installs over the previous one.
  KEYSTORE="../../../signing/debug.keystore"
  mkdir -p "$(dirname "$KEYSTORE")"
  if [ ! -f "$KEYSTORE" ]; then
    "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KEYSTORE" \
      -storepass android -keypass android -alias androiddebugkey \
      -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
  fi
  "$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android \
    --key-pass pass:android --out KD-Daily-v2.2.2.apk aligned.apk
fi
"$BT/apksigner" verify --verbose KD-Daily-v2.2.2.apk | head -5
ls -la KD-Daily-v2.2.2.apk
