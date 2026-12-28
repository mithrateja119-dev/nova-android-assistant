package com.skyagent.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Android platform [SpeechRecognizer] adapter implementing [VoiceRecognizer].
 *
 * Configuration:
 * - Language tag: `Locale("en", "IN").toLanguageTag()` (`"en-IN"`) via [RecognizerIntent.EXTRA_LANGUAGE].
 * - Optional biasing hints on API 33+ via [RecognizerIntent.EXTRA_BIASING_STRINGS]:
 *   `YouTube`, `Python`, `Nova`, `Settings`.
 *
 * Privacy & reliability notes:
 * - Depending on the device's system recognition service, audio may be processed over the network.
 * - Never silently falls back to Moonshine when unavailable or on error.
 * - All [SpeechRecognizer] lifecycle calls run on the Android main thread.
 * - Uses monotonic callback generation IDs so late callbacks never leak across sessions.
 */
class AndroidSpeechRecognizer(
    context: Context
) : VoiceRecognizer {

    private val appContext = context.applicationContext
    private val mutex = Mutex()

    private var speechRecognizer: SpeechRecognizer? = null

    @Volatile
    private var listening: Boolean = false

    @Volatile
    private var activeCallback: ((VoiceRecognizerEvent) -> Unit)? = null

    private val callbackGeneration = AtomicLong(0L)

    @Volatile
    private var activeGeneration: Long = 0L

    override val isLoaded: Boolean
        get() = SpeechRecognizer.isRecognitionAvailable(appContext)

    override val isListening: Boolean
        get() = listening

    // Model tier is a Moonshine concept; return default for interface compatibility.
    override val activeModelTier: MoonshineModelTier
        get() = MoonshineModelTier.TINY_STREAMING

    override suspend fun initialize(
        modelTier: MoonshineModelTier,
        onProgress: (Float, String) -> Unit
    ): Result<Long> = withContext(Dispatchers.Main) {
        mutex.withLock {
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                return@withLock Result.failure(
                    IllegalStateException(
                        "Android SpeechRecognizer is unavailable on this device. " +
                            "Choose Moonshine (Offline) or install/enable a speech recognition service."
                    )
                )
            }
            onProgress(1f, "Android SpeechRecognizer ready (${LANGUAGE_TAG_EN_IN})")
            Result.success(0L)
        }
    }

    override suspend fun startListening(
        onEvent: (VoiceRecognizerEvent) -> Unit
    ): Result<Unit> = withContext(Dispatchers.Main) {
        mutex.withLock {
            if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
                return@withLock Result.failure(
                    IllegalStateException("Android SpeechRecognizer service is not available.")
                )
            }

            destroyInternal()

            val generation = callbackGeneration.incrementAndGet()
            activeGeneration = generation
            activeCallback = onEvent

            return@withLock try {
                val recognizer = SpeechRecognizer.createSpeechRecognizer(appContext)
                recognizer.setRecognitionListener(buildListener(generation))
                speechRecognizer = recognizer

                val intent = buildRecognizerIntent(
                    sdkInt = Build.VERSION.SDK_INT,
                    packageName = appContext.packageName
                )
                listening = true
                recognizer.startListening(intent)
                Log.i(TAG, "Started Android SpeechRecognizer (lang=$LANGUAGE_TAG_EN_IN, api=${Build.VERSION.SDK_INT}).")
                Result.success(Unit)
            } catch (e: SecurityException) {
                listening = false
                activeCallback = null
                destroyInternal()
                Result.failure(e)
            } catch (e: Exception) {
                listening = false
                activeCallback = null
                destroyInternal()
                Result.failure(e)
            }
        }
    }

    override suspend fun finishListening() {
        withContext(Dispatchers.Main) {
            mutex.withLock {
                listening = false
                // Keep activeCallback attached so onResults() can deliver the final transcript.
                runCatching { speechRecognizer?.stopListening() }
                    .onFailure { Log.w(TAG, "stopListening() failed: ${it.message}") }
            }
        }
    }

    override suspend fun cancelListening() {
        withContext(Dispatchers.Main) {
            mutex.withLock {
                callbackGeneration.incrementAndGet()
                activeGeneration = -1L
                activeCallback = null
                listening = false
                runCatching { speechRecognizer?.cancel() }
                destroyInternal()
            }
        }
    }

    override suspend fun release() {
        cancelListening()
    }

    private fun buildListener(generation: Long): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            listening = false
        }

        override fun onError(error: Int) {
            listening = false
            val (code, message) = mapRecognizerError(error)
            Log.w(TAG, "SpeechRecognizer error=$error ($code): $message")
            dispatchIfCurrent(generation, VoiceRecognizerEvent.Error(code, message))
            clearIfCurrent(generation)
        }

        override fun onResults(results: Bundle?) {
            listening = false
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val top = matches?.firstOrNull()?.trim().orEmpty()
            if (top.isNotEmpty()) {
                dispatchIfCurrent(generation, VoiceRecognizerEvent.Final(top))
            } else {
                dispatchIfCurrent(
                    generation,
                    VoiceRecognizerEvent.Error(
                        ERROR_NO_MATCH,
                        "No speech was recognized. Please try again."
                    )
                )
            }
            clearIfCurrent(generation)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val partial = matches?.firstOrNull()?.trim().orEmpty()
            if (partial.isNotEmpty()) {
                dispatchIfCurrent(generation, VoiceRecognizerEvent.Partial(partial))
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun dispatchIfCurrent(generation: Long, event: VoiceRecognizerEvent) {
        if (activeGeneration != generation) return
        activeCallback?.invoke(event)
    }

    private fun clearIfCurrent(generation: Long) {
        if (activeGeneration == generation) {
            activeCallback = null
        }
    }

    private fun destroyInternal() {
        val existing = speechRecognizer
        speechRecognizer = null
        if (existing != null) {
            runCatching { existing.destroy() }
                .onFailure { Log.w(TAG, "destroy() failed: ${it.message}") }
        }
    }

    companion object {
        private const val TAG = "NovaVoice"
        const val ERROR_NO_MATCH = "ANDROID_STT_NO_MATCH"

        val LANGUAGE_TAG_EN_IN: String = Locale("en", "IN").toLanguageTag()

        val DEFAULT_BIASING_STRINGS: List<String> = listOf(
            "YouTube",
            "Python",
            "Nova",
            "Settings"
        )

        /**
         * Builds the configured [RecognizerIntent] with `en-IN` and API 33+ biasing hints.
         * Extracted for clean unit verification of intent configuration rules.
         */
        fun buildRecognizerIntent(
            sdkInt: Int,
            packageName: String,
            biasingStrings: List<String> = DEFAULT_BIASING_STRINGS
        ): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGUAGE_TAG_EN_IN)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, LANGUAGE_TAG_EN_IN)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            if (sdkInt >= Build.VERSION_CODES.TIRAMISU && biasingStrings.isNotEmpty()) {
                putStringArrayListExtra(
                    RecognizerIntent.EXTRA_BIASING_STRINGS,
                    ArrayList(biasingStrings)
                )
            }
        }

        fun shouldAttachBiasingStrings(sdkInt: Int): Boolean =
            sdkInt >= Build.VERSION_CODES.TIRAMISU

        fun mapRecognizerError(errorCode: Int): Pair<String, String> = when (errorCode) {
            SpeechRecognizer.ERROR_AUDIO ->
                "ANDROID_STT_AUDIO" to "Audio recording error."
            SpeechRecognizer.ERROR_CLIENT ->
                "ANDROID_STT_CLIENT" to "Speech recognizer client error."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                "ANDROID_STT_PERMISSION" to "Microphone permission is required."
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                "ANDROID_STT_NETWORK" to "Network error while using Android SpeechRecognizer."
            SpeechRecognizer.ERROR_NO_MATCH ->
                ERROR_NO_MATCH to "No speech match found. Try speaking clearly."
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                "ANDROID_STT_BUSY" to "Android SpeechRecognizer service is busy."
            SpeechRecognizer.ERROR_SERVER,
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED ->
                "ANDROID_STT_SERVER" to "Speech recognition server error."
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                "ANDROID_STT_TIMEOUT" to "No speech input detected."
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                "ANDROID_STT_LANGUAGE" to "English (India) recognition pack is unavailable."
            else ->
                "ANDROID_STT_ERROR_$errorCode" to "Android SpeechRecognizer failed (code=$errorCode)."
        }
    }
}
