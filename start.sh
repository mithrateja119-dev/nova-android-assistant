#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "=== Nova (com.skyagent) - Chunk 1 Start Script ==="

# 1. Check Java
if ! command -v java >/dev/null 2>&1; then
  echo "[ERROR] Java not found in PATH. Install JDK 17 and set JAVA_HOME."
  exit 1
fi
echo "[OK] Java: $(command -v java)"

# 2. Check Android SDK
SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "${SDK_DIR}" && -d "${HOME}/Android/Sdk" ]]; then
  SDK_DIR="${HOME}/Android/Sdk"
fi
if [[ -z "${SDK_DIR}" || ! -d "${SDK_DIR}" ]]; then
  echo "[ERROR] Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT."
  exit 1
fi
echo "[OK] Android SDK: ${SDK_DIR}"

# 3. Check ADB
if command -v adb >/dev/null 2>&1; then
  ADB_BIN="$(command -v adb)"
elif [[ -x "${SDK_DIR}/platform-tools/adb" ]]; then
  ADB_BIN="${SDK_DIR}/platform-tools/adb"
else
  echo "[ERROR] adb not found in PATH or ${SDK_DIR}/platform-tools."
  exit 1
fi
echo "[OK] ADB: ${ADB_BIN}"

# 4. Check connected device
DEVICE_ID="$("${ADB_BIN}" devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
if [[ -z "${DEVICE_ID}" ]]; then
  echo "[ERROR] No authorized Android device connected."
  echo "Connect an ARM64 Android 11+ phone with USB debugging enabled and try again."
  exit 1
fi
echo "[OK] Connected device: ${DEVICE_ID}"

# 5. Build debug APK
if [[ ! -x "${SCRIPT_DIR}/gradlew" ]]; then
  echo "[ERROR] gradlew not found or not executable in project root."
  exit 1
fi
echo "Building debug APK..."
"${SCRIPT_DIR}/gradlew" assembleDebug

DEBUG_APK="${SCRIPT_DIR}/app/build/outputs/apk/debug/app-debug.apk"
if [[ ! -f "${DEBUG_APK}" ]]; then
  echo "[ERROR] Expected debug APK not found: ${DEBUG_APK}"
  exit 1
fi

# 6. Install debug APK
echo "Installing debug APK..."
"${ADB_BIN}" -s "${DEVICE_ID}" install -r "${DEBUG_APK}"

# 7. Launch MainActivity
echo "Launching com.skyagent/.MainActivity..."
"${ADB_BIN}" -s "${DEVICE_ID}" shell am start -n com.skyagent/.MainActivity

echo ""
echo "[DONE] Nova debug app launched."
echo "NOTE: Enable Accessibility manually: Settings -> Accessibility -> Nova Accessibility Service -> On"
