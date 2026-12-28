package com.skyagent.nativeactions

/**
 * Result of deterministic native Android command routing (H4 + H4.1).
 *
 * Chrome operations are split explicitly into:
 * - [OpenChrome]: launch Chrome directly.
 * - [OpenWebsite]: navigate directly to a validated `http`/`https` URL or bare domain (or reject unsafe scheme).
 * - [SearchWeb]: encode a natural-language phrase as a Google Search query opened in Chrome.
 * - [ClarifyChromeDestination]: ask the user when a Chrome command is missing a destination.
 *
 * When a request is unsupported or contains extra work beyond the supported native
 * capabilities, [NotHandled] is returned so Nova never partially executes a command.
 */
sealed class NativeCommandResult {
    data object OpenChrome : NativeCommandResult()
    data class OpenWebsite(val rawUrl: String) : NativeCommandResult()
    data class SearchWeb(val query: String) : NativeCommandResult()
    data class ClarifyChromeDestination(val question: String) : NativeCommandResult()
    data object CapturePhoto : NativeCommandResult()
    data object ReadLatestCaller : NativeCommandResult()
    data object NotHandled : NativeCommandResult()
}

/**
 * Pure-Kotlin deterministic router for native Android intents (H4 + H4.1):
 * - Chrome launch, website navigation, and Google web search (`com.android.chrome`, `ACTION_VIEW`).
 * - Camera photo capture (`MediaStore.ACTION_IMAGE_CAPTURE`).
 *
 * Used strictly by `Local -> Assistant` and `Cloud` modes BEFORE invoking Qwen or Gemini.
 * Never invoked by `Local -> Chat`. Never adds Chrome to the AccessibilityService allowlist.
 */
object NativeCommandRouter {

    private val TRAILING_PUNCT = Regex("""[.!?;,:]+$""")
    private val REPEATED_WS = Regex("""\s+""")
    private val LEADING_POLITE = Regex(
        """^(?:hey\s+nova[,\s]+)?(?:(?:please|kindly)\s+)?(?:(?:can you tell me|could you tell me|would you tell me|can you|could you|would you|i want you to|i'd like you to|i would like you to)(?:\s+(?:please|kindly))?\s+)?""",
        RegexOption.IGNORE_CASE
    )

    // Guard against mixed unsupported multi-app clauses (e.g., "and email it to John").
    private val MIXED_UNSUPPORTED_CLAUSE = Regex(
        """\s+and\s+(?:email|send|share|call|text|message|whatsapp|delete|pay|buy|transfer|post|download|upload|save\s+it|reply)\b""",
        RegexOption.IGNORE_CASE
    )

    // Chrome launch / visit / search patterns.
    private val OPEN_CHROME_ONLY = Regex(
        """^(?:open|launch)\s+(?:google\s+)?chrome$""",
        RegexOption.IGNORE_CASE
    )
    private val OPEN_CHROME_AND_SEARCH = Regex(
        """^(?:open|launch)\s+(?:google\s+)?chrome\s+and\s+(?:search|google|look\s+up)(?:\s+(?:google\s+)?for|\s+for)?\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val OPEN_CHROME_AND_VISIT = Regex(
        """^(?:open|launch)\s+(?:google\s+)?chrome\s+and\s+(?:visit|go\s+to|open|navigate\s+to|load|browse\s+to)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val OPEN_CHROME_MISSING_DEST = Regex(
        """^(?:open|launch)\s+(?:google\s+)?chrome\s+and\s+(?:visit|go\s+to|navigate\s+to|load|browse\s+to|search|google|look\s+up)(?:\s+for)?$""",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_GOOGLE_FOR = Regex(
        """^(?:search|google)\s+(?:on\s+)?google(?:\s+for)?\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_GOOGLE_MISSING = Regex(
        """^(?:search|google)\s+(?:on\s+)?google(?:\s+for)?$""",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_IN_CHROME = Regex(
        """^(?:search|google|look\s+up)(?:\s+for)?\s+(.+?)\s+(?:in|on|with|using)\s+(?:google\s+)?chrome$""",
        RegexOption.IGNORE_CASE
    )
    private val VISIT_IN_CHROME = Regex(
        """^(?:go\s+to|visit|open|navigate\s+to|load)\s+(.+?)\s+(?:in|on|with|using)\s+(?:google\s+)?chrome$""",
        RegexOption.IGNORE_CASE
    )
    // Bare domain or explicit URL without explicitly saying "Chrome" (e.g., "Open openjourney.com", "Go to github.com").
    private val DIRECT_WEBSITE_COMMAND = Regex(
        """^(?:open|visit|go\s+to|navigate\s+to|load)\s+(\S+)$""",
        RegexOption.IGNORE_CASE
    )

    // Camera patterns (strict end-anchored so extra work like "and send on WhatsApp" returns NotHandled).
    private val CAMERA_PATTERNS = listOf(
        Regex("""^(?:open|launch)\s+(?:the\s+)?camera$""", RegexOption.IGNORE_CASE),
        Regex("""^(?:open|launch)\s+(?:the\s+)?camera\s+and\s+(?:take|capture|snap)\s+(?:a\s+)?(?:photo|photograph|picture|pic|selfie)(?:\s+of\s+me)?$""", RegexOption.IGNORE_CASE),
        Regex("""^(?:take|capture|snap)\s+(?:a\s+)?(?:photo|photograph|picture|pic|selfie)(?:\s+of\s+me)?$""", RegexOption.IGNORE_CASE),
        Regex("""^(?:take|capture|snap)\s+(?:a\s+)?(?:photo|photograph|picture|pic)\s+(?:with|using)\s+(?:the\s+)?camera$""", RegexOption.IGNORE_CASE)
    )

    // Phone Recents read-only patterns (never match calling/dialing, who-to-call, or how-to questions).
    private val PHONE_RECENTS_PATTERNS = listOf(
        // "Open Phone and show/check/read recent calls / call history / newest entry / latest call / latest caller"
        Regex("""^(?:open|launch)\s+(?:the\s+|my\s+)?(?:phone(?:\s+app)?|dialer|call\s+(?:history|logs?)|recents?)(?:\s+and\s+(?:check|view|show|see|open|read|tell)(?:\s+me)?\s+(?:the\s+name\s+of\s+)?(?:the\s+|my\s+)?(?:recent\s+calls?|recents?|call\s+(?:history|logs?)|(?:latest|last|most\s+recent|newest)\s+(?:caller(?:'s\s+name)?|call|entry|record)))?$""", RegexOption.IGNORE_CASE),
        // "Who called me last?" / "Who was the last person to call?" / "Who contacted me recently?"
        Regex("""^who\s+(?:called(?:\s+me)?\s+last|last\s+called(?:\s+me)?|was\s+(?:the\s+)?(?:last|most\s+recent|latest)\s+(?:person|one|caller)\s+to\s+call(?:\s+me)?|contacted\s+me\s+(?:last|recently|most\s+recently))$""", RegexOption.IGNORE_CASE),
        // "Tell me / read / check / show the latest caller('s name) / most recent call / newest entry in call history"
        Regex("""^(?:(?:tell|give|show|read)\s+(?:me\s+)?|check\s+)(?:the\s+name\s+of\s+)?(?:the\s+|my\s+)?(?:latest|last|most\s+recent|newest)\s+(?:caller(?:'s\s+name)?|call(?:\s+entry)?|recent\s+call|phone\s+call|call\s+history\s+entry|entry\s+in\s+(?:my\s+|the\s+)?(?:call\s+(?:history|logs?)|recents?))$""", RegexOption.IGNORE_CASE),
        // "Check / show / read my recent calls / call history"
        Regex("""^(?:check|show|read|view)\s+(?:me\s+)?(?:my\s+|the\s+)?(?:recent\s+calls?|call\s+history|recents?)$""", RegexOption.IGNORE_CASE)
    )

    fun route(rawUtterance: String): NativeCommandResult {
        val cleaned = rawUtterance
            .trim()
            .replace('\u2019', '\'')
            .replace(REPEATED_WS, " ")
            .replace(TRAILING_PUNCT, "")
            .replaceFirst(LEADING_POLITE, "")
            .replaceFirst(Regex("""^(?:please\s+)""", RegexOption.IGNORE_CASE), "")
            .trim()

        if (cleaned.isEmpty()) return NativeCommandResult.NotHandled

        // 1. Direct Chrome launch.
        if (OPEN_CHROME_ONLY.matches(cleaned)) {
            return NativeCommandResult.OpenChrome
        }

        // 2. Missing destination on explicit Chrome / Google search command.
        if (OPEN_CHROME_MISSING_DEST.matches(cleaned) || SEARCH_GOOGLE_MISSING.matches(cleaned)) {
            return NativeCommandResult.ClarifyChromeDestination(
                "What website or search query would you like me to open in Chrome?"
            )
        }

        // 3. Explicit web search commands (never treat plain search phrases as hostnames).
        OPEN_CHROME_AND_SEARCH.matchEntire(cleaned)?.let { m ->
            val target = m.groupValues[1].trim()
            if (MIXED_UNSUPPORTED_CLAUSE.containsMatchIn(target)) return NativeCommandResult.NotHandled
            return if (ChromeUrlLauncher.hasExplicitScheme(target) &&
                ChromeUrlLauncher.validateAndNormalizeUrl(target) is UrlValidationResult.Invalid
            ) {
                NativeCommandResult.OpenWebsite(target)
            } else {
                NativeCommandResult.SearchWeb(target)
            }
        }
        SEARCH_GOOGLE_FOR.matchEntire(cleaned)?.let { m ->
            val target = m.groupValues[1].trim()
            if (MIXED_UNSUPPORTED_CLAUSE.containsMatchIn(target)) return NativeCommandResult.NotHandled
            return NativeCommandResult.SearchWeb(target)
        }
        SEARCH_IN_CHROME.matchEntire(cleaned)?.let { m ->
            val target = m.groupValues[1].trim()
            if (MIXED_UNSUPPORTED_CLAUSE.containsMatchIn(target)) return NativeCommandResult.NotHandled
            return NativeCommandResult.SearchWeb(target)
        }

        // 4. Chrome visit / navigate commands: classify destination as website vs search query!
        OPEN_CHROME_AND_VISIT.matchEntire(cleaned)?.let { m ->
            val target = m.groupValues[1].trim()
            if (MIXED_UNSUPPORTED_CLAUSE.containsMatchIn(target)) return NativeCommandResult.NotHandled
            return classifyChromeDestination(target)
        }
        VISIT_IN_CHROME.matchEntire(cleaned)?.let { m ->
            val target = m.groupValues[1].trim()
            if (MIXED_UNSUPPORTED_CLAUSE.containsMatchIn(target)) return NativeCommandResult.NotHandled
            return classifyChromeDestination(target)
        }

        // 5. Bare domain or explicit HTTP/HTTPS URL without saying "Chrome"
        //    (e.g., "Open openjourney.com", "Go to github.com"). Never intercepts "Open YouTube".
        DIRECT_WEBSITE_COMMAND.matchEntire(cleaned)?.let { m ->
            val token = m.groupValues[1].trim()
            if (ChromeUrlLauncher.validateAndNormalizeUrl(token) is UrlValidationResult.Valid) {
                return NativeCommandResult.OpenWebsite(token)
            }
        }

        // 6. Camera commands.
        if (CAMERA_PATTERNS.any { it.matches(cleaned) }) {
            return NativeCommandResult.CapturePhoto
        }

        // 7. Read-only Phone Recents commands (strictly end-anchored; never dials or answers calls).
        if (!MIXED_UNSUPPORTED_CLAUSE.containsMatchIn(cleaned) &&
            !cleaned.contains(Regex("""\band\s+call\b""", RegexOption.IGNORE_CASE)) &&
            PHONE_RECENTS_PATTERNS.any { it.matches(cleaned) }
        ) {
            return NativeCommandResult.ReadLatestCaller
        }

        return NativeCommandResult.NotHandled
    }

    /**
     * Distinguishes valid websites/explicit URLs (and unsafe URI schemes for explicit rejection)
     * from ordinary natural-language phrases (routed safely to Google Search in Chrome).
     */
    internal fun classifyChromeDestination(rawDestination: String): NativeCommandResult {
        val dest = rawDestination.trim()
        if (dest.isEmpty()) {
            return NativeCommandResult.ClarifyChromeDestination(
                "What website or search query would you like me to open in Chrome?"
            )
        }
        // Explicit unsafe schemes (javascript:, file:, content:, data:, intent:, ftp:) MUST be
        // passed to OpenWebsite so ChromeUrlLauncher explicitly rejects them (never searched!).
        if (ChromeUrlLauncher.hasExplicitScheme(dest)) {
            return NativeCommandResult.OpenWebsite(dest)
        }
        // Valid bare domain / URL with path & query -> direct website navigation.
        if (ChromeUrlLauncher.validateAndNormalizeUrl(dest) is UrlValidationResult.Valid) {
            return NativeCommandResult.OpenWebsite(dest)
        }
        // Ordinary multi-word or dotless phrase (e.g., "Ben 10", "Python tutorials") -> Google Search in Chrome.
        return NativeCommandResult.SearchWeb(dest)
    }
}
