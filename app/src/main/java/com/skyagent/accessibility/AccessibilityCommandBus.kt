package com.skyagent.accessibility

import android.util.Log
import com.skyagent.agent.ActionResult
import com.skyagent.agent.AgentAction
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Contract implemented by SkyAccessibilityService so the bus stays completely decoupled
 * from Android AccessibilityNodeInfo and debug-only runner classes.
 */
interface ServiceCommandHandler {
    suspend fun captureFreshSnapshot(): ScreenState?
    suspend fun captureRawTree(): Pair<String, RawUiNode>? = null
    suspend fun executeAction(action: AgentAction): ActionResult
}

/**
 * Observable status published to the UI harness (contains no Activity or node references).
 */
data class BusExecutionStatus(
    val serviceConnected: Boolean = false,
    val isRunning: Boolean = false,
    val activePackage: String? = null,
    val currentScenario: String = "Idle",
    val currentAction: String = "-",
    val currentSnapshotId: String = "-",
    val lastResult: String = "-",
    val lastError: String? = null,
    val actionCount: Int = 0,
    val logs: List<String> = emptyList()
)

/**
 * Process-local communication bus between SkyAccessibilityService and callers
 * (such as the debug-only AccessibilityScriptRunner).
 *
 * Guarantees:
 * - No Activity references retained.
 * - No AccessibilityNodeInfo objects transferred.
 * - Safe handling when the accessibility service is disabled.
 */
object AccessibilityCommandBus {

    private const val MAX_LOG_LINES = 200
    const val LOG_TAG = "NovaA11y"

    private val runCounter = AtomicInteger(0)

    @Volatile
    private var currentRunId: String = "idle"

    @Volatile
    private var handler: ServiceCommandHandler? = null

    private val observedAppTracker = ObservedAppTracker()

    private val _serviceConnected = MutableStateFlow(false)
    val serviceConnected: StateFlow<Boolean> = _serviceConnected.asStateFlow()

    private val _activePackage = MutableStateFlow<String?>(null)
    val activePackage: StateFlow<String?> = _activePackage.asStateFlow()

    private val _observedExternalApp = MutableStateFlow<ObservedAppContext?>(null)
    val observedExternalApp: StateFlow<ObservedAppContext?> = _observedExternalApp.asStateFlow()

    private val _latestSnapshot = MutableStateFlow<ScreenState?>(null)
    val latestSnapshot: StateFlow<ScreenState?> = _latestSnapshot.asStateFlow()

    private val _status = MutableStateFlow(BusExecutionStatus())
    val status: StateFlow<BusExecutionStatus> = _status.asStateFlow()

    private val _cancelRequested = MutableStateFlow(false)
    val cancelRequested: StateFlow<Boolean> = _cancelRequested.asStateFlow()

    private val _eventSignal = MutableSharedFlow<Long>(extraBufferCapacity = 32)
    val eventSignal: SharedFlow<Long> = _eventSignal.asSharedFlow()

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun attachService(commandHandler: ServiceCommandHandler) {
        handler = commandHandler
        _serviceConnected.value = true
        _status.update { it.copy(serviceConnected = true, lastError = null) }
        log("Accessibility service connected.")
    }

    fun detachService() {
        handler = null
        observedAppTracker.clear()
        _serviceConnected.value = false
        _activePackage.value = null
        _observedExternalApp.value = null
        _status.update { it.copy(serviceConnected = false) }
        log("Accessibility service disconnected.")
    }

    fun onForegroundPackageChanged(
        packageName: String?,
        source: String = "WINDOW_STATE_CHANGED",
        timestampMs: Long = System.currentTimeMillis(),
        className: String? = null
    ): Boolean {
        _activePackage.value = packageName
        _status.update { it.copy(activePackage = packageName) }
        val changed = observedAppTracker.onPackageObserved(
            packageName = packageName,
            source = source,
            timestampMs = timestampMs,
            className = className
        )
        _observedExternalApp.value = observedAppTracker.observedExternalApp
        return changed
    }

    fun publishSnapshot(snapshot: ScreenState) {
        _latestSnapshot.value = snapshot
        if (snapshot.packageName.isNotBlank()) {
            observedAppTracker.onPackageObserved(
                packageName = snapshot.packageName,
                source = "SNAPSHOT",
                timestampMs = snapshot.timestampMs
            )
            _observedExternalApp.value = observedAppTracker.observedExternalApp
        }
        _status.update {
            it.copy(
                currentSnapshotId = snapshot.snapshotId,
                activePackage = snapshot.packageName.ifBlank { it.activePackage }
            )
        }
    }

    fun emitUiEvent(timestampMs: Long = System.currentTimeMillis()) {
        _eventSignal.tryEmit(timestampMs)
    }

    fun isServiceAvailable(): Boolean = handler != null && _serviceConnected.value

    suspend fun captureSnapshot(): ScreenState? {
        val activeHandler = handler ?: run {
            logWarn("captureSnapshot skipped: service not connected.")
            return null
        }
        if (_cancelRequested.value) {
            logWarn("captureSnapshot skipped: cancellation requested.")
            return null
        }
        val snapshot = activeHandler.captureFreshSnapshot()
        if (snapshot != null) {
            publishSnapshot(snapshot)
        }
        return snapshot
    }

    /**
     * Read-only unpruned accessibility tree capture for local structural readers
     * (e.g., H5.1 Phone Recents). Never retained and never sent to any cloud provider.
     */
    suspend fun captureRawTree(): Pair<String, RawUiNode>? {
        val activeHandler = handler ?: run {
            logWarn("captureRawTree skipped: service not connected.")
            return null
        }
        if (_cancelRequested.value) {
            logWarn("captureRawTree skipped: cancellation requested.")
            return null
        }
        return activeHandler.captureRawTree()
    }

    suspend fun executeAction(action: AgentAction): ActionResult {
        val actionDesc = describeActionSafely(action)
        val activeHandler = handler ?: return ActionResult.Failure(
            errorCode = ERROR_SERVICE_NOT_CONNECTED,
            message = "Nova Accessibility Service is not enabled. Enable it manually in Android Settings.",
            actionName = action.actionName
        ).also {
            logError("executeAction rejected [$actionDesc]: ${it.errorCode} - ${it.message}")
        }

        if (_cancelRequested.value) {
            return ActionResult.Failure(
                errorCode = ERROR_CANCELLED,
                message = "Execution cancelled by user.",
                actionName = action.actionName
            ).also {
                logWarn("executeAction aborted [$actionDesc]: ${it.errorCode} - ${it.message}")
            }
        }

        log("dispatch [$actionDesc]")
        _status.update { it.copy(currentAction = action.actionName) }
        val result = activeHandler.executeAction(action)
        when (result) {
            is ActionResult.Success -> _status.update {
                it.copy(lastResult = "SUCCESS: ${result.message}", lastError = null)
            }
            is ActionResult.Failure -> {
                logError("result [$actionDesc]: FAILURE [${result.errorCode}] ${result.message}")
                _status.update {
                    it.copy(lastResult = "FAILURE (${result.errorCode})", lastError = result.message)
                }
            }
            is ActionResult.NeedsConfirmation -> {
                logWarn("result [$actionDesc]: NEEDS_CONFIRMATION ${result.reason}")
                _status.update {
                    it.copy(lastResult = "NEEDS CONFIRMATION", lastError = result.reason)
                }
            }
        }
        return result
    }

    fun requestCancel() {
        _cancelRequested.value = true
        _status.update { it.copy(lastResult = "STOP REQUESTED") }
        logWarn("Stop requested by user (scenario=${_status.value.currentScenario}).")
    }

    fun resetCancel() {
        _cancelRequested.value = false
    }

    fun beginScenario(name: String) {
        val runId = "run-${runCounter.incrementAndGet()}"
        currentRunId = runId
        _cancelRequested.value = false
        _status.update {
            it.copy(
                isRunning = true,
                currentScenario = name,
                currentAction = "Starting",
                lastResult = "Running...",
                lastError = null,
                actionCount = 0
            )
        }
        log("=== Scenario started: $name ===")
    }

    fun recordActionCount(count: Int) {
        _status.update { it.copy(actionCount = count) }
    }

    fun endScenario(result: String, error: String? = null) {
        _status.update {
            it.copy(
                isRunning = false,
                currentAction = "-",
                lastResult = result,
                lastError = error
            )
        }
        val summary = "=== Scenario finished: $result${if (error != null) " ($error)" else ""} ==="
        if (error != null) {
            logError(summary)
        } else {
            log(summary)
        }
        currentRunId = "idle"
    }

    fun log(message: String) {
        emitLog(Log.DEBUG, message)
    }

    fun logWarn(message: String) {
        emitLog(Log.WARN, message)
    }

    fun logError(message: String) {
        emitLog(Log.ERROR, message)
    }

    private fun emitLog(level: Int, message: String) {
        val stamp = synchronized(timeFormat) { timeFormat.format(Date()) }
        val line = "[$stamp] [$currentRunId] $message"
        _status.update { current ->
            val updated = (current.logs + line).takeLast(MAX_LOG_LINES)
            current.copy(logs = updated)
        }
        runCatching {
            when (level) {
                Log.ERROR -> Log.e(LOG_TAG, line)
                Log.WARN -> Log.w(LOG_TAG, line)
                else -> Log.d(LOG_TAG, line)
            }
        }
    }

    /**
     * Produces safe action metadata for logs without ever exposing raw entered text.
     */
    private fun describeActionSafely(action: AgentAction): String = when (action) {
        is AgentAction.OpenApp -> "OpenApp(targetId=${action.targetId})"
        is AgentAction.Tap -> "Tap(snap=${action.snapshotId}, el=${action.elementId})"
        is AgentAction.TypeText -> "TypeText(snap=${action.snapshotId}, el=${action.elementId}, textLen=${action.text.length})"
        is AgentAction.SubmitText -> "SubmitText(snap=${action.snapshotId}, el=${action.elementId})"
        is AgentAction.Scroll -> "Scroll(dir=${action.direction})"
        AgentAction.Back -> "Back"
        is AgentAction.Done -> "Done"
        is AgentAction.AskUser -> "AskUser"
    }

    fun clearLogs() {
        _status.update { it.copy(logs = emptyList()) }
    }

    const val ERROR_SERVICE_NOT_CONNECTED = "SERVICE_NOT_CONNECTED"
    const val ERROR_CANCELLED = "CANCELLED"
}
