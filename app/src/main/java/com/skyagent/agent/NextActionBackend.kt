package com.skyagent.agent

import com.skyagent.accessibility.ObservedAppTracker
import com.skyagent.accessibility.ScreenState
import com.skyagent.accessibility.UiElement

/**
 * Raw response from a single-action backend in the Chunk 4 live execution loop.
 */
sealed class NextActionBackendResponse {
    abstract val backendId: String

    data class JsonProposal(
        val json: String,
        override val backendId: String
    ) : NextActionBackendResponse()

    data class Failure(
        val errorCode: String,
        val message: String,
        override val backendId: String
    ) : NextActionBackendResponse()
}

/**
 * Provider-independent backend proposing EXACTLY ONE next action from a fresh screen snapshot.
 */
interface NextActionBackend {
    val backendId: String
    suspend fun proposeNextAction(request: NextActionRequest): NextActionBackendResponse
}

/**
 * Cloud LLM implementation of [NextActionBackend] backed by [OpenAiCompatibleChatClient].
 * Never logs API keys or silently switches to the local backend on failure.
 */
class CloudNextActionBackend(
    private val chatClient: OpenAiCompatibleChatClient
) : NextActionBackend {

    override val backendId: String = OpenAiCompatiblePlanningBackend.BACKEND_ID

    override suspend fun proposeNextAction(request: NextActionRequest): NextActionBackendResponse {
        val userPrompt = NextActionPromptBuilder.buildUserPrompt(request)
        return when (val result = chatClient.complete(NextActionPromptBuilder.SYSTEM_PROMPT, userPrompt)) {
            is OpenAiCompatibleChatClient.ChatResult.Content ->
                NextActionBackendResponse.JsonProposal(json = result.text, backendId = backendId)
            is OpenAiCompatibleChatClient.ChatResult.Failure ->
                NextActionBackendResponse.Failure(
                    errorCode = result.errorCode,
                    message = result.message,
                    backendId = backendId
                )
        }
    }
}

/**
 * Narrow rule-based local fallback for [com.skyagent.settings.BrainMode.LOCAL] in Chunk 4.
 *
 * Supports:
 * 1. `Open YouTube.` / `Launch YouTube.`
 * 2. `Go back.` / `Return to previous screen.`
 * 3. Predefined deterministic YouTube search template (observes EVERY fresh screen):
 *    - `Open YouTube and search for <query>.`
 *    - `Search for <query>.` / `Search <query>.` / `Open search <query>.`
 *      (when YouTube is actually foreground OR passed via [sessionContextAppProvider]).
 * 4. `Open YouTube and search.` -> asks `"What would you like me to search for on YouTube?"`
 *
 * Does NOT implement generic multi-step screen reasoning locally.
 * LiteRT-LM will replace/augment this in Chunk 5.
 */
class DeterministicNextActionBackend(
    private val intentRouter: IntentRouter,
    private val sessionContextAppProvider: () -> String? = { null },
    private val diagnosticLogger: (String) -> Unit = {}
) : NextActionBackend {

    override val backendId: String = DeterministicPlanningBackend.BACKEND_ID

    override suspend fun proposeNextAction(request: NextActionRequest): NextActionBackendResponse {
        val screenPkg = request.screenState.packageName.trim().takeIf { it.isNotEmpty() }
        val observedExternalPkg = sessionContextAppProvider()?.trim()?.takeIf { it.isNotEmpty() }
        // Use the actual foreground package; only when speaking from Nova itself (`com.skyagent`)
        // or transient System UI (`com.android.systemui`) consult the last observed external app.
        val resolvedFgPackage = if (screenPkg != null && screenPkg !in ObservedAppTracker.DEFAULT_TRANSIENT_PACKAGES) {
            screenPkg
        } else {
            observedExternalPkg
        }

        val classification = intentRouter.classify(
            request.originalTranscript,
            PlanningContext(
                sessionId = request.requestId,
                recentTurns = emptyList(),
                allowedApps = emptySet(),
                foregroundPackage = resolvedFgPackage
            )
        )
        diagnosticLogger(
            "[LocalNextAction] original='${request.originalTranscript}' screenPkg=${screenPkg ?: "<null>"} " +
                "observedExternalApp=${observedExternalPkg ?: "<null>"} contextFg=${resolvedFgPackage ?: "<null>"} " +
                "intent=${classification.category.name} targetAppHint=${classification.targetAppHint ?: "<null>"} " +
                "reason='${classification.confidenceReason}'"
        )

        val json = when (classification.category) {
            IntentCategory.OPEN_APPLICATION -> {
                if (request.actionsExecuted > 0) {
                    doneJson("Opened application.")
                } else {
                    val appId = classification.targetAppHint
                    if (appId.isNullOrBlank()) {
                        unsupportedJson("No resolved target application for OPEN_APPLICATION.")
                    } else {
                        """{"actionType":"OPEN_APP","targetId":${PlanJsonEncoder.escapeJsonString(appId)}}"""
                    }
                }
            }

            IntentCategory.APP_NAVIGATION -> {
                if (request.actionsExecuted > 0) {
                    doneJson("Navigated back.")
                } else {
                    """{"actionType":"BACK"}"""
                }
            }

            IntentCategory.SEARCH,
            IntentCategory.MULTI_STEP_TASK -> {
                val appHint = classification.targetAppHint
                val query = extractSearchQuery(request.originalTranscript)
                when {
                    appHint == YOUTUBE_PACKAGE && !query.isNullOrBlank() ->
                        proposeYouTubeSearchStep(request, query)
                    !appHint.isNullOrBlank() && appHint != YOUTUBE_PACKAGE ->
                        unsupportedJson(
                            "Application '$appHint' is not supported for search automation; Nova will not fall back to YouTube."
                        )
                    else ->
                        unsupportedJson("Multi-step screen-driven reasoning requires Cloud Brain mode (or LiteRT-LM in Chunk 5).")
                }
            }

            IntentCategory.CLARIFICATION_REQUIRED -> {
                val appHint = classification.targetAppHint
                val question = when {
                    !appHint.isNullOrBlank() &&
                        classification.confidenceReason.contains("query", ignoreCase = true) -> {
                        val name = if (appHint == YOUTUBE_PACKAGE) "YouTube" else appHint.substringAfterLast('.')
                        "What would you like me to search for on $name?"
                    }
                    else -> classification.confidenceReason
                }
                """{"actionType":"ASK_USER","question":${PlanJsonEncoder.escapeJsonString(question)}}"""
            }

            IntentCategory.UNSUPPORTED_REQUEST ->
                unsupportedJson(classification.confidenceReason)

            IntentCategory.GENERAL_QUESTION ->
                unsupportedJson("Multi-step screen-driven reasoning requires Cloud Brain mode (or LiteRT-LM in Chunk 5).")
        }
        diagnosticLogger("[LocalNextAction] proposed=${json.take(120)}")
        return NextActionBackendResponse.JsonProposal(json = json, backendId = backendId)
    }

    /**
     * Screen-observing deterministic template for YouTube search.
     * Proposes ONE validated action per fresh [ScreenState]:
     * 1. Not in YouTube -> OPEN_APP YouTube.
     * 2. Search results matching [query] visible -> DONE.
     * 3. Editable non-sensitive search field visible -> TYPE_TEXT (if mismatch) or SUBMIT_TEXT (if match).
     * 4. Search icon/button visible -> TAP.
     * 5. Otherwise -> UNSUPPORTED (fail closed rather than guessing).
     */
    private fun proposeYouTubeSearchStep(request: NextActionRequest, query: String): String {
        val screen = request.screenState
        if (screen.packageName != YOUTUBE_PACKAGE) {
            return """{"actionType":"OPEN_APP","targetId":"$YOUTUBE_PACKAGE"}"""
        }

        if (isYouTubeSearchResultsVisible(screen, query)) {
            return doneJson("YouTube search results for '$query' are visible.")
        }

        // Editable search field visible (prefer resourceId search_edit_text).
        val editableField = screen.elements.firstOrNull {
            it.editable && !it.sensitive && it.resourceId?.endsWith("search_edit_text") == true
        } ?: screen.elements.firstOrNull { it.editable && !it.sensitive }

        if (editableField != null) {
            val currentText = editableField.text?.trim().orEmpty()
            return if (currentText.equals(query, ignoreCase = true)) {
                """{"actionType":"SUBMIT_TEXT","snapshotId":${PlanJsonEncoder.escapeJsonString(screen.snapshotId)},"elementId":${PlanJsonEncoder.escapeJsonString(editableField.id)}}"""
            } else {
                """{"actionType":"TYPE_TEXT","snapshotId":${PlanJsonEncoder.escapeJsonString(screen.snapshotId)},"elementId":${PlanJsonEncoder.escapeJsonString(editableField.id)},"text":${PlanJsonEncoder.escapeJsonString(query)}}"""
            }
        }

        // Clickable Search button / bar.
        val searchButton = findYouTubeSearchButton(screen)
        if (searchButton != null) {
            return """{"actionType":"TAP","snapshotId":${PlanJsonEncoder.escapeJsonString(screen.snapshotId)},"elementId":${PlanJsonEncoder.escapeJsonString(searchButton.id)}}"""
        }

        return unsupportedJson(
            "YouTube search control not visible on the current screen. Try Cloud Brain mode or return to YouTube Home."
        )
    }

    private fun findYouTubeSearchButton(screen: ScreenState): UiElement? =
        screen.elements.firstOrNull {
            it.clickable && (
                it.resourceId?.endsWith("menu_search") == true ||
                    it.contentDescription.equals("Search", ignoreCase = true) ||
                    it.resourceId?.endsWith("search_query") == true
                )
        }

    private fun isYouTubeSearchResultsVisible(screen: ScreenState, query: String): Boolean {
        val hasResultsList = screen.elements.any { it.resourceId?.endsWith("results") == true }
        val queryEl = screen.elements.firstOrNull { it.resourceId?.endsWith("search_query") == true }
        val observed = queryEl?.text?.trim()?.lowercase().orEmpty()
        val expectedTokens = query.lowercase().split(Regex("""\s+""")).filter { it.isNotBlank() }
        val queryMatches = expectedTokens.isNotEmpty() && expectedTokens.all { observed.contains(it) }
        // Confirm results after query is visible (either results node present or query bar without edit box).
        val editBoxGone = screen.elements.none { it.editable && it.resourceId?.endsWith("search_edit_text") == true }
        return queryMatches && (hasResultsList || editBoxGone)
    }

    private fun extractSearchQuery(utterance: String): String? {
        val cleaned = utterance
            .trim()
            .replace(REPEATED_WS, " ")
            .replace(TRAILING_PUNCT, "")
            .replaceFirst(LEADING_ACTUALLY, "")
            .replaceFirst(LEADING_POLITE, "")
            .trim()

        COMPOUND_QUERY_REGEX.matchEntire(cleaned)?.let { return it.groupValues[1].trim().takeIf { q -> q.isNotEmpty() } }
        OPEN_SEARCH_QUERY_REGEX.matchEntire(cleaned)?.let { return it.groupValues[1].trim().takeIf { q -> q.isNotEmpty() } }
        SEARCH_APP_FOR_REGEX.matchEntire(cleaned)?.let { return it.groupValues[1].trim().takeIf { q -> q.isNotEmpty() } }
        SEARCH_FOR_REGEX.matchEntire(cleaned)?.let { return it.groupValues[1].trim().takeIf { q -> q.isNotEmpty() } }
        BARE_SEARCH_REGEX.matchEntire(cleaned)?.let { return it.groupValues[1].trim().takeIf { q -> q.isNotEmpty() } }
        return null
    }

    private fun doneJson(summary: String) =
        """{"actionType":"DONE","summary":${PlanJsonEncoder.escapeJsonString(summary)}}"""

    private fun unsupportedJson(reason: String) =
        """{"actionType":"UNSUPPORTED","reason":${PlanJsonEncoder.escapeJsonString(reason)}}"""

    companion object {
        private const val YOUTUBE_PACKAGE = "com.google.android.youtube"

        private val REPEATED_WS = Regex("""\s+""")
        private val TRAILING_PUNCT = Regex("""[.!?;,:]+$""")
        private val LEADING_ACTUALLY = Regex("""^actually\s*,?\s+""", RegexOption.IGNORE_CASE)
        private val LEADING_POLITE = Regex(
            """^(?:please|kindly|can you|could you|would you)(?:\s+please)?\s+""",
            RegexOption.IGNORE_CASE
        )
        private val COMPOUND_QUERY_REGEX = Regex(
            """^(?:open|launch)\s+.+?\s+and\s+search(?:\s+for)?\s+(.+)$""",
            RegexOption.IGNORE_CASE
        )
        private val OPEN_SEARCH_QUERY_REGEX = Regex(
            """^open\s+search\s+(?:for\s+)?(.+)$""",
            RegexOption.IGNORE_CASE
        )
        private val SEARCH_APP_FOR_REGEX = Regex(
            """^search\s+(?:(?:on|in)\s+)?.+?\s+for\s+(.+)$""",
            RegexOption.IGNORE_CASE
        )
        private val SEARCH_FOR_REGEX = Regex(
            """^search\s+for\s+(.+)$""",
            RegexOption.IGNORE_CASE
        )
        private val BARE_SEARCH_REGEX = Regex(
            """^search\s+(?:(?:on|in)\s+)?(.+)$""",
            RegexOption.IGNORE_CASE
        )
    }
}
