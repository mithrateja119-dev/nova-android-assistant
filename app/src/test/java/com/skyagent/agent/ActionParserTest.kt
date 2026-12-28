package com.skyagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionParserTest {

    private val parser = ActionParser()
    private val youtubeId = "com.google.android.youtube"

    // --- 1–5. Valid plans & round-trips ---

    @Test
    fun parsesValidOpenApplicationPlan() {
        val json = """
            {
              "planId": "plan-1",
              "goal": "Open YouTube",
              "intent": "OPEN_APPLICATION",
              "targetAppId": "$youtubeId",
              "steps": [
                { "stepId": "s1", "stepType": "OPEN_APPLICATION", "appId": "$youtubeId" }
              ]
            }
        """.trimIndent()

        val result = parser.parse(json)
        assertTrue(result is PlanParseResult.Success)
        val plan = (result as PlanParseResult.Success).plan
        assertEquals("plan-1", plan.planId)
        assertEquals("Open YouTube", plan.goal)
        assertEquals(IntentCategory.OPEN_APPLICATION, plan.intent)
        assertEquals(youtubeId, plan.targetAppId)
        assertEquals(1, plan.steps.size)
        assertEquals(PlanStep.OpenApplication("s1", youtubeId), plan.steps[0])
        assertEquals(PlanStep.COST_OPEN_APPLICATION, plan.estimatedStateChangingActions)
    }

    @Test
    fun parsesValidSearchPlan() {
        val json = """
            {
              "planId": "plan-2",
              "goal": "Search YouTube for Python tutorials",
              "intent": "SEARCH",
              "targetAppId": "$youtubeId",
              "steps": [
                { "stepId": "s1", "stepType": "OPEN_APPLICATION", "appId": "$youtubeId" },
                { "stepId": "s2", "stepType": "SEARCH", "appId": "$youtubeId", "query": "Python tutorials" }
              ]
            }
        """.trimIndent()

        val result = parser.parse(json)
        assertTrue(result is PlanParseResult.Success)
        val plan = (result as PlanParseResult.Success).plan
        assertEquals(2, plan.steps.size)
        assertEquals(PlanStep.SearchInApp("s2", youtubeId, "Python tutorials"), plan.steps[1])
        assertEquals(
            PlanStep.COST_OPEN_APPLICATION + PlanStep.COST_SEARCH_IN_APP,
            plan.estimatedStateChangingActions
        )
    }

    @Test
    fun parsesValidNavigatePlan() {
        val json = """
            {
              "planId": "plan-3",
              "goal": "Open subscriptions in YouTube",
              "intent": "APP_NAVIGATION",
              "targetAppId": "$youtubeId",
              "steps": [
                { "stepId": "s1", "stepType": "NAVIGATE", "appId": "$youtubeId", "destination": "Subscriptions" }
              ]
            }
        """.trimIndent()

        val result = parser.parse(json)
        assertTrue(result is PlanParseResult.Success)
        val plan = (result as PlanParseResult.Success).plan
        assertEquals(PlanStep.NavigateInApp("s1", youtubeId, "Subscriptions"), plan.steps[0])
        assertEquals(PlanStep.COST_NAVIGATE_IN_APP, plan.estimatedStateChangingActions)
    }

    @Test
    fun parsesValidGoBackPlanWithNullTargetAppId() {
        val json = """
            {
              "planId": "plan-4",
              "goal": "Go back",
              "intent": "APP_NAVIGATION",
              "targetAppId": null,
              "steps": [
                { "stepId": "s1", "stepType": "GO_BACK" }
              ]
            }
        """.trimIndent()

        val result = parser.parse(json)
        assertTrue(result is PlanParseResult.Success)
        val plan = (result as PlanParseResult.Success).plan
        assertEquals(null, plan.targetAppId)
        assertEquals(PlanStep.GoBack("s1"), plan.steps[0])
        assertEquals(PlanStep.COST_GO_BACK, plan.estimatedStateChangingActions)
    }

    @Test
    fun encoderParserRoundTripPreservesExactTaskPlan() {
        val original = TaskPlan(
            planId = "plan-rt-1",
            goal = "Open YouTube and search for \"Kotlin\"",
            intent = IntentCategory.MULTI_STEP_TASK,
            targetAppId = youtubeId,
            steps = listOf(
                PlanStep.OpenApplication("step-1", youtubeId),
                PlanStep.SearchInApp("step-2", youtubeId, "Kotlin & Coroutines \\ 101\nLine 2"),
                PlanStep.NavigateInApp("step-3", youtubeId, "Home / Feed"),
                PlanStep.GoBack("step-4")
            )
        )

        val encoded = PlanJsonEncoder.encodeCandidatePlan(
            planId = original.planId,
            goal = original.goal,
            intent = original.intent,
            targetAppId = original.targetAppId,
            steps = original.steps
        )
        val parsed = parser.parse(encoded)
        assertTrue(parsed is PlanParseResult.Success)
        val reconstructed = (parsed as PlanParseResult.Success).plan
        assertEquals(original, reconstructed)
        assertEquals(original.estimatedStateChangingActions, reconstructed.estimatedStateChangingActions)
    }

    // --- 6–16. Schema & semantic field rejections ---

    @Test
    fun rejectsMissingAndBlankTopLevelFields() {
        assertRejected(
            """{"goal":"Open","intent":"OPEN_APPLICATION","targetAppId":null,"steps":[{"stepId":"s1","stepType":"GO_BACK"}]}""",
            ActionParser.ERROR_MISSING_FIELD
        )
        assertRejected(
            """{"planId":"   ","goal":"Open","intent":"OPEN_APPLICATION","targetAppId":null,"steps":[{"stepId":"s1","stepType":"GO_BACK"}]}""",
            ActionParser.ERROR_BLANK_FIELD
        )
        assertRejected(
            """{"planId":"p1","intent":"APP_NAVIGATION","targetAppId":null,"steps":[{"stepId":"s1","stepType":"GO_BACK"}]}""",
            ActionParser.ERROR_MISSING_FIELD
        )
        assertRejected(
            """{"planId":"p1","goal":"Go","intent":"NOT_A_REAL_INTENT","targetAppId":null,"steps":[{"stepId":"s1","stepType":"GO_BACK"}]}""",
            ActionParser.ERROR_INVALID_INTENT
        )
        assertRejected(
            """{"planId":"p1","goal":"Go","intent":"APP_NAVIGATION","targetAppId":123,"steps":[{"stepId":"s1","stepType":"GO_BACK"}]}""",
            ActionParser.ERROR_INVALID_TYPE
        )
        assertRejected(
            """{"planId":"p1","goal":"Go","intent":"APP_NAVIGATION","targetAppId":"   ","steps":[{"stepId":"s1","stepType":"GO_BACK"}]}""",
            ActionParser.ERROR_BLANK_FIELD
        )
        assertRejected(
            """{"planId":"p1","goal":"Go","intent":"APP_NAVIGATION","targetAppId":null}""",
            ActionParser.ERROR_MISSING_FIELD
        )
        assertRejected(
            """{"planId":"p1","goal":"Go","intent":"APP_NAVIGATION","targetAppId":null,"steps":[]}""",
            ActionParser.ERROR_EMPTY_STEPS
        )
    }

    @Test
    fun rejectsStepValidationErrorsAndNonExecutableStepTypes() {
        assertRejected(
            """{"planId":"p1","goal":"Go","intent":"APP_NAVIGATION","targetAppId":null,"steps":[{"stepType":"GO_BACK"}]}""",
            ActionParser.ERROR_MISSING_FIELD
        )
        assertRejected(
            """{"planId":"p1","goal":"Go","intent":"APP_NAVIGATION","targetAppId":null,"steps":[{"stepId":"  ","stepType":"GO_BACK"}]}""",
            ActionParser.ERROR_BLANK_FIELD
        )
        assertRejected(
            """{"planId":"p1","goal":"Go","intent":"APP_NAVIGATION","targetAppId":null,"steps":[{"stepId":"s1","stepType":"GO_BACK"},{"stepId":"s1","stepType":"GO_BACK"}]}""",
            ActionParser.ERROR_DUPLICATE_STEP_ID
        )
        assertRejected(
            """{"planId":"p1","goal":"Go","intent":"APP_NAVIGATION","targetAppId":null,"steps":[{"stepId":"s1","stepType":"RUN_SHELL"}]}""",
            ActionParser.ERROR_UNKNOWN_STEP_TYPE
        )
        assertRejected(
            """{"planId":"p1","goal":"Ask","intent":"GENERAL_QUESTION","targetAppId":null,"steps":[{"stepId":"s1","stepType":"ANSWER_QUESTION","prompt":"Hi"}]}""",
            ActionParser.ERROR_UNKNOWN_STEP_TYPE
        )
        assertRejected(
            """{"planId":"p1","goal":"Ask","intent":"CLARIFICATION_REQUIRED","targetAppId":null,"steps":[{"stepId":"s1","stepType":"ASK_CLARIFICATION","question":"What?"}]}""",
            ActionParser.ERROR_UNKNOWN_STEP_TYPE
        )
    }

    @Test
    fun rejectsInvalidStepArguments() {
        assertRejected(
            """{"planId":"p1","goal":"S","intent":"SEARCH","targetAppId":"$youtubeId","steps":[{"stepId":"s1","stepType":"SEARCH","appId":"$youtubeId","query":42}]}""",
            ActionParser.ERROR_INVALID_TYPE
        )
        assertRejected(
            """{"planId":"p1","goal":"S","intent":"SEARCH","targetAppId":"$youtubeId","steps":[{"stepId":"s1","stepType":"SEARCH","appId":"$youtubeId","query":"   "}]}""",
            ActionParser.ERROR_BLANK_FIELD
        )
        assertRejected(
            """{"planId":"p1","goal":"O","intent":"OPEN_APPLICATION","targetAppId":"$youtubeId","steps":[{"stepId":"s1","stepType":"OPEN_APPLICATION"}]}""",
            ActionParser.ERROR_MISSING_FIELD
        )
        assertRejected(
            """{"planId":"p1","goal":"N","intent":"APP_NAVIGATION","targetAppId":"$youtubeId","steps":[{"stepId":"s1","stepType":"NAVIGATE","appId":"$youtubeId","destination":""}]}""",
            ActionParser.ERROR_BLANK_FIELD
        )
    }

    // --- 17–23. Unknown and forbidden planner-controlled fields ---

    @Test
    fun rejectsUnknownAndForbiddenTopLevelAndStepFields() {
        assertRejected(
            """{"planId":"p1","goal":"G","intent":"APP_NAVIGATION","targetAppId":null,"extra":true,"steps":[{"stepId":"s1","stepType":"GO_BACK"}]}""",
            ActionParser.ERROR_UNKNOWN_FIELD
        )
        assertRejected(
            """{"planId":"p1","goal":"G","intent":"APP_NAVIGATION","targetAppId":null,"steps":[{"stepId":"s1","stepType":"GO_BACK","extra":"x"}]}""",
            ActionParser.ERROR_UNKNOWN_FIELD
        )

        val forbiddenFields = listOf(
            "estimatedActionCost" to "1",
            "estimatedStateChangingActions" to "1",
            "requiresUserConfirmation" to "false",
            "executableCode" to "\"rm -rf /\"",
            "shellCommand" to "\"ls\"",
            "arbitraryIntent" to "\"android.intent.action.CALL\""
        )
        for ((field, value) in forbiddenFields) {
            assertRejected(
                """{"planId":"p1","goal":"G","intent":"APP_NAVIGATION","targetAppId":null,"$field":$value,"steps":[{"stepId":"s1","stepType":"GO_BACK"}]}""",
                ActionParser.ERROR_FORBIDDEN_FIELD
            )
            assertRejected(
                """{"planId":"p1","goal":"G","intent":"APP_NAVIGATION","targetAppId":null,"steps":[{"stepId":"s1","stepType":"GO_BACK","$field":$value}]}""",
                ActionParser.ERROR_FORBIDDEN_FIELD
            )
        }
    }

    // --- 24–31. Strict JSON syntax rejections ---

    @Test
    fun rejectsMalformedJsonAndSyntaxViolations() {
        assertRejected("", ActionParser.ERROR_MALFORMED_JSON)
        assertRejected("{not valid json}", ActionParser.ERROR_MALFORMED_JSON)
        assertRejected("""{"planId":"unterminated""", ActionParser.ERROR_MALFORMED_JSON)
        assertRejected("""{"planId":"\a","goal":"G","intent":"APP_NAVIGATION","targetAppId":null,"steps":[]}""", ActionParser.ERROR_INVALID_ESCAPE)
        assertRejected("""{"planId":"\u123Z","goal":"G","intent":"APP_NAVIGATION","targetAppId":null,"steps":[]}""", ActionParser.ERROR_INVALID_ESCAPE)
        assertRejected("""{"planId":"\uD83D","goal":"G","intent":"APP_NAVIGATION","targetAppId":null,"steps":[]}""", ActionParser.ERROR_INVALID_SURROGATE)
        assertRejected("""{"planId":"\uDE00","goal":"G","intent":"APP_NAVIGATION","targetAppId":null,"steps":[]}""", ActionParser.ERROR_INVALID_SURROGATE)
        assertRejected("""{"planId":"p1","planId":"p2","goal":"G","intent":"APP_NAVIGATION","targetAppId":null,"steps":[{"stepId":"s1","stepType":"GO_BACK"}]}""", ActionParser.ERROR_DUPLICATE_KEY)
        assertRejected("""{"planId":"p1","goal":"G","intent":"APP_NAVIGATION","targetAppId":null,"steps":[{"stepId":"s1","stepType":"GO_BACK"}]} trailing""", ActionParser.ERROR_TRAILING_CONTENT)
        assertRejected("""{"planId":"p1","goal":"G","intent":"APP_NAVIGATION","targetAppId":null,"steps":[{"stepId":"s1","stepType":"GO_BACK"},]}""", ActionParser.ERROR_MALFORMED_JSON)
        assertRejected("""{"planId":"p1","goal":"G","intent":"APP_NAVIGATION","targetAppId":null,"steps":[{"stepId":"s1","stepType":"GO_BACK",}]}""", ActionParser.ERROR_MALFORMED_JSON)
        assertRejected("""{"planId":"p1","goal":"G","intent":"APP_NAVIGATION","targetAppId":01,"steps":[]}""", ActionParser.ERROR_INVALID_NUMBER)
        assertRejected("""{"planId":"p1","goal":"G","intent":"APP_NAVIGATION","targetAppId":1.,"steps":[]}""", ActionParser.ERROR_INVALID_NUMBER)
        assertRejected("""["not", "an", "object"]""", ActionParser.ERROR_INVALID_TYPE)
    }

    // --- 32–35. Resource & size limits ---

    @Test
    fun rejectsExcessiveNestingOversizedPayloadAndOversizedFields() {
        val deepJson = "[".repeat(12) + "]".repeat(12)
        assertRejected(deepJson, ActionParser.ERROR_MAX_DEPTH_EXCEEDED)

        val oversizedPayload = "\"" + "a".repeat(ActionParserLimits.DEFAULT_MAX_PAYLOAD_BYTES + 10) + "\""
        assertRejected(oversizedPayload, ActionParser.ERROR_PAYLOAD_TOO_LARGE)

        val longQuery = "q".repeat(ActionParserLimits.DEFAULT_MAX_QUERY_LENGTH + 1)
        assertRejected(
            """{"planId":"p1","goal":"S","intent":"SEARCH","targetAppId":"$youtubeId","steps":[{"stepId":"s1","stepType":"SEARCH","appId":"$youtubeId","query":"$longQuery"}]}""",
            ActionParser.ERROR_FIELD_TOO_LONG
        )

        val longAppId = "a".repeat(ActionParserLimits.DEFAULT_MAX_APP_ID_LENGTH + 1)
        assertRejected(
            """{"planId":"p1","goal":"O","intent":"OPEN_APPLICATION","targetAppId":"$longAppId","steps":[{"stepId":"s1","stepType":"OPEN_APPLICATION","appId":"$longAppId"}]}""",
            ActionParser.ERROR_FIELD_TOO_LONG
        )

        val nineSteps = (1..9).joinToString(",") { """{"stepId":"s$it","stepType":"GO_BACK"}""" }
        assertRejected(
            """{"planId":"p1","goal":"Many","intent":"APP_NAVIGATION","targetAppId":null,"steps":[$nineSteps]}""",
            ActionParser.ERROR_TOO_MANY_STEPS
        )
    }

    // --- 40–42. Control characters, Unicode, surrogate pairs & atomicity ---

    @Test
    fun rejectsUnescapedControlCharsAndPreservesValidEscapedUnicodeAndSurrogatePairs() {
        assertRejected(
            "{\"planId\":\"p1\",\"goal\":\"bad\nline\",\"intent\":\"APP_NAVIGATION\",\"targetAppId\":null,\"steps\":[{\"stepId\":\"s1\",\"stepType\":\"GO_BACK\"}]}",
            ActionParser.ERROR_MALFORMED_JSON
        )

        // Valid surrogate pair (\uD83D\uDE80 = 🚀) + escaped slash + unicode + punctuation.
        val json = """{"planId":"p-uni","goal":"Search","intent":"SEARCH","targetAppId":"$youtubeId","steps":[{"stepId":"s1","stepType":"SEARCH","appId":"$youtubeId","query":"café 日本語 \/ \uD83D\uDE80; a:b,c!\n\t\r\b\f \"hi\" \\"}]}"""
        val result = parser.parse(json)
        assertTrue(result is PlanParseResult.Success)
        val step = (result as PlanParseResult.Success).plan.steps[0] as PlanStep.SearchInApp
        assertEquals("café 日本語 / 🚀; a:b,c!\n\t\r\b\u000C \"hi\" \\", step.query)
    }

    @Test
    fun validFirstStepFollowedByInvalidSecondStepRejectsAtomically() {
        val json = """
            {
              "planId": "plan-atomic",
              "goal": "Mixed valid and invalid",
              "intent": "MULTI_STEP_TASK",
              "targetAppId": "$youtubeId",
              "steps": [
                { "stepId": "s1", "stepType": "OPEN_APPLICATION", "appId": "$youtubeId" },
                { "stepId": "s2", "stepType": "EXEC_ARBITRARY", "cmd": "whoami" }
              ]
            }
        """.trimIndent()

        val result = parser.parse(json)
        assertTrue(result is PlanParseResult.Rejected)
        assertEquals(ActionParser.ERROR_UNKNOWN_STEP_TYPE, (result as PlanParseResult.Rejected).code)
    }

    private fun assertRejected(json: String, expectedCode: String) {
        val result = parser.parse(json)
        assertTrue("Expected Rejected($expectedCode) but got $result for: $json", result is PlanParseResult.Rejected)
        assertEquals(expectedCode, (result as PlanParseResult.Rejected).code)
    }
}
