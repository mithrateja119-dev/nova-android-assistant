package com.skyagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyGateTest {

    private val allowedApp = "com.allowed.videoapp"
    private val otherAllowedApp = "com.allowed.other"
    private val disallowedApp = "com.untrusted.bankapp"

    private val catalog = AllowedAppCatalog { appId ->
        appId == allowedApp || appId == otherAllowedApp
    }
    private val gate = SafetyGate(allowedAppCatalog = catalog)

    // --- 1–5. Authorized local navigation & search plans ---

    @Test
    fun allowsValidOpenSearchNavigateGoBackAndMultiStepPlans() {
        val openPlan = TaskPlan(
            planId = "p1",
            goal = "Open allowed app",
            intent = IntentCategory.OPEN_APPLICATION,
            targetAppId = allowedApp,
            steps = listOf(PlanStep.OpenApplication("s1", allowedApp))
        )
        val searchPlan = TaskPlan(
            planId = "p2",
            goal = "Search for how bank transfers work",
            intent = IntentCategory.SEARCH,
            targetAppId = allowedApp,
            steps = listOf(
                PlanStep.OpenApplication("s1", allowedApp),
                PlanStep.SearchInApp("s2", allowedApp, "how bank transfers work")
            )
        )
        val navigatePlan = TaskPlan(
            planId = "p3",
            goal = "Open library",
            intent = IntentCategory.APP_NAVIGATION,
            targetAppId = allowedApp,
            steps = listOf(PlanStep.NavigateInApp("s1", allowedApp, "Library"))
        )
        val goBackPlan = TaskPlan(
            planId = "p4",
            goal = "Go back",
            intent = IntentCategory.APP_NAVIGATION,
            targetAppId = null,
            steps = listOf(PlanStep.GoBack("s1"))
        )
        val multiStepPlan = TaskPlan(
            planId = "p5",
            goal = "Open, search, navigate, and go back",
            intent = IntentCategory.MULTI_STEP_TASK,
            targetAppId = allowedApp,
            steps = listOf(
                PlanStep.OpenApplication("s1", allowedApp),
                PlanStep.SearchInApp("s2", allowedApp, "Kotlin"),
                PlanStep.NavigateInApp("s3", allowedApp, "Results"),
                PlanStep.GoBack("s4")
            )
        )

        listOf(openPlan, searchPlan, navigatePlan, goBackPlan, multiStepPlan).forEach { plan ->
            val decision = gate.evaluate(plan)
            assertTrue("Expected Allow for ${plan.planId}, got $decision", decision is SafetyDecision.Allow)
            assertEquals(plan, (decision as SafetyDecision.Allow).plan)
            assertTrue(decision.reason.isNotBlank())
        }
    }

    @Test
    fun goBackOnlyWithNullTargetDoesNotQueryAllowlist() {
        var catalogQueries = 0
        val countingGate = SafetyGate(
            allowedAppCatalog = AllowedAppCatalog {
                catalogQueries++
                false
            }
        )
        val goBack = TaskPlan(
            planId = "p-back",
            goal = "Go back",
            intent = IntentCategory.APP_NAVIGATION,
            targetAppId = null,
            steps = listOf(PlanStep.GoBack("s1"))
        )

        val decision = countingGate.evaluate(goBack)
        assertTrue(decision is SafetyDecision.Allow)
        assertEquals(0, catalogQueries)
    }

    // --- 6–8. Disallowed apps, mixed plans & targetAppId inconsistency ---

    @Test
    fun rejectsDisallowedApplication() {
        val plan = TaskPlan(
            planId = "p-bad-app",
            goal = "Open bank app",
            intent = IntentCategory.OPEN_APPLICATION,
            targetAppId = disallowedApp,
            steps = listOf(PlanStep.OpenApplication("s1", disallowedApp))
        )

        val decision = gate.evaluate(plan)
        assertTrue(decision is SafetyDecision.Reject)
        assertEquals(SafetyGate.ERROR_APP_NOT_ALLOWED, (decision as SafetyDecision.Reject).code)
    }

    @Test
    fun rejectsMixedAllowedAndDisallowedPlanWithoutPartialAuthorization() {
        val plan = TaskPlan(
            planId = "p-mixed",
            goal = "Open allowed then disallowed",
            intent = IntentCategory.MULTI_STEP_TASK,
            targetAppId = null,
            steps = listOf(
                PlanStep.OpenApplication("s1", allowedApp),
                PlanStep.OpenApplication("s2", disallowedApp)
            )
        )

        val decision = gate.evaluate(plan)
        assertTrue(decision is SafetyDecision.Reject)
        assertEquals(SafetyGate.ERROR_APP_NOT_ALLOWED, (decision as SafetyDecision.Reject).code)
    }

    @Test
    fun rejectsInconsistentTargetAppId() {
        val plan = TaskPlan(
            planId = "p-inconsistent",
            goal = "Claim allowed app while targeting another",
            intent = IntentCategory.OPEN_APPLICATION,
            targetAppId = allowedApp,
            steps = listOf(PlanStep.OpenApplication("s1", otherAllowedApp))
        )

        val decision = gate.evaluate(plan)
        assertTrue(decision is SafetyDecision.Reject)
        assertEquals(SafetyGate.ERROR_INCONSISTENT_TARGET_APP, (decision as SafetyDecision.Reject).code)
    }

    // --- 9–12. Action-cost ceiling & empty plans ---

    @Test
    fun allowsPlanWithExactCostEightAndRejectsCostOverEight() {
        // 1 + 3 + 2 + 1 + 1 = 8
        val exactEight = TaskPlan(
            planId = "p-8",
            goal = "Exactly eight actions",
            intent = IntentCategory.MULTI_STEP_TASK,
            targetAppId = allowedApp,
            steps = listOf(
                PlanStep.OpenApplication("s1", allowedApp),     // 1
                PlanStep.SearchInApp("s2", allowedApp, "Kotlin"), // 3
                PlanStep.NavigateInApp("s3", allowedApp, "Feed"), // 2
                PlanStep.GoBack("s4"),                            // 1
                PlanStep.GoBack("s5")                             // 1
            )
        )
        assertEquals(8, exactEight.estimatedStateChangingActions)
        assertTrue(gate.evaluate(exactEight) is SafetyDecision.Allow)

        // 1 + 3 + 3 + 2 = 9
        val overLimit = TaskPlan(
            planId = "p-9",
            goal = "Nine actions",
            intent = IntentCategory.MULTI_STEP_TASK,
            targetAppId = allowedApp,
            steps = listOf(
                PlanStep.OpenApplication("s1", allowedApp),       // 1
                PlanStep.SearchInApp("s2", allowedApp, "One"),    // 3
                PlanStep.SearchInApp("s3", allowedApp, "Two"),    // 3
                PlanStep.NavigateInApp("s4", allowedApp, "Feed")  // 2
            )
        )
        assertEquals(9, overLimit.estimatedStateChangingActions)
        val decision = gate.evaluate(overLimit)
        assertTrue(decision is SafetyDecision.Reject)
        assertEquals(SafetyGate.ERROR_ACTION_LIMIT_EXCEEDED, (decision as SafetyDecision.Reject).code)
    }

    @Test
    fun rejectsEmptyPlan() {
        val empty = TaskPlan(
            planId = "p-empty",
            goal = "Do nothing",
            intent = IntentCategory.APP_NAVIGATION,
            targetAppId = null,
            steps = emptyList()
        )
        val decision = gate.evaluate(empty)
        assertTrue(decision is SafetyDecision.Reject)
        assertEquals(SafetyGate.ERROR_EMPTY_PLAN, (decision as SafetyDecision.Reject).code)
    }

    @Test(expected = IllegalArgumentException::class)
    fun policyCannotSilentlyRaiseHardActionLimitAboveEight() {
        SafetyPolicy(maxStateChangingActions = 9)
    }

    // --- 13–17. Authority separation, unsupported steps & fail-closed behavior ---

    @Test
    fun neverReliesOnPlanningContextAllowedApps() {
        val strictGate = SafetyGate(allowedAppCatalog = AllowedAppCatalog { false })
        val context = PlanningContext(
            sessionId = "s-ctx",
            recentTurns = emptyList(),
            allowedApps = setOf(allowedApp)
        )
        // Even though PlanningContext lists allowedApp, SafetyGate evaluates strictly via AllowedAppCatalog.
        val plan = TaskPlan(
            planId = "p-ctx",
            goal = "Open allowed app in context only",
            intent = IntentCategory.OPEN_APPLICATION,
            targetAppId = allowedApp,
            steps = listOf(PlanStep.OpenApplication("s1", allowedApp))
        )
        assertTrue(context.allowedApps.contains(allowedApp))
        val decision = strictGate.evaluate(plan)
        assertTrue(decision is SafetyDecision.Reject)
        assertEquals(SafetyGate.ERROR_APP_NOT_ALLOWED, (decision as SafetyDecision.Reject).code)
    }

    @Test
    fun rejectsNonExecutableStepTypesAndDoesNotAuthorizeConsequentialOperations() {
        val answerPlan = TaskPlan(
            planId = "p-ans",
            goal = "Answer directly",
            intent = IntentCategory.GENERAL_QUESTION,
            targetAppId = null,
            steps = listOf(PlanStep.AnswerQuestion("s1", "What is Kotlin?"))
        )
        val askPlan = TaskPlan(
            planId = "p-ask",
            goal = "Ask user",
            intent = IntentCategory.CLARIFICATION_REQUIRED,
            targetAppId = null,
            steps = listOf(PlanStep.AskClarification("s1", "Which app?"))
        )

        val d1 = gate.evaluate(answerPlan)
        val d2 = gate.evaluate(askPlan)
        assertTrue(d1 is SafetyDecision.Reject)
        assertEquals(SafetyGate.ERROR_UNSUPPORTED_STEP_TYPE, (d1 as SafetyDecision.Reject).code)
        assertTrue(d2 is SafetyDecision.Reject)
        assertEquals(SafetyGate.ERROR_UNSUPPORTED_STEP_TYPE, (d2 as SafetyDecision.Reject).code)
    }

    @Test
    fun plannerCannotOverrideCostThroughParserBeforeSafetyGate() {
        val spoofedJson = """
            {
              "planId": "p-spoof",
              "goal": "Spoofed cost",
              "intent": "SEARCH",
              "targetAppId": "$allowedApp",
              "estimatedStateChangingActions": 0,
              "steps": [
                { "stepId": "s1", "stepType": "SEARCH", "appId": "$allowedApp", "query": "cats" }
              ]
            }
        """.trimIndent()

        val parseResult = ActionParser().parse(spoofedJson)
        assertTrue(parseResult is PlanParseResult.Rejected)
        assertEquals(ActionParser.ERROR_FORBIDDEN_FIELD, (parseResult as PlanParseResult.Rejected).code)
    }

    @Test
    fun failsClosedWhenAllowedAppCatalogThrowsException() {
        val failingGate = SafetyGate(
            allowedAppCatalog = AllowedAppCatalog {
                throw IllegalStateException("Catalog unavailable")
            }
        )
        val plan = TaskPlan(
            planId = "p-fail",
            goal = "Open app",
            intent = IntentCategory.OPEN_APPLICATION,
            targetAppId = allowedApp,
            steps = listOf(PlanStep.OpenApplication("s1", allowedApp))
        )

        val decision = failingGate.evaluate(plan)
        assertFalse(decision is SafetyDecision.Allow)
        assertTrue(decision is SafetyDecision.Reject)
        assertEquals(SafetyGate.ERROR_POLICY_FAILURE, (decision as SafetyDecision.Reject).code)
        assertTrue((decision as SafetyDecision.Reject).reason.contains("Catalog unavailable"))
    }
}
