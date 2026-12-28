package com.skyagent.settings

import android.content.Context
import com.skyagent.voice.SpeechInputMode

/**
 * Android SharedPreferences (`MODE_PRIVATE`) implementation of [AssistantPreferencesStore].
 * Stores non-secret preferences separately per [CloudProvider] so switching presets never
 * overwrites another provider's endpoint or model name.
 */
class AndroidAssistantPreferencesStore(
    context: Context
) : AssistantPreferencesStore {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): AssistantPreferences {
        val speechMode = prefs.getString(KEY_SPEECH_MODE, null)
            ?.let { raw -> SpeechInputMode.entries.firstOrNull { it.name == raw } }
            ?: SpeechInputMode.AUTO_CONNECTIVITY

        val brainMode = prefs.getString(KEY_BRAIN_MODE, null)
            ?.let { raw -> BrainMode.entries.firstOrNull { it.name == raw } }
            ?: BrainMode.LOCAL

        val localSubMode = prefs.getString(KEY_LOCAL_SUB_MODE, null)
            ?.let { raw -> LocalSubMode.entries.firstOrNull { it.name == raw } }
            ?: LocalSubMode.CHAT

        val provider = prefs.getString(KEY_ACTIVE_CLOUD_PROVIDER, null)
            ?.let { raw -> CloudProvider.entries.firstOrNull { it.name == raw } }
            ?: CloudProvider.GEMINI_AI_STUDIO

        return AssistantPreferences(
            speechInputMode = speechMode,
            brainMode = brainMode,
            localSubMode = localSubMode,
            cloudConfig = loadConfigForProvider(provider)
        )
    }

    override fun loadConfigForProvider(provider: CloudProvider): CloudLlmConfig {
        val suffix = provider.name
        val endpoint = prefs.getString("${KEY_CLOUD_ENDPOINT}_$suffix", null)
            ?.takeIf { it.isNotBlank() }
            ?: prefs.getString(KEY_LEGACY_ENDPOINT, null)
                ?.takeIf { provider == CloudProvider.NVIDIA_NIM && it.isNotBlank() }
            ?: provider.defaultBaseUrl

        val modelName = prefs.getString("${KEY_CLOUD_MODEL}_$suffix", null)
            ?.takeIf { it.isNotBlank() }
            ?: if (provider == CloudProvider.NVIDIA_NIM) {
                prefs.getString(KEY_LEGACY_MODEL, null).orEmpty()
            } else {
                provider.defaultModelName
            }

        val timeoutMs = prefs.getLong("${KEY_CLOUD_TIMEOUT_MS}_$suffix", CloudLlmConfig.DEFAULT_TIMEOUT_MS)
            .coerceIn(CloudLlmConfig.MIN_TIMEOUT_MS, CloudLlmConfig.MAX_TIMEOUT_MS)

        return CloudLlmConfig(
            provider = provider,
            endpointUrl = endpoint,
            modelName = modelName,
            timeoutMs = timeoutMs
        )
    }

    override fun saveSpeechInputMode(mode: SpeechInputMode) {
        prefs.edit().putString(KEY_SPEECH_MODE, mode.name).apply()
    }

    override fun saveBrainMode(mode: BrainMode) {
        prefs.edit().putString(KEY_BRAIN_MODE, mode.name).apply()
    }

    override fun saveLocalSubMode(subMode: LocalSubMode) {
        prefs.edit().putString(KEY_LOCAL_SUB_MODE, subMode.name).apply()
    }

    override fun saveCloudConfig(config: CloudLlmConfig) {
        val suffix = config.provider.name
        prefs.edit()
            .putString(KEY_ACTIVE_CLOUD_PROVIDER, config.provider.name)
            .putString("${KEY_CLOUD_ENDPOINT}_$suffix", config.endpointUrl.trim())
            .putString("${KEY_CLOUD_MODEL}_$suffix", config.modelName.trim())
            .putLong(
                "${KEY_CLOUD_TIMEOUT_MS}_$suffix",
                config.timeoutMs.coerceIn(CloudLlmConfig.MIN_TIMEOUT_MS, CloudLlmConfig.MAX_TIMEOUT_MS)
            )
            .apply()
    }

    override fun saveProviderModel(provider: CloudProvider, modelName: String) {
        val suffix = provider.name
        prefs.edit()
            .putString("${KEY_CLOUD_ENDPOINT}_$suffix", provider.defaultBaseUrl)
            .putString("${KEY_CLOUD_MODEL}_$suffix", modelName.trim())
            .apply()
    }

    override fun saveActiveCloudProvider(provider: CloudProvider) {
        prefs.edit()
            .putString(KEY_ACTIVE_CLOUD_PROVIDER, provider.name)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "nova_assistant_preferences"
        private const val KEY_SPEECH_MODE = "speech_input_mode"
        private const val KEY_BRAIN_MODE = "brain_mode"
        private const val KEY_LOCAL_SUB_MODE = "local_sub_mode"
        private const val KEY_ACTIVE_CLOUD_PROVIDER = "active_cloud_provider"
        private const val KEY_CLOUD_ENDPOINT = "cloud_endpoint_url"
        private const val KEY_CLOUD_MODEL = "cloud_model_name"
        private const val KEY_CLOUD_TIMEOUT_MS = "cloud_timeout_ms"
        private const val KEY_LEGACY_ENDPOINT = "cloud_endpoint_url"
        private const val KEY_LEGACY_MODEL = "cloud_model_name"
    }
}
