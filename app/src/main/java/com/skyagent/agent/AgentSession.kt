package com.skyagent.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure Kotlin, in-memory manager for a single assistant conversation session.
 *
 * Responsibilities:
 * - Track bounded chronological conversation history (default: 20 stored, 6 for planning context).
 * - Record already accepted user transcripts (with explicit [TranscriptSource]), assistant replies,
 *   and system status entries.
 * - Enforce explicit, invariant-preserving state transitions.
 * - Retain pending clarification questions, pending plans awaiting confirmation, and ready plans.
 * - Maintain a monotonically increasing turn-generation identifier so a future AgentCoordinator
 *   can reject stale results from cancelled or superseded turns.
 *
 * Intentionally contains NO Android dependencies, NO persistence, NO coroutine Job management,
 * NO planning logic, and NO accessibility execution.
 */
class AgentSession(
    val sessionId: String = "agent-session-${sessionCounter.incrementAndGet()}",
    private val maxHistorySize: Int = DEFAULT_MAX_HISTORY_SIZE,
    private val defaultContextWindowSize: Int = DEFAULT_CONTEXT_WINDOW_SIZE,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank." }
        require(maxHistorySize > 0) { "maxHistorySize must be greater than 0." }
        require(defaultContextWindowSize > 0) { "defaultContextWindowSize must be greater than 0." }
    }

    private val lock = Any()
    private val historyBuffer = ArrayDeque<ConversationTurn>()
    private var turnCounter = 0L
    private var turnGeneration = 0L

    private val _snapshot = MutableStateFlow(
        AgentSessionSnapshot(
            sessionId = sessionId,
            state = AgentSessionState.IDLE,
            turnGeneration = 0L
        )
    )
    val snapshot: StateFlow<AgentSessionSnapshot> = _snapshot.asStateFlow()

    /**
     * Records an already accepted user transcript (e.g., from VoiceSessionManager's accepted
     * handoff or explicit text entry). Blank text is rejected.
     *
     * The caller is responsible for ensuring unconfirmed or partial voice transcripts are never
     * passed to this method.
     */
    fun recordAcceptedUserTranscript(
        text: String,
        source: TranscriptSource,
        timestampMs: Long = clockMs()
    ): Result<ConversationTurn> = synchronized(lock) {
        if (text.isBlank()) {
            return Result.failure(IllegalArgumentException("Accepted user transcript must not be blank."))
        }
        val turn = appendTurnLocked(
            role = MessageRole.USER,
            text = text,
            timestampMs = timestampMs,
            source = source
        )
        Result.success(turn)
    }

    /**
     * Records an assistant message without assigning a user transcript source.
     */
    fun addAssistantMessage(
        text: String,
        timestampMs: Long = clockMs()
    ): Result<ConversationTurn> = synchronized(lock) {
        if (text.isBlank()) {
            return Result.failure(IllegalArgumentException("Assistant message must not be blank."))
        }
        val turn = appendTurnLocked(
            role = MessageRole.ASSISTANT,
            text = text,
            timestampMs = timestampMs,
            source = null
        )
        Result.success(turn)
    }

    /**
     * Records a system-status entry without assigning a user transcript source.
     */
    fun addSystemStatusMessage(
        text: String,
        timestampMs: Long = clockMs()
    ): Result<ConversationTurn> = synchronized(lock) {
        if (text.isBlank()) {
            return Result.failure(IllegalArgumentException("System status message must not be blank."))
        }
        val turn = appendTurnLocked(
            role = MessageRole.SYSTEM_STATUS,
            text = text,
            timestampMs = timestampMs,
            source = null
        )
        Result.success(turn)
    }

    /**
     * Returns a bounded, chronologically ordered [PlanningContext] containing up to
     * [maxTurns] of the most recent conversation turns.
     */
    fun buildPlanningContext(
        allowedApps: Set<String> = emptySet(),
        maxTurns: Int = defaultContextWindowSize,
        foregroundPackage: String? = null
    ): PlanningContext = synchronized(lock) {
        val count = maxTurns.coerceAtLeast(0).coerceAtMost(historyBuffer.size)
        val recent = if (count == 0) {
            emptyList()
        } else {
            historyBuffer.toList().takeLast(count)
        }
        PlanningContext(
            sessionId = sessionId,
            recentTurns = recent,
            allowedApps = allowedApps,
            foregroundPackage = foregroundPackage?.takeIf { it.isNotBlank() }
        )
    }

    /**
     * Returns true only when [generation] matches the currently active turn generation.
     */
    fun isCurrentGeneration(generation: Long): Boolean = synchronized(lock) {
        generation == turnGeneration
    }

    /**
     * Begins a new planning turn, assigning a fresh monotonically increasing generation ID
     * and clearing any obsolete clarification question, pending plan, or previous ready plan.
     *
     * Fails safely if a planning turn is already active or awaiting plan confirmation.
     */
    fun beginPlanningTurn(): Result<Long> = synchronized(lock) {
        val currentState = _snapshot.value.state
        if (currentState == AgentSessionState.PLANNING ||
            currentState == AgentSessionState.AWAITING_PLAN_CONFIRMATION
        ) {
            return Result.failure(
                IllegalStateException("Cannot begin a new planning turn while state is $currentState.")
            )
        }

        val newGeneration = ++turnGeneration
        publishSnapshotLocked(
            state = AgentSessionState.PLANNING,
            pendingClarificationQuestion = null,
            pendingPlan = null,
            currentPlan = null,
            statusMessage = null
        )
        Result.success(newGeneration)
    }

    /**
     * Transitions the active planning turn to [AgentSessionState.AWAITING_CLARIFICATION].
     */
    fun awaitClarification(generation: Long, question: String): Result<Unit> = synchronized(lock) {
        if (!isCurrentPlanningGenerationLocked(generation)) {
            return Result.failure(staleOrInvalidStateError("awaitClarification", generation))
        }
        if (question.isBlank()) {
            return Result.failure(IllegalArgumentException("Clarification question must not be blank."))
        }
        publishSnapshotLocked(
            state = AgentSessionState.AWAITING_CLARIFICATION,
            pendingClarificationQuestion = question,
            pendingPlan = null,
            currentPlan = null,
            statusMessage = null
        )
        Result.success(Unit)
    }

    /**
     * Transitions the active planning turn to [AgentSessionState.AWAITING_PLAN_CONFIRMATION].
     */
    fun awaitPlanConfirmation(generation: Long, plan: TaskPlan): Result<Unit> = synchronized(lock) {
        if (!isCurrentPlanningGenerationLocked(generation)) {
            return Result.failure(staleOrInvalidStateError("awaitPlanConfirmation", generation))
        }
        publishSnapshotLocked(
            state = AgentSessionState.AWAITING_PLAN_CONFIRMATION,
            pendingClarificationQuestion = null,
            pendingPlan = plan,
            currentPlan = null,
            statusMessage = null
        )
        Result.success(Unit)
    }

    /**
     * Marks a validated [plan] as ready for the next phase (Chunk 4 execution).
     */
    fun markPlanReady(generation: Long, plan: TaskPlan): Result<Unit> = synchronized(lock) {
        if (!isCurrentPlanningGenerationLocked(generation)) {
            return Result.failure(staleOrInvalidStateError("markPlanReady", generation))
        }
        publishSnapshotLocked(
            state = AgentSessionState.PLAN_READY,
            pendingClarificationQuestion = null,
            pendingPlan = null,
            currentPlan = plan,
            statusMessage = null
        )
        Result.success(Unit)
    }

    /**
     * Explicitly confirms the pending [TaskPlan] and promotes it to [AgentSessionState.PLAN_READY].
     * Both [expectedGeneration] and [expectedPlanId] must match the currently pending plan
     * inside the same synchronized transition so stale UI events can never approve another plan.
     */
    fun confirmPendingPlan(
        expectedGeneration: Long,
        expectedPlanId: String
    ): Result<TaskPlan> = synchronized(lock) {
        val current = _snapshot.value
        val plan = current.pendingPlan
        if (current.state != AgentSessionState.AWAITING_PLAN_CONFIRMATION || plan == null) {
            return Result.failure(
                IllegalStateException("No pending plan awaiting confirmation (state=${current.state}).")
            )
        }
        if (turnGeneration != expectedGeneration) {
            return Result.failure(
                IllegalStateException(
                    "Stale confirmation generation=$expectedGeneration (currentGeneration=$turnGeneration)."
                )
            )
        }
        if (expectedPlanId.isBlank() || plan.planId != expectedPlanId) {
            return Result.failure(
                IllegalStateException(
                    "Stale confirmation planId='$expectedPlanId' (pendingPlanId='${plan.planId}')."
                )
            )
        }
        publishSnapshotLocked(
            state = AgentSessionState.PLAN_READY,
            pendingClarificationQuestion = null,
            pendingPlan = null,
            currentPlan = plan,
            statusMessage = null
        )
        Result.success(plan)
    }

    /**
     * Explicitly rejects the pending [TaskPlan], removing it and transitioning to [AgentSessionState.REJECTED].
     * Both [expectedGeneration] and [expectedPlanId] must match the currently pending plan
     * inside the same synchronized transition so stale UI events can never reject another plan.
     */
    fun rejectPendingPlan(
        expectedGeneration: Long,
        expectedPlanId: String,
        reason: String = DEFAULT_PLAN_REJECTED_REASON
    ): Result<Unit> = synchronized(lock) {
        val current = _snapshot.value
        val plan = current.pendingPlan
        if (current.state != AgentSessionState.AWAITING_PLAN_CONFIRMATION || plan == null) {
            return Result.failure(
                IllegalStateException("No pending plan to reject (state=${current.state}).")
            )
        }
        if (turnGeneration != expectedGeneration) {
            return Result.failure(
                IllegalStateException(
                    "Stale rejection generation=$expectedGeneration (currentGeneration=$turnGeneration)."
                )
            )
        }
        if (expectedPlanId.isBlank() || plan.planId != expectedPlanId) {
            return Result.failure(
                IllegalStateException(
                    "Stale rejection planId='$expectedPlanId' (pendingPlanId='${plan.planId}')."
                )
            )
        }
        publishSnapshotLocked(
            state = AgentSessionState.REJECTED,
            pendingClarificationQuestion = null,
            pendingPlan = null,
            currentPlan = null,
            statusMessage = reason.ifBlank { DEFAULT_PLAN_REJECTED_REASON }
        )
        Result.success(Unit)
    }

    /**
     * Marks the active planning turn as rejected (e.g., by ActionParser or SafetyGate).
     */
    fun markRejected(generation: Long, reason: String): Result<Unit> = synchronized(lock) {
        if (!isCurrentPlanningGenerationLocked(generation)) {
            return Result.failure(staleOrInvalidStateError("markRejected", generation))
        }
        publishSnapshotLocked(
            state = AgentSessionState.REJECTED,
            pendingClarificationQuestion = null,
            pendingPlan = null,
            currentPlan = null,
            statusMessage = reason.ifBlank { DEFAULT_REQUEST_REJECTED_REASON }
        )
        Result.success(Unit)
    }

    /**
     * Marks the active planning turn as failed due to a technical error.
     */
    fun markError(generation: Long, message: String): Result<Unit> = synchronized(lock) {
        if (!isCurrentPlanningGenerationLocked(generation)) {
            return Result.failure(staleOrInvalidStateError("markError", generation))
        }
        publishSnapshotLocked(
            state = AgentSessionState.ERROR,
            pendingClarificationQuestion = null,
            pendingPlan = null,
            currentPlan = null,
            statusMessage = message.ifBlank { DEFAULT_ERROR_MESSAGE }
        )
        Result.success(Unit)
    }

    /**
     * Cancels the active turn, invalidates the previous generation ID, clears obsolete
     * pending/ready plans and clarification prompts, and transitions to [AgentSessionState.CANCELLED].
     * Returns the new invalidated generation ID.
     */
    fun cancelActiveTurn(): Long = synchronized(lock) {
        val invalidatedGeneration = ++turnGeneration
        publishSnapshotLocked(
            state = AgentSessionState.CANCELLED,
            pendingClarificationQuestion = null,
            pendingPlan = null,
            currentPlan = null,
            statusMessage = "Turn cancelled."
        )
        invalidatedGeneration
    }

    /**
     * Returns the session to [AgentSessionState.IDLE], invalidating any previous generation
     * and clearing all obsolete pending or ready state while keeping bounded history intact.
     */
    fun resetToIdle(): Long = synchronized(lock) {
        val newGeneration = ++turnGeneration
        publishSnapshotLocked(
            state = AgentSessionState.IDLE,
            pendingClarificationQuestion = null,
            pendingPlan = null,
            currentPlan = null,
            statusMessage = null
        )
        newGeneration
    }

    private fun appendTurnLocked(
        role: MessageRole,
        text: String,
        timestampMs: Long,
        source: TranscriptSource?
    ): ConversationTurn {
        val turn = ConversationTurn(
            id = "turn-${++turnCounter}",
            role = role,
            text = text,
            timestampMs = timestampMs,
            source = source
        )
        historyBuffer.addLast(turn)
        while (historyBuffer.size > maxHistorySize) {
            historyBuffer.removeFirst()
        }
        val current = _snapshot.value
        publishSnapshotLocked(
            state = current.state,
            pendingClarificationQuestion = current.pendingClarificationQuestion,
            pendingPlan = current.pendingPlan,
            currentPlan = current.currentPlan,
            statusMessage = current.statusMessage
        )
        return turn
    }

    private fun isCurrentPlanningGenerationLocked(generation: Long): Boolean =
        generation == turnGeneration && _snapshot.value.state == AgentSessionState.PLANNING

    private fun staleOrInvalidStateError(operation: String, generation: Long): IllegalStateException {
        val currentState = _snapshot.value.state
        return IllegalStateException(
            "Rejected $operation for generation=$generation (currentGeneration=$turnGeneration, state=$currentState)."
        )
    }

    private fun publishSnapshotLocked(
        state: AgentSessionState,
        pendingClarificationQuestion: String?,
        pendingPlan: TaskPlan?,
        currentPlan: TaskPlan?,
        statusMessage: String?
    ) {
        _snapshot.value = AgentSessionSnapshot(
            sessionId = sessionId,
            state = state,
            history = historyBuffer.toList(),
            pendingClarificationQuestion = pendingClarificationQuestion,
            pendingPlan = pendingPlan,
            currentPlan = currentPlan,
            turnGeneration = turnGeneration,
            statusMessage = statusMessage
        )
    }

    companion object {
        const val DEFAULT_MAX_HISTORY_SIZE = 20
        const val DEFAULT_CONTEXT_WINDOW_SIZE = 6

        private const val DEFAULT_PLAN_REJECTED_REASON = "Plan rejected by user."
        private const val DEFAULT_REQUEST_REJECTED_REASON = "Request rejected."
        private const val DEFAULT_ERROR_MESSAGE = "Planning error."

        private val sessionCounter = AtomicLong(0L)
    }
}
