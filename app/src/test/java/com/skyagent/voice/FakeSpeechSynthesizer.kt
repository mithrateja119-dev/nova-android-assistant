package com.skyagent.voice

/**
 * Pure JVM fake [SpeechSynthesizer] for testing TTS lifecycle and interruption semantics.
 */
class FakeSpeechSynthesizer : SpeechSynthesizer {
    override var status: TtsStatus = TtsStatus.UNINITIALIZED
        private set
    override var isSpeaking: Boolean = false
        private set

    var initCount: Int = 0
    var speakCount: Int = 0
    var stopCount: Int = 0
    var shutdownCount: Int = 0

    var lastSpokenText: String? = null
    var nextInitResult: Result<Unit> = Result.success(Unit)
    var nextSpeakResult: Result<String> = Result.success("fake-utt-1")

    var onSpeakInvoked: (() -> Unit)? = null

    private var listener: ((TtsEvent) -> Unit)? = null
    private var activeId: String? = null

    override suspend fun initialize(): Result<Unit> {
        initCount++
        val result = nextInitResult
        status = if (result.isSuccess) TtsStatus.READY else TtsStatus.ERROR
        return result
    }

    override suspend fun speak(text: String, onEvent: (TtsEvent) -> Unit): Result<String> {
        speakCount++
        onSpeakInvoked?.invoke()
        val result = nextSpeakResult
        if (result.isSuccess) {
            lastSpokenText = text
            isSpeaking = true
            status = TtsStatus.SPEAKING
            activeId = result.getOrNull()
            listener = onEvent
        }
        return result
    }

    override suspend fun stop() {
        stopCount++
        isSpeaking = false
        listener = null
        activeId = null
        if (status == TtsStatus.SPEAKING) {
            status = TtsStatus.READY
        }
    }

    override suspend fun shutdown() {
        shutdownCount++
        isSpeaking = false
        listener = null
        activeId = null
        status = TtsStatus.SHUTDOWN
    }

    fun emit(event: TtsEvent) {
        when (event) {
            is TtsEvent.Completed,
            is TtsEvent.Cancelled,
            is TtsEvent.AudioFocusLost,
            is TtsEvent.Error -> {
                isSpeaking = false
                if (status == TtsStatus.SPEAKING) status = TtsStatus.READY
            }
            is TtsEvent.Started -> {
                isSpeaking = true
                status = TtsStatus.SPEAKING
            }
        }
        listener?.invoke(event)
    }

    fun captureCallback(): ((TtsEvent) -> Unit)? = listener

    fun currentUtteranceId(): String? = activeId
}
