package com.skyagent.local

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.Closeable

/**
 * Pure-Kotlin abstraction over a single LiteRT-LM [Conversation] so lifecycle tests
 * never load native libraries or multi-hundred-MB weights.
 */
interface LocalLlmConversation : Closeable {
    val isAlive: Boolean
    fun generateStream(prompt: String): Flow<String>
    fun cancel()
}

/**
 * Pure-Kotlin abstraction over a single LiteRT-LM [Engine].
 */
interface LocalLlmEngine : Closeable {
    val isInitialized: Boolean
    fun initialize()
    fun createConversation(systemInstruction: String, maxOutputTokens: Int): LocalLlmConversation
}

fun interface LocalLlmEngineFactory {
    fun create(modelPath: String, cacheDir: String, maxNumTokens: Int): LocalLlmEngine
}

/**
 * Production CPU-only LiteRT-LM 0.19.1 factory.
 *
 * Enforces:
 * - CPU backend only (no GPU or NPU in Stage 4).
 * - Automatic tool calling disabled.
 * - Qwen thinking disabled via both `ThinkingConfig(false)` and `extraContext`.
 * - `prefillPrefaceOnInit = false`.
 * - Flow streaming via `sendMessageAsync` (0.19.1 API; `sendMessageStream` was added in 0.20+).
 */
class LiteRtAndroidEngineFactory : LocalLlmEngineFactory {
    override fun create(modelPath: String, cacheDir: String, maxNumTokens: Int): LocalLlmEngine {
        val config = EngineConfig(
            modelPath = modelPath,
            backend = Backend.CPU(),
            maxNumTokens = maxNumTokens,
            cacheDir = cacheDir
        )
        return LiteRtAndroidEngine(Engine(config))
    }
}

private class LiteRtAndroidEngine(
    private val engine: Engine
) : LocalLlmEngine {
    override val isInitialized: Boolean
        get() = runCatching { engine.isInitialized() }.getOrDefault(false)

    override fun initialize() {
        engine.initialize()
    }

    override fun createConversation(systemInstruction: String, maxOutputTokens: Int): LocalLlmConversation {
        val convConfig = ConversationConfig(
            systemInstruction = Contents.of(systemInstruction),
            samplerConfig = SamplerConfig(topK = 10, topP = 0.9, temperature = 0.0, seed = 42),
            automaticToolCalling = false,
            extraContext = DISABLE_THINKING_CONTEXT,
            prefillPrefaceOnInit = false,
            maxOutputToken = maxOutputTokens,
            thinkingConfig = ThinkingConfig(enableThinking = false)
        )
        return LiteRtAndroidConversation(engine.createConversation(convConfig))
    }

    override fun close() {
        engine.close()
    }

    companion object {
        internal val DISABLE_THINKING_CONTEXT: Map<String, Any> = mapOf("enable_thinking" to false)
    }
}

private class LiteRtAndroidConversation(
    private val conversation: Conversation
) : LocalLlmConversation {
    override val isAlive: Boolean
        get() = runCatching { conversation.isAlive }.getOrDefault(false)

    override fun generateStream(prompt: String): Flow<String> =
        conversation.sendMessageAsync(
            prompt,
            extraContext = LiteRtAndroidEngine.DISABLE_THINKING_CONTEXT,
            thinkingConfig = ThinkingConfig(enableThinking = false)
        ).map { message -> message.toString() }

    override fun cancel() {
        runCatching { conversation.cancelProcess() }
    }

    override fun close() {
        runCatching { conversation.close() }
    }
}
