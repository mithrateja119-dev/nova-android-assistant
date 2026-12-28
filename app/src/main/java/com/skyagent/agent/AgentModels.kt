package com.skyagent.agent

import java.util.Collections

/**
 * Lifecycle states for an in-memory [AgentSession].
 */
enum class AgentSessionState {
    IDLE,
    PLANNING,
    AWAITING_CLARIFICATION,
    AWAITING_PLAN_CONFIRMATION,
    PLAN_READY,
    CANCELLED,
    REJECTED,
    ERROR
}

/**
 * Typed high-level user intent categories understood by Nova's agent pipeline.
 */
enum class IntentCategory {
    OPEN_APPLICATION,
    APP_NAVIGATION,
    SEARCH,
    GENERAL_QUESTION,
    MULTI_STEP_TASK,
    CLARIFICATION_REQUIRED,
    UNSUPPORTED_REQUEST
}

/**
 * Execution planning path assigned by the future IntentRouter.
 */
enum class RoutingTier {
    DIRECT_DETERMINISTIC,
    COMPOUND_PLANNING
}

/**
 * Provider-independent intent classification result.
 * Intentionally omits any numerical confidence score since deterministic routing
 * does not produce calibrated probabilities.
 */
data class IntentClassification(
    val category: IntentCategory,
    val routingTier: RoutingTier,
    val targetAppHint: String? = null,
    val confidenceReason: String
) {
    init {
        require(confidenceReason.isNotBlank()) { "confidenceReason must not be blank." }
    }
}

/**
 * Author role for an individual entry in conversation history.
 */
enum class MessageRole {
    USER,
    ASSISTANT,
    SYSTEM_STATUS
}

/**
 * Verified source of an already accepted user input.
 * Unconfirmed or partial voice transcripts must never be wrapped in this type.
 */
enum class TranscriptSource {
    VOICE_NATURAL_VAD,
    VOICE_REVIEW_ACCEPTED,
    VOICE_INCOMPLETE_CONFIRMED,
    /** Generic accepted voice handoff when the upstream listener does not expose the acceptance path. */
    VOICE_ACCEPTED,
    TEXT_INPUT
}

/**
 * Immutable conversation turn stored inside [AgentSession].
 *
 * Invariant:
 * - [MessageRole.USER] turns require an explicit non-null [source].
 * - [MessageRole.ASSISTANT] and [MessageRole.SYSTEM_STATUS] turns must have [source] == null.
 */
data class ConversationTurn(
    val id: String,
    val role: MessageRole,
    val text: String,
    val timestampMs: Long,
    val source: TranscriptSource?
) {
    init {
        require(id.isNotBlank()) { "ConversationTurn id must not be blank." }
        require(text.isNotBlank()) { "ConversationTurn text must not be blank." }
        if (role == MessageRole.USER) {
            require(source != null) { "USER conversation turns require an explicit TranscriptSource." }
        } else {
            require(source == null) { "Non-USER conversation turns must not specify a TranscriptSource." }
        }
    }
}

/**
 * Closed set of high-level logical task steps that may appear in a [TaskPlan].
 *
 * Distinct from low-level [AgentAction]:
 * - Never contains live AccessibilityNodeInfo references, snapshot IDs, element IDs, or UI bounds.
 * - Never permits arbitrary code, shell commands, or arbitrary Android intents.
 * - Carries a trusted, type-defined [estimatedActionCost] used by the future SafetyGate.
 */
sealed class PlanStep {
    abstract val stepId: String
    abstract val stepType: String
    abstract val estimatedActionCost: Int

    data class OpenApplication(
        override val stepId: String,
        val appId: String
    ) : PlanStep() {
        override val stepType: String = "OPEN_APPLICATION"
        override val estimatedActionCost: Int = COST_OPEN_APPLICATION

        init {
            require(stepId.isNotBlank()) { "stepId must not be blank." }
            require(appId.isNotBlank()) { "appId must not be blank." }
        }
    }

    data class SearchInApp(
        override val stepId: String,
        val appId: String,
        val query: String
    ) : PlanStep() {
        override val stepType: String = "SEARCH"
        override val estimatedActionCost: Int = COST_SEARCH_IN_APP

        init {
            require(stepId.isNotBlank()) { "stepId must not be blank." }
            require(appId.isNotBlank()) { "appId must not be blank." }
            require(query.isNotBlank()) { "query must not be blank." }
        }
    }

    data class NavigateInApp(
        override val stepId: String,
        val appId: String,
        val destination: String
    ) : PlanStep() {
        override val stepType: String = "NAVIGATE"
        override val estimatedActionCost: Int = COST_NAVIGATE_IN_APP

        init {
            require(stepId.isNotBlank()) { "stepId must not be blank." }
            require(appId.isNotBlank()) { "appId must not be blank." }
            require(destination.isNotBlank()) { "destination must not be blank." }
        }
    }

    data class GoBack(
        override val stepId: String
    ) : PlanStep() {
        override val stepType: String = "GO_BACK"
        override val estimatedActionCost: Int = COST_GO_BACK

        init {
            require(stepId.isNotBlank()) { "stepId must not be blank." }
        }
    }

    data class AnswerQuestion(
        override val stepId: String,
        val prompt: String
    ) : PlanStep() {
        override val stepType: String = "ANSWER_QUESTION"
        override val estimatedActionCost: Int = COST_ANSWER_QUESTION

        init {
            require(stepId.isNotBlank()) { "stepId must not be blank." }
            require(prompt.isNotBlank()) { "prompt must not be blank." }
        }
    }

    data class AskClarification(
        override val stepId: String,
        val question: String
    ) : PlanStep() {
        override val stepType: String = "ASK_CLARIFICATION"
        override val estimatedActionCost: Int = COST_ASK_CLARIFICATION

        init {
            require(stepId.isNotBlank()) { "stepId must not be blank." }
            require(question.isNotBlank()) { "question must not be blank." }
        }
    }

    companion object {
        const val COST_OPEN_APPLICATION = 1
        const val COST_SEARCH_IN_APP = 3
        const val COST_NAVIGATE_IN_APP = 2
        const val COST_GO_BACK = 1
        const val COST_ANSWER_QUESTION = 0
        const val COST_ASK_CLARIFICATION = 0
    }
}

/**
 * Immutable high-level task plan representing a user's logical goal before live UI observation.
 *
 * Security invariants:
 * - [steps] is defensively copied into an unmodifiable list.
 * - [estimatedStateChangingActions] is ALWAYS computed in trusted Kotlin code from [steps]
 *   and cannot be supplied or lowered by a planner.
 * - Confirmation policy belongs strictly to the future SafetyGate, never to this plan model.
 */
class TaskPlan(
    val planId: String,
    val goal: String,
    val intent: IntentCategory,
    val targetAppId: String? = null,
    steps: List<PlanStep>
) {
    val steps: List<PlanStep> = Collections.unmodifiableList(steps.toList())
    val estimatedStateChangingActions: Int = this.steps.sumOf { it.estimatedActionCost }

    init {
        require(planId.isNotBlank()) { "planId must not be blank." }
        require(goal.isNotBlank()) { "goal must not be blank." }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TaskPlan) return false
        return planId == other.planId &&
            goal == other.goal &&
            intent == other.intent &&
            targetAppId == other.targetAppId &&
            steps == other.steps
    }

    override fun hashCode(): Int {
        var result = planId.hashCode()
        result = 31 * result + goal.hashCode()
        result = 31 * result + intent.hashCode()
        result = 31 * result + (targetAppId?.hashCode() ?: 0)
        result = 31 * result + steps.hashCode()
        return result
    }

    override fun toString(): String =
        "TaskPlan(planId='$planId', intent=$intent, targetAppId=$targetAppId, " +
            "stepCount=${steps.size}, estimatedStateChangingActions=$estimatedStateChangingActions)"
}

/**
 * Bounded, immutable conversation context prepared for a future PlanningBackend.
 */
class PlanningContext(
    val sessionId: String,
    recentTurns: List<ConversationTurn>,
    allowedApps: Set<String>,
    val foregroundPackage: String? = null
) {
    val recentTurns: List<ConversationTurn> = Collections.unmodifiableList(recentTurns.toList())
    val allowedApps: Set<String> = Collections.unmodifiableSet(allowedApps.toSet())

    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank." }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlanningContext) return false
        return sessionId == other.sessionId &&
            recentTurns == other.recentTurns &&
            allowedApps == other.allowedApps &&
            foregroundPackage == other.foregroundPackage
    }

    override fun hashCode(): Int {
        var result = sessionId.hashCode()
        result = 31 * result + recentTurns.hashCode()
        result = 31 * result + allowedApps.hashCode()
        result = 31 * result + (foregroundPackage?.hashCode() ?: 0)
        return result
    }
}

/**
 * Immutable snapshot exposing the current [AgentSession] state without leaking mutable collections.
 */
class AgentSessionSnapshot(
    val sessionId: String,
    val state: AgentSessionState = AgentSessionState.IDLE,
    history: List<ConversationTurn> = emptyList(),
    val pendingClarificationQuestion: String? = null,
    val pendingPlan: TaskPlan? = null,
    val currentPlan: TaskPlan? = null,
    val turnGeneration: Long = 0L,
    val statusMessage: String? = null
) {
    val history: List<ConversationTurn> = Collections.unmodifiableList(history.toList())

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AgentSessionSnapshot) return false
        return sessionId == other.sessionId &&
            state == other.state &&
            history == other.history &&
            pendingClarificationQuestion == other.pendingClarificationQuestion &&
            pendingPlan == other.pendingPlan &&
            currentPlan == other.currentPlan &&
            turnGeneration == other.turnGeneration &&
            statusMessage == other.statusMessage
    }

    override fun hashCode(): Int {
        var result = sessionId.hashCode()
        result = 31 * result + state.hashCode()
        result = 31 * result + history.hashCode()
        result = 31 * result + (pendingClarificationQuestion?.hashCode() ?: 0)
        result = 31 * result + (pendingPlan?.hashCode() ?: 0)
        result = 31 * result + (currentPlan?.hashCode() ?: 0)
        result = 31 * result + turnGeneration.hashCode()
        result = 31 * result + (statusMessage?.hashCode() ?: 0)
        return result
    }
}
