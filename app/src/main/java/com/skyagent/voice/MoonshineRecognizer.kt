package com.skyagent.voice

import ai.moonshine.voice.MicTranscriber
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Moonshine Voice (`ai.moonshine:moonshine-voice:0.1.6`) adapter implementing [VoiceRecognizer].
 *
 * Uses Moonshine's verified `MicTranscriber` API with built-in microphone capture,
 * built-in VAD endpointing, English streaming models (`TINY_STREAMING` default,
 * `SMALL_STREAMING` available for benchmarking), and local on-device caching.
 *
 * Lifecycle notes (verified against `0.1.6` AAR and SM-E556B `dumpsys media.audio_policy`):
 * - `stop()` only sets `running = false` and returns immediately; it keeps `MicCaptureProcessor`
 *   (and physical `AudioRecord`) alive until `close()` is called!
 * - Therefore:
 *   - `finishListening()` calls `stop()` and retains `activeCallback` so any flushed
 *     `LineCompleted` event can still arrive during the bounded finalize window.
 *   - `cancelListening()` / `stopListening()` / `release()` immediately invalidate the callback
 *     generation AND call `close()` so the physical microphone is ACTUALLY released on every
 *     exit path. Cached models reload in ~123–173 ms (Tiny) / ~339 ms (Small).
 */
class MoonshineRecognizer(
    context: Context
) : VoiceRecognizer {

    private val appContext = context.applicationContext
    private val mutex = Mutex()

    @Volatile
    private var transcriber: MicTranscriber? = null

    @Volatile
    private var currentTier: MoonshineModelTier = MoonshineModelTier.TINY_STREAMING

    @Volatile
    private var activeCallback: ((VoiceRecognizerEvent) -> Unit)? = null

    private val callbackGeneration = AtomicLong(0L)

    @Volatile
    private var activeGeneration: Long = 0L

    override val isLoaded: Boolean
        get() = transcriber?.isLoaded == true

    override val isListening: Boolean
        get() = transcriber?.isRunning == true

    override val activeModelTier: MoonshineModelTier
        get() = currentTier

    override suspend fun initialize(
        modelTier: MoonshineModelTier,
        onProgress: (Float, String) -> Unit
    ): Result<Long> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val existing = transcriber
            if (existing != null && existing.isLoaded && currentTier == modelTier) {
                Log.d(TAG, "Reusing already loaded Moonshine model: ${modelTier.displayName}")
                return@withLock Result.success(0L)
            }

            // Close previous model before loading a different tier (4 GB RAM safety).
            if (existing != null) {
                Log.d(TAG, "Closing previous Moonshine model (${currentTier.displayName}) before switching to ${modelTier.displayName}.")
                safeStopAndClose(existing)
                transcriber = null
            }

            val startNs = System.nanoTime()
            return@withLock try {
                val instance = MicTranscriber(appContext)
                    .language(LANGUAGE_ENGLISH)
                    .modelArch(modelTier.archId)
                    .callbacksOnMainThread(false)
                    .onProgress { progress, message ->
                        val safeMsg = message ?: "Preparing model..."
                        onProgress(progress, safeMsg)
                    }
                    .onText { text ->
                        val cleaned = text?.trim().orEmpty()
                        if (cleaned.isNotEmpty()) {
                            dispatchIfCurrent(VoiceRecognizerEvent.Partial(cleaned))
                        }
                    }
                    .onLine { line ->
                        if (line != null && line.isComplete) {
                            val cleaned = line.text?.trim().orEmpty()
                            if (cleaned.isNotEmpty()) {
                                dispatchIfCurrent(
                                    VoiceRecognizerEvent.Final(
                                        text = cleaned,
                                        latencyMs = line.lastTranscriptionLatencyMs
                                    )
                                )
                            }
                        }
                    }
                    .onError { throwable ->
                        val msg = throwable?.message ?: throwable?.javaClass?.simpleName ?: "Unknown Moonshine error"
                        Log.e(TAG, "Moonshine error callback: $msg")
                        dispatchIfCurrent(
                            VoiceRecognizerEvent.Error(
                                code = ERROR_MOONSHINE_RUNTIME,
                                message = msg
                            )
                        )
                    }

                Log.i(TAG, "Loading Moonshine model: ${modelTier.displayName} (arch=${modelTier.archId}, lang=$LANGUAGE_ENGLISH)")
                instance.load()
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                transcriber = instance
                currentTier = modelTier
                Log.i(TAG, "Moonshine model loaded in ${elapsedMs}ms: ${modelTier.displayName}")
                Result.success(elapsedMs)
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                Log.e(TAG, "Failed to initialize Moonshine (${modelTier.displayName}): $msg", t)
                transcriber = null
                Result.failure(t)
            }
        }
    }

    override suspend fun startListening(onEvent: (VoiceRecognizerEvent) -> Unit): Result<Unit> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val hasPermission = ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasPermission) {
                    Log.w(TAG, "startListening denied: RECORD_AUDIO permission not granted.")
                    return@withLock Result.failure(SecurityException("RECORD_AUDIO permission not granted."))
                }

                val instance = transcriber
                if (instance == null || !instance.isLoaded) {
                    return@withLock Result.failure(IllegalStateException("Moonshine model is not loaded."))
                }

                if (instance.isRunning) {
                    return@withLock Result.failure(IllegalStateException("Moonshine microphone session already running."))
                }

                return@withLock try {
                    val gen = callbackGeneration.incrementAndGet()
                    activeGeneration = gen
                    activeCallback = { event ->
                        if (activeGeneration == gen) {
                            onEvent(event)
                        }
                    }
                    Log.i(TAG, "Starting Moonshine MicTranscriber (${currentTier.displayName}, gen=$gen).")
                    instance.start()
                    Result.success(Unit)
                } catch (t: Throwable) {
                    activeGeneration = 0L
                    activeCallback = null
                    Log.e(TAG, "Failed to start Moonshine MicTranscriber: ${t.message}", t)
                    runCatching { instance.stop() }
                    Result.failure(t)
                }
            }
        }

    override suspend fun finishListening(): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            val instance = transcriber
            try {
                // Keep activeCallback & activeGeneration attached so any flushed final
                // onLine(isComplete = true) event emitted when audioProcessingLoop() runs
                // stopStream() can still be delivered within VoiceSessionManager's finalize timeout.
                if (instance != null && instance.isRunning) {
                    instance.stop()
                    Log.i(TAG, "Requested Moonshine finalize via stop() (callback retained for pending Final).")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Error requesting Moonshine finalize stop(): ${t.message}")
            }
        }
    }

    override suspend fun cancelListening(): Unit = withContext(Dispatchers.IO) {
        mutex.withLock {
            // Invalidate callback generation FIRST so late callbacks are dropped immediately.
            callbackGeneration.incrementAndGet()
            activeGeneration = 0L
            activeCallback = null

            val instance = transcriber ?: return@withLock
            transcriber = null
            // Close is REQUIRED in Moonshine 0.1.6 to stop MicCaptureProcessor and actually
            // release the physical Android AudioRecord microphone handle.
            safeStopAndClose(instance)
            Log.i(TAG, "Cancelled/closed Moonshine MicTranscriber (physical microphone released).")
        }
    }

    override suspend fun release() = withContext(Dispatchers.IO) {
        mutex.withLock {
            callbackGeneration.incrementAndGet()
            activeGeneration = 0L
            activeCallback = null
            val instance = transcriber ?: return@withLock
            transcriber = null
            safeStopAndClose(instance)
            Log.i(TAG, "Released Moonshine MicTranscriber and freed native model resources.")
        }
    }

    private fun dispatchIfCurrent(event: VoiceRecognizerEvent) {
        val cb = activeCallback ?: return
        cb.invoke(event)
    }

    private fun safeStopAndClose(instance: MicTranscriber) {
        try {
            if (instance.isRunning) {
                instance.stop()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error during stop() in cleanup: ${t.message}")
        }
        try {
            instance.close()
        } catch (t: Throwable) {
            Log.w(TAG, "Error during close() in cleanup: ${t.message}")
        }
    }

    companion object {
        const val TAG = "NovaVoice"
        private const val LANGUAGE_ENGLISH = "en"
        const val ERROR_MOONSHINE_RUNTIME = "MOONSHINE_ERROR"
    }
}
