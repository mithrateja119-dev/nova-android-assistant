package com.skyagent.agent

import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicLong

/**
 * Associates a [RawPlanResponse] with the exact immutable [PlanningRequest] metadata
 * (`requestId`, `turnGeneration`) so a future AgentCoordinator can reject stale results.
 */
data class PlanningOutcome(
    val request: PlanningRequest,
    val response: RawPlanResponse
)

/**
 * Coordinates request construction, pre-backend routing, and exception isolation
 * for Nova's provider-independent planning layer.
 *
 * Responsibilities:
 * - Construct and validate an immutable [PlanningRequest].
 * - Short-circuit [IntentCategory.UNSUPPORTED_REQUEST] without calling the backend.
 * - Short-circuit [IntentCategory.CLARIFICATION_REQUIRED] without calling the backend,
 *   producing a concise question grounded solely in the supplied classification.
 * - Delegate supported categories (`OPEN_APPLICATION`, `APP_NAVIGATION`, `SEARCH`,
 *   `MULTI_STEP_TASK`, `GENERAL_QUESTION`) to the injected [PlanningBackend].
 * - Catch unexpected backend exceptions (preserving coroutine cancellation) and convert
 *   them into [RawPlanResponse.BackendFailure].
 *
 * Non-responsibilities:
 * - Does NOT classify utterances (expects an [IntentClassification] from IntentRouter).
 * - Does NOT parse candidate JSON (handled by ActionParser in Chunk 3.4).
 * - Does NOT authorize app execution (handled by SafetyGate in Chunk 3.4).
 */
class ActionPlanner(
    private val backend: PlanningBackend,
    private val requestIdProvider: () -> String = { "plan-req-${defaultRequestCounter.incrementAndGet()}" },
    private val delegateUnsupportedToBackend: () -> Boolean = { false }
) {
    /**
     * Builds a [PlanningRequest], applies routing rules, and returns the [RawPlanResponse].
     *
     * @throws IllegalArgumentException if [utterance] is blank, [turnGeneration] is negative,
     *         or [requestIdProvider] supplies a blank identifier.
     */
    suspend fun plan(
        utterance: String,
        classification: IntentClassification,
        context: PlanningContext,
        turnGeneration: Long
    ): RawPlanResponse = planWithMetadata(
        utterance = utterance,
        classification = classification,
        context = context,
        turnGeneration = turnGeneration
    ).response

    /**
     * Same as [plan], while retaining the generated [PlanningRequest] (including `requestId`
     * and `turnGeneration`) alongside the resulting [RawPlanResponse].
     */
    suspend fun planWithMetadata(
        utterance: String,
        classification: IntentClassification,
        context: PlanningContext,
        turnGeneration: Long
    ): PlanningOutcome {
        val request = PlanningRequest(
            requestId = requestIdProvider(),
            turnGeneration = turnGeneration,
            utterance = utterance.trim(),
            classification = classification,
            context = context
        )

        val response = when (classification.category) {
            IntentCategory.UNSUPPORTED_REQUEST ->
                if (delegateUnsupportedToBackend()) {
                    delegateToBackend(request)
                } else {
                    RawPlanResponse.Unsupported(
                        reason = classification.confidenceReason,
                        backendId = PLANNER_ROUTER_ID
                    )
                }

            IntentCategory.CLARIFICATION_REQUIRED -> RawPlanResponse.ClarificationNeeded(
                question = buildClarificationQuestion(classification),
                backendId = PLANNER_ROUTER_ID
            )

            IntentCategory.OPEN_APPLICATION,
            IntentCategory.APP_NAVIGATION,
            IntentCategory.SEARCH,
            IntentCategory.MULTI_STEP_TASK,
            IntentCategory.GENERAL_QUESTION -> delegateToBackend(request)
        }

        return PlanningOutcome(request = request, response = response)
    }

    private suspend fun delegateToBackend(request: PlanningRequest): RawPlanResponse {
        return try {
            backend.plan(request)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val detail = t.message?.takeIf { it.isNotBlank() } ?: t::class.java.simpleName
            RawPlanResponse.BackendFailure(
                errorCode = ERROR_BACKEND_EXCEPTION,
                message = "Planning backend '${backend.backendId}' threw an unexpected error: $detail",
                backendId = backend.backendId
            )
        }
    }

    private fun buildClarificationQuestion(classification: IntentClassification): String {
        val reason = classification.confidenceReason.lowercase()
        val hasAppHint = !classification.targetAppHint.isNullOrBlank()
        return when {
            reason.contains("blank") ->
                "What would you like me to do?"
            reason.contains("multiple applications") ->
                "Which single application should I use?"
            reason.contains("contradictory") || reason.contains("conflicting") ->
                "Your request contains conflicting actions. Which single action should I perform?"
            reason.contains("missing both target application and query") ->
                "Which application should I search, and what should I search for?"
            reason.contains("without specifying a target application") ->
                "Which application would you like me to search in?"
            reason.contains("missing a search query") || reason.contains("missing a query") -> {
                val appHint = classification.targetAppHint
                if (!appHint.isNullOrBlank()) {
                    val friendly = friendlyAppName(appHint)
                    "What would you like me to search for on $friendly?"
                } else {
                    "What would you like me to search for, and in which application?"
                }
            }
            reason.contains("missing the target application name") ->
                "Which application would you like me to open?"
            else ->
                "Could you clarify what you would like me to do?"
        }
    }

    private fun friendlyAppName(appId: String): String = when (appId) {
        "com.google.android.youtube" -> "YouTube"
        else -> appId.substringAfterLast('.')
    }

    companion object {
        const val PLANNER_ROUTER_ID = "action-planner"
        const val ERROR_BACKEND_EXCEPTION = "BACKEND_EXCEPTION"

        private val defaultRequestCounter = AtomicLong(0L)
    }
}
