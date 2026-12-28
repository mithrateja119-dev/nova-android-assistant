package com.skyagent.agent

/**
 * Immutable planning request passed from [ActionPlanner] to a [PlanningBackend].
 *
 * Pure Kotlin / JVM model:
 * - Contains NO raw Android AccessibilityNodeInfo references or screen dumps.
 * - Preserves [requestId] and [turnGeneration] so a future AgentCoordinator can
 *   reject stale responses from cancelled or superseded turns.
 */
data class PlanningRequest(
    val requestId: String,
    val turnGeneration: Long,
    val utterance: String,
    val classification: IntentClassification,
    val context: PlanningContext
) {
    init {
        require(requestId.isNotBlank()) { "requestId must not be blank." }
        require(turnGeneration >= 0L) { "turnGeneration must be non-negative." }
        require(utterance.isNotBlank()) { "utterance must not be blank." }
    }
}

/**
 * Provider-independent raw output returned by a [PlanningBackend] or [ActionPlanner].
 *
 * Security boundary:
 * - [StructuredJson] is strictly an **untrusted candidate plan** in raw JSON text.
 * - It is NOT a validated [TaskPlan] and MUST NOT be executed directly.
 * - It must pass through ActionParser -> SafetyGate in Chunk 3.4 before execution.
 * - Authoritative action costs and confirmation requirements are NEVER supplied here.
 */
sealed class RawPlanResponse {
    abstract val backendId: String

    /**
     * Untrusted candidate plan JSON produced by a planning backend.
     * Requires independent parsing, schema validation, and safety authorization.
     */
    data class StructuredJson(
        val json: String,
        override val backendId: String
    ) : RawPlanResponse() {
        init {
            require(json.isNotBlank()) { "json must not be blank." }
            require(backendId.isNotBlank()) { "backendId must not be blank." }
        }
    }

    /**
     * Indicates that required information is missing or ambiguous and must be asked of the user.
     */
    data class ClarificationNeeded(
        val question: String,
        override val backendId: String
    ) : RawPlanResponse() {
        init {
            require(question.isNotBlank()) { "question must not be blank." }
            require(backendId.isNotBlank()) { "backendId must not be blank." }
        }
    }

    /**
     * Indicates that the request cannot or should not be planned by this backend.
     */
    data class Unsupported(
        val reason: String,
        override val backendId: String
    ) : RawPlanResponse() {
        init {
            require(reason.isNotBlank()) { "reason must not be blank." }
            require(backendId.isNotBlank()) { "backendId must not be blank." }
        }
    }

    /**
     * Common failure result for backend errors, unavailable providers, or unexpected exceptions.
     */
    data class BackendFailure(
        val errorCode: String,
        val message: String,
        override val backendId: String
    ) : RawPlanResponse() {
        init {
            require(errorCode.isNotBlank()) { "errorCode must not be blank." }
            require(message.isNotBlank()) { "message must not be blank." }
            require(backendId.isNotBlank()) { "backendId must not be blank." }
        }
    }
}

/**
 * Provider-independent planning contract for Nova's agent intelligence layer.
 *
 * Implementations (deterministic prototype, test fakes, LiteRT-LM, NVIDIA NIM)
 * receive an immutable [PlanningRequest] and return a [RawPlanResponse].
 * Expected failures should be reported via [RawPlanResponse.BackendFailure].
 */
interface PlanningBackend {
    val backendId: String

    suspend fun plan(request: PlanningRequest): RawPlanResponse
}
