# Contributing to Nova Android

Thank you for contributing to Nova Android (`com.skyagent`). Please read these guidelines before opening an issue or pull request.

## 1. Fork, Clone, and Branch

1. Fork this repository on GitHub.
2. Clone your fork locally:
   ```bash
   git clone https://github.com/<your-username>/<repo-name>.git
   cd <repo-name>
   ```
3. Create a descriptive branch from `main`:
   ```bash
   git checkout -b feat/short-description
   ```
   (Use prefixes such as `feat/`, `fix/`, `docs/`, or `refactor/`.)

## 2. Development Setup

- Install JDK 17 (64-bit) and Android SDK Platform 35 with Build Tools `35.0.0`.
- Create a local `local.properties` file pointing to your SDK path (ignored by Git):
  ```properties
  sdk.dir=/path/to/Android/Sdk
  ```
- Remember that the complete hackathon UI currently lives in `app/src/debug/`. Always build the `debug` variant when working on `ChatScreen` or related UI.

## 3. Code & Architecture Standards

- Keep changes focused on a single concern; avoid mixing unrelated refactors with bug fixes.
- Follow existing Kotlin and Jetpack Compose conventions.
- Preserve strict separation between:
  - `Local -> Chat` (offline Qwen3 0.6B conversational chat).
  - `Local -> Assistant` (deterministic routing and allowlisted actions).
  - `Cloud` (user-configured OpenAI-compatible planning).
- **Do not weaken safety boundaries:**
  - Keep `Chrome` outside the `AccessibilityService` allowlist.
  - Do not add `READ_CALL_LOG`, `READ_CONTACTS`, or `QUERY_ALL_PACKAGES`.
  - Keep `TargetVerifier`, `SafetyGate`, `NextActionParser`, and `TaskIntentPolicy` fail-closed.
  - Never log caller names, phone numbers, raw editable sensitive text, or API keys.

## 4. Testing & Verification

Before opening a pull request, run the JVM test suite and debug build:

```bash
./gradlew testDebugUnitTest assembleDebug --no-daemon
```
(On Windows PowerShell, use `.\gradlew.bat`.)

- Add or update JVM unit tests in `app/src/test/` for any routing, parsing, safety, extraction, or lifecycle change.
- For changes affecting `AccessibilityService`, voice/TTS, native intents, or UI layout, verify on a physical Android device whenever possible and note honestly in the PR which scenarios were physically tested vs. unit-tested only.
- Do not claim untested Cloud providers or Android OEM behaviors are verified.

## 5. Pull Requests

- Target the `main` branch.
- Include a concise summary of what changed and why.
- Paste exact test results (passed/failed/skipped) and any physical-device verification notes.
- Note any new permissions, dependencies, or known limitations explicitly.

## 6. Prohibited Commits (Mandatory)

Never commit any of the following:
- API keys, tokens, passwords, or `.env` files.
- Signing keystores (`*.keystore`, `*.jks`, `*.p12`, `*.pem`, `*.key`) or signing-key backups.
- Downloaded model weights (`*.litertlm`, `*.bin`, `*.onnx`).
- `local.properties` or personal machine paths.
- Private device serials, call-history dumps, personal photos, screenshots with personal data, or raw Logcat dumps (`Nova_*.txt`, `logcat_*.txt`).
- Compiled binaries (`*.apk`, `*.aab`) or build caches.

Review `git diff --cached` before committing and pushing.
