package com.skyagent.agent

/**
 * Minimal, dependency-free pure-Kotlin JSON encoder for candidate [TaskPlan] payloads.
 *
 * Canonical schema (for inverse parsing by ActionParser in Chunk 3.4):
 * ```json
 * {
 *   "planId": "string",
 *   "goal": "string",
 *   "intent": "OPEN_APPLICATION | APP_NAVIGATION | SEARCH | MULTI_STEP_TASK | ...",
 *   "targetAppId": "string | null",
 *   "steps": [
 *     { "stepId": "string", "stepType": "OPEN_APPLICATION", "appId": "string" },
 *     { "stepId": "string", "stepType": "SEARCH", "appId": "string", "query": "string" },
 *     { "stepId": "string", "stepType": "NAVIGATE", "appId": "string", "destination": "string" },
 *     { "stepId": "string", "stepType": "GO_BACK" }
 *   ]
 * }
 * ```
 *
 * Security invariants:
 * - Never emits `estimatedActionCost`, `estimatedStateChangingActions`, or
 *   `requiresUserConfirmation`. Those remain strictly under trusted Kotlin control.
 * - Uses RFC 8259 string escaping for all keys and values (never raw concatenation).
 * - Only encodes action-plan step variants (`OpenApplication`, `SearchInApp`,
 *   `NavigateInApp`, `GoBack`).
 */
object PlanJsonEncoder {

    const val FIELD_PLAN_ID = "planId"
    const val FIELD_GOAL = "goal"
    const val FIELD_INTENT = "intent"
    const val FIELD_TARGET_APP_ID = "targetAppId"
    const val FIELD_STEPS = "steps"
    const val FIELD_STEP_ID = "stepId"
    const val FIELD_STEP_TYPE = "stepType"
    const val FIELD_APP_ID = "appId"
    const val FIELD_QUERY = "query"
    const val FIELD_DESTINATION = "destination"

    const val STEP_TYPE_OPEN_APPLICATION = "OPEN_APPLICATION"
    const val STEP_TYPE_SEARCH = "SEARCH"
    const val STEP_TYPE_NAVIGATE = "NAVIGATE"
    const val STEP_TYPE_GO_BACK = "GO_BACK"

    /**
     * Encodes an untrusted candidate plan JSON matching the canonical [TaskPlan] schema.
     *
     * @throws IllegalArgumentException if [steps] contains a non-action step variant
     *         (`AnswerQuestion`, `AskClarification`) or blank required identifiers.
     */
    fun encodeCandidatePlan(
        planId: String,
        goal: String,
        intent: IntentCategory,
        targetAppId: String?,
        steps: List<PlanStep>
    ): String {
        require(planId.isNotBlank()) { "planId must not be blank." }
        require(goal.isNotBlank()) { "goal must not be blank." }
        require(targetAppId == null || targetAppId.isNotBlank()) {
            "targetAppId must be null or non-blank."
        }

        val sb = StringBuilder(256)
        sb.append('{')
        appendStringField(sb, FIELD_PLAN_ID, planId)
        sb.append(',')
        appendStringField(sb, FIELD_GOAL, goal)
        sb.append(',')
        appendStringField(sb, FIELD_INTENT, intent.name)
        sb.append(',')
        appendNullableStringField(sb, FIELD_TARGET_APP_ID, targetAppId)
        sb.append(',')
        appendKey(sb, FIELD_STEPS)
        sb.append('[')
        steps.forEachIndexed { index, step ->
            if (index > 0) sb.append(',')
            appendStepObject(sb, step)
        }
        sb.append(']')
        sb.append('}')
        return sb.toString()
    }

    /**
     * Encodes a Kotlin [String] as a properly escaped RFC 8259 JSON string literal
     * including surrounding double quotes.
     */
    fun escapeJsonString(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u")
                        sb.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun appendStepObject(sb: StringBuilder, step: PlanStep) {
        sb.append('{')
        appendStringField(sb, FIELD_STEP_ID, step.stepId)
        sb.append(',')
        when (step) {
            is PlanStep.OpenApplication -> {
                appendStringField(sb, FIELD_STEP_TYPE, STEP_TYPE_OPEN_APPLICATION)
                sb.append(',')
                appendStringField(sb, FIELD_APP_ID, step.appId)
            }
            is PlanStep.SearchInApp -> {
                appendStringField(sb, FIELD_STEP_TYPE, STEP_TYPE_SEARCH)
                sb.append(',')
                appendStringField(sb, FIELD_APP_ID, step.appId)
                sb.append(',')
                appendStringField(sb, FIELD_QUERY, step.query)
            }
            is PlanStep.NavigateInApp -> {
                appendStringField(sb, FIELD_STEP_TYPE, STEP_TYPE_NAVIGATE)
                sb.append(',')
                appendStringField(sb, FIELD_APP_ID, step.appId)
                sb.append(',')
                appendStringField(sb, FIELD_DESTINATION, step.destination)
            }
            is PlanStep.GoBack -> {
                appendStringField(sb, FIELD_STEP_TYPE, STEP_TYPE_GO_BACK)
            }
            is PlanStep.AnswerQuestion,
            is PlanStep.AskClarification -> {
                throw IllegalArgumentException(
                    "PlanStep variant '${step.stepType}' is not encodable as an executable candidate plan step."
                )
            }
        }
        sb.append('}')
    }

    private fun appendKey(sb: StringBuilder, key: String) {
        sb.append(escapeJsonString(key))
        sb.append(':')
    }

    private fun appendStringField(sb: StringBuilder, key: String, value: String) {
        appendKey(sb, key)
        sb.append(escapeJsonString(value))
    }

    private fun appendNullableStringField(sb: StringBuilder, key: String, value: String?) {
        appendKey(sb, key)
        if (value == null) {
            sb.append("null")
        } else {
            sb.append(escapeJsonString(value))
        }
    }
}
