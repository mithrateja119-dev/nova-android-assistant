package com.skyagent

import com.skyagent.accessibility.RawUiNode
import com.skyagent.accessibility.ScreenBounds
import com.skyagent.accessibility.TreePruner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TreePrunerTest {

    private val pruner = TreePruner()

    @Test
    fun removesInvisibleNodesAndTheirSubtree() {
        val root = RawUiNode(
            className = "android.widget.FrameLayout",
            bounds = ScreenBounds(0, 0, 1080, 2400),
            children = listOf(
                RawUiNode(
                    text = "Hidden text",
                    isVisible = false,
                    bounds = ScreenBounds(0, 0, 200, 100),
                    children = listOf(
                        RawUiNode(
                            text = "Hidden child",
                            isVisible = true,
                            bounds = ScreenBounds(0, 0, 200, 100)
                        )
                    )
                ),
                RawUiNode(
                    text = "Visible text",
                    className = "android.widget.TextView",
                    isVisible = true,
                    bounds = ScreenBounds(0, 100, 400, 200)
                )
            )
        )

        val state = pruner.prune("snap-1", "com.skyagent", 1000L, root)
        assertEquals(1, state.elements.size)
        assertEquals("Visible text", state.elements.first().text)
        assertEquals("e1", state.elements.first().id)
    }

    @Test
    fun removesEmptyContainersAndKeepsInteractiveElements() {
        val root = RawUiNode(
            className = "android.widget.LinearLayout",
            bounds = ScreenBounds(0, 0, 1080, 2400),
            children = listOf(
                RawUiNode(
                    className = "android.widget.FrameLayout",
                    bounds = ScreenBounds(0, 0, 1080, 200)
                ),
                RawUiNode(
                    text = "Search",
                    className = "android.widget.Button",
                    resourceId = "com.skyagent:id/search_button",
                    isClickable = true,
                    bounds = ScreenBounds(50, 200, 1030, 320)
                ),
                RawUiNode(
                    hintText = "Enter query",
                    contentDescription = "Search query input",
                    className = "android.widget.EditText",
                    resourceId = "com.skyagent:id/query_input",
                    isEditable = true,
                    bounds = ScreenBounds(50, 360, 1030, 480)
                )
            )
        )

        val state = pruner.prune("snap-2", "com.skyagent", 1000L, root)
        assertEquals(2, state.elements.size)
        assertTrue(state.elements[0].clickable)
        assertEquals("Search", state.elements[0].text)
        assertTrue(state.elements[1].editable)
        assertEquals("Search query input", state.elements[1].contentDescription)
    }

    @Test
    fun deduplicatesIdenticalElements() {
        val button = RawUiNode(
            text = "Submit",
            className = "android.widget.Button",
            resourceId = "com.skyagent:id/submit_button",
            isClickable = true,
            bounds = ScreenBounds(100, 500, 500, 620)
        )
        val root = RawUiNode(
            className = "android.widget.LinearLayout",
            bounds = ScreenBounds(0, 0, 1080, 2400),
            children = listOf(button, button.copy())
        )

        val state = pruner.prune("snap-3", "com.skyagent", 1000L, root)
        assertEquals(1, state.elements.size)
        assertEquals("Submit", state.elements.first().text)
    }

    @Test
    fun redactsPasswordNodeValue() {
        val root = RawUiNode(
            className = "android.widget.LinearLayout",
            bounds = ScreenBounds(0, 0, 1080, 2400),
            children = listOf(
                RawUiNode(
                    text = "SuperSecret123!",
                    contentDescription = "Password input",
                    className = "android.widget.EditText",
                    isEditable = true,
                    isPassword = true,
                    bounds = ScreenBounds(50, 300, 1030, 420)
                )
            )
        )

        val state = pruner.prune("snap-4", "com.example.app", 1000L, root)
        assertEquals(1, state.elements.size)
        val element = state.elements.first()
        assertTrue(element.sensitive)
        assertEquals(TreePruner.REDACTED, element.text)
        assertEquals("Password input", element.contentDescription)
    }

    @Test
    fun redactsPinAndOtpLabelledEditableFields() {
        val root = RawUiNode(
            className = "android.widget.LinearLayout",
            bounds = ScreenBounds(0, 0, 1080, 2400),
            children = listOf(
                RawUiNode(
                    text = "Enter PIN",
                    className = "android.widget.TextView",
                    bounds = ScreenBounds(50, 100, 400, 160)
                ),
                RawUiNode(
                    text = "4829",
                    className = "android.widget.EditText",
                    isEditable = true,
                    bounds = ScreenBounds(50, 170, 400, 270)
                ),
                RawUiNode(
                    text = "918273",
                    hintText = "One-time verification code OTP",
                    className = "android.widget.EditText",
                    isEditable = true,
                    bounds = ScreenBounds(50, 320, 600, 420)
                ),
                RawUiNode(
                    text = "my-auth-value",
                    resourceId = "com.example:id/account_password_field",
                    className = "android.widget.EditText",
                    isEditable = true,
                    bounds = ScreenBounds(50, 460, 600, 560)
                )
            )
        )

        val state = pruner.prune("snap-5", "com.example.app", 1000L, root)
        val editables = state.elements.filter { it.editable }
        assertEquals(3, editables.size)
        editables.forEach { el ->
            assertTrue("Expected sensitive=true for ${el.resourceId ?: el.bounds}", el.sensitive)
            assertEquals(TreePruner.REDACTED, el.text)
        }
    }

    @Test
    fun doesNotFalselyRedactOrdinaryWords() {
        val root = RawUiNode(
            className = "android.widget.LinearLayout",
            bounds = ScreenBounds(0, 0, 1080, 2400),
            children = listOf(
                RawUiNode(
                    text = "Shopping hotspot opinion spinner",
                    className = "android.widget.EditText",
                    isEditable = true,
                    bounds = ScreenBounds(50, 200, 900, 320)
                )
            )
        )

        val state = pruner.prune("snap-6", "com.skyagent", 1000L, root)
        assertEquals(1, state.elements.size)
        assertFalse(state.elements.first().sensitive)
        assertEquals("Shopping hotspot opinion spinner", state.elements.first().text)
    }

    @Test
    fun enforcesElementCountSoftCapWhilePrioritizingInteractiveControls() {
        val children = mutableListOf<RawUiNode>()
        // 50 plain text labels
        for (i in 0 until 50) {
            children.add(
                RawUiNode(
                    text = "Label $i",
                    className = "android.widget.TextView",
                    bounds = ScreenBounds(0, i * 20, 400, i * 20 + 18)
                )
            )
        }
        // Add 2 critical interactive elements at the end
        children.add(
            RawUiNode(
                text = "Search",
                className = "android.widget.Button",
                isClickable = true,
                bounds = ScreenBounds(0, 1200, 500, 1300)
            )
        )
        children.add(
            RawUiNode(
                hintText = "Search box",
                contentDescription = "Query input",
                className = "android.widget.EditText",
                isEditable = true,
                isFocused = true,
                bounds = ScreenBounds(0, 1320, 500, 1420)
            )
        )

        val root = RawUiNode(
            className = "android.widget.LinearLayout",
            bounds = ScreenBounds(0, 0, 1080, 2400),
            children = children
        )

        val state = pruner.prune("snap-7", "com.skyagent", 1000L, root)
        assertEquals(TreePruner.DEFAULT_MAX_ELEMENTS, state.elements.size)
        assertTrue(state.elements.any { it.clickable && it.text == "Search" })
        assertTrue(state.elements.any { it.editable && it.focused })
    }
}
