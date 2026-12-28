package com.skyagent.local

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class LocalModelManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun makePayload(size: Int = 10_000): ByteArray =
        ByteArray(size) { i -> ((i * 31 + 7) and 0xFF).toByte() }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun artifactFor(payload: ByteArray, shaOverride: String? = null): LocalModelArtifact =
        LocalModelArtifact(
            id = "test-model",
            displayName = "Test Model",
            repository = "test/repo",
            revision = "rev1",
            fileName = "test-model.litertlm",
            downloadUrl = "https://example.com/test-model.litertlm",
            expectedBytes = payload.size.toLong(),
            expectedSha256 = shaOverride ?: sha256(payload),
            license = "Apache 2.0",
            maxNumTokens = 2048,
            maxOutputTokens = 256
        )

    private fun fakeResponse(
        statusCode: Int,
        bytes: ByteArray,
        contentRange: String? = null,
        failAfterBytes: Int? = null
    ): ModelDownloadResponse = object : ModelDownloadResponse {
        override val statusCode: Int = statusCode
        override val contentLength: Long = bytes.size.toLong()
        override val contentRange: String? = contentRange
        override val inputStream: InputStream = object : InputStream() {
            private var pos = 0
            override fun read(): Int {
                if (failAfterBytes != null && pos >= failAfterBytes) {
                    throw IOException("Simulated drop at $pos bytes")
                }
                if (pos >= bytes.size) return -1
                return bytes[pos++].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (failAfterBytes != null && pos >= failAfterBytes) {
                    throw IOException("Simulated drop at $pos bytes")
                }
                if (pos >= bytes.size) return -1
                val limit = if (failAfterBytes != null) minOf(bytes.size, failAfterBytes) else bytes.size
                val toRead = minOf(len, limit - pos)
                System.arraycopy(bytes, pos, b, off, toRead)
                pos += toRead
                return toRead
            }
        }

        override fun close() = Unit
    }

    // --- A. Download recovery tests ---

    @Test
    fun interruptionAt20PercentResumesViaRangeAndVerifiesSha256() = runTest {
        val payload = makePayload(10_000)
        val artifact = artifactFor(payload)
        val modelsDir = tempFolder.newFolder("models-20")
        val requestedRanges = mutableListOf<Long?>()
        var call = 0

        val transport = object : ModelDownloadTransport {
            override fun openGet(url: String, rangeStartInclusive: Long?): ModelDownloadResponse {
                requestedRanges.add(rangeStartInclusive)
                call++
                return if (call == 1) {
                    fakeResponse(200, payload, failAfterBytes = 2_000) // 20%
                } else {
                    val start = rangeStartInclusive!!.toInt()
                    fakeResponse(
                        206,
                        payload.copyOfRange(start, payload.size),
                        contentRange = "bytes $start-${payload.size - 1}/${payload.size}"
                    )
                }
            }
        }

        val downloader = ResumableModelDownloader(
            transport = transport,
            storageSpaceProvider = { 100_000_000L },
            retryDelayMs = 0L,
            safetyMarginBytes = 1024L,
            bufferSize = 512
        )

        val res = downloader.download(artifact, modelsDir)
        assertTrue("Expected Success, got $res", res is ModelDownloadResult.Success)
        val ok = res as ModelDownloadResult.Success
        assertEquals(listOf(null, 2_000L), requestedRanges)
        assertEquals(2, ok.attempts)
        assertArrayEquals(payload, ok.file.readBytes())
        assertFalse(downloader.tempFileFor(modelsDir, artifact).exists())
    }

    @Test
    fun interruptionAt70PercentResumesViaRangeAndVerifiesSha256() = runTest {
        val payload = makePayload(10_000)
        val artifact = artifactFor(payload)
        val modelsDir = tempFolder.newFolder("models-70")
        val requestedRanges = mutableListOf<Long?>()
        var call = 0

        val transport = object : ModelDownloadTransport {
            override fun openGet(url: String, rangeStartInclusive: Long?): ModelDownloadResponse {
                requestedRanges.add(rangeStartInclusive)
                call++
                return if (call == 1) {
                    fakeResponse(200, payload, failAfterBytes = 7_000) // 70%
                } else {
                    val start = rangeStartInclusive!!.toInt()
                    fakeResponse(
                        206,
                        payload.copyOfRange(start, payload.size),
                        contentRange = "bytes $start-${payload.size - 1}/${payload.size}"
                    )
                }
            }
        }

        val downloader = ResumableModelDownloader(
            transport = transport,
            storageSpaceProvider = { 100_000_000L },
            retryDelayMs = 0L,
            safetyMarginBytes = 1024L,
            bufferSize = 512
        )

        val res = downloader.download(artifact, modelsDir)
        assertTrue(res is ModelDownloadResult.Success)
        assertEquals(listOf(null, 7_000L), requestedRanges)
        assertArrayEquals(payload, (res as ModelDownloadResult.Success).file.readBytes())
    }

    @Test
    fun appRestartAfterPartialDownloadNeverMarksReadyAndResumesCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val payload = makePayload(10_000)
        val artifact = artifactFor(payload)
        val modelsDir = tempFolder.newFolder("models-restart")
        val cacheDir = tempFolder.newFolder("cache-restart")

        // Simulate app termination after 45% downloaded to .tmp.
        val tmp = modelsDir.resolve("${artifact.fileName}.tmp")
        tmp.writeBytes(payload.copyOfRange(0, 4_500))

        val requestedRanges = mutableListOf<Long?>()
        val transport = object : ModelDownloadTransport {
            override fun openGet(url: String, rangeStartInclusive: Long?): ModelDownloadResponse {
                requestedRanges.add(rangeStartInclusive)
                val start = rangeStartInclusive!!.toInt()
                return fakeResponse(
                    206,
                    payload.copyOfRange(start, payload.size),
                    contentRange = "bytes $start-${payload.size - 1}/${payload.size}"
                )
            }
        }

        val downloader = ResumableModelDownloader(
            transport = transport,
            storageSpaceProvider = { 100_000_000L },
            retryDelayMs = 0L,
            safetyMarginBytes = 1024L,
            bufferSize = 512
        )
        val manager = LocalModelManager(modelsDir, cacheDir, artifact, downloader, workerDispatcher = dispatcher)

        assertEquals(LocalModelState.MODEL_NOT_INSTALLED, manager.refreshAvailability())
        assertEquals(4_500L, manager.status.value.downloadedBytes)
        assertFalse(manager.isEngineReady)

        // Attempt to initialize Engine before download finishes must fail safely.
        assertTrue(manager.initializeEngine().isFailure)
        assertEquals(LocalModelState.MODEL_ERROR, manager.status.value.state)

        // Resume after restart completes cleanly.
        val dl = manager.downloadModel()
        assertTrue("Expected Success, got $dl", dl is ModelDownloadResult.Success)
        assertEquals(listOf(4_500L), requestedRanges)
        assertEquals(LocalModelState.MODEL_INSTALLED, manager.status.value.state)
        assertArrayEquals(payload, modelsDir.resolve(artifact.fileName).readBytes())
    }

    @Test
    fun serverWithoutRangeSupportRestartsFromZeroCleanly() = runTest {
        val payload = makePayload(10_000)
        val artifact = artifactFor(payload)
        val modelsDir = tempFolder.newFolder("models-noranges")
        modelsDir.resolve("${artifact.fileName}.tmp").writeBytes(payload.copyOfRange(0, 3_000))

        val requestedRanges = mutableListOf<Long?>()
        val transport = object : ModelDownloadTransport {
            override fun openGet(url: String, rangeStartInclusive: Long?): ModelDownloadResponse {
                requestedRanges.add(rangeStartInclusive)
                // Server ignores Range and replies 200 OK with full payload.
                return fakeResponse(200, payload)
            }
        }

        val downloader = ResumableModelDownloader(
            transport = transport,
            storageSpaceProvider = { 100_000_000L },
            retryDelayMs = 0L,
            safetyMarginBytes = 1024L,
            bufferSize = 512
        )

        val res = downloader.download(artifact, modelsDir)
        assertTrue("Expected Success, got $res", res is ModelDownloadResult.Success)
        assertEquals(listOf(3_000L), requestedRanges)
        assertEquals(0L, (res as ModelDownloadResult.Success).resumedFromBytes)
        assertArrayEquals(payload, res.file.readBytes())
    }

    @Test
    fun incorrectContentRangeFailsClosedAndRemovesUnsafeTempFile() = runTest {
        val payload = makePayload(10_000)
        val artifact = artifactFor(payload)
        val modelsDir = tempFolder.newFolder("models-badrange")
        val tmp = modelsDir.resolve("${artifact.fileName}.tmp")
        tmp.writeBytes(payload.copyOfRange(0, 2_000))

        val transport = object : ModelDownloadTransport {
            override fun openGet(url: String, rangeStartInclusive: Long?): ModelDownloadResponse =
                fakeResponse(
                    206,
                    payload.copyOfRange(1_000, payload.size),
                    contentRange = "bytes 1000-9999/10000" // wrong start offset!
                )
        }

        val downloader = ResumableModelDownloader(
            transport = transport,
            storageSpaceProvider = { 100_000_000L },
            retryDelayMs = 0L,
            safetyMarginBytes = 1024L
        )

        val res = downloader.download(artifact, modelsDir)
        assertTrue(res is ModelDownloadResult.Failure)
        assertEquals(ResumableModelDownloader.ERROR_INVALID_CONTENT_RANGE, (res as ModelDownloadResult.Failure).errorCode)
        assertFalse(tmp.exists())
        assertFalse(downloader.finalFileFor(modelsDir, artifact).exists())
    }

    @Test
    fun incorrectChecksumFailsClosedAndNeverPromotesTempFile() = runTest {
        val payload = makePayload(10_000)
        val badSha = "0".repeat(64)
        val artifact = artifactFor(payload, shaOverride = badSha)
        val modelsDir = tempFolder.newFolder("models-badsha")

        val transport = object : ModelDownloadTransport {
            override fun openGet(url: String, rangeStartInclusive: Long?): ModelDownloadResponse =
                fakeResponse(200, payload)
        }

        val downloader = ResumableModelDownloader(
            transport = transport,
            storageSpaceProvider = { 100_000_000L },
            retryDelayMs = 0L,
            safetyMarginBytes = 1024L
        )

        val res = downloader.download(artifact, modelsDir)
        assertTrue(res is ModelDownloadResult.Failure)
        assertEquals(ResumableModelDownloader.ERROR_CHECKSUM_MISMATCH, (res as ModelDownloadResult.Failure).errorCode)
        assertFalse(downloader.tempFileFor(modelsDir, artifact).exists())
        assertFalse(downloader.finalFileFor(modelsDir, artifact).exists())
    }

    @Test
    fun insufficientStorageRejectsBeforeNetworkCall() = runTest {
        val payload = makePayload(10_000)
        val artifact = artifactFor(payload)
        val modelsDir = tempFolder.newFolder("models-nospace")
        var networkCalled = false

        val transport = object : ModelDownloadTransport {
            override fun openGet(url: String, rangeStartInclusive: Long?): ModelDownloadResponse {
                networkCalled = true
                return fakeResponse(200, payload)
            }
        }

        val downloader = ResumableModelDownloader(
            transport = transport,
            storageSpaceProvider = { 5_000L }, // too small!
            retryDelayMs = 0L,
            safetyMarginBytes = 1_000L
        )

        val res = downloader.download(artifact, modelsDir)
        assertFalse(networkCalled)
        assertTrue(res is ModelDownloadResult.Failure)
        assertEquals(ResumableModelDownloader.ERROR_INSUFFICIENT_STORAGE, (res as ModelDownloadResult.Failure).errorCode)
    }

    @Test
    fun corruptPreExistingFinalFileIsRejectedAndRemovedOnRefresh() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val payload = makePayload(10_000)
        val artifact = artifactFor(payload)
        val modelsDir = tempFolder.newFolder("models-corrupt")
        val cacheDir = tempFolder.newFolder("cache-corrupt")
        val finalFile = modelsDir.resolve(artifact.fileName)
        finalFile.writeBytes(ByteArray(10_000) { 1 }) // same length, wrong content

        val manager = LocalModelManager(
            modelsDir, cacheDir, artifact,
            downloader = ResumableModelDownloader(safetyMarginBytes = 1024L),
            workerDispatcher = dispatcher
        )
        assertEquals(LocalModelState.MODEL_NOT_INSTALLED, manager.refreshAvailability())
        assertFalse(finalFile.exists())
        assertEquals(LocalModelManager.ERROR_INVALID_MODEL_FILE, manager.status.value.lastErrorCode)
    }

    // --- B. Engine & Conversation lifecycle tests ---

    private class FakeConversation(
        private val reply: String = """{"actionType":"DONE","summary":"Model ready"}""",
        private val blockDeferred: CompletableDeferred<Unit>? = null,
        private val onClose: () -> Unit = {}
    ) : LocalLlmConversation {
        override var isAlive: Boolean = true
        var cancelled: Boolean = false
        var closed: Boolean = false

        override fun generateStream(prompt: String): Flow<String> = flow {
            if (blockDeferred != null) {
                blockDeferred.await()
            }
            emit(reply)
        }

        override fun cancel() {
            cancelled = true
            blockDeferred?.cancel()
        }

        override fun close() {
            closed = true
            isAlive = false
            onClose()
        }
    }

    private class FakeEngine(
        private val initError: Throwable? = null,
        private val initDelayMs: Long = 0L,
        private val conversationFactory: () -> FakeConversation = { FakeConversation() }
    ) : LocalLlmEngine {
        override var isInitialized: Boolean = false
        var initCount: Int = 0
        var closeCount: Int = 0
        var conversationsCreated: Int = 0
        var conversationsClosed: Int = 0

        override fun initialize() {
            initCount++
            if (initDelayMs > 0L) Thread.sleep(initDelayMs)
            if (initError != null) throw initError
            isInitialized = true
        }

        override fun createConversation(systemInstruction: String, maxOutputTokens: Int): LocalLlmConversation {
            conversationsCreated++
            return conversationFactory().also { conv ->
                // track closure via wrapper
            }.let { inner ->
                object : LocalLlmConversation by inner {
                    override fun close() {
                        if (!inner.closed) {
                            inner.close()
                            conversationsClosed++
                        }
                    }
                }
            }
        }

        override fun close() {
            closeCount++
            isInitialized = false
        }
    }

    @Test
    fun duplicateConcurrentInitializationCreatesExactlyOneEngine() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val payload = makePayload(2_000)
        val artifact = artifactFor(payload)
        val modelsDir = tempFolder.newFolder("models-dupinit")
        val cacheDir = tempFolder.newFolder("cache-dupinit")
        modelsDir.resolve(artifact.fileName).writeBytes(payload)

        val createdCount = AtomicInteger(0)
        val engines = mutableListOf<FakeEngine>()
        val factory = LocalLlmEngineFactory { _, _, _ ->
            createdCount.incrementAndGet()
            FakeEngine().also { engines.add(it) }
        }

        val manager = LocalModelManager(
            modelsDir, cacheDir, artifact,
            downloader = ResumableModelDownloader(safetyMarginBytes = 1024L),
            engineFactory = factory,
            workerDispatcher = dispatcher
        )

        val results = listOf(
            async { manager.initializeEngine() },
            async { manager.initializeEngine() },
            async { manager.initializeEngine() }
        ).awaitAll()

        assertTrue(results.all { it.isSuccess })
        assertEquals(1, createdCount.get())
        assertEquals(1, engines.first().initCount)
        assertEquals(LocalModelState.MODEL_READY, manager.status.value.state)
    }

    @Test
    fun engineInitFailureClosesPartialEngineAndTransitionsToModelError() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val payload = makePayload(2_000)
        val artifact = artifactFor(payload)
        val modelsDir = tempFolder.newFolder("models-initfail")
        val cacheDir = tempFolder.newFolder("cache-initfail")
        modelsDir.resolve(artifact.fileName).writeBytes(payload)

        lateinit var failedEngine: FakeEngine
        val factory = LocalLlmEngineFactory { _, _, _ ->
            FakeEngine(initError = IllegalStateException("Native OOM")).also { failedEngine = it }
        }
        val manager = LocalModelManager(
            modelsDir, cacheDir, artifact,
            downloader = ResumableModelDownloader(safetyMarginBytes = 1024L),
            engineFactory = factory,
            workerDispatcher = dispatcher
        )

        val res = manager.initializeEngine()
        assertTrue(res.isFailure)
        assertEquals(1, failedEngine.closeCount)
        assertEquals(LocalModelState.MODEL_ERROR, manager.status.value.state)
        assertEquals(LocalModelManager.ERROR_INIT_FAILED, manager.status.value.lastErrorCode)
        assertFalse(manager.isEngineReady)
    }

    @Test
    fun cancellationDuringGenerationClosesConversationAndKeepsEngineReady() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val payload = makePayload(2_000)
        val artifact = artifactFor(payload)
        val modelsDir = tempFolder.newFolder("models-cancel")
        val cacheDir = tempFolder.newFolder("cache-cancel")
        modelsDir.resolve(artifact.fileName).writeBytes(payload)

        val gate = CompletableDeferred<Unit>()
        lateinit var fakeConv: FakeConversation
        lateinit var fakeEngine: FakeEngine
        val factory = LocalLlmEngineFactory { _, _, _ ->
            FakeEngine(conversationFactory = { FakeConversation(blockDeferred = gate).also { fakeConv = it } })
                .also { fakeEngine = it }
        }
        val manager = LocalModelManager(
            modelsDir, cacheDir, artifact,
            downloader = ResumableModelDownloader(safetyMarginBytes = 1024L),
            engineFactory = factory,
            workerDispatcher = dispatcher
        )

        assertTrue(manager.initializeEngine().isSuccess)
        val job = async { manager.generateSingleTurn("test") }
        runCurrent()
        assertTrue(manager.status.value.isGenerating)

        manager.cancelGeneration()
        val result = job.await()
        assertEquals(LocalGenerationResult.Cancelled, result)
        assertTrue(fakeConv.cancelled)
        assertTrue(fakeConv.closed)
        assertFalse(manager.status.value.isGenerating)
        assertTrue(manager.isEngineReady)
        assertEquals(0, fakeEngine.closeCount)
    }

    @Test
    fun repeatedLoadInferCloseReloadCyclesCloseEveryEngineAndConversation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val payload = makePayload(2_000)
        val artifact = artifactFor(payload)
        val modelsDir = tempFolder.newFolder("models-cycles")
        val cacheDir = tempFolder.newFolder("cache-cycles")
        modelsDir.resolve(artifact.fileName).writeBytes(payload)

        val createdEngines = mutableListOf<FakeEngine>()
        val factory = LocalLlmEngineFactory { _, _, _ ->
            FakeEngine().also { createdEngines.add(it) }
        }
        val manager = LocalModelManager(
            modelsDir, cacheDir, artifact,
            downloader = ResumableModelDownloader(safetyMarginBytes = 1024L),
            engineFactory = factory,
            workerDispatcher = dispatcher
        )

        repeat(4) {
            assertTrue(manager.initializeEngine().isSuccess)
            assertEquals(LocalModelState.MODEL_READY, manager.status.value.state)
            val r1 = manager.generateSingleTurn("p1")
            val r2 = manager.generateSingleTurn("p2")
            assertTrue(r1 is LocalGenerationResult.Success)
            assertTrue(r2 is LocalGenerationResult.Success)
            manager.unloadEngine()
            assertEquals(LocalModelState.MODEL_INSTALLED, manager.status.value.state)
            assertFalse(manager.isEngineReady)
        }

        assertEquals(4, createdEngines.size)
        createdEngines.forEach { e ->
            assertEquals(1, e.closeCount)
            assertEquals(2, e.conversationsCreated)
            assertEquals(2, e.conversationsClosed)
        }
    }

    @Test
    fun lowMemoryHandlerUnloadsEngineAndReturnsToInstalledState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val payload = makePayload(2_000)
        val artifact = artifactFor(payload)
        val modelsDir = tempFolder.newFolder("models-lowmem")
        val cacheDir = tempFolder.newFolder("cache-lowmem")
        modelsDir.resolve(artifact.fileName).writeBytes(payload)

        lateinit var createdEngine: FakeEngine
        val manager = LocalModelManager(
            modelsDir, cacheDir, artifact,
            downloader = ResumableModelDownloader(safetyMarginBytes = 1024L),
            engineFactory = LocalLlmEngineFactory { _, _, _ -> FakeEngine().also { createdEngine = it } },
            workerDispatcher = dispatcher
        )

        assertTrue(manager.initializeEngine().isSuccess)
        manager.handleLowMemory("TRIM_MEMORY_RUNNING_CRITICAL")
        assertEquals(1, createdEngine.closeCount)
        assertEquals(LocalModelState.MODEL_INSTALLED, manager.status.value.state)
        assertNull(manager.status.value.lastErrorCode)
    }
}
