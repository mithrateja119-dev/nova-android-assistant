package com.skyagent.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

/**
 * Result of a single local-model text generation turn.
 */
sealed class LocalGenerationResult {
    data class Success(
        val text: String,
        val wallMs: Long,
        val ttftMs: Long
    ) : LocalGenerationResult()

    data class Failure(
        val errorCode: String,
        val message: String
    ) : LocalGenerationResult()

    data object Cancelled : LocalGenerationResult()
}

/**
 * Thread-safe manager for the single pinned on-device LiteRT-LM model artifact and runtime.
 *
 * Lifecycle invariants:
 * - Stores weights exclusively in `modelsDir` (`context.filesDir/models/`).
 * - Never marks a partially downloaded or corrupted artifact as `MODEL_INSTALLED` or `MODEL_READY`.
 * - Prevents duplicate concurrent Engine initializations via [lifecycleMutex].
 * - Performs all download, checksum, init, and generation work on [workerDispatcher].
 * - Serializes native inference turns via [inferenceMutex] and reuses the single Engine.
 * - Closes active [LocalLlmConversation] and [LocalLlmEngine] cleanly on unload/low-memory.
 */
class LocalModelManager(
    val modelsDir: File,
    val cacheDir: File,
    val artifact: LocalModelArtifact = LocalModelArtifact.QWEN3_0_6B_E6BB3E4A,
    private val downloader: ResumableModelDownloader = ResumableModelDownloader(),
    private val engineFactory: LocalLlmEngineFactory = LiteRtAndroidEngineFactory(),
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val logger: (String) -> Unit = {}
) {
    private val lifecycleMutex = Mutex()
    private val inferenceMutex = Mutex()

    @Volatile
    private var engine: LocalLlmEngine? = null

    @Volatile
    private var activeConversation: LocalLlmConversation? = null

    @Volatile
    private var activeDownloadJob: Job? = null

    @Volatile
    private var activeInferenceJob: Job? = null

    @Volatile
    private var lastInitMs: Long? = null

    private val _status = MutableStateFlow(
        LocalModelStatus(
            state = LocalModelState.MODEL_NOT_INSTALLED,
            artifact = artifact,
            message = "Checking local model status..."
        )
    )
    val status: StateFlow<LocalModelStatus> = _status.asStateFlow()

    val isEngineReady: Boolean
        get() = engine?.isInitialized == true && _status.value.state == LocalModelState.MODEL_READY

    /**
     * Inspects `modelsDir` and updates state without disrupting active download/init/ready engine.
     */
    suspend fun refreshAvailability(): LocalModelState = withContext(workerDispatcher) {
        lifecycleMutex.withLock {
            val current = _status.value.state
            if (current == LocalModelState.MODEL_DOWNLOADING ||
                current == LocalModelState.MODEL_INITIALIZING ||
                (current == LocalModelState.MODEL_READY && engine?.isInitialized == true)
            ) {
                return@withLock current
            }
            val finalFile = downloader.finalFileFor(modelsDir, artifact)
            val tmpFile = downloader.tempFileFor(modelsDir, artifact)
            if (downloader.verifyArtifactFile(finalFile, artifact)) {
                _status.value = LocalModelStatus(
                    state = LocalModelState.MODEL_INSTALLED,
                    artifact = artifact,
                    progressPercent = 100,
                    downloadedBytes = artifact.expectedBytes,
                    totalBytes = artifact.expectedBytes,
                    installedPath = finalFile.absolutePath,
                    lastInitMs = lastInitMs,
                    message = "Model installed and SHA-256 verified."
                )
                LocalModelState.MODEL_INSTALLED
            } else {
                // Reject invalid/corrupt final file if present.
                val hadInvalidFinal = finalFile.exists()
                if (hadInvalidFinal) {
                    finalFile.delete()
                }
                val partialBytes = if (tmpFile.exists()) tmpFile.length().coerceAtMost(artifact.expectedBytes) else 0L
                val pct = ((partialBytes * 100L) / artifact.expectedBytes).toInt().coerceIn(0, 100)
                _status.value = LocalModelStatus(
                    state = LocalModelState.MODEL_NOT_INSTALLED,
                    artifact = artifact,
                    progressPercent = pct,
                    downloadedBytes = partialBytes,
                    totalBytes = artifact.expectedBytes,
                    resumedFromBytes = partialBytes,
                    lastErrorCode = if (hadInvalidFinal) ERROR_INVALID_MODEL_FILE else null,
                    message = when {
                        hadInvalidFinal -> "Removed invalid/corrupted model file. Please reinstall."
                        partialBytes > 0L -> "Partial download found (${partialBytes / (1024 * 1024)} MB). Ready to resume."
                        else -> "Model not installed (~${artifact.approxSizeMb} MB, ${artifact.license})."
                    }
                )
                LocalModelState.MODEL_NOT_INSTALLED
            }
        }
    }

    /**
     * Downloads (or resumes from `.tmp`) and atomically installs [artifact] with SHA-256 verification.
     */
    suspend fun downloadModel(): ModelDownloadResult = withContext(workerDispatcher) {
        if (!lifecycleMutex.tryLock()) {
            return@withContext ModelDownloadResult.Failure(
                errorCode = ERROR_BUSY,
                message = "Another model operation is already in progress.",
                partialBytesRetained = tempBytes(),
                attempts = 0
            )
        }
        val myJob = coroutineContext[Job]
        activeDownloadJob = myJob
        try {
            val startingPartial = tempBytes()
            _status.value = LocalModelStatus(
                state = LocalModelState.MODEL_DOWNLOADING,
                artifact = artifact,
                progressPercent = ((startingPartial * 100L) / artifact.expectedBytes).toInt().coerceIn(0, 100),
                downloadedBytes = startingPartial,
                totalBytes = artifact.expectedBytes,
                resumedFromBytes = startingPartial,
                message = if (startingPartial > 0L) {
                    "Resuming download from ${startingPartial / (1024 * 1024)} MB..."
                } else {
                    "Downloading ${artifact.displayName}..."
                }
            )
            logger("Starting download: ${artifact.id} (existingPartial=${startingPartial}B)")

            val result = downloader.download(artifact, modelsDir) { progress ->
                _status.value = _status.value.copy(
                    state = LocalModelState.MODEL_DOWNLOADING,
                    progressPercent = progress.percent,
                    downloadedBytes = progress.downloadedBytes,
                    totalBytes = progress.totalBytes,
                    resumedFromBytes = progress.resumedFromBytes,
                    attemptCount = progress.attempt,
                    message = if (progress.resumedFromBytes > 0L) {
                        "Resuming ${progress.percent}% (attempt ${progress.attempt})..."
                    } else {
                        "Downloading ${progress.percent}% (attempt ${progress.attempt})..."
                    }
                )
            }

            when (result) {
                is ModelDownloadResult.Success -> {
                    logger("Model installed: ${result.file.absolutePath} (attempts=${result.attempts}, resumed=${result.resumedFromBytes}B)")
                    _status.value = LocalModelStatus(
                        state = LocalModelState.MODEL_INSTALLED,
                        artifact = artifact,
                        progressPercent = 100,
                        downloadedBytes = result.bytesTotal,
                        totalBytes = result.bytesTotal,
                        resumedFromBytes = result.resumedFromBytes,
                        attemptCount = result.attempts,
                        installedPath = result.file.absolutePath,
                        lastInitMs = lastInitMs,
                        message = "Model installed and SHA-256 verified."
                    )
                }

                is ModelDownloadResult.Failure -> {
                    logger("Model download failed [${result.errorCode}]: ${result.message} (retained=${result.partialBytesRetained}B)")
                    _status.value = LocalModelStatus(
                        state = LocalModelState.MODEL_ERROR,
                        artifact = artifact,
                        progressPercent = ((result.partialBytesRetained * 100L) / artifact.expectedBytes).toInt().coerceIn(0, 100),
                        downloadedBytes = result.partialBytesRetained,
                        totalBytes = artifact.expectedBytes,
                        resumedFromBytes = result.partialBytesRetained,
                        attemptCount = result.attempts,
                        lastErrorCode = result.errorCode,
                        message = result.message
                    )
                }
            }
            result
        } catch (ce: CancellationException) {
            val retained = tempBytes()
            _status.value = LocalModelStatus(
                state = LocalModelState.MODEL_NOT_INSTALLED,
                artifact = artifact,
                progressPercent = ((retained * 100L) / artifact.expectedBytes).toInt().coerceIn(0, 100),
                downloadedBytes = retained,
                totalBytes = artifact.expectedBytes,
                resumedFromBytes = retained,
                message = if (retained > 0L) {
                    "Download paused at ${retained / (1024 * 1024)} MB. Ready to resume."
                } else {
                    "Download cancelled."
                }
            )
            throw ce
        } finally {
            if (activeDownloadJob === myJob) activeDownloadJob = null
            lifecycleMutex.unlock()
        }
    }

    fun cancelDownload() {
        activeDownloadJob?.cancel()
    }

    /**
     * Initializes the single reusable LiteRT-LM CPU Engine on [workerDispatcher].
     * Prevents duplicate concurrent initialization cleanly.
     */
    suspend fun initializeEngine(): Result<Long> = withContext(workerDispatcher) {
        lifecycleMutex.withLock {
            engine?.let { existing ->
                if (existing.isInitialized && _status.value.state == LocalModelState.MODEL_READY) {
                    return@withLock Result.success(lastInitMs ?: 0L)
                }
            }

            val finalFile = downloader.finalFileFor(modelsDir, artifact)
            if (!downloader.verifyArtifactFile(finalFile, artifact)) {
                val partialBytes = tempBytes()
                val errMsg = if (partialBytes > 0L) {
                    "Model download incomplete (${partialBytes / (1024 * 1024)} MB). Finish download before loading."
                } else {
                    "Model file is missing or failed integrity verification."
                }
                _status.value = LocalModelStatus(
                    state = LocalModelState.MODEL_ERROR,
                    artifact = artifact,
                    progressPercent = ((partialBytes * 100L) / artifact.expectedBytes).toInt().coerceIn(0, 100),
                    downloadedBytes = partialBytes,
                    totalBytes = artifact.expectedBytes,
                    lastErrorCode = ERROR_INVALID_MODEL_FILE,
                    message = errMsg
                )
                return@withLock Result.failure(IllegalStateException(errMsg))
            }

            _status.value = _status.value.copy(
                state = LocalModelState.MODEL_INITIALIZING,
                installedPath = finalFile.absolutePath,
                lastErrorCode = null,
                message = "Initializing CPU Engine (maxNumTokens=${artifact.maxNumTokens})..."
            )

            var created: LocalLlmEngine? = null
            try {
                if (!cacheDir.exists()) cacheDir.mkdirs()
                val start = clockMs()
                created = engineFactory.create(
                    modelPath = finalFile.absolutePath,
                    cacheDir = cacheDir.absolutePath,
                    maxNumTokens = artifact.maxNumTokens
                )
                created.initialize()
                val elapsed = (clockMs() - start).coerceAtLeast(0L)
                engine = created
                lastInitMs = elapsed
                logger("Engine initialized in ${elapsed}ms (${artifact.id}, maxNumTokens=${artifact.maxNumTokens})")
                _status.value = _status.value.copy(
                    state = LocalModelState.MODEL_READY,
                    progressPercent = 100,
                    downloadedBytes = artifact.expectedBytes,
                    installedPath = finalFile.absolutePath,
                    lastInitMs = elapsed,
                    lastErrorCode = null,
                    message = "Model ready (init ${elapsed} ms)."
                )
                Result.success(elapsed)
            } catch (ce: CancellationException) {
                runCatching { created?.close() }
                _status.value = _status.value.copy(
                    state = LocalModelState.MODEL_INSTALLED,
                    message = "Model initialization cancelled."
                )
                throw ce
            } catch (t: Throwable) {
                runCatching { created?.close() }
                val msg = "${t::class.java.simpleName}: ${t.message ?: "unknown error"}"
                logger("Engine initialization failed: $msg")
                _status.value = _status.value.copy(
                    state = LocalModelState.MODEL_ERROR,
                    lastErrorCode = ERROR_INIT_FAILED,
                    message = "Engine init failed: $msg"
                )
                Result.failure(t)
            }
        }
    }

    /**
     * Runs a single bounded inference turn reusing the initialized Engine.
     * Creates and closes a fresh [LocalLlmConversation] for each turn.
     */
    suspend fun generateSingleTurn(
        prompt: String,
        systemInstruction: String = DEFAULT_SYSTEM_INSTRUCTION,
        maxOutputTokens: Int = artifact.maxOutputTokens
    ): LocalGenerationResult = withContext(workerDispatcher) {
        val readyEngine = engine
        if (readyEngine == null || !readyEngine.isInitialized || _status.value.state != LocalModelState.MODEL_READY) {
            return@withContext LocalGenerationResult.Failure(
                errorCode = ERROR_ENGINE_NOT_READY,
                message = "Local model engine is not initialized (state=${_status.value.state})."
            )
        }

        if (!inferenceMutex.tryLock()) {
            return@withContext LocalGenerationResult.Failure(
                errorCode = ERROR_BUSY,
                message = "Another local inference request is currently running."
            )
        }

        val parentJob = coroutineContext[Job]
        val innerCancelJob = Job(parentJob)
        activeInferenceJob = innerCancelJob
        var conversation: LocalLlmConversation? = null
        try {
            _status.value = _status.value.copy(isGenerating = true)
            conversation = readyEngine.createConversation(systemInstruction, maxOutputTokens)
            activeConversation = conversation

            val sb = StringBuilder()
            val start = clockMs()
            var ttftMs = -1L
            withContext(innerCancelJob) {
                conversation.generateStream(prompt).collect { chunk ->
                    if (ttftMs < 0L) {
                        ttftMs = (clockMs() - start).coerceAtLeast(0L)
                    }
                    sb.append(chunk)
                }
            }
            val wall = (clockMs() - start).coerceAtLeast(0L)
            LocalGenerationResult.Success(
                text = sb.toString().trim(),
                wallMs = wall,
                ttftMs = if (ttftMs >= 0L) ttftMs else wall
            )
        } catch (ce: CancellationException) {
            runCatching { conversation?.cancel() }
            if (parentJob?.isActive == false) throw ce
            LocalGenerationResult.Cancelled
        } catch (t: Throwable) {
            LocalGenerationResult.Failure(
                errorCode = ERROR_INFERENCE_FAILED,
                message = "${t::class.java.simpleName}: ${t.message ?: "unknown error"}"
            )
        } finally {
            innerCancelJob.complete()
            runCatching { conversation?.close() }
            if (activeConversation === conversation) activeConversation = null
            if (activeInferenceJob === innerCancelJob) activeInferenceJob = null
            _status.value = _status.value.copy(isGenerating = false)
            inferenceMutex.unlock()
        }
    }

    fun cancelGeneration() {
        runCatching { activeConversation?.cancel() }
        activeInferenceJob?.cancel()
    }

    /**
     * Cancels active generation, closes Conversation & Engine cleanly, and returns to
     * `MODEL_INSTALLED` (or `MODEL_NOT_INSTALLED`). Idempotent.
     */
    suspend fun unloadEngine(): Unit = withContext(workerDispatcher) {
        cancelGeneration()
        lifecycleMutex.withLock {
            runCatching { activeConversation?.close() }
            activeConversation = null
            val existing = engine
            engine = null
            runCatching { existing?.close() }
            val installed = downloader.finalFileFor(modelsDir, artifact).exists()
            _status.value = LocalModelStatus(
                state = if (installed) LocalModelState.MODEL_INSTALLED else LocalModelState.MODEL_NOT_INSTALLED,
                artifact = artifact,
                progressPercent = if (installed) 100 else 0,
                downloadedBytes = if (installed) artifact.expectedBytes else tempBytes(),
                totalBytes = artifact.expectedBytes,
                installedPath = if (installed) downloader.finalFileFor(modelsDir, artifact).absolutePath else null,
                lastInitMs = lastInitMs,
                isGenerating = false,
                message = if (installed) "Model unloaded (RAM released)." else "Model not installed."
            )
            logger("Engine unloaded (installed=$installed)")
        }
    }

    /**
     * Safe low-memory handler: cancels generation and unloads Engine to reclaim memory.
     */
    suspend fun handleLowMemory(reason: String) {
        logger("Low-memory signal ($reason) — unloading local model engine.")
        unloadEngine()
    }

    /**
     * Unloads Engine and deletes both final and partial `.tmp` files.
     */
    suspend fun deleteModel(): Unit = withContext(workerDispatcher) {
        cancelDownload()
        unloadEngine()
        lifecycleMutex.withLock {
            runCatching { downloader.finalFileFor(modelsDir, artifact).delete() }
            runCatching { downloader.tempFileFor(modelsDir, artifact).delete() }
            lastInitMs = null
            _status.value = LocalModelStatus(
                state = LocalModelState.MODEL_NOT_INSTALLED,
                artifact = artifact,
                message = "Model deleted."
            )
            logger("Model files deleted (${artifact.id})")
        }
    }

    private fun tempBytes(): Long {
        val tmp = downloader.tempFileFor(modelsDir, artifact)
        return if (tmp.exists()) tmp.length().coerceAtMost(artifact.expectedBytes) else 0L
    }

    companion object {
        const val DEFAULT_SYSTEM_INSTRUCTION =
            "You are a concise Android automation planner. Respond ONLY with a single JSON object and no extra prose."

        const val ERROR_BUSY = "BUSY"
        const val ERROR_INVALID_MODEL_FILE = "INVALID_MODEL_FILE"
        const val ERROR_INIT_FAILED = "ENGINE_INIT_FAILED"
        const val ERROR_ENGINE_NOT_READY = "ENGINE_NOT_READY"
        const val ERROR_INFERENCE_FAILED = "INFERENCE_FAILED"
    }
}
