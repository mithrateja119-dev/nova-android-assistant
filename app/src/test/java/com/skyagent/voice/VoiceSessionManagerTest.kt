package com.skyagent.voice

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSessionManagerTest {

    private fun createManager(
        testScope: TestScope,
        recognizer: FakeVoiceRecognizer,
        speechSynthesizer: FakeSpeechSynthesizer? = null,
        listener: VoiceTranscriptListener? = null,
        autoSpeakConfirmation: Boolean = false,
        noSpeechTimeoutMs: Long = 8_000L,
        maxDurationMs: Long = 20_000L,
        finalizeTimeoutMs: Long = 4_000L
    ): VoiceSessionManager {
        val dispatcher = StandardTestDispatcher(testScope.testScheduler)
        var fakeClock = 1_000L
        return VoiceSessionManager(
            recognizer = recognizer,
            scope = testScope.backgroundScope,
            workerDispatcher = dispatcher,
            speechSynthesizer = speechSynthesizer,
            transcriptListener = listener,
            noSpeechTimeoutMs = noSpeechTimeoutMs,
            maxRecordingDurationMs = maxDurationMs,
            finalizeTimeoutMs = finalizeTimeoutMs,
            autoSpeakConfirmation = autoSpeakConfirmation,
            clockMs = { fakeClock.also { fakeClock += 250L } }
        )
    }

    @Test
    fun idleToListeningTransitionWorksWhenPermissionGranted() = runTest {
        val fake = FakeVoiceRecognizer()
        val manager = createManager(this, fake)
        manager.updatePermissionState(MicPermissionState.GRANTED)

        assertEquals(VoiceSessionState.IDLE, manager.snapshot.value.state)
        assertTrue(manager.startPushToTalk())
        runCurrent()

        assertEquals(VoiceSessionState.LISTENING, manager.snapshot.value.state)
        assertTrue(fake.isLoaded)
        assertTrue(fake.isListening)
        assertEquals(1, fake.initializeCount)
        assertEquals(1, fake.startCount)
    }

    @Test
    fun listeningToTranscribingTransitionWorksOnManualStop() = runTest {
        val fake = FakeVoiceRecognizer()
        val manager = createManager(this, fake)
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        fake.emit(VoiceRecognizerEvent.Partial("open you"))
        manager.stopAndTranscribe()
        runCurrent()

        assertEquals(VoiceSessionState.TRANSCRIBING, manager.snapshot.value.state)
        assertFalse(fake.isListening)
        assertEquals(1, fake.stopCount)
    }

    @Test
    fun successfulFinalTranscriptUpdatesStateReleasesMicAndNotifiesListener() = runTest {
        val fake = FakeVoiceRecognizer()
        var delivered: String? = null
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            listener = { text, _ -> delivered = text }
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        fake.emit(VoiceRecognizerEvent.Partial("Open YouTube and search"))
        fake.emit(VoiceRecognizerEvent.Final("Open YouTube and search for Python tutorials", latencyMs = 180))
        runCurrent()

        assertEquals(VoiceSessionState.TRANSCRIPT_READY, manager.snapshot.value.state)
        assertEquals("Open YouTube and search for Python tutorials", manager.snapshot.value.finalTranscript)
        assertEquals("Open YouTube and search for Python tutorials", delivered)
        assertEquals(180, manager.snapshot.value.lastFinalLatencyMs)
        assertFalse(fake.isListening)
        assertTrue(fake.stopCount >= 1)
    }

    @Test
    fun partialTranscriptUpdatesAndRecordsFirstLatency() = runTest {
        val fake = FakeVoiceRecognizer()
        val manager = createManager(this, fake)
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        fake.emit(VoiceRecognizerEvent.Partial("hello"))
        fake.emit(VoiceRecognizerEvent.Partial("hello nova"))
        runCurrent()

        assertEquals("hello nova", manager.snapshot.value.partialTranscript)
        assertTrue(manager.snapshot.value.firstPartialLatencyMs != null)
        assertEquals(VoiceSessionState.LISTENING, manager.snapshot.value.state)
    }

    @Test
    fun duplicateStartIsPreventedWhileListening() = runTest {
        val fake = FakeVoiceRecognizer()
        val manager = createManager(this, fake)
        manager.updatePermissionState(MicPermissionState.GRANTED)

        assertTrue(manager.startPushToTalk())
        runCurrent()
        assertFalse(manager.startPushToTalk())
        assertEquals(1, fake.startCount)
    }

    @Test
    fun cancellationWhileListeningStopsMicrophone() = runTest {
        val fake = FakeVoiceRecognizer()
        val manager = createManager(this, fake)
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        manager.cancel()
        runCurrent()

        assertEquals(VoiceSessionState.CANCELLED, manager.snapshot.value.state)
        assertEquals("", manager.snapshot.value.partialTranscript)
        assertEquals("", manager.snapshot.value.finalTranscript)
        assertNull(manager.snapshot.value.errorCode)
        assertNull(manager.snapshot.value.errorMessage)
        assertFalse(fake.isListening)
        assertTrue(fake.stopCount >= 1)
    }

    @Test
    fun cancellationWhileTranscribingStopsMicrophoneAndClearsTimers() = runTest {
        val fake = FakeVoiceRecognizer()
        val manager = createManager(this, fake)
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        fake.emit(VoiceRecognizerEvent.Partial("testing"))
        manager.stopAndTranscribe()
        runCurrent()
        assertEquals(VoiceSessionState.TRANSCRIBING, manager.snapshot.value.state)

        manager.cancel()
        advanceUntilIdle()

        assertEquals(VoiceSessionState.CANCELLED, manager.snapshot.value.state)
        assertFalse(fake.isListening)
    }

    @Test
    fun permissionDeniedBlocksStartWithoutOpeningMicrophone() = runTest {
        val fake = FakeVoiceRecognizer()
        val manager = createManager(this, fake)
        manager.updatePermissionState(MicPermissionState.DENIED)

        assertFalse(manager.startPushToTalk())
        runCurrent()

        assertEquals(VoiceSessionState.ERROR, manager.snapshot.value.state)
        assertEquals(VoiceSessionManager.ERROR_PERMISSION_DENIED, manager.snapshot.value.errorCode)
        assertEquals(0, fake.initializeCount)
        assertEquals(0, fake.startCount)
    }

    @Test
    fun recognitionFailureTransitionsToErrorAndReleasesMic() = runTest {
        val fake = FakeVoiceRecognizer()
        val manager = createManager(this, fake)
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        fake.emit(VoiceRecognizerEvent.Error("MOONSHINE_ERROR", "Native failure"))
        runCurrent()

        assertEquals(VoiceSessionState.ERROR, manager.snapshot.value.state)
        assertEquals("MOONSHINE_ERROR", manager.snapshot.value.errorCode)
        assertFalse(fake.isListening)
        assertTrue(fake.stopCount >= 1)
    }

    @Test
    fun silenceTimeoutTransitionsToErrorAndReleasesMic() = runTest {
        val fake = FakeVoiceRecognizer()
        val manager = createManager(this, fake, noSpeechTimeoutMs = 5_000L)
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        advanceTimeBy(5_100L)
        runCurrent()

        assertEquals(VoiceSessionState.ERROR, manager.snapshot.value.state)
        assertEquals(VoiceSessionManager.ERROR_NO_SPEECH_TIMEOUT, manager.snapshot.value.errorCode)
        assertFalse(fake.isListening)
        assertTrue(fake.stopCount >= 1)
    }

    @Test
    fun maxDurationMarksPartialAsIncompleteCandidateWithoutDispatchingListener() = runTest {
        val fake = FakeVoiceRecognizer()
        var delivered: String? = null
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            listener = { text, _ -> delivered = text },
            noSpeechTimeoutMs = 8_000L,
            maxDurationMs = 10_000L
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        fake.emit(VoiceRecognizerEvent.Partial("Explain recursion simply"))
        advanceTimeBy(10_100L)
        runCurrent()

        assertEquals(VoiceSessionState.INCOMPLETE_CANDIDATE, manager.snapshot.value.state)
        assertTrue(manager.snapshot.value.isIncompleteCandidate)
        assertEquals("Explain recursion simply", manager.snapshot.value.incompleteTranscript)
        assertEquals("", manager.snapshot.value.finalTranscript)
        assertNull(manager.snapshot.value.errorCode)
        assertNull(manager.snapshot.value.errorMessage)
        assertTrue(manager.snapshot.value.incompleteReason?.contains(VoiceSessionManager.ERROR_MAX_DURATION_TIMEOUT) == true)
        assertNull(delivered)
        assertFalse(fake.isListening)
        assertTrue(fake.stopCount >= 1)

        // Explicit user confirmation promotes candidate and notifies listener.
        assertTrue(manager.confirmIncompleteCandidate())
        assertEquals(VoiceSessionState.TRANSCRIPT_READY, manager.snapshot.value.state)
        assertFalse(manager.snapshot.value.isIncompleteCandidate)
        assertEquals("Explain recursion simply", manager.snapshot.value.finalTranscript)
        assertEquals("Explain recursion simply", delivered)
    }

    @Test
    fun finalizeTimeoutMarksPartialAsIncompleteCandidateWithoutAutoDispatch() = runTest {
        val fake = FakeVoiceRecognizer()
        var delivered: String? = null
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            listener = { text, _ -> delivered = text },
            finalizeTimeoutMs = 3_000L
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        fake.emit(VoiceRecognizerEvent.Partial("Open YouTube and"))
        manager.stopAndTranscribe()
        runCurrent()
        advanceTimeBy(3_100L)
        runCurrent()

        assertEquals(VoiceSessionState.INCOMPLETE_CANDIDATE, manager.snapshot.value.state)
        assertTrue(manager.snapshot.value.isIncompleteCandidate)
        assertTrue(manager.snapshot.value.incompleteReason?.contains(VoiceSessionManager.ERROR_INCOMPLETE_TRANSCRIPT) == true)
        assertEquals("Open YouTube and", manager.snapshot.value.incompleteTranscript)
        assertEquals("", manager.snapshot.value.finalTranscript)
        assertNull(manager.snapshot.value.errorCode)
        assertNull(manager.snapshot.value.errorMessage)
        assertNull(delivered)
    }

    @Test
    fun lateFinalCallbackAfterCancellationIsIgnored() = runTest {
        val fake = FakeVoiceRecognizer()
        var delivered: String? = null
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            listener = { text, _ -> delivered = text }
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        val staleEmit = fake.captureCallback()
        manager.cancel()
        runCurrent()

        staleEmit?.invoke(VoiceRecognizerEvent.Final("Should be ignored"))
        runCurrent()

        assertEquals(VoiceSessionState.CANCELLED, manager.snapshot.value.state)
        assertEquals("", manager.snapshot.value.finalTranscript)
        assertNull(delivered)
    }

    @Test
    fun lateCallbackFromOlderSessionDoesNotOverwriteNewerSession() = runTest {
        val fake = FakeVoiceRecognizer()
        var delivered: String? = null
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            listener = { text, _ -> delivered = text }
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)

        manager.startPushToTalk()
        runCurrent()
        val session1Callback = fake.captureCallback()
        manager.cancel()
        runCurrent()

        manager.startPushToTalk()
        runCurrent()
        assertEquals(VoiceSessionState.LISTENING, manager.snapshot.value.state)

        // Late final from session 1 must NOT touch session 2
        session1Callback?.invoke(VoiceRecognizerEvent.Final("Stale session 1 text"))
        runCurrent()
        assertEquals(VoiceSessionState.LISTENING, manager.snapshot.value.state)
        assertNull(delivered)

        // Current session 2 final works normally
        fake.emit(VoiceRecognizerEvent.Final("Fresh session 2 text"))
        runCurrent()
        assertEquals(VoiceSessionState.TRANSCRIPT_READY, manager.snapshot.value.state)
        assertEquals("Fresh session 2 text", delivered)
    }

    @Test
    fun releaseWithCancelScopeOnCompleteExecutesRecognizerReleaseBeforeClosingScope() = runTest {
        val fake = FakeVoiceRecognizer()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val managerScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + dispatcher
        )
        val manager = VoiceSessionManager(
            recognizer = fake,
            scope = managerScope,
            workerDispatcher = dispatcher
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()
        assertTrue(fake.isLoaded)

        manager.release(cancelScopeOnComplete = true)
        advanceUntilIdle()

        assertEquals(1, fake.releaseCount)
        assertFalse(fake.isLoaded)
        assertFalse(fake.isListening)
    }

    @Test
    fun repeatedReleaseIsSafeAndIdempotent() = runTest {
        val fake = FakeVoiceRecognizer()
        val manager = createManager(this, fake)
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        manager.release()
        manager.release()
        runCurrent()

        assertFalse(fake.isLoaded)
        assertFalse(fake.isListening)
        assertEquals(VoiceSessionState.IDLE, manager.snapshot.value.state)
    }

    @Test
    fun repeatedSessionsReuseLoadedModelAndReleaseFreesIt() = runTest {
        val fake = FakeVoiceRecognizer()
        val manager = createManager(this, fake)
        manager.updatePermissionState(MicPermissionState.GRANTED)

        // Session 1
        manager.startPushToTalk()
        runCurrent()
        fake.emit(VoiceRecognizerEvent.Final("First sentence"))
        runCurrent()
        assertEquals(VoiceSessionState.TRANSCRIPT_READY, manager.snapshot.value.state)
        assertEquals(1, fake.initializeCount)
        assertEquals(0, fake.releaseCount)

        // Session 2 reuses loaded model without reloading
        assertTrue(manager.startPushToTalk())
        runCurrent()
        fake.emit(VoiceRecognizerEvent.Final("Second sentence"))
        runCurrent()
        assertEquals("Second sentence", manager.snapshot.value.finalTranscript)
        assertEquals(1, fake.initializeCount)
        assertEquals(2, fake.startCount)
        assertTrue(fake.stopCount >= 2)
        assertEquals(0, fake.releaseCount)

        // Shutdown releases native model
        manager.release()
        runCurrent()
        assertEquals(1, fake.releaseCount)
        assertFalse(fake.isLoaded)
        assertNull(manager.snapshot.value.errorCode)
    }

    @Test
    fun ttsInitializesSpeaksCompletesAndReturnsToIdleWithMicInactive() = runTest {
        val fakeMic = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        var micWasListeningWhenSpeakStarted = true
        fakeTts.onSpeakInvoked = {
            micWasListeningWhenSpeakStarted = fakeMic.isListening
        }
        val manager = createManager(this, fakeMic, speechSynthesizer = fakeTts)

        assertTrue(manager.speakResponse("Hello Nova"))
        runCurrent()

        assertFalse("Mic MUST be stopped before TTS speaks", micWasListeningWhenSpeakStarted)
        assertEquals(1, fakeTts.initCount)
        assertEquals(1, fakeTts.speakCount)
        assertEquals(VoiceSessionState.RESPONDING, manager.snapshot.value.state)
        assertTrue(manager.snapshot.value.isSpeaking)

        fakeTts.emit(TtsEvent.Completed("fake-utt-1"))
        runCurrent()

        assertEquals(VoiceSessionState.IDLE, manager.snapshot.value.state)
        assertFalse(manager.snapshot.value.isSpeaking)
        assertEquals("Completed", manager.snapshot.value.lastTtsMessage)
    }

    @Test
    fun duplicateTtsAndMicDuringTtsAreBlocked() = runTest {
        val fakeMic = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        val manager = createManager(this, fakeMic, speechSynthesizer = fakeTts)
        manager.updatePermissionState(MicPermissionState.GRANTED)

        assertTrue(manager.speakResponse("First sentence"))
        runCurrent()

        assertFalse(manager.speakResponse("Second overlapping sentence"))
        assertFalse(manager.startPushToTalk())
        assertEquals(1, fakeTts.speakCount)
        assertEquals(0, fakeMic.startCount)
    }

    @Test
    fun manualInterruptStopsTtsImmediatelyAndAllowsNewListeningSession() = runTest {
        val fakeMic = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        val manager = createManager(this, fakeMic, speechSynthesizer = fakeTts)
        manager.updatePermissionState(MicPermissionState.GRANTED)

        assertTrue(manager.speakResponse("Long explanation that should stop immediately"))
        runCurrent()
        assertEquals(VoiceSessionState.RESPONDING, manager.snapshot.value.state)

        // Manual interrupt must NOT wait for Completed callback
        val staleTtsCb = fakeTts.captureCallback()
        manager.stopSpeaking()
        runCurrent()

        assertEquals(1, fakeTts.stopCount)
        assertFalse(fakeTts.isSpeaking)
        assertEquals(VoiceSessionState.IDLE, manager.snapshot.value.state)
        assertEquals("Interrupted", manager.snapshot.value.lastTtsMessage)

        // Late Completed event from interrupted utterance must not corrupt new session
        assertTrue(manager.startPushToTalk())
        runCurrent()
        assertEquals(VoiceSessionState.LISTENING, manager.snapshot.value.state)
        staleTtsCb?.invoke(TtsEvent.Completed("fake-utt-1"))
        runCurrent()
        assertEquals(VoiceSessionState.LISTENING, manager.snapshot.value.state)
    }

    @Test
    fun ttsErrorAndAudioFocusLossCleanUpSafely() = runTest {
        val fakeMic = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        val manager = createManager(this, fakeMic, speechSynthesizer = fakeTts)

        manager.speakResponse("Testing audio focus")
        runCurrent()
        fakeTts.emit(TtsEvent.AudioFocusLost(permanent = false))
        runCurrent()
        assertEquals(VoiceSessionState.IDLE, manager.snapshot.value.state)
        assertFalse(manager.snapshot.value.isSpeaking)

        manager.speakResponse("Testing tts error")
        runCurrent()
        fakeTts.emit(TtsEvent.Error("fake-utt-1", "TTS_ERROR_1", "Synthesis failed"))
        runCurrent()
        assertEquals(VoiceSessionState.ERROR, manager.snapshot.value.state)
        assertEquals("Synthesis failed", manager.snapshot.value.ttsErrorMessage)
        assertFalse(manager.snapshot.value.isSpeaking)
    }

    @Test
    fun autoSpeakConfirmationStopsMicBeforeStartingTts() = runTest {
        val fakeMic = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        var micActiveAtTtsStart = true
        fakeTts.onSpeakInvoked = { micActiveAtTtsStart = fakeMic.isListening }
        val manager = createManager(
            testScope = this,
            recognizer = fakeMic,
            speechSynthesizer = fakeTts,
            autoSpeakConfirmation = true
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)

        manager.startPushToTalk()
        runCurrent()
        fakeMic.emit(VoiceRecognizerEvent.Final("Explain recursion"))
        runCurrent()

        assertFalse("Mic must be inactive before auto-speak TTS starts", micActiveAtTtsStart)
        assertEquals("Heard: Explain recursion", fakeTts.lastSpokenText)
        assertEquals(VoiceSessionState.RESPONDING, manager.snapshot.value.state)

        // New push-to-talk works cleanly after TTS completion
        fakeTts.emit(TtsEvent.Completed("fake-utt-1"))
        runCurrent()
        assertEquals(VoiceSessionState.IDLE, manager.snapshot.value.state)
        assertTrue(manager.startPushToTalk())
        runCurrent()
        assertEquals(VoiceSessionState.LISTENING, manager.snapshot.value.state)
        assertEquals(1, fakeMic.initializeCount) // Model reused!
    }

    @Test
    fun lifecyclePauseDuringListeningDiscardsPartialAndDuringTtsStopsSpeech() = runTest {
        val fakeMic = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        val manager = createManager(this, fakeMic, speechSynthesizer = fakeTts)
        manager.updatePermissionState(MicPermissionState.GRANTED)

        manager.startPushToTalk()
        runCurrent()
        fakeMic.emit(VoiceRecognizerEvent.Partial("Half sentence"))
        manager.onLifecyclePause()
        runCurrent()

        assertEquals(VoiceSessionState.CANCELLED, manager.snapshot.value.state)
        assertEquals("", manager.snapshot.value.partialTranscript)
        assertFalse(manager.snapshot.value.isIncompleteCandidate)
        assertFalse(fakeMic.isListening)

        manager.speakResponse("Speaking now")
        runCurrent()
        manager.onLifecyclePause()
        runCurrent()
        assertEquals(VoiceSessionState.IDLE, manager.snapshot.value.state)
        assertEquals(1, fakeTts.stopCount)
    }

    @Test
    fun releaseShutsDownBothRecognizerAndTtsIdempotently() = runTest {
        val fakeMic = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        val manager = createManager(this, fakeMic, speechSynthesizer = fakeTts)
        manager.updatePermissionState(MicPermissionState.GRANTED)

        manager.startPushToTalk()
        runCurrent()
        manager.speakResponse("Hello")
        runCurrent()

        manager.release()
        manager.release()
        runCurrent()

        assertFalse(fakeMic.isLoaded)
        assertFalse(fakeMic.isListening)
        assertFalse(fakeTts.isSpeaking)
        assertEquals(TtsStatus.SHUTDOWN, fakeTts.status)
        assertTrue(fakeTts.shutdownCount >= 1)
    }

    @Test
    fun stopAndTranscribeAcceptsDelayedFinalBeforeTimeoutForReviewWithoutAutoDispatchOrTts() = runTest {
        val fake = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        var delivered: String? = null
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            speechSynthesizer = fakeTts,
            listener = { text, _ -> delivered = text },
            autoSpeakConfirmation = true,
            finalizeTimeoutMs = 4_000L
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        fake.emit(VoiceRecognizerEvent.Partial("Open YouTube"))
        manager.stopAndTranscribe()
        runCurrent()

        assertEquals(VoiceSessionState.TRANSCRIBING, manager.snapshot.value.state)
        assertEquals(FinalizationReason.MANUAL_STOP_FINISH, manager.snapshot.value.finalizationReason)
        assertEquals(1, fake.finishCount)
        assertEquals(0, fake.cancelCount) // callback MUST remain attached during finalization

        // Simulate Moonshine audioProcessingLoop flushing LineCompleted 200ms after stop() returned
        advanceTimeBy(200L)
        fake.emit(VoiceRecognizerEvent.Final("Open YouTube", latencyMs = 95))
        runCurrent()

        // Must enter AWAITING_TRANSCRIPT_CONFIRMATION — NO listener notification, NO auto-TTS!
        assertEquals(VoiceSessionState.AWAITING_TRANSCRIPT_CONFIRMATION, manager.snapshot.value.state)
        assertEquals(FinalizationReason.MANUAL_STOP_FINISH, manager.snapshot.value.finalizationReason)
        assertEquals("Open YouTube", manager.snapshot.value.pendingReviewTranscript)
        assertEquals("", manager.snapshot.value.finalTranscript)
        assertNull(delivered)
        assertEquals(0, fakeTts.speakCount)
        assertEquals(1, fake.cancelCount) // physical mic MUST be closed/released after Final
        assertFalse(fake.isListening)

        // Push-to-Talk MUST be blocked while review is pending
        assertFalse(manager.startPushToTalk())
        assertEquals(VoiceSessionState.AWAITING_TRANSCRIPT_CONFIRMATION, manager.snapshot.value.state)
        assertEquals("Open YouTube", manager.snapshot.value.pendingReviewTranscript)

        // Explicit Use Transcript accepts once and triggers TTS only AFTER acceptance
        assertTrue(manager.useReviewedTranscript())
        assertFalse(manager.useReviewedTranscript()) // duplicate confirmation rejected
        runCurrent()

        assertEquals("Open YouTube", manager.snapshot.value.finalTranscript)
        assertEquals("", manager.snapshot.value.pendingReviewTranscript)
        assertEquals("Open YouTube", delivered)
        assertEquals(1, fakeTts.speakCount)
        assertEquals("Heard: Open YouTube", fakeTts.lastSpokenText)
        assertEquals(VoiceSessionState.RESPONDING, manager.snapshot.value.state)
    }

    @Test
    fun stopAndTranscribeWithNoSpeechProducesEmptyTranscriptErrorAndClosesMic() = runTest {
        val fake = FakeVoiceRecognizer()
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            finalizeTimeoutMs = 4_000L
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        manager.stopAndTranscribe()
        runCurrent()
        advanceTimeBy(4_100L)
        runCurrent()

        assertEquals(VoiceSessionState.ERROR, manager.snapshot.value.state)
        assertEquals(VoiceSessionManager.ERROR_EMPTY_TRANSCRIPT, manager.snapshot.value.errorCode)
        assertEquals(1, fake.finishCount)
        assertEquals(1, fake.cancelCount)
    }

    @Test
    fun pushToTalkIsRejectedWhileIncompleteCandidateExistsAndPreservesCandidate() = runTest {
        val fake = FakeVoiceRecognizer()
        var notifyCount = 0
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            listener = { _, _ -> notifyCount++ },
            finalizeTimeoutMs = 3_000L
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        fake.emit(VoiceRecognizerEvent.Partial("Search for Python"))
        manager.stopAndTranscribe()
        runCurrent()
        advanceTimeBy(3_100L)
        runCurrent()

        assertEquals(VoiceSessionState.INCOMPLETE_CANDIDATE, manager.snapshot.value.state)
        assertEquals("Search for Python", manager.snapshot.value.incompleteTranscript)

        // Direct Push-to-Talk MUST be rejected and MUST preserve the candidate
        assertFalse(manager.startPushToTalk())
        runCurrent()

        assertEquals(VoiceSessionState.INCOMPLETE_CANDIDATE, manager.snapshot.value.state)
        assertTrue(manager.snapshot.value.isIncompleteCandidate)
        assertEquals("Search for Python", manager.snapshot.value.incompleteTranscript)
        assertEquals(1, fake.startCount)
        assertEquals(0, notifyCount)
    }

    @Test
    fun retryFromIncompleteClearsCandidateAndStartsFreshSession() = runTest {
        val fake = FakeVoiceRecognizer()
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            finalizeTimeoutMs = 3_000L
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        fake.emit(VoiceRecognizerEvent.Partial("Cut off"))
        manager.stopAndTranscribe()
        runCurrent()
        advanceTimeBy(3_100L)
        runCurrent()
        assertEquals(VoiceSessionState.INCOMPLETE_CANDIDATE, manager.snapshot.value.state)

        // Explicit Retry clears the candidate and begins session 2
        assertTrue(manager.retryFromIncomplete())
        runCurrent()

        assertEquals(VoiceSessionState.LISTENING, manager.snapshot.value.state)
        assertFalse(manager.snapshot.value.isIncompleteCandidate)
        assertEquals("", manager.snapshot.value.incompleteTranscript)
        assertEquals(2, fake.startCount)
    }

    @Test
    fun confirmIncompleteCandidateNotifiesListenerExactlyOnce() = runTest {
        val fake = FakeVoiceRecognizer()
        var notifyCount = 0
        var lastText: String? = null
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            listener = { text, _ ->
                notifyCount++
                lastText = text
            },
            finalizeTimeoutMs = 3_000L
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        fake.emit(VoiceRecognizerEvent.Partial("Check weather"))
        manager.stopAndTranscribe()
        runCurrent()
        advanceTimeBy(3_100L)
        runCurrent()

        assertTrue(manager.confirmIncompleteCandidate())
        assertFalse(manager.confirmIncompleteCandidate()) // second tap must be a no-op
        assertEquals(1, notifyCount)
        assertEquals("Check weather", lastText)
        assertEquals(VoiceSessionState.TRANSCRIPT_READY, manager.snapshot.value.state)
    }

    @Test
    fun manualInterruptTransitionsThroughStoppingAndBlocksMicUntilStopFinishes() = runTest {
        val fakeMic = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        val manager = createManager(this, fakeMic, speechSynthesizer = fakeTts)
        manager.updatePermissionState(MicPermissionState.GRANTED)

        assertTrue(manager.speakResponse("Speaking sentence"))
        runCurrent()
        assertEquals(VoiceSessionState.RESPONDING, manager.snapshot.value.state)

        // Immediately after stopSpeaking() (before worker executes tts.stop()), state MUST be STOPPING
        manager.stopSpeaking()
        assertEquals(VoiceSessionState.STOPPING, manager.snapshot.value.state)
        assertFalse(manager.startPushToTalk())
        assertFalse(manager.speakResponse("Blocked while stopping"))
        assertEquals(0, fakeMic.startCount)

        // Once tts.stop() completes, state moves to IDLE and Push-to-Talk is allowed
        runCurrent()
        assertEquals(VoiceSessionState.IDLE, manager.snapshot.value.state)
        assertEquals(1, fakeTts.stopCount)
        assertTrue(manager.startPushToTalk())
        runCurrent()
        assertEquals(VoiceSessionState.LISTENING, manager.snapshot.value.state)
    }

    @Test
    fun closeOnCancelReleasesPhysicalMicAndReloadsCleanlyOnNextSession() = runTest {
        val fake = FakeVoiceRecognizer().apply { unloadOnCancel = true }
        val manager = createManager(this, fake)
        manager.updatePermissionState(MicPermissionState.GRANTED)

        manager.startPushToTalk()
        runCurrent()
        assertTrue(manager.snapshot.value.isModelLoaded)
        assertEquals(1, fake.initializeCount)

        fake.emit(VoiceRecognizerEvent.Final("First utterance"))
        runCurrent()
        assertEquals(VoiceSessionState.TRANSCRIPT_READY, manager.snapshot.value.state)
        assertFalse(fake.isLoaded)
        assertFalse(manager.snapshot.value.isModelLoaded)
        assertEquals(1, fake.cancelCount)

        // Second session reloads from local cache transparently
        assertTrue(manager.startPushToTalk())
        runCurrent()
        assertEquals(VoiceSessionState.LISTENING, manager.snapshot.value.state)
        assertEquals(2, fake.initializeCount)
        assertTrue(manager.snapshot.value.isModelLoaded)
    }

    @Test
    fun ttsSpeakFailureReportsErrorAndDoesNotLeaveSpeakingActive() = runTest {
        val fakeMic = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer().apply {
            nextSpeakResult = Result.failure(IllegalStateException("TTS engine rejected speak"))
        }
        val manager = createManager(this, fakeMic, speechSynthesizer = fakeTts)

        assertTrue(manager.speakResponse("Will fail"))
        runCurrent()

        assertEquals(VoiceSessionState.ERROR, manager.snapshot.value.state)
        assertEquals(VoiceSessionManager.ERROR_TTS_SPEAK_FAILED, manager.snapshot.value.errorCode)
        assertFalse(manager.snapshot.value.isSpeaking)
        assertEquals("TTS engine rejected speak", manager.snapshot.value.ttsErrorMessage)
    }

    @Test
    fun useReviewedTranscriptWithoutAutoSpeakDoesNotTriggerTtsAndNotifiesOnce() = runTest {
        val fake = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        var notifyCount = 0
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            speechSynthesizer = fakeTts,
            listener = { _, _ -> notifyCount++ },
            autoSpeakConfirmation = false
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        manager.stopAndTranscribe()
        runCurrent()
        fake.emit(VoiceRecognizerEvent.Final("Check calendar"))
        runCurrent()

        assertEquals(VoiceSessionState.AWAITING_TRANSCRIPT_CONFIRMATION, manager.snapshot.value.state)
        assertEquals(0, notifyCount)
        assertEquals(0, fakeTts.speakCount)

        assertTrue(manager.useReviewedTranscript())
        assertFalse(manager.useReviewedTranscript())
        runCurrent()

        assertEquals(VoiceSessionState.TRANSCRIPT_READY, manager.snapshot.value.state)
        assertEquals("Check calendar", manager.snapshot.value.finalTranscript)
        assertEquals(1, notifyCount)
        assertEquals(0, fakeTts.speakCount)
    }

    @Test
    fun discardReviewedTranscriptClearsTextWithoutListenerOrTtsAndIgnoresLateCallbacks() = runTest {
        val fake = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        var notifyCount = 0
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            speechSynthesizer = fakeTts,
            listener = { _, _ -> notifyCount++ },
            autoSpeakConfirmation = true
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()
        val staleCallback = fake.captureCallback()

        manager.stopAndTranscribe()
        runCurrent()
        fake.emit(VoiceRecognizerEvent.Final("Wrong phrase"))
        runCurrent()

        assertEquals(VoiceSessionState.AWAITING_TRANSCRIPT_CONFIRMATION, manager.snapshot.value.state)
        assertTrue(manager.discardReviewedTranscript())
        runCurrent()

        assertEquals(VoiceSessionState.IDLE, manager.snapshot.value.state)
        assertEquals("", manager.snapshot.value.pendingReviewTranscript)
        assertEquals("", manager.snapshot.value.finalTranscript)
        assertEquals(0, notifyCount)
        assertEquals(0, fakeTts.speakCount)

        // Late callback from discarded session must be completely ignored
        staleCallback?.invoke(VoiceRecognizerEvent.Final("Late stale text"))
        runCurrent()
        assertEquals(VoiceSessionState.IDLE, manager.snapshot.value.state)
        assertEquals(0, notifyCount)
        assertEquals(0, fakeTts.speakCount)
    }

    @Test
    fun discardIncompleteCandidateReturnsToIdleWithoutListenerOrTts() = runTest {
        val fake = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        var notifyCount = 0
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            speechSynthesizer = fakeTts,
            listener = { _, _ -> notifyCount++ },
            autoSpeakConfirmation = true,
            finalizeTimeoutMs = 3_000L
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        fake.emit(VoiceRecognizerEvent.Partial("Half phrase"))
        manager.stopAndTranscribe()
        runCurrent()
        advanceTimeBy(3_100L)
        runCurrent()

        assertEquals(VoiceSessionState.INCOMPLETE_CANDIDATE, manager.snapshot.value.state)
        assertEquals(0, fakeTts.speakCount)
        assertEquals(0, notifyCount)

        assertTrue(manager.discardIncompleteCandidate())
        runCurrent()

        assertEquals(VoiceSessionState.IDLE, manager.snapshot.value.state)
        assertFalse(manager.snapshot.value.isIncompleteCandidate)
        assertEquals("", manager.snapshot.value.incompleteTranscript)
        assertEquals(0, notifyCount)
        assertEquals(0, fakeTts.speakCount)
    }

    @Test
    fun naturalVadCompletionRecordsReasonAndLifecyclePauseRecordsInterruptionReason() = runTest {
        val fake = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            speechSynthesizer = fakeTts,
            autoSpeakConfirmation = true
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)

        // Natural VAD completion
        manager.startPushToTalk()
        runCurrent()
        fake.emit(VoiceRecognizerEvent.Final("Natural sentence"))
        runCurrent()
        assertEquals(FinalizationReason.NATURAL_VAD_COMPLETION, manager.snapshot.value.finalizationReason)
        assertEquals(VoiceSessionState.RESPONDING, manager.snapshot.value.state)
        assertEquals(1, fakeTts.speakCount)

        fakeTts.emit(TtsEvent.Completed("fake-utt-1"))
        runCurrent()

        // Lifecycle pause during recording
        manager.startPushToTalk()
        runCurrent()
        manager.onLifecyclePause()
        runCurrent()
        assertEquals(VoiceSessionState.CANCELLED, manager.snapshot.value.state)
        assertEquals(FinalizationReason.LIFECYCLE_INTERRUPTION, manager.snapshot.value.finalizationReason)
    }

    @Test
    fun cancelClearsEverythingSetsCancelReasonAndNeverTriggersTts() = runTest {
        val fake = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer()
        var notifyCount = 0
        val manager = createManager(
            testScope = this,
            recognizer = fake,
            speechSynthesizer = fakeTts,
            listener = { _, _ -> notifyCount++ },
            autoSpeakConfirmation = true
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        runCurrent()

        fake.emit(VoiceRecognizerEvent.Partial("Some partial"))
        manager.cancel()
        runCurrent()

        assertEquals(VoiceSessionState.CANCELLED, manager.snapshot.value.state)
        assertEquals(FinalizationReason.CANCEL, manager.snapshot.value.finalizationReason)
        assertEquals("", manager.snapshot.value.partialTranscript)
        assertEquals("", manager.snapshot.value.pendingReviewTranscript)
        assertEquals("", manager.snapshot.value.finalTranscript)
        assertEquals(0, notifyCount)
        assertEquals(0, fakeTts.speakCount)
    }
}
