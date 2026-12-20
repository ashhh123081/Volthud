#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
JAVA_HOME="$ROOT/.toolchain/jdk"
export PATH="$JAVA_HOME/bin:$PATH"

BT_DIR="$(ls -d "$ROOT"/.toolchain/sdk/build-tools/* | head -n 1)"
PLAT_DIR="$(ls -d "$ROOT"/.toolchain/sdk/platforms/* | head -n 1)"
ANDROID_JAR="$PLAT_DIR/android.jar"

AAPT2="$BT_DIR/aapt2"
D8="$BT_DIR/d8"
ZIPALIGN="$BT_DIR/zipalign"
APKSIGNER="$BT_DIR/apksigner"

APP_DIR="$ROOT/android"
BUILD_DIR="$ROOT/build"
KEYSTORE="$APP_DIR/volthud.keystore"
OUT_APK="$ROOT/VoltHUD.apk"

rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/res_compiled" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex"

echo "[1/6] Compiling Android resources..."
"$AAPT2" compile --dir "$APP_DIR/res" -o "$BUILD_DIR/res_compiled/resources.zip"

echo "[2/6] Linking resources & generating R.java..."
"$AAPT2" link \
    -o "$BUILD_DIR/unsigned_base.apk" \
    -I "$ANDROID_JAR" \
    -A "$APP_DIR/assets" \
    --manifest "$APP_DIR/AndroidManifest.xml" \
    --java "$BUILD_DIR/gen" \
    --min-sdk-version 24 \
    --target-sdk-version 34 \
    --auto-add-overlay \
    "$BUILD_DIR/res_compiled/resources.zip"

echo "[3/6] Compiling Java sources..."
javac \
    --release 11 \
    -encoding UTF-8 \
    -cp "$ANDROID_JAR" \
    -d "$BUILD_DIR/classes" \
    $(find "$BUILD_DIR/gen" "$APP_DIR/src" -name '*.java')

echo "[4/6] Dexing bytecode with d8..."
"$D8" \
    --min-api 24 \
    --lib "$ANDROID_JAR" \
    --output "$BUILD_DIR/dex" \
    $(find "$BUILD_DIR/classes" -name '*.class')

echo "[5/6] Packaging & zipaligning APK..."
cp "$BUILD_DIR/unsigned_base.apk" "$BUILD_DIR/unsigned_full.apk"
(cd "$BUILD_DIR/dex" && zip -q "$BUILD_DIR/unsigned_full.apk" classes.dex)
"$ZIPALIGN" -f -p 4 "$BUILD_DIR/unsigned_full.apk" "$BUILD_DIR/aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
    echo "Generating signing keystore..."
    keytool -genkeypair \
        -keystore "$KEYSTORE" \
        -storepass volthud123 \
        -keypass volthud123 \
        -alias volthud \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -dname "CN=VoltHUD, O=Local, C=US" >/dev/null 2>&1
fi

echo "[6/6] Signing & verifying VoltHUD.apk..."
"$APKSIGNER" sign \
    --ks "$KEYSTORE" \
    --ks-pass pass:volthud123 \
    --key-pass pass:volthud123 \
    --ks-key-alias volthud \
    --out "$OUT_APK" \
    "$BUILD_DIR/aligned.apk"

"$APKSIGNER" verify --verbose "$OUT_APK" | head -n 12
ls -lh "$OUT_APK"
echo "Done! Built: $OUT_APK"
