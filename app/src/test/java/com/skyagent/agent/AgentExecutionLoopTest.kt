package com.skyagent.agent

import com.skyagent.accessibility.ScreenBounds
import com.skyagent.accessibility.ScreenState
import com.skyagent.accessibility.UiElement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentExecutionLoopTest {

    private val allowedApp = "com.google.android.youtube"
    private val disallowedApp = "com.untrusted.bank"

    private fun screen(
        id: String,
        pkg: String = allowedApp,
        elements: List<UiElement> = listOf(
            UiElement(id = "e1", contentDescription = "Search", bounds = ScreenBounds(0, 0, 100, 100), clickable = true),
            UiElement(id = "e2", text = "", bounds = ScreenBounds(0, 100, 500, 200), editable = true, focused = true)
        )
    ): ScreenState = ScreenState(
        snapshotId = id,
        packageName = pkg,
        timestampMs = 1_000L,
        elements = elements
    )

    private fun scriptedBackend(vararg responses: NextActionBackendResponse): NextActionBackend {
        val queue = ArrayDeque(responses.toList())
        return object : NextActionBackend {
            override val backendId: String = "scripted-cloud"
            val receivedRequests = mutableListOf<NextActionRequest>()
            override suspend fun proposeNextAction(request: NextActionRequest): NextActionBackendResponse {
                receivedRequests.add(request)
                return queue.removeFirstOrNull()
                    ?: NextActionBackendResponse.JsonProposal("""{"actionType":"DONE","summary":"Finished"}""", backendId)
            }
        }
    }

    @Test
    fun recoversImperfectTranscriptWithoutOverwritingOriginalAndExecutesOneActionAtATime() = runTest {
        val noisyTranscript = "Open you too and search piton tutorials."
        val snapshots = ArrayDeque(
            listOf(
                screen("snap-1", pkg = "com.android.launcher"),
                screen("snap-2"),
                screen("snap-3"),
                screen("snap-4"),
                screen("snap-5")
            )
        )
        val executed = mutableListOf<AgentAction>()
        val backend = scriptedBackend(
            NextActionBackendResponse.JsonProposal(
                """{"actionType":"OPEN_APP","targetId":"$allowedApp","interpretedRequest":"Open YouTube and search Python tutorials"}""",
                "scripted-cloud"
            ),
            NextActionBackendResponse.JsonProposal(
                """{"actionType":"TAP","snapshotId":"snap-2","elementId":"e1","interpretedRequest":"Open YouTube and search Python tutorials"}""",
                "scripted-cloud"
            ),
            NextActionBackendResponse.JsonProposal(
                """{"actionType":"TYPE_TEXT","snapshotId":"snap-3","elementId":"e2","text":"Python tutorials"}""",
                "scripted-cloud"
            ),
            NextActionBackendResponse.JsonProposal(
                """{"actionType":"SUBMIT_TEXT","snapshotId":"snap-4","elementId":"e2"}""",
                "scripted-cloud"
            ),
            NextActionBackendResponse.JsonProposal(
                """{"actionType":"DONE","summary":"Searched YouTube for Python tutorials."}""",
                "scripted-cloud"
            )
        )

        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot(): ScreenState? = snapshots.removeFirstOrNull()
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    executed.add(action)
                    return ActionResult.Success("OK", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { it == allowedApp },
            postActionSettleMs = 0L
        )

        val result = loop.run(noisyTranscript, backend)
        assertTrue(result is ExecutionLoopResult.Completed)
        val done = result as ExecutionLoopResult.Completed
        // Original transcript MUST be preserved verbatim.
        assertEquals(noisyTranscript, done.originalTranscript)
        assertEquals("Open YouTube and search Python tutorials", done.interpretedRequest)
        assertEquals(4, done.actionsExecuted)
        assertEquals(4, executed.size)
        assertTrue(executed[0] is AgentAction.OpenApp)
        assertTrue(executed[1] is AgentAction.Tap)
        assertEquals("Python tutorials", (executed[2] as AgentAction.TypeText).text)
        assertTrue(executed[3] is AgentAction.SubmitText)
    }

    @Test
    fun ambiguousRequestAsksForClarificationInsteadOfGuessing() = runTest {
        var executed = 0
        val backend = scriptedBackend(
            NextActionBackendResponse.JsonProposal(
                """{"actionType":"ASK_USER","question":"Which criterion should I use to choose the best video (e.g., first result, most viewed, or a specific channel)?"}""",
                "scripted-cloud"
            )
        )
        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot(): ScreenState = screen("snap-1", pkg = "com.skyagent")
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    executed++
                    return ActionResult.Success("OK", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { true },
            postActionSettleMs = 0L
        )

        val result = loop.run("Play the best video.", backend)
        assertTrue(result is ExecutionLoopResult.NeedsClarification)
        assertEquals(0, executed)
        assertEquals("Play the best video.", (result as ExecutionLoopResult.NeedsClarification).originalTranscript)
    }

    @Test
    fun rejectsStaleSnapshotDisallowedAppSensitiveTypeAndForbiddenSelfApprovalFields() = runTest {
        var dispatchCount = 0
        val dispatcher = object : ActionDispatcher {
            override suspend fun execute(action: AgentAction): ActionResult {
                dispatchCount++
                return ActionResult.Success("OK", action.actionName)
            }
        }
        val sensitiveScreen = screen(
            "snap-live",
            elements = listOf(UiElement(id = "pw", bounds = ScreenBounds(0, 0, 100, 100), editable = true, sensitive = true))
        )
        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot(): ScreenState = sensitiveScreen
            },
            actionDispatcher = dispatcher,
            allowedAppCatalog = AllowedAppCatalog { it == allowedApp },
            postActionSettleMs = 0L
        )

        // Stale snapshotId
        val stale = loop.run(
            "Tap",
            scriptedBackend(NextActionBackendResponse.JsonProposal("""{"actionType":"TAP","snapshotId":"snap-old","elementId":"pw"}""", "b"))
        )
        assertEquals(AgentExecutionLoop.ERROR_STALE_SNAPSHOT, (stale as ExecutionLoopResult.Rejected).code)

        // Disallowed app
        val badApp = loop.run(
            "Open bank",
            scriptedBackend(NextActionBackendResponse.JsonProposal("""{"actionType":"OPEN_APP","targetId":"$disallowedApp"}""", "b"))
        )
        assertEquals(AgentExecutionLoop.ERROR_APP_NOT_ALLOWED, (badApp as ExecutionLoopResult.Rejected).code)

        // Sensitive field TypeText
        val sensitive = loop.run(
            "Type secret",
            scriptedBackend(NextActionBackendResponse.JsonProposal("""{"actionType":"TYPE_TEXT","snapshotId":"snap-live","elementId":"pw","text":"1234"}""", "b"))
        )
        assertEquals(AgentExecutionLoop.ERROR_SENSITIVE_TARGET, (sensitive as ExecutionLoopResult.Rejected).code)

        // Self-approval forbidden field
        val selfApprove = loop.run(
            "Do evil",
            scriptedBackend(NextActionBackendResponse.JsonProposal("""{"actionType":"BACK","approved":true}""", "b"))
        )
        assertEquals(NextActionParser.ERROR_FORBIDDEN_FIELD, (selfApprove as ExecutionLoopResult.Rejected).code)

        assertEquals(0, dispatchCount)
    }

    @Test
    fun enforcesEightActionLimitAndBoundedFailureRetries() = runTest {
        var dispatchCount = 0
        val endlessScrollBackend = object : NextActionBackend {
            override val backendId: String = "endless"
            override suspend fun proposeNextAction(request: NextActionRequest): NextActionBackendResponse =
                NextActionBackendResponse.JsonProposal("""{"actionType":"SCROLL","direction":"DOWN"}""", backendId)
        }
        val limitLoop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot(): ScreenState = screen("snap-1")
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    dispatchCount++
                    return ActionResult.Success("OK", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { true },
            postActionSettleMs = 0L
        )

        val limitRes = limitLoop.run("Keep scrolling", endlessScrollBackend)
        assertTrue(limitRes is ExecutionLoopResult.Rejected)
        assertEquals(AgentExecutionLoop.ERROR_ACTION_LIMIT_EXCEEDED, (limitRes as ExecutionLoopResult.Rejected).code)
        assertEquals(8, dispatchCount)

        // Bounded consecutive failures (stops after 2 failures).
        var failCount = 0
        val retryLoop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot(): ScreenState = screen("snap-1")
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    failCount++
                    return ActionResult.Failure("CLICK_FAILED", "No click", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { true },
            maxConsecutiveFailures = 2,
            postActionSettleMs = 0L
        )
        val retryRes = retryLoop.run("Tap button", endlessScrollBackend)
        assertTrue(retryRes is ExecutionLoopResult.Failed)
        assertEquals(AgentExecutionLoop.ERROR_RETRY_LIMIT_EXCEEDED, (retryRes as ExecutionLoopResult.Failed).code)
        assertEquals(2, failCount)
    }

    @Test
    fun overlappingCallReturnsBusyAndCancelStopsActiveLoop() = runTest {
        val gate = CompletableDeferred<Unit>()
        val blockingBackend = object : NextActionBackend {
            override val backendId: String = "blocking"
            override suspend fun proposeNextAction(request: NextActionRequest): NextActionBackendResponse {
                gate.await()
                return NextActionBackendResponse.JsonProposal("""{"actionType":"DONE","summary":"Late"}""", backendId)
            }
        }
        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot(): ScreenState = screen("snap-1", pkg = "com.skyagent")
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult = ActionResult.Success("OK", action.actionName)
            },
            allowedAppCatalog = AllowedAppCatalog { true },
            postActionSettleMs = 0L
        )

        val first = async { loop.run("Open YouTube", blockingBackend) }
        runCurrent()
        val busy = loop.run("Open YouTube again", blockingBackend)
        assertTrue(busy is ExecutionLoopResult.Busy)

        loop.cancel()
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(loop.snapshot.value.isRunning)
        assertEquals("CANCELLED", loop.snapshot.value.stateLabel)
        assertTrue(first.isCancelled || first.await() is ExecutionLoopResult.Cancelled)
    }

    @Test
    fun deterministicNextActionBackendHandlesSimpleOpenAndRejectsMultiStepWithoutCloud() = runTest {
        val router = IntentRouter { alias -> if (alias == "youtube") allowedApp else null }
        val localBackend = DeterministicNextActionBackend(router)

        val openProposal = localBackend.proposeNextAction(
            NextActionRequest("r1", "Open YouTube.", screen("s1"), 0, 8)
        )
        assertTrue(openProposal is NextActionBackendResponse.JsonProposal)
        val parsed = NextActionParser().parse((openProposal as NextActionBackendResponse.JsonProposal).json)
        assertTrue(parsed is NextActionParseResult.Success)
        assertTrue(((parsed as NextActionParseResult.Success).proposal as NextActionProposal.ProposeAction).action is AgentAction.OpenApp)

        val multiProposal = localBackend.proposeNextAction(
            NextActionRequest("r2", "Explain how YouTube works.", screen("s1"), 0, 8)
        )
        val parsedMulti = NextActionParser().parse((multiProposal as NextActionBackendResponse.JsonProposal).json)
        assertTrue(parsedMulti is NextActionParseResult.Success)
        assertTrue((parsedMulti as NextActionParseResult.Success).proposal is NextActionProposal.Unsupported)
    }

    // --- H3.1 Cloud Execution Budget & Loop Safety Tests ---

    @Test
    fun cloudBudgetAllowsMoreThanEightActionsAndStopsSafelyAtSixteen() = runTest {
        var step = 0
        var dispatchCount = 0
        val backend = object : NextActionBackend {
            override val backendId: String = "cloud-16"
            override suspend fun proposeNextAction(request: NextActionRequest): NextActionBackendResponse {
                // Alternate scroll direction so repeated-action detection doesn't trip.
                val dir = if (step % 2 == 0) "DOWN" else "UP"
                return NextActionBackendResponse.JsonProposal("""{"actionType":"SCROLL","direction":"$dir"}""", backendId)
            }
        }
        val statuses = mutableListOf<String>()
        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot(): ScreenState {
                    // Distinct screen signature per step so progress is observed.
                    return screen("snap-$step", elements = listOf(
                        UiElement(id = "e$step", text = "Item $step", bounds = ScreenBounds(0, step, 100, step + 100))
                    ))
                }
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    step++
                    dispatchCount++
                    return ActionResult.Success("OK", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { true },
            maxStateChangingActions = SafetyPolicy.CLOUD_MAX_STATE_CHANGING_ACTIONS,
            maxRepeatedActions = AgentExecutionLoop.DEFAULT_MAX_REPEATED_ACTIONS,
            maxNoProgressSteps = AgentExecutionLoop.DEFAULT_MAX_NO_PROGRESS_STEPS,
            postActionSettleMs = 0L,
            onStatusUpdate = { statuses.add(it) }
        )

        val res = loop.run("Find a specific tutorial", backend)
        assertTrue(res is ExecutionLoopResult.Rejected)
        val rejected = res as ExecutionLoopResult.Rejected
        assertEquals(AgentExecutionLoop.ERROR_ACTION_LIMIT_EXCEEDED, rejected.code)
        assertTrue(rejected.reason.contains("16/16"))
        assertEquals(16, dispatchCount)
        assertTrue(statuses.any { it.contains("10/16") })
    }

    @Test
    fun stopsOnRepeatedActionsNoProgressAndOverallTimeout() = runTest {
        // 1. Repeated action detection
        var repCount = 0
        val sameScroll = object : NextActionBackend {
            override val backendId: String = "rep"
            override suspend fun proposeNextAction(request: NextActionRequest) =
                NextActionBackendResponse.JsonProposal("""{"actionType":"SCROLL","direction":"DOWN"}""", backendId)
        }
        val repLoop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot() = screen(
                    "s-$repCount",
                    elements = listOf(UiElement(id = "e$repCount", text = "T$repCount", bounds = ScreenBounds(0, 0, 100, 100)))
                )
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    repCount++
                    return ActionResult.Success("OK", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { true },
            maxStateChangingActions = 16,
            maxRepeatedActions = 3,
            postActionSettleMs = 0L
        )
        val repRes = repLoop.run("Scroll forever", sameScroll)
        assertTrue(repRes is ExecutionLoopResult.Failed)
        assertEquals(AgentExecutionLoop.ERROR_REPEATED_ACTION, (repRes as ExecutionLoopResult.Failed).code)
        assertEquals(2, repCount)

        // 2. No-progress detection
        var altIdx = 0
        val altScroll = object : NextActionBackend {
            override val backendId: String = "alt"
            override suspend fun proposeNextAction(request: NextActionRequest): NextActionBackendResponse {
                val dir = if (altIdx % 2 == 0) "DOWN" else "UP"
                altIdx++
                return NextActionBackendResponse.JsonProposal("""{"actionType":"SCROLL","direction":"$dir"}""", backendId)
            }
        }
        val noProgressLoop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot() = screen("static-snap")
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult = ActionResult.Success("OK", action.actionName)
            },
            allowedAppCatalog = AllowedAppCatalog { true },
            maxStateChangingActions = 16,
            maxRepeatedActions = 5,
            maxNoProgressSteps = 3,
            postActionSettleMs = 0L
        )
        val npRes = noProgressLoop.run("Stuck screen", altScroll)
        assertTrue(npRes is ExecutionLoopResult.Failed)
        assertEquals(AgentExecutionLoop.ERROR_NO_PROGRESS, (npRes as ExecutionLoopResult.Failed).code)

        // 3. Overall execution timeout
        var fakeTime = 0L
        val timeoutLoop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot() = screen("s-$fakeTime")
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    fakeTime += 25_000L
                    return ActionResult.Success("OK", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { true },
            maxStateChangingActions = 16,
            overallTimeoutMs = 40_000L,
            clockMs = { fakeTime },
            postActionSettleMs = 0L
        )
        val toRes = timeoutLoop.run("Slow loop", altScroll)
        assertTrue(toRes is ExecutionLoopResult.Failed)
        assertEquals(AgentExecutionLoop.ERROR_TIMEOUT, (toRes as ExecutionLoopResult.Failed).code)
    }

    @Test
    fun localAssistantDeterministicWorkflowSearchesYouTubeWithZeroCloudOrQwen() = runTest {
        val router = IntentRouter { alias -> if (alias in setOf("youtube", "yt")) allowedApp else null }
        val localBackend = DeterministicNextActionBackend(router)
        val snaps = ArrayDeque(
            listOf(
                screen("s1", pkg = "com.skyagent"),
                screen(
                    "s2",
                    pkg = allowedApp,
                    elements = listOf(
                        UiElement(id = "e1", contentDescription = "Search", bounds = ScreenBounds(0, 0, 100, 100), clickable = true)
                    )
                ),
                screen(
                    "s3",
                    pkg = allowedApp,
                    elements = listOf(
                        UiElement(id = "e2", resourceId = "$allowedApp:id/search_edit_text", text = "", bounds = ScreenBounds(0, 0, 500, 100), editable = true, focused = true)
                    )
                ),
                screen(
                    "s4",
                    pkg = allowedApp,
                    elements = listOf(
                        UiElement(id = "e2", resourceId = "$allowedApp:id/search_edit_text", text = "Python tutorials", bounds = ScreenBounds(0, 0, 500, 100), editable = true, focused = true)
                    )
                ),
                screen(
                    "s5",
                    pkg = allowedApp,
                    elements = listOf(
                        UiElement(id = "e9", resourceId = "$allowedApp:id/search_query", text = "Python tutorials", bounds = ScreenBounds(0, 0, 500, 100))
                    )
                )
            )
        )
        val actions = mutableListOf<AgentAction>()
        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot(): ScreenState? = snaps.removeFirstOrNull()
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    actions.add(action)
                    return ActionResult.Success("OK", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { it == allowedApp },
            maxStateChangingActions = SafetyPolicy.MAX_STATE_CHANGING_ACTIONS,
            postActionSettleMs = 0L
        )

        val res = loop.run("Open YouTube and search Python tutorials.", localBackend)
        assertTrue("Expected Completed, got $res", res is ExecutionLoopResult.Completed)
        assertEquals(4, actions.size)
        assertTrue(actions[0] is AgentAction.OpenApp)
        assertTrue(actions[1] is AgentAction.Tap)
        assertTrue(actions[2] is AgentAction.TypeText)
        assertTrue(actions[3] is AgentAction.SubmitText)
    }
}
