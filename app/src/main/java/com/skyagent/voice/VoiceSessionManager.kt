package com.skyagent.voice

import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Manages foreground push-to-talk English voice sessions and coordinated TTS responses
 * independently of AccessibilityService.
 *
 * Enforced invariants:
 * - Only one active Moonshine recording session at a time.
 * - `finishListening()` keeps callback attached for bounded finalization; `cancelListening()`
 *   invalidates callbacks AND closes/releases the physical microphone handle.
 * - Physical microphone is released on EVERY exit path (normal final, incomplete timeout,
 *   cancel, error, lifecycle pause, TTS start, unload, and destroy).
 * - No normal Moonshine recording starts while TTS is speaking (`RESPONDING`) or stopping (`STOPPING`).
 * - `INCOMPLETE_CANDIDATE` is protected from accidental `startPushToTalk()` overwrites;
 *   requires explicit `confirmIncompleteCandidate()` or `retryFromIncomplete()`.
 * - No duplicate TTS sessions.
 * - Late callbacks from older recording or TTS sessions cannot mutate newer sessions.
 */
class VoiceSessionManager(
    private val recognizer: VoiceRecognizer,
    private val scope: CoroutineScope,
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val speechSynthesizer: SpeechSynthesizer? = null,
    private val transcriptListener: VoiceTranscriptListener? = null,
    private val noSpeechTimeoutMs: Long = DEFAULT_NO_SPEECH_TIMEOUT_MS,
    private val maxRecordingDurationMs: Long = DEFAULT_MAX_DURATION_MS,
    private val finalizeTimeoutMs: Long = DEFAULT_FINALIZE_TIMEOUT_MS,
    autoSpeakConfirmation: Boolean = false,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val sessionMutex = Mutex()

    private val _snapshot = MutableStateFlow(
        VoiceSessionSnapshot(
            autoSpeakConfirmation = autoSpeakConfirmation,
            ttsStatus = speechSynthesizer?.status ?: TtsStatus.UNINITIALIZED
        )
    )
    val snapshot: StateFlow<VoiceSessionSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var sessionJob: Job? = null

    @Volatile
    private var silenceTimerJob: Job? = null

    @Volatile
    private var maxDurationJob: Job? = null

    @Volatile
    private var finalizeTimerJob: Job? = null

    @Volatile
    private var listeningStartedMs: Long = 0L

    @Volatile
    private var sessionActiveId: Int = 0

    @Volatile
    private var ttsSessionId: Int = 0

    @Volatile
    private var activeFinalizationReason: FinalizationReason? = null

    fun setAutoSpeakConfirmation(enabled: Boolean) {
        _snapshot.update { it.copy(autoSpeakConfirmation = enabled) }
    }

    fun updateSpeechInputMode(
        mode: SpeechInputMode,
        activeProvider: SpeechInputMode = mode
    ) {
        _snapshot.update {
            it.copy(
                speechInputMode = mode,
                activeSpeechProvider = activeProvider,
                errorCode = null,
                errorMessage = null
            )
        }
    }

    fun updatePermissionState(state: MicPermissionState) {
        _snapshot.update { current ->
            val clearPermError = state == MicPermissionState.GRANTED && current.errorCode == ERROR_PERMISSION_DENIED
            current.copy(
                permissionState = state,
                state = if (clearPermError) VoiceSessionState.IDLE else current.state,
                errorCode = if (clearPermError) null else current.errorCode,
                errorMessage = if (clearPermError) null else current.errorMessage
            )
        }
    }

    fun selectModelTier(tier: MoonshineModelTier) {
        val current = _snapshot.value
        if (current.state == VoiceSessionState.LISTENING ||
            current.state == VoiceSessionState.TRANSCRIBING ||
            current.state == VoiceSessionState.RESPONDING ||
            current.state == VoiceSessionState.STOPPING ||
            current.isModelInitializing
        ) {
            logWarn("Ignoring model switch to ${tier.displayName} while session is active.")
            return
        }
        val alreadyLoadedSame = recognizer.isLoaded && recognizer.activeModelTier == tier
        _snapshot.update {
            it.copy(
                modelTier = tier,
                isModelLoaded = alreadyLoadedSame,
                modelStatusMessage = if (alreadyLoadedSame) "Ready (${tier.displayName})" else "Will load on next session",
                errorCode = null,
                errorMessage = null
            )
        }
    }

    /**
     * Starts a foreground push-to-talk listening session.
     * Blocked while initializing, listening, transcribing, speaking (`RESPONDING`),
     * stopping (`STOPPING`), or while an unconfirmed `INCOMPLETE_CANDIDATE` exists.
     */
    fun startPushToTalk(): Boolean {
        val current = _snapshot.value
        if (current.isModelInitializing ||
            current.state == VoiceSessionState.LISTENING ||
            current.state == VoiceSessionState.TRANSCRIBING ||
            current.state == VoiceSessionState.AWAITING_TRANSCRIPT_CONFIRMATION ||
            current.state == VoiceSessionState.RESPONDING ||
            current.state == VoiceSessionState.STOPPING ||
            current.state == VoiceSessionState.INCOMPLETE_CANDIDATE ||
            current.isIncompleteCandidate ||
            current.pendingReviewTranscript.isNotBlank() ||
            current.isSpeaking ||
            speechSynthesizer?.isSpeaking == true
        ) {
            logWarn(
                "Ignoring startPushToTalk() while state=${current.state}, init=${current.isModelInitializing}, speaking=${current.isSpeaking}, incomplete=${current.isIncompleteCandidate}, reviewPending=${current.pendingReviewTranscript.isNotBlank()}."
            )
            return false
        }

        if (current.permissionState != MicPermissionState.GRANTED) {
            logWarn("startPushToTalk() blocked: permission=${current.permissionState}.")
            _snapshot.update {
                it.copy(
                    state = VoiceSessionState.ERROR,
                    errorCode = ERROR_PERMISSION_DENIED,
                    errorMessage = if (current.permissionState == MicPermissionState.PERMANENTLY_DENIED) {
                        "Microphone permission permanently denied. Enable it in App Settings."
                    } else {
                        "Microphone permission is required to start listening."
                    }
                )
            }
            return false
        }

        val targetTier = current.modelTier
        val sessionId = current.sessionCount + 1
        sessionActiveId = sessionId
        activeFinalizationReason = null

        sessionJob = scope.launch(workerDispatcher) {
            sessionMutex.withLock {
                if (sessionActiveId != sessionId) return@withLock

                _snapshot.update {
                    it.copy(
                        state = VoiceSessionState.IDLE,
                        isModelInitializing = !(recognizer.isLoaded && recognizer.activeModelTier == targetTier),
                        partialTranscript = "",
                        pendingReviewTranscript = "",
                        finalTranscript = "",
                        finalizationReason = null,
                        incompleteTranscript = "",
                        isIncompleteCandidate = false,
                        incompleteReason = null,
                        firstPartialLatencyMs = null,
                        lastFinalLatencyMs = null,
                        errorCode = null,
                        errorMessage = null,
                        ttsErrorMessage = null,
                        sessionCount = sessionId
                    )
                }

                // 1. Initialize or reuse model off main thread.
                if (!recognizer.isLoaded || recognizer.activeModelTier != targetTier) {
                    _snapshot.update {
                        it.copy(
                            isModelInitializing = true,
                            modelProgress = 0f,
                            modelStatusMessage = "Loading ${targetTier.displayName}..."
                        )
                    }
                    val initResult = recognizer.initialize(targetTier) { progress, message ->
                        if (sessionActiveId == sessionId) {
                            _snapshot.update {
                                it.copy(
                                    modelProgress = progress.coerceIn(0f, 1f),
                                    modelStatusMessage = message
                                )
                            }
                        }
                    }
                    if (sessionActiveId != sessionId) {
                        withContext(NonCancellable) { recognizer.cancelListening() }
                        return@withLock
                    }
                    if (initResult.isFailure) {
                        val err = initResult.exceptionOrNull()
                        val msg = err?.message ?: err?.javaClass?.simpleName ?: "Model initialization failed"
                        finishWithError(sessionId, ERROR_MODEL_INIT_FAILED, msg)
                        return@withLock
                    }
                    val initMs = initResult.getOrNull() ?: 0L
                    _snapshot.update {
                        it.copy(
                            isModelInitializing = false,
                            isModelLoaded = true,
                            modelProgress = 1f,
                            modelStatusMessage = "Ready (${targetTier.displayName})",
                            lastModelInitMs = initMs
                        )
                    }
                } else {
                    _snapshot.update {
                        it.copy(
                            isModelInitializing = false,
                            isModelLoaded = true,
                            modelStatusMessage = "Ready (${targetTier.displayName})"
                        )
                    }
                }

                // 2. Start microphone capture + built-in VAD streaming.
                listeningStartedMs = clockMs()
                val startResult = recognizer.startListening { event ->
                    handleRecognizerEvent(sessionId, event)
                }
                if (startResult.isFailure) {
                    val err = startResult.exceptionOrNull()
                    val code = if (err is SecurityException) ERROR_PERMISSION_DENIED else ERROR_START_FAILED
                    val msg = err?.message ?: err?.javaClass?.simpleName ?: "Failed to start microphone"
                    finishWithError(sessionId, code, msg)
                    return@withLock
                }

                if (sessionActiveId != sessionId) {
                    withContext(NonCancellable) { recognizer.cancelListening() }
                    return@withLock
                }

                _snapshot.update {
                    it.copy(
                        state = VoiceSessionState.LISTENING,
                        errorCode = null,
                        errorMessage = null
                    )
                }
                logDebug("Session #$sessionId -> LISTENING (${targetTier.displayName})")
                armTimeouts(sessionId)
            }
        }
        return true
    }

    /**
     * Stops accepting new microphone input and moves from LISTENING to TRANSCRIBING so Moonshine
     * can flush any pending finalized utterance cleanly while retaining the active callback
     * until either a genuine Final event arrives or the finalize timeout fires.
     */
    fun stopAndTranscribe() {
        val current = _snapshot.value
        val activeId = sessionActiveId
        if (current.state != VoiceSessionState.LISTENING) {
            return
        }

        cancelTimers()
        activeFinalizationReason = FinalizationReason.MANUAL_STOP_FINISH
        _snapshot.update {
            it.copy(
                state = VoiceSessionState.TRANSCRIBING,
                finalizationReason = FinalizationReason.MANUAL_STOP_FINISH
            )
        }
        logDebug("Session #$activeId -> TRANSCRIBING (MANUAL_STOP_FINISH, awaiting Final for review)")

        scope.launch(workerDispatcher) {
            withContext(NonCancellable) {
                recognizer.finishListening()
            }
            if (sessionActiveId != activeId || _snapshot.value.state != VoiceSessionState.TRANSCRIBING) {
                return@launch
            }
            armFinalizeTimeout(activeId)
        }
    }

    /**
     * Cancels active initialization, listening, or transcription immediately:
     * - Immediately invalidates callback generation and closes/releases the microphone.
     * - Discards partial transcript.
     * - Never sets finalTranscript or notifies VoiceTranscriptListener.
     * - Transitions to CANCELLED (never ERROR).
     */
    fun cancel(reason: FinalizationReason = FinalizationReason.CANCEL) {
        val current = _snapshot.value
        val wasActive = current.isModelInitializing ||
            current.state == VoiceSessionState.LISTENING ||
            current.state == VoiceSessionState.TRANSCRIBING
        if (!wasActive) {
            return
        }

        val cancelGen = sessionActiveId + 1
        sessionActiveId = cancelGen
        activeFinalizationReason = reason
        cancelTimers()
        sessionJob?.cancel()
        sessionJob = null

        _snapshot.update {
            it.copy(
                state = VoiceSessionState.CANCELLED,
                isModelInitializing = false,
                partialTranscript = "",
                pendingReviewTranscript = "",
                finalTranscript = "",
                finalizationReason = reason,
                incompleteTranscript = "",
                isIncompleteCandidate = false,
                incompleteReason = null,
                errorCode = null,
                errorMessage = null
            )
        }
        logDebug("Session cancelled ($reason); partial discarded, closing/releasing microphone.")

        scope.launch(workerDispatcher) {
            sessionMutex.withLock {
                withContext(NonCancellable) {
                    recognizer.cancelListening()
                }
                if (sessionActiveId == cancelGen) {
                    syncModelLoadedSnapshot()
                }
            }
        }
    }

    /**
     * Speaks [text] through Android TTS ONLY AFTER Moonshine microphone capture has
     * completely stopped and released.
     * Prevents duplicate TTS sessions.
     */
    fun speakResponse(text: String): Boolean {
        val tts = speechSynthesizer ?: run {
            _snapshot.update { it.copy(ttsErrorMessage = "TTS synthesizer is not configured.") }
            return false
        }

        val cleaned = text.trim()
        if (cleaned.isEmpty()) {
            return false
        }

        val current = _snapshot.value
        if (current.state == VoiceSessionState.RESPONDING ||
            current.state == VoiceSessionState.STOPPING ||
            current.isSpeaking ||
            tts.isSpeaking
        ) {
            logWarn("Ignoring duplicate speakResponse() while TTS is active or stopping.")
            return false
        }

        // Invalidate any lingering recognition session before speaking.
        sessionActiveId++
        cancelTimers()
        sessionJob?.cancel()
        sessionJob = null

        val activeTtsId = ttsSessionId + 1
        ttsSessionId = activeTtsId

        scope.launch(workerDispatcher) {
            sessionMutex.withLock {
                // Guarantee microphone capture is stopped & released BEFORE TTS begins.
                withContext(NonCancellable) {
                    recognizer.cancelListening()
                }
                syncModelLoadedSnapshot()
                if (ttsSessionId != activeTtsId) return@withLock

                if (tts.status == TtsStatus.UNINITIALIZED ||
                    tts.status == TtsStatus.SHUTDOWN ||
                    tts.status == TtsStatus.ERROR
                ) {
                    _snapshot.update {
                        it.copy(
                            ttsStatus = TtsStatus.INITIALIZING,
                            ttsErrorMessage = null
                        )
                    }
                    val initResult = tts.initialize()
                    if (ttsSessionId != activeTtsId) {
                        withContext(NonCancellable) { tts.stop() }
                        return@withLock
                    }
                    if (initResult.isFailure) {
                        val msg = initResult.exceptionOrNull()?.message ?: "TTS initialization failed."
                        _snapshot.update {
                            it.copy(
                                state = VoiceSessionState.ERROR,
                                ttsStatus = tts.status,
                                isSpeaking = false,
                                activeSpeechText = "",
                                ttsErrorMessage = msg,
                                errorCode = ERROR_TTS_INIT_FAILED,
                                errorMessage = msg
                            )
                        }
                        return@withLock
                    }
                }

                _snapshot.update {
                    it.copy(
                        state = VoiceSessionState.RESPONDING,
                        ttsStatus = TtsStatus.SPEAKING,
                        isSpeaking = true,
                        activeSpeechText = cleaned,
                        lastTtsMessage = "Speaking...",
                        ttsErrorMessage = null,
                        errorCode = null,
                        errorMessage = null
                    )
                }

                val speakResult = tts.speak(cleaned) { event ->
                    handleTtsEvent(activeTtsId, event)
                }
                if (speakResult.isFailure) {
                    val msg = speakResult.exceptionOrNull()?.message ?: "TTS speak failed."
                    if (ttsSessionId == activeTtsId) {
                        // Preserve accepted transcript state on TTS failure instead of clobbering it with ERROR.
                        _snapshot.update { currentSnap ->
                            if (currentSnap.finalTranscript.isNotBlank()) {
                                currentSnap.copy(
                                    state = VoiceSessionState.TRANSCRIPT_READY,
                                    ttsStatus = tts.status,
                                    isSpeaking = false,
                                    activeSpeechText = "",
                                    lastTtsMessage = "TTS failed",
                                    ttsErrorMessage = msg
                                )
                            } else {
                                currentSnap.copy(
                                    state = VoiceSessionState.ERROR,
                                    ttsStatus = tts.status,
                                    isSpeaking = false,
                                    activeSpeechText = "",
                                    lastTtsMessage = "TTS failed",
                                    ttsErrorMessage = msg,
                                    errorCode = ERROR_TTS_SPEAK_FAILED,
                                    errorMessage = msg
                                )
                            }
                        }
                    }
                    logError("TTS speak failed (transcript preserved): $msg")
                }
            }
        }
        return true
    }

    /**
     * Immediately interrupts active TTS playback without waiting for sentence completion.
     * Moves through `STOPPING` until `tts.stop()` (and audio-focus release) actually finishes,
     * only then returning to `IDLE` so a new Push-to-Talk session cannot overlap TTS teardown.
     */
    fun stopSpeaking() {
        val tts = speechSynthesizer ?: return
        val current = _snapshot.value
        val wasSpeaking = current.state == VoiceSessionState.RESPONDING || current.isSpeaking || tts.isSpeaking
        if (!wasSpeaking) {
            return
        }

        // Invalidate pending TTS callbacks immediately before stopping engine.
        val stopTtsId = ttsSessionId + 1
        ttsSessionId = stopTtsId

        _snapshot.update {
            it.copy(
                state = VoiceSessionState.STOPPING,
                isSpeaking = false,
                activeSpeechText = "",
                lastTtsMessage = "Stopping..."
            )
        }
        logDebug("TTS manual interrupt requested -> STOPPING.")

        scope.launch(workerDispatcher) {
            sessionMutex.withLock {
                try {
                    withContext(NonCancellable) {
                        tts.stop()
                    }
                } finally {
                    if (ttsSessionId == stopTtsId) {
                        _snapshot.update {
                            it.copy(
                                state = VoiceSessionState.IDLE,
                                ttsStatus = if (tts.status == TtsStatus.SHUTDOWN) TtsStatus.SHUTDOWN else TtsStatus.READY,
                                isSpeaking = false,
                                activeSpeechText = "",
                                lastTtsMessage = "Interrupted"
                            )
                        }
                        logDebug("TTS stopped & audio focus released -> IDLE.")
                    }
                }
            }
        }
    }

    /**
     * Explicitly accepts a finalized manual Stop & Finish transcript from
     * `AWAITING_TRANSCRIPT_CONFIRMATION`. Notifies `VoiceTranscriptListener` exactly once,
     * and triggers TTS confirmation ONLY after acceptance when `autoSpeakConfirmation` is enabled.
     */
    fun useReviewedTranscript(): Boolean {
        val current = _snapshot.value
        val reviewed = current.pendingReviewTranscript.trim()
        if (current.state != VoiceSessionState.AWAITING_TRANSCRIPT_CONFIRMATION || reviewed.isEmpty()) {
            return false
        }
        val tier = current.modelTier
        val shouldAutoSpeak = current.autoSpeakConfirmation && speechSynthesizer != null
        _snapshot.update {
            it.copy(
                state = VoiceSessionState.TRANSCRIPT_READY,
                finalTranscript = reviewed,
                pendingReviewTranscript = "",
                finalizationReason = FinalizationReason.MANUAL_STOP_FINISH,
                incompleteTranscript = "",
                isIncompleteCandidate = false,
                incompleteReason = null,
                errorCode = null,
                errorMessage = null
            )
        }
        logDebug("User accepted reviewed transcript (len=${reviewed.length}).")
        transcriptListener?.onTranscriptReady(reviewed, tier)
        if (shouldAutoSpeak) {
            speakResponse("Heard: $reviewed")
        }
        return true
    }

    /**
     * Explicitly discards a finalized manual Stop & Finish transcript without notifying
     * `VoiceTranscriptListener` or triggering TTS, returning to `IDLE`.
     */
    fun discardReviewedTranscript(): Boolean {
        val current = _snapshot.value
        if (current.state != VoiceSessionState.AWAITING_TRANSCRIPT_CONFIRMATION) {
            return false
        }
        activeFinalizationReason = null
        _snapshot.update {
            it.copy(
                state = VoiceSessionState.IDLE,
                partialTranscript = "",
                pendingReviewTranscript = "",
                finalTranscript = "",
                finalizationReason = null,
                errorCode = null,
                errorMessage = null
            )
        }
        logDebug("User discarded reviewed transcript -> IDLE (not dispatched, no TTS).")
        return true
    }

    /**
     * Explicitly discards the current `INCOMPLETE_CANDIDATE` without notifying
     * `VoiceTranscriptListener` or triggering TTS, returning to `IDLE`.
     */
    fun discardIncompleteCandidate(): Boolean {
        val current = _snapshot.value
        if (current.state != VoiceSessionState.INCOMPLETE_CANDIDATE && !current.isIncompleteCandidate) {
            return false
        }
        activeFinalizationReason = null
        _snapshot.update {
            it.copy(
                state = VoiceSessionState.IDLE,
                partialTranscript = "",
                pendingReviewTranscript = "",
                finalTranscript = "",
                finalizationReason = null,
                incompleteTranscript = "",
                isIncompleteCandidate = false,
                incompleteReason = null,
                errorCode = null,
                errorMessage = null
            )
        }
        logDebug("User discarded incomplete candidate -> IDLE (not dispatched, no TTS).")
        return true
    }

    /**
     * Explicitly discards the current `INCOMPLETE_CANDIDATE` and begins a fresh recording session.
     */
    fun retryFromIncomplete(): Boolean {
        val current = _snapshot.value
        if (current.state != VoiceSessionState.INCOMPLETE_CANDIDATE && !current.isIncompleteCandidate) {
            return false
        }
        logDebug("User explicitly chose Retry from INCOMPLETE_CANDIDATE; clearing candidate.")
        activeFinalizationReason = null
        _snapshot.update {
            it.copy(
                state = VoiceSessionState.IDLE,
                partialTranscript = "",
                pendingReviewTranscript = "",
                finalTranscript = "",
                finalizationReason = null,
                incompleteTranscript = "",
                isIncompleteCandidate = false,
                incompleteReason = null,
                errorCode = null,
                errorMessage = null
            )
        }
        return startPushToTalk()
    }

    /**
     * Explicitly promotes an INCOMPLETE_CANDIDATE to TRANSCRIPT_READY ONLY on user confirmation.
     */
    fun confirmIncompleteCandidate(): Boolean {
        val current = _snapshot.value
        val candidate = current.incompleteTranscript.trim()
        if (current.state != VoiceSessionState.INCOMPLETE_CANDIDATE || !current.isIncompleteCandidate || candidate.isEmpty()) {
            return false
        }
        val tier = current.modelTier
        _snapshot.update {
            it.copy(
                state = VoiceSessionState.TRANSCRIPT_READY,
                finalTranscript = candidate,
                incompleteTranscript = "",
                isIncompleteCandidate = false,
                incompleteReason = null,
                errorCode = null,
                errorMessage = null
            )
        }
        logDebug("User explicitly confirmed incomplete candidate (len=${candidate.length}).")
        transcriptListener?.onTranscriptReady(candidate, tier)
        if (_snapshot.value.autoSpeakConfirmation && speechSynthesizer != null) {
            speakResponse("Heard: $candidate")
        }
        return true
    }

    /**
     * Foreground-only lifecycle hook:
     * - Cancels active listening/transcribing and discards partial text (`CANCELLED`).
     * - Stops active TTS immediately (`IDLE`).
     */
    fun onLifecyclePause() {
        val current = _snapshot.value
        when {
            current.state == VoiceSessionState.LISTENING ||
                current.state == VoiceSessionState.TRANSCRIBING ||
                current.isModelInitializing -> {
                logWarn("Lifecycle pause during active recording -> CANCELLED (LIFECYCLE_INTERRUPTION), releasing mic.")
                cancel(FinalizationReason.LIFECYCLE_INTERRUPTION)
            }
            current.state == VoiceSessionState.RESPONDING || current.isSpeaking -> {
                logWarn("Lifecycle pause during active TTS -> stopping speech immediately.")
                stopSpeaking()
            }
        }
    }

    /**
     * Stops active recording/TTS and releases BOTH Moonshine and Android TTS resources.
     * When [cancelScopeOnComplete] is true, runs cleanup on a dedicated scope and cancels
     * [scope] ONLY after cleanup completes (never blocks main thread).
     */
    fun release(cancelScopeOnComplete: Boolean = false) {
        sessionActiveId++
        ttsSessionId++
        cancelTimers()
        sessionJob?.cancel()
        sessionJob = null

        _snapshot.update {
            it.copy(
                state = VoiceSessionState.IDLE,
                isModelLoaded = false,
                isModelInitializing = false,
                modelProgress = 0f,
                modelStatusMessage = "Unloaded",
                ttsStatus = TtsStatus.SHUTDOWN,
                isSpeaking = false,
                activeSpeechText = "",
                incompleteTranscript = "",
                isIncompleteCandidate = false,
                incompleteReason = null
            )
        }

        if (cancelScopeOnComplete) {
            val cleanupScope = CoroutineScope(SupervisorJob() + workerDispatcher)
            cleanupScope.launch {
                try {
                    withContext(NonCancellable) {
                        recognizer.release()
                        speechSynthesizer?.shutdown()
                    }
                } finally {
                    scope.cancel()
                    cleanupScope.cancel()
                }
            }
        } else {
            scope.launch(workerDispatcher) {
                withContext(NonCancellable) {
                    recognizer.release()
                    speechSynthesizer?.shutdown()
                }
            }
        }
    }

    /**
     * Unloads ONLY the Moonshine model while keeping TTS ready for testing/reuse.
     */
    fun unloadModel() {
        val current = _snapshot.value
        if (current.state == VoiceSessionState.LISTENING ||
            current.state == VoiceSessionState.TRANSCRIBING ||
            current.isModelInitializing
        ) {
            cancel()
        }
        _snapshot.update {
            it.copy(
                isModelLoaded = false,
                isModelInitializing = false,
                modelProgress = 0f,
                modelStatusMessage = "Unloaded"
            )
        }
        scope.launch(workerDispatcher) {
            withContext(NonCancellable) {
                recognizer.release()
            }
        }
    }

    private fun handleRecognizerEvent(sessionId: Int, event: VoiceRecognizerEvent) {
        if (sessionId != sessionActiveId) return

        when (event) {
            is VoiceRecognizerEvent.ModelProgress -> {
                _snapshot.update {
                    it.copy(
                        modelProgress = event.progress.coerceIn(0f, 1f),
                        modelStatusMessage = event.message
                    )
                }
            }

            is VoiceRecognizerEvent.Partial -> {
                val current = _snapshot.value
                if (current.state != VoiceSessionState.LISTENING &&
                    current.state != VoiceSessionState.TRANSCRIBING
                ) {
                    return
                }
                val firstLatency = current.firstPartialLatencyMs
                    ?: (clockMs() - listeningStartedMs).coerceAtLeast(0L)
                _snapshot.update {
                    it.copy(
                        partialTranscript = event.text,
                        firstPartialLatencyMs = firstLatency
                    )
                }
                if (current.state == VoiceSessionState.LISTENING) {
                    silenceTimerJob?.cancel()
                }
            }

            is VoiceRecognizerEvent.Final -> {
                val current = _snapshot.value
                if (current.state != VoiceSessionState.LISTENING &&
                    current.state != VoiceSessionState.TRANSCRIBING
                ) {
                    return
                }
                completeWithTranscript(sessionId, event.text, event.latencyMs)
            }

            is VoiceRecognizerEvent.Error -> {
                val current = _snapshot.value
                if (current.state == VoiceSessionState.LISTENING ||
                    current.state == VoiceSessionState.TRANSCRIBING ||
                    current.isModelInitializing
                ) {
                    scope.launch(workerDispatcher) {
                        finishWithError(sessionId, event.code, event.message)
                    }
                }
            }
        }
    }

    private fun handleTtsEvent(expectedTtsId: Int, event: TtsEvent) {
        if (expectedTtsId != ttsSessionId) return

        when (event) {
            is TtsEvent.Started -> {
                _snapshot.update {
                    it.copy(
                        state = VoiceSessionState.RESPONDING,
                        ttsStatus = TtsStatus.SPEAKING,
                        isSpeaking = true,
                        lastTtsMessage = "Speaking..."
                    )
                }
            }

            is TtsEvent.Completed -> {
                logDebug("TTS completed (${event.utteranceId}) -> IDLE.")
                _snapshot.update {
                    it.copy(
                        state = VoiceSessionState.IDLE,
                        ttsStatus = TtsStatus.READY,
                        isSpeaking = false,
                        activeSpeechText = "",
                        lastTtsMessage = "Completed"
                    )
                }
            }

            is TtsEvent.Cancelled -> {
                logDebug("TTS cancelled (${event.utteranceId}) -> IDLE.")
                _snapshot.update {
                    it.copy(
                        state = VoiceSessionState.IDLE,
                        ttsStatus = TtsStatus.READY,
                        isSpeaking = false,
                        activeSpeechText = "",
                        lastTtsMessage = "Interrupted"
                    )
                }
            }

            is TtsEvent.AudioFocusLost -> {
                logWarn("TTS interrupted by audio-focus loss (permanent=${event.permanent}) -> IDLE.")
                _snapshot.update {
                    it.copy(
                        state = VoiceSessionState.IDLE,
                        ttsStatus = TtsStatus.READY,
                        isSpeaking = false,
                        activeSpeechText = "",
                        lastTtsMessage = "Paused (audio focus lost)"
                    )
                }
            }

            is TtsEvent.Error -> {
                logError("TTS error (${event.utteranceId}) [${event.code}]: ${event.message}")
                _snapshot.update {
                    it.copy(
                        state = VoiceSessionState.ERROR,
                        ttsStatus = TtsStatus.READY,
                        isSpeaking = false,
                        activeSpeechText = "",
                        lastTtsMessage = "TTS error",
                        ttsErrorMessage = event.message,
                        errorCode = event.code,
                        errorMessage = event.message
                    )
                }
            }
        }
    }

    private fun completeWithTranscript(sessionId: Int, transcript: String, latencyMs: Int?) {
        if (sessionId != sessionActiveId) return
        cancelTimers()

        val cleaned = transcript.trim()
        if (cleaned.isEmpty()) {
            scope.launch(workerDispatcher) {
                finishWithError(sessionId, ERROR_EMPTY_TRANSCRIPT, "No speech detected.")
            }
            return
        }

        val reason = activeFinalizationReason ?: FinalizationReason.NATURAL_VAD_COMPLETION
        val currentTier = _snapshot.value.modelTier
        val shouldAutoSpeak = reason == FinalizationReason.NATURAL_VAD_COMPLETION &&
            _snapshot.value.autoSpeakConfirmation &&
            speechSynthesizer != null
        _snapshot.update {
            it.copy(
                state = VoiceSessionState.TRANSCRIBING,
                finalizationReason = reason,
                lastFinalLatencyMs = latencyMs
            )
        }

        scope.launch(workerDispatcher) {
            sessionMutex.withLock {
                try {
                    // Guarantee Moonshine mic is fully closed & released before review, listener, or TTS.
                    withContext(NonCancellable) {
                        recognizer.cancelListening()
                    }
                } finally {
                    if (sessionId == sessionActiveId) {
                        syncModelLoadedSnapshot()
                        if (reason == FinalizationReason.MANUAL_STOP_FINISH) {
                            _snapshot.update {
                                it.copy(
                                    state = VoiceSessionState.AWAITING_TRANSCRIPT_CONFIRMATION,
                                    pendingReviewTranscript = cleaned,
                                    finalTranscript = "",
                                    finalizationReason = FinalizationReason.MANUAL_STOP_FINISH,
                                    incompleteTranscript = "",
                                    isIncompleteCandidate = false,
                                    incompleteReason = null,
                                    lastFinalLatencyMs = latencyMs,
                                    errorCode = null,
                                    errorMessage = null
                                )
                            }
                            logDebug("Session #$sessionId -> AWAITING_TRANSCRIPT_CONFIRMATION (MANUAL_STOP_FINISH, len=${cleaned.length}, NOT dispatched, NO auto-TTS)")
                        } else {
                            _snapshot.update {
                                it.copy(
                                    state = VoiceSessionState.TRANSCRIPT_READY,
                                    pendingReviewTranscript = "",
                                    finalTranscript = cleaned,
                                    finalizationReason = FinalizationReason.NATURAL_VAD_COMPLETION,
                                    incompleteTranscript = "",
                                    isIncompleteCandidate = false,
                                    incompleteReason = null,
                                    lastFinalLatencyMs = latencyMs,
                                    errorCode = null,
                                    errorMessage = null
                                )
                            }
                            logDebug("Session #$sessionId -> TRANSCRIPT_READY (NATURAL_VAD_COMPLETION, len=${cleaned.length}, latencyMs=$latencyMs)")
                            transcriptListener?.onTranscriptReady(cleaned, currentTier)
                            if (shouldAutoSpeak) {
                                speakResponse("Heard: $cleaned")
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun finishWithError(sessionId: Int, code: String, message: String) {
        if (sessionId != sessionActiveId) return
        cancelTimers()
        try {
            withContext(NonCancellable) {
                recognizer.cancelListening()
            }
        } finally {
            if (sessionId == sessionActiveId) {
                syncModelLoadedSnapshot()
                _snapshot.update {
                    it.copy(
                        state = VoiceSessionState.ERROR,
                        isModelInitializing = false,
                        errorCode = code,
                        errorMessage = message
                    )
                }
                logError("Session #$sessionId -> ERROR [$code]: $message")
            }
        }
    }

    private suspend fun finishWithIncompleteCandidate(
        sessionId: Int,
        partial: String,
        reasonCode: String,
        message: String
    ) {
        if (sessionId != sessionActiveId) return
        cancelTimers()
        try {
            withContext(NonCancellable) {
                recognizer.cancelListening()
            }
        } finally {
            if (sessionId == sessionActiveId) {
                syncModelLoadedSnapshot()
                // Distinct INCOMPLETE_CANDIDATE state: no duplicate generic ERROR message,
                // never sets finalTranscript, and never calls transcriptListener.
                _snapshot.update {
                    it.copy(
                        state = VoiceSessionState.INCOMPLETE_CANDIDATE,
                        isModelInitializing = false,
                        finalTranscript = "",
                        incompleteTranscript = partial,
                        isIncompleteCandidate = true,
                        incompleteReason = "$reasonCode: $message",
                        errorCode = null,
                        errorMessage = null
                    )
                }
                logWarn("Session #$sessionId -> INCOMPLETE_CANDIDATE [$reasonCode] (len=${partial.length}, NOT dispatched).")
            }
        }
    }

    private fun syncModelLoadedSnapshot() {
        val loaded = recognizer.isLoaded
        _snapshot.update { current ->
            current.copy(
                isModelLoaded = loaded,
                modelStatusMessage = if (loaded) {
                    "Ready (${current.modelTier.displayName})"
                } else {
                    "Mic released (model cached)"
                }
            )
        }
    }

    private fun armTimeouts(sessionId: Int) {
        cancelTimers()
        silenceTimerJob = scope.launch(workerDispatcher) {
            delay(noSpeechTimeoutMs)
            if (sessionId == sessionActiveId &&
                _snapshot.value.state == VoiceSessionState.LISTENING &&
                _snapshot.value.partialTranscript.isBlank()
            ) {
                finishWithError(sessionId, ERROR_NO_SPEECH_TIMEOUT, "No speech detected before timeout.")
            }
        }
        maxDurationJob = scope.launch(workerDispatcher) {
            delay(maxRecordingDurationMs)
            if (sessionId == sessionActiveId &&
                _snapshot.value.state == VoiceSessionState.LISTENING
            ) {
                val partial = _snapshot.value.partialTranscript.trim()
                if (partial.isNotEmpty()) {
                    finishWithIncompleteCandidate(
                        sessionId = sessionId,
                        partial = partial,
                        reasonCode = ERROR_MAX_DURATION_TIMEOUT,
                        message = "Recording reached max duration before speech finalized."
                    )
                } else {
                    finishWithError(sessionId, ERROR_MAX_DURATION_TIMEOUT, "Maximum recording duration reached.")
                }
            }
        }
    }

    private fun armFinalizeTimeout(sessionId: Int) {
        finalizeTimerJob?.cancel()
        finalizeTimerJob = scope.launch(workerDispatcher) {
            delay(finalizeTimeoutMs)
            if (sessionId == sessionActiveId &&
                _snapshot.value.state == VoiceSessionState.TRANSCRIBING
            ) {
                val partial = _snapshot.value.partialTranscript.trim()
                if (partial.isNotEmpty()) {
                    finishWithIncompleteCandidate(
                        sessionId = sessionId,
                        partial = partial,
                        reasonCode = ERROR_INCOMPLETE_TRANSCRIPT,
                        message = "Speech did not finalize before timeout."
                    )
                } else {
                    finishWithError(sessionId, ERROR_EMPTY_TRANSCRIPT, "No speech detected.")
                }
            }
        }
    }

    private fun cancelTimers() {
        silenceTimerJob?.cancel()
        silenceTimerJob = null
        maxDurationJob?.cancel()
        maxDurationJob = null
        finalizeTimerJob?.cancel()
        finalizeTimerJob = null
    }

    private fun logDebug(message: String) {
        runCatching { Log.d(TAG, message) }
    }

    private fun logWarn(message: String) {
        runCatching { Log.w(TAG, message) }
    }

    private fun logError(message: String) {
        runCatching { Log.e(TAG, message) }
    }

    companion object {
        private const val TAG = "NovaVoice"

        const val DEFAULT_NO_SPEECH_TIMEOUT_MS = 8_000L
        const val DEFAULT_MAX_DURATION_MS = 20_000L
        const val DEFAULT_FINALIZE_TIMEOUT_MS = 4_000L

        const val ERROR_PERMISSION_DENIED = "PERMISSION_DENIED"
        const val ERROR_MODEL_INIT_FAILED = "MODEL_INIT_FAILED"
        const val ERROR_START_FAILED = "START_FAILED"
        const val ERROR_NO_SPEECH_TIMEOUT = "NO_SPEECH_TIMEOUT"
        const val ERROR_MAX_DURATION_TIMEOUT = "MAX_DURATION_TIMEOUT"
        const val ERROR_INCOMPLETE_TRANSCRIPT = "INCOMPLETE_TRANSCRIPT"
        const val ERROR_EMPTY_TRANSCRIPT = "EMPTY_TRANSCRIPT"
        const val ERROR_TTS_INIT_FAILED = "TTS_INIT_FAILED"
        const val ERROR_TTS_SPEAK_FAILED = "TTS_SPEAK_FAILED"
    }
}
