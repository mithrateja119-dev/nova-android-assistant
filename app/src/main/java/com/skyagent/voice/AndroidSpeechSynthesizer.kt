package com.skyagent.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Built-in Android `android.speech.tts.TextToSpeech` implementation of [SpeechSynthesizer].
 *
 * Features:
 * - Zero external dependencies.
 * - Safe non-blocking initialization (constructed on Main dispatcher for OEM compatibility,
 *   bounded timeout).
 * - `UtteranceProgressListener` tracking `onStart`, `onDone`, `onStop`, and `onError`.
 * - Proper `AudioFocusRequest` acquisition and immediate stop on audio-focus loss.
 * - Generation-guarded callbacks preventing stale events from affecting newer utterances.
 * - Idempotent `shutdown()`.
 */
class AndroidSpeechSynthesizer(
    context: Context
) : SpeechSynthesizer {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mutex = Mutex()

    private val utteranceCounter = AtomicLong(0L)

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var currentStatus: TtsStatus = TtsStatus.UNINITIALIZED

    @Volatile
    private var activeUtteranceId: String? = null

    @Volatile
    private var activeCallback: ((TtsEvent) -> Unit)? = null

    @Volatile
    private var focusRequest: AudioFocusRequest? = null

    override val status: TtsStatus
        get() = currentStatus

    override val isSpeaking: Boolean
        get() = activeUtteranceId != null || currentStatus == TtsStatus.SPEAKING

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                val permanent = change == AudioManager.AUDIOFOCUS_LOSS
                Log.w(TAG, "Audio focus lost (permanent=$permanent, change=$change) -> stopping TTS immediately.")
                val cb = activeCallback
                stopInternal()
                cb?.invoke(TtsEvent.AudioFocusLost(permanent = permanent))
            }
        }
    }

    override suspend fun initialize(): Result<Unit> = mutex.withLock {
        if (tts != null && (currentStatus == TtsStatus.READY || currentStatus == TtsStatus.SPEAKING)) {
            return@withLock Result.success(Unit)
        }
        if (currentStatus == TtsStatus.SHUTDOWN) {
            currentStatus = TtsStatus.UNINITIALIZED
        }

        currentStatus = TtsStatus.INITIALIZING
        val result = withTimeoutOrNull(INIT_TIMEOUT_MS) {
            withContext(Dispatchers.Main.immediate) {
                suspendCancellableCoroutine<Result<TextToSpeech>> { continuation ->
                    var instanceRef: TextToSpeech? = null
                    val listener = TextToSpeech.OnInitListener { initStatus ->
                        val created = instanceRef
                        if (initStatus == TextToSpeech.SUCCESS && created != null) {
                            if (continuation.isActive) {
                                continuation.resume(Result.success(created))
                            }
                        } else {
                            runCatching { created?.shutdown() }
                            if (continuation.isActive) {
                                continuation.resume(
                                    Result.failure(
                                        IllegalStateException("TextToSpeech init failed with status=$initStatus.")
                                    )
                                )
                            }
                        }
                    }
                    try {
                        instanceRef = TextToSpeech(appContext, listener)
                    } catch (t: Throwable) {
                        if (continuation.isActive) {
                            continuation.resume(Result.failure(t))
                        }
                    }
                }
            }
        } ?: Result.failure(IllegalStateException("TextToSpeech initialization timed out after ${INIT_TIMEOUT_MS}ms."))

        return@withLock result.fold(
            onSuccess = { engine ->
                val defaultEngine = runCatching { engine.defaultEngine }.getOrNull() ?: "unknown"
                val langStatus = configureEnglishLanguage(engine)
                Log.i(TAG, "TTS engine=$defaultEngine, setLanguage=${describeLangStatus(langStatus)} ($langStatus)")
                if (langStatus == TextToSpeech.LANG_MISSING_DATA || langStatus == TextToSpeech.LANG_NOT_SUPPORTED) {
                    Log.w(TAG, "Preferred English locale missing/unsupported (code=$langStatus); using engine default.")
                }
                val attrs = buildAudioAttributes()
                engine.setAudioAttributes(attrs)
                Log.i(TAG, "TTS AudioAttributes configured: usage=USAGE_MEDIA, contentType=CONTENT_TYPE_SPEECH")
                logMusicStreamState()
                engine.setOnUtteranceProgressListener(progressListener)
                tts = engine
                currentStatus = TtsStatus.READY
                Log.i(TAG, "Android TextToSpeech initialized successfully.")
                Result.success(Unit)
            },
            onFailure = { error ->
                tts = null
                currentStatus = TtsStatus.ERROR
                Log.e(TAG, "Android TextToSpeech init failed: ${error.message}")
                Result.failure(error)
            }
        )
    }

    override suspend fun speak(
        text: String,
        onEvent: (TtsEvent) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val cleaned = text.trim()
            if (cleaned.isEmpty()) {
                return@withLock Result.failure(IllegalArgumentException("Cannot speak empty text."))
            }

            val engine = tts
                ?: return@withLock Result.failure(IllegalStateException("TextToSpeech is not initialized."))

            val engineReportedSpeaking = runCatching { engine.isSpeaking }.getOrDefault(false)
            if (activeUtteranceId != null || currentStatus == TtsStatus.SPEAKING) {
                Log.w(TAG, "Rejecting speak(): activeUtteranceId=$activeUtteranceId status=$currentStatus engineIsSpeaking=$engineReportedSpeaking")
                return@withLock Result.failure(IllegalStateException("TTS utterance already in progress."))
            }
            if (engineReportedSpeaking) {
                // On cold TextToSpeech startup (verified on SM-E556B / Android 16), engine.isSpeaking
                // can transiently return true right after onInit(SUCCESS) with zero active utterances.
                Log.w(TAG, "engine.isSpeaking=true on idle synthesizer (activeUtteranceId=null); proceeding with fresh utterance.")
            }

            logMusicStreamState()
            if (!requestAudioFocus()) {
                return@withLock Result.failure(IllegalStateException("Could not acquire playback audio focus."))
            }

            val utteranceId = "nova-tts-${utteranceCounter.incrementAndGet()}"
            activeUtteranceId = utteranceId
            activeCallback = onEvent
            currentStatus = TtsStatus.SPEAKING

            val queueResult = engine.speak(
                cleaned,
                TextToSpeech.QUEUE_FLUSH,
                null,
                utteranceId
            )
            Log.i(TAG, "TextToSpeech.speak($utteranceId, len=${cleaned.length}) returned ${if (queueResult == TextToSpeech.SUCCESS) "SUCCESS" else "ERROR"} ($queueResult).")
            if (queueResult == TextToSpeech.ERROR) {
                activeUtteranceId = null
                activeCallback = null
                abandonAudioFocus()
                // Return to READY so subsequent utterances can recover cleanly without re-init.
                currentStatus = TtsStatus.READY
                Log.e(TAG, "TextToSpeech.speak() returned ERROR for $utteranceId.")
                return@withLock Result.failure(IllegalStateException("TextToSpeech.speak() failed."))
            }

            Result.success(utteranceId)
        }
    }

    override suspend fun stop() = withContext(Dispatchers.IO) {
        mutex.withLock {
            stopInternal()
        }
    }

    override suspend fun shutdown() = withContext(Dispatchers.IO) {
        mutex.withLock {
            stopInternal()
            val engine = tts
            tts = null
            if (engine != null) {
                runCatching { engine.shutdown() }
                    .onFailure { Log.w(TAG, "Error during TTS shutdown(): ${it.message}") }
                Log.i(TAG, "Android TextToSpeech shut down.")
            }
            currentStatus = TtsStatus.SHUTDOWN
        }
    }

    private fun stopInternal() {
        activeUtteranceId = null
        activeCallback = null
        val engine = tts
        if (engine != null) {
            runCatching { engine.stop() }
                .onFailure { Log.w(TAG, "Error during TTS stop(): ${it.message}") }
        }
        abandonAudioFocus()
        if (tts != null && currentStatus == TtsStatus.SPEAKING) {
            currentStatus = TtsStatus.READY
        }
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            if (utteranceId == null || utteranceId != activeUtteranceId) return
            currentStatus = TtsStatus.SPEAKING
            Log.i(TAG, "TTS onStart: $utteranceId")
            activeCallback?.invoke(TtsEvent.Started(utteranceId))
        }

        override fun onDone(utteranceId: String?) {
            if (utteranceId == null || utteranceId != activeUtteranceId) return
            Log.i(TAG, "TTS onDone: $utteranceId")
            val cb = activeCallback
            activeUtteranceId = null
            activeCallback = null
            abandonAudioFocus()
            if (tts != null) currentStatus = TtsStatus.READY
            cb?.invoke(TtsEvent.Completed(utteranceId))
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            if (utteranceId == null || utteranceId != activeUtteranceId) return
            Log.i(TAG, "TTS onStop: $utteranceId (interrupted=$interrupted)")
            val cb = activeCallback
            activeUtteranceId = null
            activeCallback = null
            abandonAudioFocus()
            if (tts != null) currentStatus = TtsStatus.READY
            cb?.invoke(TtsEvent.Cancelled(utteranceId))
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            handleError(utteranceId, ERROR_TTS_SYNTHESIS, "TTS synthesis error.")
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            handleError(utteranceId, "TTS_ERROR_$errorCode", "TTS synthesis error (code=$errorCode).")
        }

        private fun handleError(utteranceId: String?, code: String, message: String) {
            if (utteranceId == null || utteranceId != activeUtteranceId) return
            Log.e(TAG, "TTS onError: $utteranceId [$code] $message")
            val cb = activeCallback
            activeUtteranceId = null
            activeCallback = null
            abandonAudioFocus()
            if (tts != null) currentStatus = TtsStatus.READY
            cb?.invoke(TtsEvent.Error(utteranceId, code, message))
        }
    }

    private fun configureEnglishLanguage(engine: TextToSpeech): Int {
        val us = engine.setLanguage(Locale.US)
        if (us != TextToSpeech.LANG_MISSING_DATA && us != TextToSpeech.LANG_NOT_SUPPORTED) {
            return us
        }
        return engine.setLanguage(Locale.ENGLISH)
    }

    private fun buildAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    private fun requestAudioFocus(): Boolean {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(buildAudioAttributes())
            .setOnAudioFocusChangeListener(focusChangeListener)
            .setAcceptsDelayedFocusGain(false)
            .build()
        focusRequest = request
        val result = audioManager.requestAudioFocus(request)
        val label = when (result) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> "GRANTED"
            AudioManager.AUDIOFOCUS_REQUEST_FAILED -> "FAILED"
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> "DELAYED"
            else -> "UNKNOWN"
        }
        Log.i(TAG, "TTS requestAudioFocus(USAGE_MEDIA/CONTENT_TYPE_SPEECH) -> $label ($result)")
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focusRequest = null
            return false
        }
        return true
    }

    private fun logMusicStreamState() {
        val vol = runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
        val max = runCatching { audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
        val muted = runCatching { audioManager.isStreamMute(AudioManager.STREAM_MUSIC) }.getOrDefault(false)
        Log.i(TAG, "TTS STREAM_MUSIC volume=$vol/$max, muted=$muted")
    }

    private fun describeLangStatus(status: Int): String = when (status) {
        TextToSpeech.LANG_AVAILABLE -> "LANG_AVAILABLE"
        TextToSpeech.LANG_COUNTRY_AVAILABLE -> "LANG_COUNTRY_AVAILABLE"
        TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE -> "LANG_COUNTRY_VAR_AVAILABLE"
        TextToSpeech.LANG_MISSING_DATA -> "LANG_MISSING_DATA"
        TextToSpeech.LANG_NOT_SUPPORTED -> "LANG_NOT_SUPPORTED"
        else -> "UNKNOWN"
    }

    private fun abandonAudioFocus() {
        val req = focusRequest ?: return
        focusRequest = null
        runCatching { audioManager.abandonAudioFocusRequest(req) }
    }

    companion object {
        private const val TAG = "NovaVoice"
        private const val INIT_TIMEOUT_MS = 8_000L
        const val ERROR_TTS_SYNTHESIS = "TTS_SYNTHESIS_ERROR"
    }
}
