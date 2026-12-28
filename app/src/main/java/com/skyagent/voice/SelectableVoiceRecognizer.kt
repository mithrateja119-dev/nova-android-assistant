package com.skyagent.voice

/**
 * Delegates [VoiceRecognizer] calls strictly to the resolved [SpeechInputMode].
 *
 * Default policy (`AUTO_CONNECTIVITY`):
 * - Validated internet available (Wi-Fi or cellular) -> Android SpeechRecognizer.
 * - Validated internet unavailable -> Moonshine offline.
 *
 * Guarantees:
 * - Provider is selected ONCE at the beginning of each listening session (in [initialize] /
 *   [startListening]) and latched for the entire session.
 * - Network changes halfway through listening NEVER switch the active recognizer.
 * - When internet returns, Android SpeechRecognizer is selected on the NEXT session.
 * - If Android SpeechRecognizer fails while validated internet is available, the error is
 *   reported directly — NEVER silently switched to Moonshine.
 * - Manual diagnostic overrides (`MOONSHINE_OFFLINE`, `ANDROID_SPEECH_RECOGNIZER`) remain supported.
 */
class SelectableVoiceRecognizer(
    private val moonshineRecognizer: VoiceRecognizer,
    private val androidRecognizer: VoiceRecognizer,
    private val connectivityChecker: ConnectivityChecker = ConnectivityChecker { false },
    initialMode: SpeechInputMode = SpeechInputMode.AUTO_CONNECTIVITY
) : VoiceRecognizer {

    @Volatile
    private var _selectedMode: SpeechInputMode = initialMode
    val selectedMode: SpeechInputMode
        get() = _selectedMode

    @Volatile
    private var _activeSessionProvider: SpeechInputMode = resolveTargetProvider(initialMode)
    val activeSessionProvider: SpeechInputMode
        get() = _activeSessionProvider

    @Volatile
    private var sessionLatched: Boolean = false

    private fun resolveTargetProvider(mode: SpeechInputMode): SpeechInputMode = when (mode) {
        SpeechInputMode.AUTO_CONNECTIVITY ->
            if (connectivityChecker.hasValidatedInternet()) {
                SpeechInputMode.ANDROID_SPEECH_RECOGNIZER
            } else {
                SpeechInputMode.MOONSHINE_OFFLINE
            }
        SpeechInputMode.MOONSHINE_OFFLINE -> SpeechInputMode.MOONSHINE_OFFLINE
        SpeechInputMode.ANDROID_SPEECH_RECOGNIZER -> SpeechInputMode.ANDROID_SPEECH_RECOGNIZER
    }

    private fun providerInstance(provider: SpeechInputMode): VoiceRecognizer = when (provider) {
        SpeechInputMode.ANDROID_SPEECH_RECOGNIZER -> androidRecognizer
        SpeechInputMode.MOONSHINE_OFFLINE,
        SpeechInputMode.AUTO_CONNECTIVITY -> moonshineRecognizer
    }

    private fun currentActive(): VoiceRecognizer {
        if (!sessionLatched) {
            _activeSessionProvider = resolveTargetProvider(_selectedMode)
        }
        return providerInstance(_activeSessionProvider)
    }

    override val isLoaded: Boolean
        get() = currentActive().isLoaded

    override val isListening: Boolean
        get() = providerInstance(_activeSessionProvider).isListening

    override val activeModelTier: MoonshineModelTier
        get() = providerInstance(_activeSessionProvider).activeModelTier

    /**
     * Previews which concrete provider would be used if a new session started right now.
     */
    fun peekResolvedProvider(): SpeechInputMode =
        if (sessionLatched) _activeSessionProvider else resolveTargetProvider(_selectedMode)

    /**
     * Explicitly updates the speech mode (`AUTO_CONNECTIVITY`, `MOONSHINE_OFFLINE`, or
     * `ANDROID_SPEECH_RECOGNIZER`). Returns false if currently listening.
     */
    suspend fun selectMode(newMode: SpeechInputMode): Boolean {
        if (sessionLatched || isListening) return false
        _selectedMode = newMode
        _activeSessionProvider = resolveTargetProvider(newMode)
        return true
    }

    override suspend fun initialize(
        modelTier: MoonshineModelTier,
        onProgress: (Float, String) -> Unit
    ): Result<Long> {
        if (!sessionLatched) {
            _activeSessionProvider = resolveTargetProvider(_selectedMode)
        }
        val target = _activeSessionProvider
        val result = providerInstance(target).initialize(modelTier, onProgress)
        if (result.isFailure && target == SpeechInputMode.MOONSHINE_OFFLINE) {
            val detail = result.exceptionOrNull()?.message ?: "model unavailable"
            return Result.failure(
                IllegalStateException(
                    "No validated internet and Moonshine offline model is unavailable ($detail)."
                )
            )
        }
        return result
    }

    override suspend fun startListening(
        onEvent: (VoiceRecognizerEvent) -> Unit
    ): Result<Unit> {
        // Latch the provider at session start so mid-session connectivity changes cannot swap it.
        if (!sessionLatched) {
            _activeSessionProvider = resolveTargetProvider(_selectedMode)
            sessionLatched = true
        }
        val target = _activeSessionProvider
        val result = providerInstance(target).startListening(onEvent)
        if (result.isFailure) {
            sessionLatched = false
        }
        return result
    }

    override suspend fun finishListening() {
        providerInstance(_activeSessionProvider).finishListening()
    }

    override suspend fun cancelListening() {
        try {
            providerInstance(_activeSessionProvider).cancelListening()
        } finally {
            sessionLatched = false
        }
    }

    override suspend fun release() {
        sessionLatched = false
        moonshineRecognizer.release()
        androidRecognizer.release()
    }
}
