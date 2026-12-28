# Nova Android — Final Application Report (H7)

**Project:** Nova Android (`com.skyagent`)
**Tested Device Profile:** Samsung `SM-E556B` (Android 16 / API 36)
**Report Date:** December 27, 2026
**Final Verified Milestone:** H5.1 (packaged in H7; no application code modified in H7)

> Personal file paths, device serials, and signing-key fingerprints have been removed from this public copy.

---

## 1. Project Purpose and Architecture

Nova is a native Kotlin / Jetpack Compose (Material 3) Android voice-and-text assistant combining:
- **Deterministic native Android actions** (Chrome navigation/search, Camera photo capture, read-only Phone Recents inspection).
- **On-device offline conversational chat** via LiteRT-LM and Qwen3 0.6B.
- **Controlled AccessibilityService automation** for YouTube with strict target verification, allowlisting, and safety gating.
- **Cloud-assisted multi-step automation** via selectable OpenAI-compatible cloud providers.

**Important variant note:** The complete hackathon application UI (`ChatScreen`, `NovaSettingsSheet`, `NovaTheme`, `LocalModelRuntimeHost`, `LocalModelDebugCard`, `ProviderSettingsCard`, debug `MainActivity`, etc. — 15 files including XML/manifest) resides in `app/src/debug/`. `app/src/release/java/com/skyagent/MainActivity.kt` remains a minimal Chunk 1 placeholder. Therefore, **`debug` is the verified hackathon build variant**.

## 2. Completed Implementation Stages

Based on source files and documented project milestones:
- **Chunk 1 (Accessibility Foundation):** `SkyAccessibilityService`, `TreePruner`, `ScreenState`, `TargetVerifier`, `ActionExecutor`, `AppResolver`, `AccessibilityCommandBus`, debug-only harness (`AutomationTargetActivity`, `AccessibilityScriptRunner`).
- **Chunk 2 (Voice Interface):** Moonshine English streaming ASR (Tiny/Small), Android `TextToSpeech` (routed via `USAGE_MEDIA`), push-to-talk lifecycle, interruption handling, transcript confirmation.
- **Chunk 3 (Agent Intelligence):** `AgentModels`, `AgentSession`, `IntentRouter`, `PlanningBackend`, `DeterministicPlanningBackend`, `ActionPlanner`, `ActionParser`, `SafetyGate`, `AgentCoordinator`.
- **Chunk 4 (Cloud & Speech Routing):** Multi-provider OpenAI-compatible cloud integration, Android `SpeechRecognizer` default when validated internet is available (Moonshine offline fallback), `ObservedAppContext` / Samsung One UI foreground tracking (YouTube vs. Chrome vs. Home vs. Keyboard/Recents).
- **Chunk 5 Stages 3–5 (LiteRT-LM Local Intelligence):** Pinned Qwen3 0.6B artifact, `ResumableModelDownloader` (HTTP Range resume, SHA-256 verification, atomic install), `LocalModelManager`, `LiteRtRuntime` (CPU backend, thinking disabled).
- **H1–H3.3 (Hackathon UI & Stabilization):** `ChatScreen` shell (H1), 4-provider Settings with isolated Keystore slots (H2), offline Qwen conversational chat (H3), `Local -> Chat | Assistant` separation + execution budgets (H3.1), keyboard/status-bar/dark-mode UI fixes (H3.2), YouTube search-only & stale-snapshot reliability (`TaskIntentPolicy`, H3.3).
- **H4 & H4.1 (Native Actions):** Chrome URL launch, natural-language Google Search (`buildGoogleSearchUrl`), Camera capture via `FileProvider` with inline thumbnails.
- **H5 & H5.1 (Phone Recents):** Verified default dialer (`com.samsung.android.dialer`), natural-language filler/synonym routing, unpruned `RawUiNode` structural extraction, call-direction awareness (`INCOMING`/`OUTGOING`/`MISSED`/`DECLINED`/`UNKNOWN`), privacy-safe enum-only logging.
- **H7 (Backup, Signing Preservation & Packaging):** Final build/signature verification, separate offline signing-key backup, clean source archive, guarded install/uninstall scripts, and final documentation.

## 3. Current Capabilities

- Voice (push-to-talk) and text command input inside `ChatScreen`.
- Online `Android SpeechRecognizer` with automatic offline `Moonshine` fallback (selected per session via `ConnectivityManager` `NET_CAPABILITY_INTERNET` + `NET_CAPABILITY_VALIDATED`).
- Spoken replies via Android `TextToSpeech` with manual Stop/Interrupt and mute toggle.
- Offline conversational chat powered by Qwen3 0.6B (lazy-loaded on first Local Chat message).
- Deterministic YouTube automation in `Local -> Assistant` mode (zero Qwen/Cloud calls).
- Cloud multi-step YouTube automation using the selected configured provider.
- Native Chrome launch, URL navigation, and Google web search.
- Native Camera photo capture with app-private storage and inline chat thumbnail.
- Native read-only Phone Recents latest-entry inspection with direction-aware wording.

## 4. Local Chat vs. Local Assistant vs. Cloud

| Mode | Purpose | Engine | Native Intents (Chrome/Camera/Phone) | Accessibility Automation |
|---|---|---|---|---|
| **Local -> Chat** | Ordinary offline conversation & follow-ups | Qwen3 0.6B via LiteRT-LM (`LocalChatBackend`) | No (stays conversational) | No |
| **Local -> Assistant** | Fast local device commands | Deterministic router & `localExecutionLoop` (8 actions / 45 s cap) | Yes | Allowlisted apps (YouTube) |
| **Cloud** | Multi-step screen-driven reasoning | Selected cloud provider via `cloudExecutionLoop` (16 actions / 120 s cap) | Yes (handled natively first; 0 API calls) | Allowlisted apps (YouTube) |

## 5. Native Chrome, Camera, and Phone Recents Capabilities

- **Chrome (`ChromeUrlLauncher.kt`):** Targets `com.android.chrome` via Android `ACTION_VIEW` intents. Normalizes bare domains to `https://`, encodes natural-language search phrases as UTF-8 Google Search URLs, explicitly rejects unsafe URI schemes (`javascript:`, `file:`, `content:`, `data:`, `intent:`, `ftp:`), and asks for clarification when a destination is missing. **Chrome is NOT added to the AccessibilityService allowlist.**
- **Camera (`CameraCaptureHelper.kt`):** Uses `MediaStore.ACTION_IMAGE_CAPTURE` with app-private `FileProvider` output (`${applicationId}.fileprovider`, `res/xml/file_paths.xml`) and displays inline thumbnails in `ChatScreen`.
- **Phone Recents (`PhoneRecentsHelper.kt`):** Resolves the system default dialer via `RoleManager.ROLE_DIALER` / `ACTION_DIAL` (verified `com.samsung.android.dialer` / `.DialtactsActivity`). Inspects the unpruned `RawUiNode` tree (`captureRawTree()`), skipping `TreePruner`'s 40-element cap and date sub-headers, reading strictly the topmost visible call row, distinguishing direction, refusing to guess on phone numbers or ambiguous rows, and logging only `status=` / `dir=` enums. **No `READ_CALL_LOG` or `READ_CONTACTS` permissions are declared.**

## 6. Automation Safety Boundaries

- Application allowlist restricts AccessibilityService actions; Chrome and payment/banking apps are excluded.
- `TargetVerifier` validates element identity across fresh snapshots before executing actions.
- `SafetyGate` and `ActionParser` strictly validate planned actions against allowed schemas.
- `TaskIntentPolicy` prevents playback when the user only requested a YouTube search.
- Bounded execution budgets and repeated/no-progress/stale-snapshot guards prevent runaway loops.
- `android:allowBackup="false"` prevents automatic cloud backup of app-private data.
- `PhoneRecentsHelper` never dials, answers, edits, or deletes call records and never logs names/numbers.

## 7. Model and Provider Configuration (No Credentials)

- **Local Model (`LocalModelArtifact.QWEN3_0_6B_E6BB3E4A`):**
  - Repository: `litert-community/Qwen3-0.6B` (Apache 2.0, ungated)
  - Pinned revision: `e6bb3e4a1eb3f663153f0c1c12b735d64be657a7`
  - Artifact file: `qwen3-0.6b-wi4b32-e6bb3e4a.litertlm` (`344,671,744` bytes / ~329 MB)
  - Expected SHA-256: `03e7da1eb1108b50dffaa9bb52cc7bcbad2eb0c66ca990267f480c1e545d2856`
  - Runtime: CPU backend, `maxNumTokens = 2048`, `maxOutputTokens = 256`, thinking disabled.
- **Cloud Providers (`CloudProvider` enum — API keys stored exclusively in Android Keystore via `KeystoreCredentialStore`, never in source or backups):**
  1. `Google Gemini` (`GEMINI_AI_STUDIO`) — `https://generativelanguage.googleapis.com/v1beta/openai/`, default model `gemini-3.5-flash-lite`
  2. `Groq` (`GROQ`) — `https://api.groq.com/openai/v1`, default model `openai/gpt-oss-20b`
  3. `NVIDIA NIM` (`NVIDIA_NIM`) — `https://integrate.api.nvidia.com/v1`, user-specified model name
  4. `xAI (Grok)` (`GROK_XAI`) — `https://api.x.ai/v1`, default model `grok-4.7` (marked usage-billed)
- **Live provider status honesty:** No live Cloud or Qwen API calls were performed during H7 (quota preservation). Do not assume live quota/connectivity for untested providers without a separate check.

## 8. Build Environment and Dependency Versions

- **JDK:** JDK 17 (`JavaVersion.VERSION_17`, `JvmTarget.JVM_17`)
- **Gradle Wrapper:** `8.9` (pre-existing deprecation warning for Kotlin `2.5.0+`)
- **Android Gradle Plugin (AGP):** `8.7.3`
- **Kotlin:** `2.4.21` | **Coroutines:** `1.11.0`
- **SDK:** `compileSdk = 35`, `targetSdk = 35`, `minSdk = 30`, Build Tools `35.0.0`
- **Libraries:** Compose BOM `2024.12.01`, `core-ktx 1.15.0`, `lifecycle-runtime-ktx 2.8.7`, `activity-compose 1.9.3`, `moonshine-voice 0.1.6`, `litertlm-android 0.19.1`, `junit 4.13.2`.

## 9. Final Automated Test and Build Results

- Command: `.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon --offline`
- **Result:** `BUILD SUCCESSFUL in 26s` (`43 actionable tasks: 43 up-to-date` in final H7 verification pass; full H5.1 build completed in `47s`)
- **Unit Tests:** **`268 / 268` passed** across `19` test suites (`0` failures, `0` errors, `0` skipped)
  - `PhoneRecentsTest`: `9/9`
  - `NativeActionsTest`: `7/7`
- **Pre-existing non-blocking warnings:** Gradle `8.9` deprecation warning; unnecessary safe call on `Intent` at `app/src/debug/java/com/skyagent/MainActivity.kt:1800`.

## 10. Physical Device Verification Evidence (`SM-E556B`)

- **H5.1 minimal redacted check (latest):** Installed via `adb install -r` (`Success`). In `Cloud` mode, `"Could you open the phone app and read the latest call?"` launched `com.samsung.android.dialer`, tapped the Recents tab, logged `[Native] Phone Recents: status=NAME dir=OUTGOING` in `2.47s`, showed status banner `"Latest visible recent-call entry found."` and `Native` chip, with `0` Cloud/LLM calls and `0` crashes (contact name redacted from all logs/reports).
- **Prior documented milestones on `SM-E556B`:** H2 multi-provider config/persistence, H3 offline Qwen3 0.6B chat, H3.1 Local Chat vs. Assistant split, H3.2 UI/inset fixes, H3.3 YouTube reliability fixes, H4/H4.1 Chrome URL & web search, H5 Phone Recents launch & read.
- **Not re-run in H7:** Historical physical test suites, Camera shutter tests, and live Cloud/Qwen inference.

## 11. Build Metadata & Verification Note

- **Application ID / Version:** `com.skyagent`, `versionCode = 1`, `versionName = 0.1.0-chunk1`
- **Reference APK Size:** `139,142,591` bytes (~132.7 MB)
- **Signing:** Verified via `apksigner` (APK Signature Scheme v2). Personal signing keystores and certificate fingerprints are kept strictly outside this public repository.

## 12. Known Limitations

### Google Pay Compatibility Limitation
- **User-reported device-specific issue:** On the tested Samsung `SM-E556B`, the user reports that Google Pay payment attempts are blocked while Nova is installed/operating with its Accessibility Service.
- The user has already tried repeated mitigation attempts, including disabling accessibility services and restarting the device, without resolving the issue.
- Preserving Nova and Google Pay together has therefore **not** been a reliable configuration on this user's device.
- **Operational decision:** Fully uninstall Nova (`scripts/uninstall-nova.ps1`) when Google Pay is needed, then reinstall Nova (`scripts/install-nova.ps1`) for demonstrations or development.
- This is a **serious real-world compatibility and usability limitation**, even though Nova's intended automation functions themselves work.
- **Verification status & scope:** Controlled post-full-uninstall Google Pay verification is **pending** a separate compatibility test phase. This report documents a user-reported device-specific issue and does **not** claim universal incompatibility across all Android devices.

### Additional Technical Limitations
- `release` build variant is still a placeholder; `debug` must be used for the full hackathon UI.
- `PhoneRecentsHelper` prioritizes Samsung One UI and common AOSP resource IDs; unrecognized OEM dialers fall back to single-candidate scanning and refuse to guess when ambiguous.
- Full uninstallation removes Keystore API keys and the downloaded Qwen model (no automatic restoration).
- `H5.1` physical check covered one phrase in `Cloud` mode (`dir=OUTGOING`); `INCOMING`/`MISSED`/`DECLINED`/`Ambiguous`/`NumberOnlyOrMissing` were verified via JVM unit tests.
- H7 did not perform live API tests for Gemini, Groq, NVIDIA NIM, or xAI (Grok).

## 13. Installation, Uninstallation, and Restoration

- **Install / Update:** `scripts/install-nova.ps1 -Serial <DEVICE_SERIAL> [-ExpectedModel <MODEL>] [-ExpectedCertSha256 <SHA256>]`
- **Full Uninstall:** `scripts/uninstall-nova.ps1 -Serial <DEVICE_SERIAL> [-ExpectedModel <MODEL>]` (supports `-WhatIf`; requires typing `UNINSTALL com.skyagent`)
- **Detailed Guide:** [RESTORE_AND_INSTALL.md](RESTORE_AND_INSTALL.md)
