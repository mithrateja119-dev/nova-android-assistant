package com.skyagent.agent

import com.skyagent.accessibility.ScreenState

/**
 * Immutable context passed to a [NextActionBackend] for proposing EXACTLY ONE next action.
 *
 * Privacy & integrity guarantees:
 * - [originalTranscript] is NEVER overwritten with an LLM interpretation.
 * - [screenState] is already pruned (sensitive values redacted by TreePruner).
 */
data class NextActionRequest(
    val requestId: String,
    val originalTranscript: String,
    val screenState: ScreenState,
    val actionsExecuted: Int,
    val maxActions: Int,
    val historySummary: List<String> = emptyList(),
    val lastActionOutcome: String? = null,
    val taskIntentLabel: String? = null,
    val playbackAllowed: Boolean = true,
    val screenHint: String? = null
)

/**
 * Closed set of validated single-step proposals returned by [NextActionParser].
 * Mirrors the existing closed [AgentAction] sealed class — never permits arbitrary commands.
 */
sealed class NextActionProposal {
    /**
     * One concrete [AgentAction] ready for SafetyGate + TargetVerifier + ActionExecutor.
     * [interpretedRequest] is strictly advisory metadata; original transcript stays untouched.
     */
    data class ProposeAction(
        val action: AgentAction,
        val interpretedRequest: String? = null
    ) : NextActionProposal()

    data class Done(
        val summary: String,
        val interpretedRequest: String? = null
    ) : NextActionProposal()

    data class AskUser(
        val question: String,
        val interpretedRequest: String? = null
    ) : NextActionProposal()

    data class Unsupported(
        val reason: String,
        val interpretedRequest: String? = null
    ) : NextActionProposal()
}

/**
 * Atomic result of parsing one proposed next-action JSON object.
 */
sealed class NextActionParseResult {
    data class Success(val proposal: NextActionProposal) : NextActionParseResult()
    data class Rejected(val code: String, val reason: String) : NextActionParseResult()
}

/**
 * Builds compact, privacy-safe prompts instructing an LLM to propose EXACTLY ONE next action.
 */
object NextActionPromptBuilder {

    val SYSTEM_PROMPT: String = """
        You control Nova on Android ONE action at a time.
        Return ONLY a single JSON object (no prose, no extra keys).

        Allowed action types:
        - {"actionType":"OPEN_APP","targetId":"com.google.android.youtube"}
        - {"actionType":"TAP","snapshotId":"<current snapshotId>","elementId":"<element id>"}
        - {"actionType":"TYPE_TEXT","snapshotId":"<current snapshotId>","elementId":"<element id>","text":"<text>"}
        - {"actionType":"SUBMIT_TEXT","snapshotId":"<current snapshotId>","elementId":"<element id>"}
        - {"actionType":"SCROLL","direction":"UP|DOWN|LEFT|RIGHT"}
        - {"actionType":"BACK"}
        - {"actionType":"DONE","summary":"<concise completion message>"}
        - {"actionType":"ASK_USER","question":"<concise clarification question>"}
        - {"actionType":"UNSUPPORTED","reason":"<why unsupported>"}

        Optional advisory field on any object: "interpretedRequest":"<likely intended phrase>"

        Rules:
        1. Propose EXACTLY ONE next action based on the current screen snapshot.
        2. Copy snapshotId and elementId EXACTLY from the provided snapshot.
        3. The original speech transcript may contain STT errors (e.g. "you too" -> YouTube, "piton" -> Python).
           Never overwrite the original transcript; optionally put your interpretation in "interpretedRequest".
        4. If the request is genuinely ambiguous (e.g. "play the best video"), return ASK_USER instead of guessing.
        5. Never include approval/cost/override/shell/code fields. Never invent unavailable actions.
        6. Never type into sensitive/password fields.
        7. Obey the authoritative Task intent & Playback allowed fields:
           - If Playback allowed is NO, stop at DONE as soon as the requested search results are visible. NEVER tap a video result to play it.
           - If YouTube is already foregrounded, do NOT call OPEN_APP on YouTube again.
           - If the screen is YOUTUBE_VIDEO_PLAYER and you need to search, tap a visible search control if present or return BACK to exit the player and obtain a fresh snapshot.
           - If the requested search query is already displayed in YOUTUBE_SEARCH_RESULTS, return DONE immediately.
    """.trimIndent()

    fun buildUserPrompt(request: NextActionRequest): String = buildString(1024) {
        append("Original speech transcript (preserve verbatim): ")
        append(request.originalTranscript)
        append('\n')
        request.taskIntentLabel?.let {
            append("Task intent: ").append(it).append('\n')
        }
        append("Playback allowed: ").append(if (request.playbackAllowed) "YES" else "NO (DO NOT play any video; stop at search results)").append('\n')
        request.screenHint?.let {
            append("Observed screen state: ").append(it).append('\n')
        }
        append("Action budget: ").append(request.actionsExecuted).append('/').append(request.maxActions).append('\n')
        request.lastActionOutcome?.let {
            append("Last action outcome: ").append(it).append('\n')
        }
        if (request.historySummary.isNotEmpty()) {
            append("Previous steps:\n")
            request.historySummary.takeLast(6).forEach { line ->
                append("- ").append(line).append('\n')
            }
        }
        append("Current screen snapshot:\n")
        append("snapshotId=").append(request.screenState.snapshotId)
        append(" package=").append(request.screenState.packageName).append('\n')
        append("Elements:\n")
        for (el in request.screenState.elements) {
            append("- id=").append(el.id)
            append(" clickable=").append(el.clickable)
            append(" editable=").append(el.editable)
            append(" focused=").append(el.focused)
            append(" sensitive=").append(el.sensitive)
            if (!el.sensitive) {
                el.text?.takeIf { it.isNotBlank() }?.let {
                    append(" text=").append(PlanJsonEncoder.escapeJsonString(it.take(80)))
                }
                el.contentDescription?.takeIf { it.isNotBlank() }?.let {
                    append(" desc=").append(PlanJsonEncoder.escapeJsonString(it.take(80)))
                }
            } else {
                append(" [REDACTED]")
            }
            el.resourceId?.takeIf { it.isNotBlank() }?.let {
                append(" resId=").append(it)
            }
            append('\n')
        }
    }
}

/**
 * Strict pure-Kotlin parser validating a single proposed next-action JSON object.
 * Rejects duplicate keys, unknown/forbidden fields (including self-approval flags),
 * oversized payloads, and invalid action schemas.
 */
class NextActionParser(
    private val maxPayloadBytes: Int = DEFAULT_MAX_PAYLOAD_BYTES
) {
    fun parse(json: String): NextActionParseResult {
        return try {
            parseInternal(json)
        } catch (e: IllegalArgumentException) {
            NextActionParseResult.Rejected(ERROR_MALFORMED_JSON, e.message ?: "Malformed JSON.")
        } catch (e: Exception) {
            NextActionParseResult.Rejected(
                ERROR_UNEXPECTED,
                "Unexpected parser error: ${e::class.java.simpleName}"
            )
        }
    }

    private fun parseInternal(json: String): NextActionParseResult {
        val bytes = json.toByteArray(Charsets.UTF_8).size
        if (bytes > maxPayloadBytes) {
            return NextActionParseResult.Rejected(
                ERROR_PAYLOAD_TOO_LARGE,
                "Next-action payload ($bytes bytes) exceeds limit ($maxPayloadBytes bytes)."
            )
        }
        if (json.isBlank()) {
            return NextActionParseResult.Rejected(ERROR_MALFORMED_JSON, "Payload is blank.")
        }
        val obj = StrictMiniJson.parse(json, maxDepth = 4) as? Map<*, *>
            ?: return NextActionParseResult.Rejected(ERROR_INVALID_TYPE, "Root JSON must be an object.")

        // Reject forbidden self-approval or arbitrary-execution keys upfront.
        for (rawKey in obj.keys) {
            val key = rawKey as? String
                ?: return NextActionParseResult.Rejected(ERROR_INVALID_TYPE, "Key must be string.")
            if (key in FORBIDDEN_KEYS) {
                return NextActionParseResult.Rejected(
                    ERROR_FORBIDDEN_FIELD,
                    "Forbidden field '$key' is not allowed in model action proposals."
                )
            }
        }

        val actionType = (obj["actionType"] as? String)?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return NextActionParseResult.Rejected(ERROR_MISSING_FIELD, "Missing required 'actionType'.")

        val interpreted = if (obj.containsKey(FIELD_INTERPRETED)) {
            val raw = obj[FIELD_INTERPRETED]
            if (raw != null && raw !is String) {
                return NextActionParseResult.Rejected(ERROR_INVALID_TYPE, "'$FIELD_INTERPRETED' must be string or null.")
            }
            (raw as? String)?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_INTERPRETED_LEN)
        } else {
            null
        }

        return when (actionType) {
            "OPEN_APP" -> {
                rejectUnknownKeys(obj, setOf("actionType", "targetId", FIELD_INTERPRETED))
                    ?.let { return it }
                val targetId = requireNonBlank(obj, "targetId", 256)
                    ?: return NextActionParseResult.Rejected(ERROR_MISSING_FIELD, "OPEN_APP requires non-blank 'targetId'.")
                NextActionParseResult.Success(
                    NextActionProposal.ProposeAction(AgentAction.OpenApp(targetId), interpreted)
                )
            }

            "TAP" -> {
                rejectUnknownKeys(obj, setOf("actionType", "snapshotId", "elementId", FIELD_INTERPRETED))
                    ?.let { return it }
                val snap = requireNonBlank(obj, "snapshotId", 64)
                    ?: return NextActionParseResult.Rejected(ERROR_MISSING_FIELD, "TAP requires non-blank 'snapshotId'.")
                val el = requireNonBlank(obj, "elementId", 64)
                    ?: return NextActionParseResult.Rejected(ERROR_MISSING_FIELD, "TAP requires non-blank 'elementId'.")
                NextActionParseResult.Success(
                    NextActionProposal.ProposeAction(AgentAction.Tap(snap, el), interpreted)
                )
            }

            "TYPE_TEXT" -> {
                rejectUnknownKeys(obj, setOf("actionType", "snapshotId", "elementId", "text", FIELD_INTERPRETED))
                    ?.let { return it }
                val snap = requireNonBlank(obj, "snapshotId", 64)
                    ?: return NextActionParseResult.Rejected(ERROR_MISSING_FIELD, "TYPE_TEXT requires non-blank 'snapshotId'.")
                val el = requireNonBlank(obj, "elementId", 64)
                    ?: return NextActionParseResult.Rejected(ERROR_MISSING_FIELD, "TYPE_TEXT requires non-blank 'elementId'.")
                val text = requireNonBlank(obj, "text", 500)
                    ?: return NextActionParseResult.Rejected(ERROR_MISSING_FIELD, "TYPE_TEXT requires non-blank 'text'.")
                NextActionParseResult.Success(
                    NextActionProposal.ProposeAction(AgentAction.TypeText(snap, el, text), interpreted)
                )
            }

            "SUBMIT_TEXT" -> {
                rejectUnknownKeys(obj, setOf("actionType", "snapshotId", "elementId", FIELD_INTERPRETED))
                    ?.let { return it }
                val snap = requireNonBlank(obj, "snapshotId", 64)
                    ?: return NextActionParseResult.Rejected(ERROR_MISSING_FIELD, "SUBMIT_TEXT requires non-blank 'snapshotId'.")
                val el = requireNonBlank(obj, "elementId", 64)
                    ?: return NextActionParseResult.Rejected(ERROR_MISSING_FIELD, "SUBMIT_TEXT requires non-blank 'elementId'.")
                NextActionParseResult.Success(
                    NextActionProposal.ProposeAction(AgentAction.SubmitText(snap, el), interpreted)
                )
            }

            "SCROLL" -> {
                rejectUnknownKeys(obj, setOf("actionType", "direction", FIELD_INTERPRETED))
                    ?.let { return it }
                val dirRaw = requireNonBlank(obj, "direction", 16)
                    ?: return NextActionParseResult.Rejected(ERROR_MISSING_FIELD, "SCROLL requires 'direction'.")
                val dir = ScrollDirection.entries.firstOrNull { it.name == dirRaw }
                    ?: return NextActionParseResult.Rejected(ERROR_INVALID_VALUE, "Invalid scroll direction '$dirRaw'.")
                NextActionParseResult.Success(
                    NextActionProposal.ProposeAction(AgentAction.Scroll(dir), interpreted)
                )
            }

            "BACK" -> {
                rejectUnknownKeys(obj, setOf("actionType", FIELD_INTERPRETED))
                    ?.let { return it }
                NextActionParseResult.Success(
                    NextActionProposal.ProposeAction(AgentAction.Back, interpreted)
                )
            }

            "DONE" -> {
                rejectUnknownKeys(obj, setOf("actionType", "summary", FIELD_INTERPRETED))
                    ?.let { return it }
                val summary = requireNonBlank(obj, "summary", 500)
                    ?: return NextActionParseResult.Rejected(ERROR_MISSING_FIELD, "DONE requires non-blank 'summary'.")
                NextActionParseResult.Success(NextActionProposal.Done(summary, interpreted))
            }

            "ASK_USER" -> {
                rejectUnknownKeys(obj, setOf("actionType", "question", FIELD_INTERPRETED))
                    ?.let { return it }
                val question = requireNonBlank(obj, "question", 400)
                    ?: return NextActionParseResult.Rejected(ERROR_MISSING_FIELD, "ASK_USER requires non-blank 'question'.")
                NextActionParseResult.Success(NextActionProposal.AskUser(question, interpreted))
            }

            "UNSUPPORTED" -> {
                rejectUnknownKeys(obj, setOf("actionType", "reason", FIELD_INTERPRETED))
                    ?.let { return it }
                val reason = requireNonBlank(obj, "reason", 400)
                    ?: return NextActionParseResult.Rejected(ERROR_MISSING_FIELD, "UNSUPPORTED requires non-blank 'reason'.")
                NextActionParseResult.Success(NextActionProposal.Unsupported(reason, interpreted))
            }

            else -> NextActionParseResult.Rejected(
                ERROR_UNKNOWN_ACTION,
                "Unsupported or unknown actionType '$actionType'."
            )
        }
    }

    private fun rejectUnknownKeys(obj: Map<*, *>, allowed: Set<String>): NextActionParseResult.Rejected? {
        for (rawKey in obj.keys) {
            val key = rawKey as String
            if (key !in allowed) {
                return NextActionParseResult.Rejected(
                    ERROR_UNKNOWN_FIELD,
                    "Unknown field '$key' is not allowed."
                )
            }
        }
        return null
    }

    private fun requireNonBlank(obj: Map<*, *>, key: String, maxLen: Int): String? {
        val value = obj[key] as? String ?: return null
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.length > maxLen) return null
        return trimmed
    }

    companion object {
        const val DEFAULT_MAX_PAYLOAD_BYTES = 8 * 1024
        const val FIELD_INTERPRETED = "interpretedRequest"
        private const val MAX_INTERPRETED_LEN = 300

        const val ERROR_PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE"
        const val ERROR_MALFORMED_JSON = "MALFORMED_JSON"
        const val ERROR_INVALID_TYPE = "INVALID_TYPE"
        const val ERROR_MISSING_FIELD = "MISSING_FIELD"
        const val ERROR_INVALID_VALUE = "INVALID_VALUE"
        const val ERROR_UNKNOWN_FIELD = "UNKNOWN_FIELD"
        const val ERROR_FORBIDDEN_FIELD = "FORBIDDEN_FIELD"
        const val ERROR_UNKNOWN_ACTION = "UNKNOWN_ACTION"
        const val ERROR_UNEXPECTED = "UNEXPECTED_ERROR"

        private val FORBIDDEN_KEYS = setOf(
            "approved",
            "selfApproved",
            "requiresConfirmation",
            "requiresUserConfirmation",
            "bypassSafetyGate",
            "estimatedActionCost",
            "estimatedStateChangingActions",
            "shellCommand",
            "executableCode",
            "arbitraryIntent"
        )
    }
}
