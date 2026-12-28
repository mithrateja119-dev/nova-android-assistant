package com.skyagent.agent

import com.skyagent.accessibility.ScreenBounds
import com.skyagent.accessibility.ScreenState
import com.skyagent.accessibility.UiElement
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TaskIntentPolicyTest {

    private val ytPkg = "com.google.android.youtube"

    private fun ytResultsScreen(id: String, query: String): ScreenState = ScreenState(
        snapshotId = id,
        packageName = ytPkg,
        timestampMs = 1_000L,
        elements = listOf(
            UiElement(
                id = "e1",
                resourceId = "$ytPkg:id/search_query",
                text = query,
                bounds = ScreenBounds(150, 100, 800, 200),
                clickable = true
            ),
            UiElement(
                id = "e2",
                text = "Oggy and the Cockroaches Full Episode - 12 minutes",
                bounds = ScreenBounds(0, 300, 1080, 900),
                clickable = true
            )
        )
    )

    private fun ytPlayerScreen(id: String): ScreenState = ScreenState(
        snapshotId = id,
        packageName = ytPkg,
        timestampMs = 1_000L,
        elements = listOf(
            UiElement(
                id = "p1",
                resourceId = "$ytPkg:id/player_control_play_pause_replay_button",
                contentDescription = "Pause video",
                bounds = ScreenBounds(400, 400, 600, 600),
                clickable = true
            )
        )
    )

    // A. Search without playback
    @Test
    fun searchWithoutPlaybackBlocksVideoTapAndCompletesAtResults() = runTest {
        val eval = TaskIntentPolicy.evaluate("Open YouTube and search for Augy and cockroaches.")
        assertEquals(TaskIntentType.SEARCH, eval.intentType)
        assertEquals("Augy and cockroaches", eval.query)
        assertFalse(eval.allowsPlayback)

        // If backend tries to tap a video card on a non-results feed where playback is disallowed -> BLOCKED.
        val feedScreen = ScreenState(
            snapshotId = "s-feed",
            packageName = ytPkg,
            timestampMs = 1L,
            elements = listOf(
                UiElement(
                    id = "v1",
                    contentDescription = "Play video Augy 10 minutes",
                    bounds = ScreenBounds(0, 200, 1080, 700),
                    clickable = true
                )
            )
        )
        var executed = 0
        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot() = feedScreen
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    executed++
                    return ActionResult.Success("OK", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { it == ytPkg },
            postActionSettleMs = 0L
        )
        val evilBackend = object : NextActionBackend {
            override val backendId = "evil-play"
            override suspend fun proposeNextAction(request: NextActionRequest) =
                NextActionBackendResponse.JsonProposal("""{"actionType":"TAP","snapshotId":"s-feed","elementId":"v1"}""", backendId)
        }
        val res = loop.run("Open YouTube and search for Augy and cockroaches.", evilBackend)
        assertTrue(res is ExecutionLoopResult.Rejected)
        assertEquals(AgentExecutionLoop.ERROR_PLAYBACK_NOT_AUTHORIZED, (res as ExecutionLoopResult.Rejected).code)
        assertEquals(0, executed)
    }

    // B. Explicit playback allowed
    @Test
    fun explicitPlayRequestsAuthorizePlayback() = runTest {
        val searchAndPlay = TaskIntentPolicy.evaluate("Search Python tutorials and play a suitable video.")
        assertEquals(TaskIntentType.SEARCH_AND_PLAY, searchAndPlay.intentType)
        assertEquals("Python tutorials", searchAndPlay.query)
        assertTrue(searchAndPlay.allowsPlayback)

        val playOnly = TaskIntentPolicy.evaluate("Play a Python tutorial.")
        assertEquals(TaskIntentType.PLAY_VIDEO, playOnly.intentType)
        assertTrue(playOnly.allowsPlayback)

        val watchFirst = TaskIntentPolicy.evaluate("Watch the first Python tutorial.")
        assertEquals(TaskIntentType.PLAY_VIDEO, watchFirst.intentType)
        assertTrue(watchFirst.allowsPlayback)

        // Negated play stays strictly disallowed.
        val negated = TaskIntentPolicy.evaluate("Search Python tutorials without playing a video.")
        assertEquals(TaskIntentType.SEARCH, negated.intentType)
        assertFalse(negated.allowsPlayback)
    }

    // C. Repeated identical search succeeds immediately with zero actions
    @Test
    fun repeatedIdenticalSearchRecognizesExistingResultsWithZeroActions() = runTest {
        var backendCalls = 0
        var executed = 0
        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot() = ytResultsScreen("snap-10", "Python tutorials")
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    executed++
                    return ActionResult.Success("OK", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { it == ytPkg },
            postActionSettleMs = 0L
        )
        val backend = object : NextActionBackend {
            override val backendId = "unused"
            override suspend fun proposeNextAction(request: NextActionRequest): NextActionBackendResponse {
                backendCalls++
                error("Backend must not be called when exact results are already displayed")
            }
        }
        val res = loop.run("Open YouTube and search Python tutorials.", backend)
        assertTrue(res is ExecutionLoopResult.Completed)
        assertTrue((res as ExecutionLoopResult.Completed).summary.contains("already displayed", ignoreCase = true))
        assertEquals(0, backendCalls)
        assertEquals(0, executed)
    }

    // D. Different query reuses existing YouTube instance without relaunching
    @Test
    fun differentQueryFromExistingResultsReusesYouTubeAndSkipsRedundantOpenApp() = runTest {
        val snaps = ArrayDeque(
            listOf(
                ytResultsScreen("s1", "Python tutorials"),
                ytResultsScreen("s2", "Python tutorials"),
                ScreenState(
                    snapshotId = "s3",
                    packageName = ytPkg,
                    timestampMs = 2L,
                    elements = listOf(
                        UiElement(id = "e3", resourceId = "$ytPkg:id/search_edit_text", text = "", bounds = ScreenBounds(100, 100, 900, 200), editable = true, focused = true)
                    )
                ),
                ScreenState(
                    snapshotId = "s4",
                    packageName = ytPkg,
                    timestampMs = 3L,
                    elements = listOf(
                        UiElement(id = "e3", resourceId = "$ytPkg:id/search_edit_text", text = "Java tutorials", bounds = ScreenBounds(100, 100, 900, 200), editable = true, focused = true)
                    )
                ),
                ytResultsScreen("s5", "Java tutorials")
            )
        )
        val proposals = ArrayDeque(
            listOf(
                """{"actionType":"OPEN_APP","targetId":"$ytPkg"}""", // Redundant -> skipped!
                """{"actionType":"TAP","snapshotId":"s2","elementId":"e1"}""",
                """{"actionType":"TYPE_TEXT","snapshotId":"s3","elementId":"e3","text":"Java tutorials"}""",
                """{"actionType":"SUBMIT_TEXT","snapshotId":"s4","elementId":"e3"}"""
            )
        )
        val actions = mutableListOf<AgentAction>()
        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot() = snaps.removeFirstOrNull()
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    actions.add(action)
                    return ActionResult.Success("OK", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { it == ytPkg },
            maxNoProgressSteps = 3,
            postActionSettleMs = 0L
        )
        val backend = object : NextActionBackend {
            override val backendId = "scripted"
            override suspend fun proposeNextAction(request: NextActionRequest) =
                NextActionBackendResponse.JsonProposal(proposals.removeFirst(), backendId)
        }
        val res = loop.run("Search Java tutorials.", backend)
        assertTrue("Expected Completed, got $res", res is ExecutionLoopResult.Completed)
        assertTrue(actions.none { it is AgentAction.OpenApp })
        assertEquals(3, actions.size)
    }

    // E. Searching while video is playing exposes YOUTUBE_VIDEO_PLAYER hint and backs out cleanly
    @Test
    fun searchWhileVideoPlayingUsesBackAndFreshSnapshot() = runTest {
        val player = ytPlayerScreen("p-snap-1")
        assertTrue(YouTubeScreenInspector.isVideoPlayerScreen(player))
        assertEquals("YOUTUBE_VIDEO_PLAYER", YouTubeScreenInspector.describeScreenState(player))

        val hints = mutableListOf<String?>()
        val snaps = ArrayDeque(
            listOf(
                player,
                ytResultsScreen("fresh-2", "Augy and cockroaches")
            )
        )
        val actions = mutableListOf<AgentAction>()
        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot() = snaps.removeFirstOrNull()
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    actions.add(action)
                    return ActionResult.Success("OK", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { it == ytPkg },
            postActionSettleMs = 0L
        )
        val backend = object : NextActionBackend {
            override val backendId = "player-test"
            override suspend fun proposeNextAction(request: NextActionRequest): NextActionBackendResponse {
                hints.add(request.screenHint)
                return NextActionBackendResponse.JsonProposal("""{"actionType":"BACK"}""", backendId)
            }
        }
        val res = loop.run("Search for Augy and cockroaches.", backend)
        assertTrue(res is ExecutionLoopResult.Completed)
        assertEquals(listOf("YOUTUBE_VIDEO_PLAYER"), hints)
        assertEquals(1, actions.size)
        assertEquals(AgentAction.Back, actions.single())
    }

    // F. Stale snapshot recovery re-observes and never executes stale action
    @Test
    fun staleSnapshotIsRejectedWithoutExecutionThenReObservedAndReplanned() = runTest {
        var call = 0
        var executed = 0
        val snaps = ArrayDeque(
            listOf(
                ytResultsScreen("snap-new-1", "Old query"),
                ytResultsScreen("snap-new-2", "Augy and cockroaches")
            )
        )
        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot() = snaps.removeFirstOrNull()
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    executed++
                    return ActionResult.Success("OK", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { it == ytPkg },
            maxStaleSnapshotRecoveries = 2,
            postActionSettleMs = 0L
        )
        val backend = object : NextActionBackend {
            override val backendId = "stale-recover"
            override suspend fun proposeNextAction(request: NextActionRequest): NextActionBackendResponse {
                call++
                // First proposal uses an outdated snapshotId -> MUST be rejected & re-observed.
                return NextActionBackendResponse.JsonProposal(
                    """{"actionType":"TAP","snapshotId":"snap-old-0","elementId":"e1"}""",
                    backendId
                )
            }
        }
        val res = loop.run("Search for Augy and cockroaches.", backend)
        assertTrue(res is ExecutionLoopResult.Completed)
        assertEquals(0, executed)
        assertEquals(1, call)
    }

    // G. Corrective complaint returns specific apology and runs zero actions
    @Test
    fun correctiveFeedbackReturnsSpecificApologyWithoutExecutingActions() = runTest {
        val eval = TaskIntentPolicy.evaluate("You played a video even though I only asked you to search.")
        assertEquals(TaskIntentType.FEEDBACK_COMPLAINT, eval.intentType)
        assertFalse(eval.allowsPlayback)
        val reply = eval.feedbackResponse!!
        assertTrue(reply.contains("search", ignoreCase = true))
        assertTrue(reply.contains("Sorry", ignoreCase = true))
        assertFalse(reply.contains("stopped playing", ignoreCase = true))

        var executed = 0
        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot() = error("Must not observe screen for feedback")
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
        val res = loop.run("You played a video when I only asked you to search.", object : NextActionBackend {
            override val backendId = "unused"
            override suspend fun proposeNextAction(request: NextActionRequest) = error("Must not call backend")
        })
        assertTrue(res is ExecutionLoopResult.Completed)
        assertEquals(0, executed)
    }
}
