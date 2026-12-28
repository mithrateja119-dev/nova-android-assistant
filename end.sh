#!/usr/bin/env bash
set -euo pipefail

echo "=== Nova (com.skyagent) - Stop Script ==="

if command -v adb >/dev/null 2>&1; then
  ADB_BIN="$(command -v adb)"
elif [[ -n "${ANDROID_HOME:-}" && -x "${ANDROID_HOME}/platform-tools/adb" ]]; then
  ADB_BIN="${ANDROID_HOME}/platform-tools/adb"
elif [[ -x "${HOME}/Android/Sdk/platform-tools/adb" ]]; then
  ADB_BIN="${HOME}/Android/Sdk/platform-tools/adb"
else
  echo "[ERROR] adb not found."
  exit 1
fi

"${ADB_BIN}" shell am force-stop com.skyagent
echo "[OK] Stopped com.skyagent."
