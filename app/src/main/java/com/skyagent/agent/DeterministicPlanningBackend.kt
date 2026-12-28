package com.skyagent.agent

/**
 * **NON-AI DETERMINISTIC PROTOTYPE** implementation of [PlanningBackend].
 *
 * Uses a narrow rule-based grammar to produce untrusted candidate JSON plans
 * matching the canonical [TaskPlan] schema via [PlanJsonEncoder].
 *
 * Supported grammar:
 * 1. `open <recognized application>`
 * 2. `launch <recognized application>`
 * 3. `go back`
 * 4. `return to [the] previous screen`
 * 5. `open <application> and search for <query>`
 * 6. `launch <application> and search for <query>`
 * 7. `search [on|in] <application> for <query>`
 *
 * Security & architectural boundaries:
 * - Relies on [IntentClassification.targetAppHint] as the resolved app ID.
 * - Never invents package IDs or maps unknown apps to YouTube or any allowed app.
 * - Does NOT duplicate `AppResolver` or treat [PlanningContext.allowedApps] as final
 *   authorization — SafetyGate (Chunk 3.4) independently enforces app policy.
 * - Returns [RawPlanResponse.Unsupported] for general questions, unsupported requests,
 *   and unrecognized grammar.
 * - Never emits `AnswerQuestion` steps, action costs, confirmation flags, shell commands,
 *   or live UI node references.
 */
class DeterministicPlanningBackend(
    private val planIdProvider: (PlanningRequest) -> String = { req -> "plan-${req.requestId}" }
) : PlanningBackend {

    override val backendId: String = BACKEND_ID

    override suspend fun plan(request: PlanningRequest): RawPlanResponse {
        val classification = request.classification
        return when (classification.category) {
            IntentCategory.UNSUPPORTED_REQUEST -> RawPlanResponse.Unsupported(
                reason = classification.confidenceReason,
                backendId = backendId
            )

            IntentCategory.GENERAL_QUESTION -> RawPlanResponse.Unsupported(
                reason = "General questions require a reasoning model backend and are unsupported by the deterministic prototype.",
                backendId = backendId
            )

            IntentCategory.CLARIFICATION_REQUIRED -> RawPlanResponse.ClarificationNeeded(
                question = "Could you clarify the missing or ambiguous details in your request?",
                backendId = backendId
            )

            IntentCategory.APP_NAVIGATION -> planNavigation(request)
            IntentCategory.OPEN_APPLICATION -> planOpenApplication(request)
            IntentCategory.SEARCH -> planSearch(request)
            IntentCategory.MULTI_STEP_TASK -> planOpenAndSearch(request)
        }
    }

    private fun planNavigation(request: PlanningRequest): RawPlanResponse {
        val commandText = normalizeForGrammar(request.utterance)
        if (isNegated(request.utterance)) {
            return unsupported("Negated navigation command is not supported.")
        }
        if (!GO_BACK_REGEX.matches(commandText)) {
            return unsupported("Navigation utterance does not match supported deterministic grammar.")
        }
        val json = PlanJsonEncoder.encodeCandidatePlan(
            planId = planIdProvider(request),
            goal = commandText,
            intent = IntentCategory.APP_NAVIGATION,
            targetAppId = null,
            steps = listOf(PlanStep.GoBack(stepId = "step-1"))
        )
        return RawPlanResponse.StructuredJson(json = json, backendId = backendId)
    }

    private fun planOpenApplication(request: PlanningRequest): RawPlanResponse {
        if (isNegated(request.utterance)) {
            return unsupported("Negated application-open command is not supported.")
        }
        val appId = request.classification.targetAppHint?.trim()?.takeIf { it.isNotBlank() }
            ?: return unsupported("No resolved target application ID was provided for OPEN_APPLICATION.")

        val commandText = normalizeForGrammar(request.utterance)
        if (!OPEN_APP_REGEX.matches(commandText)) {
            return unsupported("Utterance does not match supported 'open/launch <application>' grammar.")
        }

        val json = PlanJsonEncoder.encodeCandidatePlan(
            planId = planIdProvider(request),
            goal = commandText,
            intent = IntentCategory.OPEN_APPLICATION,
            targetAppId = appId,
            steps = listOf(PlanStep.OpenApplication(stepId = "step-1", appId = appId))
        )
        return RawPlanResponse.StructuredJson(json = json, backendId = backendId)
    }

    private fun planSearch(request: PlanningRequest): RawPlanResponse {
        if (isNegated(request.utterance)) {
            return unsupported("Negated search command is not supported.")
        }
        val commandText = normalizeForGrammar(request.utterance)
        val noQueryMatch = SEARCH_APP_NO_QUERY_REGEX.matchEntire(commandText)
        if (noQueryMatch != null) {
            return RawPlanResponse.ClarificationNeeded(
                question = "What would you like me to search for?",
                backendId = backendId
            )
        }

        val query = extractSearchQuery(commandText)
            ?: return unsupported("Utterance does not match supported deterministic search grammar.")

        if (query.isEmpty()) {
            return RawPlanResponse.ClarificationNeeded(
                question = "What would you like me to search for?",
                backendId = backendId
            )
        }

        val appId = request.classification.targetAppHint?.trim()?.takeIf { it.isNotBlank() }
            ?: return unsupported("No resolved target application ID was provided for SEARCH.")

        val json = PlanJsonEncoder.encodeCandidatePlan(
            planId = planIdProvider(request),
            goal = commandText,
            intent = IntentCategory.SEARCH,
            targetAppId = appId,
            steps = listOf(
                PlanStep.OpenApplication(stepId = "step-1", appId = appId),
                PlanStep.SearchInApp(stepId = "step-2", appId = appId, query = query)
            )
        )
        return RawPlanResponse.StructuredJson(json = json, backendId = backendId)
    }

    private fun planOpenAndSearch(request: PlanningRequest): RawPlanResponse {
        if (isNegated(request.utterance)) {
            return unsupported("Negated compound command is not supported.")
        }
        val commandText = normalizeForGrammar(request.utterance)
        if (OPEN_AND_SEARCH_NO_QUERY_REGEX.matches(commandText)) {
            return RawPlanResponse.ClarificationNeeded(
                question = "What would you like me to search for?",
                backendId = backendId
            )
        }

        val match = OPEN_AND_SEARCH_REGEX.matchEntire(commandText)
            ?: return unsupported(
                "Utterance does not match supported 'open/launch <application> and search for <query>' grammar."
            )

        val query = match.groupValues[2].trim()
        if (query.isEmpty()) {
            return RawPlanResponse.ClarificationNeeded(
                question = "What would you like me to search for?",
                backendId = backendId
            )
        }

        val appId = request.classification.targetAppHint?.trim()?.takeIf { it.isNotBlank() }
            ?: return unsupported("No resolved target application ID was provided for MULTI_STEP_TASK.")

        val json = PlanJsonEncoder.encodeCandidatePlan(
            planId = planIdProvider(request),
            goal = commandText,
            intent = IntentCategory.MULTI_STEP_TASK,
            targetAppId = appId,
            steps = listOf(
                PlanStep.OpenApplication(stepId = "step-1", appId = appId),
                PlanStep.SearchInApp(stepId = "step-2", appId = appId, query = query)
            )
        )
        return RawPlanResponse.StructuredJson(json = json, backendId = backendId)
    }

    private fun isNegated(utterance: String): Boolean {
        val collapsed = utterance.trim().replace(REPEATED_WHITESPACE_REGEX, " ")
        return NEGATION_LEAD_REGEX.containsMatchIn(collapsed) ||
            NEGATION_ACTION_REGEX.containsMatchIn(collapsed)
    }

    private fun normalizeForGrammar(utterance: String): String {
        val collapsed = utterance
            .trim()
            .replace(REPEATED_WHITESPACE_REGEX, " ")
            .replace(TRAILING_SENTENCE_PUNCT_REGEX, "")
            .trim()
        val withoutFiller = collapsed.replaceFirst(LEADING_ACTUALLY_REGEX, "").trim()
        val withoutPolite = withoutFiller.replaceFirst(LEADING_POLITE_PREFIX_REGEX, "").trim()
        return withoutPolite.ifEmpty { withoutFiller }
    }

    private fun extractSearchQuery(commandText: String): String? {
        OPEN_SEARCH_QUERY_REGEX.matchEntire(commandText)?.let { return it.groupValues[1].trim() }
        SEARCH_APP_FOR_QUERY_REGEX.matchEntire(commandText)?.let { return it.groupValues[2].trim() }
        SEARCH_FOR_QUERY_REGEX.matchEntire(commandText)?.let { return it.groupValues[1].trim() }
        BARE_SEARCH_QUERY_REGEX.matchEntire(commandText)?.let { return it.groupValues[1].trim() }
        return null
    }

    private fun unsupported(reason: String): RawPlanResponse.Unsupported =
        RawPlanResponse.Unsupported(reason = reason, backendId = backendId)

    companion object {
        const val BACKEND_ID = "deterministic-prototype"

        private val REPEATED_WHITESPACE_REGEX = Regex("""\s+""")
        // Preserve punctuation such as quotes, parens, and symbols that may belong to a search query.
        private val TRAILING_SENTENCE_PUNCT_REGEX = Regex("""[.!?]+$""")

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

        private val GO_BACK_REGEX = Regex(
            pattern = """^(?:go back|return to (?:the )?previous screen)$""",
            option = RegexOption.IGNORE_CASE
        )
        private val OPEN_APP_REGEX = Regex(
            pattern = """^(?:open|launch)\s+(.+)$""",
            option = RegexOption.IGNORE_CASE
        )
        private val OPEN_AND_SEARCH_NO_QUERY_REGEX = Regex(
            pattern = """^(?:open|launch)\s+(.+?)\s+and\s+search(?:\s+for)?$""",
            option = RegexOption.IGNORE_CASE
        )
        private val OPEN_AND_SEARCH_REGEX = Regex(
            pattern = """^(?:open|launch)\s+(.+?)\s+and\s+search(?:\s+for)?\s+(.+)$""",
            option = RegexOption.IGNORE_CASE
        )
        private val SEARCH_APP_NO_QUERY_REGEX = Regex(
            pattern = """^search\s+(?:(?:on|in)\s+)?(.+?)\s+for$""",
            option = RegexOption.IGNORE_CASE
        )
        private val SEARCH_APP_FOR_QUERY_REGEX = Regex(
            pattern = """^search\s+(?:(?:on|in)\s+)?(.+?)\s+for\s+(.+)$""",
            option = RegexOption.IGNORE_CASE
        )
        private val OPEN_SEARCH_QUERY_REGEX = Regex(
            pattern = """^open\s+search\s+(?:for\s+)?(.+)$""",
            option = RegexOption.IGNORE_CASE
        )
        private val SEARCH_FOR_QUERY_REGEX = Regex(
            pattern = """^search\s+for\s+(.+)$""",
            option = RegexOption.IGNORE_CASE
        )
        private val BARE_SEARCH_QUERY_REGEX = Regex(
            pattern = """^search\s+(.+)$""",
            option = RegexOption.IGNORE_CASE
        )
    }
}
