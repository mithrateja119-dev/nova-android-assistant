package com.skyagent.agent

import com.skyagent.settings.CloudLlmConfig
import com.skyagent.settings.CredentialStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class OpenAiCompatiblePlanningBackendTest {

    private val fakeApiKey = "test-secret-key-do-not-leak"

    private class InMemoryCredentialStore(initial: String? = null) : CredentialStore {
        private var key: String? = initial
        override fun saveApiKey(apiKey: String): Result<Unit> {
            key = apiKey.trim()
            return Result.success(Unit)
        }
        override fun loadApiKey(): String? = key
        override fun clearApiKey(): Result<Unit> {
            key = null
            return Result.success(Unit)
        }
    }

    private fun sampleRequest(utterance: String = "Open YouTube"): PlanningRequest =
        PlanningRequest(
            requestId = "req-cloud-1",
            turnGeneration = 1L,
            utterance = utterance,
            classification = IntentClassification(
                category = IntentCategory.OPEN_APPLICATION,
                routingTier = RoutingTier.DIRECT_DETERMINISTIC,
                targetAppHint = "com.google.android.youtube",
                confidenceReason = "Matched open command."
            ),
            context = PlanningContext("sess-1", emptyList(), emptySet())
        )

    @Test
    fun returnsStructuredJsonFromValidOpenAiResponseAndUnwrapsFence() = runTest {
        var capturedUrl = ""
        var capturedBody = ""
        var capturedKey = ""
        val transport = object : HttpTransport {
            override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult {
                capturedUrl = url
                capturedBody = body
                capturedKey = apiKey
                val inner = """```json\n{\"planId\":\"p1\",\"goal\":\"Open YouTube\",\"intent\":\"OPEN_APPLICATION\",\"targetAppId\":\"com.google.android.youtube\",\"steps\":[{\"stepId\":\"s1\",\"stepType\":\"OPEN_APPLICATION\",\"appId\":\"com.google.android.youtube\"}]}\n```"""
                return HttpResult(
                    statusCode = 200,
                    body = """{"choices":[{"message":{"role":"assistant","content":"$inner"}}]}"""
                )
            }
        }
        val client = OpenAiCompatibleChatClient(
            configProvider = {
                CloudLlmConfig(
                    endpointUrl = "https://example.invalid/v1/chat/completions",
                    modelName = "meta/llama-test"
                )
            },
            credentialStore = InMemoryCredentialStore(fakeApiKey),
            transport = transport
        )
        val backend = OpenAiCompatiblePlanningBackend(client)

        val response = backend.plan(sampleRequest())
        assertTrue(response is RawPlanResponse.StructuredJson)
        assertEquals("https://example.invalid/v1/chat/completions", capturedUrl)
        assertEquals(fakeApiKey, capturedKey)
        assertTrue(capturedBody.contains("meta/llama-test"))
        assertFalse("Request body must never embed API key", capturedBody.contains(fakeApiKey))

        val parsed = ActionParser().parse((response as RawPlanResponse.StructuredJson).json)
        assertTrue(parsed is PlanParseResult.Success)
    }

    @Test
    fun rejectsMissingConfigMissingKeyHttpErrorsTimeoutsAndNetworkErrorsWithoutLeakingKey() = runTest {
        val noModelClient = OpenAiCompatibleChatClient(
            configProvider = { CloudLlmConfig(modelName = "") },
            credentialStore = InMemoryCredentialStore(fakeApiKey),
            transport = object : HttpTransport {
                override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult =
                    error("Should not be called")
            }
        )
        val noModelRes = OpenAiCompatiblePlanningBackend(noModelClient).plan(sampleRequest())
        assertTrue(noModelRes is RawPlanResponse.BackendFailure)
        assertEquals(OpenAiCompatibleChatClient.ERROR_NOT_CONFIGURED, (noModelRes as RawPlanResponse.BackendFailure).errorCode)

        val noKeyClient = OpenAiCompatibleChatClient(
            configProvider = { CloudLlmConfig(modelName = "test-model") },
            credentialStore = InMemoryCredentialStore(null),
            transport = object : HttpTransport {
                override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult =
                    error("Should not be called")
            }
        )
        val noKeyRes = OpenAiCompatiblePlanningBackend(noKeyClient).plan(sampleRequest())
        assertTrue(noKeyRes is RawPlanResponse.BackendFailure)
        assertEquals(OpenAiCompatibleChatClient.ERROR_MISSING_API_KEY, (noKeyRes as RawPlanResponse.BackendFailure).errorCode)

        val authFailClient = OpenAiCompatibleChatClient(
            configProvider = { CloudLlmConfig(modelName = "test-model") },
            credentialStore = InMemoryCredentialStore(fakeApiKey),
            transport = object : HttpTransport {
                override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult =
                    HttpResult(401, """{"error":"bad key $fakeApiKey"}""")
            }
        )
        val authRes = OpenAiCompatiblePlanningBackend(authFailClient).plan(sampleRequest())
        assertTrue(authRes is RawPlanResponse.BackendFailure)
        assertEquals(OpenAiCompatibleChatClient.ERROR_AUTH, (authRes as RawPlanResponse.BackendFailure).errorCode)
        assertFalse(authRes.message.contains(fakeApiKey))

        val timeoutClient = OpenAiCompatibleChatClient(
            configProvider = { CloudLlmConfig(modelName = "test-model") },
            credentialStore = InMemoryCredentialStore(fakeApiKey),
            transport = object : HttpTransport {
                override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult =
                    throw SocketTimeoutException("Timed out")
            }
        )
        assertEquals(
            OpenAiCompatibleChatClient.ERROR_TIMEOUT,
            (OpenAiCompatiblePlanningBackend(timeoutClient).plan(sampleRequest()) as RawPlanResponse.BackendFailure).errorCode
        )

        val ioClient = OpenAiCompatibleChatClient(
            configProvider = { CloudLlmConfig(modelName = "test-model") },
            credentialStore = InMemoryCredentialStore(fakeApiKey),
            transport = object : HttpTransport {
                override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult =
                    throw IOException("No internet")
            }
        )
        assertEquals(
            OpenAiCompatibleChatClient.ERROR_NETWORK,
            (OpenAiCompatiblePlanningBackend(ioClient).plan(sampleRequest()) as RawPlanResponse.BackendFailure).errorCode
        )

        val malformedClient = OpenAiCompatibleChatClient(
            configProvider = { CloudLlmConfig(modelName = "test-model") },
            credentialStore = InMemoryCredentialStore(fakeApiKey),
            transport = object : HttpTransport {
                override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult =
                    HttpResult(200, "not-json")
            }
        )
        assertEquals(
            OpenAiCompatibleChatClient.ERROR_MALFORMED_RESPONSE,
            (OpenAiCompatiblePlanningBackend(malformedClient).plan(sampleRequest()) as RawPlanResponse.BackendFailure).errorCode
        )
    }

    @Test
    fun resolvesGeminiBaseUrlPreservesNvidiaUrlAndIsolatesProviderKeys() = runTest {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            OpenAiCompatibleChatClient.resolveChatCompletionsUrl(
                "https://generativelanguage.googleapis.com/v1beta/openai/"
            )
        )
        assertEquals(
            "https://integrate.api.nvidia.com/v1/chat/completions",
            OpenAiCompatibleChatClient.resolveChatCompletionsUrl(
                "https://integrate.api.nvidia.com/v1/chat/completions"
            )
        )

        val scopedKeys = mutableMapOf<String, String>()
        val store = object : CredentialStore {
            override fun saveApiKey(apiKey: String) = saveApiKeyForProvider("NVIDIA_NIM", apiKey)
            override fun loadApiKey() = loadApiKeyForProvider("NVIDIA_NIM")
            override fun clearApiKey() = clearApiKeyForProvider("NVIDIA_NIM")
            override fun saveApiKeyForProvider(providerId: String, apiKey: String): Result<Unit> {
                scopedKeys[providerId] = apiKey
                return Result.success(Unit)
            }
            override fun loadApiKeyForProvider(providerId: String): String? = scopedKeys[providerId]
            override fun clearApiKeyForProvider(providerId: String): Result<Unit> {
                scopedKeys.remove(providerId)
                return Result.success(Unit)
            }
        }
        store.saveApiKeyForProvider(com.skyagent.settings.CloudProvider.GEMINI_AI_STUDIO.name, "gemini-key")
        store.saveApiKeyForProvider(com.skyagent.settings.CloudProvider.NVIDIA_NIM.name, "nvidia-key")
        assertEquals("gemini-key", store.loadApiKeyForProvider(com.skyagent.settings.CloudProvider.GEMINI_AI_STUDIO.name))
        assertEquals("nvidia-key", store.loadApiKeyForProvider(com.skyagent.settings.CloudProvider.NVIDIA_NIM.name))

        var requestedUrl = ""
        val client = OpenAiCompatibleChatClient(
            configProvider = {
                CloudLlmConfig(provider = com.skyagent.settings.CloudProvider.GEMINI_AI_STUDIO)
            },
            credentialStore = store,
            transport = object : HttpTransport {
                override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult {
                    requestedUrl = url
                    assertEquals("gemini-key", apiKey)
                    return HttpResult(200, """{"choices":[{"message":{"role":"assistant","content":"OK"}}]}""")
                }
            }
        )
        val testRes = client.testConnection()
        assertTrue(testRes is OpenAiCompatibleChatClient.ChatResult.Content)
        assertEquals("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", requestedUrl)
        assertEquals("OK", (testRes as OpenAiCompatibleChatClient.ChatResult.Content).text)

        // Verify 400 / 403 / 429 / 503 diagnostics map accurately without key leakage.
        assertEquals(OpenAiCompatibleChatClient.ERROR_BAD_REQUEST, client.mapHttpError(400, "Gemini", "gemini-3.5-flash-lite").first)
        assertEquals(OpenAiCompatibleChatClient.ERROR_FORBIDDEN, client.mapHttpError(403, "Gemini", "gemini-3.5-flash-lite").first)
        assertEquals(OpenAiCompatibleChatClient.ERROR_RATE_LIMIT, client.mapHttpError(429, "Gemini", "gemini-3.5-flash-lite").first)
        assertEquals(OpenAiCompatibleChatClient.ERROR_SERVER, client.mapHttpError(503, "Gemini", "gemini-3.5-flash-lite").first)
    }

    @Test
    fun groqUrlResolutionCredentialIsolationConnectionTestAndRateLimitHandling() = runTest {
        assertEquals(
            "https://api.groq.com/openai/v1/chat/completions",
            OpenAiCompatibleChatClient.resolveChatCompletionsUrl(
                com.skyagent.settings.CloudProvider.GROQ.defaultBaseUrl
            )
        )
        assertEquals("openai/gpt-oss-20b", com.skyagent.settings.CloudProvider.GROQ.defaultModelName)

        val scopedKeys = mutableMapOf<String, String>()
        val store = object : CredentialStore {
            override fun saveApiKey(apiKey: String) = saveApiKeyForProvider("NVIDIA_NIM", apiKey)
            override fun loadApiKey() = loadApiKeyForProvider("NVIDIA_NIM")
            override fun clearApiKey() = clearApiKeyForProvider("NVIDIA_NIM")
            override fun saveApiKeyForProvider(providerId: String, apiKey: String): Result<Unit> {
                scopedKeys[providerId] = apiKey
                return Result.success(Unit)
            }
            override fun loadApiKeyForProvider(providerId: String): String? = scopedKeys[providerId]
            override fun clearApiKeyForProvider(providerId: String): Result<Unit> {
                scopedKeys.remove(providerId)
                return Result.success(Unit)
            }
        }
        store.saveApiKeyForProvider(com.skyagent.settings.CloudProvider.GEMINI_AI_STUDIO.name, "g-key")
        store.saveApiKeyForProvider(com.skyagent.settings.CloudProvider.GROQ.name, "groq-key")
        store.saveApiKeyForProvider(com.skyagent.settings.CloudProvider.NVIDIA_NIM.name, "nv-key")
        assertEquals("g-key", store.loadApiKeyForProvider(com.skyagent.settings.CloudProvider.GEMINI_AI_STUDIO.name))
        assertEquals("groq-key", store.loadApiKeyForProvider(com.skyagent.settings.CloudProvider.GROQ.name))
        assertEquals("nv-key", store.loadApiKeyForProvider(com.skyagent.settings.CloudProvider.NVIDIA_NIM.name))

        var requestedUrl = ""
        var nextResult = HttpResult(200, """{"choices":[{"message":{"role":"assistant","content":"OK"}}]}""")
        val client = OpenAiCompatibleChatClient(
            configProvider = { CloudLlmConfig(provider = com.skyagent.settings.CloudProvider.GROQ) },
            credentialStore = store,
            transport = object : HttpTransport {
                override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult {
                    requestedUrl = url
                    assertEquals("groq-key", apiKey)
                    assertTrue(body.contains("openai/gpt-oss-20b"))
                    return nextResult
                }
            }
        )

        val ok = client.testConnection()
        assertTrue(ok is OpenAiCompatibleChatClient.ChatResult.Content)
        assertEquals("https://api.groq.com/openai/v1/chat/completions", requestedUrl)

        nextResult = HttpResult(400, """{"error":"invalid model"}""")
        val badModel = client.testConnection() as OpenAiCompatibleChatClient.ChatResult.Failure
        assertEquals(OpenAiCompatibleChatClient.ERROR_BAD_REQUEST, badModel.errorCode)

        nextResult = HttpResult(401, """{"error":"bad key groq-key"}""")
        val badKey = client.testConnection() as OpenAiCompatibleChatClient.ChatResult.Failure
        assertEquals(OpenAiCompatibleChatClient.ERROR_AUTH, badKey.errorCode)
        assertFalse(badKey.message.contains("groq-key"))

        nextResult = HttpResult(429, """{"error":"rate limit"}""", retryAfterSeconds = 12)
        val rateLimited = client.testConnection() as OpenAiCompatibleChatClient.ChatResult.Failure
        assertEquals(OpenAiCompatibleChatClient.ERROR_RATE_LIMIT, rateLimited.errorCode)
        assertTrue(rateLimited.message.contains("retry after 12s"))
    }

    @Test
    fun xaiGrokEndpointIsolationConnectionTestAndInsufficientCreditHandling() = runTest {
        val grok = com.skyagent.settings.CloudProvider.GROK_XAI
        val groq = com.skyagent.settings.CloudProvider.GROQ
        assertTrue(grok.name != groq.name)
        assertTrue(grok.isUsageBilled)
        assertFalse(groq.isUsageBilled)
        assertEquals("https://api.x.ai/v1/chat/completions", OpenAiCompatibleChatClient.resolveChatCompletionsUrl(grok.defaultBaseUrl))
        assertEquals("grok-4.7", grok.defaultModelName)

        val scopedKeys = mutableMapOf<String, String>()
        val store = object : CredentialStore {
            override fun saveApiKey(apiKey: String) = saveApiKeyForProvider("NVIDIA_NIM", apiKey)
            override fun loadApiKey() = loadApiKeyForProvider("NVIDIA_NIM")
            override fun clearApiKey() = clearApiKeyForProvider("NVIDIA_NIM")
            override fun saveApiKeyForProvider(providerId: String, apiKey: String): Result<Unit> {
                scopedKeys[providerId] = apiKey
                return Result.success(Unit)
            }
            override fun loadApiKeyForProvider(providerId: String): String? = scopedKeys[providerId]
            override fun clearApiKeyForProvider(providerId: String): Result<Unit> {
                scopedKeys.remove(providerId)
                return Result.success(Unit)
            }
        }
        store.saveApiKeyForProvider(groq.name, "groq-secret")
        store.saveApiKeyForProvider(grok.name, "xai-secret")
        assertEquals("groq-secret", store.loadApiKeyForProvider(groq.name))
        assertEquals("xai-secret", store.loadApiKeyForProvider(grok.name))

        var requestedUrl = ""
        var nextResult = HttpResult(200, """{"choices":[{"message":{"role":"assistant","content":"OK"}}]}""")
        val client = OpenAiCompatibleChatClient(
            configProvider = { CloudLlmConfig(provider = grok) },
            credentialStore = store,
            transport = object : HttpTransport {
                override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult {
                    requestedUrl = url
                    assertEquals("xai-secret", apiKey)
                    assertTrue(body.contains("grok-4.7"))
                    return nextResult
                }
            }
        )

        val ok = client.testConnection()
        assertTrue(ok is OpenAiCompatibleChatClient.ChatResult.Content)
        assertEquals("https://api.x.ai/v1/chat/completions", requestedUrl)

        nextResult = HttpResult(402, """{"error":"insufficient credits"}""")
        val noCredits = client.testConnection() as OpenAiCompatibleChatClient.ChatResult.Failure
        assertEquals(OpenAiCompatibleChatClient.ERROR_INSUFFICIENT_CREDITS, noCredits.errorCode)
        assertTrue(noCredits.message.contains("insufficient credits", ignoreCase = true))

        nextResult = HttpResult(403, """{"error":"model disabled"}""")
        val forbidden = client.testConnection() as OpenAiCompatibleChatClient.ChatResult.Failure
        assertEquals(OpenAiCompatibleChatClient.ERROR_FORBIDDEN, forbidden.errorCode)
    }

    @Test
    fun propagatesCancellationException() = runTest {
        val client = OpenAiCompatibleChatClient(
            configProvider = { CloudLlmConfig(modelName = "test-model") },
            credentialStore = InMemoryCredentialStore(fakeApiKey),
            transport = object : HttpTransport {
                override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult =
                    throw CancellationException("Cancelled")
            }
        )
        var cancelled = false
        try {
            OpenAiCompatiblePlanningBackend(client).plan(sampleRequest())
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    // --- H2 Multi-Provider Integration Tests ---

    @Test
    fun allFourProvidersResolveDistinctEndpointsAndDisplayNamesWithoutDuplicates() {
        val providers = com.skyagent.settings.CloudProvider.entries
        assertEquals(4, providers.size)
        assertEquals("Google Gemini", com.skyagent.settings.CloudProvider.GEMINI_AI_STUDIO.displayName)
        assertEquals("Groq", com.skyagent.settings.CloudProvider.GROQ.displayName)
        assertEquals("NVIDIA NIM", com.skyagent.settings.CloudProvider.NVIDIA_NIM.displayName)
        assertEquals("xAI (Grok)", com.skyagent.settings.CloudProvider.GROK_XAI.displayName)

        val resolved = providers.map { OpenAiCompatibleChatClient.resolveChatCompletionsUrl(it.defaultBaseUrl) }
        assertEquals(
            listOf(
                "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
                "https://api.groq.com/openai/v1/chat/completions",
                "https://integrate.api.nvidia.com/v1/chat/completions",
                "https://api.x.ai/v1/chat/completions"
            ),
            resolved
        )
        assertEquals(4, resolved.toSet().size)
    }

    @Test
    fun testConnectionUsesExactPromptHandles404AndNeverFallsBackAcrossProviders() = runTest {
        val scopedKeys = mutableMapOf(
            com.skyagent.settings.CloudProvider.GEMINI_AI_STUDIO.name to "gemini-only-key"
        )
        val store = object : CredentialStore {
            override fun saveApiKey(apiKey: String) = saveApiKeyForProvider("NVIDIA_NIM", apiKey)
            override fun loadApiKey() = loadApiKeyForProvider("NVIDIA_NIM")
            override fun clearApiKey() = clearApiKeyForProvider("NVIDIA_NIM")
            override fun saveApiKeyForProvider(providerId: String, apiKey: String): Result<Unit> {
                scopedKeys[providerId] = apiKey
                return Result.success(Unit)
            }
            override fun loadApiKeyForProvider(providerId: String): String? = scopedKeys[providerId]
            override fun clearApiKeyForProvider(providerId: String): Result<Unit> {
                scopedKeys.remove(providerId)
                return Result.success(Unit)
            }
        }

        var networkCalls = 0
        var capturedBody = ""
        val client = OpenAiCompatibleChatClient(
            configProvider = { CloudLlmConfig(provider = com.skyagent.settings.CloudProvider.GROQ) },
            credentialStore = store,
            transport = object : HttpTransport {
                override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult {
                    networkCalls++
                    capturedBody = body
                    return HttpResult(404, """{"error":"model missing"}""")
                }
            }
        )

        // Groq has no key even though Gemini does -> MUST fail without falling back to Gemini!
        val missingGroq = client.testConnection()
        assertTrue(missingGroq is OpenAiCompatibleChatClient.ChatResult.Failure)
        assertEquals(OpenAiCompatibleChatClient.ERROR_MISSING_API_KEY, (missingGroq as OpenAiCompatibleChatClient.ChatResult.Failure).errorCode)
        assertEquals(0, networkCalls)

        // Now save Groq key independently without affecting Gemini key; test exact prompt + 404.
        store.saveApiKeyForProvider(com.skyagent.settings.CloudProvider.GROQ.name, "groq-key-1")
        assertEquals("gemini-only-key", store.loadApiKeyForProvider(com.skyagent.settings.CloudProvider.GEMINI_AI_STUDIO.name))

        val notFound = client.testConnection() as OpenAiCompatibleChatClient.ChatResult.Failure
        assertEquals(OpenAiCompatibleChatClient.ERROR_NOT_FOUND, notFound.errorCode)
        assertTrue(capturedBody.contains("NOVA CONNECTION OK"))
        assertFalse(notFound.message.contains("groq-key-1"))

        // Replace and delete Groq key without touching Gemini key.
        store.saveApiKeyForProvider(com.skyagent.settings.CloudProvider.GROQ.name, "groq-key-2")
        assertEquals("groq-key-2", store.loadApiKeyForProvider(com.skyagent.settings.CloudProvider.GROQ.name))
        store.clearApiKeyForProvider(com.skyagent.settings.CloudProvider.GROQ.name)
        assertEquals(null, store.loadApiKeyForProvider(com.skyagent.settings.CloudProvider.GROQ.name))
        assertEquals("gemini-only-key", store.loadApiKeyForProvider(com.skyagent.settings.CloudProvider.GEMINI_AI_STUDIO.name))
    }

    @Test
    fun structuredActionDryRunValidatesRealParserAndRejectsInvalidOutputs() = runTest {
        var nextBody = """{"choices":[{"message":{"role":"assistant","content":"{\"actionType\":\"OPEN_APP\",\"targetId\":\"com.google.android.youtube\"}"}}]}"""
        val client = OpenAiCompatibleChatClient(
            configProvider = {
                CloudLlmConfig(
                    provider = com.skyagent.settings.CloudProvider.NVIDIA_NIM,
                    modelName = "meta/llama-3.1-8b-instruct"
                )
            },
            credentialStore = InMemoryCredentialStore(fakeApiKey).let { legacy ->
                object : CredentialStore by legacy {
                    override fun loadApiKeyForProvider(providerId: String): String? = fakeApiKey
                }
            },
            transport = object : HttpTransport {
                override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult =
                    HttpResult(200, nextBody)
            }
        )

        val valid = client.testStructuredAction()
        assertTrue("Expected Valid, got $valid", valid is OpenAiCompatibleChatClient.StructuredDryRunResult.Valid)

        nextBody = """{"choices":[{"message":{"role":"assistant","content":"{\"actionType\":\"OPEN_APP\",\"targetId\":\"com.google.android.youtube\",\"approved\":true}"}}]}"""
        val rejected = client.testStructuredAction()
        assertTrue("Expected Rejected, got $rejected", rejected is OpenAiCompatibleChatClient.StructuredDryRunResult.Rejected)
        assertEquals(NextActionParser.ERROR_FORBIDDEN_FIELD, (rejected as OpenAiCompatibleChatClient.StructuredDryRunResult.Rejected).code)
    }

    @Test
    fun cloudNextActionBackendRoutesToSelectedProviderModelAndBlocksUnauthorizedTarget() = runTest {
        var currentCfg = CloudLlmConfig(
            provider = com.skyagent.settings.CloudProvider.GROK_XAI,
            modelName = "grok-custom-model"
        )
        var capturedUrl = ""
        var capturedBody = ""
        val store = object : CredentialStore {
            override fun saveApiKey(apiKey: String) = Result.success(Unit)
            override fun loadApiKey() = null
            override fun clearApiKey() = Result.success(Unit)
            override fun loadApiKeyForProvider(providerId: String): String? =
                if (providerId == com.skyagent.settings.CloudProvider.GROK_XAI.name) "xai-key-99" else null
        }
        val client = OpenAiCompatibleChatClient(
            configProvider = { currentCfg },
            credentialStore = store,
            transport = object : HttpTransport {
                override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult {
                    capturedUrl = url
                    capturedBody = body
                    return HttpResult(
                        200,
                        """{"choices":[{"message":{"role":"assistant","content":"{\"actionType\":\"OPEN_APP\",\"targetId\":\"com.android.chrome\"}"}}]}"""
                    )
                }
            }
        )
        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot(): com.skyagent.accessibility.ScreenState =
                    com.skyagent.accessibility.ScreenState("s1", "com.skyagent", 1L, emptyList())
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult =
                    error("Must never execute unauthorized Chrome")
            },
            allowedAppCatalog = AllowedAppCatalog { it == "com.google.android.youtube" },
            postActionSettleMs = 0L
        )
        val res = loop.run("Open Chrome", CloudNextActionBackend(client))
        assertEquals("https://api.x.ai/v1/chat/completions", capturedUrl)
        assertTrue(capturedBody.contains("grok-custom-model"))
        assertTrue(res is ExecutionLoopResult.Rejected)
        assertEquals(AgentExecutionLoop.ERROR_APP_NOT_ALLOWED, (res as ExecutionLoopResult.Rejected).code)
    }
}
