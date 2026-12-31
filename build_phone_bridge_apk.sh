#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
APP_DIR="$ROOT_DIR/phone-bridge-app"
BUILD_OUT="$ROOT_DIR/build-phone-bridge"

ANDROID_SDK="${ANDROID_HOME:-/opt/android-sdk}"
BUILD_TOOLS="$ANDROID_SDK/build-tools/35.0.0"
PLATFORM_JAR="$ANDROID_SDK/platforms/android-35/android.jar"

echo "==> Packaging DriveOS Phone Bridge companion APK (zero bloat, minSdk 25 -> targetSdk 34)..."
rm -rf "$BUILD_OUT"
mkdir -p "$BUILD_OUT/res_flat" "$BUILD_OUT/gen" "$BUILD_OUT/classes" "$BUILD_OUT/dex" "$BUILD_OUT/stage"

# 1. Compile Android XML resources
"$BUILD_TOOLS/aapt2" compile --dir "$APP_DIR/res" -o "$BUILD_OUT/res_flat/resources.zip"

# 2. Link resources & generate R.java + base APK
"$BUILD_TOOLS/aapt2" link \
    -o "$BUILD_OUT/unaligned.apk" \
    -I "$PLATFORM_JAR" \
    --manifest "$APP_DIR/AndroidManifest.xml" \
    --java "$BUILD_OUT/gen" \
    --min-sdk-version 25 \
    --target-sdk-version 34 \
    --version-code 17 \
    --version-name "1.3.H16-CarStereo" \
    --auto-add-overlay \
    "$BUILD_OUT/res_flat/resources.zip"

# 3. Compile Java 8 bytecode for Android 7.1 -> Android 16 compatibility
find "$APP_DIR/src" "$BUILD_OUT/gen" -name "*.java" > "$BUILD_OUT/sources.txt"
javac \
    --release 8 \
    -classpath "$PLATFORM_JAR" \
    -d "$BUILD_OUT/classes" \
    @"$BUILD_OUT/sources.txt"

# 4. Compile to optimized release DEX bytecode via d8 (min-api 25 = Android 7.1)
"$BUILD_TOOLS/d8" \
    --release \
    --min-api 25 \
    --lib "$PLATFORM_JAR" \
    --output "$BUILD_OUT/dex" \
    $(find "$BUILD_OUT/classes" -name "*.class")

# 5. Add classes.dex to APK
cp "$BUILD_OUT/dex/classes.dex" "$BUILD_OUT/stage/classes.dex"
(
    cd "$BUILD_OUT/stage"
    zip -q -u "$BUILD_OUT/unaligned.apk" classes.dex
)

# 6. Align APK
"$BUILD_TOOLS/zipalign" -P 16 -f -v 4 "$BUILD_OUT/unaligned.apk" "$BUILD_OUT/aligned.apk" > /dev/null

# 7. Sign with shared persistent DriveOS release keystore (v1 + v2 + v3 schemes)
KEYSTORE="${DRIVEOS_KEYSTORE_PATH:-$ROOT_DIR/driveos-release.keystore}"
KS_PASS="${DRIVEOS_KEYSTORE_PASS:-driveos123}"
KEY_ALIAS="${DRIVEOS_KEY_ALIAS:-driveos}"
KEY_PASS="${DRIVEOS_KEY_PASS:-$KS_PASS}"

if [[ ! -f "$KEYSTORE" ]]; then
    if [[ "${GITHUB_ACTIONS:-}" == "true" && "${ALLOW_EPHEMERAL_KEYSTORE:-}" != "true" ]]; then
        echo "ERROR: Persistent release keystore missing in CI! Configure DRIVEOS_KEYSTORE_B64 secret."
        exit 1
    fi
    keytool -genkeypair -v \
        -keystore "$KEYSTORE" \
        -alias "$KEY_ALIAS" \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass "$KS_PASS" -keypass "$KEY_PASS" \
        -dname "CN=DriveOS Launcher, OU=Automotive, O=RustCar, L=Bangkok, C=TH" > /dev/null 2>&1
fi

if ! keytool -list -keystore "$KEYSTORE" -storepass "$KS_PASS" -alias "$KEY_ALIAS" >/dev/null 2>&1; then
    DETECTED_ALIAS="$(keytool -list -keystore "$KEYSTORE" -storepass "$KS_PASS" 2>/dev/null | awk -F',' '/PrivateKeyEntry/{print $1; exit}')"
    if [[ -n "$DETECTED_ALIAS" ]]; then
        KEY_ALIAS="$DETECTED_ALIAS"
    fi
fi

FINAL_APK="$ROOT_DIR/DriveOS-Phone-Bridge-v1.3-android7.1+.apk"
"$BUILD_TOOLS/apksigner" sign \
    --ks "$KEYSTORE" \
    --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$KS_PASS" \
    --key-pass "pass:$KEY_PASS" \
    --v1-signing-enabled true \
    --v2-signing-enabled true \
    --v3-signing-enabled true \
    --out "$FINAL_APK" \
    "$BUILD_OUT/aligned.apk"

echo "==> Verifying DriveOS Phone Bridge APK signature..."
"$BUILD_TOOLS/apksigner" verify --verbose --print-certs "$FINAL_APK"
"$BUILD_TOOLS/zipalign" -c -P 16 4 "$FINAL_APK" && echo "16KB page alignment: VERIFIED OK"

echo "==> Phone Bridge build complete!"
ls -lh "$FINAL_APK"
