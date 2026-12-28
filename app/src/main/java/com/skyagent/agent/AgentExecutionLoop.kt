package com.skyagent.agent

import com.skyagent.accessibility.ScreenState
import com.skyagent.accessibility.TargetVerifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * Narrow pure-Kotlin screen observation contract (backed by AccessibilityCommandBus on Android).
 */
interface ScreenObserver {
    suspend fun captureSnapshot(): ScreenState?
}

/**
 * Narrow pure-Kotlin action execution contract (backed by AccessibilityCommandBus on Android).
 */
interface ActionDispatcher {
    suspend fun execute(action: AgentAction): ActionResult
}

/**
 * Immutable summary of one completed or failed step inside [AgentExecutionLoop].
 */
data class ExecutionStepRecord(
    val stepNumber: Int,
    val actionName: String,
    val detail: String,
    val succeeded: Boolean
)

/**
 * Immutable UI-observable snapshot of the live Observe-Plan-Validate-Execute loop.
 */
data class ExecutionLoopSnapshot(
    val isRunning: Boolean = false,
    val stateLabel: String = "IDLE",
    val originalTranscript: String = "",
    val interpretedRequest: String? = null,
    val backendId: String? = null,
    val actionsExecuted: Int = 0,
    val maxActions: Int = SafetyPolicy.MAX_STATE_CHANGING_ACTIONS,
    val statusMessage: String = "",
    val errorCode: String? = null,
    val steps: List<ExecutionStepRecord> = emptyList()
)

/**
 * Terminal outcome of a live Observe-Plan-Validate-Execute run.
 * [originalTranscript] is ALWAYS preserved verbatim and never overwritten.
 */
sealed class ExecutionLoopResult {
    data class Completed(
        val summary: String,
        val originalTranscript: String,
        val interpretedRequest: String?,
        val actionsExecuted: Int,
        val steps: List<ExecutionStepRecord>
    ) : ExecutionLoopResult()

    data class NeedsClarification(
        val question: String,
        val originalTranscript: String,
        val interpretedRequest: String?
    ) : ExecutionLoopResult()

    data class NeedsConfirmation(
        val reason: String,
        val action: AgentAction,
        val originalTranscript: String
    ) : ExecutionLoopResult()

    data class Rejected(
        val code: String,
        val reason: String,
        val originalTranscript: String
    ) : ExecutionLoopResult()

    data class Failed(
        val code: String,
        val message: String,
        val originalTranscript: String,
        val actionsExecuted: Int
    ) : ExecutionLoopResult()

    data class Cancelled(val originalTranscript: String) : ExecutionLoopResult()
    data class Busy(val reason: String) : ExecutionLoopResult()
}

/**
 * Live, bounded, fail-closed Observe -> Plan (1 action) -> Parse -> Safety Check ->
 * Verify Snapshot -> Execute -> Re-observe loop.
 *
 * Security & reliability invariants:
 * - Hard ceiling of 8 state-changing actions per user request.
 * - Rejects stale `snapshotId`, missing elements, and sensitive fields for `TYPE_TEXT`.
 * - Authorizes every `OPEN_APP` strictly against [AllowedAppCatalog] (never LLM output).
 * - Never bypasses [NextActionParser] or allows the LLM to approve its own actions.
 * - Bounds consecutive action failures (`maxConsecutiveFailures`) to stop infinite retry loops.
 * - Preserves [originalTranscript] verbatim even when the LLM suggests an interpretation.
 * - Serializes overlapping calls via [Mutex] and supports immediate cancellation.
 */
class AgentExecutionLoop(
    private val screenObserver: ScreenObserver,
    private val actionDispatcher: ActionDispatcher,
    private val allowedAppCatalog: AllowedAppCatalog,
    private val nextActionParser: NextActionParser = NextActionParser(),
    private val maxStateChangingActions: Int = SafetyPolicy.MAX_STATE_CHANGING_ACTIONS,
    private val maxConsecutiveFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES,
    private val postActionSettleMs: Long = DEFAULT_POST_ACTION_SETTLE_MS,
    private val maxRepeatedActions: Int? = null,
    private val maxNoProgressSteps: Int? = null,
    private val overallTimeoutMs: Long? = null,
    private val maxStaleSnapshotRecoveries: Int = 0,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onStatusUpdate: (String) -> Unit = {}
) {
    init {
        require(maxStateChangingActions in 1..SafetyPolicy.CLOUD_MAX_STATE_CHANGING_ACTIONS) {
            "maxStateChangingActions must be between 1 and ${SafetyPolicy.CLOUD_MAX_STATE_CHANGING_ACTIONS}."
        }
        require(maxConsecutiveFailures in 1..4) {
            "maxConsecutiveFailures must be between 1 and 4."
        }
        if (maxRepeatedActions != null) {
            require(maxRepeatedActions >= 2) { "maxRepeatedActions must be >= 2." }
        }
        if (maxNoProgressSteps != null) {
            require(maxNoProgressSteps >= 2) { "maxNoProgressSteps must be >= 2." }
        }
        if (overallTimeoutMs != null) {
            require(overallTimeoutMs >= 1_000L) { "overallTimeoutMs must be >= 1000 ms." }
        }
    }

    private val mutex = Mutex()
    private val generationCounter = AtomicLong(0L)
    private val requestCounter = AtomicInteger(0)

    @Volatile
    private var activeGeneration: Long = 0L

    @Volatile
    private var activeJob: Job? = null

    private val _snapshot = MutableStateFlow(ExecutionLoopSnapshot(maxActions = maxStateChangingActions))
    val snapshot: StateFlow<ExecutionLoopSnapshot> = _snapshot.asStateFlow()

    suspend fun run(
        originalTranscript: String,
        backend: NextActionBackend
    ): ExecutionLoopResult {
        if (originalTranscript.isBlank()) {
            return ExecutionLoopResult.Rejected(
                code = ERROR_BLANK_TRANSCRIPT,
                reason = "Transcript must not be blank.",
                originalTranscript = originalTranscript
            )
        }

        if (!mutex.tryLock()) {
            return ExecutionLoopResult.Busy("Another live execution loop is already running.")
        }

        val myGeneration = generationCounter.incrementAndGet()
        activeGeneration = myGeneration
        val currentJob = coroutineContext[Job]
        activeJob = currentJob

        val preservedTranscript = originalTranscript.trim()
        val taskIntent = TaskIntentPolicy.evaluate(preservedTranscript)
        val history = mutableListOf<String>()
        val stepRecords = mutableListOf<ExecutionStepRecord>()
        var actionsExecuted = 0
        var consecutiveFailures = 0
        var staleRecoveryCount = 0
        var lastOutcome: String? = null
        var lastInterpreted: String? = null
        var lastActionSignature: String? = null
        var repeatedActionCount = 0
        var lastScreenSignature: String? = null
        var noProgressCount = 0
        val startedAtMs = clockMs()
        var loopIterations = 0
        val maxIterations = maxStateChangingActions + maxConsecutiveFailures + maxStaleSnapshotRecoveries + 2

        // Corrective feedback about the previous task must NEVER start automation.
        if (taskIntent.intentType == TaskIntentType.FEEDBACK_COMPLAINT) {
            val reply = taskIntent.feedbackResponse
                ?: "You're right. Sorry about that."
            onStatusUpdate("Task feedback acknowledged.")
            _snapshot.value = ExecutionLoopSnapshot(
                isRunning = false,
                stateLabel = "COMPLETED",
                originalTranscript = preservedTranscript,
                backendId = backend.backendId,
                actionsExecuted = 0,
                maxActions = maxStateChangingActions,
                statusMessage = reply
            )
            return ExecutionLoopResult.Completed(
                summary = reply,
                originalTranscript = preservedTranscript,
                interpretedRequest = null,
                actionsExecuted = 0,
                steps = emptyList()
            )
        }

        try {
            updateStatus("Verifying the screen…", 0, backend.backendId, preservedTranscript, stepRecords)

            while (loopIterations < maxIterations) {
                loopIterations++
                if (activeGeneration != myGeneration) {
                    return finishCancelled(preservedTranscript)
                }
                if (overallTimeoutMs != null && (clockMs() - startedAtMs) >= overallTimeoutMs) {
                    return finishFailed(
                        ERROR_TIMEOUT,
                        "Stopped safely after reaching the execution timeout (${overallTimeoutMs / 1000L}s).",
                        preservedTranscript,
                        actionsExecuted
                    )
                }

                // 1. Capture fresh screen snapshot.
                val freshSnapshot = screenObserver.captureSnapshot()
                    ?: return finishFailed(
                        ERROR_NO_SNAPSHOT,
                        "Unable to capture a fresh screen snapshot (is Accessibility Service enabled?).",
                        preservedTranscript,
                        actionsExecuted
                    )

                // No-progress detection across consecutive executed steps.
                val currentScreenSig = computeScreenSignature(freshSnapshot)
                if (maxNoProgressSteps != null && lastScreenSignature != null) {
                    if (currentScreenSig == lastScreenSignature) {
                        noProgressCount++
                        if (noProgressCount >= maxNoProgressSteps) {
                            return finishFailed(
                                ERROR_NO_PROGRESS,
                                "Stopped safely after $noProgressCount consecutive steps with no screen progress.",
                                preservedTranscript,
                                actionsExecuted
                            )
                        }
                    } else {
                        noProgressCount = 0
                    }
                }
                lastScreenSignature = currentScreenSig

                if (activeGeneration != myGeneration) {
                    return finishCancelled(preservedTranscript)
                }

                // 1b. Recognize an already-achieved YouTube state immediately (no redundant actions or errors!).
                if (taskIntent.intentType == TaskIntentType.SEARCH &&
                    YouTubeScreenInspector.isMatchingSearchResults(freshSnapshot, taskIntent.query)
                ) {
                    val q = taskIntent.query!!
                    val summary = if (actionsExecuted == 0) {
                        "$q are already displayed in YouTube."
                    } else {
                        "Search results for '$q' are displayed in YouTube."
                    }
                    onStatusUpdate("Task completed.")
                    _snapshot.value = ExecutionLoopSnapshot(
                        isRunning = false,
                        stateLabel = "COMPLETED",
                        originalTranscript = preservedTranscript,
                        interpretedRequest = lastInterpreted,
                        backendId = backend.backendId,
                        actionsExecuted = actionsExecuted,
                        maxActions = maxStateChangingActions,
                        statusMessage = summary,
                        steps = stepRecords.toList()
                    )
                    return ExecutionLoopResult.Completed(
                        summary = summary,
                        originalTranscript = preservedTranscript,
                        interpretedRequest = lastInterpreted,
                        actionsExecuted = actionsExecuted,
                        steps = stepRecords.toList()
                    )
                }
                if (taskIntent.intentType == TaskIntentType.OPEN_APP &&
                    actionsExecuted == 0 &&
                    freshSnapshot.packageName == TaskIntentPolicy.YOUTUBE_PACKAGE &&
                    taskIntent.targetAppId == TaskIntentPolicy.YOUTUBE_PACKAGE
                ) {
                    val summary = "YouTube is already open."
                    onStatusUpdate("Task completed.")
                    _snapshot.value = ExecutionLoopSnapshot(
                        isRunning = false,
                        stateLabel = "COMPLETED",
                        originalTranscript = preservedTranscript,
                        interpretedRequest = lastInterpreted,
                        backendId = backend.backendId,
                        actionsExecuted = 0,
                        maxActions = maxStateChangingActions,
                        statusMessage = summary,
                        steps = stepRecords.toList()
                    )
                    return ExecutionLoopResult.Completed(
                        summary = summary,
                        originalTranscript = preservedTranscript,
                        interpretedRequest = lastInterpreted,
                        actionsExecuted = 0,
                        steps = stepRecords.toList()
                    )
                }

                // 2. Ask selected backend for EXACTLY ONE next action.
                val request = NextActionRequest(
                    requestId = "live-req-${requestCounter.incrementAndGet()}",
                    originalTranscript = preservedTranscript,
                    screenState = freshSnapshot,
                    actionsExecuted = actionsExecuted,
                    maxActions = maxStateChangingActions,
                    historySummary = history.toList(),
                    lastActionOutcome = lastOutcome,
                    taskIntentLabel = taskIntent.intentType.name,
                    playbackAllowed = taskIntent.allowsPlayback,
                    screenHint = YouTubeScreenInspector.describeScreenState(freshSnapshot)
                )

                val backendResponse = try {
                    backend.proposeNextAction(request)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    return finishFailed(
                        ERROR_BACKEND_EXCEPTION,
                        "Planning backend '${backend.backendId}' threw an exception: ${e::class.java.simpleName}",
                        preservedTranscript,
                        actionsExecuted
                    )
                }

                if (activeGeneration != myGeneration) {
                    return finishCancelled(preservedTranscript)
                }

                val jsonProposal = when (backendResponse) {
                    is NextActionBackendResponse.JsonProposal -> backendResponse.json
                    is NextActionBackendResponse.Failure -> return finishFailed(
                        backendResponse.errorCode,
                        backendResponse.message,
                        preservedTranscript,
                        actionsExecuted
                    )
                }

                // 3. Strictly parse & validate proposed action JSON.
                val parsed = nextActionParser.parse(jsonProposal)
                if (parsed is NextActionParseResult.Rejected) {
                    return finishRejected(
                        parsed.code,
                        parsed.reason,
                        preservedTranscript,
                        lastInterpreted
                    )
                }

                val proposal = (parsed as NextActionParseResult.Success).proposal
                val interpreted = when (proposal) {
                    is NextActionProposal.ProposeAction -> proposal.interpretedRequest
                    is NextActionProposal.Done -> proposal.interpretedRequest
                    is NextActionProposal.AskUser -> proposal.interpretedRequest
                    is NextActionProposal.Unsupported -> proposal.interpretedRequest
                }
                if (!interpreted.isNullOrBlank()) {
                    lastInterpreted = interpreted
                }

                // 4. Handle terminal proposals.
                when (proposal) {
                    is NextActionProposal.Done -> {
                        onStatusUpdate("Task completed.")
                        _snapshot.value = ExecutionLoopSnapshot(
                            isRunning = false,
                            stateLabel = "COMPLETED",
                            originalTranscript = preservedTranscript,
                            interpretedRequest = lastInterpreted,
                            backendId = backend.backendId,
                            actionsExecuted = actionsExecuted,
                            maxActions = maxStateChangingActions,
                            statusMessage = proposal.summary,
                            steps = stepRecords.toList()
                        )
                        return ExecutionLoopResult.Completed(
                            summary = proposal.summary,
                            originalTranscript = preservedTranscript,
                            interpretedRequest = lastInterpreted,
                            actionsExecuted = actionsExecuted,
                            steps = stepRecords.toList()
                        )
                    }

                    is NextActionProposal.AskUser -> {
                        _snapshot.value = ExecutionLoopSnapshot(
                            isRunning = false,
                            stateLabel = "NEEDS_CLARIFICATION",
                            originalTranscript = preservedTranscript,
                            interpretedRequest = lastInterpreted,
                            backendId = backend.backendId,
                            actionsExecuted = actionsExecuted,
                            maxActions = maxStateChangingActions,
                            statusMessage = proposal.question,
                            steps = stepRecords.toList()
                        )
                        return ExecutionLoopResult.NeedsClarification(
                            question = proposal.question,
                            originalTranscript = preservedTranscript,
                            interpretedRequest = lastInterpreted
                        )
                    }

                    is NextActionProposal.Unsupported -> {
                        return finishRejected(
                            ERROR_UNSUPPORTED,
                            proposal.reason,
                            preservedTranscript,
                            lastInterpreted
                        )
                    }

                    is NextActionProposal.ProposeAction -> {
                        val action = proposal.action

                        // 4b. Avoid relaunching YouTube redundantly when it is already foregrounded.
                        if (action is AgentAction.OpenApp &&
                            action.targetId == TaskIntentPolicy.YOUTUBE_PACKAGE &&
                            freshSnapshot.packageName == TaskIntentPolicy.YOUTUBE_PACKAGE
                        ) {
                            lastOutcome = "YouTube is already foregrounded. Use search or BACK on the current screen."
                            history.add("OPEN_APP skipped (already in YouTube)")
                            if (maxNoProgressSteps != null) {
                                noProgressCount++
                                if (noProgressCount >= maxNoProgressSteps) {
                                    return finishFailed(
                                        ERROR_NO_PROGRESS,
                                        "Stopped safely after $noProgressCount consecutive steps with no screen progress.",
                                        preservedTranscript,
                                        actionsExecuted
                                    )
                                }
                            }
                            continue
                        }

                        // 4c. Enforce task-level playback prohibition in application logic (never prompt-only!).
                        if (!taskIntent.allowsPlayback && action is AgentAction.Tap) {
                            val targetEl = freshSnapshot.findById(action.elementId)
                            if (targetEl != null &&
                                YouTubeScreenInspector.isLikelyVideoPlaybackTarget(freshSnapshot, targetEl)
                            ) {
                                return finishRejected(
                                    ERROR_PLAYBACK_NOT_AUTHORIZED,
                                    "Blocked video playback because you only asked to search, not play a video.",
                                    preservedTranscript,
                                    lastInterpreted
                                )
                            }
                        }

                        // 5. Safety & freshness validation against the fresh snapshot.
                        val validationError = validateActionAgainstFreshState(
                            action = action,
                            freshSnapshot = freshSnapshot,
                            actionsExecuted = actionsExecuted
                        )
                        if (validationError != null) {
                            // Safe bounded recovery for stale snapshots: never execute stale actions,
                            // re-observe a fresh snapshot and let the backend re-plan cleanly.
                            if (validationError.first == ERROR_STALE_SNAPSHOT &&
                                staleRecoveryCount < maxStaleSnapshotRecoveries
                            ) {
                                staleRecoveryCount++
                                lastOutcome = "STALE_SNAPSHOT: screen changed; re-observing fresh snapshot."
                                history.add("${action.actionName} -> STALE_SNAPSHOT(re-observe)")
                                updateStatus("Screen changed — verifying fresh snapshot…", actionsExecuted, backend.backendId, preservedTranscript, stepRecords)
                                if (postActionSettleMs > 0L) delay(postActionSettleMs)
                                continue
                            }
                            return finishRejected(
                                validationError.first,
                                validationError.second,
                                preservedTranscript,
                                lastInterpreted
                            )
                        }

                        if (activeGeneration != myGeneration) {
                            return finishCancelled(preservedTranscript)
                        }

                        // 5b. Repeated-action detection (safe, never stores raw TypeText payloads).
                        val actionSig = actionSignature(action)
                        if (maxRepeatedActions != null) {
                            if (actionSig == lastActionSignature) {
                                repeatedActionCount++
                                if (repeatedActionCount >= maxRepeatedActions) {
                                    return finishFailed(
                                        ERROR_REPEATED_ACTION,
                                        "Stopped safely after repeating ${action.actionName} $repeatedActionCount times consecutively.",
                                        preservedTranscript,
                                        actionsExecuted
                                    )
                                }
                            } else {
                                lastActionSignature = actionSig
                                repeatedActionCount = 1
                            }
                        }

                        // 6. Execute via ActionDispatcher (TargetVerifier + ActionExecutor on Android).
                        if (action.countsAsExecutedAction) {
                            actionsExecuted++
                        }
                        val progressMsg = describeProgress(action, actionsExecuted, maxStateChangingActions)
                        updateStatus(progressMsg, actionsExecuted, backend.backendId, preservedTranscript, stepRecords)
                        val execResult = try {
                            actionDispatcher.execute(action)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            ActionResult.Failure(
                                errorCode = ERROR_EXECUTOR_EXCEPTION,
                                message = "Action execution failed: ${e::class.java.simpleName}",
                                actionName = action.actionName
                            )
                        }

                        when (execResult) {
                            is ActionResult.Success -> {
                                consecutiveFailures = 0
                                lastOutcome = "SUCCESS: ${execResult.message}"
                                val safeDetail = describeSafely(action, execResult.message)
                                history.add("${action.actionName} -> SUCCESS")
                                stepRecords.add(
                                    ExecutionStepRecord(actionsExecuted, action.actionName, safeDetail, true)
                                )
                            }

                            is ActionResult.NeedsConfirmation -> {
                                _snapshot.value = _snapshot.value.copy(
                                    isRunning = false,
                                    stateLabel = "NEEDS_CONFIRMATION",
                                    interpretedRequest = lastInterpreted,
                                    actionsExecuted = actionsExecuted,
                                    statusMessage = execResult.reason,
                                    steps = stepRecords.toList()
                                )
                                return ExecutionLoopResult.NeedsConfirmation(
                                    reason = execResult.reason,
                                    action = action,
                                    originalTranscript = preservedTranscript
                                )
                            }

                            is ActionResult.Failure -> {
                                if (execResult.errorCode == TargetVerifier.ERROR_STALE_SNAPSHOT &&
                                    staleRecoveryCount < maxStaleSnapshotRecoveries
                                ) {
                                    staleRecoveryCount++
                                    lastOutcome = "STALE_SNAPSHOT: screen changed; re-observing fresh snapshot."
                                    history.add("${action.actionName} -> STALE_SNAPSHOT(re-observe)")
                                    updateStatus("Screen changed — verifying fresh snapshot…", actionsExecuted, backend.backendId, preservedTranscript, stepRecords)
                                    if (postActionSettleMs > 0L) delay(postActionSettleMs)
                                    continue
                                }
                                consecutiveFailures++
                                lastOutcome = "FAILURE [${execResult.errorCode}]: ${execResult.message}"
                                val safeDetail = describeSafely(action, "${execResult.errorCode}: ${execResult.message}")
                                history.add("${action.actionName} -> FAILURE(${execResult.errorCode})")
                                stepRecords.add(
                                    ExecutionStepRecord(actionsExecuted, action.actionName, safeDetail, false)
                                )
                                if (consecutiveFailures >= maxConsecutiveFailures) {
                                    return finishFailed(
                                        ERROR_RETRY_LIMIT_EXCEEDED,
                                        "Stopped after $consecutiveFailures consecutive action failures (last: ${execResult.errorCode}).",
                                        preservedTranscript,
                                        actionsExecuted
                                    )
                                }
                            }
                        }

                        _snapshot.value = _snapshot.value.copy(
                            interpretedRequest = lastInterpreted,
                            actionsExecuted = actionsExecuted,
                            statusMessage = lastOutcome.orEmpty(),
                            steps = stepRecords.toList()
                        )

                        if (postActionSettleMs > 0L) {
                            delay(postActionSettleMs)
                        }
                    }
                }
            }

            return finishFailed(
                ERROR_ACTION_LIMIT_EXCEEDED,
                "Stopped after reaching maximum loop iterations ($maxIterations).",
                preservedTranscript,
                actionsExecuted
            )
        } catch (ce: CancellationException) {
            finishCancelled(preservedTranscript)
            throw ce
        } finally {
            if (activeJob === currentJob) {
                activeJob = null
            }
            mutex.unlock()
        }
    }

    fun cancel() {
        generationCounter.incrementAndGet()
        activeGeneration = -1L
        val jobToCancel = activeJob
        activeJob = null
        _snapshot.value = _snapshot.value.copy(
            isRunning = false,
            stateLabel = "CANCELLED",
            statusMessage = "Cancelled by user."
        )
        jobToCancel?.cancel()
    }

    private fun validateActionAgainstFreshState(
        action: AgentAction,
        freshSnapshot: ScreenState,
        actionsExecuted: Int
    ): Pair<String, String>? {
        if (action.countsAsExecutedAction && actionsExecuted >= maxStateChangingActions) {
            return ERROR_ACTION_LIMIT_EXCEEDED to
                "Action budget reached ($maxStateChangingActions/$maxStateChangingActions actions). Stopped safely."
        }
        return when (action) {
            is AgentAction.OpenApp -> {
                val allowed = runCatching { allowedAppCatalog.isAllowed(action.targetId) }.getOrDefault(false)
                if (!allowed) {
                    ERROR_APP_NOT_ALLOWED to "Application '${action.targetId}' is not authorized by the allowlist."
                } else null
            }

            is AgentAction.Tap -> validateSnapshotElement(action.snapshotId, action.elementId, freshSnapshot, false)
            is AgentAction.TypeText -> validateSnapshotElement(action.snapshotId, action.elementId, freshSnapshot, true)
            is AgentAction.SubmitText -> validateSnapshotElement(action.snapshotId, action.elementId, freshSnapshot, false)
            is AgentAction.Scroll,
            AgentAction.Back -> null
            is AgentAction.Done,
            is AgentAction.AskUser -> ERROR_UNSUPPORTED to "Terminal action must not be dispatched."
        }
    }

    private fun validateSnapshotElement(
        snapshotId: String,
        elementId: String,
        freshSnapshot: ScreenState,
        rejectSensitive: Boolean
    ): Pair<String, String>? {
        if (snapshotId != freshSnapshot.snapshotId) {
            return ERROR_STALE_SNAPSHOT to
                "Proposed snapshotId '$snapshotId' does not match fresh snapshot '${freshSnapshot.snapshotId}'."
        }
        val element = freshSnapshot.findById(elementId)
            ?: return ERROR_TARGET_NOT_FOUND to
                "Element '$elementId' not found in snapshot '${freshSnapshot.snapshotId}'."
        if (rejectSensitive && element.sensitive) {
            return ERROR_SENSITIVE_TARGET to
                "Refusing to enter text into sensitive element '$elementId'."
        }
        return null
    }

    private fun updateStatus(
        message: String,
        actionsExecuted: Int,
        backendId: String,
        transcript: String,
        steps: List<ExecutionStepRecord>
    ) {
        onStatusUpdate(message)
        _snapshot.value = ExecutionLoopSnapshot(
            isRunning = true,
            stateLabel = "RUNNING",
            originalTranscript = transcript,
            backendId = backendId,
            actionsExecuted = actionsExecuted,
            maxActions = maxStateChangingActions,
            statusMessage = message,
            steps = steps.toList()
        )
    }

    private fun describeProgress(action: AgentAction, executed: Int, max: Int): String = when (action) {
        is AgentAction.OpenApp -> {
            if (action.targetId == "com.google.android.youtube") "Opening YouTube ($executed/$max)…"
            else "Opening app ($executed/$max)…"
        }
        is AgentAction.TypeText -> "Typing query ($executed/$max)…"
        is AgentAction.SubmitText -> "Waiting for search results ($executed/$max)…"
        is AgentAction.Tap -> "Continuing automation ($executed/$max)…"
        is AgentAction.Scroll -> "Scrolling screen ($executed/$max)…"
        AgentAction.Back -> "Navigating back ($executed/$max)…"
        is AgentAction.Done,
        is AgentAction.AskUser -> "Verifying the screen…"
    }

    private fun actionSignature(action: AgentAction): String = when (action) {
        is AgentAction.OpenApp -> "OPEN_APP:${action.targetId}"
        is AgentAction.Tap -> "TAP:${action.elementId}"
        is AgentAction.TypeText -> "TYPE_TEXT:${action.elementId}:len=${action.text.length}"
        is AgentAction.SubmitText -> "SUBMIT_TEXT:${action.elementId}"
        is AgentAction.Scroll -> "SCROLL:${action.direction.name}"
        AgentAction.Back -> "BACK"
        is AgentAction.Done -> "DONE"
        is AgentAction.AskUser -> "ASK_USER"
    }

    private fun computeScreenSignature(screen: ScreenState): String {
        val elSummary = screen.elements.take(40).joinToString("|") { el ->
            val textHash = if (el.sensitive) "S" else (el.text?.hashCode() ?: 0).toString()
            "${el.id}:${el.resourceId.orEmpty()}:${el.bounds.left},${el.bounds.top}:${textHash}"
        }
        return "${screen.packageName}#${screen.elements.size}#$elSummary"
    }

    private fun describeSafely(action: AgentAction, outcome: String): String = when (action) {
        is AgentAction.TypeText -> "TypeText(el=${action.elementId}, len=${action.text.length}): $outcome"
        else -> outcome
    }

    private fun finishCancelled(transcript: String): ExecutionLoopResult.Cancelled {
        onStatusUpdate("Task cancelled.")
        _snapshot.value = _snapshot.value.copy(
            isRunning = false,
            stateLabel = "CANCELLED",
            originalTranscript = transcript,
            statusMessage = "Task cancelled."
        )
        return ExecutionLoopResult.Cancelled(transcript)
    }

    private fun finishRejected(
        code: String,
        reason: String,
        transcript: String,
        interpreted: String?
    ): ExecutionLoopResult.Rejected {
        _snapshot.value = _snapshot.value.copy(
            isRunning = false,
            stateLabel = "REJECTED",
            originalTranscript = transcript,
            interpretedRequest = interpreted,
            errorCode = code,
            statusMessage = reason
        )
        return ExecutionLoopResult.Rejected(code, reason, transcript)
    }

    private fun finishFailed(
        code: String,
        message: String,
        transcript: String,
        actionsExecuted: Int
    ): ExecutionLoopResult.Failed {
        _snapshot.value = _snapshot.value.copy(
            isRunning = false,
            stateLabel = "FAILED",
            originalTranscript = transcript,
            actionsExecuted = actionsExecuted,
            errorCode = code,
            statusMessage = message
        )
        return ExecutionLoopResult.Failed(code, message, transcript, actionsExecuted)
    }

    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 2
        const val DEFAULT_POST_ACTION_SETTLE_MS = 450L
        const val DEFAULT_CLOUD_SETTLE_MS = 750L
        const val DEFAULT_CLOUD_OVERALL_TIMEOUT_MS = 120_000L
        const val DEFAULT_LOCAL_OVERALL_TIMEOUT_MS = 45_000L
        const val DEFAULT_MAX_REPEATED_ACTIONS = 3
        const val DEFAULT_MAX_NO_PROGRESS_STEPS = 3
        const val DEFAULT_MAX_STALE_RECOVERIES = 2

        const val ERROR_BLANK_TRANSCRIPT = "BLANK_TRANSCRIPT"
        const val ERROR_NO_SNAPSHOT = "NO_SNAPSHOT"
        const val ERROR_BACKEND_EXCEPTION = "BACKEND_EXCEPTION"
        const val ERROR_EXECUTOR_EXCEPTION = "EXECUTOR_EXCEPTION"
        const val ERROR_RETRY_LIMIT_EXCEEDED = "RETRY_LIMIT_EXCEEDED"
        const val ERROR_ACTION_LIMIT_EXCEEDED = "ACTION_LIMIT_EXCEEDED"
        const val ERROR_REPEATED_ACTION = "REPEATED_ACTION"
        const val ERROR_NO_PROGRESS = "NO_PROGRESS"
        const val ERROR_TIMEOUT = "EXECUTION_TIMEOUT"
        const val ERROR_APP_NOT_ALLOWED = "APP_NOT_ALLOWED"
        const val ERROR_STALE_SNAPSHOT = "STALE_SNAPSHOT"
        const val ERROR_TARGET_NOT_FOUND = "TARGET_NOT_FOUND"
        const val ERROR_SENSITIVE_TARGET = "SENSITIVE_TARGET"
        const val ERROR_PLAYBACK_NOT_AUTHORIZED = "PLAYBACK_NOT_AUTHORIZED"
        const val ERROR_UNSUPPORTED = "UNSUPPORTED"
    }
}
