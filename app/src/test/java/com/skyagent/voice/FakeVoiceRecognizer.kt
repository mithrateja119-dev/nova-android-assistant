package com.skyagent.voice

/**
 * Pure JVM fake [VoiceRecognizer] for testing [VoiceSessionManager] without audio hardware.
 */
class FakeVoiceRecognizer : VoiceRecognizer {
    override var isLoaded: Boolean = false
        private set
    override var isListening: Boolean = false
        private set
    override var activeModelTier: MoonshineModelTier = MoonshineModelTier.TINY_STREAMING
        private set

    var initializeCount: Int = 0
    var startCount: Int = 0
    var finishCount: Int = 0
    var cancelCount: Int = 0
    var stopCount: Int = 0
    var releaseCount: Int = 0

    /**
     * When true, simulates Moonshine 0.1.6 where `cancelListening()` calls `close()` to
     * actually release the physical microphone, unloading the warm model instance.
     */
    var unloadOnCancel: Boolean = false

    var nextInitResult: Result<Long> = Result.success(120L)
    var nextStartResult: Result<Unit> = Result.success(Unit)

    private var listener: ((VoiceRecognizerEvent) -> Unit)? = null

    override suspend fun initialize(
        modelTier: MoonshineModelTier,
        onProgress: (Float, String) -> Unit
    ): Result<Long> {
        initializeCount++
        onProgress(0.5f, "Loading ${modelTier.displayName}...")
        val result = nextInitResult
        if (result.isSuccess) {
            isLoaded = true
            activeModelTier = modelTier
            onProgress(1f, "Ready")
        }
        return result
    }

    override suspend fun startListening(onEvent: (VoiceRecognizerEvent) -> Unit): Result<Unit> {
        startCount++
        val result = nextStartResult
        if (result.isSuccess) {
            isListening = true
            listener = onEvent
        }
        return result
    }

    override suspend fun finishListening() {
        finishCount++
        stopCount++
        isListening = false
        // Intentionally KEEP listener attached so delayed Final events can still be delivered.
    }

    override suspend fun cancelListening() {
        cancelCount++
        stopCount++
        isListening = false
        listener = null
        if (unloadOnCancel) {
            isLoaded = false
        }
    }

    override suspend fun release() {
        releaseCount++
        isListening = false
        isLoaded = false
        listener = null
    }

    fun emit(event: VoiceRecognizerEvent) {
        listener?.invoke(event)
    }

    fun captureCallback(): ((VoiceRecognizerEvent) -> Unit)? = listener
}
