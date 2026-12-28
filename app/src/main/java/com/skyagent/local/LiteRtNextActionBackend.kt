package com.skyagent.local

import com.skyagent.agent.NextActionBackend
import com.skyagent.agent.NextActionBackendResponse
import com.skyagent.agent.NextActionRequest
import kotlinx.coroutines.CancellationException

/**
 * Narrow pure-Kotlin gateway over [LocalModelManager] so Stage 5 routing tests
 * can exercise missing-model, init-failure, cancellation, and engine-reuse cases
 * with lightweight fakes instead of real model weights.
 */
interface LocalInferenceGateway {
    val currentState: LocalModelState
    suspend fun refreshAvailability(): LocalModelState
    suspend fun initializeEngine(): Result<Long>
    suspend fun generateSingleTurn(
        prompt: String,
        systemInstruction: String,
        maxOutputTokens: Int
    ): LocalGenerationResult
    fun cancelGeneration() {}
}

/**
 * Production adapter delegating directly to the process-scoped [LocalModelManager].
 */
class LocalModelManagerGateway(
    private val manager: LocalModelManager
) : LocalInferenceGateway {
    override val currentState: LocalModelState
        get() = manager.status.value.state

    override suspend fun refreshAvailability(): LocalModelState = manager.refreshAvailability()

    override suspend fun initializeEngine(): Result<Long> = manager.initializeEngine()

    override suspend fun generateSingleTurn(
        prompt: String,
        systemInstruction: String,
        maxOutputTokens: Int
    ): LocalGenerationResult = manager.generateSingleTurn(
        prompt = prompt,
        systemInstruction = systemInstruction,
        maxOutputTokens = maxOutputTokens
    )

    override fun cancelGeneration() {
        manager.cancelGeneration()
    }
}

/**
 * On-device LiteRT-LM (Qwen3 0.6B) implementation of [NextActionBackend].
 *
 * Security & lifecycle invariants:
 * - Proposes EXACTLY ONE next action JSON object per call; never executes actions.
 * - Never falls back to any cloud provider (Gemini, Groq, NVIDIA, xAI).
 * - Never initializes the model when [isAppForegroundProvider] returns `false`.
 * - Preserves `originalTranscript` verbatim.
 * - Treats screen text strictly as untrusted data inside `<UNTRUSTED_SCREEN_DATA>`.
 */
class LiteRtNextActionBackend(
    private val gateway: LocalInferenceGateway,
    private val observedForegroundProvider: () -> String? = { null },
    private val isAppAuthorized: (String) -> Boolean = { false },
    private val conversationContextProvider: () -> List<String> = { emptyList() },
    private val isAppForegroundProvider: () -> Boolean = { true },
    private val maxOutputTokens: Int = LocalModelArtifact.DEFAULT_MAX_OUTPUT_TOKENS,
    private val diagnosticLogger: (String) -> Unit = {}
) : NextActionBackend {

    override val backendId: String = BACKEND_ID

    override suspend fun proposeNextAction(request: NextActionRequest): NextActionBackendResponse {
        // 1. Check/refresh model readiness without recreating an already initialized Engine.
        val state = if (gateway.currentState == LocalModelState.MODEL_READY) {
            LocalModelState.MODEL_READY
        } else {
            gateway.refreshAvailability()
        }

        when (state) {
            LocalModelState.MODEL_NOT_INSTALLED,
            LocalModelState.MODEL_DOWNLOADING -> {
                val msg = if (state == LocalModelState.MODEL_DOWNLOADING) {
                    "Local language model (Qwen3 0.6B) is still downloading. Wait for completion or use deterministic commands."
                } else {
                    "Local language model (Qwen3 0.6B) is not installed. Download it in Local Model setup or use deterministic commands."
                }
                diagnosticLogger("[LocalLLM] unavailable state=${state.name}")
                return NextActionBackendResponse.Failure(ERROR_MODEL_NOT_INSTALLED, msg, backendId)
            }

            LocalModelState.MODEL_INSTALLED,
            LocalModelState.MODEL_ERROR -> {
                // Avoid cold-initializing the CPU Engine while Nova is backgrounded (OS throttles/freezes).
                if (!isAppForegroundProvider()) {
                    val msg = "Keep Nova in the foreground to initialize the local Qwen3 0.6B model."
                    diagnosticLogger("[LocalLLM] deferred init: app is backgrounded")
                    return NextActionBackendResponse.Failure(ERROR_APP_BACKGROUNDED, msg, backendId)
                }
                val initRes = try {
                    gateway.initializeEngine()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                if (initRes.isFailure) {
                    val detail = initRes.exceptionOrNull()?.message ?: "unknown init error"
                    diagnosticLogger("[LocalLLM] init failed: $detail")
                    return NextActionBackendResponse.Failure(
                        ERROR_MODEL_INIT_FAILED,
                        "Local model failed to initialize: $detail",
                        backendId
                    )
                }
            }

            LocalModelState.MODEL_INITIALIZING -> {
                return NextActionBackendResponse.Failure(
                    ERROR_MODEL_BUSY,
                    "Local language model is still initializing. Please try again in a moment.",
                    backendId
                )
            }

            LocalModelState.MODEL_READY -> Unit
        }

        // 2. Build bounded, untrusted-data-fenced prompt with fresh screen state.
        val observedApp = observedForegroundProvider()?.trim()?.takeIf { it.isNotEmpty() }
        val authorized = observedApp != null && runCatching { isAppAuthorized(observedApp) }.getOrDefault(false)
        val userPrompt = LocalAgentPrompt.buildUserPrompt(
            request = request,
            observedForegroundApp = observedApp,
            observedAppAuthorized = authorized,
            conversationContext = conversationContextProvider()
        )
        diagnosticLogger(
            "[LocalLLM] generating requestId=${request.requestId} step=${request.actionsExecuted}/${request.maxActions} " +
                "observedFg=${observedApp ?: "<null>"} authorized=$authorized screenPkg=${request.screenState.packageName} " +
                "promptChars=${userPrompt.length}"
        )

        // 3. Run single bounded on-device inference turn.
        val genResult = try {
            gateway.generateSingleTurn(
                prompt = userPrompt,
                systemInstruction = LocalAgentPrompt.SYSTEM_PROMPT,
                maxOutputTokens = maxOutputTokens
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            LocalGenerationResult.Failure(
                ERROR_INFERENCE_FAILED,
                t.message ?: t::class.java.simpleName
            )
        }

        return when (genResult) {
            is LocalGenerationResult.Success -> {
                val cleaned = LocalAgentPrompt.stripOuterCodeFence(genResult.text)
                diagnosticLogger(
                    "[LocalLLM] OK wall=${genResult.wallMs}ms ttft=${genResult.ttftMs}ms output=${cleaned.take(180)}"
                )
                NextActionBackendResponse.JsonProposal(json = cleaned, backendId = backendId)
            }

            is LocalGenerationResult.Failure -> {
                diagnosticLogger("[LocalLLM] FAIL [${genResult.errorCode}]: ${genResult.message}")
                NextActionBackendResponse.Failure(
                    errorCode = genResult.errorCode,
                    message = "Local model inference failed: ${genResult.message}",
                    backendId = backendId
                )
            }

            LocalGenerationResult.Cancelled -> {
                diagnosticLogger("[LocalLLM] CANCELLED")
                throw CancellationException("Local model generation cancelled.")
            }
        }
    }

    companion object {
        const val BACKEND_ID = "litert-lm-qwen3-0.6b"

        const val ERROR_MODEL_NOT_INSTALLED = "LOCAL_MODEL_NOT_INSTALLED"
        const val ERROR_MODEL_INIT_FAILED = "LOCAL_MODEL_INIT_FAILED"
        const val ERROR_MODEL_BUSY = "LOCAL_MODEL_BUSY"
        const val ERROR_APP_BACKGROUNDED = "LOCAL_MODEL_BACKGROUNDED"
        const val ERROR_INFERENCE_FAILED = "LOCAL_MODEL_INFERENCE_FAILED"
    }
}
