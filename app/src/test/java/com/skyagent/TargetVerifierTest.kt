package com.skyagent

import com.skyagent.accessibility.ScreenBounds
import com.skyagent.accessibility.ScreenState
import com.skyagent.accessibility.TargetCapability
import com.skyagent.accessibility.TargetVerifier
import com.skyagent.accessibility.UiElement
import com.skyagent.accessibility.VerificationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TargetVerifierTest {

    private val verifier = TargetVerifier()

    private val searchButton = UiElement(
        id = "e1",
        text = "Search",
        resourceId = "com.skyagent:id/search_button",
        className = "android.widget.Button",
        bounds = ScreenBounds(50, 200, 1030, 320),
        clickable = true,
        editable = false
    )

    private val queryInput = UiElement(
        id = "e2",
        contentDescription = "Search query input",
        resourceId = "com.skyagent:id/query_input",
        className = "android.widget.EditText",
        bounds = ScreenBounds(50, 360, 1030, 480),
        clickable = true,
        editable = true,
        focused = true
    )

    private val plainLabel = UiElement(
        id = "e3",
        text = "Result: (none)",
        resourceId = "com.skyagent:id/result_text",
        className = "android.widget.TextView",
        bounds = ScreenBounds(50, 600, 1030, 700),
        clickable = false,
        editable = false
    )

    @Test
    fun acceptsValidSnapshotAndClickableTarget() {
        val current = ScreenState("snap-1", "com.skyagent", 1000L, listOf(searchButton, plainLabel))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = searchButton,
            currentSnapshot = current,
            requiredCapability = TargetCapability.CLICKABLE
        )
        assertTrue(result is VerificationResult.Verified)
        assertEquals("e1", (result as VerificationResult.Verified).element.id)
    }

    @Test
    fun rejectsStaleSnapshot() {
        val current = ScreenState("snap-2", "com.skyagent", 2000L, listOf(searchButton))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = searchButton,
            currentSnapshot = current,
            requiredCapability = TargetCapability.CLICKABLE
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_STALE_SNAPSHOT,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun rejectsMissingTarget() {
        val current = ScreenState("snap-1", "com.skyagent", 1000L, listOf(plainLabel))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = searchButton,
            currentSnapshot = current,
            requiredCapability = TargetCapability.CLICKABLE
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_TARGET_GONE,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun rejectsNullExpectedTarget() {
        val current = ScreenState("snap-1", "com.skyagent", 1000L, listOf(searchButton))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = null,
            currentSnapshot = current,
            requiredCapability = TargetCapability.CLICKABLE
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_TARGET_NOT_FOUND,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun rejectsNonClickableTarget() {
        val current = ScreenState("snap-1", "com.skyagent", 1000L, listOf(plainLabel))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = plainLabel,
            currentSnapshot = current,
            requiredCapability = TargetCapability.CLICKABLE
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_NOT_CLICKABLE,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun rejectsNonEditableTarget() {
        val current = ScreenState("snap-1", "com.skyagent", 1000L, listOf(searchButton))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = searchButton,
            currentSnapshot = current,
            requiredCapability = TargetCapability.EDITABLE
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_NOT_EDITABLE,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun rejectsSensitiveEditableTarget() {
        val passwordField = queryInput.copy(sensitive = true, text = "[REDACTED]")
        val current = ScreenState("snap-1", "com.skyagent", 1000L, listOf(passwordField))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = passwordField,
            currentSnapshot = current,
            requiredCapability = TargetCapability.EDITABLE
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_SENSITIVE_TARGET,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun rejectsAmbiguousTarget() {
        val duplicate = searchButton.copy(id = "e9")
        val current = ScreenState("snap-1", "com.skyagent", 1000L, listOf(searchButton, duplicate))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = searchButton,
            currentSnapshot = current,
            requiredCapability = TargetCapability.CLICKABLE
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_AMBIGUOUS_TARGET,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun rejectsChangedTargetFingerprint() {
        val mutated = searchButton.copy(
            text = "Delete Account",
            bounds = ScreenBounds(50, 800, 1030, 920)
        )
        val current = ScreenState("snap-1", "com.skyagent", 1000L, listOf(mutated))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = searchButton,
            currentSnapshot = current,
            requiredCapability = TargetCapability.CLICKABLE
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_FINGERPRINT_MISMATCH,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun acceptsValidFocusedEditableTarget() {
        val current = ScreenState("snap-1", "com.skyagent", 1000L, listOf(queryInput))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = queryInput,
            currentSnapshot = current,
            requiredCapability = TargetCapability.FOCUSED_EDITABLE
        )
        assertTrue(result is VerificationResult.Verified)
    }

    @Test
    fun acceptsEditableTargetWhenMutableTextChanges() {
        val beforeTyping = queryInput.copy(text = "Search YouTube", focused = true)
        val afterTyping = queryInput.copy(text = "Python tutorials", focused = true)
        val current = ScreenState("snap-1", "com.google.android.youtube", 1000L, listOf(afterTyping))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = beforeTyping,
            currentSnapshot = current,
            requiredCapability = TargetCapability.FOCUSED_EDITABLE,
            expectedPackageName = "com.google.android.youtube"
        )
        assertTrue(result is VerificationResult.Verified)
    }

    @Test
    fun rejectsFocusedEditableWhenFocusIsLost() {
        val unfocused = queryInput.copy(text = "Python tutorials", focused = false)
        val current = ScreenState("snap-1", "com.google.android.youtube", 1000L, listOf(unfocused))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = queryInput,
            currentSnapshot = current,
            requiredCapability = TargetCapability.FOCUSED_EDITABLE,
            expectedPackageName = "com.google.android.youtube"
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_NOT_FOCUSED,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun rejectsEditableWhenResourceIdChanges() {
        val differentInput = queryInput.copy(resourceId = "com.google.android.youtube:id/comment_input")
        val current = ScreenState("snap-1", "com.google.android.youtube", 1000L, listOf(differentInput))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = queryInput,
            currentSnapshot = current,
            requiredCapability = TargetCapability.EDITABLE,
            expectedPackageName = "com.google.android.youtube"
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_FINGERPRINT_MISMATCH,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun rejectsEditableWhenClassNameChanges() {
        val differentClass = queryInput.copy(className = "android.widget.AutoCompleteTextView")
        val current = ScreenState("snap-1", "com.google.android.youtube", 1000L, listOf(differentClass))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = queryInput,
            currentSnapshot = current,
            requiredCapability = TargetCapability.EDITABLE
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_FINGERPRINT_MISMATCH,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun rejectsEditableWhenPackageChanges() {
        val current = ScreenState("snap-1", "com.android.systemui", 1000L, listOf(queryInput))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = queryInput,
            currentSnapshot = current,
            requiredCapability = TargetCapability.FOCUSED_EDITABLE,
            expectedPackageName = "com.google.android.youtube"
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_PACKAGE_MISMATCH,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun rejectsEditableWhenBoundsShiftBeyondTolerance() {
        val shifted = queryInput.copy(bounds = ScreenBounds(50, 420, 1030, 540))
        val current = ScreenState("snap-1", "com.google.android.youtube", 1000L, listOf(shifted))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = queryInput,
            currentSnapshot = current,
            requiredCapability = TargetCapability.EDITABLE
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_FINGERPRINT_MISMATCH,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun rejectsAmbiguousEditableTarget() {
        val duplicate = queryInput.copy(id = "e8", text = "other text")
        val current = ScreenState("snap-1", "com.google.android.youtube", 1000L, listOf(queryInput, duplicate))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = queryInput,
            currentSnapshot = current,
            requiredCapability = TargetCapability.EDITABLE
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_AMBIGUOUS_TARGET,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun clickableTargetStillRejectsLabelChange() {
        val relabelled = searchButton.copy(text = "Confirm Delete")
        val current = ScreenState("snap-1", "com.skyagent", 1000L, listOf(relabelled))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = searchButton,
            currentSnapshot = current,
            requiredCapability = TargetCapability.CLICKABLE
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_FINGERPRINT_MISMATCH,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun diagnosticInfoDoesNotLeakRawEditableText() {
        val secretQuery = "UniqueSecretQuery99"
        val updated = queryInput.copy(text = secretQuery, focused = false)
        val current = ScreenState("snap-1", "com.skyagent", 1000L, listOf(updated))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = queryInput,
            currentSnapshot = current,
            requiredCapability = TargetCapability.FOCUSED_EDITABLE
        )
        assertTrue(result is VerificationResult.Rejected)
        val debugInfo = (result as VerificationResult.Rejected).debugInfo
        assertTrue(!debugInfo.contains(secretQuery))
        assertTrue(debugInfo.contains("textLen=${secretQuery.length}"))
    }

    @Test
    fun resolvesEditableTargetUnderNewIdWhenElementOrderChanges() {
        val original = queryInput.copy(id = "e2", text = "Python tutorials", focused = true)
        val insertedBackButton = UiElement(
            id = "e2",
            contentDescription = "Navigate up",
            className = "android.widget.ImageButton",
            bounds = ScreenBounds(11, 86, 169, 220),
            clickable = true,
            editable = false
        )
        val shiftedEditText = original.copy(id = "e3")
        val current = ScreenState(
            "snap-58",
            "com.google.android.youtube",
            1000L,
            listOf(insertedBackButton, shiftedEditText)
        )
        val result = verifier.verify(
            expectedSnapshotId = "snap-58",
            expectedElement = original,
            currentSnapshot = current,
            requiredCapability = TargetCapability.FOCUSED_EDITABLE,
            expectedPackageName = "com.google.android.youtube"
        )
        assertTrue(result is VerificationResult.Verified)
        assertEquals("e3", (result as VerificationResult.Verified).element.id)
    }

    @Test
    fun rejectsWhenPositionalE2BecomesImageButtonAndOriginalEditableIsGone() {
        val original = queryInput.copy(id = "e2", text = "Python tutorials", focused = true)
        val backButtonAtE2 = UiElement(
            id = "e2",
            contentDescription = "Navigate up",
            className = "android.widget.ImageButton",
            bounds = ScreenBounds(11, 86, 169, 220),
            clickable = true,
            editable = false
        )
        val current = ScreenState(
            "snap-58",
            "com.google.android.youtube",
            1000L,
            listOf(backButtonAtE2)
        )
        val result = verifier.verify(
            expectedSnapshotId = "snap-58",
            expectedElement = original,
            currentSnapshot = current,
            requiredCapability = TargetCapability.FOCUSED_EDITABLE,
            expectedPackageName = "com.google.android.youtube"
        )
        assertTrue(result is VerificationResult.Rejected)
        val rejected = result as VerificationResult.Rejected
        assertEquals(TargetVerifier.ERROR_TARGET_GONE, rejected.errorCode)
        assertTrue(rejected.debugInfo.contains("ImageButton"))
    }

    @Test
    fun detectsElementOrderShiftForClickableTargetWithoutWeakeningLabelSafety() {
        val movedSearch = searchButton.copy(id = "e5")
        val insertedHeader = plainLabel.copy(id = "e1")
        val current = ScreenState("snap-1", "com.skyagent", 1000L, listOf(insertedHeader, movedSearch))
        val result = verifier.verify(
            expectedSnapshotId = "snap-1",
            expectedElement = searchButton,
            currentSnapshot = current,
            requiredCapability = TargetCapability.CLICKABLE
        )
        assertTrue(result is VerificationResult.Verified)
        assertEquals("e5", (result as VerificationResult.Verified).element.id)
    }

    @Test
    fun detectsRun1BoundsShiftAsFingerprintMismatch() {
        val before = UiElement(
            id = "e2",
            contentDescription = "Search",
            resourceId = "com.google.android.youtube:id/menu_search",
            className = "android.widget.Button",
            bounds = ScreenBounds(831, 82, 967, 217),
            clickable = true
        )
        val after = before.copy(bounds = ScreenBounds(873, 91, 1008, 225))
        val current = ScreenState("snap-3", "com.google.android.youtube", 1000L, listOf(after))
        val result = verifier.verify(
            expectedSnapshotId = "snap-3",
            expectedElement = before,
            currentSnapshot = current,
            requiredCapability = TargetCapability.CLICKABLE,
            expectedPackageName = "com.google.android.youtube"
        )
        assertTrue(result is VerificationResult.Rejected)
        assertEquals(
            TargetVerifier.ERROR_FINGERPRINT_MISMATCH,
            (result as VerificationResult.Rejected).errorCode
        )
    }

    @Test
    fun stabilityCheckRequiresMatchingBoundsWithinEightPixels() {
        val a = UiElement(
            id = "e2",
            contentDescription = "Search",
            resourceId = "com.google.android.youtube:id/menu_search",
            className = "android.widget.Button",
            bounds = ScreenBounds(831, 82, 967, 217),
            clickable = true
        )
        val unstable = a.copy(bounds = ScreenBounds(873, 91, 1008, 225))
        val stable = a.copy(id = "e3", bounds = ScreenBounds(835, 84, 971, 219))
        assertTrue(!verifier.isStableAcrossSnapshots(a, unstable, editable = false))
        assertTrue(verifier.isStableAcrossSnapshots(a, stable, editable = false))
    }
}
