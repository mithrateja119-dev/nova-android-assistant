package com.skyagent.nativeactions

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Result of validating and normalizing a user-requested URL before constructing an Intent.
 */
sealed class UrlValidationResult {
    data class Valid(val normalizedUrl: String) : UrlValidationResult()
    data class Invalid(val reason: String) : UrlValidationResult()
}

/**
 * Truthful outcome of launching Google Chrome (`com.android.chrome`).
 */
sealed class ChromeLaunchResult {
    data class Opened(val url: String?, val message: String) : ChromeLaunchResult()
    data class InvalidUrl(val message: String) : ChromeLaunchResult()
    data class ChromeUnavailable(val message: String) : ChromeLaunchResult()
    data class LaunchFailed(val message: String) : ChromeLaunchResult()
}

/**
 * Safe Chrome-only URL navigation helper (H4).
 *
 * Security invariants:
 * - Accepts strictly `http` and `https` schemes.
 * - Normalizes bare domains (e.g., `example.com`) to `https://example.com`.
 * - Rejects `javascript:`, `file:`, `content:`, `data:`, `intent:`, and other unsafe schemes.
 * - Explicitly targets `com.android.chrome` — NEVER falls back to Samsung Internet or default browser.
 * - Does NOT require or weaken AccessibilityService allowlists.
 */
object ChromeUrlLauncher {

    const val CHROME_PACKAGE = "com.android.chrome"
    const val GOOGLE_SEARCH_BASE = "https://www.google.com/search?q="

    private val UNSAFE_OR_EXPLICIT_SCHEME = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*):""")
    private val BARE_HOST_PATTERN = Regex("""^(?:localhost|\d{1,3}(?:\.\d{1,3}){3}|[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+)$""")
    private val ALLOWED_SCHEMES = setOf("http", "https")

    /**
     * True when [rawInput] begins with an explicit URI scheme (e.g., `https:`, `file:`, `javascript:`).
     */
    fun hasExplicitScheme(rawInput: String): Boolean =
        UNSAFE_OR_EXPLICIT_SCHEME.containsMatchIn(rawInput.trim())

    /**
     * Encodes a natural-language web search phrase safely as a UTF-8 Google Search URL.
     * Preserves spaces (`+`), punctuation (`+`, `&`, `?`, quotes), and non-ASCII characters as query data.
     */
    fun buildGoogleSearchUrl(rawQuery: String): UrlValidationResult {
        val cleaned = rawQuery.trim().trimEnd('.', ',', ';', '!', '?').trim()
        if (cleaned.isEmpty()) {
            return UrlValidationResult.Invalid("Please tell me what you would like to search for in Chrome.")
        }
        if (cleaned.any { it.code < 0x20 }) {
            return UrlValidationResult.Invalid("Invalid search query.")
        }
        val encoded = URLEncoder.encode(cleaned, StandardCharsets.UTF_8.name())
        return UrlValidationResult.Valid("$GOOGLE_SEARCH_BASE$encoded")
    }

    /**
     * Pure-Kotlin URL validation & normalization (JVM-testable without Android `Uri` stubs).
     */
    fun validateAndNormalizeUrl(rawInput: String): UrlValidationResult {
        val trimmed = rawInput
            .trim()
            .trimEnd('.', ',', ';', '!', '?')

        if (trimmed.isEmpty()) {
            return UrlValidationResult.Invalid("Please specify a website address to open in Chrome.")
        }
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 }) {
            return UrlValidationResult.Invalid("Invalid website address.")
        }

        val schemeMatch = UNSAFE_OR_EXPLICIT_SCHEME.find(trimmed)
        val candidate = if (schemeMatch != null) {
            val scheme = schemeMatch.groupValues[1].lowercase()
            if (scheme !in ALLOWED_SCHEMES) {
                return UrlValidationResult.Invalid(
                    "Unsupported or unsafe URL scheme '$scheme:'. Only http and https websites are allowed."
                )
            }
            if (!trimmed.startsWith("$scheme://", ignoreCase = true)) {
                return UrlValidationResult.Invalid("Invalid website address.")
            }
            trimmed
        } else {
            // Bare domain or host/path -> normalize to HTTPS.
            "https://$trimmed"
        }

        val parsed = try {
            URI(candidate)
        } catch (_: Exception) {
            return UrlValidationResult.Invalid("Invalid website address.")
        }

        val scheme = parsed.scheme?.lowercase()
        if (scheme !in ALLOWED_SCHEMES) {
            return UrlValidationResult.Invalid("Only http and https websites are allowed.")
        }

        val host = parsed.host?.trim()?.lowercase().orEmpty()
        if (host.isEmpty() || !BARE_HOST_PATTERN.matches(host)) {
            return UrlValidationResult.Invalid("Invalid website address.")
        }

        // Rebuild canonical string with lowercase scheme/host while preserving path, query, fragment.
        val reconstructed = try {
            URI(scheme, parsed.userInfo, host, parsed.port, parsed.path, parsed.query, parsed.fragment)
                .toASCIIString()
        } catch (_: Exception) {
            return UrlValidationResult.Invalid("Invalid website address.")
        }

        return UrlValidationResult.Valid(reconstructed)
    }

    /**
     * Checks whether Chrome is installed and enabled on the device.
     */
    fun isChromeAvailable(context: Context): Boolean = isChromeAvailable(context.packageManager)

    fun isChromeAvailable(pm: PackageManager): Boolean = try {
        val appInfo = pm.getApplicationInfo(CHROME_PACKAGE, 0)
        appInfo.enabled
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * Builds the explicit Chrome `ACTION_VIEW` intent for an already-validated URL.
     */
    fun buildChromeViewIntent(normalizedUrl: String): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse(normalizedUrl)).apply {
            setPackage(CHROME_PACKAGE)
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /**
     * Launches Google Chrome either directly (`rawUrl == null`) or to the validated website.
     * Never falls back to another browser when Chrome is unavailable.
     */
    fun launch(context: Context, rawUrl: String?): ChromeLaunchResult {
        val pm = context.packageManager

        // Validate URL first when provided so unsafe URLs are always rejected cleanly.
        val normalizedUrl: String? = if (rawUrl != null) {
            when (val validation = validateAndNormalizeUrl(rawUrl)) {
                is UrlValidationResult.Valid -> validation.normalizedUrl
                is UrlValidationResult.Invalid -> return ChromeLaunchResult.InvalidUrl(validation.reason)
            }
        } else {
            null
        }

        if (!isChromeAvailable(pm)) {
            return ChromeLaunchResult.ChromeUnavailable("Chrome is not installed or is disabled on this device.")
        }

        val intent = if (normalizedUrl == null) {
            pm.getLaunchIntentForPackage(CHROME_PACKAGE)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } ?: return ChromeLaunchResult.ChromeUnavailable("Chrome is not installed or cannot be launched.")
        } else {
            val viewIntent = buildChromeViewIntent(normalizedUrl)
            if (viewIntent.resolveActivity(pm) == null) {
                return ChromeLaunchResult.ChromeUnavailable("Chrome cannot handle this website link.")
            }
            viewIntent
        }

        return try {
            context.startActivity(intent)
            val msg = if (normalizedUrl == null) {
                "Chrome opened."
            } else {
                "Launched $normalizedUrl in Chrome."
            }
            ChromeLaunchResult.Opened(normalizedUrl, msg)
        } catch (_: ActivityNotFoundException) {
            ChromeLaunchResult.ChromeUnavailable("Chrome is not installed.")
        } catch (_: SecurityException) {
            ChromeLaunchResult.LaunchFailed("Unable to open Chrome due to a security restriction.")
        } catch (_: Exception) {
            ChromeLaunchResult.LaunchFailed("Unable to open Chrome.")
        }
    }

    /**
     * Opens a Google Search URL in Chrome (`com.android.chrome`) for [rawQuery].
     * Never falls back to another browser when Chrome is unavailable.
     */
    fun launchSearch(context: Context, rawQuery: String): ChromeLaunchResult {
        val pm = context.packageManager
        val searchUrl = when (val built = buildGoogleSearchUrl(rawQuery)) {
            is UrlValidationResult.Valid -> built.normalizedUrl
            is UrlValidationResult.Invalid -> return ChromeLaunchResult.InvalidUrl(built.reason)
        }
        if (!isChromeAvailable(pm)) {
            return ChromeLaunchResult.ChromeUnavailable("Chrome is not installed or is disabled on this device.")
        }
        val viewIntent = buildChromeViewIntent(searchUrl)
        if (viewIntent.resolveActivity(pm) == null) {
            return ChromeLaunchResult.ChromeUnavailable("Chrome cannot handle web search links.")
        }
        return try {
            context.startActivity(viewIntent)
            val displayQuery = rawQuery.trim().trimEnd('.', ',', ';', '!', '?').trim()
            ChromeLaunchResult.Opened(searchUrl, "Search results opened in Chrome for \"$displayQuery\".")
        } catch (_: ActivityNotFoundException) {
            ChromeLaunchResult.ChromeUnavailable("Chrome is not installed.")
        } catch (_: SecurityException) {
            ChromeLaunchResult.LaunchFailed("Unable to open Chrome due to a security restriction.")
        } catch (_: Exception) {
            ChromeLaunchResult.LaunchFailed("Unable to open Chrome.")
        }
    }
}
