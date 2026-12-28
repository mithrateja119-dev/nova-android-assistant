package com.skyagent.accessibility

import com.skyagent.agent.ActionResult
import com.skyagent.agent.AgentAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Debug-only deterministic script runner for Chunk 1.
 *
 * Orchestrates predefined scenarios exclusively through [AccessibilityCommandBus].
 * Contains no AI planner, no cloud calls, and no direct reference to AccessibilityNodeInfo
 * or SkyAccessibilityService.
 */
class AccessibilityScriptRunner(
    private val bus: AccessibilityCommandBus = AccessibilityCommandBus,
    private val targetVerifier: TargetVerifier = TargetVerifier()
) {
    /**
     * Scenario A — Controlled internal automation test (mandatory deterministic test).
     * Open -> Observe -> Tap Search -> Observe -> Type -> Observe -> Tap Submit -> Verify.
     */
    suspend fun runControlledInternalTest() {
        val scenarioName = "Controlled Internal Test"
        if (!ensureServiceAvailable(scenarioName)) return

        bus.beginScenario(scenarioName)
        var actionCount = 0

        try {
            // 1. Open AutomationTargetActivity
            val openResult = executeCounted(
                action = AgentAction.OpenApp(AppResolver.TARGET_INTERNAL_AUTOMATION),
                currentCount = actionCount,
                onCountUpdated = { actionCount = it }
            ) ?: return

            if (openResult is ActionResult.Failure) {
                bus.endScenario("FAILED", "${openResult.errorCode}: ${openResult.message}")
                return
            }

            // 2. Wait for internal target window with search_button
            val initialSnapshot = awaitSnapshot(
                timeoutMs = WINDOW_TIMEOUT_MS,
                predicate = { state ->
                    state.packageName == AppResolver.PACKAGE_NOVA &&
                        state.elements.any { it.matchesResourceSuffix("search_button") }
                }
            ) ?: return failObservation(
                "Timed out waiting for AutomationTargetActivity (search_button not observed)."
            )
            bus.log("Observed ${initialSnapshot.snapshotId} (${initialSnapshot.elements.size} elements).")

            // 3. Identify and tap Search
            val searchButton = initialSnapshot.elements.firstOrNull {
                it.matchesResourceSuffix("search_button") ||
                    (it.clickable && it.primaryLabel.equals("Search", ignoreCase = true))
            } ?: return failObservation(
                "Could not locate clickable 'Search' button in ${initialSnapshot.snapshotId}."
            )

            val tapSearch = executeCounted(
                action = AgentAction.Tap(initialSnapshot.snapshotId, searchButton.id),
                currentCount = actionCount,
                onCountUpdated = { actionCount = it }
            ) ?: return
            if (tapSearch is ActionResult.Failure) {
                bus.endScenario("FAILED", "${tapSearch.errorCode}: ${tapSearch.message}")
                return
            }

            // 4. Observe fresh snapshot containing editable query_input
            val afterSearchSnapshot = awaitSnapshot(
                timeoutMs = STEP_TIMEOUT_MS,
                predicate = { state ->
                    state.packageName == AppResolver.PACKAGE_NOVA &&
                        state.elements.any { it.editable && it.matchesResourceSuffix("query_input") }
                }
            ) ?: return failObservation(
                "Timed out waiting for editable query_input after tapping Search."
            )
            bus.log("Observed ${afterSearchSnapshot.snapshotId} with editable input.")

            // 5. Type predefined test query
            val inputField = afterSearchSnapshot.elements.firstOrNull {
                it.editable && it.matchesResourceSuffix("query_input")
            } ?: return failObservation(
                "Editable field query_input missing in ${afterSearchSnapshot.snapshotId}."
            )

            val typeResult = executeCounted(
                action = AgentAction.TypeText(
                    snapshotId = afterSearchSnapshot.snapshotId,
                    elementId = inputField.id,
                    text = CONTROLLED_QUERY
                ),
                currentCount = actionCount,
                onCountUpdated = { actionCount = it }
            ) ?: return
            if (typeResult is ActionResult.Failure) {
                bus.endScenario("FAILED", "${typeResult.errorCode}: ${typeResult.message}")
                return
            }

            // 6. Observe fresh snapshot containing Submit button
            val beforeSubmitSnapshot = awaitSnapshot(
                timeoutMs = STEP_TIMEOUT_MS,
                predicate = { state ->
                    state.packageName == AppResolver.PACKAGE_NOVA &&
                        state.elements.any { it.matchesResourceSuffix("submit_button") }
                }
            ) ?: return failObservation(
                "Timed out waiting for Submit button after entering query."
            )

            val submitButton = beforeSubmitSnapshot.elements.firstOrNull {
                it.matchesResourceSuffix("submit_button") ||
                    (it.clickable && it.primaryLabel.equals("Submit", ignoreCase = true))
            } ?: return failObservation(
                "Could not locate clickable 'Submit' button in ${beforeSubmitSnapshot.snapshotId}."
            )

            val tapSubmit = executeCounted(
                action = AgentAction.Tap(beforeSubmitSnapshot.snapshotId, submitButton.id),
                currentCount = actionCount,
                onCountUpdated = { actionCount = it }
            ) ?: return
            if (tapSubmit is ActionResult.Failure) {
                bus.endScenario("FAILED", "${tapSubmit.errorCode}: ${tapSubmit.message}")
                return
            }

            // 7. Verify displayed result matches expected text
            val verifiedSnapshot = awaitSnapshot(
                timeoutMs = STEP_TIMEOUT_MS,
                predicate = { state ->
                    state.packageName == AppResolver.PACKAGE_NOVA &&
                        state.elements.any {
                            it.matchesResourceSuffix("result_text") &&
                                it.text?.contains(CONTROLLED_QUERY, ignoreCase = false) == true
                        }
                }
            )

            if (verifiedSnapshot != null) {
                bus.log("Verified result text contains expected query in ${verifiedSnapshot.snapshotId}.")
                bus.executeAction(
                    AgentAction.Done("Controlled test passed in $actionCount/$MAX_ACTIONS actions.")
                )
                bus.endScenario("PASSED ($actionCount/$MAX_ACTIONS actions)")
            } else {
                val last = bus.captureSnapshot()
                val seen = last?.elements
                    ?.firstOrNull { it.matchesResourceSuffix("result_text") }
                    ?.text
                bus.endScenario(
                    "FAILED",
                    "Result verification failed. Observed result_text: ${seen ?: "<not found>"}"
                )
            }
        } catch (ce: CancellationException) {
            bus.logWarn("YouTube Smoke Test cancelled: ${ce.message ?: "CancellationException"}")
            bus.endScenario("STOPPED", "Scenario cancelled.")
            throw ce
        } catch (e: Exception) {
            bus.endScenario("FAILED", "Unexpected error: ${e.message ?: e::class.java.simpleName}")
        }
    }

    /**
     * Scenario B — YouTube physical-device smoke test.
     *
     * Does NOT assume fixed YouTube resource IDs or use guessed coordinates.
     * Reports the exact missing or inaccessible element when YouTube UI differs.
     */
    suspend fun runYouTubeSmokeTest() {
        val scenarioName = "YouTube Smoke Test"
        if (!ensureServiceAvailable(scenarioName)) return

        bus.beginScenario(scenarioName)
        var actionCount = 0

        try {
            // 1. Launch YouTube
            val openResult = executeCounted(
                action = AgentAction.OpenApp(AppResolver.TARGET_YOUTUBE),
                currentCount = actionCount,
                onCountUpdated = { actionCount = it }
            ) ?: return
            if (openResult is ActionResult.Failure) {
                bus.endScenario("FAILED", "${openResult.errorCode}: ${openResult.message}")
                return
            }

            // 2-3. Wait for a stable YouTube Search control across two consecutive snapshots
            // (eliminates tapping mid-animation during launch/slide transitions without widening tolerance).
            val stableSearch = awaitStableTarget(
                timeoutMs = YOUTUBE_TIMEOUT_MS,
                packageName = AppResolver.TARGET_YOUTUBE,
                editable = false,
                selector = { state -> findYouTubeSearchControl(state) },
                description = "YouTube Search control"
            ) ?: return failObservation(
                "YouTube Search control was not present or remained unstable within timeout."
            )
            val homeSnapshot = stableSearch.snapshot
            val searchControl = stableSearch.element
            bus.log(
                "Observed stable YouTube ${homeSnapshot.snapshotId} (${homeSnapshot.elements.size} elements); " +
                    "matched Search control: ${searchControl.diagnosticSummary()}."
            )

            // 4. Tap Search
            val tapSearch = executeCounted(
                action = AgentAction.Tap(homeSnapshot.snapshotId, searchControl.id),
                currentCount = actionCount,
                onCountUpdated = { actionCount = it }
            ) ?: return
            if (tapSearch is ActionResult.Failure) {
                bus.endScenario("FAILED", "${tapSearch.errorCode}: ${tapSearch.message}")
                return
            }

            // 5. Observe a stable editable search field across two consecutive snapshots
            val stableInput = awaitStableTarget(
                timeoutMs = YOUTUBE_TIMEOUT_MS,
                packageName = AppResolver.TARGET_YOUTUBE,
                editable = true,
                selector = { state -> findYouTubeEditableSearchField(state) },
                description = "YouTube editable search field"
            ) ?: return failObservation(
                "No stable accessible editable search field found in YouTube after tapping Search."
            )
            var activeInputSnapshot = stableInput.snapshot
            var editableField = stableInput.element
            bus.log(
                "Matched stable editable field in ${activeInputSnapshot.snapshotId}: ${editableField.diagnosticSummary()}"
            )

            // 5b. Explicit warm-run handling: if the field already contains the target query
            // from a prior run, clear it via a counted TypeText("") action so Stage 1 verifies
            // genuine current-run text entry rather than leftover text.
            val hadExistingQuery = editableField.text?.contains(YOUTUBE_QUERY, ignoreCase = true) == true
            if (hadExistingQuery) {
                bus.log("Detected pre-existing query text (textLen=${editableField.text?.length ?: 0}); issuing explicit counted clear action.")
                val clearResult = executeCounted(
                    action = AgentAction.TypeText(
                        snapshotId = activeInputSnapshot.snapshotId,
                        elementId = editableField.id,
                        text = ""
                    ),
                    currentCount = actionCount,
                    onCountUpdated = { actionCount = it }
                ) ?: return
                if (clearResult is ActionResult.Failure) {
                    bus.endScenario("FAILED", "${clearResult.errorCode}: ${clearResult.message}")
                    return
                }

                val clearedSnapshot = awaitSnapshot(
                    timeoutMs = STEP_TIMEOUT_MS,
                    predicate = { state ->
                        state.packageName == AppResolver.TARGET_YOUTUBE &&
                            findMatchingEditable(state, editableField)?.let {
                                it.text.isNullOrEmpty() || !it.text.contains(YOUTUBE_QUERY, ignoreCase = true)
                            } == true
                    }
                ) ?: return failObservation(
                    "Stage 1/3 [Clear] failed: pre-existing query did not clear before current-run TypeText."
                )

                val clearedField = findMatchingEditable(clearedSnapshot, editableField)
                    ?: return failObservation("Editable field disappeared after clear in ${clearedSnapshot.snapshotId}.")
                activeInputSnapshot = clearedSnapshot
                editableField = clearedField
                bus.log("Stage 1/3 [Clear] VERIFIED in ${clearedSnapshot.snapshotId}: ${clearedField.diagnosticSummary()}")
            }

            // 6. Enter search query (counted action)
            val typeResult = executeCounted(
                action = AgentAction.TypeText(
                    snapshotId = activeInputSnapshot.snapshotId,
                    elementId = editableField.id,
                    text = YOUTUBE_QUERY
                ),
                currentCount = actionCount,
                onCountUpdated = { actionCount = it }
            ) ?: return
            if (typeResult is ActionResult.Failure) {
                bus.endScenario("FAILED", "${typeResult.errorCode}: ${typeResult.message}")
                return
            }

            // Bounded readiness + stability check: verify the SAME editable field now contains
            // the current-run query, is focused, and has stable bounds before SubmitText.
            val stablePreSubmit = awaitStableTarget(
                timeoutMs = STEP_TIMEOUT_MS,
                packageName = AppResolver.TARGET_YOUTUBE,
                editable = true,
                selector = { state ->
                    val candidate = findMatchingEditable(state, editableField) ?: findYouTubeEditableSearchField(state)
                    candidate?.takeIf {
                        it.focused &&
                            it.text?.equals(YOUTUBE_QUERY, ignoreCase = true) == true
                    }
                },
                description = "Stage 1/3 focused editable query field"
            ) ?: return failObservation(
                "Stage 1/3 [Text Entry] incomplete: stable focused editable field containing current-run query was not observed within timeout."
            )

            val preSubmitSnapshot = stablePreSubmit.snapshot
            val submitField = stablePreSubmit.element
            bus.log(
                "Stage 1/3 [Text Entry] VERIFIED (current-run, cleared=$hadExistingQuery) in ${preSubmitSnapshot.snapshotId}: " +
                    submitField.diagnosticSummary()
            )

            // 7. Submit via IME action or positively identified keyboard Search/Submit button
            val submitResult = executeCounted(
                action = AgentAction.SubmitText(
                    snapshotId = preSubmitSnapshot.snapshotId,
                    elementId = submitField.id
                ),
                currentCount = actionCount,
                onCountUpdated = { actionCount = it }
            ) ?: return
            if (submitResult is ActionResult.Failure) {
                bus.endScenario(
                    "FAILED",
                    "Stage 2/3 [Submit Dispatch] failed (${submitResult.errorCode}): ${submitResult.message}"
                )
                return
            }
            val dispatchDetail = (submitResult as? ActionResult.Success)?.message ?: "dispatched"
            bus.log("Stage 2/3 [Submit Dispatch] VERIFIED: $dispatchDetail")

            // 8. Require POSITIVE evidence of actual YouTube search results
            // (a collapsed search box showing only the query with resultIndicators=0 does NOT pass).
            val resultsSnapshot = awaitSnapshot(
                timeoutMs = YOUTUBE_TIMEOUT_MS,
                predicate = { state ->
                    state.packageName == AppResolver.TARGET_YOUTUBE &&
                        isYouTubeSearchResultsState(state)
                }
            )

            if (resultsSnapshot != null) {
                val evidence = summarizeResultsEvidence(resultsSnapshot)
                bus.log("Stage 3/3 [Results Verification] VERIFIED in ${resultsSnapshot.snapshotId}: $evidence")
                bus.executeAction(
                    AgentAction.Done("YouTube smoke test passed in $actionCount/$MAX_ACTIONS actions.")
                )
                bus.endScenario("PASSED ($actionCount/$MAX_ACTIONS actions)")
            } else {
                val finalSnapshot = bus.captureSnapshot()
                val evidence = if (finalSnapshot != null) summarizeResultsEvidence(finalSnapshot) else "no snapshot"
                bus.endScenario(
                    "FAILED",
                    "Stage 3/3 [Results Verification] INCONCLUSIVE: submit dispatched, but positive search-results evidence was not observed ($evidence)."
                )
            }
        } catch (ce: CancellationException) {
            bus.logWarn("YouTube Smoke Test cancelled: ${ce.message ?: "CancellationException"}")
            bus.endScenario("STOPPED", "Scenario cancelled.")
            throw ce
        } catch (e: Exception) {
            bus.endScenario("FAILED", "Unexpected error: ${e.message ?: e::class.java.simpleName}")
        }
    }

    private fun ensureServiceAvailable(scenarioName: String): Boolean {
        if (!bus.isServiceAvailable()) {
            bus.log("Cannot start '$scenarioName': Nova Accessibility Service is not enabled.")
            bus.endScenario(
                "BLOCKED",
                "Enable Nova Accessibility Service manually in Android Settings first."
            )
            return false
        }
        return true
    }

    private suspend fun executeCounted(
        action: AgentAction,
        currentCount: Int,
        onCountUpdated: (Int) -> Unit
    ): ActionResult? {
        if (bus.cancelRequested.value) {
            bus.endScenario("STOPPED", "Cancelled before ${action.actionName}.")
            return null
        }

        val nextCount = if (action.countsAsExecutedAction) currentCount + 1 else currentCount
        if (nextCount > MAX_ACTIONS) {
            bus.endScenario("FAILED", "Maximum action limit ($MAX_ACTIONS) reached.")
            return null
        }

        onCountUpdated(nextCount)
        bus.recordActionCount(nextCount)
        bus.log("Action $nextCount/$MAX_ACTIONS -> ${action.actionName}")

        val result = bus.executeAction(action)
        when (result) {
            is ActionResult.Success -> bus.log("  OK: ${result.message}")
            is ActionResult.Failure -> bus.log("  FAIL [${result.errorCode}]: ${result.message}")
            is ActionResult.NeedsConfirmation -> bus.log("  ASK USER: ${result.reason}")
        }
        return result
    }

    private suspend fun awaitSnapshot(
        timeoutMs: Long,
        predicate: (ScreenState) -> Boolean
    ): ScreenState? {
        var lastSeen: ScreenState? = null
        val startMs = System.currentTimeMillis()
        val found = withTimeoutOrNull(timeoutMs) {
            while (true) {
                if (bus.cancelRequested.value) {
                    bus.logWarn("awaitSnapshot cancelled after ${System.currentTimeMillis() - startMs}ms.")
                    throw CancellationException("Stopped by user")
                }
                val snapshot = bus.captureSnapshot()
                if (snapshot != null) {
                    lastSeen = snapshot
                    if (predicate(snapshot)) {
                        return@withTimeoutOrNull snapshot
                    }
                }
                // Wait for next real accessibility event, bounded by short poll fallback.
                withTimeoutOrNull(EVENT_WAIT_SLICE_MS) {
                    bus.eventSignal.first()
                }
                delay(50L)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
        if (found == null) {
            val elapsed = System.currentTimeMillis() - startMs
            val editables = lastSeen?.elements?.filter { it.editable }
                ?.joinToString(" | ") { it.diagnosticSummary() }
                ?.ifBlank { "<none>" } ?: "<no snapshot>"
            bus.logWarn(
                "awaitSnapshot timed out after ${elapsed}ms/${timeoutMs}ms: " +
                    "lastSnap=${lastSeen?.snapshotId ?: "<none>"} pkg=${lastSeen?.packageName ?: "<none>"} " +
                    "elements=${lastSeen?.elements?.size ?: 0} editables=[$editables]"
            )
        }
        return found
    }

    private fun failObservation(message: String) {
        bus.endScenario("FAILED", message)
    }

    private fun UiElement.matchesResourceSuffix(suffix: String): Boolean {
        val tail = resourceId?.substringAfterLast('/') ?: return false
        return tail == suffix
    }

    private data class StableTarget(
        val snapshot: ScreenState,
        val element: UiElement
    )

    /**
     * Bounded UI stabilization loop: requires the intended target to appear with the
     * same structural identity and bounds (within existing 8px tolerance) across two
     * consecutive fresh snapshots before proceeding.
     */
    private suspend fun awaitStableTarget(
        timeoutMs: Long,
        packageName: String,
        editable: Boolean,
        selector: (ScreenState) -> UiElement?,
        description: String
    ): StableTarget? {
        var previous: UiElement? = null
        var unstableCount = 0
        val startMs = System.currentTimeMillis()
        val result = withTimeoutOrNull(timeoutMs) {
            while (true) {
                if (bus.cancelRequested.value) {
                    bus.logWarn("awaitStableTarget('$description') cancelled.")
                    throw CancellationException("Stopped by user")
                }
                val snapshot = bus.captureSnapshot()
                if (snapshot != null && snapshot.packageName == packageName) {
                    val candidate = selector(snapshot)
                    if (candidate != null) {
                        val prev = previous
                        if (prev != null && targetVerifier.isStableAcrossSnapshots(prev, candidate, editable)) {
                            if (unstableCount > 0) {
                                bus.log("Target '$description' stabilized after $unstableCount recapture(s) in ${snapshot.snapshotId}.")
                            }
                            return@withTimeoutOrNull StableTarget(snapshot, candidate)
                        }
                        if (prev != null) {
                            unstableCount++
                            if (unstableCount <= MAX_STABILITY_LOGS) {
                                bus.log(
                                    "Target '$description' unstable (#$unstableCount): prev=[${prev.diagnosticSummary()}] " +
                                        "curr=[${candidate.diagnosticSummary()}]"
                                )
                            }
                        }
                        previous = candidate
                    } else {
                        previous = null
                    }
                } else {
                    previous = null
                }
                delay(STABILITY_CHECK_DELAY_MS)
                withTimeoutOrNull(EVENT_WAIT_SLICE_MS) {
                    bus.eventSignal.first()
                }
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
        if (result == null) {
            val elapsed = System.currentTimeMillis() - startMs
            bus.logWarn(
                "awaitStableTarget('$description') timed out after ${elapsed}ms/${timeoutMs}ms (unstableRecaptures=$unstableCount)."
            )
        }
        return result
    }

    private fun findYouTubeSearchControl(state: ScreenState): UiElement? =
        state.elements.firstOrNull { el ->
            el.clickable && (
                el.contentDescription?.contains("search", ignoreCase = true) == true ||
                    el.text?.contains("search", ignoreCase = true) == true ||
                    el.resourceId?.contains("search", ignoreCase = true) == true
                )
        }

    private fun findYouTubeEditableSearchField(state: ScreenState): UiElement? =
        state.elements.firstOrNull { el ->
            el.editable && (
                el.resourceId?.contains("search", ignoreCase = true) == true ||
                    el.contentDescription?.contains("search", ignoreCase = true) == true ||
                    el.focused
                )
        } ?: state.elements.firstOrNull { it.editable }

    private fun findMatchingEditable(state: ScreenState, expected: UiElement): UiElement? {
        val matches = state.elements.filter { candidate ->
            candidate.editable &&
                targetVerifier.editableIdentitiesMatch(expected.editableIdentity(), candidate.editableIdentity())
        }
        return if (matches.size == 1) matches.first() else null
    }

    /**
     * Distinguishes actual YouTube search results from BOTH:
     * - active search input / autocomplete suggestions, AND
     * - a collapsed 4-element toolbar containing only the query bar (`resultIndicators=0`).
     *
     * Requires:
     * 1. No focused editable input remains active, AND
     * 2. At least one non-editable, non-search-bar node mentions "python" OR >= 2 python matches, AND
     * 3. At least one positive video/results-page indicator (views, ago, minutes, seconds, hours,
     *    subscribe, filters, action menu, more actions, shorts, go to channel, playlist, watched).
     */
    private fun isYouTubeSearchResultsState(state: ScreenState): Boolean {
        val hasFocusedEditable = state.elements.any { it.editable && it.focused }
        if (hasFocusedEditable) return false

        val bodyPythonMatches = countBodyPythonNodes(state)
        val totalPythonMatches = countPythonNodes(state)
        val resultIndicators = countResultIndicators(state)

        return resultIndicators >= 1 && (bodyPythonMatches >= 1 || totalPythonMatches >= 2)
    }

    private fun countPythonNodes(state: ScreenState): Int = state.elements.count { el ->
        !el.editable && (
            el.text?.contains("python", ignoreCase = true) == true ||
                el.contentDescription?.contains("python", ignoreCase = true) == true
            )
    }

    private fun countBodyPythonNodes(state: ScreenState): Int = state.elements.count { el ->
        !el.editable &&
            !isSearchQueryHeaderNode(el) && (
                el.text?.contains("python", ignoreCase = true) == true ||
                    el.contentDescription?.contains("python", ignoreCase = true) == true
                )
    }

    private fun isSearchQueryHeaderNode(el: UiElement): Boolean {
        val tail = el.resourceId?.substringAfterLast('/')?.lowercase() ?: return false
        return tail == "search_query" || tail == "search_bar" || tail == "search_edit_text"
    }

    private fun countResultIndicators(state: ScreenState): Int = state.elements.count { el ->
        if (el.editable) return@count false
        val combined = listOfNotNull(el.text, el.contentDescription).joinToString(" ")
        RESULT_INDICATOR_REGEX.containsMatchIn(combined)
    }

    private fun summarizeResultsEvidence(state: ScreenState): String {
        val hasFocusedEditable = state.elements.any { it.editable && it.focused }
        val hasAnyEditable = state.elements.any { it.editable }
        return "pkg=${state.packageName} elements=${state.elements.size} focusedEditable=$hasFocusedEditable " +
            "anyEditable=$hasAnyEditable pythonMatches=${countPythonNodes(state)} " +
            "bodyPythonMatches=${countBodyPythonNodes(state)} resultIndicators=${countResultIndicators(state)}"
    }

    companion object {
        const val MAX_ACTIONS = 8
        const val CONTROLLED_QUERY = "Nova accessibility test"
        const val YOUTUBE_QUERY = "Python tutorials"

        private val RESULT_INDICATOR_REGEX = Regex(
            pattern = """\b(views?|ago|minutes?|seconds?|hours?|subscribe|filters?|action menu|more actions|shorts|go to channel|playlist|watched)\b""",
            option = RegexOption.IGNORE_CASE
        )

        private const val WINDOW_TIMEOUT_MS = 5_000L
        private const val STEP_TIMEOUT_MS = 4_000L
        private const val YOUTUBE_TIMEOUT_MS = 8_000L
        private const val EVENT_WAIT_SLICE_MS = 400L
        private const val STABILITY_CHECK_DELAY_MS = 120L
        private const val MAX_STABILITY_LOGS = 4
    }
}
