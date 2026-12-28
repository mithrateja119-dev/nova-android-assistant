# Security Policy

## Supported Scope

Nova Android (`com.skyagent`) is currently a hackathon / engineering prototype whose full interface resides in the `debug` build variant. It has not undergone an independent security audit or formal penetration test. Treat it as research and prototype software rather than hardened production software.

## Reporting a Vulnerability

If you discover a security or privacy vulnerability in Nova:

1. **Do not** open a public GitHub issue containing exploit details, credentials, or personal data.
2. Report it privately through GitHub's **Private Vulnerability Reporting** feature on the repository's **Security** tab (once enabled by the repository maintainer).
3. Include:
   - Affected file, class, or component.
   - Reproduction steps using synthetic/non-personal data.
   - Expected vs. actual behavior and potential impact.

Please allow reasonable time for triage and remediation before public disclosure.

## Security & Privacy Design Boundaries

Nova implements the following protections in source:

- **API credential storage:** User-supplied Cloud API keys are encrypted via Android Keystore (`AES/GCM/NoPadding`, 256-bit key, 128-bit GCM tag) inside `KeystoreCredentialStore`; only Base64 IV and ciphertext are saved in app-private `SharedPreferences`.
- **No bundled secrets:** No API keys, tokens, or signing keystores are included in this repository.
- **Transport security:** `UrlConnectionHttpTransport` enforces HTTPS by default and never logs API keys.
- **Backup restriction:** `android:allowBackup="false"` is set in `AndroidManifest.xml`.
- **Phone Recents privacy:** Zero `READ_CALL_LOG` or `READ_CONTACTS` permissions, zero content-provider queries, zero screenshots/OCR, and enum-only diagnostic logs (`status=` / `dir=`).
- **Accessibility safety:** Strict allowlisting (`com.google.android.youtube` and debug `AutomationTargetActivity`), `TreePruner` redaction of password/PIN/OTP/CVV/2FA fields, `TargetVerifier` snapshot/bounds/identity validation, `NextActionParser` schema validation, `TaskIntentPolicy` playback gating, and bounded execution budgets.
- **Camera privacy:** `FileProvider` exposure is restricted exclusively to `filesDir/photos/`.

## Known Operational Risks

- **Third-party Cloud providers:** Screen text observed in allowlisted apps during `Cloud` mode is sent to whichever provider the user configures. Do not use `Cloud` mode with sensitive screens.
- **Payment app coexistence:** On the originally tested device, the user reported Google Pay blocking payments while Nova was installed/operating with its Accessibility Service. Never attempt to hide, spoof, or bypass payment-app security protections.
- **Full uninstall wipes keys & models:** Uninstalling `com.skyagent` permanently removes Android Keystore entries and app-private model weights.
- **Debug variant:** Always generate and protect your own signing key if distributing forks; never reuse or publish private keystores.
