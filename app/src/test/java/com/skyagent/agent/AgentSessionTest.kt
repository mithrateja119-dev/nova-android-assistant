package com.skyagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSessionTest {

    private fun samplePlan(
        planId: String = "plan-1",
        goal: String = "Open YouTube and search for Python tutorials",
        targetAppId: String? = "com.google.android.youtube"
    ): TaskPlan = TaskPlan(
        planId = planId,
        goal = goal,
        intent = IntentCategory.SEARCH,
        targetAppId = targetAppId,
        steps = listOf(
            PlanStep.OpenApplication(stepId = "s1", appId = "com.google.android.youtube"),
            PlanStep.SearchInApp(stepId = "s2", appId = "com.google.android.youtube", query = "Python tutorials")
        )
    )

    @Test
    fun newSessionStartsInIdleAndPreservesSessionId() {
        val session = AgentSession(sessionId = "sess-abc")
        val snap = session.snapshot.value

        assertEquals("sess-abc", snap.sessionId)
        assertEquals(AgentSessionState.IDLE, snap.state)
        assertTrue(snap.history.isEmpty())
        assertNull(snap.pendingClarificationQuestion)
        assertNull(snap.pendingPlan)
        assertNull(snap.currentPlan)
        assertEquals(0L, snap.turnGeneration)
    }

    @Test
    fun acceptedUserTranscriptIsStoredWithExactTextAndSource() {
        val session = AgentSession(sessionId = "sess-1")
        val result = session.recordAcceptedUserTranscript(
            text = "  Open YouTube  ",
            source = TranscriptSource.VOICE_REVIEW_ACCEPTED,
            timestampMs = 1_000L
        )

        assertTrue(result.isSuccess)
        val turn = result.getOrThrow()
        assertEquals(MessageRole.USER, turn.role)
        assertEquals("  Open YouTube  ", turn.text)
        assertEquals(TranscriptSource.VOICE_REVIEW_ACCEPTED, turn.source)
        assertEquals(1_000L, turn.timestampMs)
        assertEquals(listOf(turn), session.snapshot.value.history)
    }

    @Test
    fun blankUserTranscriptIsRejected() {
        val session = AgentSession(sessionId = "sess-1")
        val emptyResult = session.recordAcceptedUserTranscript("", TranscriptSource.TEXT_INPUT)
        val whitespaceResult = session.recordAcceptedUserTranscript("   \t\n", TranscriptSource.VOICE_NATURAL_VAD)

        assertTrue(emptyResult.isFailure)
        assertTrue(whitespaceResult.isFailure)
        assertTrue(session.snapshot.value.history.isEmpty())
    }

    @Test
    fun assistantAndSystemStatusMessagesAreStoredWithoutTranscriptSource() {
        val session = AgentSession(sessionId = "sess-1")
        val assistant = session.addAssistantMessage("Which app should I search?", timestampMs = 2_000L).getOrThrow()
        val status = session.addSystemStatusMessage("Plan validated.", timestampMs = 3_000L).getOrThrow()

        assertEquals(MessageRole.ASSISTANT, assistant.role)
        assertNull(assistant.source)
        assertEquals(MessageRole.SYSTEM_STATUS, status.role)
        assertNull(status.source)
        assertEquals(listOf(assistant, status), session.snapshot.value.history)
    }

    @Test
    fun blankAssistantAndStatusMessagesAreRejected() {
        val session = AgentSession(sessionId = "sess-1")
        assertTrue(session.addAssistantMessage("   ").isFailure)
        assertTrue(session.addSystemStatusMessage("").isFailure)
        assertTrue(session.snapshot.value.history.isEmpty())
    }

    @Test
    fun historyRemainsChronologicalAndEvictsOldestWhenMaxExceeded() {
        val session = AgentSession(sessionId = "sess-cap", maxHistorySize = 20)
        for (i in 1..25) {
            session.recordAcceptedUserTranscript(
                text = "Message $i",
                source = TranscriptSource.TEXT_INPUT,
                timestampMs = i.toLong()
            )
        }

        val history = session.snapshot.value.history
        assertEquals(20, history.size)
        assertEquals("Message 6", history.first().text)
        assertEquals("Message 25", history.last().text)
        for (i in 1 until history.size) {
            assertTrue(history[i - 1].timestampMs < history[i].timestampMs)
        }
    }

    @Test
    fun planningContextReturnsLatestSixTurnsInChronologicalOrderByDefault() {
        val session = AgentSession(sessionId = "sess-ctx", maxHistorySize = 20)
        for (i in 1..10) {
            session.recordAcceptedUserTranscript(
                text = "Turn $i",
                source = TranscriptSource.VOICE_NATURAL_VAD,
                timestampMs = i * 100L
            )
        }

        val context = session.buildPlanningContext(allowedApps = setOf("com.google.android.youtube"))
        assertEquals("sess-ctx", context.sessionId)
        assertEquals(6, context.recentTurns.size)
        assertEquals(listOf("Turn 5", "Turn 6", "Turn 7", "Turn 8", "Turn 9", "Turn 10"), context.recentTurns.map { it.text })
        assertEquals(setOf("com.google.android.youtube"), context.allowedApps)
    }

    @Test
    fun planningContextHandlesZeroWindowAndEmptyHistory() {
        val session = AgentSession(sessionId = "sess-empty")
        assertTrue(session.buildPlanningContext().recentTurns.isEmpty())

        session.recordAcceptedUserTranscript("Hi", TranscriptSource.TEXT_INPUT)
        assertTrue(session.buildPlanningContext(maxTurns = 0).recentTurns.isEmpty())
    }

    @Test
    fun clarificationStoresQuestionAndNextCompletedTurnClearsIt() {
        val session = AgentSession(sessionId = "sess-clarify")
        val gen1 = session.beginPlanningTurn().getOrThrow()
        assertTrue(session.awaitClarification(gen1, "Which app would you like to search?").isSuccess)

        val awaiting = session.snapshot.value
        assertEquals(AgentSessionState.AWAITING_CLARIFICATION, awaiting.state)
        assertEquals("Which app would you like to search?", awaiting.pendingClarificationQuestion)
        assertNull(awaiting.pendingPlan)
        assertNull(awaiting.currentPlan)

        // User answers clarification and a new planning turn begins and completes
        session.recordAcceptedUserTranscript("YouTube", TranscriptSource.VOICE_NATURAL_VAD)
        val gen2 = session.beginPlanningTurn().getOrThrow()
        assertNotEquals(gen1, gen2)
        assertNull(session.snapshot.value.pendingClarificationQuestion)

        val plan = samplePlan()
        assertTrue(session.markPlanReady(gen2, plan).isSuccess)
        val ready = session.snapshot.value
        assertEquals(AgentSessionState.PLAN_READY, ready.state)
        assertNull(ready.pendingClarificationQuestion)
        assertEquals(plan, ready.currentPlan)
    }

    @Test
    fun pendingPlanConfirmationCanBeConfirmedToPlanReady() {
        val session = AgentSession(sessionId = "sess-confirm")
        val gen = session.beginPlanningTurn().getOrThrow()
        val plan = samplePlan()

        assertTrue(session.awaitPlanConfirmation(gen, plan).isSuccess)
        assertEquals(AgentSessionState.AWAITING_PLAN_CONFIRMATION, session.snapshot.value.state)
        assertEquals(plan, session.snapshot.value.pendingPlan)
        assertNull(session.snapshot.value.currentPlan)

        val confirmed = session.confirmPendingPlan(gen, plan.planId)
        assertTrue(confirmed.isSuccess)
        assertEquals(plan, confirmed.getOrThrow())
        assertEquals(AgentSessionState.PLAN_READY, session.snapshot.value.state)
        assertNull(session.snapshot.value.pendingPlan)
        assertEquals(plan, session.snapshot.value.currentPlan)
    }

    @Test
    fun rejectingPendingPlanClearsItAndTransitionsToRejected() {
        val session = AgentSession(sessionId = "sess-reject")
        val gen = session.beginPlanningTurn().getOrThrow()
        val plan = samplePlan()

        assertTrue(session.awaitPlanConfirmation(gen, plan).isSuccess)
        assertTrue(session.rejectPendingPlan(gen, plan.planId, "User declined.").isSuccess)

        val snap = session.snapshot.value
        assertEquals(AgentSessionState.REJECTED, snap.state)
        assertNull(snap.pendingPlan)
        assertNull(snap.currentPlan)
        assertEquals("User declined.", snap.statusMessage)
    }

    @Test
    fun cancellationInvalidatesGenerationAndClearsObsoletePlans() {
        val session = AgentSession(sessionId = "sess-cancel")
        val gen1 = session.beginPlanningTurn().getOrThrow()
        assertTrue(session.isCurrentGeneration(gen1))

        val invalidatedGen = session.cancelActiveTurn()
        assertTrue(invalidatedGen > gen1)
        assertFalse(session.isCurrentGeneration(gen1))
        assertTrue(session.isCurrentGeneration(invalidatedGen))

        val snap = session.snapshot.value
        assertEquals(AgentSessionState.CANCELLED, snap.state)
        assertNull(snap.pendingClarificationQuestion)
        assertNull(snap.pendingPlan)
        assertNull(snap.currentPlan)

        // Late result from cancelled generation must fail safely and not alter CANCELLED state
        val lateResult = session.markPlanReady(gen1, samplePlan())
        assertTrue(lateResult.isFailure)
        assertEquals(AgentSessionState.CANCELLED, session.snapshot.value.state)
        assertNull(session.snapshot.value.currentPlan)

        // Next turn gets a strictly newer generation
        val gen2 = session.beginPlanningTurn().getOrThrow()
        assertTrue(gen2 > invalidatedGen)
    }

    @Test
    fun resetToIdleClearsPendingStateAndInvalidatesPreviousGeneration() {
        val session = AgentSession(sessionId = "sess-reset")
        session.recordAcceptedUserTranscript("Open YouTube", TranscriptSource.TEXT_INPUT)
        val gen = session.beginPlanningTurn().getOrThrow()
        assertTrue(session.awaitPlanConfirmation(gen, samplePlan()).isSuccess)

        val afterResetGen = session.resetToIdle()
        assertTrue(afterResetGen > gen)
        assertFalse(session.isCurrentGeneration(gen))

        val snap = session.snapshot.value
        assertEquals(AgentSessionState.IDLE, snap.state)
        assertNull(snap.pendingClarificationQuestion)
        assertNull(snap.pendingPlan)
        assertNull(snap.currentPlan)
        assertNull(snap.statusMessage)
        assertEquals(1, snap.history.size) // History preserved across idle reset
    }

    @Test
    fun snapshotsAndModelsDoNotExposeMutableCollections() {
        val session = AgentSession(sessionId = "sess-immutable")
        session.recordAcceptedUserTranscript("Hello", TranscriptSource.TEXT_INPUT)
        val snap = session.snapshot.value

        var historyMutationFailed = false
        try {
            @Suppress("UNCHECKED_CAST")
            (snap.history as MutableList<ConversationTurn>).clear()
        } catch (_: UnsupportedOperationException) {
            historyMutationFailed = true
        }
        assertTrue("Snapshot history must be unmodifiable", historyMutationFailed)

        val mutableSteps = mutableListOf<PlanStep>(PlanStep.GoBack("s1"))
        val plan = TaskPlan(
            planId = "p-immut",
            goal = "Go back",
            intent = IntentCategory.APP_NAVIGATION,
            steps = mutableSteps
        )
        mutableSteps.add(PlanStep.OpenApplication("s2", "com.google.android.youtube"))
        assertEquals(1, plan.steps.size)
        assertEquals(1, plan.estimatedStateChangingActions)

        val mutableAllowed = mutableSetOf("com.google.android.youtube")
        val ctx = session.buildPlanningContext(allowedApps = mutableAllowed)
        mutableAllowed.add("com.evil.app")
        assertEquals(setOf("com.google.android.youtube"), ctx.allowedApps)
    }

    @Test
    fun invalidAndContradictoryStateTransitionsFailSafely() {
        val session = AgentSession(sessionId = "sess-invalid")

        // Cannot confirm or reject without pending plan
        assertTrue(session.confirmPendingPlan(0L, "plan-none").isFailure)
        assertTrue(session.rejectPendingPlan(0L, "plan-none").isFailure)

        // Cannot finish or clarify while IDLE
        assertTrue(session.markPlanReady(0L, samplePlan()).isFailure)
        assertTrue(session.awaitClarification(0L, "Question?").isFailure)
        assertTrue(session.awaitPlanConfirmation(0L, samplePlan()).isFailure)
        assertTrue(session.markRejected(0L, "No").isFailure)
        assertTrue(session.markError(0L, "Boom").isFailure)

        val gen = session.beginPlanningTurn().getOrThrow()
        // Cannot start another turn while PLANNING
        assertTrue(session.beginPlanningTurn().isFailure)
        // Blank clarification question rejected
        assertTrue(session.awaitClarification(gen, "   ").isFailure)
        assertEquals(AgentSessionState.PLANNING, session.snapshot.value.state)

        // Cannot start a new turn while AWAITING_PLAN_CONFIRMATION
        assertTrue(session.awaitPlanConfirmation(gen, samplePlan()).isSuccess)
        assertTrue(session.beginPlanningTurn().isFailure)
        assertEquals(AgentSessionState.AWAITING_PLAN_CONFIRMATION, session.snapshot.value.state)
    }

    @Test
    fun taskPlanComputesTrustedActionCostsFromStepTypes() {
        assertEquals(1, PlanStep.OpenApplication("s1", "com.google.android.youtube").estimatedActionCost)
        assertEquals(3, PlanStep.SearchInApp("s2", "com.google.android.youtube", "Kotlin").estimatedActionCost)
        assertEquals(2, PlanStep.NavigateInApp("s3", "com.google.android.youtube", "Subscriptions").estimatedActionCost)
        assertEquals(1, PlanStep.GoBack("s4").estimatedActionCost)
        assertEquals(0, PlanStep.AnswerQuestion("s5", "What is Kotlin?").estimatedActionCost)
        assertEquals(0, PlanStep.AskClarification("s6", "Which app?").estimatedActionCost)

        val plan = TaskPlan(
            planId = "cost-test",
            goal = "Full cost check",
            intent = IntentCategory.MULTI_STEP_TASK,
            steps = listOf(
                PlanStep.OpenApplication("s1", "com.google.android.youtube"),
                PlanStep.SearchInApp("s2", "com.google.android.youtube", "Kotlin"),
                PlanStep.NavigateInApp("s3", "com.google.android.youtube", "Channel"),
                PlanStep.GoBack("s4"),
                PlanStep.AnswerQuestion("s5", "Summarize"),
                PlanStep.AskClarification("s6", "Continue?")
            )
        )
        assertEquals(7, plan.estimatedStateChangingActions)

        val emptyPlan = TaskPlan(
            planId = "empty-cost",
            goal = "No steps",
            intent = IntentCategory.GENERAL_QUESTION,
            steps = emptyList()
        )
        assertEquals(0, emptyPlan.estimatedStateChangingActions)
    }

    @Test(expected = IllegalArgumentException::class)
    fun userConversationTurnRequiresExplicitTranscriptSource() {
        ConversationTurn(
            id = "t1",
            role = MessageRole.USER,
            text = "Open YouTube",
            timestampMs = 1L,
            source = null
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun assistantConversationTurnRejectsTranscriptSource() {
        ConversationTurn(
            id = "t2",
            role = MessageRole.ASSISTANT,
            text = "Okay",
            timestampMs = 2L,
            source = TranscriptSource.VOICE_NATURAL_VAD
        )
    }

    @Test
    fun staleConfirmationAndRejectionCannotAffectReplacedPlan() {
        val session = AgentSession(sessionId = "sess-stale-replace")
        val genA = session.beginPlanningTurn().getOrThrow()
        val planA = samplePlan(planId = "plan-A")
        assertTrue(session.awaitPlanConfirmation(genA, planA).isSuccess)

        // Cancel Plan A and replace it with Plan B on a newer generation.
        session.cancelActiveTurn()
        val genB = session.beginPlanningTurn().getOrThrow()
        val planB = samplePlan(planId = "plan-B")
        assertTrue(session.awaitPlanConfirmation(genB, planB).isSuccess)

        // A. Stale confirm for Plan A must fail and leave Plan B untouched.
        assertTrue(session.confirmPendingPlan(genA, "plan-A").isFailure)
        assertEquals(AgentSessionState.AWAITING_PLAN_CONFIRMATION, session.snapshot.value.state)
        assertEquals(planB, session.snapshot.value.pendingPlan)

        // B. Stale reject for Plan A must fail and leave Plan B untouched.
        assertTrue(session.rejectPendingPlan(genA, "plan-A", "Stale decline").isFailure)
        assertEquals(AgentSessionState.AWAITING_PLAN_CONFIRMATION, session.snapshot.value.state)
        assertEquals(planB, session.snapshot.value.pendingPlan)

        // G. Wrong plan ID with current generation must fail.
        assertTrue(session.confirmPendingPlan(genB, "wrong-id").isFailure)
        assertTrue(session.rejectPendingPlan(genB, "wrong-id", "Wrong").isFailure)
        assertEquals(planB, session.snapshot.value.pendingPlan)

        // H. Wrong generation with current plan ID must fail.
        assertTrue(session.confirmPendingPlan(genA, "plan-B").isFailure)
        assertTrue(session.rejectPendingPlan(genA, "plan-B", "Wrong").isFailure)
        assertEquals(planB, session.snapshot.value.pendingPlan)

        // C. Correct confirmation of Plan B succeeds.
        val confirmed = session.confirmPendingPlan(genB, "plan-B")
        assertTrue(confirmed.isSuccess)
        assertEquals(planB, confirmed.getOrThrow())
        assertEquals(AgentSessionState.PLAN_READY, session.snapshot.value.state)
        assertNull(session.snapshot.value.pendingPlan)
        assertEquals(planB, session.snapshot.value.currentPlan)
    }

    @Test
    fun correctRejectionAndPostCancelOrResetConfirmationsBehaveSafely() {
        val session = AgentSession(sessionId = "sess-stale-lifecycle")

        // D. Correct rejection of Plan B.
        val gen1 = session.beginPlanningTurn().getOrThrow()
        val planB = samplePlan(planId = "plan-B")
        assertTrue(session.awaitPlanConfirmation(gen1, planB).isSuccess)
        assertTrue(session.rejectPendingPlan(gen1, "plan-B", "Declined B").isSuccess)
        assertEquals(AgentSessionState.REJECTED, session.snapshot.value.state)
        assertNull(session.snapshot.value.pendingPlan)

        // E. Confirmation after cancellation fails.
        val gen2 = session.beginPlanningTurn().getOrThrow()
        val planC = samplePlan(planId = "plan-C")
        assertTrue(session.awaitPlanConfirmation(gen2, planC).isSuccess)
        session.cancelActiveTurn()
        assertTrue(session.confirmPendingPlan(gen2, "plan-C").isFailure)
        assertEquals(AgentSessionState.CANCELLED, session.snapshot.value.state)

        // F. Confirmation after resetToIdle fails.
        val gen3 = session.beginPlanningTurn().getOrThrow()
        val planD = samplePlan(planId = "plan-D")
        assertTrue(session.awaitPlanConfirmation(gen3, planD).isSuccess)
        session.resetToIdle()
        assertTrue(session.confirmPendingPlan(gen3, "plan-D").isFailure)
        assertEquals(AgentSessionState.IDLE, session.snapshot.value.state)
    }
}
