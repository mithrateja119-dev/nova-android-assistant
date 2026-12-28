package com.skyagent.agent

import com.skyagent.accessibility.ObservedAppContext
import com.skyagent.accessibility.ObservedAppTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

/**
 * Immutable read-only preview of the latest coordinated planning outcome.
 * Intended strictly for inspection / confirmation UI — never triggers execution.
 */
data class AgentPlanPreview(
    val acceptedTranscript: String? = null,
    val transcriptSource: TranscriptSource? = null,
    val intent: IntentCategory? = null,
    val routingTier: RoutingTier? = null,
    val backendId: String? = null,
    val requestId: String? = null,
    val turnGeneration: Long = 0L,
    val plan: TaskPlan? = null,
    val safetyOutcome: String? = null,
    val coordinatorState: String = "IDLE",
    val clarificationQuestion: String? = null,
    val rejectionOrErrorMessage: String? = null
)

/**
 * Structured outcome returned by [AgentCoordinator].
 *
 * Security boundary:
 * - [PlanReady] means the plan has been parsed and safety-approved.
 * - It does NOT mean any Android accessibility action has been executed.
 * - Never wraps or exposes an unvalidated [RawPlanResponse].
 */
sealed class CoordinatorResult {
    data class PlanReady(
        val plan: TaskPlan,
        val turnGeneration: Long,
        val requestId: String,
        val backendId: String
    ) : CoordinatorResult()

    data class NeedsClarification(
        val question: String,
        val turnGeneration: Long
    ) : CoordinatorResult()

    data class NeedsConfirmation(
        val plan: TaskPlan,
        val turnGeneration: Long,
        val planId: String,
        val reason: String
    ) : CoordinatorResult()

    data class Rejected(
        val code: String,
        val reason: String
    ) : CoordinatorResult()

    data class Failed(
        val code: String,
        val message: String
    ) : CoordinatorResult()

    data class Cancelled(
        val turnGeneration: Long? = null
    ) : CoordinatorResult()

    data class Busy(
        val reason: String
    ) : CoordinatorResult()
}

/**
 * Pure-Kotlin orchestrator connecting Nova's complete Agent Intelligence pipeline:
 *
 * Accepted Transcript -> [AgentSession] -> [IntentRouter] -> [ActionPlanner] ->
 * [ActionParser] -> [SafetyGate] -> [AgentSession] transition -> [CoordinatorResult].
 *
 * Invariants:
 * - Contains NO Android dependencies, NO `GlobalScope`, and NO accessibility execution.
 * - Accepts ONLY already-accepted user transcripts (never partial/cancelled/discarded text).
 * - Enforces single-turn serialization via [Mutex].
 * - Verifies `session.isCurrentGeneration(generation)` after every async/pipeline boundary
 *   so cancelled or superseded turns can never overwrite newer state.
 * - Fails closed on unexpected planner, parser, or safety-gate errors.
 */
class AgentCoordinator(
    private val session: AgentSession,
    private val intentRouter: IntentRouter,
    private val actionPlanner: ActionPlanner,
    private val actionParser: ActionParser,
    private val safetyGate: SafetyGate,
    private val observedAppContextProvider: () -> ObservedAppContext? = { null },
    private val foregroundPackageProvider: () -> String? = { null },
    private val diagnosticLogger: (String) -> Unit = {}
) {
    private val turnMutex = Mutex()

    @Volatile
    private var activeTurnJob: Job? = null

    /**
     * Tracks the last target app ID approved by [SafetyGate].
     * Strictly separated from observed foreground app context ([ObservedAppContext]):
     * this field must NEVER be used as a substitute for the app the user actually visited.
     */
    @Volatile
    var lastValidatedTargetAppId: String? = null
        private set

    private val _preview = MutableStateFlow(AgentPlanPreview())
    val preview: StateFlow<AgentPlanPreview> = _preview.asStateFlow()

    val sessionSnapshot: StateFlow<AgentSessionSnapshot>
        get() = session.snapshot

    suspend fun submitAcceptedTranscript(
        transcript: String,
        source: TranscriptSource,
        timestampMs: Long = System.currentTimeMillis()
    ): CoordinatorResult {
        val trimmed = transcript.trim()
        if (trimmed.isEmpty()) {
            return CoordinatorResult.Rejected(
                code = ERROR_BLANK_TRANSCRIPT,
                reason = "Accepted transcript must not be blank."
            )
        }

        if (!turnMutex.tryLock()) {
            return CoordinatorResult.Busy(
                reason = "Another planning turn is already in progress."
            )
        }

        val currentJob = coroutineContext[Job]
        activeTurnJob = currentJob
        try {
            val generationResult = session.beginPlanningTurn()
            if (generationResult.isFailure) {
                return CoordinatorResult.Busy(
                    reason = generationResult.exceptionOrNull()?.message
                        ?: "Session cannot begin a new planning turn right now."
                )
            }
            val generation = generationResult.getOrThrow()

            session.recordAcceptedUserTranscript(
                text = trimmed,
                source = source,
                timestampMs = timestampMs
            )

            // Context allowedApps is informational only; SafetyGate independently queries AllowedAppCatalog.
            val activePkg = foregroundPackageProvider()
            val observedContext = observedAppContextProvider()
            val resolvedContextApp = resolveContextForegroundPackage(activePkg, observedContext)
            val normalizedTranscript = trimmed.lowercase().replace(Regex("""\s+"""), " ")
            diagnosticLogger(
                "[LocalTrace] original='$trimmed' normalized='$normalizedTranscript' " +
                    "activePackage=${activePkg ?: "<null>"} " +
                    "observedApp=${observedContext?.packageName ?: "<null>"} " +
                    "observedSource=${observedContext?.source ?: "<null>"} " +
                    "retained=${observedContext?.retainedThroughTransient ?: false} " +
                    "lastValidatedTarget=${lastValidatedTargetAppId ?: "<null>"} " +
                    "contextForeground=${resolvedContextApp ?: "<null>"}"
            )
            val context = session.buildPlanningContext(
                allowedApps = emptySet(),
                foregroundPackage = resolvedContextApp
            )
            val classification = intentRouter.classify(trimmed, context)
            diagnosticLogger(
                "[Intent] category=${classification.category.name} tier=${classification.routingTier.name} " +
                    "targetAppHint=${classification.targetAppHint ?: "<null>"} reason='${classification.confidenceReason}'"
            )

            _preview.value = AgentPlanPreview(
                acceptedTranscript = trimmed,
                transcriptSource = source,
                intent = classification.category,
                routingTier = classification.routingTier,
                turnGeneration = generation,
                coordinatorState = "PLANNING"
            )

            if (!session.isCurrentGeneration(generation)) {
                return CoordinatorResult.Cancelled(generation)
            }

            val outcome = try {
                actionPlanner.planWithMetadata(
                    utterance = trimmed,
                    classification = classification,
                    context = context,
                    turnGeneration = generation
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                val detail = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
                val transitioned = session.markError(generation, "Planning failed: $detail").isSuccess
                if (!transitioned) return CoordinatorResult.Cancelled(generation)
                _preview.value = _preview.value.copy(
                    coordinatorState = "FAILED",
                    rejectionOrErrorMessage = "Planning failed: $detail"
                )
                return CoordinatorResult.Failed(ERROR_PLANNER_EXCEPTION, "Planning failed: $detail")
            }

            // Stale-result check immediately after async planning boundary.
            if (!session.isCurrentGeneration(generation)) {
                return CoordinatorResult.Cancelled(generation)
            }

            val response = outcome.response
            val requestId = outcome.request.requestId

            return when (response) {
                is RawPlanResponse.ClarificationNeeded -> {
                    val transitioned = session.awaitClarification(generation, response.question).isSuccess
                    if (!transitioned) return CoordinatorResult.Cancelled(generation)
                    session.addAssistantMessage(response.question, timestampMs)
                    _preview.value = _preview.value.copy(
                        backendId = response.backendId,
                        requestId = requestId,
                        coordinatorState = "AWAITING_CLARIFICATION",
                        clarificationQuestion = response.question,
                        rejectionOrErrorMessage = null
                    )
                    CoordinatorResult.NeedsClarification(
                        question = response.question,
                        turnGeneration = generation
                    )
                }

                is RawPlanResponse.Unsupported -> {
                    val transitioned = session.markRejected(generation, response.reason).isSuccess
                    if (!transitioned) return CoordinatorResult.Cancelled(generation)
                    _preview.value = _preview.value.copy(
                        backendId = response.backendId,
                        requestId = requestId,
                        safetyOutcome = "REJECT",
                        coordinatorState = "REJECTED",
                        rejectionOrErrorMessage = response.reason
                    )
                    CoordinatorResult.Rejected(
                        code = ERROR_UNSUPPORTED,
                        reason = response.reason
                    )
                }

                is RawPlanResponse.BackendFailure -> {
                    val transitioned = session.markError(generation, response.message).isSuccess
                    if (!transitioned) return CoordinatorResult.Cancelled(generation)
                    _preview.value = _preview.value.copy(
                        backendId = response.backendId,
                        requestId = requestId,
                        coordinatorState = "FAILED",
                        rejectionOrErrorMessage = response.message
                    )
                    CoordinatorResult.Failed(
                        code = response.errorCode,
                        message = response.message
                    )
                }

                is RawPlanResponse.StructuredJson -> handleStructuredJson(
                    json = response.json,
                    backendId = response.backendId,
                    requestId = requestId,
                    generation = generation
                )
            }
        } finally {
            if (activeTurnJob === currentJob) {
                activeTurnJob = null
            }
            turnMutex.unlock()
        }
    }

    private fun handleStructuredJson(
        json: String,
        backendId: String,
        requestId: String,
        generation: Long
    ): CoordinatorResult {
        val parseResult = try {
            actionParser.parse(json)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val detail = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
            PlanParseResult.Rejected(
                code = ActionParser.ERROR_UNEXPECTED_FAILURE,
                reason = "Parser failed unexpectedly: $detail"
            )
        }

        if (!session.isCurrentGeneration(generation)) {
            return CoordinatorResult.Cancelled(generation)
        }

        if (parseResult is PlanParseResult.Rejected) {
            diagnosticLogger("[Parser] REJECTED [${parseResult.code}]: ${parseResult.reason}")
            val transitioned = session.markRejected(generation, parseResult.reason).isSuccess
            if (!transitioned) return CoordinatorResult.Cancelled(generation)
            _preview.value = _preview.value.copy(
                backendId = backendId,
                requestId = requestId,
                safetyOutcome = "REJECT",
                coordinatorState = "REJECTED",
                rejectionOrErrorMessage = "[${parseResult.code}] ${parseResult.reason}"
            )
            return CoordinatorResult.Rejected(
                code = parseResult.code,
                reason = parseResult.reason
            )
        }

        val plan = (parseResult as PlanParseResult.Success).plan

        val decision = try {
            safetyGate.evaluate(plan)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val detail = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
            SafetyDecision.Reject(
                code = SafetyGate.ERROR_POLICY_FAILURE,
                reason = "SafetyGate failed closed: $detail"
            )
        }

        // Stale-result check immediately before final session transition.
        if (!session.isCurrentGeneration(generation)) {
            return CoordinatorResult.Cancelled(generation)
        }

        return when (decision) {
            is SafetyDecision.Allow -> {
                val transitioned = session.markPlanReady(generation, decision.plan).isSuccess
                if (!transitioned) return CoordinatorResult.Cancelled(generation)
                decision.plan.targetAppId?.takeIf { it.isNotBlank() }?.let { appId ->
                    lastValidatedTargetAppId = appId
                }
                diagnosticLogger(
                    "[Backend] backendId=$backendId requestId=$requestId decision=ALLOW targetAppId=${decision.plan.targetAppId ?: "<null>"}"
                )
                _preview.value = _preview.value.copy(
                    backendId = backendId,
                    requestId = requestId,
                    plan = decision.plan,
                    safetyOutcome = "ALLOW",
                    coordinatorState = "PLAN_READY",
                    clarificationQuestion = null,
                    rejectionOrErrorMessage = null
                )
                CoordinatorResult.PlanReady(
                    plan = decision.plan,
                    turnGeneration = generation,
                    requestId = requestId,
                    backendId = backendId
                )
            }

            is SafetyDecision.RequireConfirmation -> {
                val transitioned = session.awaitPlanConfirmation(generation, decision.plan).isSuccess
                if (!transitioned) return CoordinatorResult.Cancelled(generation)
                _preview.value = _preview.value.copy(
                    backendId = backendId,
                    requestId = requestId,
                    plan = decision.plan,
                    safetyOutcome = "REQUIRE_CONFIRMATION",
                    coordinatorState = "AWAITING_CONFIRMATION",
                    clarificationQuestion = null,
                    rejectionOrErrorMessage = decision.reason
                )
                CoordinatorResult.NeedsConfirmation(
                    plan = decision.plan,
                    turnGeneration = generation,
                    planId = decision.plan.planId,
                    reason = decision.reason
                )
            }

            is SafetyDecision.Reject -> {
                diagnosticLogger("[Safety] REJECTED [${decision.code}]: ${decision.reason}")
                val transitioned = session.markRejected(generation, decision.reason).isSuccess
                if (!transitioned) return CoordinatorResult.Cancelled(generation)
                _preview.value = _preview.value.copy(
                    backendId = backendId,
                    requestId = requestId,
                    plan = plan,
                    safetyOutcome = "REJECT",
                    coordinatorState = "REJECTED",
                    clarificationQuestion = null,
                    rejectionOrErrorMessage = "[${decision.code}] ${decision.reason}"
                )
                CoordinatorResult.Rejected(
                    code = decision.code,
                    reason = decision.reason
                )
            }
        }
    }

    /**
     * Invalidates the active session generation and cancels any in-flight planning coroutine.
     */
    fun cancelCurrentTurn() {
        val invalidatedGeneration = session.cancelActiveTurn()
        val jobToCancel = activeTurnJob
        activeTurnJob = null
        _preview.value = AgentPlanPreview(
            turnGeneration = invalidatedGeneration,
            coordinatorState = "CANCELLED",
            rejectionOrErrorMessage = "Turn cancelled."
        )
        jobToCancel?.cancel()
    }

    /**
     * Explicitly confirms a pending plan only when both [expectedGeneration] and
     * [expectedPlanId] match the current pending plan. Does NOT execute any action.
     */
    suspend fun confirmPendingPlan(
        expectedGeneration: Long,
        expectedPlanId: String
    ): CoordinatorResult {
        val result = session.confirmPendingPlan(expectedGeneration, expectedPlanId)
        if (result.isFailure) {
            return CoordinatorResult.Rejected(
                code = ERROR_STALE_CONFIRMATION,
                reason = result.exceptionOrNull()?.message ?: "Stale or invalid confirmation."
            )
        }
        val plan = result.getOrThrow()
        val currentPreview = _preview.value
        _preview.value = currentPreview.copy(
            plan = plan,
            safetyOutcome = "ALLOW",
            coordinatorState = "PLAN_READY",
            rejectionOrErrorMessage = null
        )
        return CoordinatorResult.PlanReady(
            plan = plan,
            turnGeneration = expectedGeneration,
            requestId = currentPreview.requestId.orEmpty(),
            backendId = currentPreview.backendId.orEmpty()
        )
    }

    /**
     * Explicitly rejects a pending plan only when both [expectedGeneration] and
     * [expectedPlanId] match the current pending plan.
     */
    suspend fun rejectPendingPlan(
        expectedGeneration: Long,
        expectedPlanId: String,
        reason: String = "Plan rejected by user."
    ): CoordinatorResult {
        val result = session.rejectPendingPlan(expectedGeneration, expectedPlanId, reason)
        if (result.isFailure) {
            return CoordinatorResult.Rejected(
                code = ERROR_STALE_CONFIRMATION,
                reason = result.exceptionOrNull()?.message ?: "Stale or invalid rejection."
            )
        }
        _preview.value = _preview.value.copy(
            plan = null,
            safetyOutcome = "REJECT",
            coordinatorState = "REJECTED",
            rejectionOrErrorMessage = reason.ifBlank { "Plan rejected by user." }
        )
        return CoordinatorResult.Rejected(
            code = ERROR_PLAN_REJECTED,
            reason = reason.ifBlank { "Plan rejected by user." }
        )
    }

    /**
     * Resolves foreground app context truthfully from the actual observed external app:
     * - If a real non-transient external app is currently active, use it verbatim.
     * - Otherwise (null, Nova itself `com.skyagent`, or transient `com.android.systemui`
     *   overlays), use the most recently observed genuine external app ([ObservedAppContext]).
     * - Never falls back to [lastValidatedTargetAppId] or any previously authorized plan target.
     */
    private fun resolveContextForegroundPackage(
        activePackage: String?,
        observedContext: ObservedAppContext?
    ): String? {
        val pkg = activePackage?.trim()?.takeIf { it.isNotEmpty() }
        if (pkg != null && pkg !in ObservedAppTracker.DEFAULT_TRANSIENT_PACKAGES) {
            return pkg
        }
        return observedContext?.packageName?.trim()?.takeIf { it.isNotEmpty() }
    }

    companion object {
        const val ERROR_BLANK_TRANSCRIPT = "BLANK_TRANSCRIPT"
        const val ERROR_UNSUPPORTED = "UNSUPPORTED"
        const val ERROR_PLANNER_EXCEPTION = "PLANNER_EXCEPTION"
        const val ERROR_STALE_CONFIRMATION = "STALE_CONFIRMATION"
        const val ERROR_PLAN_REJECTED = "PLAN_REJECTED"
    }
}
