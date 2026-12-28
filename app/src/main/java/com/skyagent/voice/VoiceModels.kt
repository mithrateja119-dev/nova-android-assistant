package com.skyagent.voice

/**
 * User-selectable speech recognition provider.
 * Completely independent of planning [com.skyagent.settings.BrainMode] and connectivity.
 * Nova must NEVER silently switch between providers.
 */
enum class SpeechInputMode(val displayName: String) {
    /** Default: Android SpeechRecognizer when validated internet is available; Moonshine offline otherwise. */
    AUTO_CONNECTIVITY("Auto (Android online / Moonshine offline)"),
    MOONSHINE_OFFLINE("Moonshine (Offline)"),
    ANDROID_SPEECH_RECOGNIZER("Android SpeechRecognizer")
}

/**
 * English streaming model tiers supported for on-device benchmarking.
 * Constants match verified ai.moonshine.voice.JNI values (0.1.6):
 * - MOONSHINE_MODEL_ARCH_TINY_STREAMING = 2
 * - MOONSHINE_MODEL_ARCH_SMALL_STREAMING = 4
 * Medium Streaming (5) is intentionally not the default.
 */
enum class MoonshineModelTier(
    val archId: Int,
    val displayName: String
) {
    TINY_STREAMING(archId = 2, displayName = "Tiny Streaming"),
    SMALL_STREAMING(archId = 4, displayName = "Small Streaming")
}

/**
 * Voice session lifecycle states covering both speech input and TTS output.
 */
enum class VoiceSessionState {
    IDLE,
    LISTENING,
    TRANSCRIBING,
    AWAITING_TRANSCRIPT_CONFIRMATION,
    TRANSCRIPT_READY,
    RESPONDING,
    STOPPING,
    CANCELLED,
    ERROR,
    INCOMPLETE_CANDIDATE
}

/**
 * Explicit reason explaining how the current voice turn ended/finalized.
 * Never inferred from UI state alone.
 */
enum class FinalizationReason {
    NATURAL_VAD_COMPLETION,
    MANUAL_STOP_FINISH,
    CANCEL,
    LIFECYCLE_INTERRUPTION
}

/**
 * Runtime RECORD_AUDIO permission status tracked by the UI.
 */
enum class MicPermissionState {
    GRANTED,
    DENIED,
    PERMANENTLY_DENIED
}

/**
 * Events emitted by a [VoiceRecognizer] implementation during initialization or listening.
 */
sealed class VoiceRecognizerEvent {
    data class ModelProgress(val progress: Float, val message: String) : VoiceRecognizerEvent()
    data class Partial(val text: String) : VoiceRecognizerEvent()
    data class Final(val text: String, val latencyMs: Int? = null) : VoiceRecognizerEvent()
    data class Error(val code: String, val message: String) : VoiceRecognizerEvent()
}

/**
 * Immutable UI/observer snapshot of the active voice session.
 */
data class VoiceSessionSnapshot(
    val speechInputMode: SpeechInputMode = SpeechInputMode.AUTO_CONNECTIVITY,
    val activeSpeechProvider: SpeechInputMode = SpeechInputMode.MOONSHINE_OFFLINE,
    val state: VoiceSessionState = VoiceSessionState.IDLE,
    val modelTier: MoonshineModelTier = MoonshineModelTier.TINY_STREAMING,
    val isModelLoaded: Boolean = false,
    val isModelInitializing: Boolean = false,
    val modelProgress: Float = 0f,
    val modelStatusMessage: String = "Not loaded",
    val lastModelInitMs: Long? = null,
    val firstPartialLatencyMs: Long? = null,
    val lastFinalLatencyMs: Int? = null,
    val partialTranscript: String = "",
    val pendingReviewTranscript: String = "",
    val finalTranscript: String = "",
    val finalizationReason: FinalizationReason? = null,
    val incompleteTranscript: String = "",
    val isIncompleteCandidate: Boolean = false,
    val incompleteReason: String? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val ttsStatus: TtsStatus = TtsStatus.UNINITIALIZED,
    val isSpeaking: Boolean = false,
    val activeSpeechText: String = "",
    val lastTtsMessage: String? = null,
    val ttsErrorMessage: String? = null,
    val autoSpeakConfirmation: Boolean = false,
    val permissionState: MicPermissionState = MicPermissionState.DENIED,
    val sessionCount: Int = 0
)

/**
 * Clean handoff interface for future integration (e.g., AgentSession in later phases).
 * The voice module outputs transcripts only and never executes accessibility actions directly.
 */
fun interface VoiceTranscriptListener {
    fun onTranscriptReady(transcript: String, modelTier: MoonshineModelTier)
}
