#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ANDROID_SDK="${ANDROID_SDK:-$HOME/Library/Android/sdk}"
BUILD_TOOLS="$(ls -d "$ANDROID_SDK"/build-tools/36.* 2>/dev/null | sort -V | tail -n 1)"
ANDROID_JAR="$ANDROID_SDK/platforms/android-36/android.jar"

if [[ -z "$BUILD_TOOLS" || ! -d "$BUILD_TOOLS" ]]; then
  echo "Error: Android build-tools 36.x not found under $ANDROID_SDK/build-tools" >&2
  exit 1
fi
if [[ ! -f "$ANDROID_JAR" ]]; then
  echo "Error: $ANDROID_JAR not found" >&2
  exit 1
fi

BUILD_DIR="$ROOT_DIR/build"
rm -rf "$BUILD_DIR/gen" "$BUILD_DIR/obj" "$BUILD_DIR/dex" \
       "$BUILD_DIR/res.zip" "$BUILD_DIR/unaligned.apk" \
       "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/aligned.apk"
mkdir -p "$BUILD_DIR/gen" "$BUILD_DIR/obj" "$BUILD_DIR/dex"

"$BUILD_TOOLS/aapt2" compile --dir "$ROOT_DIR/android/res" -o "$BUILD_DIR/res.zip"
"$BUILD_TOOLS/aapt2" link \
  -o "$BUILD_DIR/unaligned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT_DIR/android/AndroidManifest.xml" \
  --java "$BUILD_DIR/gen" \
  --auto-add-overlay \
  "$BUILD_DIR/res.zip"

JAVA_SOURCES=()
while IFS= read -r -d '' file; do
  JAVA_SOURCES+=("$file")
done < <(find "$ROOT_DIR/android/src" "$BUILD_DIR/gen" -name '*.java' -print0)

javac -encoding UTF-8 --release 17 -cp "$ANDROID_JAR" -d "$BUILD_DIR/obj" "${JAVA_SOURCES[@]}"

CLASS_FILES=()
while IFS= read -r -d '' file; do
  CLASS_FILES+=("$file")
done < <(find "$BUILD_DIR/obj" -name '*.class' -print0)

"$BUILD_TOOLS/d8" --lib "$ANDROID_JAR" --min-api 29 --output "$BUILD_DIR/dex" "${CLASS_FILES[@]}"

cp "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/unsigned.apk"
zip -j "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/dex/classes.dex" >/dev/null
"$BUILD_TOOLS/zipalign" -f -p 4 "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/aligned.apk"

KEYSTORE="$BUILD_DIR/debug.keystore"
if [[ ! -f "$KEYSTORE" ]]; then
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass android -keypass android \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --out "$BUILD_DIR/phonelane.apk" \
  "$BUILD_DIR/aligned.apk"

"$BUILD_TOOLS/apksigner" verify "$BUILD_DIR/phonelane.apk"
echo "Built signed APK: $BUILD_DIR/phonelane.apk"
