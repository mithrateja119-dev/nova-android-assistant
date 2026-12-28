package com.skyagent.local

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Debug
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Process-scoped holder for Stage 4's [LocalModelManager].
 *
 * Ensures:
 * - Activity recreation (rotation, configuration change) NEVER unloads the Engine.
 * - Low-memory OS callbacks safely cancel active generation and release the Engine.
 * - Zero dependency on Activity instances.
 */
object LocalModelRuntimeHost {

    const val TAG = "NovaLocalModel"

    private val lock = Any()
    private val hostScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var managerInstance: LocalModelManager? = null

    @Volatile
    private var callbacksRegistered = false

    fun getManager(context: Context): LocalModelManager {
        managerInstance?.let { return it }
        return synchronized(lock) {
            managerInstance?.let { return@synchronized it }
            val appCtx = context.applicationContext
            val modelsDir = File(appCtx.filesDir, "models")
            val cacheDir = File(appCtx.cacheDir, "litert_cache")
            val manager = LocalModelManager(
                modelsDir = modelsDir,
                cacheDir = cacheDir,
                artifact = LocalModelArtifact.QWEN3_0_6B_E6BB3E4A,
                logger = { msg -> Log.i(TAG, msg) }
            )
            managerInstance = manager
            registerLowMemoryCallbacks(appCtx, manager)
            hostScope.launch { manager.refreshAvailability() }
            manager
        }
    }

    private fun registerLowMemoryCallbacks(appCtx: Context, manager: LocalModelManager) {
        if (callbacksRegistered) return
        callbacksRegistered = true
        appCtx.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            @Deprecated("Required for API < 34 low-memory callback compatibility")
            override fun onLowMemory() {
                hostScope.launch {
                    manager.handleLowMemory("onLowMemory")
                }
            }

            @Suppress("DEPRECATION")
            override fun onTrimMemory(level: Int) {
                if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                    level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
                ) {
                    hostScope.launch {
                        manager.handleLowMemory("onTrimMemory($level)")
                    }
                }
            }
        })
    }

    /**
     * Runs [cycles] repeated cold-init -> single inference -> unload cycles on `SM-E556B`
     * to verify memory stability and check for progressive growth after `Engine.close()`.
     */
    suspend fun runMemoryCycleBenchmark(context: Context, cycles: Int = 4): String {
        val manager = getManager(context)
        val sb = StringBuilder()
        fun log(msg: String) {
            Log.i(TAG, "[CycleBench] $msg")
            sb.appendLine(msg)
        }

        val state = manager.refreshAvailability()
        if (state != LocalModelState.MODEL_INSTALLED && state != LocalModelState.MODEL_READY) {
            val msg = "ABORT: Model not installed (state=$state)"
            log(msg)
            return msg
        }

        // Start from unloaded baseline if currently ready.
        if (manager.isEngineReady) {
            manager.unloadEngine()
        }

        val prompt = "Return a JSON object with actionType DONE and summary Model ready."
        val baseMem = readMemSnapshot()
        log("START cycles=$cycles | baseline $baseMem")

        for (i in 1..cycles) {
            val initRes = manager.initializeEngine()
            if (initRes.isFailure) {
                val msg = "Cycle $i init FAILED: ${initRes.exceptionOrNull()?.message}"
                log(msg)
                return sb.toString()
            }
            val initMs = initRes.getOrThrow()
            val afterInitMem = readMemSnapshot()

            val genRes = manager.generateSingleTurn(prompt)
            val afterGenMem = readMemSnapshot()
            val genSummary = when (genRes) {
                is LocalGenerationResult.Success -> "OK wall=${genRes.wallMs}ms ttft=${genRes.ttftMs}ms out=${genRes.text}"
                is LocalGenerationResult.Failure -> "FAIL [${genRes.errorCode}] ${genRes.message}"
                LocalGenerationResult.Cancelled -> "CANCELLED"
            }

            // Second warm turn reusing the SAME Engine inside this cycle.
            val gen2Res = manager.generateSingleTurn(prompt)
            val afterGen2Mem = readMemSnapshot()
            val gen2Summary = when (gen2Res) {
                is LocalGenerationResult.Success -> "OK wall=${gen2Res.wallMs}ms ttft=${gen2Res.ttftMs}ms"
                is LocalGenerationResult.Failure -> "FAIL [${gen2Res.errorCode}]"
                LocalGenerationResult.Cancelled -> "CANCELLED"
            }

            manager.unloadEngine()
            System.gc()
            val afterCloseMem = readMemSnapshot()

            log("CYCLE $i/$cycles: init=${initMs}ms | afterInit[$afterInitMem] | run1($genSummary) [$afterGenMem] | run2($gen2Summary) [$afterGen2Mem] | afterClose[$afterCloseMem]")
        }
        val finalMem = readMemSnapshot()
        log("DONE cycles=$cycles | final $finalMem")
        return sb.toString()
    }

    private fun readMemSnapshot(): String {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        val pssMb = info.totalPss / 1024
        val nativePssMb = info.nativePss / 1024
        val nativeHeapAllocMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
        val statusLines = runCatching { File("/proc/self/status").readLines() }.getOrDefault(emptyList())
        val vmRssMb = statusLines.firstOrNull { it.startsWith("VmRSS:") }
            ?.replace(Regex("[^0-9]"), "")?.toIntOrNull()?.div(1024) ?: -1
        val vmHwmMb = statusLines.firstOrNull { it.startsWith("VmHWM:") }
            ?.replace(Regex("[^0-9]"), "")?.toIntOrNull()?.div(1024) ?: -1
        return "PSS=${pssMb}MB natPSS=${nativePssMb}MB natAlloc=${nativeHeapAllocMb}MB RSS=${vmRssMb}MB HWM=${vmHwmMb}MB"
    }
}
