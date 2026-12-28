package com.skyagent.voice

/**
 * Lifecycle status of the [SpeechSynthesizer].
 */
enum class TtsStatus {
    UNINITIALIZED,
    INITIALIZING,
    READY,
    SPEAKING,
    ERROR,
    SHUTDOWN
}

/**
 * Events emitted by a [SpeechSynthesizer] implementation.
 */
sealed class TtsEvent {
    data class Started(val utteranceId: String) : TtsEvent()
    data class Completed(val utteranceId: String) : TtsEvent()
    data class Cancelled(val utteranceId: String) : TtsEvent()
    data class Error(
        val utteranceId: String,
        val code: String,
        val message: String
    ) : TtsEvent()
    data class AudioFocusLost(val permanent: Boolean) : TtsEvent()
}

/**
 * Platform-independent Text-to-Speech abstraction.
 * Uses Android's built-in TextToSpeech in production (zero external TTS dependencies).
 */
interface SpeechSynthesizer {
    val status: TtsStatus
    val isSpeaking: Boolean

    /**
     * Initializes the TTS engine off the blocking UI path.
     */
    suspend fun initialize(): Result<Unit>

    /**
     * Speaks [text] and delivers utterance lifecycle callbacks to [onEvent].
     * Returns the utterance ID on successful dispatch.
     */
    suspend fun speak(text: String, onEvent: (TtsEvent) -> Unit): Result<String>

    /**
     * Immediately interrupts active speech and releases playback audio focus.
     */
    suspend fun stop()

    /**
     * Stops any active speech, releases audio focus, and shuts down the engine.
     * Safe and idempotent to call multiple times.
     */
    suspend fun shutdown()
}
