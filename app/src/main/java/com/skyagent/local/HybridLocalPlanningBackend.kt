package com.skyagent.local

import com.skyagent.agent.DeterministicPlanningBackend
import com.skyagent.agent.IntentCategory
import com.skyagent.agent.PlanningBackend
import com.skyagent.agent.PlanningRequest
import com.skyagent.agent.RawPlanResponse

/**
 * `BrainMode.LOCAL` [PlanningBackend] pairing [DeterministicPlanningBackend] with
 * availability-aware delegation for flexible natural-language commands.
 *
 * Design note:
 * - Deterministic commands (`Open YouTube.`, `Go back.`, `Open YouTube and search for <q>.`,
 *   contextual YouTube search) use [DeterministicPlanningBackend] immediately — Qwen is never loaded.
 * - Unmatched flexible requests are NOT prematurely killed as unsupported when Qwen is installed:
 *   they surface a clear status telling the user to run the live Observe-Plan-Execute loop where
 *   [HybridLocalNextActionBackend] invokes Qwen3 0.6B ONE action at a time against the live screen.
 *   (Never generates a blind 8-action static plan!)
 * - When Qwen is missing, returns a clear installation message while keeping deterministic commands working.
 */
class HybridLocalPlanningBackend(
    private val deterministicBackend: DeterministicPlanningBackend,
    private val localModelGateway: LocalInferenceGateway,
    private val isAppAuthorized: (String) -> Boolean = { it == YOUTUBE_PACKAGE },
    private val diagnosticLogger: (String) -> Unit = {}
) : PlanningBackend {

    override val backendId: String = BACKEND_ID

    override suspend fun plan(request: PlanningRequest): RawPlanResponse {
        val category = request.classification.category
        val targetHint = request.classification.targetAppHint

        // Explicit unauthorized foreground app target or explicit negation stays strictly rejected.
        if (request.classification.confidenceReason.contains("Negated", ignoreCase = true) ||
            (category in setOf(IntentCategory.SEARCH, IntentCategory.MULTI_STEP_TASK) &&
                !targetHint.isNullOrBlank() &&
                !isAppAuthorized(targetHint))
        ) {
            diagnosticLogger("[HybridPlan] FAST_PATH rejected intent=${category.name} target=${targetHint ?: "<null>"}")
            return deterministicBackend.plan(request)
        }

        // Fast-path deterministic categories stay on DeterministicPlanningBackend.
        if (category in setOf(
                IntentCategory.OPEN_APPLICATION,
                IntentCategory.APP_NAVIGATION,
                IntentCategory.SEARCH,
                IntentCategory.MULTI_STEP_TASK,
                IntentCategory.CLARIFICATION_REQUIRED
            )
        ) {
            val detResponse = deterministicBackend.plan(request)
            if (detResponse !is RawPlanResponse.Unsupported) {
                diagnosticLogger("[HybridPlan] FAST_PATH handled intent=${category.name}")
                return detResponse
            }
        }

        // Flexible natural language / imperfect STT / unmatched command -> check Qwen availability.
        val state = if (localModelGateway.currentState == LocalModelState.MODEL_READY) {
            LocalModelState.MODEL_READY
        } else {
            localModelGateway.refreshAvailability()
        }

        return when (state) {
            LocalModelState.MODEL_NOT_INSTALLED,
            LocalModelState.MODEL_DOWNLOADING -> {
                diagnosticLogger("[HybridPlan] Local model missing (state=${state.name})")
                RawPlanResponse.Unsupported(
                    reason = "Local language model (Qwen3 0.6B) is not installed. Download it in Local Model setup below, or use a supported deterministic command.",
                    backendId = backendId
                )
            }

            LocalModelState.MODEL_INSTALLED,
            LocalModelState.MODEL_INITIALIZING,
            LocalModelState.MODEL_READY -> {
                diagnosticLogger("[HybridPlan] Deferred flexible request to Qwen3 0.6B live loop (state=${state.name})")
                RawPlanResponse.ClarificationNeeded(
                    question = "Ready for local Qwen3 0.6B reasoning. Tap Run Live Loop while Nova is in the foreground to observe the screen and propose one action at a time.",
                    backendId = backendId
                )
            }

            LocalModelState.MODEL_ERROR -> {
                RawPlanResponse.BackendFailure(
                    errorCode = LiteRtNextActionBackend.ERROR_MODEL_INIT_FAILED,
                    message = "Local language model (Qwen3 0.6B) is in an error state. Retry loading or reinstall in Local Model setup.",
                    backendId = backendId
                )
            }
        }
    }

    companion object {
        const val BACKEND_ID = "hybrid-local-planner"
        private const val YOUTUBE_PACKAGE = "com.google.android.youtube"
    }
}
