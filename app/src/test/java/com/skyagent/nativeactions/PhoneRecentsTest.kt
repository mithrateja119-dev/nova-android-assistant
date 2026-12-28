package com.skyagent.nativeactions

import com.skyagent.accessibility.RawUiNode
import com.skyagent.accessibility.ScreenBounds
import com.skyagent.accessibility.ScreenState
import com.skyagent.accessibility.TreePruner
import com.skyagent.accessibility.UiElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PhoneRecentsTest {

    private val samsungDialer = "com.samsung.android.dialer"

    @Test
    fun classifiesNaturalLanguageVariationsWithFillersPunctuationAndWhitespace() {
        val supported = listOf(
            // Original H5 phrases
            "Open Phone and check recent calls.",
            "Open Phone and tell me the latest caller.",
            "Hey Nova, open Phone and tell me the name of the latest caller.",
            "Who called me last?",
            "Tell me the name of the most recent caller.",
            "Check my latest caller.",
            // H5.1 required positive variations
            "Who was the last person to call?",
            "Tell me the latest caller's name.",
            "Tell me the latest caller’s name!",
            "Check my most recent call.",
            "Can you tell me who contacted me recently?",
            "Open Phone and show recent calls.",
            "Open my call history and read the newest entry.",
            "Could you open the phone app and read the latest call?",
            // Extra filler / casing / spacing variations
            "  hey nova,   please   could you   tell me   who called me last?!  ",
            "I want you to open phone and check my recent calls",
            "I'd like you to check my call history.",
            "Please check the latest entry in call history."
        )
        for (cmd in supported) {
            assertEquals(
                "Expected ReadLatestCaller for '$cmd'",
                NativeCommandResult.ReadLatestCaller,
                NativeCommandRouter.route(cmd)
            )
        }
    }

    @Test
    fun rejectsCallingHowToAndMixedUnsupportedClauses() {
        val rejected = listOf(
            // H5.1 required negative cases
            "Call my mother.",
            "I want to call someone.",
            "Who should I call?",
            "How do I make a phone call?",
            // Additional safety & non-target rejections
            "Call Rahul.",
            "Call my mom back.",
            "How do I check recent calls?",
            "What is a phone call?",
            "Open Phone and call the latest caller.",
            "Open Phone and tell me the latest caller and send a message.",
            "Open YouTube and search Python tutorials.",
            "Open Chrome and visit example.com."
        )
        for (cmd in rejected) {
            assertTrue(
                "Expected non-ReadLatestCaller for '$cmd', got ${NativeCommandRouter.route(cmd)}",
                NativeCommandRouter.route(cmd) !is NativeCommandResult.ReadLatestCaller
            )
        }
    }

    @Test
    fun findsRecentsTabAndNeverSelectsCallKeypadContactsOrDeleteControls() {
        val keypadScreen = ScreenState(
            snapshotId = "p-1",
            packageName = samsungDialer,
            timestampMs = 1_000L,
            elements = listOf(
                UiElement("b1", text = "Call", contentDescription = "Call button", bounds = ScreenBounds(400, 1800, 680, 2000), clickable = true),
                UiElement("b2", text = "Keypad", bounds = ScreenBounds(0, 2150, 360, 2350), clickable = true),
                UiElement("b3", text = "Recents", bounds = ScreenBounds(360, 2150, 720, 2350), clickable = true),
                UiElement("b4", text = "Contacts", bounds = ScreenBounds(720, 2150, 1080, 2350), clickable = true),
                UiElement("b5", text = "Delete recent", bounds = ScreenBounds(800, 100, 1050, 200), clickable = true)
            )
        )
        val tab = PhoneRecentsHelper.findRecentsTabElement(keypadScreen)
        assertNotNull(tab)
        assertEquals("b3", tab!!.id)
        assertEquals("Recents", tab.text)

        val noRecents = keypadScreen.copy(elements = keypadScreen.elements.filterNot { it.id == "b3" })
        assertNull(PhoneRecentsHelper.findRecentsTabElement(noRecents))
    }

    @Test
    fun extractsFirstSamsungOneUiCallRowAndDetectsAllDirections() {
        val directionCases = listOf(
            "Incoming call" to CallDirection.INCOMING,
            "Outgoing call" to CallDirection.OUTGOING,
            "Missed call" to CallDirection.MISSED,
            "Declined call" to CallDirection.DECLINED,
            null to CallDirection.UNKNOWN
        )

        for ((iconDesc, expectedDir) in directionCases) {
            val tree = samsungRecentsTree(
                firstRowName = "Test Contact (2)",
                firstRowIconDesc = iconDesc,
                olderRowName = "Older Contact"
            )
            val parsed = PhoneRecentsHelper.extractLatestEntryFromRawTree(tree)
            assertTrue("Expected Entry for iconDesc=$iconDesc, got $parsed", parsed is LatestEntryParse.Entry)
            val entry = parsed as LatestEntryParse.Entry
            assertEquals("Test Contact", entry.displayName)
            assertEquals(expectedDir, entry.direction)

            val msg = PhoneRecentsHelper.formatEntryMessage(entry.displayName, entry.direction)
            assertTrue("Message should include contact name", msg.contains("Test Contact"))
            if (expectedDir == CallDirection.OUTGOING) {
                assertFalse(
                    "Outgoing call must NOT be called 'latest caller': $msg",
                    msg.contains("latest caller", ignoreCase = true)
                )
                assertTrue("Outgoing call should say outgoing: $msg", msg.contains("outgoing", ignoreCase = true))
            }
            if (expectedDir == CallDirection.INCOMING) {
                assertTrue(msg.contains("incoming", ignoreCase = true))
            }
            if (expectedDir == CallDirection.MISSED) {
                assertTrue(msg.contains("missed", ignoreCase = true))
            }
            if (expectedDir == CallDirection.DECLINED) {
                assertTrue(msg.contains("declined", ignoreCase = true))
            }
        }
    }

    @Test
    fun bypassesTreePrunerFortyElementCapUsingRawHierarchy() {
        // Build a dense Samsung Recents screen with >45 clickable siblings BEFORE the call-log text
        // so TreePruner(maxElements=40) would starve non-clickable text_call_log_main nodes.
        val fillerButtons = (0 until 45).map { idx ->
            RawUiNode(
                text = null,
                contentDescription = "Action $idx",
                resourceId = "$samsungDialer:id/filler_$idx",
                className = "android.widget.ImageButton",
                isVisible = true,
                isClickable = true,
                bounds = ScreenBounds(idx % 5 * 50, 100 + (idx / 5) * 30, idx % 5 * 50 + 40, 125 + (idx / 5) * 30)
            )
        }
        val listNode = samsungRecentsList(
            firstRowName = "Deep Contact",
            firstRowIconDesc = "Incoming call",
            olderRowName = "Second Contact"
        )
        val denseRoot = RawUiNode(
            className = "android.widget.FrameLayout",
            isVisible = true,
            bounds = ScreenBounds(0, 0, 1080, 2400),
            children = fillerButtons + listNode
        )

        val pruned = TreePruner(maxElements = 40).prune("snap-dense", samsungDialer, 1_000L, denseRoot)
        assertTrue(
            "Sanity check: TreePruner should have dropped text_call_log_main under 40-element cap",
            pruned.elements.none { it.text == "Deep Contact" }
        )

        val parsed = PhoneRecentsHelper.extractLatestEntryFromRawTree(denseRoot)
        assertEquals(LatestEntryParse.Entry("Deep Contact", CallDirection.INCOMING), parsed)
    }

    @Test
    fun handlesNumberOnlyAndMissingNameWithoutGuessing() {
        assertTrue(PhoneRecentsHelper.isPhoneNumberOnly("+91 98765 43210"))
        assertTrue(PhoneRecentsHelper.isPhoneNumberOnly("(555) 123-4567"))
        assertFalse(PhoneRecentsHelper.isPhoneNumberOnly("Test Contact"))

        val numberOnlyTree = samsungRecentsTree(
            firstRowName = "+1 (555) 000-1234",
            firstRowIconDesc = "Outgoing call",
            olderRowName = "Older Contact"
        )
        assertEquals(
            LatestEntryParse.NumberOnlyOrMissing(CallDirection.OUTGOING),
            PhoneRecentsHelper.extractLatestEntryFromRawTree(numberOnlyTree)
        )
        val unavailMsg = PhoneRecentsHelper.formatUnavailableMessage(CallDirection.OUTGOING)
        assertTrue(unavailMsg.contains("outgoing", ignoreCase = true))
        assertFalse(unavailMsg.contains("555"))

        val emptyListRoot = RawUiNode(
            className = "android.widget.FrameLayout",
            isVisible = true,
            bounds = ScreenBounds(0, 0, 1080, 2400),
            children = listOf(
                RawUiNode(
                    resourceId = "$samsungDialer:id/recycler_view_call_log",
                    className = "androidx.recyclerview.widget.RecyclerView",
                    isVisible = true,
                    bounds = ScreenBounds(0, 946, 1080, 2400),
                    children = listOf(subHeaderNode("Today", 946, 1040))
                )
            )
        )
        assertEquals(
            LatestEntryParse.NumberOnlyOrMissing(CallDirection.UNKNOWN),
            PhoneRecentsHelper.extractLatestEntryFromRawTree(emptyListRoot)
        )

        val keypadOnly = RawUiNode(
            className = "android.widget.FrameLayout",
            isVisible = true,
            bounds = ScreenBounds(0, 0, 1080, 2400),
            children = listOf(
                RawUiNode(text = "1", className = "android.widget.Button", isVisible = true, isClickable = true, bounds = ScreenBounds(100, 1000, 300, 1150)),
                RawUiNode(text = "2", className = "android.widget.Button", isVisible = true, isClickable = true, bounds = ScreenBounds(400, 1000, 600, 1150))
            )
        )
        assertEquals(
            LatestEntryParse.NotRecentsScreen,
            PhoneRecentsHelper.extractLatestEntryFromRawTree(keypadOnly)
        )
    }

    @Test
    fun refusesToGuessWhenRowHasMultipleAmbiguousTextCandidates() {
        val ambiguousRow = RawUiNode(
            resourceId = "$samsungDialer:id/item_call_log",
            className = "android.widget.LinearLayout",
            isVisible = true,
            bounds = ScreenBounds(28, 1051, 1052, 1207),
            children = listOf(
                RawUiNode(
                    resourceId = "$samsungDialer:id/image_call_log_type_icon",
                    contentDescription = "Incoming call",
                    className = "android.widget.ImageView",
                    isVisible = true,
                    bounds = ScreenBounds(40, 1080, 100, 1140)
                ),
                RawUiNode(text = "Alpha Label", className = "android.widget.TextView", isVisible = true, bounds = ScreenBounds(140, 1065, 500, 1110)),
                RawUiNode(text = "Beta Label", className = "android.widget.TextView", isVisible = true, bounds = ScreenBounds(140, 1115, 500, 1160))
            )
        )
        val root = RawUiNode(
            className = "android.widget.FrameLayout",
            isVisible = true,
            bounds = ScreenBounds(0, 0, 1080, 2400),
            children = listOf(
                RawUiNode(
                    resourceId = "$samsungDialer:id/recycler_view_call_log",
                    className = "androidx.recyclerview.widget.RecyclerView",
                    isVisible = true,
                    bounds = ScreenBounds(0, 946, 1080, 2400),
                    children = listOf(subHeaderNode("Today", 946, 1040), ambiguousRow)
                )
            )
        )
        assertEquals(
            LatestEntryParse.Ambiguous(CallDirection.INCOMING, candidateCount = 2),
            PhoneRecentsHelper.extractLatestEntryFromRawTree(root)
        )
    }

    @Test
    fun privacySafeSummaryNeverContainsCallerNameOrPhoneNumber() {
        val secretName = "Private Caller Name"
        val secretNumber = "+91 98765 43210"
        val entrySummary = PhoneRecentsHelper.privacySafeSummary(
            LatestEntryParse.Entry(secretName, CallDirection.OUTGOING)
        )
        assertEquals("status=NAME dir=OUTGOING", entrySummary)
        assertFalse(entrySummary.contains(secretName))
        assertFalse(entrySummary.contains(secretNumber))

        val numSummary = PhoneRecentsHelper.privacySafeSummary(
            LatestEntryParse.NumberOnlyOrMissing(CallDirection.MISSED)
        )
        assertEquals("status=NUMBER_ONLY_OR_MISSING dir=MISSED", numSummary)

        val ambigSummary = PhoneRecentsHelper.privacySafeSummary(
            LatestEntryParse.Ambiguous(CallDirection.INCOMING, candidateCount = 2)
        )
        assertEquals("status=AMBIGUOUS dir=INCOMING candidates=2", ambigSummary)
    }

    @Test
    fun manifestDoesNotRequestCallLogOrContactsPermissions() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse("Must NOT declare READ_CALL_LOG", manifest.contains("READ_CALL_LOG"))
        assertFalse("Must NOT declare READ_CONTACTS", manifest.contains("READ_CONTACTS"))
        assertTrue("Expected dialer visibility query", manifest.contains("com.samsung.android.dialer"))
    }

    private fun samsungRecentsTree(
        firstRowName: String,
        firstRowIconDesc: String?,
        olderRowName: String
    ): RawUiNode = RawUiNode(
        className = "android.widget.FrameLayout",
        isVisible = true,
        bounds = ScreenBounds(0, 0, 1080, 2400),
        children = listOf(samsungRecentsList(firstRowName, firstRowIconDesc, olderRowName))
    )

    private fun samsungRecentsList(
        firstRowName: String,
        firstRowIconDesc: String?,
        olderRowName: String
    ): RawUiNode = RawUiNode(
        resourceId = "$samsungDialer:id/recycler_view_call_log",
        className = "androidx.recyclerview.widget.RecyclerView",
        isVisible = true,
        bounds = ScreenBounds(0, 946, 1080, 2400),
        children = listOf(
            subHeaderNode("Today", 946, 1040),
            samsungCallRow(firstRowName, firstRowIconDesc, "10:15 AM", 1051, 1207),
            subHeaderNode("Yesterday", 1220, 1300),
            samsungCallRow(olderRowName, "Incoming call", "9:00 PM", 1310, 1466)
        )
    )

    private fun subHeaderNode(label: String, top: Int, bottom: Int): RawUiNode = RawUiNode(
        resourceId = "$samsungDialer:id/container_call_log_sub_header",
        className = "android.widget.LinearLayout",
        isVisible = true,
        bounds = ScreenBounds(28, top, 1052, bottom),
        children = listOf(
            RawUiNode(
                text = label,
                resourceId = "$samsungDialer:id/text_call_log_header",
                className = "android.widget.TextView",
                isVisible = true,
                bounds = ScreenBounds(48, top + 10, 300, bottom - 10)
            )
        )
    )

    private fun samsungCallRow(
        displayName: String,
        iconDesc: String?,
        timeText: String,
        top: Int,
        bottom: Int
    ): RawUiNode = RawUiNode(
        resourceId = "$samsungDialer:id/item_call_log",
        className = "android.widget.LinearLayout",
        isVisible = true,
        bounds = ScreenBounds(28, top, 1052, bottom),
        children = listOf(
            RawUiNode(
                resourceId = "$samsungDialer:id/container_call_log_content",
                className = "android.view.ViewGroup",
                isVisible = true,
                isClickable = true,
                bounds = ScreenBounds(28, top, 1052, bottom),
                children = listOf(
                    RawUiNode(
                        contentDescription = iconDesc,
                        resourceId = "$samsungDialer:id/image_call_log_type_icon",
                        className = "android.widget.ImageView",
                        isVisible = true,
                        bounds = ScreenBounds(48, top + 40, 100, top + 92)
                    ),
                    RawUiNode(
                        resourceId = "$samsungDialer:id/container_call_log_text",
                        className = "android.widget.LinearLayout",
                        isVisible = true,
                        bounds = ScreenBounds(120, top + 20, 760, bottom - 20),
                        children = listOf(
                            RawUiNode(
                                resourceId = "$samsungDialer:id/container_call_log_primary",
                                className = "android.view.ViewGroup",
                                isVisible = true,
                                bounds = ScreenBounds(120, top + 20, 760, bottom - 20),
                                children = listOf(
                                    RawUiNode(
                                        text = displayName,
                                        resourceId = "$samsungDialer:id/text_call_log_main",
                                        className = "android.widget.TextView",
                                        isVisible = true,
                                        bounds = ScreenBounds(120, top + 30, 700, top + 90)
                                    )
                                )
                            )
                        )
                    ),
                    // Matches verified Samsung typo "continer_call_log_time_extra".
                    RawUiNode(
                        resourceId = "$samsungDialer:id/continer_call_log_time_extra",
                        className = "android.widget.LinearLayout",
                        isVisible = true,
                        bounds = ScreenBounds(780, top + 20, 1020, bottom - 20),
                        children = listOf(
                            RawUiNode(
                                text = timeText,
                                resourceId = "$samsungDialer:id/text_call_log_time",
                                className = "android.widget.TextView",
                                isVisible = true,
                                bounds = ScreenBounds(800, top + 35, 1000, top + 85)
                            )
                        )
                    )
                )
            )
        )
    )
}
