package com.skyagent.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ActionPlannerTest {

    private val youtubeId = "com.google.android.youtube"

    private val testContext = PlanningContext(
        sessionId = "sess-test-1",
        recentTurns = listOf(
            ConversationTurn(
                id = "turn-1",
                role = MessageRole.USER,
                text = "Open YouTube",
                timestampMs = 1_000L,
                source = TranscriptSource.VOICE_NATURAL_VAD
            )
        ),
        allowedApps = setOf(youtubeId)
    )

    private val router = IntentRouter { alias ->
        when (alias) {
            "youtube", "yt" -> youtubeId
            else -> null
        }
    }

    // --- A. Request construction & validation ---

    @Test
    fun buildsImmutableRequestWithExpectedMetadata() = runTest {
        val fake = FakePlanningBackend()
        fake.enqueueResponse(
            RawPlanResponse.StructuredJson(json = """{"planId":"p1","steps":[]}""", backendId = fake.backendId)
        )
        val planner = ActionPlanner(
            backend = fake,
            requestIdProvider = { "req-42" }
        )
        val classification = router.classify("Open YouTube")

        val outcome = planner.planWithMetadata(
            utterance = "  Open YouTube  ",
            classification = classification,
            context = testContext,
            turnGeneration = 7L
        )

        assertEquals("req-42", outcome.request.requestId)
        assertEquals(7L, outcome.request.turnGeneration)
        assertEquals("Open YouTube", outcome.request.utterance)
        assertEquals(classification, outcome.request.classification)
        assertEquals(testContext, outcome.request.context)
        assertEquals(outcome.request, fake.lastRequest)
        assertTrue(outcome.response is RawPlanResponse.StructuredJson)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBlankUtterance() = runTest {
        val planner = ActionPlanner(FakePlanningBackend(), requestIdProvider = { "req-1" })
        planner.plan("   ", router.classify("Open YouTube"), testContext, turnGeneration = 0L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNegativeTurnGeneration() = runTest {
        val planner = ActionPlanner(FakePlanningBackend(), requestIdProvider = { "req-1" })
        planner.plan("Open YouTube", router.classify("Open YouTube"), testContext, turnGeneration = -1L)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBlankRequestId() = runTest {
        val planner = ActionPlanner(FakePlanningBackend(), requestIdProvider = { "  " })
        planner.plan("Open YouTube", router.classify("Open YouTube"), testContext, turnGeneration = 0L)
    }

    // --- B. Delegation ---

    @Test
    fun delegatesAllSupportedCategoriesToBackend() = runTest {
        val cases = listOf(
            "Open YouTube",
            "Go back",
            "Search YouTube for Kotlin",
            "Open YouTube and search for Python tutorials",
            "What is Kotlin?"
        )

        for ((index, utterance) in cases.withIndex()) {
            val fake = FakePlanningBackend()
            val expected = RawPlanResponse.Unsupported("scripted-$index", fake.backendId)
            fake.enqueueResponse(expected)
            val planner = ActionPlanner(fake, requestIdProvider = { "req-$index" })

            val result = planner.plan(
                utterance = utterance,
                classification = router.classify(utterance),
                context = testContext,
                turnGeneration = index.toLong()
            )

            assertEquals("Expected backend call for '$utterance'", 1, fake.callCount)
            assertEquals(expected, result)
            assertEquals(utterance, fake.lastRequest?.utterance)
        }
    }

    // --- C. Routing ---

    @Test
    fun unsupportedRequestNeverCallsBackend() = runTest {
        val fake = FakePlanningBackend()
        val planner = ActionPlanner(fake, requestIdProvider = { "req-u" })

        val result = planner.plan(
            utterance = "Transfer money",
            classification = router.classify("Transfer money"),
            context = testContext,
            turnGeneration = 1L
        )

        assertFalse(fake.wasCalled)
        assertTrue(result is RawPlanResponse.Unsupported)
        assertEquals(ActionPlanner.PLANNER_ROUTER_ID, result.backendId)
    }

    @Test
    fun clarificationRequiredNeverCallsBackendAndDoesNotInventSlots() = runTest {
        val fake = FakePlanningBackend()
        val planner = ActionPlanner(fake, requestIdProvider = { "req-c" })

        val missingQuery = planner.plan(
            utterance = "Search YouTube",
            classification = router.classify("Search YouTube"),
            context = testContext,
            turnGeneration = 2L
        )
        val missingApp = planner.plan(
            utterance = "Search for cats",
            classification = router.classify("Search for cats"),
            context = testContext,
            turnGeneration = 3L
        )
        val multiApp = planner.plan(
            utterance = "Open YouTube and Instagram",
            classification = router.classify("Open YouTube and Instagram"),
            context = testContext,
            turnGeneration = 4L
        )

        assertFalse(fake.wasCalled)
        assertTrue(missingQuery is RawPlanResponse.ClarificationNeeded)
        assertTrue(missingApp is RawPlanResponse.ClarificationNeeded)
        assertTrue(multiApp is RawPlanResponse.ClarificationNeeded)
        assertFalse((missingApp as RawPlanResponse.ClarificationNeeded).question.contains("youtube", ignoreCase = true))
        assertFalse((missingQuery as RawPlanResponse.ClarificationNeeded).question.contains("cats", ignoreCase = true))
    }

    @Test
    fun generalQuestionReachesBackendAndDeterministicReturnsUnsupported() = runTest {
        val fake = FakePlanningBackend()
        val plannerWithFake = ActionPlanner(fake, requestIdProvider = { "req-q1" })
        plannerWithFake.plan(
            utterance = "Explain recursion",
            classification = router.classify("Explain recursion"),
            context = testContext,
            turnGeneration = 1L
        )
        assertTrue(fake.wasCalled)
        assertEquals(IntentCategory.GENERAL_QUESTION, fake.lastRequest?.classification?.category)

        val deterministicPlanner = ActionPlanner(
            DeterministicPlanningBackend(),
            requestIdProvider = { "req-q2" }
        )
        val res = deterministicPlanner.plan(
            utterance = "Explain recursion",
            classification = router.classify("Explain recursion"),
            context = testContext,
            turnGeneration = 1L
        )
        assertTrue(res is RawPlanResponse.Unsupported)
        assertEquals(DeterministicPlanningBackend.BACKEND_ID, res.backendId)
    }

    // --- D. Exception handling ---

    @Test
    fun backendExceptionConvertsToBackendFailure() = runTest {
        val fake = FakePlanningBackend()
        fake.exceptionToThrow = IllegalStateException("Provider crashed")
        val planner = ActionPlanner(fake, requestIdProvider = { "req-e" })

        val result = planner.plan(
            utterance = "Open YouTube",
            classification = router.classify("Open YouTube"),
            context = testContext,
            turnGeneration = 5L
        )

        assertTrue(result is RawPlanResponse.BackendFailure)
        val failure = result as RawPlanResponse.BackendFailure
        assertEquals(ActionPlanner.ERROR_BACKEND_EXCEPTION, failure.errorCode)
        assertEquals(fake.backendId, failure.backendId)
        assertTrue(failure.message.contains("Provider crashed"))
    }

    @Test
    fun backendReturnedFailurePropagatesDirectly() = runTest {
        val fake = FakePlanningBackend()
        val expected = RawPlanResponse.BackendFailure(
            errorCode = "TIMEOUT",
            message = "Backend timed out.",
            backendId = fake.backendId
        )
        fake.enqueueResponse(expected)
        val planner = ActionPlanner(fake, requestIdProvider = { "req-f" })

        val result = planner.plan(
            utterance = "Open YouTube",
            classification = router.classify("Open YouTube"),
            context = testContext,
            turnGeneration = 6L
        )

        assertEquals(expected, result)
    }

    @Test
    fun cancellationExceptionIsRethrownNotSwallowed() = runTest {
        val fake = FakePlanningBackend()
        fake.exceptionToThrow = CancellationException("Turn cancelled")
        val planner = ActionPlanner(fake, requestIdProvider = { "req-cancel" })

        var caughtCancellation = false
        try {
            planner.plan(
                utterance = "Open YouTube",
                classification = router.classify("Open YouTube"),
                context = testContext,
                turnGeneration = 1L
            )
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue(caughtCancellation)
    }

    // --- E. DeterministicPlanningBackend ---

    @Test
    fun deterministicPlansOpenAndLaunchApplication() = runTest {
        val planner = ActionPlanner(DeterministicPlanningBackend(), requestIdProvider = { "req-open" })

        listOf("Open YouTube", "Launch YouTube", "Could you open YouTube?").forEach { input ->
            val res = planner.plan(input, router.classify(input), testContext, turnGeneration = 1L)
            assertTrue(input, res is RawPlanResponse.StructuredJson)
            val parsed = TestJsonParser.parseObject((res as RawPlanResponse.StructuredJson).json)
            assertEquals("plan-req-open", parsed["planId"])
            assertEquals(IntentCategory.OPEN_APPLICATION.name, parsed["intent"])
            assertEquals(youtubeId, parsed["targetAppId"])
            assertNoForbiddenSecurityFields(parsed)

            val steps = parsed["steps"] as List<*>
            assertEquals(1, steps.size)
            val step = steps[0] as Map<*, *>
            assertEquals(PlanJsonEncoder.STEP_TYPE_OPEN_APPLICATION, step["stepType"])
            assertEquals(youtubeId, step["appId"])
            assertNoForbiddenSecurityFields(step)
        }
    }

    @Test
    fun deterministicPlansGoBackNavigation() = runTest {
        val planner = ActionPlanner(DeterministicPlanningBackend(), requestIdProvider = { "req-back" })

        listOf("Go back", "Return to previous screen").forEach { input ->
            val res = planner.plan(input, router.classify(input), testContext, turnGeneration = 2L)
            assertTrue(res is RawPlanResponse.StructuredJson)
            val parsed = TestJsonParser.parseObject((res as RawPlanResponse.StructuredJson).json)
            assertEquals(IntentCategory.APP_NAVIGATION.name, parsed["intent"])
            assertNull(parsed["targetAppId"])
            assertNoForbiddenSecurityFields(parsed)

            val steps = parsed["steps"] as List<*>
            assertEquals(1, steps.size)
            val step = steps[0] as Map<*, *>
            assertEquals(PlanJsonEncoder.STEP_TYPE_GO_BACK, step["stepType"])
            assertNoForbiddenSecurityFields(step)
        }
    }

    @Test
    fun deterministicPlansSearchApplicationAsOpenThenSearch() = runTest {
        val planner = ActionPlanner(DeterministicPlanningBackend(), requestIdProvider = { "req-search" })
        val res = planner.plan(
            utterance = "Search YouTube for Python tutorials",
            classification = router.classify("Search YouTube for Python tutorials"),
            context = testContext,
            turnGeneration = 3L
        )

        assertTrue(res is RawPlanResponse.StructuredJson)
        val parsed = TestJsonParser.parseObject((res as RawPlanResponse.StructuredJson).json)
        assertEquals(IntentCategory.SEARCH.name, parsed["intent"])
        assertEquals(youtubeId, parsed["targetAppId"])
        assertNoForbiddenSecurityFields(parsed)

        val steps = parsed["steps"] as List<*>
        assertEquals(2, steps.size)
        val openStep = steps[0] as Map<*, *>
        val searchStep = steps[1] as Map<*, *>
        assertEquals(PlanJsonEncoder.STEP_TYPE_OPEN_APPLICATION, openStep["stepType"])
        assertEquals(youtubeId, openStep["appId"])
        assertEquals(PlanJsonEncoder.STEP_TYPE_SEARCH, searchStep["stepType"])
        assertEquals(youtubeId, searchStep["appId"])
        assertEquals("Python tutorials", searchStep["query"])
    }

    @Test
    fun deterministicPlansOpenAndSearchPreservingQueryCase() = runTest {
        val planner = ActionPlanner(DeterministicPlanningBackend(), requestIdProvider = { "req-multi" })
        val res = planner.plan(
            utterance = "Open YouTube and search for Kotlin Coroutines 101",
            classification = router.classify("Open YouTube and search for Kotlin Coroutines 101"),
            context = testContext,
            turnGeneration = 4L
        )

        assertTrue(res is RawPlanResponse.StructuredJson)
        val parsed = TestJsonParser.parseObject((res as RawPlanResponse.StructuredJson).json)
        assertEquals(IntentCategory.MULTI_STEP_TASK.name, parsed["intent"])
        assertEquals(youtubeId, parsed["targetAppId"])
        val steps = parsed["steps"] as List<*>
        assertEquals(2, steps.size)
        assertEquals("Kotlin Coroutines 101", (steps[1] as Map<*, *>)["query"])
    }

    @Test
    fun deterministicHandlesMissingQueryMissingAppAndUnrecognizedTargets() = runTest {
        val backend = DeterministicPlanningBackend()

        val missingQuery = backend.plan(
            PlanningRequest(
                requestId = "r1",
                turnGeneration = 1L,
                utterance = "Search YouTube for",
                classification = IntentClassification(
                    category = IntentCategory.SEARCH,
                    routingTier = RoutingTier.COMPOUND_PLANNING,
                    targetAppHint = youtubeId,
                    confidenceReason = "Synthetic mismatch test."
                ),
                context = testContext
            )
        )
        assertTrue(missingQuery is RawPlanResponse.ClarificationNeeded)

        val missingApp = backend.plan(
            PlanningRequest(
                requestId = "r2",
                turnGeneration = 1L,
                utterance = "Open YouTube",
                classification = IntentClassification(
                    category = IntentCategory.OPEN_APPLICATION,
                    routingTier = RoutingTier.DIRECT_DETERMINISTIC,
                    targetAppHint = null,
                    confidenceReason = "Missing hint."
                ),
                context = testContext
            )
        )
        assertTrue(missingApp is RawPlanResponse.Unsupported)

        val unrecognized = backend.plan(
            PlanningRequest(
                requestId = "r3",
                turnGeneration = 1L,
                utterance = "Open Instagram",
                classification = router.classify("Open Instagram"),
                context = testContext
            )
        )
        assertTrue(unrecognized is RawPlanResponse.Unsupported)

        val unknownGrammar = backend.plan(
            PlanningRequest(
                requestId = "r4",
                turnGeneration = 1L,
                utterance = "Play music loudly",
                classification = IntentClassification(
                    category = IntentCategory.OPEN_APPLICATION,
                    routingTier = RoutingTier.DIRECT_DETERMINISTIC,
                    targetAppHint = youtubeId,
                    confidenceReason = "Synthetic grammar mismatch."
                ),
                context = testContext
            )
        )
        assertTrue(unknownGrammar is RawPlanResponse.Unsupported)
    }

    // --- F. JSON encoding & escaping ---

    @Test
    fun jsonEncoderEscapesSpecialCharactersUnicodeAndControlCharacters() {
        val trickyQuery = "He said \"hello\" \\ \n\r\t\b\u000C \u0000\u0007\u001F café 日本語; a:b,c!"
        val json = PlanJsonEncoder.encodeCandidatePlan(
            planId = "plan-esc-1",
            goal = "Search with tricky chars",
            intent = IntentCategory.MULTI_STEP_TASK,
            targetAppId = youtubeId,
            steps = listOf(
                PlanStep.OpenApplication("s1", youtubeId),
                PlanStep.SearchInApp("s2", youtubeId, trickyQuery),
                PlanStep.NavigateInApp("s3", youtubeId, "Home / Subscriptions"),
                PlanStep.GoBack("s4")
            )
        )

        assertTrue(json.contains("\\\"hello\\\""))
        assertTrue(json.contains("\\\\"))
        assertTrue(json.contains("\\n"))
        assertTrue(json.contains("\\r"))
        assertTrue(json.contains("\\t"))
        assertTrue(json.contains("\\b"))
        assertTrue(json.contains("\\f"))
        assertTrue(json.contains("\\u0000"))
        assertTrue(json.contains("\\u0007"))
        assertTrue(json.contains("\\u001f"))

        val parsed = TestJsonParser.parseObject(json)
        assertNoForbiddenSecurityFields(parsed)
        val steps = parsed["steps"] as List<*>
        assertEquals(4, steps.size)
        assertEquals(trickyQuery, (steps[1] as Map<*, *>)["query"])
        assertEquals(PlanJsonEncoder.STEP_TYPE_NAVIGATE, (steps[2] as Map<*, *>)["stepType"])
        assertEquals("Home / Subscriptions", (steps[2] as Map<*, *>)["destination"])
        assertEquals(PlanJsonEncoder.STEP_TYPE_GO_BACK, (steps[3] as Map<*, *>)["stepType"])

        assertEquals("\"\"", PlanJsonEncoder.escapeJsonString(""))
    }

    @Test(expected = IllegalArgumentException::class)
    fun jsonEncoderRejectsNonExecutableAnswerQuestionStep() {
        PlanJsonEncoder.encodeCandidatePlan(
            planId = "p-bad",
            goal = "Answer something",
            intent = IntentCategory.GENERAL_QUESTION,
            targetAppId = null,
            steps = listOf(PlanStep.AnswerQuestion("s1", "What is Kotlin?"))
        )
    }

    // --- G. Safety boundaries ---

    @Test
    fun unknownAppIsNeverRemappedToAllowedAppAndContextDoesNotInventQuery() = runTest {
        val strictBackend = DeterministicPlanningBackend()
        val planner = ActionPlanner(strictBackend, requestIdProvider = { "req-safe" })

        val unknownRes = planner.plan(
            utterance = "Open Spotify",
            classification = router.classify("Open Spotify"),
            context = testContext,
            turnGeneration = 1L
        )
        assertTrue(unknownRes is RawPlanResponse.Unsupported)

        val missingQueryWithContext = planner.plan(
            utterance = "Search for Python",
            classification = router.classify("Search for Python", context = testContext),
            context = testContext,
            turnGeneration = 2L
        )
        assertTrue(missingQueryWithContext is RawPlanResponse.ClarificationNeeded)
    }

    @Test
    fun negatedUtteranceIsRejectedEvenIfCalledDirectlyOnDeterministicBackend() = runTest {
        val backend = DeterministicPlanningBackend()
        val res = backend.plan(
            PlanningRequest(
                requestId = "r-neg",
                turnGeneration = 1L,
                utterance = "Do not open YouTube",
                classification = IntentClassification(
                    category = IntentCategory.OPEN_APPLICATION,
                    routingTier = RoutingTier.DIRECT_DETERMINISTIC,
                    targetAppHint = youtubeId,
                    confidenceReason = "Synthetic direct backend check."
                ),
                context = testContext
            )
        )
        assertTrue(res is RawPlanResponse.Unsupported)
    }

    @Test
    fun rawCandidateJsonIsNeverTreatedAsTaskPlan() = runTest {
        val planner = ActionPlanner(DeterministicPlanningBackend(), requestIdProvider = { "req-raw" })
        val res = planner.plan("Open YouTube", router.classify("Open YouTube"), testContext, turnGeneration = 1L)
        assertTrue(res is RawPlanResponse.StructuredJson)
        assertNotNull((res as RawPlanResponse.StructuredJson).json)
        assertFalse(res.json.contains("shell", ignoreCase = true))
        assertFalse(res.json.contains("AccessibilityNodeInfo"))
    }

    // --- H. Determinism ---

    @Test
    fun repeatedIdenticalRequestsProduceIdenticalCandidateJson() = runTest {
        val backend = DeterministicPlanningBackend()
        val request = PlanningRequest(
            requestId = "req-det-1",
            turnGeneration = 3L,
            utterance = "Open YouTube and search for Python tutorials",
            classification = router.classify("Open YouTube and search for Python tutorials"),
            context = testContext
        )

        val first = backend.plan(request)
        repeat(5) {
            assertEquals(first, backend.plan(request))
        }
    }

    private fun assertNoForbiddenSecurityFields(obj: Map<*, *>) {
        assertFalse("Must not contain action cost override", obj.containsKey("estimatedActionCost"))
        assertFalse("Must not contain total cost override", obj.containsKey("estimatedStateChangingActions"))
        assertFalse("Must not contain confirmation flag", obj.containsKey("requiresUserConfirmation"))
    }

    /**
     * Minimal strict RFC 8259 JSON parser used strictly inside tests to verify that
     * [PlanJsonEncoder] produces valid JSON with exact round-trip fidelity.
     */
    private class TestJsonParser(private val input: String) {
        private var pos = 0

        @Suppress("UNCHECKED_CAST")
        fun parseRootObject(): Map<String, Any?> {
            skipWhitespace()
            val obj = parseObject()
            skipWhitespace()
            require(pos == input.length) { "Unexpected trailing content at index $pos" }
            return obj
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            require(pos < input.length) { "Unexpected end of JSON input" }
            return when (input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                else -> throw IllegalArgumentException("Unexpected token '${input[pos]}' at index $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            skipWhitespace()
            val map = linkedMapOf<String, Any?>()
            if (peek('}')) {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                if (peek('}')) {
                    pos++
                    return map
                }
                expect(',')
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            skipWhitespace()
            val list = mutableListOf<Any?>()
            if (peek(']')) {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                if (peek(']')) {
                    pos++
                    return list
                }
                expect(',')
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch.code < 0x20 -> throw IllegalArgumentException("Unescaped control char U+${ch.code.toString(16)}")
                    ch == '\\' -> {
                        require(pos < input.length) { "Unterminated escape sequence" }
                        val esc = input[pos++]
                        when (esc) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                require(pos + 4 <= input.length) { "Truncated unicode escape" }
                                val hex = input.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> throw IllegalArgumentException("Invalid escape '\\$esc'")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun parseLiteral(expected: String, value: Any?): Any? {
            require(input.startsWith(expected, pos)) { "Expected '$expected' at index $pos" }
            pos += expected.length
            return value
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos] in " \t\r\n") pos++
        }

        private fun expect(ch: Char) {
            require(pos < input.length && input[pos] == ch) { "Expected '$ch' at index $pos" }
            pos++
        }

        private fun peek(ch: Char): Boolean = pos < input.length && input[pos] == ch

        companion object {
            fun parseObject(json: String): Map<String, Any?> = TestJsonParser(json).parseRootObject()
        }
    }
}
