package com.skyagent.local

import android.content.Context
import android.os.Debug
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Debug-only Stage 3 proof-of-concept runner for LiteRT-LM 0.19.1 on SM-E556B.
 *
 * Strictly isolated from AgentCoordinator, AgentExecutionLoop, and release builds.
 * Validates artifact download, SHA-256 verification, atomic installation, CPU Engine
 * initialization, Flow streaming inference via `sendMessageAsync`, warm reuse,
 * cancellation, memory footprint, and deterministic resource release.
 */
object LiteRtPocRunner {

    const val TAG = "NovaLiteRtPoc"
    private const val POC_PROMPT = "Return a JSON object with actionType DONE and summary Model ready."
    private const val POC_SYSTEM_INSTRUCTION =
        "You are a concise Android automation planner. Respond ONLY with a single JSON object and no extra prose."
    private const val MAX_NUM_TOKENS = 2048
    private const val MAX_OUTPUT_TOKENS = 256

    enum class ArtifactCandidate(
        val id: String,
        val displayName: String,
        val fileName: String,
        val downloadUrl: String,
        val expectedBytes: Long,
        val expectedSha256: String
    ) {
        MAIN_2026_10_31(
            id = "main",
            displayName = "Qwen3-0.6B wi4b32 (main)",
            fileName = "qwen3-0.6b-wi4b32-main.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
            expectedBytes = 343_490_560L,
            expectedSha256 = "bf1aba9ce8d963124407353c6aa4cbf72eba78db21ae133de983eac672ce83e0"
        ),
        PINNED_E6BB3E4A(
            id = "e6bb3e4a",
            displayName = "Qwen3-0.6B wi4b32 (e6bb3e4a)",
            fileName = "qwen3-0.6b-wi4b32-e6bb3e4a.litertlm",
            downloadUrl = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/e6bb3e4a1eb3f663153f0c1c12b735d64be657a7/Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm",
            expectedBytes = 344_671_744L,
            expectedSha256 = "03e7da1eb1108b50dffaa9bb52cc7bcbad2eb0c66ca990267f480c1e545d2856"
        )
    }

    data class PocStatus(
        val isRunning: Boolean = false,
        val activeVariant: String? = null,
        val phase: String = "IDLE",
        val detail: String = "Ready for Stage 3 POC."
    )

    private val _status = MutableStateFlow(PocStatus())
    val status: StateFlow<PocStatus> = _status.asStateFlow()

    @Volatile
    private var activeConversation: Conversation? = null

    fun modelsDir(context: Context): File = File(context.filesDir, "models").apply { mkdirs() }

    suspend fun runFullPoc(context: Context, candidate: ArtifactCandidate): String =
        withContext(Dispatchers.IO) {
            val report = StringBuilder()
            fun logLine(msg: String) {
                Log.i(TAG, "[${candidate.id}] $msg")
                report.appendLine(msg)
            }

            _status.value = PocStatus(true, candidate.id, "STARTING", "Starting ${candidate.displayName}...")
            var engine: Engine? = null
            try {
                val baselineMem = readMemoryMb()
                logLine("=== Stage 3 POC: ${candidate.displayName} ===")
                logLine("Baseline PSS=${baselineMem.first}MB RSS=${baselineMem.second}MB")

                val modelFile = File(modelsDir(context), candidate.fileName)
                if (!isValidFile(modelFile, candidate)) {
                    _status.value = PocStatus(true, candidate.id, "DOWNLOADING", "Downloading ${candidate.fileName}...")
                    val dlStart = System.currentTimeMillis()
                    downloadWithAtomicRename(candidate, modelFile) { pct ->
                        _status.value = PocStatus(true, candidate.id, "DOWNLOADING", "Downloading ${candidate.id}: $pct%")
                    }
                    val dlMs = System.currentTimeMillis() - dlStart
                    logLine("Download complete: ${modelFile.length()} bytes in ${dlMs}ms (SHA-256 verified)")
                } else {
                    logLine("Using existing verified model file: ${modelFile.absolutePath} (${modelFile.length()} bytes)")
                }

                // 1. Cold Engine initialization on background dispatcher.
                _status.value = PocStatus(true, candidate.id, "INITIALIZING", "Initializing CPU Engine (maxNumTokens=$MAX_NUM_TOKENS)...")
                val engineConfig = EngineConfig(
                    modelPath = modelFile.absolutePath,
                    backend = Backend.CPU(),
                    maxNumTokens = MAX_NUM_TOKENS,
                    cacheDir = context.cacheDir.absolutePath
                )
                val initStart = System.currentTimeMillis()
                engine = Engine(engineConfig)
                engine.initialize()
                val coldInitMs = System.currentTimeMillis() - initStart
                val afterInitMem = readMemoryMb()
                logLine("Cold Engine init: ${coldInitMs}ms | After init PSS=${afterInitMem.first}MB RSS=${afterInitMem.second}MB")

                // 2. First inference (cold conversation, reusing initialized Engine).
                _status.value = PocStatus(true, candidate.id, "INFER_COLD", "Running cold inference #1...")
                val run1 = runSingleInference(engine, "Run#1")
                val afterRun1Mem = readMemoryMb()
                logLine(
                    "Run#1: wall=${run1.wallMs}ms ttft=${run1.ttftMs}ms " +
                        "benchTtft=${run1.benchTtftSec}s prefillTok=${run1.prefillTokens} (${run1.prefillTps} t/s) " +
                        "decodeTok=${run1.decodeTokens} (${run1.decodeTps} t/s) " +
                        "PSS=${afterRun1Mem.first}MB RSS=${afterRun1Mem.second}MB"
                )
                logLine("Run#1 output: ${run1.output}")
                val verified = run1.output.contains("actionType") &&
                    run1.output.contains("DONE", ignoreCase = true) &&
                    run1.output.contains("Model ready", ignoreCase = true)
                logLine("Run#1 structured content check: ${if (verified) "PASS" else "FAIL"}")

                // 3. Second inference (warm Engine reuse, fresh Conversation).
                _status.value = PocStatus(true, candidate.id, "INFER_WARM", "Running warm inference #2 (Engine reused)...")
                val run2 = runSingleInference(engine, "Run#2")
                val afterRun2Mem = readMemoryMb()
                logLine(
                    "Run#2 (warm): wall=${run2.wallMs}ms ttft=${run2.ttftMs}ms " +
                        "benchTtft=${run2.benchTtftSec}s prefillTok=${run2.prefillTokens} (${run2.prefillTps} t/s) " +
                        "decodeTok=${run2.decodeTokens} (${run2.decodeTps} t/s) " +
                        "PSS=${afterRun2Mem.first}MB RSS=${afterRun2Mem.second}MB"
                )
                logLine("Run#2 output: ${run2.output}")

                // 4. Third inference: cancellation verification.
                _status.value = PocStatus(true, candidate.id, "CANCEL_TEST", "Testing inference cancellation...")
                val cancelResult = testCancellation(engine)
                logLine("Cancellation test: $cancelResult")

                val summary = "DONE ${candidate.id}: init=${coldInitMs}ms, run1=${run1.wallMs}ms, run2=${run2.wallMs}ms, check=${if (verified) "PASS" else "FAIL"}"
                _status.value = PocStatus(false, candidate.id, "DONE", summary)
                logLine("=== Completed: $summary ===")
            } catch (ce: CancellationException) {
                logLine("POC cancelled.")
                _status.value = PocStatus(false, candidate.id, "CANCELLED", "POC cancelled.")
                throw ce
            } catch (t: Throwable) {
                val msg = "${t::class.java.simpleName}: ${t.message}"
                Log.e(TAG, "[${candidate.id}] POC FAILED: $msg", t)
                report.appendLine("FAILED: $msg")
                _status.value = PocStatus(false, candidate.id, "ERROR", "FAILED: $msg")
            } finally {
                runCatching { activeConversation?.close() }
                activeConversation = null
                runCatching { engine?.close() }
                val afterCloseMem = readMemoryMb()
                logLine("Closed Conversation & Engine | Post-close PSS=${afterCloseMem.first}MB RSS=${afterCloseMem.second}MB")
            }
            report.toString()
        }

    private data class InferenceMetrics(
        val output: String,
        val wallMs: Long,
        val ttftMs: Long,
        val benchTtftSec: String,
        val prefillTokens: Int,
        val decodeTokens: Int,
        val prefillTps: String,
        val decodeTps: String
    )

    @OptIn(ExperimentalApi::class)
    private suspend fun runSingleInference(engine: Engine, label: String): InferenceMetrics {
        val convConfig = ConversationConfig(
            systemInstruction = Contents.of(POC_SYSTEM_INSTRUCTION),
            samplerConfig = SamplerConfig(topK = 10, topP = 0.9, temperature = 0.0, seed = 42),
            automaticToolCalling = false,
            extraContext = mapOf("enable_thinking" to false),
            prefillPrefaceOnInit = false,
            maxOutputToken = MAX_OUTPUT_TOKENS,
            thinkingConfig = ThinkingConfig(enableThinking = false)
        )
        val conversation = engine.createConversation(convConfig)
        activeConversation = conversation
        val sb = StringBuilder()
        val start = System.currentTimeMillis()
        var firstTokenMs = -1L
        return try {
            withTimeout(120_000L) {
                conversation.sendMessageAsync(
                    POC_PROMPT,
                    extraContext = mapOf("enable_thinking" to false),
                    thinkingConfig = ThinkingConfig(enableThinking = false)
                ).collect { msg ->
                    if (firstTokenMs < 0L) {
                        firstTokenMs = System.currentTimeMillis() - start
                    }
                    sb.append(msg.toString())
                }
            }
            val wall = System.currentTimeMillis() - start
            val bench = runCatching { conversation.getBenchmarkInfo() }.getOrNull()
            InferenceMetrics(
                output = sb.toString().trim(),
                wallMs = wall,
                ttftMs = firstTokenMs,
                benchTtftSec = bench?.timeToFirstTokenInSecond?.let { "%.3f".format(it) } ?: "-",
                prefillTokens = bench?.lastPrefillTokenCount ?: -1,
                decodeTokens = bench?.lastDecodeTokenCount ?: -1,
                prefillTps = bench?.lastPrefillTokensPerSecond?.let { "%.2f".format(it) } ?: "-",
                decodeTps = bench?.lastDecodeTokensPerSecond?.let { "%.2f".format(it) } ?: "-"
            )
        } catch (t: Throwable) {
            Log.e(TAG, "$label failed: ${t::class.java.simpleName}: ${t.message}")
            throw t
        } finally {
            runCatching { conversation.close() }
            if (activeConversation === conversation) {
                activeConversation = null
            }
        }
    }

    private suspend fun testCancellation(engine: Engine): String {
        val convConfig = ConversationConfig(
            systemInstruction = Contents.of("Write a detailed multi-paragraph essay."),
            samplerConfig = SamplerConfig(topK = 20, topP = 0.9, temperature = 0.2, seed = 7),
            automaticToolCalling = false,
            extraContext = mapOf("enable_thinking" to false),
            prefillPrefaceOnInit = false,
            maxOutputToken = 200,
            thinkingConfig = ThinkingConfig(enableThinking = false)
        )
        val conversation = engine.createConversation(convConfig)
        activeConversation = conversation
        val start = System.currentTimeMillis()
        var job: Job? = null
        var cancelledCleanly = false
        return try {
            kotlinx.coroutines.coroutineScope {
                job = launch(Dispatchers.IO) {
                    conversation.sendMessageAsync(
                        "Explain the history of mobile operating systems in great detail.",
                        extraContext = mapOf("enable_thinking" to false),
                        thinkingConfig = ThinkingConfig(enableThinking = false)
                    ).collect { /* discard */ }
                }
                delay(300L)
                runCatching { conversation.cancelProcess() }
                job.cancel()
                job.join()
                cancelledCleanly = true
            }
            val elapsed = System.currentTimeMillis() - start
            "PASS (cancelled cleanly in ${elapsed}ms, isAlive=${conversation.isAlive})"
        } catch (_: CancellationException) {
            "PASS (coroutine cancelled)"
        } catch (t: Throwable) {
            "FAIL (${t::class.java.simpleName}: ${t.message})"
        } finally {
            runCatching { conversation.close() }
            if (activeConversation === conversation) {
                activeConversation = null
            }
        }
    }

    private fun downloadWithAtomicRename(
        candidate: ArtifactCandidate,
        dest: File,
        onProgress: (Int) -> Unit
    ) {
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        if (tmp.exists()) tmp.delete()
        val conn = (URL(candidate.downloadUrl).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 60_000
            requestMethod = "GET"
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code downloading ${candidate.fileName}")
            }
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: candidate.expectedBytes
            val md = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        md.update(buffer, 0, read)
                        downloaded += read
                        val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                        if (pct >= lastPct + 5) {
                            lastPct = pct
                            onProgress(pct)
                        }
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            if (downloaded != candidate.expectedBytes) {
                tmp.delete()
                throw IllegalStateException("Size mismatch: got $downloaded, expected ${candidate.expectedBytes}")
            }
            val actualSha = md.digest().joinToString("") { "%02x".format(it) }
            if (!actualSha.equals(candidate.expectedSha256, ignoreCase = true)) {
                tmp.delete()
                throw IllegalStateException("SHA-256 mismatch: got $actualSha, expected ${candidate.expectedSha256}")
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun isValidFile(file: File, candidate: ArtifactCandidate): Boolean {
        if (!file.exists() || file.length() != candidate.expectedBytes) return false
        return computeSha256(file).equals(candidate.expectedSha256, ignoreCase = true)
    }

    private fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun readMemoryMb(): Pair<Int, Int> {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        val pssMb = info.totalPss / 1024
        val vmRssMb = runCatching {
            File("/proc/self/status").readLines()
                .firstOrNull { it.startsWith("VmRSS:") }
                ?.replace(Regex("[^0-9]"), "")
                ?.toIntOrNull()
                ?.div(1024)
        }.getOrNull() ?: -1
        return pssMb to vmRssMb
    }
}
