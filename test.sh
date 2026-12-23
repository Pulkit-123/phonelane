#!/usr/bin/env bash
export PHONELANE_RELEASE_SECONDS=0  # tests have no open Claude Code session to wait for
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

export PHONELANE_NO_NETWORKSETUP=1
export PHONELANE_SETTINGS="$TMP_DIR/settings.json"
export PHONELANE_STATE_DIR="$TMP_DIR/state"

echo "=== Running Python unit tests ==="
python3 -m unittest discover -s "$ROOT_DIR/mac" -p "test_*.py" -v

echo "=== Running Java core JVM tests ==="
JVM_OUT="$ROOT_DIR/build/jvm-test"
rm -rf "$JVM_OUT"
mkdir -p "$JVM_OUT"

CORE_SOURCES=()
while IFS= read -r -d '' file; do
  CORE_SOURCES+=("$file")
done < <(find "$ROOT_DIR/android/src/com/pulkit/phonelane/core" "$ROOT_DIR/android/test/com/pulkit/phonelane/core" -name '*.java' -print0)

javac -encoding UTF-8 --release 17 -d "$JVM_OUT" "${CORE_SOURCES[@]}"
KEYSTORE_PATH="$TMP_DIR/test.p12"
keytool -genkeypair -keystore "$KEYSTORE_PATH" -storetype PKCS12 \
  -alias phonelane -keyalg EC -groupname secp256r1 -validity 365 \
  -storepass testpass -keypass testpass -dname "CN=PhoneLaneTest" >/dev/null 2>&1
java -Dphonelane.test.keystore="$KEYSTORE_PATH" -cp "$JVM_OUT" com.pulkit.phonelane.core.CoreTestRunner

echo "=== Building Android APK ==="
bash "$ROOT_DIR/build.sh"
