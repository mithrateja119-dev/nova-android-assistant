package com.skyagent.voice

import com.skyagent.settings.AssistantPreferences
import com.skyagent.settings.BrainMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AndroidSpeechAndSelectionTest {

    @Test
    fun androidSpeechConfigUsesEnInAndExpectedApi33BiasingStrings() {
        assertEquals("en-IN", AndroidSpeechRecognizer.LANGUAGE_TAG_EN_IN)
        assertEquals(
            listOf("YouTube", "Python", "Nova", "Settings"),
            AndroidSpeechRecognizer.DEFAULT_BIASING_STRINGS
        )
        assertFalse(AndroidSpeechRecognizer.shouldAttachBiasingStrings(30))
        assertFalse(AndroidSpeechRecognizer.shouldAttachBiasingStrings(32))
        assertTrue(AndroidSpeechRecognizer.shouldAttachBiasingStrings(33))
        assertTrue(AndroidSpeechRecognizer.shouldAttachBiasingStrings(36))
    }

    @Test
    fun selectableRecognizerNeverSilentlyFallsBackOnErrorOrUnavailability() = runTest {
        val moonshine = FakeVoiceRecognizer()
        val android = FakeVoiceRecognizer().apply {
            nextInitResult = Result.failure(IllegalStateException("Speech service missing"))
        }
        val selector = SelectableVoiceRecognizer(
            moonshineRecognizer = moonshine,
            androidRecognizer = android,
            initialMode = SpeechInputMode.ANDROID_SPEECH_RECOGNIZER
        )

        val initResult = selector.initialize(MoonshineModelTier.TINY_STREAMING)
        assertTrue(initResult.isFailure)
        assertEquals(0, moonshine.initializeCount) // NEVER silently fell back to Moonshine!
        assertEquals(1, android.initializeCount)
        assertEquals(SpeechInputMode.ANDROID_SPEECH_RECOGNIZER, selector.selectedMode)
    }

    @Test
    fun selectableRecognizerBlocksSwitchWhileListeningAndReleasesBoth() = runTest {
        val moonshine = FakeVoiceRecognizer()
        val android = FakeVoiceRecognizer()
        val selector = SelectableVoiceRecognizer(
            moonshineRecognizer = moonshine,
            androidRecognizer = android,
            initialMode = SpeechInputMode.MOONSHINE_OFFLINE
        )

        assertTrue(selector.startListening {}.isSuccess)
        assertFalse(selector.selectMode(SpeechInputMode.ANDROID_SPEECH_RECOGNIZER))
        assertEquals(SpeechInputMode.MOONSHINE_OFFLINE, selector.selectedMode)

        selector.cancelListening()
        assertTrue(selector.selectMode(SpeechInputMode.ANDROID_SPEECH_RECOGNIZER))
        assertEquals(SpeechInputMode.ANDROID_SPEECH_RECOGNIZER, selector.selectedMode)

        selector.release()
        assertEquals(1, moonshine.releaseCount)
        assertEquals(1, android.releaseCount)
    }

    @Test
    fun autoConnectivitySelectsAndroidOnlineAndMoonshineOfflineAndLatchesDuringSession() = runTest {
        val moonshine = FakeVoiceRecognizer()
        val android = FakeVoiceRecognizer()
        var validatedInternet = true
        val selector = SelectableVoiceRecognizer(
            moonshineRecognizer = moonshine,
            androidRecognizer = android,
            connectivityChecker = ConnectivityChecker { validatedInternet },
            initialMode = SpeechInputMode.AUTO_CONNECTIVITY
        )

        // Validated internet (Wi-Fi or cellular) -> Android SpeechRecognizer.
        assertEquals(SpeechInputMode.ANDROID_SPEECH_RECOGNIZER, selector.peekResolvedProvider())
        assertTrue(selector.startListening {}.isSuccess)
        assertEquals(1, android.startCount)
        assertEquals(0, moonshine.startCount)

        // Network drops MID-SESSION -> active recognizer MUST stay latched on Android.
        validatedInternet = false
        assertEquals(SpeechInputMode.ANDROID_SPEECH_RECOGNIZER, selector.peekResolvedProvider())
        selector.finishListening()
        assertEquals(1, android.finishCount)
        assertEquals(0, moonshine.finishCount)
        selector.cancelListening()

        // Next session while offline -> Moonshine offline.
        assertEquals(SpeechInputMode.MOONSHINE_OFFLINE, selector.peekResolvedProvider())
        assertTrue(selector.startListening {}.isSuccess)
        assertEquals(1, moonshine.startCount)
        selector.cancelListening()

        // Network returns -> Android SpeechRecognizer on NEXT session.
        validatedInternet = true
        assertEquals(SpeechInputMode.ANDROID_SPEECH_RECOGNIZER, selector.peekResolvedProvider())
        assertTrue(selector.startListening {}.isSuccess)
        assertEquals(2, android.startCount)
    }

    @Test
    fun offlineMoonshineInitFailureReturnsContextualMessage() = runTest {
        val moonshine = FakeVoiceRecognizer().apply {
            nextInitResult = Result.failure(IllegalStateException("Model missing"))
        }
        val selector = SelectableVoiceRecognizer(
            moonshineRecognizer = moonshine,
            androidRecognizer = FakeVoiceRecognizer(),
            connectivityChecker = ConnectivityChecker { false },
            initialMode = SpeechInputMode.AUTO_CONNECTIVITY
        )

        val result = selector.initialize(MoonshineModelTier.TINY_STREAMING)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("No validated internet"))
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Moonshine"))
    }

    @Test
    fun voiceSessionPreservesTranscriptWhenFirstTtsSpeakFailsAndRecoversOnNextUtterance() = runTest {
        val fakeRecognizer = FakeVoiceRecognizer()
        val fakeTts = FakeSpeechSynthesizer().apply {
            nextSpeakResult = Result.failure(IllegalStateException("TTS utterance already in progress."))
        }
        var listenerCalls = 0
        val manager = VoiceSessionManager(
            recognizer = fakeRecognizer,
            scope = backgroundScope,
            workerDispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
            speechSynthesizer = fakeTts,
            transcriptListener = { _, _ -> listenerCalls++ },
            autoSpeakConfirmation = true
        )
        manager.updatePermissionState(MicPermissionState.GRANTED)
        manager.startPushToTalk()
        testScheduler.runCurrent()
        fakeRecognizer.emit(VoiceRecognizerEvent.Final("Open YouTube"))
        testScheduler.runCurrent()

        // Transcript MUST be preserved and delivered even though TTS speak() failed.
        assertEquals(1, listenerCalls)
        assertEquals("Open YouTube", manager.snapshot.value.finalTranscript)
        assertEquals(VoiceSessionState.TRANSCRIPT_READY, manager.snapshot.value.state)
        assertTrue(manager.snapshot.value.ttsErrorMessage.orEmpty().contains("already in progress"))

        // Next utterance recovers cleanly!
        fakeTts.nextSpeakResult = Result.success("utt-2")
        assertTrue(manager.speakResponse("Retry speaking"))
        testScheduler.runCurrent()
        assertEquals(VoiceSessionState.RESPONDING, manager.snapshot.value.state)
        assertEquals(null, manager.snapshot.value.ttsErrorMessage)
    }

    @Test
    fun allSpeechModeAndBrainModeCombinationsAreIndependentlyValid() {
        val combinations = SpeechInputMode.entries.flatMap { speech ->
            BrainMode.entries.map { brain ->
                AssistantPreferences(speechInputMode = speech, brainMode = brain)
            }
        }
        assertEquals(6, combinations.size)
        assertTrue(combinations.any { it.speechInputMode == SpeechInputMode.AUTO_CONNECTIVITY && it.brainMode == BrainMode.LOCAL })
        assertTrue(combinations.any { it.speechInputMode == SpeechInputMode.AUTO_CONNECTIVITY && it.brainMode == BrainMode.CLOUD })
        assertTrue(combinations.any { it.speechInputMode == SpeechInputMode.MOONSHINE_OFFLINE && it.brainMode == BrainMode.CLOUD })
        assertTrue(combinations.any { it.speechInputMode == SpeechInputMode.ANDROID_SPEECH_RECOGNIZER && it.brainMode == BrainMode.LOCAL })
        assertTrue(combinations.any { it.speechInputMode == SpeechInputMode.ANDROID_SPEECH_RECOGNIZER && it.brainMode == BrainMode.CLOUD })
        assertTrue(combinations.any { it.speechInputMode == SpeechInputMode.MOONSHINE_OFFLINE && it.brainMode == BrainMode.LOCAL })
    }
}
