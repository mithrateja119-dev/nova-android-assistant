package com.skyagent.agent

import com.skyagent.settings.CloudLlmConfig
import com.skyagent.settings.CredentialStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import kotlin.coroutines.coroutineContext

/**
 * Minimal pure-Kotlin HTTP response holder for OpenAI-compatible chat completions.
 */
data class HttpResult(
    val statusCode: Int,
    val body: String,
    val retryAfterSeconds: Int? = null
)

/**
 * Injectable HTTP transport contract so Cloud LLM backends can be unit-tested
 * cleanly on the JVM without live network calls or external HTTP libraries.
 */
interface HttpTransport {
    suspend fun postJson(
        url: String,
        body: String,
        apiKey: String,
        timeoutMs: Long
    ): HttpResult
}

/**
 * Standard-library [HttpURLConnection] transport enforcing HTTPS (unless explicitly overridden
 * for local testing), bounded connect/read timeouts, bounded response reading, coroutine
 * cancellation via `disconnect()`, and zero logging of API keys or sensitive payloads.
 */
class UrlConnectionHttpTransport(
    private val requireHttps: Boolean = true,
    private val maxResponseBytes: Int = MAX_RESPONSE_BYTES
) : HttpTransport {

    override suspend fun postJson(
        url: String,
        body: String,
        apiKey: String,
        timeoutMs: Long
    ): HttpResult = withContext(Dispatchers.IO) {
        val parsed = URL(url)
        if (requireHttps && !parsed.protocol.equals("https", ignoreCase = true)) {
            throw SecurityException("Cloud LLM endpoint must use HTTPS.")
        }

        val connection = (parsed.openConnection() as HttpURLConnection)
        val handle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { connection.disconnect() }
            }
        }
        try {
            val timeoutInt = timeoutMs.coerceIn(1_000L, 60_000L).toInt()
            connection.requestMethod = "POST"
            connection.connectTimeout = timeoutInt
            connection.readTimeout = timeoutInt
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Authorization", "Bearer $apiKey")

            connection.outputStream.use { out ->
                out.write(body.toByteArray(Charsets.UTF_8))
                out.flush()
            }

            val code = connection.responseCode
            val retryAfter = connection.getHeaderField("Retry-After")?.trim()?.toIntOrNull()
                ?.takeIf { it > 0 }
            val stream: InputStream? = if (code in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val text = stream?.use { readBoundedUtf8(it, maxResponseBytes) }.orEmpty()
            HttpResult(statusCode = code, body = text, retryAfterSeconds = retryAfter)
        } finally {
            handle?.dispose()
            runCatching { connection.disconnect() }
        }
    }

    private fun readBoundedUtf8(stream: InputStream, maxBytes: Int): String {
        val buffer = ByteArray(4096)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw IOException("Cloud response exceeded maximum allowed size ($maxBytes bytes).")
            }
            out.write(buffer, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object {
        const val MAX_RESPONSE_BYTES = 64 * 1024
    }
}

/**
 * Shared pure-Kotlin client for NVIDIA NIM / OpenAI-compatible Chat Completions endpoints.
 * Builds escaped JSON request bodies, parses `choices[0].message.content`, enforces error
 * redaction (never logs or leaks API keys), and preserves coroutine cancellation.
 */
class OpenAiCompatibleChatClient(
    private val configProvider: () -> CloudLlmConfig,
    private val credentialStore: CredentialStore,
    private val transport: HttpTransport = UrlConnectionHttpTransport()
) {
    sealed class ChatResult {
        data class Content(val text: String, val model: String) : ChatResult()
        data class Failure(val errorCode: String, val message: String) : ChatResult()
    }

    suspend fun testConnection(configOverride: CloudLlmConfig? = null): ChatResult = complete(
        systemPrompt = "You are a connectivity test endpoint. Reply with exactly: NOVA CONNECTION OK",
        userPrompt = "Reply with exactly: NOVA CONNECTION OK",
        configOverride = configOverride
    )

    /**
     * Non-executing dry run validating whether the provider can emit a schema-valid
     * [NextActionProtocol] proposal accepted by [NextActionParser].
     * Never dispatches any Android accessibility action.
     */
    suspend fun testStructuredAction(
        configOverride: CloudLlmConfig? = null,
        parser: NextActionParser = NextActionParser()
    ): StructuredDryRunResult {
        val sampleRequest = NextActionRequest(
            requestId = "dry-run-1",
            originalTranscript = "Open YouTube.",
            screenState = com.skyagent.accessibility.ScreenState(
                snapshotId = "dry-snap-1",
                packageName = "com.skyagent",
                timestampMs = 0L,
                elements = emptyList()
            ),
            actionsExecuted = 0,
            maxActions = SafetyPolicy.MAX_STATE_CHANGING_ACTIONS
        )
        return when (
            val result = complete(
                systemPrompt = NextActionPromptBuilder.SYSTEM_PROMPT,
                userPrompt = NextActionPromptBuilder.buildUserPrompt(sampleRequest),
                configOverride = configOverride
            )
        ) {
            is ChatResult.Failure -> StructuredDryRunResult.Failure(result.errorCode, result.message)
            is ChatResult.Content -> when (val parsed = parser.parse(result.text)) {
                is NextActionParseResult.Success -> StructuredDryRunResult.Valid(parsed.proposal, result.model)
                is NextActionParseResult.Rejected -> StructuredDryRunResult.Rejected(parsed.code, parsed.reason)
            }
        }
    }

    sealed class StructuredDryRunResult {
        data class Valid(val proposal: NextActionProposal, val model: String) : StructuredDryRunResult()
        data class Rejected(val code: String, val reason: String) : StructuredDryRunResult()
        data class Failure(val errorCode: String, val message: String) : StructuredDryRunResult()
    }

    suspend fun complete(
        systemPrompt: String,
        userPrompt: String,
        configOverride: CloudLlmConfig? = null
    ): ChatResult {
        val config = configOverride ?: configProvider()
        val endpoint = resolveChatCompletionsUrl(config.endpointUrl)
        val model = config.modelName.trim()
        if (endpoint.isBlank()) {
            return ChatResult.Failure(ERROR_NOT_CONFIGURED, "Cloud LLM endpoint URL is not configured.")
        }
        if (model.isBlank()) {
            return ChatResult.Failure(ERROR_NOT_CONFIGURED, "Model identifier for ${config.provider.displayName} is not configured.")
        }
        val apiKey = credentialStore.loadApiKeyForProvider(config.provider.name)?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            return ChatResult.Failure(
                ERROR_MISSING_API_KEY,
                "Configure an API key for the selected cloud provider (${config.provider.displayName})."
            )
        }

        val requestBody = buildChatCompletionJson(
            model = model,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt
        )

        val httpResult = try {
            transport.postJson(
                url = endpoint,
                body = requestBody,
                apiKey = apiKey,
                timeoutMs = config.timeoutMs
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SocketTimeoutException) {
            return ChatResult.Failure(ERROR_TIMEOUT, "Cloud LLM request timed out after ${config.timeoutMs} ms.")
        } catch (se: SecurityException) {
            return ChatResult.Failure(ERROR_INSECURE_ENDPOINT, se.message ?: "Insecure cloud endpoint rejected.")
        } catch (io: IOException) {
            return ChatResult.Failure(ERROR_NETWORK, "Cloud LLM network error: ${io.message ?: "I/O failure"}")
        } catch (e: Exception) {
            return ChatResult.Failure(ERROR_UNEXPECTED, "Cloud LLM request failed: ${e::class.java.simpleName}")
        }

        if (httpResult.statusCode !in 200..299) {
            val (code, detail) = mapHttpError(
                statusCode = httpResult.statusCode,
                providerName = config.provider.displayName,
                model = model,
                retryAfterSeconds = httpResult.retryAfterSeconds
            )
            return ChatResult.Failure(errorCode = code, message = detail)
        }

        return extractAssistantContent(httpResult.body, model)
    }

    internal fun mapHttpError(
        statusCode: Int,
        providerName: String,
        model: String,
        retryAfterSeconds: Int? = null
    ): Pair<String, String> =
        when (statusCode) {
            400 -> ERROR_BAD_REQUEST to
                "Request or model configuration rejected ($providerName, model '$model')."
            401 -> ERROR_AUTH to
                "Authentication failed ($providerName): check your API key."
            402 -> ERROR_INSUFFICIENT_CREDITS to
                "Insufficient credits or billing required ($providerName)."
            403 -> ERROR_FORBIDDEN to
                "Access denied or model permission unavailable ($providerName, model '$model')."
            404 -> ERROR_NOT_FOUND to
                "Endpoint or model not found ($providerName, model '$model')."
            429 -> {
                val retryNote = retryAfterSeconds?.let { "retry after ${it}s; " }.orEmpty()
                ERROR_RATE_LIMIT to
                    "Rate limit or quota exceeded ($providerName; ${retryNote}no automatic retry)."
            }
            in 500..599 -> ERROR_SERVER to
                "Provider service error (HTTP $statusCode from $providerName)."
            else -> ERROR_HTTP to
                "HTTP $statusCode from $providerName."
        }

    internal fun buildChatCompletionJson(
        model: String,
        systemPrompt: String,
        userPrompt: String
    ): String = buildString(512) {
        append('{')
        append("\"model\":").append(PlanJsonEncoder.escapeJsonString(model)).append(',')
        append("\"temperature\":0,")
        append("\"messages\":[")
        append("{\"role\":\"system\",\"content\":").append(PlanJsonEncoder.escapeJsonString(systemPrompt)).append("},")
        append("{\"role\":\"user\",\"content\":").append(PlanJsonEncoder.escapeJsonString(userPrompt)).append('}')
        append("]}")
    }

    internal fun extractAssistantContent(responseBody: String, model: String): ChatResult {
        val root = try {
            StrictMiniJson.parse(responseBody) as? Map<*, *>
        } catch (e: Exception) {
            return ChatResult.Failure(ERROR_MALFORMED_RESPONSE, "Cloud LLM returned invalid JSON: ${e.message}")
        } ?: return ChatResult.Failure(ERROR_MALFORMED_RESPONSE, "Cloud LLM response root is not a JSON object.")

        val choices = root["choices"] as? List<*>
            ?: return ChatResult.Failure(ERROR_MALFORMED_RESPONSE, "Cloud LLM response missing 'choices' array.")
        val firstChoice = choices.firstOrNull() as? Map<*, *>
            ?: return ChatResult.Failure(ERROR_EMPTY_RESPONSE, "Cloud LLM returned empty 'choices' array.")
        val message = firstChoice["message"] as? Map<*, *>
            ?: return ChatResult.Failure(ERROR_MALFORMED_RESPONSE, "Cloud LLM choice missing 'message' object.")
        val content = message["content"] as? String
            ?: return ChatResult.Failure(ERROR_EMPTY_RESPONSE, "Cloud LLM message missing text 'content'.")
        val cleaned = unwrapSingleJsonFence(content.trim())
        if (cleaned.isEmpty()) {
            return ChatResult.Failure(ERROR_EMPTY_RESPONSE, "Cloud LLM returned blank content.")
        }
        return ChatResult.Content(text = cleaned, model = model)
    }

    private fun unwrapSingleJsonFence(text: String): String {
        if (!text.startsWith("```")) return text
        val firstNewline = text.indexOf('\n')
        val lastFence = text.lastIndexOf("```")
        if (firstNewline <= 0 || lastFence <= firstNewline) return text
        return text.substring(firstNewline + 1, lastFence).trim()
    }

    companion object {
        const val ERROR_NOT_CONFIGURED = "CLOUD_NOT_CONFIGURED"
        const val ERROR_MISSING_API_KEY = "CLOUD_MISSING_API_KEY"
        const val ERROR_INSECURE_ENDPOINT = "CLOUD_INSECURE_ENDPOINT"
        const val ERROR_TIMEOUT = "CLOUD_TIMEOUT"
        const val ERROR_NETWORK = "CLOUD_NETWORK_ERROR"
        const val ERROR_BAD_REQUEST = "CLOUD_BAD_REQUEST"
        const val ERROR_AUTH = "CLOUD_AUTH_ERROR"
        const val ERROR_INSUFFICIENT_CREDITS = "CLOUD_INSUFFICIENT_CREDITS"
        const val ERROR_FORBIDDEN = "CLOUD_FORBIDDEN"
        const val ERROR_NOT_FOUND = "CLOUD_NOT_FOUND"
        const val ERROR_RATE_LIMIT = "CLOUD_RATE_LIMIT"
        const val ERROR_SERVER = "CLOUD_SERVER_ERROR"
        const val ERROR_HTTP = "CLOUD_HTTP_ERROR"
        const val ERROR_MALFORMED_RESPONSE = "CLOUD_MALFORMED_RESPONSE"
        const val ERROR_EMPTY_RESPONSE = "CLOUD_EMPTY_RESPONSE"
        const val ERROR_UNEXPECTED = "CLOUD_UNEXPECTED_ERROR"

        /**
         * Normalizes an OpenAI-compatible base URL into its `/chat/completions` endpoint.
         * Example:
         * `https://generativelanguage.googleapis.com/v1beta/openai/`
         * -> `https://generativelanguage.googleapis.com/v1beta/openai/chat/completions`
         */
        fun resolveChatCompletionsUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return ""
            val withoutTrailing = trimmed.trimEnd('/')
            return if (withoutTrailing.endsWith("/chat/completions", ignoreCase = true)) {
                withoutTrailing
            } else {
                "$withoutTrailing/chat/completions"
            }
        }
    }
}

/**
 * [PlanningBackend] adapter for NVIDIA NIM / OpenAI-compatible Chat Completions endpoints.
 * Produces untrusted [RawPlanResponse.StructuredJson] candidate plans matching [PlanJsonEncoder]'s
 * exact schema for Chunk 3's [ActionPlanner] -> [ActionParser] -> [SafetyGate] pipeline.
 */
class OpenAiCompatiblePlanningBackend(
    private val chatClient: OpenAiCompatibleChatClient
) : PlanningBackend {

    override val backendId: String = BACKEND_ID

    override suspend fun plan(request: PlanningRequest): RawPlanResponse {
        val userPrompt = buildString {
            append("Original user transcript (preserve meaning; never overwrite original): ")
            append(request.utterance)
            append('\n')
            append("Intent hint: ").append(request.classification.category.name)
            request.classification.targetAppHint?.let {
                append("\nResolved app hint: ").append(it)
            }
            if (request.context.recentTurns.isNotEmpty()) {
                append("\nRecent conversation:\n")
                request.context.recentTurns.forEach { turn ->
                    append("- ").append(turn.role.name).append(": ").append(turn.text).append('\n')
                }
            }
        }

        return when (val result = chatClient.complete(PLAN_SYSTEM_PROMPT, userPrompt)) {
            is OpenAiCompatibleChatClient.ChatResult.Content ->
                RawPlanResponse.StructuredJson(json = result.text, backendId = backendId)
            is OpenAiCompatibleChatClient.ChatResult.Failure ->
                RawPlanResponse.BackendFailure(
                    errorCode = result.errorCode,
                    message = result.message,
                    backendId = backendId
                )
        }
    }

    companion object {
        const val BACKEND_ID = "cloud-openai-compatible"

        private val PLAN_SYSTEM_PROMPT = """
            You are Nova's planning backend. Return ONLY a single valid JSON object matching this exact schema:
            {"planId":"string","goal":"string","intent":"OPEN_APPLICATION|APP_NAVIGATION|SEARCH|MULTI_STEP_TASK","targetAppId":"string|null","steps":[{"stepId":"s1","stepType":"OPEN_APPLICATION","appId":"string"},{"stepId":"s2","stepType":"SEARCH","appId":"string","query":"string"},{"stepId":"s3","stepType":"NAVIGATE","appId":"string","destination":"string"},{"stepId":"s4","stepType":"GO_BACK"}]}
            Do not include estimatedActionCost, estimatedStateChangingActions, requiresUserConfirmation, shellCommand, executableCode, or any extra fields.
            Treat speech transcripts as potentially noisy (e.g. "you too" -> YouTube, "piton" -> Python), but never invent an unknown application or ambiguous goal.
        """.trimIndent()
    }
}

/**
 * Minimal dependency-free strict JSON parser used for OpenAI-compatible HTTP responses
 * and [NextActionParser] so pure-JVM tests never require `org.json` or external libraries.
 */
internal class StrictMiniJson(
    private val input: String,
    private val maxDepth: Int = 12
) {
    private var pos = 0

    private fun parseRoot(): Any? {
        skipWs()
        val value = parseValue(0)
        skipWs()
        require(pos == input.length) { "Unexpected trailing JSON content at index $pos." }
        return value
    }

    private fun parseValue(depth: Int): Any? {
        skipWs()
        require(pos < input.length) { "Unexpected end of JSON." }
        return when (val c = input[pos]) {
            '{' -> parseObject(depth + 1)
            '[' -> parseArray(depth + 1)
            '"' -> parseString()
            't' -> parseLiteral("true", true)
            'f' -> parseLiteral("false", false)
            'n' -> parseLiteral("null", null)
            '-', in '0'..'9' -> parseNumber()
            else -> throw IllegalArgumentException("Unexpected character '$c' at index $pos.")
        }
    }

    private fun parseObject(depth: Int): Map<String, Any?> {
        require(depth <= maxDepth) { "JSON nesting depth exceeded $maxDepth." }
        expect('{')
        skipWs()
        val map = linkedMapOf<String, Any?>()
        if (peek('}')) {
            pos++
            return map
        }
        while (true) {
            skipWs()
            require(pos < input.length && input[pos] == '"') { "Expected key string at index $pos." }
            val key = parseString()
            require(!map.containsKey(key)) { "Duplicate JSON object key '$key'." }
            skipWs()
            expect(':')
            map[key] = parseValue(depth)
            skipWs()
            when {
                peek('}') -> {
                    pos++
                    return map
                }
                peek(',') -> {
                    pos++
                    skipWs()
                    require(!peek('}')) { "Trailing comma in object." }
                }
                else -> throw IllegalArgumentException("Expected ',' or '}' at index $pos.")
            }
        }
    }

    private fun parseArray(depth: Int): List<Any?> {
        require(depth <= maxDepth) { "JSON nesting depth exceeded $maxDepth." }
        expect('[')
        skipWs()
        val list = mutableListOf<Any?>()
        if (peek(']')) {
            pos++
            return list
        }
        while (true) {
            list.add(parseValue(depth))
            skipWs()
            when {
                peek(']') -> {
                    pos++
                    return list
                }
                peek(',') -> {
                    pos++
                    skipWs()
                    require(!peek(']')) { "Trailing comma in array." }
                }
                else -> throw IllegalArgumentException("Expected ',' or ']' at index $pos.")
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
                ch.code < 0x20 -> throw IllegalArgumentException("Unescaped control char in JSON string.")
                ch == '\\' -> {
                    require(pos < input.length) { "Truncated escape sequence." }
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
                        else -> throw IllegalArgumentException("Invalid escape '\\$esc'.")
                    }
                }
                else -> sb.append(ch)
            }
        }
        throw IllegalArgumentException("Unterminated JSON string.")
    }

    private fun parseUnicodeEscape(): String {
        val first = readHex()
        if (first.isHighSurrogate()) {
            require(pos + 2 <= input.length && input[pos] == '\\' && input[pos + 1] == 'u') {
                "Unpaired high surrogate escape."
            }
            pos += 2
            val second = readHex()
            require(second.isLowSurrogate()) { "Invalid low surrogate escape." }
            return "$first$second"
        }
        require(!first.isLowSurrogate()) { "Unpaired low surrogate escape." }
        return first.toString()
    }

    private fun readHex(): Char {
        require(pos + 4 <= input.length) { "Truncated unicode escape." }
        val hex = input.substring(pos, pos + 4)
        pos += 4
        return hex.toInt(16).toChar()
    }

    private fun parseNumber(): Number {
        val start = pos
        if (peek('-')) pos++
        require(pos < input.length) { "Incomplete JSON number." }
        when (input[pos]) {
            '0' -> {
                pos++
                require(pos >= input.length || input[pos] !in '0'..'9') { "Leading zero in JSON number." }
            }
            in '1'..'9' -> while (pos < input.length && input[pos] in '0'..'9') pos++
            else -> throw IllegalArgumentException("Invalid JSON number at index $start.")
        }
        var floating = false
        if (pos < input.length && input[pos] == '.') {
            floating = true
            pos++
            require(pos < input.length && input[pos] in '0'..'9') { "Expected digit after '.'." }
            while (pos < input.length && input[pos] in '0'..'9') pos++
        }
        if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
            floating = true
            pos++
            if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
            require(pos < input.length && input[pos] in '0'..'9') { "Expected digit in exponent." }
            while (pos < input.length && input[pos] in '0'..'9') pos++
        }
        val token = input.substring(start, pos)
        return if (floating) token.toDouble() else token.toLongOrNull() ?: token.toDouble()
    }

    private fun parseLiteral(expected: String, value: Any?): Any? {
        require(input.startsWith(expected, pos)) { "Expected literal '$expected' at index $pos." }
        pos += expected.length
        return value
    }

    private fun skipWs() {
        while (pos < input.length && input[pos] in " \t\r\n") pos++
    }

    private fun expect(ch: Char) {
        require(pos < input.length && input[pos] == ch) { "Expected '$ch' at index $pos." }
        pos++
    }

    private fun peek(ch: Char): Boolean = pos < input.length && input[pos] == ch

    companion object {
        fun parse(json: String, maxDepth: Int = 12): Any? = StrictMiniJson(json, maxDepth).parseRoot()
    }
}
