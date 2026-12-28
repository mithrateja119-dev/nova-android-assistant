package com.skyagent.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentCoordinatorTest {

    private val allowedApp = "com.allowed.video"
    private val disallowedApp = "com.untrusted.bank"

    private fun createRouter(): IntentRouter = IntentRouter { alias ->
        when (alias) {
            "youtube", "yt" -> allowedApp
            else -> null
        }
    }

    private fun createCoordinator(
        session: AgentSession = AgentSession(sessionId = "sess-coord"),
        backend: PlanningBackend = DeterministicPlanningBackend(),
        catalog: AllowedAppCatalog = AllowedAppCatalog { it == allowedApp },
        parser: ActionParser = ActionParser(),
        safetyGate: SafetyGate = SafetyGate(catalog),
        requestIdProvider: () -> String = run {
            var counter = 0
            { "req-${++counter}" }
        }
    ): AgentCoordinator = AgentCoordinator(
        session = session,
        intentRouter = createRouter(),
        actionPlanner = ActionPlanner(backend, requestIdProvider = requestIdProvider),
        actionParser = parser,
        safetyGate = safetyGate
    )

    // --- A. Happy path ---

    @Test
    fun happyPathProducesPlanReadyAndTransitionsSession() = runTest {
        val session = AgentSession(sessionId = "sess-happy")
        val coordinator = createCoordinator(session = session)

        val result = coordinator.submitAcceptedTranscript(
            transcript = "Open YouTube and search for Python tutorials",
            source = TranscriptSource.VOICE_ACCEPTED,
            timestampMs = 1_000L
        )

        assertTrue(result is CoordinatorResult.PlanReady)
        val ready = result as CoordinatorResult.PlanReady
        assertEquals("req-1", ready.requestId)
        assertEquals(DeterministicPlanningBackend.BACKEND_ID, ready.backendId)
        assertEquals(allowedApp, ready.plan.targetAppId)
        assertEquals(2, ready.plan.steps.size)
        assertEquals(4, ready.plan.estimatedStateChangingActions)

        val snap = session.snapshot.value
        assertEquals(AgentSessionState.PLAN_READY, snap.state)
        assertEquals(ready.plan, snap.currentPlan)
        assertEquals(1, snap.history.size)
        assertEquals(TranscriptSource.VOICE_ACCEPTED, snap.history[0].source)

        val preview = coordinator.preview.value
        assertEquals("PLAN_READY", preview.coordinatorState)
        assertEquals("ALLOW", preview.safetyOutcome)
        assertEquals(ready.plan, preview.plan)
    }

    // --- B. Clarification ---

    @Test
    fun clarificationStoresQuestionAndFollowUpDoesNotInventSlots() = runTest {
        val session = AgentSession(sessionId = "sess-clarify")
        val fake = FakePlanningBackend()
        val coordinator = createCoordinator(session = session, backend = fake)

        val first = coordinator.submitAcceptedTranscript(
            transcript = "Search YouTube",
            source = TranscriptSource.VOICE_ACCEPTED,
            timestampMs = 1_000L
        )
        assertFalse(fake.wasCalled)
        assertTrue(first is CoordinatorResult.NeedsClarification)
        assertEquals(AgentSessionState.AWAITING_CLARIFICATION, session.snapshot.value.state)
        assertEquals(
            (first as CoordinatorResult.NeedsClarification).question,
            session.snapshot.value.pendingClarificationQuestion
        )

        // Insufficient follow-up must NOT invent app name or query.
        val followUp = coordinator.submitAcceptedTranscript(
            transcript = "Search for cats",
            source = TranscriptSource.VOICE_ACCEPTED,
            timestampMs = 2_000L
        )
        assertFalse(fake.wasCalled)
        assertTrue(followUp is CoordinatorResult.NeedsClarification)
        assertEquals(AgentSessionState.AWAITING_CLARIFICATION, session.snapshot.value.state)
        assertEquals(4, session.snapshot.value.history.size) // 2 user turns + 2 assistant questions
    }

    // --- C. Unsupported ---

    @Test
    fun unsupportedFromRouterSkipsBackendAndBackendUnsupportedRejects() = runTest {
        val session = AgentSession(sessionId = "sess-unsup")
        val fake = FakePlanningBackend()
        val coordinator = createCoordinator(session = session, backend = fake)

        val routerRejected = coordinator.submitAcceptedTranscript(
            transcript = "Transfer money",
            source = TranscriptSource.TEXT_INPUT,
            timestampMs = 1_000L
        )
        assertFalse(fake.wasCalled)
        assertTrue(routerRejected is CoordinatorResult.Rejected)
        assertEquals(AgentSessionState.REJECTED, session.snapshot.value.state)

        // General question reaches backend; deterministic backend returns Unsupported.
        val detCoordinator = createCoordinator(session = session)
        val backendRejected = detCoordinator.submitAcceptedTranscript(
            transcript = "What is Kotlin?",
            source = TranscriptSource.TEXT_INPUT,
            timestampMs = 2_000L
        )
        assertTrue(backendRejected is CoordinatorResult.Rejected)
        assertEquals(AgentSessionState.REJECTED, session.snapshot.value.state)
    }

    // --- D. Parser rejection ---

    @Test
    fun malformedUnknownForbiddenAndOversizedJsonRejectBeforeSafetyGate() = runTest {
        var safetyCalls = 0
        val countingGate = SafetyGate(
            allowedAppCatalog = AllowedAppCatalog {
                safetyCalls++
                true
            }
        )
        val payloads = listOf(
            "{malformed",
            """{"planId":"p1","goal":"G","intent":"OPEN_APPLICATION","targetAppId":"$allowedApp","steps":[{"stepId":"s1","stepType":"SHELL_EXEC"}]}""",
            """{"planId":"p1","goal":"G","intent":"OPEN_APPLICATION","targetAppId":"$allowedApp","estimatedStateChangingActions":0,"steps":[{"stepId":"s1","stepType":"OPEN_APPLICATION","appId":"$allowedApp"}]}""",
            "\"" + "x".repeat(ActionParserLimits.DEFAULT_MAX_PAYLOAD_BYTES + 1) + "\""
        )

        for (payload in payloads) {
            val fake = FakePlanningBackend()
            fake.enqueueResponse(RawPlanResponse.StructuredJson(payload, fake.backendId))
            val coordinator = createCoordinator(backend = fake, safetyGate = countingGate)
            val result = coordinator.submitAcceptedTranscript("Open YouTube", TranscriptSource.TEXT_INPUT, 1_000L)
            assertTrue("Expected Rejected for payload", result is CoordinatorResult.Rejected)
        }
        assertEquals("No invalid plan may reach SafetyGate", 0, safetyCalls)
    }

    // --- E. Safety rejection ---

    @Test
    fun disallowedAppOverLimitInconsistentTargetAndSafetyExceptionNeverReachPlanReady() = runTest {
        val session = AgentSession(sessionId = "sess-safety")

        // Disallowed app
        val badAppJson = PlanJsonEncoder.encodeCandidatePlan(
            planId = "p-bad",
            goal = "Open disallowed",
            intent = IntentCategory.OPEN_APPLICATION,
            targetAppId = disallowedApp,
            steps = listOf(PlanStep.OpenApplication("s1", disallowedApp))
        )
        val fake1 = FakePlanningBackend().apply {
            enqueueResponse(RawPlanResponse.StructuredJson(badAppJson, backendId))
        }
        val r1 = createCoordinator(session = session, backend = fake1)
            .submitAcceptedTranscript("Open YouTube", TranscriptSource.TEXT_INPUT, 1L)
        assertTrue(r1 is CoordinatorResult.Rejected)
        assertEquals(AgentSessionState.REJECTED, session.snapshot.value.state)

        // Action cost > 8
        val tooManySteps = listOf(
            PlanStep.SearchInApp("s1", allowedApp, "a"),
            PlanStep.SearchInApp("s2", allowedApp, "b"),
            PlanStep.SearchInApp("s3", allowedApp, "c")
        )
        val overLimitJson = PlanJsonEncoder.encodeCandidatePlan(
            planId = "p-over",
            goal = "Too costly",
            intent = IntentCategory.MULTI_STEP_TASK,
            targetAppId = allowedApp,
            steps = tooManySteps
        )
        val fake2 = FakePlanningBackend().apply {
            enqueueResponse(RawPlanResponse.StructuredJson(overLimitJson, backendId))
        }
        val r2 = createCoordinator(session = session, backend = fake2)
            .submitAcceptedTranscript("Open YouTube", TranscriptSource.TEXT_INPUT, 2L)
        assertTrue(r2 is CoordinatorResult.Rejected)
        assertEquals(SafetyGate.ERROR_ACTION_LIMIT_EXCEEDED, (r2 as CoordinatorResult.Rejected).code)

        // Inconsistent targetAppId
        val inconsistentJson = PlanJsonEncoder.encodeCandidatePlan(
            planId = "p-inc",
            goal = "Mismatch",
            intent = IntentCategory.OPEN_APPLICATION,
            targetAppId = disallowedApp,
            steps = listOf(PlanStep.OpenApplication("s1", allowedApp))
        )
        val fake3 = FakePlanningBackend().apply {
            enqueueResponse(RawPlanResponse.StructuredJson(inconsistentJson, backendId))
        }
        val r3 = createCoordinator(session = session, backend = fake3)
            .submitAcceptedTranscript("Open YouTube", TranscriptSource.TEXT_INPUT, 3L)
        assertTrue(r3 is CoordinatorResult.Rejected)
        assertEquals(SafetyGate.ERROR_INCONSISTENT_TARGET_APP, (r3 as CoordinatorResult.Rejected).code)

        // SafetyGate exception fails closed
        val throwingGate = SafetyGate(
            allowedAppCatalog = AllowedAppCatalog { throw IllegalStateException("Catalog exploded") }
        )
        val r4 = createCoordinator(session = session, safetyGate = throwingGate)
            .submitAcceptedTranscript("Open YouTube", TranscriptSource.TEXT_INPUT, 4L)
        assertTrue(r4 is CoordinatorResult.Rejected)
        assertEquals(SafetyGate.ERROR_POLICY_FAILURE, (r4 as CoordinatorResult.Rejected).code)
        assertNull(session.snapshot.value.currentPlan)
    }

    // --- F. Confirmation guards ---

    @Test
    fun staleConfirmationAndRejectionAreRejectedAndMatchingConfirmationPromotesToPlanReady() = runTest {
        val session = AgentSession(sessionId = "sess-confirm")
        val coordinator = createCoordinator(session = session)

        // Put Plan A into AWAITING_PLAN_CONFIRMATION directly via session for isolated coordinator test.
        val genA = session.beginPlanningTurn().getOrThrow()
        val planA = TaskPlan(
            planId = "plan-A",
            goal = "Open YouTube",
            intent = IntentCategory.OPEN_APPLICATION,
            targetAppId = allowedApp,
            steps = listOf(PlanStep.OpenApplication("s1", allowedApp))
        )
        assertTrue(session.awaitPlanConfirmation(genA, planA).isSuccess)

        // Stale planId / generation rejected.
        val wrongId = coordinator.confirmPendingPlan(genA, "wrong-id")
        val wrongGen = coordinator.confirmPendingPlan(genA + 99, "plan-A")
        val wrongReject = coordinator.rejectPendingPlan(genA, "wrong-id", "No")
        assertTrue(wrongId is CoordinatorResult.Rejected)
        assertTrue(wrongGen is CoordinatorResult.Rejected)
        assertTrue(wrongReject is CoordinatorResult.Rejected)
        assertEquals(planA, session.snapshot.value.pendingPlan)

        // "yes" as a transcript does NOT auto-approve pending plan (session returns Busy).
        val yesTranscript = coordinator.submitAcceptedTranscript("yes", TranscriptSource.VOICE_ACCEPTED, 5_000L)
        assertTrue(yesTranscript is CoordinatorResult.Busy)
        assertEquals(planA, session.snapshot.value.pendingPlan)

        // Matching confirmation promotes to PLAN_READY.
        val approved = coordinator.confirmPendingPlan(genA, "plan-A")
        assertTrue(approved is CoordinatorResult.PlanReady)
        assertEquals(AgentSessionState.PLAN_READY, session.snapshot.value.state)
        assertEquals(planA, session.snapshot.value.currentPlan)
    }

    // --- G. Cancellation & stale async suppression ---

    @Test
    fun cancelCurrentTurnDiscardsLateBackendResultAndAllowsFreshTurn() = runTest {
        val session = AgentSession(sessionId = "sess-cancel")
        val gate = CompletableDeferred<Unit>()
        val slowBackend = object : PlanningBackend {
            override val backendId: String = "slow-fake"
            var calls = 0
            override suspend fun plan(request: PlanningRequest): RawPlanResponse {
                calls++
                if (calls == 1) {
                    gate.await()
                }
                val json = PlanJsonEncoder.encodeCandidatePlan(
                    planId = "plan-${request.requestId}",
                    goal = request.utterance,
                    intent = IntentCategory.OPEN_APPLICATION,
                    targetAppId = allowedApp,
                    steps = listOf(PlanStep.OpenApplication("s1", allowedApp))
                )
                return RawPlanResponse.StructuredJson(json, backendId)
            }
        }
        val coordinator = createCoordinator(session = session, backend = slowBackend)

        val job = async {
            coordinator.submitAcceptedTranscript("Open YouTube", TranscriptSource.VOICE_ACCEPTED, 1_000L)
        }
        runCurrent()
        assertEquals(AgentSessionState.PLANNING, session.snapshot.value.state)

        // Cancel while backend is suspended.
        coordinator.cancelCurrentTurn()
        assertEquals(AgentSessionState.CANCELLED, session.snapshot.value.state)
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(job.isCancelled || job.await() is CoordinatorResult.Cancelled)
        assertEquals(AgentSessionState.CANCELLED, session.snapshot.value.state)
        assertNull(session.snapshot.value.currentPlan)

        // A new generation can process a new accepted request cleanly.
        val second = coordinator.submitAcceptedTranscript("Open YouTube", TranscriptSource.VOICE_ACCEPTED, 2_000L)
        assertTrue(second is CoordinatorResult.PlanReady)
        assertEquals(AgentSessionState.PLAN_READY, session.snapshot.value.state)
    }

    // --- H. Concurrency ---

    @Test
    fun duplicateSubmissionWhilePlanningReturnsBusyWithoutOverlappingTurn() = runTest {
        val session = AgentSession(sessionId = "sess-busy")
        val gate = CompletableDeferred<Unit>()
        val blockingBackend = object : PlanningBackend {
            override val backendId: String = "blocking-fake"
            var calls = 0
            override suspend fun plan(request: PlanningRequest): RawPlanResponse {
                calls++
                gate.await()
                val json = PlanJsonEncoder.encodeCandidatePlan(
                    planId = "plan-${request.requestId}",
                    goal = "Open YouTube",
                    intent = IntentCategory.OPEN_APPLICATION,
                    targetAppId = allowedApp,
                    steps = listOf(PlanStep.OpenApplication("s1", allowedApp))
                )
                return RawPlanResponse.StructuredJson(json, backendId)
            }
        }
        val coordinator = createCoordinator(session = session, backend = blockingBackend)

        val firstDeferred = async {
            coordinator.submitAcceptedTranscript("Open YouTube", TranscriptSource.VOICE_ACCEPTED, 1_000L)
        }
        runCurrent()

        val duplicate = coordinator.submitAcceptedTranscript("Open YouTube", TranscriptSource.VOICE_ACCEPTED, 1_100L)
        assertTrue(duplicate is CoordinatorResult.Busy)
        assertEquals(1, blockingBackend.calls)

        gate.complete(Unit)
        val firstResult = firstDeferred.await()
        assertTrue(firstResult is CoordinatorResult.PlanReady)
        assertEquals(1, session.snapshot.value.history.size)
    }

    // --- I. Failure handling ---

    @Test
    fun backendFailureAndBackendExceptionTransitionToErrorAndBlankTranscriptRejects() = runTest {
        val session = AgentSession(sessionId = "sess-fail")

        val blank = createCoordinator(session = session)
            .submitAcceptedTranscript("   ", TranscriptSource.VOICE_ACCEPTED, 1L)
        assertTrue(blank is CoordinatorResult.Rejected)
        assertEquals(AgentCoordinator.ERROR_BLANK_TRANSCRIPT, (blank as CoordinatorResult.Rejected).code)

        val failureBackend = FakePlanningBackend().apply {
            enqueueResponse(RawPlanResponse.BackendFailure("TIMEOUT", "Timed out", backendId))
        }
        val failed = createCoordinator(session = session, backend = failureBackend)
            .submitAcceptedTranscript("Open YouTube", TranscriptSource.TEXT_INPUT, 2L)
        assertTrue(failed is CoordinatorResult.Failed)
        assertEquals("TIMEOUT", (failed as CoordinatorResult.Failed).code)
        assertEquals(AgentSessionState.ERROR, session.snapshot.value.state)

        val throwingBackend = FakePlanningBackend().apply {
            exceptionToThrow = RuntimeException("Boom")
        }
        val thrown = createCoordinator(session = session, backend = throwingBackend)
            .submitAcceptedTranscript("Open YouTube", TranscriptSource.TEXT_INPUT, 3L)
        assertTrue(thrown is CoordinatorResult.Failed)
        assertEquals(ActionPlanner.ERROR_BACKEND_EXCEPTION, (thrown as CoordinatorResult.Failed).code)
        assertEquals(AgentSessionState.ERROR, session.snapshot.value.state)
    }

    @Test
    fun cancellationDuringActiveTurnLeavesSessionCancelled() = runTest {
        val session = AgentSession(sessionId = "sess-cancel-job")
        val gate = CompletableDeferred<Unit>()
        val backend = object : PlanningBackend {
            override val backendId: String = "suspend-fake"
            override suspend fun plan(request: PlanningRequest): RawPlanResponse {
                gate.await()
                return RawPlanResponse.Unsupported("Never reached", backendId)
            }
        }
        val coordinator = createCoordinator(session = session, backend = backend)
        val job = launch {
            coordinator.submitAcceptedTranscript("Open YouTube", TranscriptSource.VOICE_ACCEPTED, 1L)
        }
        runCurrent()
        coordinator.cancelCurrentTurn()
        job.join()
        assertEquals(AgentSessionState.CANCELLED, session.snapshot.value.state)
    }
}
