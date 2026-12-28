package com.skyagent.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Response abstraction for [ModelDownloadTransport], enabling deterministic JVM testing
 * of HTTP Range resume, drops, wrong Content-Range, and non-Range servers.
 */
interface ModelDownloadResponse : Closeable {
    val statusCode: Int
    val contentLength: Long
    val contentRange: String?
    val inputStream: InputStream
}

interface ModelDownloadTransport {
    @Throws(IOException::class)
    fun openGet(url: String, rangeStartInclusive: Long?): ModelDownloadResponse
}

fun interface StorageSpaceProvider {
    fun availableBytes(directory: File): Long
}

/**
 * Production HTTPS-only transport backed by [HttpURLConnection].
 */
class HttpUrlConnectionDownloadTransport(
    private val connectTimeoutMs: Int = 20_000,
    private val readTimeoutMs: Int = 60_000
) : ModelDownloadTransport {
    override fun openGet(url: String, rangeStartInclusive: Long?): ModelDownloadResponse {
        val parsed = URL(url)
        require(parsed.protocol.equals("https", ignoreCase = true)) {
            "Model downloads must use HTTPS."
        }
        val conn = (parsed.openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            requestMethod = "GET"
            if (rangeStartInclusive != null && rangeStartInclusive > 0L) {
                setRequestProperty("Range", "bytes=$rangeStartInclusive-")
            }
        }
        val code = conn.responseCode
        val contentLength = conn.contentLengthLong
        val contentRange = conn.getHeaderField("Content-Range")
        val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: InputStream.nullInputStream())
        return object : ModelDownloadResponse {
            override val statusCode: Int = code
            override val contentLength: Long = contentLength
            override val contentRange: String? = contentRange
            override val inputStream: InputStream = stream
            override fun close() {
                runCatching { stream.close() }
                conn.disconnect()
            }
        }
    }
}

sealed class ModelDownloadResult {
    data class Success(
        val file: File,
        val bytesTotal: Long,
        val resumedFromBytes: Long,
        val attempts: Int,
        val durationMs: Long
    ) : ModelDownloadResult()

    data class Failure(
        val errorCode: String,
        val message: String,
        val partialBytesRetained: Long,
        val attempts: Int
    ) : ModelDownloadResult()
}

data class DownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val percent: Int,
    val resumedFromBytes: Long,
    val attempt: Int
)

/**
 * Resumable, integrity-verified downloader storing models in `modelsDir` via a `.tmp` file
 * and atomic POSIX `renameTo`.
 *
 * Guarantees:
 * - Checks free storage before writing (remaining bytes + safety margin).
 * - Uses HTTP `Range: bytes=<offset>-` when a valid partial `.tmp` file exists.
 * - Validates `Content-Range` strictly on `206 Partial Content`; rejects malformed/mismatched ranges.
 * - Gracefully restarts from byte 0 if server replies `200 OK` (Range unsupported).
 * - Retains `.tmp` on transient I/O drops so subsequent retries or app restarts resume cleanly.
 * - Verifies exact byte length AND full SHA-256 digest before atomic rename.
 * - Deletes `.tmp` immediately on checksum mismatch; never exposes a partial file as installed.
 */
class ResumableModelDownloader(
    private val transport: ModelDownloadTransport = HttpUrlConnectionDownloadTransport(),
    private val storageSpaceProvider: StorageSpaceProvider = StorageSpaceProvider { it.usableSpace },
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
    private val safetyMarginBytes: Long = DEFAULT_SAFETY_MARGIN_BYTES,
    private val bufferSize: Int = 64 * 1024,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be >= 1." }
    }

    fun tempFileFor(modelsDir: File, artifact: LocalModelArtifact): File =
        File(modelsDir, "${artifact.fileName}.tmp")

    fun finalFileFor(modelsDir: File, artifact: LocalModelArtifact): File =
        File(modelsDir, artifact.fileName)

    /**
     * Checks whether [file] exists, has the exact expected byte count, and matches SHA-256.
     */
    fun verifyArtifactFile(file: File, artifact: LocalModelArtifact): Boolean {
        if (!file.exists() || !file.isFile || file.length() != artifact.expectedBytes) return false
        return runCatching {
            computeSha256(file).equals(artifact.expectedSha256, ignoreCase = true)
        }.getOrDefault(false)
    }

    suspend fun download(
        artifact: LocalModelArtifact,
        modelsDir: File,
        onProgress: (DownloadProgress) -> Unit = {}
    ): ModelDownloadResult {
        if (!modelsDir.exists() && !modelsDir.mkdirs()) {
            return ModelDownloadResult.Failure(
                errorCode = ERROR_STORAGE_UNAVAILABLE,
                message = "Could not create model storage directory.",
                partialBytesRetained = 0L,
                attempts = 0
            )
        }

        val finalFile = finalFileFor(modelsDir, artifact)
        val tmpFile = tempFileFor(modelsDir, artifact)

        // Already validly installed?
        if (verifyArtifactFile(finalFile, artifact)) {
            onProgress(DownloadProgress(artifact.expectedBytes, artifact.expectedBytes, 100, 0L, 0))
            return ModelDownloadResult.Success(finalFile, artifact.expectedBytes, 0L, 0, 0L)
        }
        // Corrupt existing final file must be rejected/removed before reinstall.
        if (finalFile.exists()) {
            finalFile.delete()
        }

        // Discard oversized temp file from corrupted state.
        if (tmpFile.exists() && tmpFile.length() > artifact.expectedBytes) {
            tmpFile.delete()
        }

        val startMs = clockMs()
        var attempt = 0
        var lastErrorCode = ERROR_DOWNLOAD_FAILED
        var lastErrorMessage = "Download failed."
        var initialResumedBytes = if (tmpFile.exists()) tmpFile.length() else 0L
        var restartedFromZero = false

        while (attempt < maxAttempts) {
            currentCoroutineContext().ensureActive()
            attempt++

            val existingBytes = if (tmpFile.exists()) tmpFile.length() else 0L

            // If .tmp is already full length (e.g. app killed right before checksum/rename),
            // verify and promote directly without touching the network.
            if (existingBytes == artifact.expectedBytes) {
                return finalizeVerifiedTempFile(
                    tmpFile = tmpFile,
                    finalFile = finalFile,
                    artifact = artifact,
                    resumedFromBytes = initialResumedBytes,
                    attempts = attempt,
                    startMs = startMs
                )
            }

            // Free storage check before opening network connection.
            val remainingNeeded = (artifact.expectedBytes - existingBytes).coerceAtLeast(0L)
            val available = runCatching { storageSpaceProvider.availableBytes(modelsDir) }.getOrDefault(0L)
            val requiredBytes = remainingNeeded + safetyMarginBytes
            if (available < requiredBytes) {
                return ModelDownloadResult.Failure(
                    errorCode = ERROR_INSUFFICIENT_STORAGE,
                    message = "Insufficient storage: need ${requiredBytes / (1024 * 1024)} MB free, only ${available / (1024 * 1024)} MB available.",
                    partialBytesRetained = existingBytes,
                    attempts = attempt
                )
            }

            val requestedRange = existingBytes.takeIf { it > 0L }
            try {
                transport.openGet(artifact.downloadUrl, requestedRange).use { response ->
                    when (response.statusCode) {
                        206 -> {
                            val expectedStart = requestedRange ?: 0L
                            val rangeCheck = validateContentRange(
                                header = response.contentRange,
                                expectedStart = expectedStart,
                                expectedTotal = artifact.expectedBytes
                            )
                            if (rangeCheck != null) {
                                // Fail closed: discard unsafe partial file so caller cannot trust bad bytes.
                                tmpFile.delete()
                                return ModelDownloadResult.Failure(
                                    errorCode = ERROR_INVALID_CONTENT_RANGE,
                                    message = rangeCheck,
                                    partialBytesRetained = 0L,
                                    attempts = attempt
                                )
                            }
                            streamToFile(
                                input = response.inputStream,
                                file = tmpFile,
                                append = true,
                                initialBytes = expectedStart,
                                totalBytes = artifact.expectedBytes,
                                resumedFromBytes = if (restartedFromZero) 0L else initialResumedBytes,
                                attempt = attempt,
                                onProgress = onProgress
                            )
                        }

                        200 -> {
                            // Server ignored Range or this is a fresh download: restart cleanly from byte 0.
                            if (requestedRange != null) {
                                restartedFromZero = true
                                initialResumedBytes = 0L
                            }
                            val fullAvailable = runCatching { storageSpaceProvider.availableBytes(modelsDir) }.getOrDefault(0L)
                            val fullRequired = artifact.expectedBytes + safetyMarginBytes
                            if (requestedRange != null && fullAvailable < fullRequired) {
                                return ModelDownloadResult.Failure(
                                    errorCode = ERROR_INSUFFICIENT_STORAGE,
                                    message = "Server does not support Range resume and storage is insufficient for a full restart.",
                                    partialBytesRetained = existingBytes,
                                    attempts = attempt
                                )
                            }
                            streamToFile(
                                input = response.inputStream,
                                file = tmpFile,
                                append = false,
                                initialBytes = 0L,
                                totalBytes = artifact.expectedBytes,
                                resumedFromBytes = 0L,
                                attempt = attempt,
                                onProgress = onProgress
                            )
                        }

                        416 -> {
                            tmpFile.delete()
                            restartedFromZero = true
                            initialResumedBytes = 0L
                            lastErrorCode = ERROR_HTTP_PREFIX + "416"
                            lastErrorMessage = "Server rejected Range header (HTTP 416); restarting from byte 0."
                            if (attempt < maxAttempts) {
                                if (retryDelayMs > 0L) delay(retryDelayMs)
                                continue
                            }
                            return ModelDownloadResult.Failure(lastErrorCode, lastErrorMessage, 0L, attempt)
                        }

                        else -> {
                            lastErrorCode = ERROR_HTTP_PREFIX + response.statusCode
                            lastErrorMessage = "HTTP ${response.statusCode} while downloading ${artifact.fileName}."
                            val retryable = response.statusCode == 429 || response.statusCode in 500..599
                            if (!retryable) {
                                return ModelDownloadResult.Failure(
                                    errorCode = lastErrorCode,
                                    message = lastErrorMessage,
                                    partialBytesRetained = if (tmpFile.exists()) tmpFile.length() else 0L,
                                    attempts = attempt
                                )
                            }
                        }
                    }
                }

                // Stream completed — verify length and SHA-256 before atomic promotion!
                val currentLen = if (tmpFile.exists()) tmpFile.length() else 0L
                if (currentLen == artifact.expectedBytes) {
                    return finalizeVerifiedTempFile(
                        tmpFile = tmpFile,
                        finalFile = finalFile,
                        artifact = artifact,
                        resumedFromBytes = if (restartedFromZero) 0L else initialResumedBytes,
                        attempts = attempt,
                        startMs = startMs
                    )
                } else if (currentLen > artifact.expectedBytes) {
                    tmpFile.delete()
                    return ModelDownloadResult.Failure(
                        errorCode = ERROR_SIZE_MISMATCH,
                        message = "Downloaded file exceeded expected size ($currentLen > ${artifact.expectedBytes}).",
                        partialBytesRetained = 0L,
                        attempts = attempt
                    )
                } else {
                    lastErrorCode = ERROR_INCOMPLETE_DOWNLOAD
                    lastErrorMessage = "Connection ended early at $currentLen / ${artifact.expectedBytes} bytes."
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (io: IOException) {
                lastErrorCode = ERROR_IO_INTERRUPTED
                lastErrorMessage = io.message?.takeIf { it.isNotBlank() }
                    ?: io::class.java.simpleName
            }

            if (attempt < maxAttempts && retryDelayMs > 0L) {
                delay(retryDelayMs * attempt)
            }
        }

        val retained = if (tmpFile.exists()) tmpFile.length() else 0L
        return ModelDownloadResult.Failure(
            errorCode = lastErrorCode,
            message = lastErrorMessage,
            partialBytesRetained = retained,
            attempts = attempt
        )
    }

    private suspend fun streamToFile(
        input: InputStream,
        file: File,
        append: Boolean,
        initialBytes: Long,
        totalBytes: Long,
        resumedFromBytes: Long,
        attempt: Int,
        onProgress: (DownloadProgress) -> Unit
    ) {
        var downloaded = initialBytes
        var lastPct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
        onProgress(DownloadProgress(downloaded, totalBytes, lastPct, resumedFromBytes, attempt))

        FileOutputStream(file, append).use { output ->
            val buf = ByteArray(bufferSize)
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buf)
                    if (read < 0) break
                    if (read == 0) continue
                    output.write(buf, 0, read)
                    downloaded += read
                    if (downloaded > totalBytes) {
                        output.flush()
                        throw IOException("Server sent more bytes than expected ($downloaded > $totalBytes).")
                    }
                    val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                    if (pct > lastPct || downloaded == totalBytes) {
                        lastPct = pct
                        onProgress(DownloadProgress(downloaded, totalBytes, pct, resumedFromBytes, attempt))
                    }
                }
            } finally {
                runCatching { output.flush() }
                runCatching { output.fd.sync() }
            }
        }
    }

    private fun finalizeVerifiedTempFile(
        tmpFile: File,
        finalFile: File,
        artifact: LocalModelArtifact,
        resumedFromBytes: Long,
        attempts: Int,
        startMs: Long
    ): ModelDownloadResult {
        if (tmpFile.length() != artifact.expectedBytes) {
            tmpFile.delete()
            return ModelDownloadResult.Failure(
                errorCode = ERROR_SIZE_MISMATCH,
                message = "Size mismatch: got ${tmpFile.length()}, expected ${artifact.expectedBytes}.",
                partialBytesRetained = 0L,
                attempts = attempts
            )
        }

        val actualSha = computeSha256(tmpFile)
        if (!actualSha.equals(artifact.expectedSha256, ignoreCase = true)) {
            tmpFile.delete()
            return ModelDownloadResult.Failure(
                errorCode = ERROR_CHECKSUM_MISMATCH,
                message = "SHA-256 verification failed: got ${actualSha.take(12)}..., expected ${artifact.expectedSha256.take(12)}....",
                partialBytesRetained = 0L,
                attempts = attempts
            )
        }

        if (finalFile.exists()) {
            finalFile.delete()
        }
        val renamed = tmpFile.renameTo(finalFile)
        if (!renamed) {
            try {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            } catch (e: IOException) {
                tmpFile.delete()
                return ModelDownloadResult.Failure(
                    errorCode = ERROR_ATOMIC_INSTALL_FAILED,
                    message = "Failed to install verified model file: ${e.message}",
                    partialBytesRetained = 0L,
                    attempts = attempts
                )
            }
        }

        return ModelDownloadResult.Success(
            file = finalFile,
            bytesTotal = artifact.expectedBytes,
            resumedFromBytes = resumedFromBytes,
            attempts = attempts,
            durationMs = (clockMs() - startMs).coerceAtLeast(0L)
        )
    }

    private fun validateContentRange(
        header: String?,
        expectedStart: Long,
        expectedTotal: Long
    ): String? {
        if (header.isNullOrBlank()) {
            return "Missing Content-Range header on HTTP 206 response."
        }
        val match = CONTENT_RANGE_REGEX.matchEntire(header.trim())
            ?: return "Malformed Content-Range header: '$header'."
        val start = match.groupValues[1].toLongOrNull()
            ?: return "Invalid Content-Range start: '$header'."
        val end = match.groupValues[2].toLongOrNull()
            ?: return "Invalid Content-Range end: '$header'."
        val total = match.groupValues[3].toLongOrNull()
            ?: return "Invalid Content-Range total: '$header'."

        return when {
            start != expectedStart -> "Content-Range start $start does not match requested offset $expectedStart."
            total != expectedTotal -> "Content-Range total $total does not match expected size $expectedTotal."
            end < start || end >= total -> "Content-Range bounds [$start-$end/$total] are invalid."
            else -> null
        }
    }

    fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(bufferSize)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 3
        const val DEFAULT_RETRY_DELAY_MS = 1_000L
        const val DEFAULT_SAFETY_MARGIN_BYTES = 32L * 1024L * 1024L

        const val ERROR_STORAGE_UNAVAILABLE = "STORAGE_UNAVAILABLE"
        const val ERROR_INSUFFICIENT_STORAGE = "INSUFFICIENT_STORAGE"
        const val ERROR_INVALID_CONTENT_RANGE = "INVALID_CONTENT_RANGE"
        const val ERROR_SIZE_MISMATCH = "SIZE_MISMATCH"
        const val ERROR_CHECKSUM_MISMATCH = "CHECKSUM_MISMATCH"
        const val ERROR_INCOMPLETE_DOWNLOAD = "INCOMPLETE_DOWNLOAD"
        const val ERROR_IO_INTERRUPTED = "IO_INTERRUPTED"
        const val ERROR_ATOMIC_INSTALL_FAILED = "ATOMIC_INSTALL_FAILED"
        const val ERROR_DOWNLOAD_FAILED = "DOWNLOAD_FAILED"
        const val ERROR_HTTP_PREFIX = "HTTP_"

        private val CONTENT_RANGE_REGEX = Regex("""^bytes\s+(\d+)-(\d+)/(\d+)$""", RegexOption.IGNORE_CASE)
    }
}
