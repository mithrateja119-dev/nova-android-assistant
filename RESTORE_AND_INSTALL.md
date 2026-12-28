# Nova Android — Backup, Installation, Uninstallation & Restoration Guide

**Application ID:** `com.skyagent`
**Verified Variant:** `debug` (complete hackathon application; `ChatScreen` and related UI live under `app/src/debug/`)
**Version:** `0.1.0-chunk1` (`versionCode = 1`, `minSdk = 30`, `targetSdk = 35`)
**Tested Device Profile:** Samsung `SM-E556B` (Android 16 / API 36)
**APK File (when built locally):** `app/build/outputs/apk/debug/app-debug.apk` (`139,142,591` bytes in H5.1/H7 reference build)

> Replace `<DEVICE_SERIAL>`, `<EXPECTED_MODEL>`, and `<CERT_SHA256>` with your own device and signing values. Personal paths, device serials, and signing fingerprints have been removed from this public copy.

---

## 1. In-Place Update vs. Full Uninstall & Fresh Install

### In-Place Update (`adb install -r`)
- Uses the **same package ID** (`com.skyagent`) and the **same signing identity**.
- Executed by `scripts/install-nova.ps1` using `adb install -r`.
- **Preserves** app-private data, saved settings, downloaded Qwen model, and Android Keystore credentials under normal Android update behavior.
- Requires `versionCode` to be **equal to or greater than** the currently installed app. Android rejects version-code downgrades during an in-place update; never bypass Android's downgrade protection.

### Full Uninstall Followed by Fresh Installation
- Executed intentionally via `scripts/uninstall-nova.ps1` (`adb uninstall com.skyagent`), followed later by `scripts/install-nova.ps1`.
- **Deletes ALL app-private data**, including:
  - **Android Keystore entries** (cloud API keys do **not** survive full app removal and must be re-entered).
  - **Saved preferences and settings** (active provider, model name, toggles).
  - **Downloaded Qwen3 0.6B local model** (`filesDir/models/qwen3-0.6b-wi4b32-e6bb3e4a.litertlm`, ~329 MB — must be downloaded again inside Nova Settings unless a separate verified copy is provisioned).
  - **App-private captured photos** and in-memory/local session state.
  - **Granted permissions** (Accessibility Service and Microphone must be re-enabled after fresh installation).
- Do **not** expect API keys or the downloaded local model to survive full uninstallation. `android:allowBackup="false"` is intentionally set in `AndroidManifest.xml`.

---

## 2. Why Signing Identity Must Remain Stable

Android verifies that an APK replacing an existing installation (`adb install -r`) is signed by the **exact same certificate**. If a new `debug.keystore` is generated (for example, on a fresh PC or after deleting your local Android debug keystore), Android refuses in-place updates with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`.

To preserve in-place updates across machines or reinstalls:
- Keep a **private, offline backup** of your active signing keystore (e.g., `%USERPROFILE%\.android\debug.keystore` on Windows or `~/.android/debug.keystore` on macOS/Linux) **outside** any Git repository or public archive.
- Never commit `.keystore`, `.jks`, `.p12`, or `.pem` files.
- To restore on a new machine:
  1. Stop Android Studio and any running Gradle daemons.
  2. Back up any existing default `debug.keystore` first.
  3. Copy your backed-up keystore to the Android debug keystore path.
  4. Verify its certificate fingerprint using `keytool -list -v -keystore <path-to-debug.keystore> -alias androiddebugkey`.

---

## 3. Repeatable Removal & Reinstallation Workflow (Google Pay Use Case)

### A. Before removing Nova (dry-run check)
```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\uninstall-nova.ps1 -Serial <DEVICE_SERIAL> -ExpectedModel SM-E556B -WhatIf
```

### B. Full removal (when you need Google Pay without Nova installed)
```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\uninstall-nova.ps1 -Serial <DEVICE_SERIAL> -ExpectedModel SM-E556B
```
Type exactly `UNINSTALL com.skyagent` when prompted. The script runs only `adb -s <DEVICE_SERIAL> uninstall com.skyagent` (no `-k`, no `pm clear`, no other packages) and confirms the package is gone.

### C. Reinstalling Nova later (for demos or development)
```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\install-nova.ps1 -Serial <DEVICE_SERIAL> -ExpectedModel SM-E556B -ExpectedCertSha256 <CERT_SHA256>
```
- Omit `-ExpectedModel` or `-ExpectedCertSha256` only when targeting a different local test device or newly initialized dev keystore.
- Add `-CheckOnly` to run all pre-install verifications without installing.
- If a `SHA256SUMS.txt` file sits beside the APK (or is passed via `-ChecksumManifest`), the installer verifies the APK's SHA-256 against it before installing.

### D. Post-Fresh-Install Checklist
1. Open **Android Settings -> Accessibility -> Installed apps -> Nova** and turn it **On**.
2. Open **Nova**, grant **Microphone** permission when prompted for voice input.
3. Open **Nova -> Settings** and re-enter any desired Cloud API key (e.g., Google Gemini).
4. In **Nova -> Settings**, download **Qwen3 0.6B** (~329 MB, Apache 2.0) if you want offline Local Chat.

---

## 4. Building From Source

1. Clone this repository into a clean folder.
2. Create `local.properties` with your Android SDK path:
   ```properties
   sdk.dir=/path/to/Android/Sdk
   ```
   (On Windows, escape backslashes: `sdk.dir=C:\\path\\to\\Android\\Sdk`.)
3. Ensure JDK 17 is configured on `JAVA_HOME`.
4. Build and run unit tests:
   ```powershell
   .\gradlew.bat testDebugUnitTest assembleDebug --no-daemon
   ```
   (Use `./gradlew` on macOS/Linux; add `--offline` once dependencies are cached.)
5. Always build the **`debug`** variant for the complete Nova UI (`app/src/release/` currently holds only the minimal Chunk 1 placeholder).
