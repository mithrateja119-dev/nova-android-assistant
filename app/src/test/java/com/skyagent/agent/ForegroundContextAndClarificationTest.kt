package com.skyagent.agent

import com.skyagent.accessibility.ObservedAppTracker
import com.skyagent.accessibility.ScreenBounds
import com.skyagent.accessibility.ScreenState
import com.skyagent.accessibility.UiElement
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundContextAndClarificationTest {

    private val youtubePkg = "com.google.android.youtube"
    private val chromePkg = "com.android.chrome"
    private val unknownPkg = "com.example.otherbrowser"
    private val novaPkg = "com.skyagent"
    private val sysUiPkg = "com.android.systemui"
    private val launcherPkg = "com.sec.android.app.launcher"
    private val launcherHomeClass = "com.sec.android.app.launcher.Launcher"
    private val launcherRecentsClass = "com.android.quickstep.RecentsActivity"
    private val samsungKeyboardPkg = "com.samsung.android.honeyboard"

    private val router = IntentRouter { alias ->
        when (alias) {
            "youtube", "yt" -> youtubePkg
            else -> null
        }
    }

    private fun newCoordinator(
        tracker: ObservedAppTracker,
        session: AgentSession = AgentSession("s-fg"),
        logs: MutableList<String> = mutableListOf()
    ): AgentCoordinator = AgentCoordinator(
        session = session,
        intentRouter = router,
        actionPlanner = ActionPlanner(DeterministicPlanningBackend()),
        actionParser = ActionParser(),
        safetyGate = SafetyGate(AllowedAppCatalog { it == youtubePkg }),
        observedAppContextProvider = { tracker.observedExternalApp },
        foregroundPackageProvider = { tracker.rawActivePackage },
        diagnosticLogger = { logs.add(it) }
    )

    // --- Required Test 1 ---
    @Test
    fun youTubeForegroundRetainedAcrossNovaAndSystemUiMicEvents() {
        val tracker = ObservedAppTracker()
        assertTrue(tracker.onPackageObserved(youtubePkg, "WINDOW_STATE_CHANGED", 1_000L))
        assertEquals(youtubePkg, tracker.observedExternalApp?.packageName)
        assertFalse(tracker.observedExternalApp!!.retainedThroughTransient)

        assertTrue(tracker.onPackageObserved(novaPkg, "WINDOW_STATE_CHANGED", 1_100L))
        assertEquals(youtubePkg, tracker.observedExternalApp?.packageName)
        assertTrue(tracker.observedExternalApp!!.retainedThroughTransient)

        // Second consecutive transient event keeps YouTube retained.
        assertFalse(tracker.onPackageObserved(sysUiPkg, "WINDOW_STATE_CHANGED", 1_200L))
        assertEquals(sysUiPkg, tracker.rawActivePackage)
        assertEquals(youtubePkg, tracker.observedExternalApp?.packageName)
        assertTrue(tracker.observedExternalApp!!.retainedThroughTransient)
        assertEquals("WINDOW_STATE_CHANGED", tracker.observedExternalApp?.source)
        assertEquals(1_000L, tracker.observedExternalApp?.timestampMs)
    }

    // --- Required Test 2 ---
    @Test
    fun chromeSupersedesPreviousYouTubeContextImmediately() {
        val tracker = ObservedAppTracker()
        tracker.onPackageObserved(youtubePkg, "WINDOW_STATE_CHANGED", 1_000L)
        tracker.onPackageObserved(chromePkg, "WINDOW_STATE_CHANGED", 2_000L)

        val observed = tracker.observedExternalApp
        assertEquals(chromePkg, observed?.packageName)
        assertEquals(2_000L, observed?.timestampMs)
        assertFalse(observed!!.retainedThroughTransient)
    }

    // --- Required Test 3 ---
    @Test
    fun chromeForegroundRetainedAcrossNovaAndSystemUiMicEvents() {
        val tracker = ObservedAppTracker()
        tracker.onPackageObserved(youtubePkg, "WINDOW_STATE_CHANGED", 1_000L)
        tracker.onPackageObserved(chromePkg, "WINDOW_STATE_CHANGED", 2_000L)
        tracker.onPackageObserved(novaPkg, "WINDOW_STATE_CHANGED", 2_500L)
        tracker.onPackageObserved(sysUiPkg, "WINDOW_STATE_CHANGED", 3_000L)

        val observed = tracker.observedExternalApp
        assertEquals(chromePkg, observed?.packageName)
        assertTrue(observed!!.retainedThroughTransient)
    }

    // --- Required Test 4 ---
    @Test
    fun chromeForegroundSearchPythonTutorialsIsRejectedByAllowlistWithNoYouTubeLaunch() = runTest {
        val tracker = ObservedAppTracker()
        val logs = mutableListOf<String>()
        val coordinator = newCoordinator(tracker, logs = logs)

        // Prior authorized YouTube task exists in lastValidatedTargetAppId.
        val openYt = coordinator.submitAcceptedTranscript("Open YouTube.", TranscriptSource.VOICE_ACCEPTED, 1_000L)
        assertTrue(openYt is CoordinatorResult.PlanReady)
        assertEquals(youtubePkg, coordinator.lastValidatedTargetAppId)

        // User opens YouTube, then switches to Chrome, then returns to Nova and speaks while SystemUI dot fires.
        tracker.onPackageObserved(youtubePkg, "WINDOW_STATE_CHANGED", 1_500L)
        tracker.onPackageObserved(chromePkg, "WINDOW_STATE_CHANGED", 2_000L)
        tracker.onPackageObserved(novaPkg, "WINDOW_STATE_CHANGED", 2_500L)
        tracker.onPackageObserved(sysUiPkg, "WINDOW_STATE_CHANGED", 3_000L)

        val result = coordinator.submitAcceptedTranscript("Search Python tutorials.", TranscriptSource.VOICE_ACCEPTED, 3_500L)
        assertTrue("Expected Rejected(APP_NOT_ALLOWED), got $result", result is CoordinatorResult.Rejected)
        val rejected = result as CoordinatorResult.Rejected
        assertEquals(SafetyGate.ERROR_APP_NOT_ALLOWED, rejected.code)
        assertTrue("Rejection reason must identify Chrome: ${rejected.reason}", rejected.reason.contains(chromePkg))
        assertTrue(
            logs.any {
                it.contains("observedApp=$chromePkg") &&
                    it.contains("contextForeground=$chromePkg") &&
                    it.contains("lastValidatedTarget=$youtubePkg")
            }
        )

        // Verify live local next-action backend also refuses and NEVER proposes OPEN_APP YouTube.
        val localBackend = DeterministicNextActionBackend(
            intentRouter = router,
            sessionContextAppProvider = { tracker.observedExternalApp?.packageName }
        )
        val liveRes = localBackend.proposeNextAction(
            NextActionRequest(
                requestId = "r-chrome",
                originalTranscript = "Search Python tutorials.",
                screenState = ScreenState("snap-1", novaPkg, 3_600L, emptyList()),
                actionsExecuted = 0,
                maxActions = 8
            )
        )
        val parsed = NextActionParser().parse((liveRes as NextActionBackendResponse.JsonProposal).json)
        val proposal = (parsed as NextActionParseResult.Success).proposal
        assertTrue("Expected Unsupported, got $proposal", proposal is NextActionProposal.Unsupported)
        assertTrue((proposal as NextActionProposal.Unsupported).reason.contains(chromePkg))
    }

    // --- Required Test 5 ---
    @Test
    fun youTubeForegroundSearchPythonTutorialsRunsLocalYouTubeSearch() = runTest {
        val tracker = ObservedAppTracker()
        tracker.onPackageObserved(youtubePkg, "WINDOW_STATE_CHANGED", 1_000L)
        tracker.onPackageObserved(novaPkg, "WINDOW_STATE_CHANGED", 1_500L)
        tracker.onPackageObserved(sysUiPkg, "WINDOW_STATE_CHANGED", 2_000L)

        val coordinator = newCoordinator(tracker)
        val result = coordinator.submitAcceptedTranscript("Search Python tutorials.", TranscriptSource.VOICE_ACCEPTED, 2_100L)
        assertTrue("Expected PlanReady, got $result", result is CoordinatorResult.PlanReady)
        assertEquals(youtubePkg, (result as CoordinatorResult.PlanReady).plan.targetAppId)

        val localBackend = DeterministicNextActionBackend(
            intentRouter = router,
            sessionContextAppProvider = { tracker.observedExternalApp?.packageName }
        )
        val liveRes = localBackend.proposeNextAction(
            NextActionRequest(
                requestId = "r-yt",
                originalTranscript = "Search Python tutorials.",
                screenState = ScreenState("snap-1", novaPkg, 2_200L, emptyList()),
                actionsExecuted = 0,
                maxActions = 8
            )
        )
        val parsed = NextActionParser().parse((liveRes as NextActionBackendResponse.JsonProposal).json)
        val proposal = (parsed as NextActionParseResult.Success).proposal as NextActionProposal.ProposeAction
        val openAction = proposal.action as AgentAction.OpenApp
        assertEquals(youtubePkg, openAction.targetId)
    }

    // --- Required Test 6 ---
    @Test
    fun explicitOpenYouTubeAndSearchOverridesChromeForegroundContext() = runTest {
        val tracker = ObservedAppTracker()
        tracker.onPackageObserved(chromePkg, "WINDOW_STATE_CHANGED", 1_000L)
        tracker.onPackageObserved(novaPkg, "WINDOW_STATE_CHANGED", 1_500L)

        val coordinator = newCoordinator(tracker)
        val result = coordinator.submitAcceptedTranscript(
            "Open YouTube and search Python tutorials.",
            TranscriptSource.VOICE_ACCEPTED,
            2_000L
        )
        assertTrue("Expected PlanReady for explicit YouTube command, got $result", result is CoordinatorResult.PlanReady)
        assertEquals(youtubePkg, (result as CoordinatorResult.PlanReady).plan.targetAppId)

        val localBackend = DeterministicNextActionBackend(
            intentRouter = router,
            sessionContextAppProvider = { tracker.observedExternalApp?.packageName }
        )
        val liveRes = localBackend.proposeNextAction(
            NextActionRequest(
                requestId = "r-explicit",
                originalTranscript = "Open YouTube and search Python tutorials.",
                screenState = ScreenState("snap-1", chromePkg, 2_100L, emptyList()),
                actionsExecuted = 0,
                maxActions = 8
            )
        )
        val parsed = NextActionParser().parse((liveRes as NextActionBackendResponse.JsonProposal).json)
        val proposal = (parsed as NextActionParseResult.Success).proposal as NextActionProposal.ProposeAction
        assertEquals(youtubePkg, (proposal.action as AgentAction.OpenApp).targetId)
    }

    // --- Required Test 7 ---
    @Test
    fun unknownForegroundAppNeverFallsBackToPreviouslyAuthorizedYouTube() = runTest {
        val tracker = ObservedAppTracker()
        val coordinator = newCoordinator(tracker)

        val openYt = coordinator.submitAcceptedTranscript("Open YouTube.", TranscriptSource.VOICE_ACCEPTED, 1_000L)
        assertTrue(openYt is CoordinatorResult.PlanReady)
        assertEquals(youtubePkg, coordinator.lastValidatedTargetAppId)

        tracker.onPackageObserved(unknownPkg, "WINDOW_STATE_CHANGED", 2_000L)
        tracker.onPackageObserved(novaPkg, "WINDOW_STATE_CHANGED", 2_500L)

        val result = coordinator.submitAcceptedTranscript("Search for Python tutorials.", TranscriptSource.VOICE_ACCEPTED, 3_000L)
        assertTrue("Expected Rejected(APP_NOT_ALLOWED), got $result", result is CoordinatorResult.Rejected)
        assertEquals(SafetyGate.ERROR_APP_NOT_ALLOWED, (result as CoordinatorResult.Rejected).code)
        assertTrue(result.reason.contains(unknownPkg))
    }

    // --- Required Test 8 ---
    @Test
    fun noForegroundAppContextProducesPreciseClarificationEvenAfterPriorYouTubePlan() = runTest {
        val tracker = ObservedAppTracker()
        val coordinator = newCoordinator(tracker)

        // Prior validated target exists, but NO external app event was ever observed.
        val openYt = coordinator.submitAcceptedTranscript("Open YouTube.", TranscriptSource.VOICE_ACCEPTED, 1_000L)
        assertTrue(openYt is CoordinatorResult.PlanReady)
        assertEquals(youtubePkg, coordinator.lastValidatedTargetAppId)

        // Transient self/system events alone still leave observedExternalApp == null.
        tracker.onPackageObserved(novaPkg, "WINDOW_STATE_CHANGED", 1_100L)
        tracker.onPackageObserved(sysUiPkg, "WINDOW_STATE_CHANGED", 1_200L)
        assertNull(tracker.observedExternalApp)

        val result = coordinator.submitAcceptedTranscript("Search for Python tutorials.", TranscriptSource.VOICE_ACCEPTED, 1_300L)
        assertTrue("Expected NeedsClarification, got $result", result is CoordinatorResult.NeedsClarification)
        assertTrue((result as CoordinatorResult.NeedsClarification).question.isNotBlank())
    }

    // --- Required Test 9 ---
    @Test
    fun transientNovaAndSystemUiEventsNeverPermanentlyAlterExternalContext() {
        val tracker = ObservedAppTracker()
        tracker.onPackageObserved(chromePkg, "WINDOW_STATE_CHANGED", 100L)

        repeat(5) { idx ->
            tracker.onPackageObserved(novaPkg, "WINDOW_STATE_CHANGED", 200L + idx * 10)
            tracker.onPackageObserved(sysUiPkg, "WINDOW_STATE_CHANGED", 205L + idx * 10)
            assertEquals(chromePkg, tracker.observedExternalApp?.packageName)
            assertTrue(tracker.observedExternalApp!!.retainedThroughTransient)
        }
    }

    // --- Required Test 10 ---
    @Test
    fun newerGenuineExternalAppAlwaysSupersedesPreviousContext() {
        val tracker = ObservedAppTracker()
        tracker.onPackageObserved(youtubePkg, "WINDOW_STATE_CHANGED", 1_000L)
        assertEquals(youtubePkg, tracker.observedExternalApp?.packageName)

        tracker.onPackageObserved(novaPkg, "WINDOW_STATE_CHANGED", 1_100L)
        tracker.onPackageObserved(chromePkg, "WINDOW_STATE_CHANGED", 2_000L)
        assertEquals(chromePkg, tracker.observedExternalApp?.packageName)
        assertFalse(tracker.observedExternalApp!!.retainedThroughTransient)

        tracker.onPackageObserved(sysUiPkg, "WINDOW_STATE_CHANGED", 2_100L)
        tracker.onPackageObserved(unknownPkg, "WINDOW_STATE_CHANGED", 3_000L)
        assertEquals(unknownPkg, tracker.observedExternalApp?.packageName)
        assertFalse(tracker.observedExternalApp!!.retainedThroughTransient)

        tracker.onPackageObserved(youtubePkg, "WINDOW_STATE_CHANGED", 4_000L)
        assertEquals(youtubePkg, tracker.observedExternalApp?.packageName)
        assertFalse(tracker.observedExternalApp!!.retainedThroughTransient)
    }

    // --- Existing regression tests ---

    @Test
    fun searchForQueryOpenSearchAndBareSearchResolveObservedForegroundPackage() {
        val ytCtx = PlanningContext("s-yt", emptyList(), emptySet(), foregroundPackage = youtubePkg)
        listOf("Search for Python tutorials.", "Open search Python tutorials.", "Search Python tutorials.").forEach { q ->
            val result = router.classify(q, ytCtx)
            assertEquals(q, IntentCategory.SEARCH, result.category)
            assertEquals(q, youtubePkg, result.targetAppHint)
        }

        val chromeCtx = PlanningContext("s-chrome", emptyList(), emptySet(), foregroundPackage = chromePkg)
        listOf("Search for Python tutorials.", "Open search Python tutorials.", "Search Python tutorials.").forEach { q ->
            val result = router.classify(q, chromeCtx)
            assertEquals(q, IntentCategory.SEARCH, result.category)
            assertEquals(q, chromePkg, result.targetAppHint)
        }

        val noFg = router.classify(
            "Search for Python tutorials.",
            PlanningContext("s-none", emptyList(), emptySet(), foregroundPackage = null)
        )
        assertEquals(IntentCategory.CLARIFICATION_REQUIRED, noFg.category)
        assertNull(noFg.targetAppHint)
    }

    @Test
    fun openYouTubeAndSearchAsksForQueryOnYouTubeSpecifically() = runTest {
        val classification = router.classify("Open YouTube and search.")
        assertEquals(IntentCategory.CLARIFICATION_REQUIRED, classification.category)
        assertEquals(youtubePkg, classification.targetAppHint)

        val plannerResponse = ActionPlanner(DeterministicPlanningBackend()).plan(
            utterance = "Open YouTube and search.",
            classification = classification,
            context = PlanningContext("s-1", emptyList(), emptySet()),
            turnGeneration = 1L
        )
        assertTrue(plannerResponse is RawPlanResponse.ClarificationNeeded)
        assertEquals(
            "What would you like me to search for on YouTube?",
            (plannerResponse as RawPlanResponse.ClarificationNeeded).question
        )

        val localBackend = DeterministicNextActionBackend(router)
        val liveRes = localBackend.proposeNextAction(
            NextActionRequest("r-1", "Open YouTube and search.", ScreenState("snap-1", youtubePkg, 1_000L, emptyList()), 0, 8)
        )
        val parsed = NextActionParser().parse((liveRes as NextActionBackendResponse.JsonProposal).json)
        val ask = (parsed as NextActionParseResult.Success).proposal as NextActionProposal.AskUser
        assertEquals("What would you like me to search for on YouTube?", ask.question)
    }

    @Test
    fun deterministicYouTubeSearchTemplateRunsFullObserveExecuteVerifyLoop() = runTest {
        val homeLauncher = ScreenState("s1", "com.sec.android.app.launcher", 1L, emptyList())
        val ytHome = ScreenState(
            "s2",
            youtubePkg,
            2L,
            listOf(UiElement("e1", contentDescription = "Search", resourceId = "$youtubePkg:id/menu_search", bounds = ScreenBounds(0, 0, 100, 100), clickable = true))
        )
        val ytSearchEmpty = ScreenState(
            "s3",
            youtubePkg,
            3L,
            listOf(UiElement("e2", text = "", resourceId = "$youtubePkg:id/search_edit_text", bounds = ScreenBounds(0, 0, 500, 100), editable = true, focused = true))
        )
        val ytSearchFilled = ScreenState(
            "s4",
            youtubePkg,
            4L,
            listOf(UiElement("e2", text = "Python tutorials", resourceId = "$youtubePkg:id/search_edit_text", bounds = ScreenBounds(0, 0, 500, 100), editable = true, focused = true))
        )
        val ytResults = ScreenState(
            "s5",
            youtubePkg,
            5L,
            listOf(
                UiElement("q", text = "Python tutorials", resourceId = "$youtubePkg:id/search_query", bounds = ScreenBounds(0, 0, 500, 100)),
                UiElement("r", resourceId = "$youtubePkg:id/results", bounds = ScreenBounds(0, 100, 500, 900))
            )
        )

        val screens = ArrayDeque(listOf(homeLauncher, ytHome, ytSearchEmpty, ytSearchFilled, ytResults))
        val executed = mutableListOf<AgentAction>()

        val loop = AgentExecutionLoop(
            screenObserver = object : ScreenObserver {
                override suspend fun captureSnapshot(): ScreenState? = screens.removeFirstOrNull()
            },
            actionDispatcher = object : ActionDispatcher {
                override suspend fun execute(action: AgentAction): ActionResult {
                    executed.add(action)
                    return ActionResult.Success("OK", action.actionName)
                }
            },
            allowedAppCatalog = AllowedAppCatalog { it == youtubePkg },
            postActionSettleMs = 0L
        )

        val result = loop.run(
            "Open YouTube and search for Python tutorials.",
            DeterministicNextActionBackend(router)
        )
        assertTrue("Expected Completed, got $result", result is ExecutionLoopResult.Completed)
        val done = result as ExecutionLoopResult.Completed
        assertEquals(4, done.actionsExecuted)
        assertTrue(executed[0] is AgentAction.OpenApp)
        assertTrue(executed[1] is AgentAction.Tap)
        assertEquals("Python tutorials", (executed[2] as AgentAction.TypeText).text)
        assertTrue(executed[3] is AgentAction.SubmitText)
    }

    @Test
    fun localGeneralQuestionStillRequiresCloudBrainMode() = runTest {
        val localBackend = DeterministicNextActionBackend(router)
        val res = localBackend.proposeNextAction(
            NextActionRequest("r-gen", "Explain recursion.", ScreenState("snap-1", youtubePkg, 1_000L, emptyList()), 0, 8)
        )
        val parsed = NextActionParser().parse((res as NextActionBackendResponse.JsonProposal).json)
        val unsupported = (parsed as NextActionParseResult.Success).proposal as NextActionProposal.Unsupported
        assertTrue(unsupported.reason.contains("Cloud Brain", ignoreCase = true))
    }

    // --- Samsung One UI verified activity-class & IME regression tests (SM-E556B) ---

    @Test
    fun testA_youTubeThroughOneUiRecentsRetainsYouTubeAndPlansSearch() = runTest {
        val tracker = ObservedAppTracker()
        val coordinator = newCoordinator(tracker)

        tracker.onPackageObserved(
            youtubePkg,
            "WINDOW_STATE_CHANGED",
            1_000L,
            className = "com.google.android.apps.youtube.app.watchwhile.MainActivity"
        )
        tracker.onPackageObserved(launcherPkg, "WINDOW_STATE_CHANGED", 1_500L, className = launcherRecentsClass)
        tracker.onPackageObserved(novaPkg, "WINDOW_STATE_CHANGED", 2_000L, className = "com.skyagent.MainActivity")
        tracker.onPackageObserved(sysUiPkg, "WINDOW_STATE_CHANGED", 2_200L, className = "android.widget.FrameLayout")

        assertEquals(youtubePkg, tracker.observedExternalApp?.packageName)
        assertTrue(tracker.observedExternalApp!!.retainedThroughTransient)

        val result = coordinator.submitAcceptedTranscript("Search Python tutorials.", TranscriptSource.VOICE_ACCEPTED, 2_500L)
        assertTrue("Expected PlanReady for YouTube, got $result", result is CoordinatorResult.PlanReady)
        assertEquals(youtubePkg, (result as CoordinatorResult.PlanReady).plan.targetAppId)
    }

    @Test
    fun testB_chromeThroughOneUiRecentsRetainsChromeAndRejectsWithoutYouTubeFallback() = runTest {
        val tracker = ObservedAppTracker()
        val coordinator = newCoordinator(tracker)

        // Prior validated YouTube plan exists.
        assertTrue(coordinator.submitAcceptedTranscript("Open YouTube.", TranscriptSource.VOICE_ACCEPTED, 1_000L) is CoordinatorResult.PlanReady)

        tracker.onPackageObserved(
            chromePkg,
            "WINDOW_STATE_CHANGED",
            2_000L,
            className = "org.chromium.chrome.browser.ChromeTabbedActivity"
        )
        tracker.onPackageObserved(launcherPkg, "WINDOW_STATE_CHANGED", 2_500L, className = launcherRecentsClass)
        tracker.onPackageObserved(novaPkg, "WINDOW_STATE_CHANGED", 3_000L, className = "com.skyagent.MainActivity")
        tracker.onPackageObserved(sysUiPkg, "WINDOW_STATE_CHANGED", 3_200L, className = "android.widget.FrameLayout")

        assertEquals(chromePkg, tracker.observedExternalApp?.packageName)
        assertTrue(tracker.observedExternalApp!!.retainedThroughTransient)

        val result = coordinator.submitAcceptedTranscript("Search Python tutorials.", TranscriptSource.VOICE_ACCEPTED, 3_500L)
        assertTrue("Expected Rejected(APP_NOT_ALLOWED), got $result", result is CoordinatorResult.Rejected)
        val rejected = result as CoordinatorResult.Rejected
        assertEquals(SafetyGate.ERROR_APP_NOT_ALLOWED, rejected.code)
        assertTrue("Expected Chrome package in rejection reason, got: ${rejected.reason}", rejected.reason.contains(chromePkg))
    }

    @Test
    fun testC_homeScreenUpdatesObservedContextAndDoesNotReuseOldYouTubeTarget() = runTest {
        val tracker = ObservedAppTracker()
        val coordinator = newCoordinator(tracker)

        assertTrue(coordinator.submitAcceptedTranscript("Open YouTube.", TranscriptSource.VOICE_ACCEPTED, 1_000L) is CoordinatorResult.PlanReady)
        tracker.onPackageObserved(
            youtubePkg,
            "WINDOW_STATE_CHANGED",
            1_200L,
            className = "com.google.android.apps.youtube.app.watchwhile.MainActivity"
        )
        // Genuine Home screen navigation (NOT RecentsActivity).
        tracker.onPackageObserved(launcherPkg, "WINDOW_STATE_CHANGED", 2_000L, className = launcherHomeClass)
        tracker.onPackageObserved(novaPkg, "WINDOW_STATE_CHANGED", 2_500L, className = "com.skyagent.MainActivity")

        assertEquals(launcherPkg, tracker.observedExternalApp?.packageName)
        assertTrue(tracker.observedExternalApp!!.retainedThroughTransient)

        val result = coordinator.submitAcceptedTranscript("Search Python tutorials.", TranscriptSource.VOICE_ACCEPTED, 3_000L)
        assertTrue("Expected Rejected(APP_NOT_ALLOWED) for launcher, got $result", result is CoordinatorResult.Rejected)
        val rejected = result as CoordinatorResult.Rejected
        assertEquals(SafetyGate.ERROR_APP_NOT_ALLOWED, rejected.code)
        assertTrue(rejected.reason.contains(launcherPkg))
    }

    @Test
    fun testD_samsungKeyboardDoesNotOverwriteYouTubeOrChromeContext() {
        val tracker = ObservedAppTracker()
        tracker.onPackageObserved(
            youtubePkg,
            "WINDOW_STATE_CHANGED",
            1_000L,
            className = "com.google.android.apps.youtube.app.watchwhile.MainActivity"
        )
        tracker.onPackageObserved(
            samsungKeyboardPkg,
            "WINDOW_STATE_CHANGED",
            1_500L,
            className = "android.inputmethodservice.SoftInputWindow"
        )
        assertEquals(youtubePkg, tracker.observedExternalApp?.packageName)
        assertTrue(tracker.observedExternalApp!!.retainedThroughTransient)

        tracker.onPackageObserved(
            chromePkg,
            "WINDOW_STATE_CHANGED",
            2_000L,
            className = "org.chromium.chrome.browser.ChromeTabbedActivity"
        )
        tracker.onPackageObserved(samsungKeyboardPkg, "WINDOW_STATE_CHANGED", 2_500L)
        assertEquals(chromePkg, tracker.observedExternalApp?.packageName)
        assertTrue(tracker.observedExternalApp!!.retainedThroughTransient)
    }

    @Test
    fun launcherWithUnknownClassNameIsNotSilentlyTreatedAsTransient() {
        val tracker = ObservedAppTracker()
        tracker.onPackageObserved(youtubePkg, "WINDOW_STATE_CHANGED", 1_000L)
        tracker.onPackageObserved(launcherPkg, "WINDOW_STATE_CHANGED", 2_000L, className = null)
        assertEquals(launcherPkg, tracker.observedExternalApp?.packageName)
        assertFalse(tracker.observedExternalApp!!.retainedThroughTransient)
    }
}
