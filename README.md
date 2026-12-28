# Nova Android

A native Kotlin and Jetpack Compose Android assistant prototype combining deterministic command routing, guarded `AccessibilityService` automation, native Android intents, offline on-device conversation (`Qwen3 0.6B` via LiteRT-LM), selectable OpenAI-compatible cloud planning, and voice input/output.

> **Important:** Nova is a hybrid Android application, **not** a single proprietary foundation model. The complete hackathon UI currently lives in the **`debug` build variant** (`app/src/debug/`). See [Project Maturity and Current Status](#project-maturity-and-current-status) and [Google Pay Compatibility Limitation](#google-pay-compatibility-limitation) before installing on a primary device.

---

## Table of Contents

- [What Is Nova?](#what-is-nova)
- [Core Features](#core-features)
- [Local Chat vs. Local Assistant vs. Cloud](#local-chat-vs-local-assistant-vs-cloud)
- [System Architecture](#system-architecture)
- [Key Components and Classes](#key-components-and-classes)
- [Technology Stack](#technology-stack)
- [AI Models and Cloud Integrations](#ai-models-and-cloud-integrations)
- [System Requirements](#system-requirements)
- [Development Environment Setup](#development-environment-setup)
- [Build and Installation](#build-and-installation)
- [Physical-Device Setup and Permissions](#physical-device-setup-and-permissions)
- [Testing Strategy and Results](#testing-strategy-and-results)
- [Demonstrated Capabilities](#demonstrated-capabilities)
- [Performance Observations](#performance-observations)
- [Security and Privacy](#security-and-privacy)
- [Known Limitations](#known-limitations)
- [Google Pay Compatibility Limitation](#google-pay-compatibility-limitation)
- [Project Maturity and Current Status](#project-maturity-and-current-status)
- [Contributing](#contributing)
- [Roadmap](#roadmap)
- [Project Metadata](#project-metadata)

---

## What Is Nova?

Nova explores how an unrooted Android application can blend:

- **Deterministic local control** for predictable commands without model latency or hallucination risk.
- **Native Android intents** for Chrome navigation/search and Camera capture without expanding accessibility permissions.
- **Read-only accessibility inspection** for strictly scoped scenarios (allowlisted YouTube automation and latest visible Phone Recents entry).
- **Offline conversational AI** using a pinned, quantized open-weights model (`Qwen3 0.6B`) running locally on CPU.
- **Cloud-assisted multi-step planning** through user-configured, OpenAI-compatible API endpoints.

It is designed as a single-device, sideloaded Android engineering prototype built and evaluated on a physical Samsung `SM-E556B` (Android 16 / API 36).

---

## Core Features

- **Conversational UI:** Material 3 Jetpack Compose `ChatScreen` with system light/dark theme, inline photo thumbnails, subtle source labels (`Local`, `Gemini`, `Native`), Settings sheet, and explicit Stop/Cancel controls.
- **Mode Separation:** Top-level `Local | Cloud` toggle, with a nested `Chat | Assistant` selector shown only in `Local` mode.
- **Voice Input & Speech Output:** Push-to-talk English input with automatic session-level selection between online `Android SpeechRecognizer` and offline `Moonshine` streaming ASR, plus Android `TextToSpeech` (`USAGE_MEDIA`) with manual interrupt/stop.
- **Offline Local Chat:** Lazy-loaded `Qwen3 0.6B` (INT4, CPU backend) with resumable SHA-256-verified model downloads and a bounded 4-exchange history window.
- **Guarded YouTube Automation:** Deterministic search in `Local -> Assistant`; bounded single-step observe-plan-validate-execute loop in `Cloud` with `TaskIntentPolicy` preventing unintended video playback on search-only requests.
- **Native Chrome & Camera Actions:** Direct Chrome launch, bare-domain HTTPS normalization, UTF-8 Google Search URL launching, and Camera capture stored privately via `FileProvider`.
- **Read-Only Phone Recents:** Natural-language recognition and structural `RawUiNode` parsing of the topmost visible call row in the default dialer, reporting call direction (`INCOMING`, `OUTGOING`, `MISSED`, `DECLINED`, `UNKNOWN`) without requesting `READ_CALL_LOG` or `READ_CONTACTS`.
- **Encrypted Credential Storage:** Per-provider cloud API keys stored via Android Keystore (`AES/GCM/NoPadding`, 256-bit key).
- **Guarded Deployment Scripts:** PowerShell scripts for checksum- and signature-verified in-place updates (`scripts/install-nova.ps1`) and explicitly confirmed full removal (`scripts/uninstall-nova.ps1`).

---

## Local Chat vs. Local Assistant vs. Cloud

| Mode | Purpose | Engine | Native Intents | Accessibility Automation | Offline? |
| --- | --- | --- | --- | --- | --- |
| **Local -> Chat** | Short offline conversation and follow-ups | `Qwen3 0.6B` via LiteRT-LM (`LocalChatBackend`) | No (stays conversational) | No | Yes (after model download) |
| **Local -> Assistant** | Fast, deterministic local commands | `NativeCommandRouter` + `localExecutionLoop` (8 actions / 45 s) | Yes (Chrome, Camera, Phone Recents) | Allowlisted only (YouTube) | Yes for local commands and apps |
| **Cloud** | Multi-step screen-driven planning | `NativeCommandRouter` first; then selected OpenAI-compatible provider via `cloudExecutionLoop` (16 actions / 120 s) | Yes (handled natively; 0 API calls) | Allowlisted only (YouTube) | No (requires network and API key) |

Unsupported commands in **Local Assistant** do **not** automatically fall back to Qwen or a Cloud provider. Cloud mode does **not** automatically fall back across providers when an API call fails.

---

## System Architecture

```mermaid
flowchart TD
    User["User Input (Text or Push-to-Talk Voice)"] --> Voice["VoiceSessionManager / SelectableVoiceRecognizer"]
    Voice -->|"Android SpeechRecognizer (online) or Moonshine (offline)"| UI["ChatScreen and Debug MainActivity"]
    User --> UI
    UI --> TTS["AndroidSpeechSynthesizer (USAGE_MEDIA)"]

    UI --> Mode{"Active Mode"}
    Mode -->|"Local -> Chat"| LocalChat["LocalChatBackend (4-exchange prompt)"]
    LocalChat --> LocalMgr["LocalModelManager / LiteRtRuntime (Qwen3 0.6B CPU)"]
    LocalMgr --> UI

    Mode -->|"Local -> Assistant or Cloud"| Router["NativeCommandRouter (0 LLM calls)"]
    Router -->|"OpenChrome / OpenWebsite / SearchWeb"| Chrome["ChromeUrlLauncher (ACTION_VIEW)"]
    Router -->|"CapturePhoto"| Camera["CameraCaptureHelper (IMAGE_CAPTURE + FileProvider)"]
    Router -->|"ReadLatestCaller"| Phone["PhoneRecentsHelper (ACTION_DIAL + captureRawTree)"]

    Router -->|"NotHandled + Local Assistant"| LocalLoop["localExecutionLoop (8 actions / 45 s)"]
    Router -->|"NotHandled + Cloud"| CloudLoop["cloudExecutionLoop (16 actions / 120 s)"]

    LocalLoop --> Det["DeterministicNextActionBackend / IntentRouter"]
    CloudLoop --> Policy["TaskIntentPolicy (Search vs Play vs Feedback)"]
    Policy --> CloudApi["OpenAiCompatiblePlanningBackend"]
    CloudApi --> Keys["KeystoreCredentialStore (AES-256-GCM)"]

    Det --> Parser["NextActionParser (Strict JSON)"]
    CloudApi --> Parser
    Parser --> Allow["AllowedAppCatalog / AppResolver"]
    Allow --> Bus["AccessibilityCommandBus"]
    Phone --> Bus
    Bus --> Service["SkyAccessibilityService"]
    Service --> Pruner["TreePruner (40-el cap, PII redaction)"]
    Service --> Raw["captureRawTree (local Phone Recents only)"]
    Service --> Tracker["ObservedAppTracker"]
    Bus --> Verifier["TargetVerifier (8 px tolerance)"]
    Verifier --> Exec["ActionExecutor"]
    Exec -->|"Re-observe snapshot"| Service

    Chrome --> UI
    Camera --> UI
    Phone --> UI
    LocalLoop --> UI
    CloudLoop --> UI
```

---

## Key Components and Classes

Source layout (`app/src/`):

- **`main/`** (`50` Kotlin files) — Core production subsystems:
  - `accessibility/` — `SkyAccessibilityService`, `AccessibilityCommandBus`, `ScreenState`, `TreePruner`, `TargetVerifier`, `ActionExecutor`, `AppResolver`, `ObservedAppContext`.
  - `agent/` — `AgentAction`, `AgentModels`, `AgentSession`, `IntentRouter`, `PlanningBackend`, `DeterministicPlanningBackend`, `PlanJsonEncoder`, `ActionPlanner`, `ActionParser`, `SafetyGate`, `AgentCoordinator`, `NextActionProtocol`, `NextActionBackend`, `OpenAiCompatiblePlanningBackend`, `AgentExecutionLoop`, `TaskIntentPolicy`.
  - `local/` — `LocalModelModels`, `ResumableModelDownloader`, `LocalModelManager`, `LiteRtRuntime`, `LocalChatPrompt`, `LocalChatBackend`, `LocalAgentPrompt`, `LiteRtNextActionBackend`, `HybridLocalNextActionBackend`, `HybridLocalPlanningBackend`.
  - `nativeactions/` — `NativeCommandRouter`, `ChromeUrlLauncher`, `CameraCaptureHelper`, `PhoneRecentsHelper`.
  - `settings/` — `AssistantSettings`, `AndroidAssistantPreferencesStore`, `KeystoreCredentialStore`.
  - `voice/` — `VoiceModels`, `VoiceRecognizer`, `MoonshineRecognizer`, `AndroidSpeechRecognizer`, `ConnectivityObserver`, `SelectableVoiceRecognizer`, `SpeechSynthesizer`, `AndroidSpeechSynthesizer`, `VoiceSessionManager`.
- **`debug/`** (`13` Kotlin files) — Complete hackathon application UI and test harness: `MainActivity`, `ui/ChatScreen`, `ui/ChatModels`, `ui/NovaSettingsSheet`, `ui/NovaTheme`, `agent/ProviderSettingsCard`, `agent/AgentPlanPreviewCard`, `agent/AppResolverAllowedAppCatalog`, `local/LocalModelRuntimeHost`, `local/LocalModelDebugCard`, `local/LiteRtPocRunner`, `AutomationTargetActivity`, `accessibility/AccessibilityScriptRunner`.
- **`release/`** (`1` Kotlin file) — Minimal Chunk 1 placeholder `MainActivity` (does **not** contain `ChatScreen`).
- **`test/`** (`22` Kotlin files) — `19` JVM unit/component test suites and `3` test fakes.

---

## Technology Stack

Versions verified directly from `gradle/libs.versions.toml`, `app/build.gradle.kts`, and `gradle/wrapper/gradle-wrapper.properties`:

| Component | Version | Role |
| --- | --- | --- |
| Android SDK (`compileSdk` / `targetSdk` / `minSdk`) | `35` / `35` / `30` | Android platform target (Android 11+) |
| Kotlin / Compose Plugin | `2.4.21` | Application language and Compose compiler |
| Java / JDK | `17` | Build bytecode target (`JVM_17`) |
| Android Gradle Plugin | `8.7.3` | Android build plugin |
| Gradle Wrapper | `8.9` | Build runner (emits deprecation warning for Kotlin 2.5+) |
| Jetpack Compose BOM (Material 3) | `2024.12.01` | UI framework |
| `androidx.core:core-ktx` | `1.15.0` | AndroidX extensions and `FileProvider` |
| `androidx.lifecycle:lifecycle-runtime-ktx` | `2.8.7` | Lifecycle integration |
| `androidx.activity:activity-compose` | `1.9.3` | Compose host and Activity Result API |
| `kotlinx-coroutines-android` / `-test` | `1.11.0` | Structured concurrency, cancellation, flows |
| `com.google.ai.edge.litertlm:litertlm-android` | `0.19.1` | On-device LiteRT-LM runtime |
| `ai.moonshine:moonshine-voice` | `0.1.6` | Offline English streaming speech recognition |
| `junit:junit` | `4.13.2` | JVM unit testing |
| Platform APIs | Android OS | `AccessibilityService`, `SpeechRecognizer`, `TextToSpeech`, `Intent`, `RoleManager`, `MediaStore`, `FileProvider`, `AndroidKeyStore` (`AES/GCM/NoPadding`) |
| HTTP Client | JDK `HttpURLConnection` | OpenAI-compatible HTTPS client (no OkHttp/Ktor dependency) |

---

## AI Models and Cloud Integrations

### Local Model (`Local Chat`)
- **Model:** `Qwen3 0.6B` (`litert-community/Qwen3-0.6B`, **Apache 2.0**, ungated)
- **Pinned revision:** `e6bb3e4a1eb3f663153f0c1c12b735d64be657a7`
- **Artifact file:** `qwen3-0.6b-wi4b32-e6bb3e4a.litertlm` (`344,671,744` bytes / ~329 MB)
- **Expected SHA-256:** `03e7da1eb1108b50dffaa9bb52cc7bcbad2eb0c66ca990267f480c1e545d2856`
- **Runtime configuration:** CPU backend, `maxNumTokens = 2048`, `maxOutputTokens = 256`, thinking disabled, bounded prompt history (`4` exchanges).
- **Note on planning:** Earlier on-device evaluation showed `Qwen3 0.6B` was slow and unreliable for open-ended multi-step UI action planning. It is retained for short offline conversational chat, not as the default autonomous UI planner.

### Cloud Providers (`Cloud` Mode)
All providers use `OpenAiCompatiblePlanningBackend` and require **user-supplied API keys** stored in isolated Android Keystore slots. No API keys are bundled in this repository.

| Provider (`CloudProvider`) | Default Endpoint | Default Model | Verification Status |
| --- | --- | --- | --- |
| Google Gemini (`GEMINI_AI_STUDIO`) | `https://generativelanguage.googleapis.com/v1beta/openai/` | `gemini-3.5-flash-lite` | Physically verified for YouTube automation (prior milestones) |
| Groq (`GROQ`) | `https://api.groq.com/openai/v1` | `openai/gpt-oss-20b` | Unit-tested with fake transport; full physical automation not verified in H7 |
| NVIDIA NIM (`NVIDIA_NIM`) | `https://integrate.api.nvidia.com/v1` | User-configured | Unit-tested with fake transport; not verified end-to-end physically |
| xAI Grok (`GROK_XAI`) | `https://api.x.ai/v1` | `grok-4.7` (usage-billed) | Unit-tested with fake transport; not verified end-to-end physically |

---

## System Requirements

### Target Device
- Android 11 (API 30) or higher (`targetSdk 35`; physically tested on Android 16 / API 36).
- Sufficient storage for the APK (~133 MB) plus the optional Qwen3 0.6B model (~329 MB).
- Enough free RAM for local CPU LLM inference (peak ~1.16 GB observed during Stage 5 evaluation).
- Google Chrome installed (for native browser actions), a Camera app (for photo capture), and a default Phone/dialer app (for Phone Recents).

### Development Machine
- JDK 17 (64-bit).
- Android SDK Platform 35, Build Tools `35.0.0`, and Platform-Tools (`adb`).
- Gradle is invoked via the included Gradle Wrapper (`gradlew` / `gradlew.bat`).

---

## Development Environment Setup

1. Clone or extract this repository.
2. Create `local.properties` in the project root pointing to your Android SDK (never commit this file):
   ```properties
   sdk.dir=/path/to/Android/Sdk
   ```
   On Windows, escape backslashes (for example, `sdk.dir=C:\\path\\to\\Android\\Sdk`).
3. Ensure `JAVA_HOME` points to a JDK 17 installation and `ANDROID_HOME` points to your Android SDK.
4. Keep your signing keystore consistent across in-place updates; Android rejects `adb install -r` updates signed with a different certificate.

---

## Build and Installation

### Build and Run Unit Tests
Windows (PowerShell):
```powershell
.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon --offline
```
macOS / Linux:
```bash
./gradlew testDebugUnitTest assembleDebug --no-daemon --offline
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk` (`139,142,591` bytes in the H5.1/H7 verification build).

> Remove `--offline` on a fresh machine so Gradle can download dependencies on the first build.

### Install or Update on a Connected Device
Always build and install the **`debug`** variant for the full `ChatScreen` interface:
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
For guarded installation and uninstallation on Windows (verifies device authorization, model, APK SHA-256, signing certificate fingerprint, and package ID), see [scripts/install-nova.ps1](scripts/install-nova.ps1), [scripts/uninstall-nova.ps1](scripts/uninstall-nova.ps1), and [RESTORE_AND_INSTALL.md](RESTORE_AND_INSTALL.md).

---

## Physical-Device Setup and Permissions

1. Install the debug APK via `adb install -r`.
2. Enable **Nova Accessibility Service** in **Android Settings -> Accessibility -> Installed apps -> Nova** (required for YouTube automation and Phone Recents).
3. Grant **Microphone** permission (`RECORD_AUDIO`) when using push-to-talk voice input.
4. Open **Nova -> Settings** to configure a Cloud provider API key (optional) and/or download **Qwen3 0.6B** (~329 MB) for offline Local Chat.

Declared manifest permissions (`app/src/main/AndroidManifest.xml`):
- `android.permission.RECORD_AUDIO` — foreground push-to-talk voice input only.
- `android.permission.INTERNET` — model download and user-configured Cloud API requests.
- `android.permission.BIND_ACCESSIBILITY_SERVICE` — bound system permission on `SkyAccessibilityService`.

Explicit `<queries>` allow package visibility for `com.google.android.youtube`, `com.android.chrome`, `com.samsung.android.dialer`, `ACTION_DIAL`, `IMAGE_CAPTURE`, and `RecognitionService` (no `QUERY_ALL_PACKAGES`). **Neither `READ_CALL_LOG` nor `READ_CONTACTS` is declared.**

---

## Testing Strategy and Results

Nova uses a multi-level validation approach:

- **Static & package verification:** Manifest permission checks, `aapt2` badging, `apksigner` signature verification, SHA-256 checksum verification, and credential-pattern scanning.
- **Automated JVM unit & component tests:** `19` JUnit suites covering accessibility pruning/verification, agent routing/parsing/safety, execution loops, foreground tracking, local model download/lifecycle, local chat, OpenAI-compatible client logic (fake transport), native Chrome/Camera/Phone Recents helpers, and voice session coordination.
- **Physical-device testing & manual acceptance:** Targeted runs on one Samsung `SM-E556B` (Android 16 / API 36).

Final H5.1/H7 automated test result (`app/build/test-results/testDebugUnitTest/`):
- **Total:** **`268 / 268` passed** across **`19` suites** (`0` failures, `0` errors, `0` skipped).
- Key suites include `VoiceSessionManagerTest` (`37`), `TargetVerifierTest` (`24`), `ActionPlannerTest` (`22`), `AgentSessionTest` (`20`), `ForegroundContextAndClarificationTest` (`19`), `IntentRouterTest` (`19`), `HybridLocalBrainTest` (`14`), `ActionParserTest` (`13`), `LocalModelManagerTest` (`13`), `SafetyGateTest` (`12`), `AgentCoordinatorTest` (`10`), `OpenAiCompatiblePlanningBackendTest` (`10`), `AgentExecutionLoopTest` (`9`), `LocalChatBackendTest` (`9`), `PhoneRecentsTest` (`9`), `NativeActionsTest` (`7`), `TaskIntentPolicyTest` (`7`), `TreePrunerTest` (`7`), and `AndroidSpeechAndSelectionTest` (`7`).

**Testing gaps:** No Android instrumented UI tests (`androidTest/`), no numerical code coverage (JaCoCo/Kover not run), no multi-OEM compatibility suite, no formal load/battery/security audit, and no live end-to-end verification across all four Cloud providers in H7.

---

## Demonstrated Capabilities

| Capability | Mode / Path | Evidence on `SM-E556B` |
| --- | --- | --- |
| Offline short conversation (`Qwen3 0.6B`) | `Local -> Chat` | Physically verified (H3) |
| Deterministic YouTube search | `Local -> Assistant` | Physically verified |
| Multi-step YouTube search & playback with playback gating | `Cloud` (`Gemini`) | Physically verified (H2/H3.3) |
| Online ASR + offline Moonshine fallback + `USAGE_MEDIA` TTS | Both | Physically verified & manually accepted |
| Chrome launch, bare-domain HTTPS navigation, Google Search | Native intent (`0` LLM calls) | Physically verified (H4/H4.1) |
| Native Android camera capture (`MediaStore` + `FileProvider`) | Native intent (`MediaStore` + `FileProvider`) | Manually verified: user confirmed all camera tests passed on tested Samsung `SM-E556B` (manual physical-device verification, not automated hardware test coverage) |
| Read latest visible Phone Recents entry (direction-aware) | Native (`captureRawTree()`) | Physically verified (`dir=OUTGOING`, `0` LLM calls) & 3 manual checks accepted (H5.1) |
| Keyboard `adjustResize`, status bar padding, dark-mode contrast | Debug UI | Physically verified (H3.2) |

**Not supported today:** Controlling arbitrary non-allowlisted Android apps, hands-free voice barge-in during TTS (design notes only in [docs/CHUNK2_VOICE_BARGE_IN_AND_ROADMAP.md](docs/CHUNK2_VOICE_BARGE_IN_AND_ROADMAP.md)), persistent `AgentSessionStore`, cross-device desktop sync, or a full `release`-variant UI.

---

## Performance Observations

Single-device measurements observed on Samsung `SM-E556B` (Android 16 / API 36, Snapdragon 7 Gen 1). These are point observations, not formal multi-run benchmarks:

| Observation | Value | Context |
| --- | --- | --- |
| Deterministic planning fast path | ~`1–5 ms` | Stage 5 evaluation |
| Qwen3 0.6B planning (warm / cold) | ~`10.7–15 s` / ~`33 s` | Stage 5 evaluation (CPU) |
| Qwen3 0.6B peak memory | ~`1.16 GB` | Stage 5 evaluation |
| Local Chat cold init | `2,275 ms` | H3 offline test |
| Local Chat time to first token (TTFT) | `4,955 ms` | H3 offline test |
| Local Chat total generation | `17,651 ms` | H3 offline test (404-character reply) |
| Phone Recents H5.1 end-to-end | `2.47 s` | H5.1 check (includes UI settle delays) |
| Debug APK size | `139,142,591` bytes (~`132.7 MB`) | H5.1/H7 verified build |
| Qwen3 0.6B model artifact | `344,671,744` bytes (~`328.7 MB`) | Pinned artifact metadata |

---

## Security and Privacy

- **API keys:** Encrypted with Android Keystore (`AES/GCM/NoPadding`, 256-bit key, 128-bit GCM tag) in `KeystoreCredentialStore`; only Base64 IV and ciphertext are saved in app-private SharedPreferences. `UrlConnectionHttpTransport` enforces HTTPS and never logs keys.
- **No automatic cloud backup:** `android:allowBackup="false"` in `AndroidManifest.xml`.
- **Phone Recents privacy:** Zero `READ_CALL_LOG` or `READ_CONTACTS` permissions, zero database queries, zero OCR/screenshots, zero cloud transmission. Diagnostic logs emit only `status=` and `dir=` enums — never caller names or phone numbers.
- **Accessibility safety:** Strict allowlist (`com.google.android.youtube` and debug `AutomationTargetActivity`), `TreePruner` redaction of passwords/PIN/OTP/CVV/2FA fields, `TargetVerifier` snapshot/bounds/identity checks, `NextActionParser` schema validation, `TaskIntentPolicy` playback blocking, and bounded step/timeout/retry limits.
- **Camera privacy:** `FileProvider` exposure is restricted solely to `filesDir/photos/`.
- **Signing hygiene:** Keystores, `.env` files, `local.properties`, model binaries (`.litertlm`), and diagnostic logs are excluded via `.gitignore`.

No formal penetration test or independent security/privacy audit has been performed.

---

## Known Limitations

- **Debug-only complete UI:** `app/src/release/` is still a minimal placeholder.
- **Restricted automation allowlist:** Only YouTube (and the internal debug target) can be driven via `AccessibilityService`. Chrome is intentionally handled via native intents instead.
- **UI fragility:** External app updates (YouTube, One UI dialer) can alter accessibility trees or resource IDs.
- **Monolithic debug activity:** `app/src/debug/java/com/skyagent/MainActivity.kt` has grown to `2,473` lines and should be refactored before further expansion.
- **Full-uninstall data loss:** Uninstalling `com.skyagent` deletes Android Keystore API keys, settings, captured photos, and the downloaded ~329 MB Qwen model.
- **Local LLM latency and reasoning ceiling:** `Qwen3 0.6B` on CPU is slow (~17.6 s per short reply) and not suitable for open-ended UI planning.
- **Single-device verification:** Physical validation was conducted only on one Samsung `SM-E556B`.
- **Partial provider verification:** Groq, NVIDIA NIM, and xAI Grok lack full end-to-end physical automation verification in current records.
- **Minor technical debt:** `versionName` remains `0.1.0-chunk1`; Gradle `8.9` emits a Kotlin `2.5.0+` deprecation warning; `SafetyGate` enforces an `8`-action plan ceiling while `cloudExecutionLoop` uses a `16`-action iterative budget.

---

## Google Pay Compatibility Limitation

On the tested Samsung `SM-E556B`, the user reports that Google Pay payment attempts are blocked while Nova is installed or operating with its Accessibility Service. Repeated mitigation attempts (including disabling accessibility services and restarting the device) did not resolve the issue.

- **Scope:** This is a **user-reported, device-specific issue** — not a claim of universal incompatibility across all Android phones or all accessibility services.
- **Operational workaround:** Fully uninstall Nova (`scripts/uninstall-nova.ps1`) when Google Pay is needed, and reinstall it (`scripts/install-nova.ps1`) for development or demonstrations.
- **Verification status:** Controlled Google Pay testing after complete removal of `com.skyagent` is pending a separate verification step. Nova does **not** attempt to hide, spoof, or bypass payment-app security checks.

---

## Project Maturity and Current Status

- **Hackathon demonstration readiness:** Ready.
- **Controlled personal-use readiness:** Conditional (usable on the test device, affected by the Google Pay uninstall/reinstall cycle and data reset on removal).
- **Production deployment readiness:** Not ready (requires `src/main/` UI migration, release signing & obfuscation, `androidTest/` suites, multi-OEM QA, security audit, and payment-app coexistence resolution).

Checkpoints:
- Tagged checkpoint: `h5.1-hackathon-ready`.
- Additional reference docs: [NOVA_FINAL_APPLICATION_REPORT.md](NOVA_FINAL_APPLICATION_REPORT.md) and [RESTORE_AND_INSTALL.md](RESTORE_AND_INSTALL.md).

---

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for full guidelines and [SECURITY.md](SECURITY.md) for vulnerability reporting. Quick summary:

1. Create a feature branch from `main` (`git checkout -b feat/your-change`).
2. Never commit API keys, keystores, `.litertlm` model weights, `local.properties`, or personal diagnostic logs.
3. Run `.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon --offline` (or `./gradlew`) and ensure all tests pass before opening a pull request.
4. Keep changes tightly scoped, preserve `AccessibilityService` safety boundaries, and never add `READ_CALL_LOG` or `READ_CONTACTS`.

---

## Roadmap

Planned / deferred items (not yet implemented):

- Controlled post-uninstall Google Pay verification.
- Refactoring `MainActivity.kt` and moving the complete Compose UI from `app/src/debug/` to `app/src/main/`.
- Release build hardening (dedicated release keystore, ProGuard/R8 validation, semantic versioning).
- Instrumented Android tests (`androidTest/`) and automated code coverage reporting.
- Full physical verification of Groq, NVIDIA NIM, and xAI Grok providers.
- Optional voice barge-in using hardware AEC (see [docs/CHUNK2_VOICE_BARGE_IN_AND_ROADMAP.md](docs/CHUNK2_VOICE_BARGE_IN_AND_ROADMAP.md)).
- Persistent JSON session store (`AgentSessionStore`) with redacted action metadata.

---

## Project Metadata

- **Application name:** Nova
- **Application ID:** `com.skyagent`
- **Version:** `0.1.0-chunk1` (`versionCode = 1`)
- **Primary language:** Kotlin `2.4.21` (JDK `17`)
- **Verified build variant:** `debug`
- **Min / Target SDK:** `30` / `35`
- **License:** [MIT License](LICENSE) for Nova-authored code. Third-party dependencies and the optional downloaded `Qwen3 0.6B` model artifact (Apache 2.0) retain their own licenses.
