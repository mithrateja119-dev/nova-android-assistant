package com.skyagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentRouterTest {

    private val testResolver = AppNameResolver { alias ->
        when (alias) {
            "youtube", "you tube", "yt" -> "com.google.android.youtube"
            else -> null
        }
    }

    private val router = IntentRouter(testResolver)

    // --- A. Direct commands ---

    @Test
    fun openYouTubeClassifiesAsDirectOpenApplication() {
        val result = router.classify("Open YouTube")
        assertEquals(IntentCategory.OPEN_APPLICATION, result.category)
        assertEquals(RoutingTier.DIRECT_DETERMINISTIC, result.routingTier)
        assertEquals("com.google.android.youtube", result.targetAppHint)
        assertTrue(result.confidenceReason.isNotBlank())
    }

    @Test
    fun launchYouTubeAndLowercaseClassifiesAsDirectOpenApplication() {
        val launch = router.classify("Launch YouTube")
        val lower = router.classify("Open youtube")

        assertEquals(IntentCategory.OPEN_APPLICATION, launch.category)
        assertEquals(RoutingTier.DIRECT_DETERMINISTIC, launch.routingTier)
        assertEquals("com.google.android.youtube", launch.targetAppHint)

        assertEquals(IntentCategory.OPEN_APPLICATION, lower.category)
        assertEquals(RoutingTier.DIRECT_DETERMINISTIC, lower.routingTier)
        assertEquals("com.google.android.youtube", lower.targetAppHint)
    }

    @Test
    fun navigationCommandsClassifyAsDirectAppNavigation() {
        val goBack = router.classify("Go back")
        val returnPrev = router.classify("Return to previous screen")
        val returnThePrev = router.classify("Return to the previous screen.")

        listOf(goBack, returnPrev, returnThePrev).forEach { res ->
            assertEquals(IntentCategory.APP_NAVIGATION, res.category)
            assertEquals(RoutingTier.DIRECT_DETERMINISTIC, res.routingTier)
            assertNull(res.targetAppHint)
        }
    }

    // --- B. Compound requests ---

    @Test
    fun compoundOpenAndSearchClassifiesAsMultiStepTask() {
        val openSearch = router.classify("Open YouTube and search for Python tutorials")
        val launchSearch = router.classify("Launch YouTube and search for Kotlin courses")

        assertEquals(IntentCategory.MULTI_STEP_TASK, openSearch.category)
        assertEquals(RoutingTier.COMPOUND_PLANNING, openSearch.routingTier)
        assertEquals("com.google.android.youtube", openSearch.targetAppHint)

        assertEquals(IntentCategory.MULTI_STEP_TASK, launchSearch.category)
        assertEquals(RoutingTier.COMPOUND_PLANNING, launchSearch.routingTier)
        assertEquals("com.google.android.youtube", launchSearch.targetAppHint)
    }

    @Test
    fun searchOnlyWithAppClassifiesAsSearchCompoundPlanning() {
        val result = router.classify("Search YouTube for machine learning")
        assertEquals(IntentCategory.SEARCH, result.category)
        assertEquals(RoutingTier.COMPOUND_PLANNING, result.routingTier)
        assertEquals("com.google.android.youtube", result.targetAppHint)
    }

    // --- C. Clarification ---

    @Test
    fun missingParametersAndBlankInputRequireClarification() {
        val bareOpen = router.classify("Open")
        val bareLaunch = router.classify("Launch")
        val searchForCats = router.classify("Search for cats")
        val searchForPython = router.classify("Search for Python tutorials")
        val searchYouTubeNoQuery = router.classify("Search YouTube")
        val compoundNoQuery = router.classify("Open YouTube and search for")
        val bareSearch = router.classify("Search")
        val empty = router.classify("")
        val whitespace = router.classify("   \t\n  ")

        listOf(
            bareOpen, bareLaunch, searchForCats, searchForPython,
            searchYouTubeNoQuery, compoundNoQuery, bareSearch, empty, whitespace
        ).forEach { res ->
            assertEquals(IntentCategory.CLARIFICATION_REQUIRED, res.category)
            assertEquals(RoutingTier.COMPOUND_PLANNING, res.routingTier)
            assertTrue(res.confidenceReason.isNotBlank())
        }

        assertNull(bareOpen.targetAppHint)
        assertNull(searchForCats.targetAppHint)
        assertEquals("com.google.android.youtube", searchYouTubeNoQuery.targetAppHint)
        assertEquals("com.google.android.youtube", compoundNoQuery.targetAppHint)
    }

    // --- D. General questions ---

    @Test
    fun generalQuestionsClassifyWithoutGeneratingAnswers() {
        val q1 = router.classify("What is Python?")
        val q2 = router.classify("Explain recursion")
        val q3 = router.classify("Why is the sky blue?")
        val q4 = router.classify("Explain object-oriented programming.")

        listOf(q1, q2, q3, q4).forEach { res ->
            assertEquals(IntentCategory.GENERAL_QUESTION, res.category)
            assertEquals(RoutingTier.COMPOUND_PLANNING, res.routingTier)
            assertNull(res.targetAppHint)
        }
    }

    // --- E. Unsupported requests ---

    @Test
    fun unsupportedAppsAndOperationsClassifyAsUnsupported() {
        val instagram = router.classify("Open Instagram")
        val transfer = router.classify("Transfer money")
        val delete = router.classify("Delete my account")
        val message = router.classify("Send a message to someone")
        val searchUnknown = router.classify("Search Spotify for jazz")
        val compoundUnknown = router.classify("Open Instagram and search for cats")

        listOf(instagram, transfer, delete, message, searchUnknown, compoundUnknown).forEach { res ->
            assertEquals(IntentCategory.UNSUPPORTED_REQUEST, res.category)
            assertNull(res.targetAppHint)
            assertTrue(res.confidenceReason.isNotBlank())
        }
    }

    // --- F. Robustness ---

    @Test
    fun handlesCapitalizationRepeatedWhitespaceAndTrailingPunctuation() {
        val r1 = router.classify("   oPeN    yOuTuBe!!!  ")
        assertEquals(IntentCategory.OPEN_APPLICATION, r1.category)
        assertEquals("com.google.android.youtube", r1.targetAppHint)

        val r2 = router.classify("  OPEN   YouTube   AND   SEARCH   FOR   Python tutorials. ")
        assertEquals(IntentCategory.MULTI_STEP_TASK, r2.category)
        assertEquals("com.google.android.youtube", r2.targetAppHint)
    }

    @Test
    fun negationIsNeverClassifiedAsPositiveCommand() {
        val n1 = router.classify("Do not open YouTube")
        val n2 = router.classify("Don't launch YouTube")
        val n3 = router.classify("Never go back")
        val n4 = router.classify("Don't search YouTube for cats")

        listOf(n1, n2, n3, n4).forEach { res ->
            assertEquals(IntentCategory.UNSUPPORTED_REQUEST, res.category)
            assertNull(res.targetAppHint)
        }
    }

    @Test
    fun contradictoryAndMultiAppInstructionsRequireClarification() {
        val c1 = router.classify("Open YouTube and go back")
        val c2 = router.classify("Open YouTube instead of Instagram")
        val c3 = router.classify("Open YouTube or Instagram")
        val c4 = router.classify("Open YouTube and open Instagram")
        val c5 = router.classify("Open YouTube and Instagram")

        listOf(c1, c2, c3, c4, c5).forEach { res ->
            assertEquals(IntentCategory.CLARIFICATION_REQUIRED, res.category)
            assertNull(res.targetAppHint)
        }
    }

    // --- G. Determinism ---

    @Test
    fun repeatedClassificationIsStrictlyDeterministic() {
        val inputs = listOf(
            "Open YouTube",
            "Go back",
            "Open YouTube and search for Python tutorials",
            "Search for cats",
            "What is Kotlin?",
            "Do not open YouTube",
            "Transfer money"
        )
        for (input in inputs) {
            val first = router.classify(input)
            repeat(5) {
                assertEquals(first, router.classify(input))
            }
        }
    }

    // --- H. Context does not invent missing info ---

    @Test
    fun planningContextDoesNotInventMissingAppNames() {
        val context = PlanningContext(
            sessionId = "sess-ctx",
            recentTurns = listOf(
                ConversationTurn(
                    id = "t1",
                    role = MessageRole.USER,
                    text = "Open YouTube",
                    timestampMs = 1_000L,
                    source = TranscriptSource.VOICE_NATURAL_VAD
                )
            ),
            allowedApps = setOf("com.google.android.youtube")
        )

        val result = router.classify("Search for cats", context = context)
        assertEquals(IntentCategory.CLARIFICATION_REQUIRED, result.category)
        assertNull(result.targetAppHint)
    }

    @Test
    fun debugOnlyTargetsAreNotExposedByDefaultResolverInRouter() {
        val strictRouter = IntentRouter { alias ->
            if (alias == "youtube") "com.google.android.youtube" else null
        }
        val res = strictRouter.classify("Open Nova Test Target")
        assertEquals(IntentCategory.UNSUPPORTED_REQUEST, res.category)
        assertNull(res.targetAppHint)
    }

    // --- I. Semantic audit regression tests ---

    @Test
    fun politeCommandsClassifyAsCommandsNotGeneralQuestions() {
        listOf(
            "Can you open YouTube?",
            "Could you open YouTube?",
            "Please open YouTube.",
            "Kindly open YouTube.",
            "Would you open YouTube?"
        ).forEach { input ->
            val res = router.classify(input)
            assertEquals(input, IntentCategory.OPEN_APPLICATION, res.category)
            assertEquals(input, RoutingTier.DIRECT_DETERMINISTIC, res.routingTier)
            assertEquals(input, "com.google.android.youtube", res.targetAppHint)
        }

        val politeSearch = router.classify("Can you search YouTube for Python?")
        assertEquals(IntentCategory.SEARCH, politeSearch.category)
        assertEquals(RoutingTier.COMPOUND_PLANNING, politeSearch.routingTier)
        assertEquals("com.google.android.youtube", politeSearch.targetAppHint)

        val politeCompound = router.classify("Could you launch YouTube and search for Kotlin?")
        assertEquals(IntentCategory.MULTI_STEP_TASK, politeCompound.category)
        assertEquals(RoutingTier.COMPOUND_PLANNING, politeCompound.routingTier)
        assertEquals("com.google.android.youtube", politeCompound.targetAppHint)
    }

    @Test
    fun consequentialRequestsWithQuestionMarkClassifyAsUnsupported() {
        listOf(
            "Can you transfer money?",
            "Can you send a message?",
            "Can you delete my account?",
            "Please delete my account."
        ).forEach { input ->
            val res = router.classify(input)
            assertEquals(input, IntentCategory.UNSUPPORTED_REQUEST, res.category)
            assertNull(input, res.targetAppHint)
        }
    }

    @Test
    fun informationalQuestionsRemainGeneralQuestionsWithoutRelyingOnQuestionMark() {
        listOf(
            "What is YouTube?",
            "How do I open YouTube?",
            "Can you tell me about YouTube?",
            "Can you tell me about YouTube",
            "Can you explain YouTube?",
            "Could you tell me about YouTube?",
            "How do bank transfers work?",
            "How do I delete my online account?"
        ).forEach { input ->
            val res = router.classify(input)
            assertEquals(input, IntentCategory.GENERAL_QUESTION, res.category)
            assertEquals(input, RoutingTier.COMPOUND_PLANNING, res.routingTier)
            assertNull(input, res.targetAppHint)
        }
    }

    @Test
    fun leadingActuallyFillerIsAllowedWhileNegationsAndCorrectionsStayFailClosed() {
        val fillerOpen = router.classify("Actually, open YouTube.")
        assertEquals(IntentCategory.OPEN_APPLICATION, fillerOpen.category)
        assertEquals(RoutingTier.DIRECT_DETERMINISTIC, fillerOpen.routingTier)
        assertEquals("com.google.android.youtube", fillerOpen.targetAppHint)

        listOf(
            "Can you not open YouTube?",
            "Please don't open YouTube.",
            "Actually, don't open YouTube."
        ).forEach { input ->
            val res = router.classify(input)
            assertEquals(input, IntentCategory.UNSUPPORTED_REQUEST, res.category)
            assertNull(input, res.targetAppHint)
        }

        listOf(
            "Open YouTube instead of Instagram.",
            "Open YouTube, not Instagram."
        ).forEach { input ->
            val res = router.classify(input)
            assertEquals(input, IntentCategory.CLARIFICATION_REQUIRED, res.category)
            assertNull(input, res.targetAppHint)
        }
    }

    @Test
    fun searchOnAppForQueryWorksAsSearchCommand() {
        val res = router.classify("Search on YouTube for Python.")
        assertEquals(IntentCategory.SEARCH, res.category)
        assertEquals(RoutingTier.COMPOUND_PLANNING, res.routingTier)
        assertEquals("com.google.android.youtube", res.targetAppHint)
    }
}
