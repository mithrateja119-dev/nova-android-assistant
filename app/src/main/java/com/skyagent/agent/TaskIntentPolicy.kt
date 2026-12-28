package com.skyagent.agent

import com.skyagent.accessibility.ScreenState
import com.skyagent.accessibility.UiElement

/**
 * Authoritative task-level intent classification enforced in application logic
 * throughout the Cloud execution loop.
 */
enum class TaskIntentType {
    OPEN_APP,
    SEARCH,
    PLAY_VIDEO,
    SEARCH_AND_PLAY,
    FEEDBACK_COMPLAINT,
    OTHER
}

/**
 * Parsed intent policy derived verbatim from the user's initial request.
 * Never overwritten by planner output or screen content.
 */
data class TaskIntentEvaluation(
    val intentType: TaskIntentType,
    val query: String? = null,
    val allowsPlayback: Boolean = false,
    val targetAppId: String? = null,
    val feedbackResponse: String? = null
)

/**
 * Pure-Kotlin, deterministic task-intent classifier and playback authorization policy.
 *
 * Fail-closed rule: video playback is authorized ONLY when the user explicitly asks to
 * play/watch a video. Search-only and ambiguous requests NEVER authorize playback.
 */
object TaskIntentPolicy {

    const val YOUTUBE_PACKAGE = "com.google.android.youtube"

    private val TRAILING_PUNCT = Regex("""[.!?;,:]+$""")
    private val REPEATED_WS = Regex("""\s+""")
    private val LEADING_POLITE = Regex(
        """^(?:hey\s+nova[,\s]+)?(?:please|kindly|can you|could you|would you)(?:\s+please)?\s+""",
        RegexOption.IGNORE_CASE
    )

    // Corrective feedback / complaint about an immediately preceding automation run.
    private val COMPLAINT_PATTERNS = listOf(
        Regex("""\b(?:you|u)\s+(?:just\s+)?played\b""", RegexOption.IGNORE_CASE),
        Regex("""\bonly\s+asked\s+(?:you\s+)?to\s+search\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(?:said|asked)\s+(?:to\s+)?search[,\s]+not\s+play\b""", RegexOption.IGNORE_CASE),
        Regex("""\bdid\s*n['’]?t\s+(?:ask|tell|want)\s+(?:you\s+)?to\s+play\b""", RegexOption.IGNORE_CASE),
        Regex("""\bdo\s+not\s+play\b|\bdon['’]?t\s+play\b|\bnever\s+play\b""", RegexOption.IGNORE_CASE),
        Regex("""\bwhy\s+did\s+(?:you|u)\s+play\b""", RegexOption.IGNORE_CASE)
    )

    // Explicit playback authorization phrases (must clearly request watching/playing).
    private val EXPLICIT_PLAY_VERB = Regex(
        """\b(?:play|watch|start\s+playing|put\s+on)\b""",
        RegexOption.IGNORE_CASE
    )
    private val NEGATED_PLAY = Regex(
        """\b(?:don['’]?t|do\s+not|without|no|never|not)\s+(?:playing|play|watch|watching)\b""",
        RegexOption.IGNORE_CASE
    )

    // Search extraction grammars (order: most specific first).
    private val OPEN_YT_SEARCH_AND_PLAY = Regex(
        """^(?:open|launch)\s+youtube\s+and\s+search(?:\s+for)?\s+(.+?)\s+and\s+(?:play|watch)\b.*$""",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_AND_PLAY = Regex(
        """^(?:search|find)(?:\s+(?:on|in)?\s*youtube)?(?:\s+for)?\s+(.+?)\s+and\s+(?:play|watch)\b.*$""",
        RegexOption.IGNORE_CASE
    )
    private val PLAY_QUERY = Regex(
        """^(?:open\s+youtube\s+and\s+)?(?:play|watch)\s+(?:a|an|the\s+first|the\s+top|the|some)?\s*(?:suitable\s+)?(?:videos?\s+(?:about|of|on)\s+)?(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val OPEN_YT_AND_SEARCH = Regex(
        """^(?:open|launch)\s+youtube\s+and\s+(?:search|find)(?:\s+for)?(?:\s+videos?\s+(?:about|of|on))?\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val SEARCH_YT_FOR = Regex(
        """^(?:search|find)\s+(?:(?:on|in)\s+)?youtube(?:\s+for)?\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val FIND_VIDEOS = Regex(
        """^find\s+(?:some\s+)?videos?\s+(?:about|of|on|for)\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val SIMPLE_SEARCH = Regex(
        """^(?:open\s+)?search(?:\s+for)?\s+(.+)$""",
        RegexOption.IGNORE_CASE
    )
    private val OPEN_YT_ONLY = Regex(
        """^(?:open|launch)\s+youtube$""",
        RegexOption.IGNORE_CASE
    )

    fun evaluate(rawUtterance: String): TaskIntentEvaluation {
        val cleaned = rawUtterance
            .trim()
            .replace(REPEATED_WS, " ")
            .replace(TRAILING_PUNCT, "")
            .replaceFirst(LEADING_POLITE, "")
            .trim()

        if (cleaned.isEmpty()) {
            return TaskIntentEvaluation(TaskIntentType.OTHER, allowsPlayback = false)
        }

        // 1. Corrective feedback about unintended playback must NEVER launch new actions.
        if (COMPLAINT_PATTERNS.any { it.containsMatchIn(cleaned) }) {
            return TaskIntentEvaluation(
                intentType = TaskIntentType.FEEDBACK_COMPLAINT,
                allowsPlayback = false,
                feedbackResponse = "You're right. You asked me to search, not play a video. I should have stopped at the search results. Sorry about that."
            )
        }

        val hasExplicitPlay = EXPLICIT_PLAY_VERB.containsMatchIn(cleaned) && !NEGATED_PLAY.containsMatchIn(cleaned)

        // 2. Explicit search-and-play commands.
        if (hasExplicitPlay) {
            OPEN_YT_SEARCH_AND_PLAY.matchEntire(cleaned)?.let { m ->
                val q = cleanQuery(m.groupValues[1])
                return TaskIntentEvaluation(
                    intentType = TaskIntentType.SEARCH_AND_PLAY,
                    query = q,
                    allowsPlayback = true,
                    targetAppId = YOUTUBE_PACKAGE
                )
            }
            SEARCH_AND_PLAY.matchEntire(cleaned)?.let { m ->
                val q = cleanQuery(m.groupValues[1])
                return TaskIntentEvaluation(
                    intentType = TaskIntentType.SEARCH_AND_PLAY,
                    query = q,
                    allowsPlayback = true,
                    targetAppId = YOUTUBE_PACKAGE
                )
            }
            PLAY_QUERY.matchEntire(cleaned)?.let { m ->
                val q = cleanQuery(m.groupValues[1])
                return TaskIntentEvaluation(
                    intentType = TaskIntentType.PLAY_VIDEO,
                    query = q,
                    allowsPlayback = true,
                    targetAppId = YOUTUBE_PACKAGE
                )
            }
        }

        // 3. Search-only commands (NEVER authorize playback!).
        OPEN_YT_AND_SEARCH.matchEntire(cleaned)?.let { m ->
            return TaskIntentEvaluation(
                intentType = TaskIntentType.SEARCH,
                query = cleanQuery(m.groupValues[1]),
                allowsPlayback = false,
                targetAppId = YOUTUBE_PACKAGE
            )
        }
        SEARCH_YT_FOR.matchEntire(cleaned)?.let { m ->
            return TaskIntentEvaluation(
                intentType = TaskIntentType.SEARCH,
                query = cleanQuery(m.groupValues[1]),
                allowsPlayback = false,
                targetAppId = YOUTUBE_PACKAGE
            )
        }
        FIND_VIDEOS.matchEntire(cleaned)?.let { m ->
            return TaskIntentEvaluation(
                intentType = TaskIntentType.SEARCH,
                query = cleanQuery(m.groupValues[1]),
                allowsPlayback = false,
                targetAppId = YOUTUBE_PACKAGE
            )
        }
        SIMPLE_SEARCH.matchEntire(cleaned)?.let { m ->
            return TaskIntentEvaluation(
                intentType = TaskIntentType.SEARCH,
                query = cleanQuery(m.groupValues[1]),
                allowsPlayback = false,
                targetAppId = YOUTUBE_PACKAGE
            )
        }

        // 4. Open YouTube only.
        if (OPEN_YT_ONLY.matches(cleaned)) {
            return TaskIntentEvaluation(
                intentType = TaskIntentType.OPEN_APP,
                allowsPlayback = false,
                targetAppId = YOUTUBE_PACKAGE
            )
        }

        // 5. Default fail-closed: do NOT infer playback permission.
        return TaskIntentEvaluation(
            intentType = TaskIntentType.OTHER,
            allowsPlayback = hasExplicitPlay,
            targetAppId = null
        )
    }

    private fun cleanQuery(raw: String): String? = raw
        .trim()
        .replace(TRAILING_PUNCT, "")
        .replace(REPEATED_WS, " ")
        .removePrefix("\"")
        .removeSuffix("\"")
        .removePrefix("'")
        .removeSuffix("'")
        .replaceFirst(Regex("""^(?:without\s+playing.*|and\s+don['’]?t\s+play.*)$""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s+(?:without\s+playing.*|don['’]?t\s+play.*)$""", RegexOption.IGNORE_CASE), "")
        .trim()
        .takeIf { it.isNotEmpty() }
}

/**
 * Pure-Kotlin classifier for YouTube screen states and element roles.
 * Used by [AgentExecutionLoop] to:
 * - Recognize repeated identical searches already displayed on screen.
 * - Detect active video-player screens (normal or full-screen).
 * - Enforce playback prohibition in application logic (never relying on prompts alone).
 */
object YouTubeScreenInspector {

    const val YOUTUBE_PACKAGE = TaskIntentPolicy.YOUTUBE_PACKAGE

    private val SEARCH_RES_IDS = setOf(
        "menu_search",
        "search_query",
        "search_edit_text",
        "search_clear_button",
        "search_close_btn",
        "voice_search",
        "menu_item_view",
        "results_filter"
    )

    private val PLAYER_RES_IDS = setOf(
        "player_view",
        "player_control_play_pause_replay_button",
        "time_bar",
        "time_bar_current_time",
        "fullscreen_button",
        "player_collapse_button",
        "floaty_close_button",
        "watch_player"
    )

    fun isYouTubeForeground(screen: ScreenState): Boolean =
        screen.packageName == YOUTUBE_PACKAGE

    fun isSearchInputOpen(screen: ScreenState): Boolean =
        isYouTubeForeground(screen) &&
            screen.elements.any { it.editable && it.resourceId?.endsWith("search_edit_text") == true }

    fun displayedSearchQuery(screen: ScreenState): String? {
        if (!isYouTubeForeground(screen) || isSearchInputOpen(screen)) return null
        val queryEl = screen.elements.firstOrNull { it.resourceId?.endsWith("search_query") == true }
        return queryEl?.text?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun isVideoPlayerScreen(screen: ScreenState): Boolean {
        if (!isYouTubeForeground(screen)) return false
        val hasPlayerId = screen.elements.any { el ->
            val shortRes = el.resourceId?.substringAfterLast('/').orEmpty()
            shortRes in PLAYER_RES_IDS
        }
        if (hasPlayerId) return true
        val hasPlayerDesc = screen.elements.any { el ->
            val d = el.contentDescription?.trim()?.lowercase().orEmpty()
            d == "pause video" || d == "play video" || d == "minimize" || d == "enter fullscreen" || d == "exit fullscreen"
        }
        return hasPlayerDesc && displayedSearchQuery(screen) == null
    }

    fun isMatchingSearchResults(screen: ScreenState, requestedQuery: String?): Boolean {
        if (requestedQuery.isNullOrBlank()) return false
        if (!isYouTubeForeground(screen)) return false
        if (isSearchInputOpen(screen)) return false
        if (isVideoPlayerScreen(screen)) return false
        val displayed = displayedSearchQuery(screen) ?: return false
        return normalize(displayed) == normalize(requestedQuery)
    }

    /**
     * Describes the current screen succinctly for the Cloud next-action prompt.
     */
    fun describeScreenState(screen: ScreenState): String = when {
        !isYouTubeForeground(screen) -> "OTHER_APP(${screen.packageName})"
        isSearchInputOpen(screen) -> "YOUTUBE_SEARCH_INPUT"
        isVideoPlayerScreen(screen) -> "YOUTUBE_VIDEO_PLAYER"
        displayedSearchQuery(screen) != null -> "YOUTUBE_SEARCH_RESULTS(query='${displayedSearchQuery(screen)}')"
        else -> "YOUTUBE_HOME_OR_FEED"
    }

    /**
     * True when [element] is a safe search, clear, filter, or navigation control (NOT a video card).
     */
    fun isSafeNonPlaybackControl(element: UiElement): Boolean {
        val shortRes = element.resourceId?.substringAfterLast('/')?.lowercase().orEmpty()
        if (shortRes in SEARCH_RES_IDS) return true
        if (element.editable) return true
        val desc = element.contentDescription?.trim()?.lowercase().orEmpty()
        val label = element.text?.trim()?.lowercase().orEmpty()
        return desc == "search" ||
            desc == "navigate up" ||
            desc == "back" ||
            desc == "clear" ||
            desc == "clear query" ||
            desc == "close" ||
            desc == "minimize" ||
            desc == "exit fullscreen" ||
            label == "search" ||
            label == "back" ||
            label == "clear"
    }

    /**
     * True when tapping [element] on a YouTube screen would likely open/play a video result.
     * Used strictly as a fail-closed application-logic guard when `allowsPlayback == false`.
     */
    fun isLikelyVideoPlaybackTarget(screen: ScreenState, element: UiElement): Boolean {
        if (!isYouTubeForeground(screen)) return false
        if (isSafeNonPlaybackControl(element)) return false
        // Inside search results or home feed, non-search clickable elements (video cards, thumbnails,
        // Shorts, titles, playlists, or "go to video") must NOT be tapped when playback is prohibited.
        if (displayedSearchQuery(screen) != null) return true
        val combined = "${element.text.orEmpty()} ${element.contentDescription.orEmpty()}".lowercase()
        val shortRes = element.resourceId?.substringAfterLast('/')?.lowercase().orEmpty()
        return combined.contains("minutes") ||
            combined.contains("seconds") ||
            combined.contains("views") ||
            combined.contains("go to channel") ||
            combined.contains("play video") ||
            shortRes.contains("video") ||
            shortRes.contains("thumbnail") ||
            shortRes.contains("player")
    }

    private fun normalize(value: String): String = value
        .trim()
        .lowercase()
        .replace(Regex("""[.!?;,:]+$"""), "")
        .replace(Regex("""\s+"""), " ")
}
