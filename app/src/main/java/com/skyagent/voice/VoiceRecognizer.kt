package com.skyagent.voice

/**
 * Platform-independent speech recognizer abstraction.
 *
 * Lifecycle separation:
 * - [initialize]: loads/caches model weights (reused across push-to-talk sessions when possible).
 * - [startListening]: opens microphone and begins streaming recognition.
 * - [stopListening]: stops microphone capture & releases audio input while keeping model loaded.
 * - [release]: stops listening (if active) AND frees native model resources.
 */
interface VoiceRecognizer {
    val isLoaded: Boolean
    val isListening: Boolean
    val activeModelTier: MoonshineModelTier

    /**
     * Initializes the specified [modelTier] off the main thread.
     * Returns model initialization duration in milliseconds.
     */
    suspend fun initialize(
        modelTier: MoonshineModelTier,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): Result<Long>

    /**
     * Starts foreground microphone capture and streaming speech recognition.
     */
    suspend fun startListening(onEvent: (VoiceRecognizerEvent) -> Unit): Result<Unit>

    /**
     * Stops accepting new microphone input and requests finalization, keeping the active
     * callback attached so any flushed Final event can be delivered before timeout.
     */
    suspend fun finishListening()

    /**
     * Immediately invalidates the active callback generation and stops/releases the
     * physical microphone capture pipeline.
     */
    suspend fun cancelListening()

    /**
     * Stops microphone capture and guarantees the audio input device is released.
     * Defaults to [cancelListening].
     */
    suspend fun stopListening() {
        cancelListening()
    }

    /**
     * Stops listening (if active) and destroys native transcriber/model resources.
     */
    suspend fun release()
}
