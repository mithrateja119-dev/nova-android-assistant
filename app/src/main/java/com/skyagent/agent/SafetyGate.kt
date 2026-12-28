package com.skyagent.agent

/**
 * Authoritative pure-Kotlin application allowlist query injected into [SafetyGate].
 *
 * Production Android wiring must connect this to the authoritative `AppResolver` policy.
 * Never backed by planner output or [PlanningContext.allowedApps].
 */
fun interface AllowedAppCatalog {
    fun isAllowed(appId: String): Boolean
}

/**
 * Policy configuration for [SafetyGate].
 * Enforces the hard ceiling [MAX_STATE_CHANGING_ACTIONS] (8) so it cannot be silently raised.
 */
data class SafetyPolicy(
    val maxStateChangingActions: Int = MAX_STATE_CHANGING_ACTIONS
) {
    init {
        require(maxStateChangingActions in 1..MAX_STATE_CHANGING_ACTIONS) {
            "maxStateChangingActions must be between 1 and $MAX_STATE_CHANGING_ACTIONS."
        }
    }

    companion object {
        const val MAX_STATE_CHANGING_ACTIONS = 8
        const val CLOUD_MAX_STATE_CHANGING_ACTIONS = 16
    }
}

/**
 * Structured authorization verdict produced by [SafetyGate].
 */
sealed class SafetyDecision {
    /**
     * Plan passed all policy checks and may proceed to the next execution stage.
     * Note: returning [Allow] does NOT execute any Android action.
     */
    data class Allow(
        val plan: TaskPlan,
        val reason: String
    ) : SafetyDecision()

    /**
     * Reserved for future carefully scoped consequential capabilities that require
     * explicit user approval prior to execution.
     */
    data class RequireConfirmation(
        val plan: TaskPlan,
        val reason: String
    ) : SafetyDecision()

    /**
     * Plan was denied under policy or failed closed due to an unexpected policy error.
     */
    data class Reject(
        val code: String,
        val reason: String
    ) : SafetyDecision()
}

/**
 * Independent, pure-Kotlin, fail-closed policy gate for trusted parsed [TaskPlan] objects.
 *
 * Responsibilities:
 * - Reject empty plans and non-executable/unsupported step types.
 * - Independently enforce the hard 8-action ceiling using [TaskPlan.estimatedStateChangingActions]
 *   (never trusting planner-supplied cost values).
 * - Independently authorize every app-scoped step against [AllowedAppCatalog].
 * - Reject mixed allowed/disallowed plans atomically (no partial authorization).
 * - Validate consistency between `plan.targetAppId` and app-scoped steps.
 * - Evaluate operation semantics only — never use naive keyword matching on goal or search query.
 * - Fail closed on any unexpected error in policy evaluation or [AllowedAppCatalog].
 */
class SafetyGate(
    private val allowedAppCatalog: AllowedAppCatalog,
    private val policy: SafetyPolicy = SafetyPolicy()
) {
    fun evaluate(plan: TaskPlan): SafetyDecision {
        return try {
            evaluateInternal(plan)
        } catch (e: Exception) {
            val detail = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
            SafetyDecision.Reject(
                code = ERROR_POLICY_FAILURE,
                reason = "Safety policy evaluation failed closed: $detail"
            )
        }
    }

    private fun evaluateInternal(plan: TaskPlan): SafetyDecision {
        // 1. Empty plan rejection.
        if (plan.steps.isEmpty()) {
            return reject(ERROR_EMPTY_PLAN, "TaskPlan must contain at least one step.")
        }

        // 2. Reject non-executable step variants and negative per-step costs.
        val appIdsInSteps = linkedSetOf<String>()
        for (step in plan.steps) {
            if (step.estimatedActionCost < 0) {
                return reject(
                    ERROR_INVALID_ACTION_COST,
                    "Step '${step.stepId}' has invalid negative action cost (${step.estimatedActionCost})."
                )
            }
            when (step) {
                is PlanStep.OpenApplication -> appIdsInSteps.add(step.appId)
                is PlanStep.SearchInApp -> appIdsInSteps.add(step.appId)
                is PlanStep.NavigateInApp -> appIdsInSteps.add(step.appId)
                is PlanStep.GoBack -> Unit
                is PlanStep.AnswerQuestion,
                is PlanStep.AskClarification -> {
                    return reject(
                        ERROR_UNSUPPORTED_STEP_TYPE,
                        "Step type '${step.stepType}' is not permitted for execution authorization."
                    )
                }
            }
        }

        // 3. Trusted action-cost ceiling check (always computed by TaskPlan, never planner JSON).
        val totalCost = plan.estimatedStateChangingActions
        if (totalCost < 0) {
            return reject(
                ERROR_INVALID_ACTION_COST,
                "Plan has invalid negative estimated action cost ($totalCost)."
            )
        }
        if (totalCost > policy.maxStateChangingActions) {
            return reject(
                ERROR_ACTION_LIMIT_EXCEEDED,
                "Plan requires $totalCost estimated state-changing actions, exceeding limit (${policy.maxStateChangingActions})."
            )
        }

        // 4. Consistency between targetAppId and app-scoped steps.
        val targetAppId = plan.targetAppId
        if (targetAppId != null) {
            if (targetAppId.isBlank()) {
                return reject(ERROR_INCONSISTENT_TARGET_APP, "Non-null targetAppId must not be blank.")
            }
            val mismatched = appIdsInSteps.firstOrNull { it != targetAppId }
            if (mismatched != null) {
                return reject(
                    ERROR_INCONSISTENT_TARGET_APP,
                    "Plan targetAppId '$targetAppId' does not match step appId '$mismatched'."
                )
            }
        }

        // 5. Authoritative allowlist enforcement across every referenced application.
        //    GoBack-only plans with null targetAppId require no allowlist lookup.
        val appsToCheck = linkedSetOf<String>()
        if (targetAppId != null) {
            appsToCheck.add(targetAppId)
        }
        appsToCheck.addAll(appIdsInSteps)

        for (appId in appsToCheck) {
            if (!allowedAppCatalog.isAllowed(appId)) {
                return reject(
                    ERROR_APP_NOT_ALLOWED,
                    "Application '$appId' is not authorized by the authoritative allowlist."
                )
            }
        }

        // 6. Current supported local navigation/search operations do not require
        //    redundant confirmation once policy checks pass.
        return SafetyDecision.Allow(
            plan = plan,
            reason = "Plan passed allowlist, consistency, and action-limit checks ($totalCost/${policy.maxStateChangingActions})."
        )
    }

    private fun reject(code: String, reason: String): SafetyDecision.Reject =
        SafetyDecision.Reject(code = code, reason = reason)

    companion object {
        const val ERROR_EMPTY_PLAN = "EMPTY_PLAN"
        const val ERROR_UNSUPPORTED_STEP_TYPE = "UNSUPPORTED_STEP_TYPE"
        const val ERROR_INVALID_ACTION_COST = "INVALID_ACTION_COST"
        const val ERROR_ACTION_LIMIT_EXCEEDED = "ACTION_LIMIT_EXCEEDED"
        const val ERROR_INCONSISTENT_TARGET_APP = "INCONSISTENT_TARGET_APP"
        const val ERROR_APP_NOT_ALLOWED = "APP_NOT_ALLOWED"
        const val ERROR_POLICY_FAILURE = "SAFETY_POLICY_FAILURE"
    }
}
