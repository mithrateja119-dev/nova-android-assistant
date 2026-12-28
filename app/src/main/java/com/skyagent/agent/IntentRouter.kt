package com.skyagent.agent

/**
 * Narrow, provider-independent alias resolver injected into [IntentRouter].
 *
 * Implementations map human-readable application names (e.g. "YouTube") to canonical
 * package identifiers (backed by AppResolver on Android). Returning a package ID here
 * does NOT authorize execution — SafetyGate remains authoritative for allowlist enforcement.
 */
fun interface AppNameResolver {
    fun resolveAppId(alias: String): String?
}

/**
 * Deterministic, provider-independent intent classifier for Nova's agent pipeline.
 *
 * Responsibilities:
 * - Classify an already accepted user utterance into an existing [IntentClassification].
 * - Distinguish [RoutingTier.DIRECT_DETERMINISTIC] commands from [RoutingTier.COMPOUND_PLANNING].
 * - Request clarification when required parameters are missing or contradictory.
 * - Identify general questions without fabricating answers.
 * - Reject negated or unsupported requests instead of matching positive substrings.
 *
 * Intentionally contains NO Android imports, NO LLM/network calls, NO TaskPlan creation,
 * NO mutable global state, and NO execution capability.
 *
 * Rule priority (evaluated strictly in order):
 * 1. Safe input normalization (trim, collapse whitespace, strip trailing punctuation).
 *    Blank input -> CLARIFICATION_REQUIRED.
 * 2. Explicit negation or contradictory/multi-app instructions (checked BEFORE polite/filler stripping).
 *    Negation -> UNSUPPORTED_REQUEST; contradiction -> CLARIFICATION_REQUIRED.
 * 3. General informational questions matched on explicit lead-in phrases (never bare '?').
 *    -> GENERAL_QUESTION (COMPOUND_PLANNING) — no answer generated here.
 * 4. Optional harmless leading "Actually," / polite prefix stripped ONLY for command matching.
 * 5. Direct navigation commands ("go back", "return to previous screen").
 *    -> APP_NAVIGATION (DIRECT_DETERMINISTIC).
 * 6. Compound open-and-search commands ("open/launch <app> and search [for] <query>").
 *    -> MULTI_STEP_TASK (COMPOUND_PLANNING), CLARIFICATION_REQUIRED if query missing,
 *       or UNSUPPORTED_REQUEST if app unresolved.
 * 7. Search-only commands ("search <app> for <query>", "search for <query>", "search [<app>]").
 *    -> SEARCH (COMPOUND_PLANNING), CLARIFICATION_REQUIRED if app/query missing,
 *       or UNSUPPORTED_REQUEST if app unresolved.
 * 8. Application-opening commands ("open/launch [<app>]").
 *    -> OPEN_APPLICATION (DIRECT_DETERMINISTIC), CLARIFICATION_REQUIRED if app missing or
 *       multiple apps named, or UNSUPPORTED_REQUEST if app unresolved.
 * 9. Fallback for all unrecognized or unsupported requests.
 *    -> UNSUPPORTED_REQUEST (COMPOUND_PLANNING).
 */
class IntentRouter(
    private val appNameResolver: AppNameResolver
) {
    /**
     * Classifies [utterance] deterministically.
     *
     * Note on [context]: accepted for future multi-turn clarification continuation,
     * but intentionally NOT used to invent missing application names or user intent
     * because the current session contract does not yet store pending-intent slots.
     */
    fun classify(
        utterance: String,
        context: PlanningContext? = null
    ): IntentClassification {
        val rawTrimmed = utterance.trim()
        val normalized = normalizeInput(rawTrimmed)

        // Rule 1: Blank input.
        if (normalized.isEmpty()) {
            return IntentClassification(
                category = IntentCategory.CLARIFICATION_REQUIRED,
                routingTier = RoutingTier.COMPOUND_PLANNING,
                targetAppHint = null,
                confidenceReason = "Input utterance is blank; please provide an instruction."
            )
        }

        // Rule 2a: Explicit negation must never trigger positive automation classification.
        // Evaluated BEFORE stripping any polite prefix or leading filler.
        if (NEGATION_LEAD_REGEX.containsMatchIn(normalized) ||
            NEGATION_ACTION_REGEX.containsMatchIn(normalized)
        ) {
            return IntentClassification(
                category = IntentCategory.UNSUPPORTED_REQUEST,
                routingTier = RoutingTier.COMPOUND_PLANNING,
                targetAppHint = null,
                confidenceReason = "Negated instruction detected; not classified as a positive action."
            )
        }

        // Rule 2b: Contradictory or mutually exclusive instructions require clarification.
        if (CONTRADICTION_REGEX.containsMatchIn(normalized)) {
            return IntentClassification(
                category = IntentCategory.CLARIFICATION_REQUIRED,
                routingTier = RoutingTier.COMPOUND_PLANNING,
                targetAppHint = null,
                confidenceReason = "Contradictory or conflicting instruction detected; please clarify a single action."
            )
        }

        // Rule 3: General informational questions matched on explicit lead-in phrases ONLY.
        // A trailing '?' alone must NEVER determine intent.
        if (GENERAL_QUESTION_REGEX.containsMatchIn(normalized)) {
            return IntentClassification(
                category = IntentCategory.GENERAL_QUESTION,
                routingTier = RoutingTier.COMPOUND_PLANNING,
                targetAppHint = null,
                confidenceReason = "Matched general-question pattern; requires a future reasoning backend."
            )
        }

        // Rule 4: Strip harmless leading "Actually," / single polite prefix for command matching ONLY.
        val commandText = stripLeadingFillerAndPoliteness(normalized)

        // Rule 5: Direct deterministic navigation.
        if (GO_BACK_REGEX.matches(commandText)) {
            return IntentClassification(
                category = IntentCategory.APP_NAVIGATION,
                routingTier = RoutingTier.DIRECT_DETERMINISTIC,
                targetAppHint = null,
                confidenceReason = "Matched direct navigation command (go back / previous screen)."
            )
        }

        // Rule 6a: Check missing-query compound form FIRST so "Open YouTube and search for"
        // never gets parsed with query="for" via an optional "for" group.
        COMPOUND_OPEN_SEARCH_NO_QUERY_REGEX.matchEntire(commandText)?.let { match ->
            val appAlias = match.groupValues[1].trim()
            return classifyCompoundOpenAndSearch(appAlias, query = "")
        }

        // Rule 6b: Compound open-and-search with query.
        COMPOUND_OPEN_SEARCH_REGEX.matchEntire(commandText)?.let { match ->
            val appAlias = match.groupValues[1].trim()
            val query = match.groupValues[2].trim()
            return classifyCompoundOpenAndSearch(appAlias, query)
        }

        // Rule 7a: Search explicit app for query ("Search YouTube for machine learning").
        SEARCH_APP_FOR_QUERY_REGEX.matchEntire(commandText)?.let { match ->
            val appAlias = match.groupValues[1].trim()
            val query = match.groupValues[2].trim()
            if (containsMultipleApps(appAlias)) {
                return clarification("Multiple applications specified for search; please name one application.")
            }
            val resolvedId = resolveAlias(appAlias)
            return when {
                resolvedId == null -> unsupported("Application target '$appAlias' is unrecognized or unsupported.")
                query.isEmpty() -> clarification("Search command is missing a query.", resolvedId)
                else -> IntentClassification(
                    category = IntentCategory.SEARCH,
                    routingTier = RoutingTier.COMPOUND_PLANNING,
                    targetAppHint = resolvedId,
                    confidenceReason = "Matched search-in-app grammar for resolved application."
                )
            }
        }

        // Rule 7b: Search with query but missing app:
        // "Search for <query>", "Open search <query>", or "Search <query>" (when context provides an observed external app).
        // Non-allowlisted observed packages (e.g. Chrome) are preserved verbatim as targetAppHint so
        // SafetyGate / NextActionBackend reject them explicitly without ever falling back to YouTube.
        val fgPkg = context?.foregroundPackage?.trim()?.takeIf { it.isNotBlank() }

        OPEN_SEARCH_QUERY_REGEX.matchEntire(commandText)?.let { match ->
            val query = match.groupValues[1].trim()
            return when {
                fgPkg != null && query.isNotEmpty() -> IntentClassification(
                    category = IntentCategory.SEARCH,
                    routingTier = RoutingTier.COMPOUND_PLANNING,
                    targetAppHint = fgPkg,
                    confidenceReason = "Matched 'open search <query>' using observed foreground application '$fgPkg'."
                )
                fgPkg != null -> clarification("Search command is missing a query.", fgPkg)
                else -> clarification("Search query provided without specifying a target application.")
            }
        }

        SEARCH_FOR_QUERY_ONLY_REGEX.matchEntire(commandText)?.let { match ->
            val query = match.groupValues[1].trim()
            return if (fgPkg != null && query.isNotEmpty()) {
                IntentClassification(
                    category = IntentCategory.SEARCH,
                    routingTier = RoutingTier.COMPOUND_PLANNING,
                    targetAppHint = fgPkg,
                    confidenceReason = "Matched search query using observed foreground application '$fgPkg'."
                )
            } else {
                clarification("Search query provided without specifying a target application.")
            }
        }

        // Rule 7c: Bare "search" or "search <app>" without query ("Search YouTube").
        // When an observed external foreground app exists and the argument is not a known app name
        // (e.g. "Search Python tutorials"), treat the phrase as a search query for that observed app.
        SEARCH_NO_QUERY_REGEX.matchEntire(commandText)?.let { match ->
            val appOrQuery = match.groupValues[1].trim()
            if (appOrQuery.isEmpty()) {
                return if (fgPkg != null) {
                    clarification("Search command is missing a query.", fgPkg)
                } else {
                    clarification("Search command is missing both target application and query.")
                }
            }
            if (containsMultipleApps(appOrQuery)) {
                return clarification("Multiple applications mentioned in search command; please specify one application.")
            }
            val resolvedId = resolveAlias(appOrQuery)
            return when {
                resolvedId != null -> clarification("Search command specifies '$appOrQuery' but is missing a query.", resolvedId)
                fgPkg != null -> IntentClassification(
                    category = IntentCategory.SEARCH,
                    routingTier = RoutingTier.COMPOUND_PLANNING,
                    targetAppHint = fgPkg,
                    confidenceReason = "Matched search query using observed foreground application '$fgPkg'."
                )
                else -> unsupported("Application target '$appOrQuery' is unrecognized or unsupported.")
            }
        }

        // Rule 8a: Bare "open" / "launch" without app name.
        BARE_OPEN_REGEX.matchEntire(commandText)?.let {
            return clarification("Application-opening verb is missing the target application name.")
        }

        // Rule 8b: Open/launch single application ("Open YouTube").
        OPEN_APP_REGEX.matchEntire(commandText)?.let { match ->
            val appAlias = match.groupValues[1].trim()
            if (containsMultipleApps(appAlias)) {
                return clarification("Multiple applications mentioned; please specify a single application to open.")
            }
            val resolvedId = resolveAlias(appAlias)
            return if (resolvedId != null) {
                IntentClassification(
                    category = IntentCategory.OPEN_APPLICATION,
                    routingTier = RoutingTier.DIRECT_DETERMINISTIC,
                    targetAppHint = resolvedId,
                    confidenceReason = "Matched direct open/launch command for resolved application."
                )
            } else {
                unsupported("Application target '$appAlias' is unrecognized or unsupported.")
            }
        }

        // Rule 9: Default fail-safe unsupported classification.
        return unsupported("Utterance does not match any supported deterministic command pattern.")
    }

    private fun classifyCompoundOpenAndSearch(appAlias: String, query: String): IntentClassification {
        if (containsMultipleApps(appAlias)) {
            return clarification("Multiple applications mentioned in compound command; please specify one application.")
        }
        val resolvedId = resolveAlias(appAlias)
        return when {
            resolvedId == null -> unsupported("Application target '$appAlias' is unrecognized or unsupported.")
            query.isEmpty() -> clarification("Compound open-and-search command is missing a search query.", resolvedId)
            else -> IntentClassification(
                category = IntentCategory.MULTI_STEP_TASK,
                routingTier = RoutingTier.COMPOUND_PLANNING,
                targetAppHint = resolvedId,
                confidenceReason = "Matched compound open-and-search grammar for resolved application."
            )
        }
    }

    private fun resolveAlias(alias: String): String? {
        val cleaned = normalizeInput(alias).lowercase()
        if (cleaned.isEmpty()) return null
        return appNameResolver.resolveAppId(cleaned)?.takeIf { it.isNotBlank() }
    }

    private fun containsMultipleApps(alias: String): Boolean {
        return MULTIPLE_APPS_REGEX.containsMatchIn(alias)
    }

    private fun clarification(reason: String, targetAppHint: String? = null): IntentClassification =
        IntentClassification(
            category = IntentCategory.CLARIFICATION_REQUIRED,
            routingTier = RoutingTier.COMPOUND_PLANNING,
            targetAppHint = targetAppHint,
            confidenceReason = reason
        )

    private fun unsupported(reason: String): IntentClassification =
        IntentClassification(
            category = IntentCategory.UNSUPPORTED_REQUEST,
            routingTier = RoutingTier.COMPOUND_PLANNING,
            targetAppHint = null,
            confidenceReason = reason
        )

    private fun normalizeInput(input: String): String =
        input
            .trim()
            .replace(REPEATED_WHITESPACE_REGEX, " ")
            .replace(TRAILING_PUNCTUATION_REGEX, "")
            .trim()

    private fun stripLeadingFillerAndPoliteness(normalized: String): String {
        val withoutFiller = normalized.replaceFirst(LEADING_ACTUALLY_REGEX, "").trim()
        val withoutPolite = withoutFiller.replaceFirst(LEADING_POLITE_PREFIX_REGEX, "").trim()
        return withoutPolite.ifEmpty { withoutFiller }
    }

    companion object {
        private val REPEATED_WHITESPACE_REGEX = Regex("""\s+""")
        private val TRAILING_PUNCTUATION_REGEX = Regex("""[.!?;,:]+$""")
        private val LEADING_ACTUALLY_REGEX = Regex(
            pattern = """^actually\s*,?\s+""",
            option = RegexOption.IGNORE_CASE
        )
        private val LEADING_POLITE_PREFIX_REGEX = Regex(
            pattern = """^(?:please|kindly|can you|could you|would you)(?:\s+please)?\s+""",
            option = RegexOption.IGNORE_CASE
        )

        private val NEGATION_LEAD_REGEX = Regex(
            pattern = """^(?:do not|don't|dont|never|avoid|skip|cancel|stop)\b""",
            option = RegexOption.IGNORE_CASE
        )
        private val NEGATION_ACTION_REGEX = Regex(
            pattern = """\b(?:do not|don't|dont|never|(?:can|could|would)\s+you\s+not|please\s+not)\s+(?:open|launch|search|go back|return)\b""",
            option = RegexOption.IGNORE_CASE
        )
        private val CONTRADICTION_REGEX = Regex(
            pattern = """\b(?:instead of|rather than)\b|(?<!^)\bactually\b|\b(?:open|launch)\b.+\b(?:go back|close|exit|quit)\b|\b(?:go back|close|exit|quit)\b.+\b(?:open|launch|search)\b|\b(?:open|launch)\s+[a-z0-9._ -]+\s+(?:or|and\s+(?:open|launch))\s+[a-z0-9._ -]+\b""",
            option = RegexOption.IGNORE_CASE
        )
        private val MULTIPLE_APPS_REGEX = Regex(
            pattern = """\b(?:and|or)\b|,""",
            option = RegexOption.IGNORE_CASE
        )

        private val GO_BACK_REGEX = Regex(
            pattern = """^(?:go back|return to (?:the )?previous screen)$""",
            option = RegexOption.IGNORE_CASE
        )
        private val COMPOUND_OPEN_SEARCH_REGEX = Regex(
            pattern = """^(?:open|launch)\s+(.+?)\s+and\s+search(?:\s+for)?\s+(.+)$""",
            option = RegexOption.IGNORE_CASE
        )
        private val COMPOUND_OPEN_SEARCH_NO_QUERY_REGEX = Regex(
            pattern = """^(?:open|launch)\s+(.+?)\s+and\s+search(?:\s+for)?$""",
            option = RegexOption.IGNORE_CASE
        )
        private val SEARCH_APP_FOR_QUERY_REGEX = Regex(
            pattern = """^search\s+(?:(?:on|in)\s+)?(.+?)\s+for\s+(.+)$""",
            option = RegexOption.IGNORE_CASE
        )
        private val OPEN_SEARCH_QUERY_REGEX = Regex(
            pattern = """^open\s+search(?:\s+(?:for\s+)?(.+))?$""",
            option = RegexOption.IGNORE_CASE
        )
        private val SEARCH_FOR_QUERY_ONLY_REGEX = Regex(
            pattern = """^search\s+for(?:\s+(.+))?$""",
            option = RegexOption.IGNORE_CASE
        )
        private val SEARCH_NO_QUERY_REGEX = Regex(
            pattern = """^search(?:\s+(?:(?:on|in)\s+)?(.+))?$""",
            option = RegexOption.IGNORE_CASE
        )
        private val BARE_OPEN_REGEX = Regex(
            pattern = """^(?:open|launch)$""",
            option = RegexOption.IGNORE_CASE
        )
        private val OPEN_APP_REGEX = Regex(
            pattern = """^(?:open|launch)\s+(.+)$""",
            option = RegexOption.IGNORE_CASE
        )
        private val GENERAL_QUESTION_REGEX = Regex(
            pattern = """^(?:what|why|how|when|where|who|which|explain|describe|define|tell me about|(?:can|could|would)\s+you\s+(?:please\s+)?(?:explain|describe|define|tell me about))\b""",
            option = RegexOption.IGNORE_CASE
        )
    }
}
