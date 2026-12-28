package com.skyagent.agent

/**
 * Conservative, configurable resource and length limits enforced by [ActionParser].
 * Inputs exceeding any limit are rejected atomically — never truncated.
 */
data class ActionParserLimits(
    val maxPayloadBytes: Int = DEFAULT_MAX_PAYLOAD_BYTES,
    val maxNestingDepth: Int = DEFAULT_MAX_NESTING_DEPTH,
    val maxSteps: Int = DEFAULT_MAX_STEPS,
    val maxPlanIdLength: Int = DEFAULT_MAX_PLAN_ID_LENGTH,
    val maxGoalLength: Int = DEFAULT_MAX_GOAL_LENGTH,
    val maxAppIdLength: Int = DEFAULT_MAX_APP_ID_LENGTH,
    val maxStepIdLength: Int = DEFAULT_MAX_STEP_ID_LENGTH,
    val maxQueryLength: Int = DEFAULT_MAX_QUERY_LENGTH,
    val maxDestinationLength: Int = DEFAULT_MAX_DESTINATION_LENGTH
) {
    init {
        require(maxPayloadBytes > 0) { "maxPayloadBytes must be positive." }
        require(maxNestingDepth > 0) { "maxNestingDepth must be positive." }
        require(maxSteps > 0) { "maxSteps must be positive." }
        require(maxPlanIdLength > 0) { "maxPlanIdLength must be positive." }
        require(maxGoalLength > 0) { "maxGoalLength must be positive." }
        require(maxAppIdLength > 0) { "maxAppIdLength must be positive." }
        require(maxStepIdLength > 0) { "maxStepIdLength must be positive." }
        require(maxQueryLength > 0) { "maxQueryLength must be positive." }
        require(maxDestinationLength > 0) { "maxDestinationLength must be positive." }
    }

    companion object {
        const val DEFAULT_MAX_PAYLOAD_BYTES = 32 * 1024
        const val DEFAULT_MAX_NESTING_DEPTH = 8
        const val DEFAULT_MAX_STEPS = 8
        const val DEFAULT_MAX_PLAN_ID_LENGTH = 128
        const val DEFAULT_MAX_GOAL_LENGTH = 500
        const val DEFAULT_MAX_APP_ID_LENGTH = 256
        const val DEFAULT_MAX_STEP_ID_LENGTH = 64
        const val DEFAULT_MAX_QUERY_LENGTH = 1000
        const val DEFAULT_MAX_DESTINATION_LENGTH = 250
    }
}

/**
 * Atomic outcome of parsing an untrusted candidate plan JSON payload.
 * Never returns a partially constructed [TaskPlan].
 */
sealed class PlanParseResult {
    data class Success(val plan: TaskPlan) : PlanParseResult()
    data class Rejected(val code: String, val reason: String) : PlanParseResult()
}

/**
 * Strict, dependency-free pure-Kotlin validator and parser implementing the exact
 * inverse mapping of [PlanJsonEncoder].
 *
 * Security invariants:
 * - Zero external dependencies (no `org.json`, no regex JSON parsing, no Android imports).
 * - Atomic validation: entire payload succeeds or entire payload is rejected.
 * - Rejects unknown keys, planner-controlled cost/confirmation fields, duplicate object
 *   keys, trailing content, trailing commas, invalid escapes, unpaired surrogates,
 *   excessive nesting, and oversized payloads.
 * - Does NOT authorize applications — authorization belongs strictly to [SafetyGate].
 * - Always lets [TaskPlan] compute `estimatedStateChangingActions` from trusted code.
 */
class ActionParser(
    private val limits: ActionParserLimits = ActionParserLimits()
) {
    fun parse(json: String): PlanParseResult {
        return try {
            parseInternal(json)
        } catch (e: ParseException) {
            PlanParseResult.Rejected(code = e.code, reason = e.message ?: "Rejected by ActionParser.")
        } catch (e: Exception) {
            val detail = e.message?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
            PlanParseResult.Rejected(
                code = ERROR_UNEXPECTED_FAILURE,
                reason = "Unexpected parser failure: $detail"
            )
        }
    }

    private fun parseInternal(json: String): PlanParseResult {
        val byteSize = json.toByteArray(Charsets.UTF_8).size
        if (byteSize > limits.maxPayloadBytes) {
            return reject(
                ERROR_PAYLOAD_TOO_LARGE,
                "JSON payload ($byteSize bytes) exceeds maximum limit (${limits.maxPayloadBytes} bytes)."
            )
        }
        if (json.isBlank()) {
            return reject(ERROR_MALFORMED_JSON, "JSON payload must not be blank.")
        }

        val rootValue = StrictJsonReader(json, limits.maxNestingDepth).parseRoot()
        val rootObj = rootValue as? Map<*, *>
            ?: return reject(ERROR_INVALID_TYPE, "Root JSON value must be an object.")

        validateAllowedKeys(rootObj, ALLOWED_TOP_LEVEL_KEYS, "top-level")

        val planId = requireNonBlankString(rootObj, PlanJsonEncoder.FIELD_PLAN_ID, limits.maxPlanIdLength)
        val goal = requireNonBlankString(rootObj, PlanJsonEncoder.FIELD_GOAL, limits.maxGoalLength)
        val intentRaw = requireNonBlankString(rootObj, PlanJsonEncoder.FIELD_INTENT, MAX_INTENT_LENGTH)
        val intent = IntentCategory.entries.firstOrNull { it.name == intentRaw }
            ?: return reject(ERROR_INVALID_INTENT, "Unknown intent category '$intentRaw'.")

        val targetAppId = requireNullableNonBlankString(
            rootObj,
            PlanJsonEncoder.FIELD_TARGET_APP_ID,
            limits.maxAppIdLength
        )

        if (!rootObj.containsKey(PlanJsonEncoder.FIELD_STEPS)) {
            return reject(ERROR_MISSING_FIELD, "Missing required field '${PlanJsonEncoder.FIELD_STEPS}'.")
        }
        val rawSteps = rootObj[PlanJsonEncoder.FIELD_STEPS] as? List<*>
            ?: return reject(ERROR_INVALID_TYPE, "Field '${PlanJsonEncoder.FIELD_STEPS}' must be an array.")
        if (rawSteps.isEmpty()) {
            return reject(ERROR_EMPTY_STEPS, "Plan '${PlanJsonEncoder.FIELD_STEPS}' array must not be empty.")
        }
        if (rawSteps.size > limits.maxSteps) {
            return reject(
                ERROR_TOO_MANY_STEPS,
                "Plan contains ${rawSteps.size} steps, exceeding maximum limit (${limits.maxSteps})."
            )
        }

        val parsedSteps = mutableListOf<PlanStep>()
        val seenStepIds = mutableSetOf<String>()

        for ((index, rawStep) in rawSteps.withIndex()) {
            val stepObj = rawStep as? Map<*, *>
                ?: return reject(ERROR_INVALID_TYPE, "Step at index $index must be a JSON object.")
            val step = parseStep(stepObj, index, seenStepIds)
            parsedSteps.add(step)
        }

        val plan = TaskPlan(
            planId = planId,
            goal = goal,
            intent = intent,
            targetAppId = targetAppId,
            steps = parsedSteps
        )
        return PlanParseResult.Success(plan)
    }

    private fun parseStep(
        stepObj: Map<*, *>,
        index: Int,
        seenStepIds: MutableSet<String>
    ): PlanStep {
        val context = "step[$index]"
        val stepId = requireNonBlankString(stepObj, PlanJsonEncoder.FIELD_STEP_ID, limits.maxStepIdLength, context)
        if (!seenStepIds.add(stepId)) {
            throw ParseException(ERROR_DUPLICATE_STEP_ID, "Duplicate stepId '$stepId' in $context.")
        }

        val stepType = requireNonBlankString(
            stepObj,
            PlanJsonEncoder.FIELD_STEP_TYPE,
            MAX_STEP_TYPE_LENGTH,
            context
        )

        return when (stepType) {
            PlanJsonEncoder.STEP_TYPE_OPEN_APPLICATION -> {
                validateAllowedKeys(stepObj, OPEN_APP_KEYS, context)
                val appId = requireNonBlankString(stepObj, PlanJsonEncoder.FIELD_APP_ID, limits.maxAppIdLength, context)
                PlanStep.OpenApplication(stepId = stepId, appId = appId)
            }

            PlanJsonEncoder.STEP_TYPE_SEARCH -> {
                validateAllowedKeys(stepObj, SEARCH_KEYS, context)
                val appId = requireNonBlankString(stepObj, PlanJsonEncoder.FIELD_APP_ID, limits.maxAppIdLength, context)
                val query = requireNonBlankString(stepObj, PlanJsonEncoder.FIELD_QUERY, limits.maxQueryLength, context)
                PlanStep.SearchInApp(stepId = stepId, appId = appId, query = query)
            }

            PlanJsonEncoder.STEP_TYPE_NAVIGATE -> {
                validateAllowedKeys(stepObj, NAVIGATE_KEYS, context)
                val appId = requireNonBlankString(stepObj, PlanJsonEncoder.FIELD_APP_ID, limits.maxAppIdLength, context)
                val destination = requireNonBlankString(
                    stepObj,
                    PlanJsonEncoder.FIELD_DESTINATION,
                    limits.maxDestinationLength,
                    context
                )
                PlanStep.NavigateInApp(stepId = stepId, appId = appId, destination = destination)
            }

            PlanJsonEncoder.STEP_TYPE_GO_BACK -> {
                validateAllowedKeys(stepObj, GO_BACK_KEYS, context)
                PlanStep.GoBack(stepId = stepId)
            }

            else -> {
                throw ParseException(
                    ERROR_UNKNOWN_STEP_TYPE,
                    "Unsupported or unknown stepType '$stepType' in $context."
                )
            }
        }
    }

    private fun validateAllowedKeys(obj: Map<*, *>, allowed: Set<String>, context: String) {
        for (rawKey in obj.keys) {
            val key = rawKey as? String
                ?: throw ParseException(ERROR_INVALID_TYPE, "Non-string key encountered in $context.")
            if (key in FORBIDDEN_KEYS) {
                throw ParseException(
                    ERROR_FORBIDDEN_FIELD,
                    "Forbidden planner-controlled field '$key' is not allowed in $context."
                )
            }
            if (key !in allowed) {
                throw ParseException(
                    ERROR_UNKNOWN_FIELD,
                    "Unknown field '$key' is not allowed in $context."
                )
            }
        }
    }

    private fun requireNonBlankString(
        obj: Map<*, *>,
        key: String,
        maxLength: Int,
        context: String = "top-level"
    ): String {
        if (!obj.containsKey(key)) {
            throw ParseException(ERROR_MISSING_FIELD, "Missing required field '$key' in $context.")
        }
        val value = obj[key]
        if (value !is String) {
            throw ParseException(ERROR_INVALID_TYPE, "Field '$key' in $context must be a string.")
        }
        if (value.isBlank()) {
            throw ParseException(ERROR_BLANK_FIELD, "Field '$key' in $context must not be blank.")
        }
        if (value.length > maxLength) {
            throw ParseException(
                ERROR_FIELD_TOO_LONG,
                "Field '$key' in $context exceeds maximum length ($maxLength)."
            )
        }
        return value
    }

    private fun requireNullableNonBlankString(
        obj: Map<*, *>,
        key: String,
        maxLength: Int,
        context: String = "top-level"
    ): String? {
        if (!obj.containsKey(key)) {
            throw ParseException(ERROR_MISSING_FIELD, "Missing required field '$key' in $context.")
        }
        val value = obj[key] ?: return null
        if (value !is String) {
            throw ParseException(ERROR_INVALID_TYPE, "Field '$key' in $context must be a string or null.")
        }
        if (value.isBlank()) {
            throw ParseException(ERROR_BLANK_FIELD, "Non-null field '$key' in $context must not be blank.")
        }
        if (value.length > maxLength) {
            throw ParseException(
                ERROR_FIELD_TOO_LONG,
                "Field '$key' in $context exceeds maximum length ($maxLength)."
            )
        }
        return value
    }

    private fun reject(code: String, reason: String): PlanParseResult.Rejected =
        PlanParseResult.Rejected(code = code, reason = reason)

    private class ParseException(val code: String, message: String) : RuntimeException(message)

    /**
     * Strict RFC 8259 recursive-descent JSON reader.
     * Rejects duplicate object keys, trailing commas, trailing content, invalid escapes,
     * unpaired surrogates, invalid numbers, unescaped control characters, and excessive depth.
     */
    private class StrictJsonReader(
        private val input: String,
        private val maxDepth: Int
    ) {
        private var pos = 0

        fun parseRoot(): Any? {
            skipWhitespace()
            val value = parseValue(depth = 0)
            skipWhitespace()
            if (pos != input.length) {
                throw ParseException(
                    ERROR_TRAILING_CONTENT,
                    "Unexpected trailing content at index $pos."
                )
            }
            return value
        }

        private fun parseValue(depth: Int): Any? {
            skipWhitespace()
            if (pos >= input.length) {
                throw ParseException(ERROR_MALFORMED_JSON, "Unexpected end of JSON input.")
            }
            return when (val ch = input[pos]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw ParseException(
                    ERROR_MALFORMED_JSON,
                    "Unexpected character '$ch' at index $pos."
                )
            }
        }

        private fun parseObject(depth: Int): Map<String, Any?> {
            checkDepth(depth)
            expect('{')
            skipWhitespace()
            val map = linkedMapOf<String, Any?>()
            if (peek('}')) {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (pos >= input.length || input[pos] != '"') {
                    throw ParseException(
                        ERROR_MALFORMED_JSON,
                        "Expected object key string at index $pos."
                    )
                }
                val key = parseString()
                if (map.containsKey(key)) {
                    throw ParseException(
                        ERROR_DUPLICATE_KEY,
                        "Duplicate JSON object key '$key'."
                    )
                }
                skipWhitespace()
                expect(':')
                val value = parseValue(depth)
                map[key] = value
                skipWhitespace()
                when {
                    peek('}') -> {
                        pos++
                        return map
                    }
                    peek(',') -> {
                        pos++
                        skipWhitespace()
                        if (peek('}')) {
                            throw ParseException(
                                ERROR_MALFORMED_JSON,
                                "Trailing comma in JSON object at index $pos."
                            )
                        }
                    }
                    else -> throw ParseException(
                        ERROR_MALFORMED_JSON,
                        "Expected ',' or '}' in JSON object at index $pos."
                    )
                }
            }
        }

        private fun parseArray(depth: Int): List<Any?> {
            checkDepth(depth)
            expect('[')
            skipWhitespace()
            val list = mutableListOf<Any?>()
            if (peek(']')) {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue(depth))
                skipWhitespace()
                when {
                    peek(']') -> {
                        pos++
                        return list
                    }
                    peek(',') -> {
                        pos++
                        skipWhitespace()
                        if (peek(']')) {
                            throw ParseException(
                                ERROR_MALFORMED_JSON,
                                "Trailing comma in JSON array at index $pos."
                            )
                        }
                    }
                    else -> throw ParseException(
                        ERROR_MALFORMED_JSON,
                        "Expected ',' or ']' in JSON array at index $pos."
                    )
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch.code < 0x20 -> throw ParseException(
                        ERROR_MALFORMED_JSON,
                        "Unescaped control character U+${ch.code.toString(16).padStart(4, '0')} in string."
                    )
                    ch.isHighSurrogate() -> {
                        if (pos >= input.length || !input[pos].isLowSurrogate()) {
                            throw ParseException(
                                ERROR_INVALID_SURROGATE,
                                "Unpaired high surrogate in JSON string."
                            )
                        }
                        sb.append(ch)
                        sb.append(input[pos++])
                    }
                    ch.isLowSurrogate() -> {
                        throw ParseException(
                            ERROR_INVALID_SURROGATE,
                            "Unpaired low surrogate in JSON string."
                        )
                    }
                    ch == '\\' -> {
                        if (pos >= input.length) {
                            throw ParseException(ERROR_INVALID_ESCAPE, "Unterminated escape sequence.")
                        }
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> sb.append(parseUnicodeEscape())
                            else -> throw ParseException(
                                ERROR_INVALID_ESCAPE,
                                "Invalid escape sequence '\\$esc' at index ${pos - 1}."
                            )
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw ParseException(ERROR_MALFORMED_JSON, "Unterminated JSON string.")
        }

        private fun parseUnicodeEscape(): String {
            val first = readHexCodeUnit()
            if (first.isHighSurrogate()) {
                if (pos + 2 > input.length || input[pos] != '\\' || input[pos + 1] != 'u') {
                    throw ParseException(
                        ERROR_INVALID_SURROGATE,
                        "Unpaired high surrogate escape '\\u${first.code.toString(16).padStart(4, '0')}'."
                    )
                }
                pos += 2
                val second = readHexCodeUnit()
                if (!second.isLowSurrogate()) {
                    throw ParseException(
                        ERROR_INVALID_SURROGATE,
                        "High surrogate escape not followed by a valid low surrogate."
                    )
                }
                return "$first$second"
            }
            if (first.isLowSurrogate()) {
                throw ParseException(
                    ERROR_INVALID_SURROGATE,
                    "Unpaired low surrogate escape '\\u${first.code.toString(16).padStart(4, '0')}'."
                )
            }
            return first.toString()
        }

        private fun readHexCodeUnit(): Char {
            if (pos + 4 > input.length) {
                throw ParseException(ERROR_INVALID_ESCAPE, "Truncated unicode escape sequence.")
            }
            val hex = input.substring(pos, pos + 4)
            pos += 4
            var value = 0
            for (c in hex) {
                val digit = when (c) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    in 'A'..'F' -> c - 'A' + 10
                    else -> throw ParseException(
                        ERROR_INVALID_ESCAPE,
                        "Invalid hex digit '$c' in unicode escape '\\u$hex'."
                    )
                }
                value = (value shl 4) or digit
            }
            return value.toChar()
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek('-')) pos++

            if (pos >= input.length) {
                throw ParseException(ERROR_INVALID_NUMBER, "Incomplete JSON number at index $start.")
            }
            when (input[pos]) {
                '0' -> {
                    pos++
                    if (pos < input.length && input[pos] in '0'..'9') {
                        throw ParseException(ERROR_INVALID_NUMBER, "Leading zeros are invalid in JSON numbers.")
                    }
                }
                in '1'..'9' -> {
                    pos++
                    while (pos < input.length && input[pos] in '0'..'9') pos++
                }
                else -> throw ParseException(ERROR_INVALID_NUMBER, "Invalid JSON number at index $start.")
            }

            var isFractionOrExp = false
            if (pos < input.length && input[pos] == '.') {
                isFractionOrExp = true
                pos++
                if (pos >= input.length || input[pos] !in '0'..'9') {
                    throw ParseException(ERROR_INVALID_NUMBER, "Expected digit after decimal point.")
                }
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }

            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                isFractionOrExp = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                if (pos >= input.length || input[pos] !in '0'..'9') {
                    throw ParseException(ERROR_INVALID_NUMBER, "Expected digit in number exponent.")
                }
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }

            val token = input.substring(start, pos)
            return if (isFractionOrExp) {
                token.toDoubleOrNull()
                    ?: throw ParseException(ERROR_INVALID_NUMBER, "Invalid floating-point number '$token'.")
            } else {
                token.toLongOrNull() ?: token.toDouble()
            }
        }

        private fun parseLiteral(expected: String, value: Any?): Any? {
            if (!input.startsWith(expected, pos)) {
                throw ParseException(
                    ERROR_MALFORMED_JSON,
                    "Expected literal '$expected' at index $pos."
                )
            }
            pos += expected.length
            return value
        }

        private fun checkDepth(depth: Int) {
            if (depth > maxDepth) {
                throw ParseException(
                    ERROR_MAX_DEPTH_EXCEEDED,
                    "JSON nesting depth ($depth) exceeds maximum limit ($maxDepth)."
                )
            }
        }

        private fun skipWhitespace() {
            while (pos < input.length) {
                when (input[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        private fun expect(ch: Char) {
            if (pos >= input.length || input[pos] != ch) {
                throw ParseException(
                    ERROR_MALFORMED_JSON,
                    "Expected '$ch' at index $pos."
                )
            }
            pos++
        }

        private fun peek(ch: Char): Boolean = pos < input.length && input[pos] == ch
    }

    companion object {
        const val ERROR_PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE"
        const val ERROR_MAX_DEPTH_EXCEEDED = "MAX_DEPTH_EXCEEDED"
        const val ERROR_MALFORMED_JSON = "MALFORMED_JSON"
        const val ERROR_TRAILING_CONTENT = "TRAILING_CONTENT"
        const val ERROR_DUPLICATE_KEY = "DUPLICATE_KEY"
        const val ERROR_INVALID_ESCAPE = "INVALID_ESCAPE"
        const val ERROR_INVALID_SURROGATE = "INVALID_SURROGATE"
        const val ERROR_INVALID_NUMBER = "INVALID_NUMBER"
        const val ERROR_INVALID_TYPE = "INVALID_TYPE"
        const val ERROR_MISSING_FIELD = "MISSING_FIELD"
        const val ERROR_BLANK_FIELD = "BLANK_FIELD"
        const val ERROR_FIELD_TOO_LONG = "FIELD_TOO_LONG"
        const val ERROR_UNKNOWN_FIELD = "UNKNOWN_FIELD"
        const val ERROR_FORBIDDEN_FIELD = "FORBIDDEN_FIELD"
        const val ERROR_INVALID_INTENT = "INVALID_INTENT"
        const val ERROR_EMPTY_STEPS = "EMPTY_STEPS"
        const val ERROR_TOO_MANY_STEPS = "TOO_MANY_STEPS"
        const val ERROR_DUPLICATE_STEP_ID = "DUPLICATE_STEP_ID"
        const val ERROR_UNKNOWN_STEP_TYPE = "UNKNOWN_STEP_TYPE"
        const val ERROR_UNEXPECTED_FAILURE = "UNEXPECTED_PARSER_FAILURE"

        private const val MAX_INTENT_LENGTH = 64
        private const val MAX_STEP_TYPE_LENGTH = 64

        private val ALLOWED_TOP_LEVEL_KEYS = setOf(
            PlanJsonEncoder.FIELD_PLAN_ID,
            PlanJsonEncoder.FIELD_GOAL,
            PlanJsonEncoder.FIELD_INTENT,
            PlanJsonEncoder.FIELD_TARGET_APP_ID,
            PlanJsonEncoder.FIELD_STEPS
        )

        private val OPEN_APP_KEYS = setOf(
            PlanJsonEncoder.FIELD_STEP_ID,
            PlanJsonEncoder.FIELD_STEP_TYPE,
            PlanJsonEncoder.FIELD_APP_ID
        )

        private val SEARCH_KEYS = setOf(
            PlanJsonEncoder.FIELD_STEP_ID,
            PlanJsonEncoder.FIELD_STEP_TYPE,
            PlanJsonEncoder.FIELD_APP_ID,
            PlanJsonEncoder.FIELD_QUERY
        )

        private val NAVIGATE_KEYS = setOf(
            PlanJsonEncoder.FIELD_STEP_ID,
            PlanJsonEncoder.FIELD_STEP_TYPE,
            PlanJsonEncoder.FIELD_APP_ID,
            PlanJsonEncoder.FIELD_DESTINATION
        )

        private val GO_BACK_KEYS = setOf(
            PlanJsonEncoder.FIELD_STEP_ID,
            PlanJsonEncoder.FIELD_STEP_TYPE
        )

        private val FORBIDDEN_KEYS = setOf(
            "estimatedActionCost",
            "estimatedStateChangingActions",
            "requiresUserConfirmation",
            "executableCode",
            "shellCommand",
            "arbitraryIntent"
        )
    }
}
