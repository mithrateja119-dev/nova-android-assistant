package com.skyagent.settings

import com.skyagent.voice.SpeechInputMode

/**
 * User-selectable planning brain.
 * Completely independent of [SpeechInputMode] and network availability.
 * Nova must NEVER silently switch brain modes on connectivity change or error.
 */
enum class BrainMode(val displayName: String) {
    /** Offline mode with separate Chat (Qwen3 0.6B) and Assistant (deterministic) sub-modes. */
    LOCAL("Local"),
    /** Uses a configurable Cloud OpenAI-compatible Chat Completions endpoint for automation. */
    CLOUD("Cloud LLM")
}

/**
 * Secondary selector visible only inside [BrainMode.LOCAL].
 * - [CHAT]: Offline conversational Qwen3 0.6B chat (never invokes Android automation).
 * - [ASSISTANT]: Bounded deterministic local Android commands (never initializes Qwen or Cloud).
 */
enum class LocalSubMode(val displayName: String) {
    CHAT("Chat"),
    ASSISTANT("Assistant")
}

/**
 * Supported Cloud OpenAI-compatible provider presets.
 * Each provider stores its own endpoint, model, and Keystore-encrypted API key independently.
 */
enum class CloudProvider(
    val displayName: String,
    val shortLabel: String,
    val defaultBaseUrl: String,
    val defaultModelName: String,
    val isUsageBilled: Boolean = false
) {
    GEMINI_AI_STUDIO(
        displayName = "Google Gemini",
        shortLabel = "Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta/openai/",
        defaultModelName = "gemini-3.5-flash-lite"
    ),
    GROQ(
        displayName = "Groq",
        shortLabel = "Groq",
        defaultBaseUrl = "https://api.groq.com/openai/v1",
        defaultModelName = "openai/gpt-oss-20b"
    ),
    NVIDIA_NIM(
        displayName = "NVIDIA NIM",
        shortLabel = "NVIDIA",
        defaultBaseUrl = "https://integrate.api.nvidia.com/v1",
        defaultModelName = ""
    ),
    GROK_XAI(
        displayName = "xAI (Grok)",
        shortLabel = "xAI",
        defaultBaseUrl = "https://api.x.ai/v1",
        defaultModelName = "grok-4.7",
        isUsageBilled = true
    )
}

/**
 * User-configurable Cloud LLM endpoint configuration.
 * Never hardcodes API keys.
 */
data class CloudLlmConfig(
    val provider: CloudProvider = CloudProvider.GEMINI_AI_STUDIO,
    val endpointUrl: String = provider.defaultBaseUrl,
    val modelName: String = provider.defaultModelName,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS
) {
    init {
        require(timeoutMs in MIN_TIMEOUT_MS..MAX_TIMEOUT_MS) {
            "timeoutMs must be between $MIN_TIMEOUT_MS and $MAX_TIMEOUT_MS."
        }
    }

    val isConfigured: Boolean
        get() = endpointUrl.isNotBlank() && modelName.isNotBlank()

    companion object {
        const val DEFAULT_NIM_ENDPOINT = "https://integrate.api.nvidia.com/v1/chat/completions"
        const val DEFAULT_TIMEOUT_MS = 20_000L
        const val MIN_TIMEOUT_MS = 1_000L
        const val MAX_TIMEOUT_MS = 60_000L
    }
}

/**
 * Persisted non-secret assistant preferences.
 * Default [speechInputMode] is [SpeechInputMode.AUTO_CONNECTIVITY]:
 * Android SpeechRecognizer when validated internet is available, Moonshine offline otherwise.
 */
data class AssistantPreferences(
    val speechInputMode: SpeechInputMode = SpeechInputMode.AUTO_CONNECTIVITY,
    val brainMode: BrainMode = BrainMode.LOCAL,
    val localSubMode: LocalSubMode = LocalSubMode.CHAT,
    val cloudConfig: CloudLlmConfig = CloudLlmConfig()
)

/**
 * Pure-Kotlin persistence interface for non-secret assistant settings.
 */
interface AssistantPreferencesStore {
    fun load(): AssistantPreferences
    fun saveSpeechInputMode(mode: SpeechInputMode)
    fun saveBrainMode(mode: BrainMode)
    fun saveLocalSubMode(subMode: LocalSubMode) {}
    fun saveCloudConfig(config: CloudLlmConfig)
    fun saveProviderModel(provider: CloudProvider, modelName: String) {}
    fun saveActiveCloudProvider(provider: CloudProvider) {}
    fun loadConfigForProvider(provider: CloudProvider): CloudLlmConfig =
        CloudLlmConfig(provider = provider)
}

/**
 * Pure-Kotlin secret storage contract for user-provided API keys.
 * Supports isolated per-provider slots so Google AI Studio keys never overwrite NVIDIA keys.
 * Implementations must encrypt credentials at rest and never log key material.
 */
interface CredentialStore {
    fun saveApiKey(apiKey: String): Result<Unit>
    fun loadApiKey(): String?
    fun clearApiKey(): Result<Unit>
    fun hasApiKey(): Boolean = !loadApiKey().isNullOrBlank()

    fun saveApiKeyForProvider(providerId: String, apiKey: String): Result<Unit> = saveApiKey(apiKey)
    fun loadApiKeyForProvider(providerId: String): String? = loadApiKey()
    fun clearApiKeyForProvider(providerId: String): Result<Unit> = clearApiKey()
    fun hasApiKeyForProvider(providerId: String): Boolean = !loadApiKeyForProvider(providerId).isNullOrBlank()
}
