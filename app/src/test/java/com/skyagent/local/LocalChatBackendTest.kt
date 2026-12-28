package com.skyagent.local

import com.skyagent.agent.AgentAction
import com.skyagent.agent.ActionDispatcher
import com.skyagent.agent.ActionResult
import com.skyagent.agent.AllowedAppCatalog
import com.skyagent.agent.CloudNextActionBackend
import com.skyagent.agent.ExecutionLoopResult
import com.skyagent.agent.HttpResult
import com.skyagent.agent.HttpTransport
import com.skyagent.agent.OpenAiCompatibleChatClient
import com.skyagent.agent.ScreenObserver
import com.skyagent.settings.CloudLlmConfig
import com.skyagent.settings.CloudProvider
import com.skyagent.settings.CredentialStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalChatBackendTest {

    private class FakeChatGateway(
        var state: LocalModelState = LocalModelState.MODEL_INSTALLED,
        var initResult: Result<Long> = Result.success(120L),
        var responses: ArrayDeque<LocalGenerationResult> = ArrayDeque(),
        var onGenerate: (suspend (String) -> LocalGenerationResult)? = null
    ) : LocalInferenceGateway {
        var initCalls = 0
        var generateCalls = 0
        var cancelCalls = 0
        val capturedPrompts = mutableListOf<String>()
        val capturedSystemInstructions = mutableListOf<String>()
        val capturedMaxTokens = mutableListOf<Int>()

        override val currentState: LocalModelState get() = state

        override suspend fun refreshAvailability(): LocalModelState = state

        override suspend fun initializeEngine(): Result<Long> {
            initCalls++
            state = if (initResult.isSuccess) LocalModelState.MODEL_READY else LocalModelState.MODEL_ERROR
            return initResult
        }

        override suspend fun generateSingleTurn(
            prompt: String,
            systemInstruction: String,
            maxOutputTokens: Int
        ): LocalGenerationResult {
            generateCalls++
            capturedPrompts.add(prompt)
            capturedSystemInstructions.add(systemInstruction)
            capturedMaxTokens.add(maxOutputTokens)
            onGenerate?.let { return it(prompt) }
            return responses.removeFirstOrNull()
                ?: LocalGenerationResult.Success("Recursion is when a function calls itself.", 150L, 40L)
        }

        override fun cancelGeneration() {
            cancelCalls++
        }
    }

    @Test
    fun generatesNaturalLanguageWithoutJsonActionSchemaAndLazyInitializesOnce() = runTest {
        val gateway = FakeChatGateway(
            state = LocalModelState.MODEL_INSTALLED,
            responses = ArrayDeque(
                listOf(
                    LocalGenerationResult.Success("Recursion is when a function calls itself.", 220L, 60L),
                    LocalGenerationResult.Success("def countdown(n): if n > 0: countdown(n - 1)", 180L, 50L)
                )
            )
        )
        val statuses = mutableListOf<String>()
        val backend = LocalChatBackend(gateway = gateway)

        val r1 = backend.sendMessage("Explain recursion.") { statuses.add(it) }
        assertTrue(r1 is LocalChatResult.Success)
        assertEquals("Recursion is when a function calls itself.", (r1 as LocalChatResult.Success).text)
        assertEquals(120L, r1.initMs)
        assertEquals(1, gateway.initCalls)
        assertEquals(listOf(LocalChatBackend.STATUS_LOADING, LocalChatBackend.STATUS_THINKING, LocalChatBackend.STATUS_COMPLETED), statuses)
        assertEquals(LocalModelArtifact.DEFAULT_MAX_OUTPUT_TOKENS, gateway.capturedMaxTokens.single())

        // Uses dedicated conversational prompt, NOT LocalAgentPrompt JSON schema.
        val sysPrompt = gateway.capturedSystemInstructions.single()
        assertEquals(LocalChatPrompt.SYSTEM_PROMPT, sysPrompt)
        assertFalse(sysPrompt.contains("UNTRUSTED_SCREEN_DATA"))
        assertTrue(sysPrompt.contains("ordinary, clear, readable natural language"))

        // Second turn reuses initialized engine without re-initializing.
        val r2 = backend.sendMessage("Give me a Python example.")
        assertTrue(r2 is LocalChatResult.Success)
        assertEquals(1, gateway.initCalls)
        assertTrue(gateway.capturedPrompts[1].contains("Explain recursion."))
        assertTrue(gateway.capturedPrompts[1].contains("Recursion is when a function calls itself."))
    }

    @Test
    fun maintainsOrderedHistoryBoundedToFourExchangesAndExcludesFailedOrEmpty() = runTest {
        val gateway = FakeChatGateway(state = LocalModelState.MODEL_READY)
        val backend = LocalChatBackend(gateway = gateway)

        for (i in 1..6) {
            gateway.responses.addLast(LocalGenerationResult.Success("Answer $i", 10L, 5L))
            val res = backend.sendMessage("Question $i")
            assertTrue(res is LocalChatResult.Success)
        }

        val hist = backend.historySnapshot()
        assertEquals(LocalChatPrompt.MAX_EXCHANGES, hist.size)
        assertEquals(listOf("Question 3", "Question 4", "Question 5", "Question 6"), hist.map { it.userMessage })
        assertEquals(listOf("Answer 3", "Answer 4", "Answer 5", "Answer 6"), hist.map { it.assistantMessage })

        // Failed and empty responses must NOT enter history.
        gateway.responses.addLast(LocalGenerationResult.Failure("INFERENCE_FAILED", "boom"))
        assertTrue(backend.sendMessage("Bad question") is LocalChatResult.Failure)

        gateway.responses.addLast(LocalGenerationResult.Success("   ", 10L, 5L))
        val emptyRes = backend.sendMessage("Empty reply question")
        assertTrue(emptyRes is LocalChatResult.Failure)
        assertEquals(LocalChatBackend.ERROR_EMPTY_RESPONSE, (emptyRes as LocalChatResult.Failure).errorCode)

        assertEquals(listOf("Question 3", "Question 4", "Question 5", "Question 6"), backend.historySnapshot().map { it.userMessage })

        // Prompt for next message omits Question 1 and Question 2.
        gateway.responses.addLast(LocalGenerationResult.Success("Answer 7", 10L, 5L))
        backend.sendMessage("Question 7")
        val prompt7 = gateway.capturedPrompts.last()
        assertFalse(prompt7.contains("Question 1"))
        assertFalse(prompt7.contains("Question 2"))
        assertTrue(prompt7.contains("Question 3"))
        assertTrue(prompt7.contains("Question 6"))

        // Clear history resets context cleanly for a new chat.
        backend.clearHistory()
        assertTrue(backend.historySnapshot().isEmpty())
    }

    @Test
    fun handlesMissingModelAndDownloadingStateWithoutInitializing() = runTest {
        val missing = FakeChatGateway(state = LocalModelState.MODEL_NOT_INSTALLED)
        val missingBackend = LocalChatBackend(missing)
        val rMissing = missingBackend.sendMessage("Hi")
        assertTrue(rMissing is LocalChatResult.ModelNotInstalled)
        assertFalse((rMissing as LocalChatResult.ModelNotInstalled).isDownloading)
        assertEquals(0, missing.initCalls)
        assertEquals(0, missing.generateCalls)

        val downloading = FakeChatGateway(state = LocalModelState.MODEL_DOWNLOADING)
        val dlBackend = LocalChatBackend(downloading)
        val rDl = dlBackend.sendMessage("Hi")
        assertTrue(rDl is LocalChatResult.ModelNotInstalled)
        assertTrue((rDl as LocalChatResult.ModelNotInstalled).isDownloading)
        assertEquals(0, downloading.initCalls)
    }

    @Test
    fun handlesInitializationFailureAndOutOfMemoryWithoutRawStackTraces() = runTest {
        val initFail = FakeChatGateway(
            state = LocalModelState.MODEL_INSTALLED,
            initResult = Result.failure(IllegalStateException("native init error at 0xdeadbeef"))
        )
        val res = LocalChatBackend(initFail).sendMessage("Hello")
        assertTrue(res is LocalChatResult.Failure)
        val failure = res as LocalChatResult.Failure
        assertEquals(LocalChatBackend.ERROR_INIT_FAILED, failure.errorCode)
        assertFalse(failure.message.contains("0xdeadbeef"))

        val oomGateway = FakeChatGateway(
            state = LocalModelState.MODEL_READY,
            onGenerate = { throw OutOfMemoryError("Java heap space") }
        )
        val oomRes = LocalChatBackend(oomGateway).sendMessage("Hello")
        assertTrue(oomRes is LocalChatResult.Failure)
        assertEquals(LocalChatBackend.ERROR_OUT_OF_MEMORY, (oomRes as LocalChatResult.Failure).errorCode)
        assertTrue(oomRes.message.contains("memory", ignoreCase = true))
    }

    @Test
    fun cancellationPreventsDelayedResponseFromEnteringHistoryOrReturning() = runTest {
        val gate = CompletableDeferred<LocalGenerationResult>()
        val gateway = FakeChatGateway(
            state = LocalModelState.MODEL_READY,
            onGenerate = { gate.await() }
        )
        val backend = LocalChatBackend(gateway)

        val job = async { backend.sendMessage("Explain quantum physics.") }
        testScheduler.runCurrent()

        backend.cancel()
        assertEquals(1, gateway.cancelCalls)

        // Late response arrives after cancellation -> must be discarded!
        gate.complete(LocalGenerationResult.Success("Delayed response that must never appear.", 900L, 100L))
        val result = job.await()
        assertEquals(LocalChatResult.Cancelled, result)
        assertTrue(backend.historySnapshot().isEmpty())
    }

    @Test
    fun localPromptNeverReferencesCloudAndCloudModeRemainsIndependent() = runTest {
        var cloudCalls = 0
        val cloudTransport = object : HttpTransport {
            override suspend fun postJson(url: String, body: String, apiKey: String, timeoutMs: Long): HttpResult {
                cloudCalls++
                return HttpResult(
                    200,
                    """{"choices":[{"message":{"role":"assistant","content":"{\"actionType\":\"OPEN_APP\",\"targetId\":\"com.google.android.youtube\"}"}}]}"""
                )
            }
        }
        val cloudStore = object : CredentialStore {
            override fun saveApiKey(apiKey: String) = Result.success(Unit)
            override fun loadApiKey() = null
            override fun clearApiKey() = Result.success(Unit)
            override fun loadApiKeyForProvider(providerId: String) = "fake-gemini-key"
        }
        val cloudClient = OpenAiCompatibleChatClient(
            configProvider = { CloudLlmConfig(provider = CloudProvider.GEMINI_AI_STUDIO) },
            credentialStore = cloudStore,
            transport = cloudTransport
        )

        // Local chat turn triggers zero cloud requests.
        val localBackend = LocalChatBackend(FakeChatGateway(state = LocalModelState.MODEL_READY))
        val localRes = localBackend.sendMessage("Explain recursion.")
        assertTrue(localRes is LocalChatResult.Success)
        assertEquals(0, cloudCalls)

        // Cloud backend remains completely intact and independent.
        val cloudRes = CloudNextActionBackend(cloudClient).proposeNextAction(
            com.skyagent.agent.NextActionRequest(
                requestId = "c-1",
                originalTranscript = "Open YouTube",
                screenState = com.skyagent.accessibility.ScreenState("s1", "com.skyagent", 0L, emptyList()),
                actionsExecuted = 0,
                maxActions = 8
            )
        )
        assertEquals(1, cloudCalls)
        assertTrue(cloudRes is com.skyagent.agent.NextActionBackendResponse.JsonProposal)
    }

    @Test
    fun blankPromptFailsFastWithoutCallingGateway() = runTest {
        val gateway = FakeChatGateway(state = LocalModelState.MODEL_INSTALLED)
        val res = LocalChatBackend(gateway).sendMessage("   ")
        assertTrue(res is LocalChatResult.Failure)
        assertEquals(LocalChatBackend.ERROR_EMPTY_PROMPT, (res as LocalChatResult.Failure).errorCode)
        assertEquals(0, gateway.initCalls)
        assertEquals(0, gateway.generateCalls)
    }

    @Test
    fun localChatPromptCapsHistoryAndUserInputLength() {
        val longHistory = (1..10).map {
            ChatExchange(
                userMessage = "u$it " + "x".repeat(500),
                assistantMessage = "a$it " + "y".repeat(900)
            )
        }
        val built = LocalChatPrompt.buildConversationPrompt("final " + "z".repeat(900), longHistory)
        assertFalse(built.contains("u1 "))
        assertFalse(built.contains("u6 "))
        assertTrue(built.contains("u7 "))
        assertTrue(built.contains("u10 "))
        // Total size stays strictly bounded for 2048-token context budget.
        assertTrue("Prompt unexpectedly large: ${built.length}", built.length < 3600)
    }

    @Test
    fun cancelledGatewayResultDoesNotPolluteHistory() = runTest {
        val gateway = FakeChatGateway(
            state = LocalModelState.MODEL_READY,
            responses = ArrayDeque(listOf(LocalGenerationResult.Cancelled))
        )
        val backend = LocalChatBackend(gateway)
        assertEquals(LocalChatResult.Cancelled, backend.sendMessage("Cancel me"))
        assertTrue(backend.historySnapshot().isEmpty())
    }
}
