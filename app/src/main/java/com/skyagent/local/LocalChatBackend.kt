package com.skyagent.local

import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicLong

/**
 * Result of a single offline conversational chat turn backed by [LocalInferenceGateway].
 */
sealed class LocalChatResult {
    data class Success(
        val text: String,
        val wallMs: Long,
        val ttftMs: Long,
        val initMs: Long? = null
    ) : LocalChatResult()

    data class ModelNotInstalled(
        val isDownloading: Boolean,
        val message: String
    ) : LocalChatResult()

    data class Failure(
        val errorCode: String,
        val message: String
    ) : LocalChatResult()

    data object Cancelled : LocalChatResult()
}

/**
 * Offline conversational chat backend for Nova Local mode (H3).
 *
 * Reuses the existing [LocalInferenceGateway] / [LocalModelManager] and LiteRT-LM 0.19.1
 * runtime with fresh conversation state per turn, bounded 4-exchange history in the prompt,
 * lazy engine initialization, and strict cancellation isolation.
 *
 * Never invokes any cloud provider, `CloudNextActionBackend`, or `AgentExecutionLoop`.
 */
class LocalChatBackend(
    private val gateway: LocalInferenceGateway,
    private val isAppForegroundProvider: () -> Boolean = { true },
    private val maxOutputTokens: Int = LocalModelArtifact.DEFAULT_MAX_OUTPUT_TOKENS,
    private val diagnosticLogger: (String) -> Unit = {}
) {
    private val historyLock = Any()
    private val history = ArrayDeque<ChatExchange>()
    private val generationCounter = AtomicLong(0L)

    @Volatile
    private var activeGeneration: Long = 0L

    fun historySnapshot(): List<ChatExchange> = synchronized(historyLock) { history.toList() }

    fun clearHistory() {
        synchronized(historyLock) { history.clear() }
    }

    /**
     * Cancels the currently active generation turn (if any) and invalidates its generation ID
     * so delayed or partial results can never be recorded into history or surfaced to the UI.
     */
    fun cancel() {
        generationCounter.incrementAndGet()
        activeGeneration = 0L
        runCatching { gateway.cancelGeneration() }
    }

    suspend fun sendMessage(
        rawUserMessage: String,
        onStatusChange: (String) -> Unit = {}
    ): LocalChatResult {
        val userMessage = rawUserMessage.trim()
        if (userMessage.isEmpty()) {
            return LocalChatResult.Failure(ERROR_EMPTY_PROMPT, "Please enter a message first.")
        }

        val myGen = generationCounter.incrementAndGet()
        activeGeneration = myGen

        try {
            val state = if (gateway.currentState == LocalModelState.MODEL_READY) {
                LocalModelState.MODEL_READY
            } else {
                gateway.refreshAvailability()
            }

            if (generationCounter.get() != myGen) {
                return LocalChatResult.Cancelled
            }

            var initMs: Long? = null
            when (state) {
                LocalModelState.MODEL_NOT_INSTALLED -> {
                    onStatusChange(STATUS_NOT_INSTALLED)
                    return LocalChatResult.ModelNotInstalled(
                        isDownloading = false,
                        message = "Model not installed. Tap Download Qwen to enable offline chat."
                    )
                }

                LocalModelState.MODEL_DOWNLOADING -> {
                    onStatusChange(STATUS_DOWNLOADING)
                    return LocalChatResult.ModelNotInstalled(
                        isDownloading = true,
                        message = "Downloading Qwen. Wait for the download to finish before chatting offline."
                    )
                }

                LocalModelState.MODEL_INITIALIZING -> {
                    onStatusChange(STATUS_LOADING)
                    return LocalChatResult.Failure(
                        ERROR_MODEL_BUSY,
                        "Local model is still loading. Please try again in a moment."
                    )
                }

                LocalModelState.MODEL_INSTALLED,
                LocalModelState.MODEL_ERROR -> {
                    if (!isAppForegroundProvider()) {
                        return LocalChatResult.Failure(
                            ERROR_APP_BACKGROUNDED,
                            "Keep Nova open in the foreground while loading the local model."
                        )
                    }
                    onStatusChange(STATUS_LOADING)
                    val initResult = try {
                        gateway.initializeEngine()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }
                    if (generationCounter.get() != myGen) {
                        return LocalChatResult.Cancelled
                    }
                    if (initResult.isFailure) {
                        val cause = initResult.exceptionOrNull()
                        val msg = friendlyErrorMessage(cause, isInit = true)
                        diagnosticLogger("[LocalChat] init failed: ${cause?.javaClass?.simpleName}: ${cause?.message}")
                        onStatusChange(STATUS_ERROR)
                        return LocalChatResult.Failure(ERROR_INIT_FAILED, msg)
                    }
                    initMs = initResult.getOrNull()
                    diagnosticLogger("[LocalChat] cold init OK (${initMs}ms)")
                }

                LocalModelState.MODEL_READY -> Unit
            }

            val boundedHistory = historySnapshot()
            val prompt = LocalChatPrompt.buildConversationPrompt(
                userMessage = userMessage,
                history = boundedHistory
            )
            onStatusChange(STATUS_THINKING)
            diagnosticLogger(
                "[LocalChat] generating gen=$myGen historyTurns=${boundedHistory.size} " +
                    "promptChars=${prompt.length} maxOutputTokens=$maxOutputTokens"
            )

            val genResult = try {
                gateway.generateSingleTurn(
                    prompt = prompt,
                    systemInstruction = LocalChatPrompt.SYSTEM_PROMPT,
                    maxOutputTokens = maxOutputTokens
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                LocalGenerationResult.Failure(
                    errorCode = if (isMemoryFailure(t)) ERROR_OUT_OF_MEMORY else ERROR_INFERENCE_FAILED,
                    message = friendlyErrorMessage(t, isInit = false)
                )
            }

            if (generationCounter.get() != myGen) {
                diagnosticLogger("[LocalChat] discarded stale response gen=$myGen")
                return LocalChatResult.Cancelled
            }

            return when (genResult) {
                is LocalGenerationResult.Success -> {
                    val cleaned = genResult.text.trim()
                    if (cleaned.isEmpty()) {
                        diagnosticLogger("[LocalChat] empty response gen=$myGen")
                        onStatusChange(STATUS_ERROR)
                        LocalChatResult.Failure(
                            ERROR_EMPTY_RESPONSE,
                            "The local model returned an empty response. Please try again."
                        )
                    } else {
                        appendHistory(userMessage, cleaned)
                        diagnosticLogger(
                            "[LocalChat] OK gen=$myGen wall=${genResult.wallMs}ms " +
                                "ttft=${genResult.ttftMs}ms chars=${cleaned.length}"
                        )
                        onStatusChange(STATUS_COMPLETED)
                        LocalChatResult.Success(
                            text = cleaned,
                            wallMs = genResult.wallMs,
                            ttftMs = genResult.ttftMs,
                            initMs = initMs
                        )
                    }
                }

                is LocalGenerationResult.Failure -> {
                    val friendly = if (genResult.message.contains("memory", ignoreCase = true) ||
                        genResult.message.contains("OutOfMemory", ignoreCase = true)
                    ) {
                        "Not enough memory to finish generating a local reply. Try closing other apps or unloading the model."
                    } else {
                        "Local model error: unable to generate a response. Please try again."
                    }
                    diagnosticLogger("[LocalChat] FAIL [${genResult.errorCode}]: ${genResult.message}")
                    onStatusChange(STATUS_ERROR)
                    LocalChatResult.Failure(genResult.errorCode, friendly)
                }

                LocalGenerationResult.Cancelled -> {
                    diagnosticLogger("[LocalChat] CANCELLED gen=$myGen")
                    LocalChatResult.Cancelled
                }
            }
        } catch (ce: CancellationException) {
            if (generationCounter.get() == myGen) {
                runCatching { gateway.cancelGeneration() }
            }
            throw ce
        } finally {
            if (activeGeneration == myGen) {
                activeGeneration = 0L
            }
        }
    }

    private fun appendHistory(userMessage: String, assistantMessage: String) {
        synchronized(historyLock) {
            history.addLast(
                ChatExchange(
                    userMessage = userMessage.trim(),
                    assistantMessage = assistantMessage.trim()
                )
            )
            while (history.size > LocalChatPrompt.MAX_EXCHANGES) {
                history.removeFirst()
            }
        }
    }

    private fun isMemoryFailure(t: Throwable): Boolean {
        if (t is OutOfMemoryError) return true
        val msg = t.message.orEmpty()
        return msg.contains("memory", ignoreCase = true) || msg.contains("oom", ignoreCase = true)
    }

    private fun friendlyErrorMessage(t: Throwable?, isInit: Boolean): String = when {
        t != null && isMemoryFailure(t) ->
            "Not enough memory to run the local model right now. Close background apps and try again."
        isInit ->
            "Local model error: could not initialize Qwen. Try again or check Settings."
        else ->
            "Local model error: unable to generate a response. Please try again."
    }

    companion object {
        const val STATUS_NOT_INSTALLED = "Model not installed"
        const val STATUS_DOWNLOADING = "Downloading Qwen"
        const val STATUS_LOADING = "Loading local model"
        const val STATUS_READY = "Local model ready"
        const val STATUS_THINKING = "Thinking locally..."
        const val STATUS_COMPLETED = "Completed"
        const val STATUS_ERROR = "Local model error"

        const val ERROR_EMPTY_PROMPT = "EMPTY_PROMPT"
        const val ERROR_EMPTY_RESPONSE = "EMPTY_RESPONSE"
        const val ERROR_INIT_FAILED = "ENGINE_INIT_FAILED"
        const val ERROR_MODEL_BUSY = "MODEL_BUSY"
        const val ERROR_APP_BACKGROUNDED = "APP_BACKGROUNDED"
        const val ERROR_OUT_OF_MEMORY = "OUT_OF_MEMORY"
        const val ERROR_INFERENCE_FAILED = "INFERENCE_FAILED"
    }
}
