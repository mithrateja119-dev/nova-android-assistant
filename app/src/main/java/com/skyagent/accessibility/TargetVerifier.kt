package com.skyagent.accessibility

import kotlin.math.abs

/**
 * Capability required when verifying an element before execution.
 */
enum class TargetCapability {
    CLICKABLE,
    EDITABLE,
    FOCUSED_EDITABLE
}

/**
 * Result of verifying a target element against a fresh screen snapshot.
 */
sealed class VerificationResult {
    data class Verified(
        val element: UiElement,
        val debugInfo: String = ""
    ) : VerificationResult()

    data class Rejected(
        val errorCode: String,
        val reason: String,
        val debugInfo: String = ""
    ) : VerificationResult()
}

/**
 * Pure Kotlin target verifier that prevents actions against stale, missing,
 * ambiguous, sensitive (when editing), or capability-mismatched UI targets.
 */
class TargetVerifier(
    private val boundsTolerancePx: Int = DEFAULT_BOUNDS_TOLERANCE_PX
) {
    /**
     * Verifies that [expectedSnapshotId] matches [currentSnapshot] and re-resolves
     * [elementId] using [expectedElement]'s fingerprint on the fresh snapshot.
     */
    fun verify(
        expectedSnapshotId: String,
        expectedElement: UiElement?,
        currentSnapshot: ScreenState?,
        requiredCapability: TargetCapability,
        expectedPackageName: String? = null
    ): VerificationResult {
        if (currentSnapshot == null) {
            return VerificationResult.Rejected(
                errorCode = ERROR_NO_SNAPSHOT,
                reason = "No fresh screen snapshot available."
            )
        }

        if (expectedSnapshotId.isBlank() || expectedSnapshotId != currentSnapshot.snapshotId) {
            return VerificationResult.Rejected(
                errorCode = ERROR_STALE_SNAPSHOT,
                reason = "Stale snapshot: expected '$expectedSnapshotId', current is '${currentSnapshot.snapshotId}'."
            )
        }

        if (!expectedPackageName.isNullOrBlank() &&
            currentSnapshot.packageName.isNotBlank() &&
            expectedPackageName != currentSnapshot.packageName
        ) {
            return VerificationResult.Rejected(
                errorCode = ERROR_PACKAGE_MISMATCH,
                reason = "Foreground package changed from '$expectedPackageName' to '${currentSnapshot.packageName}'.",
                debugInfo = "expectedPkg=$expectedPackageName actualPkg=${currentSnapshot.packageName}"
            )
        }

        if (expectedElement == null) {
            return VerificationResult.Rejected(
                errorCode = ERROR_TARGET_NOT_FOUND,
                reason = "Target element was not found in snapshot '$expectedSnapshotId'."
            )
        }

        val isEditableCheck = requiredCapability == TargetCapability.EDITABLE ||
            requiredCapability == TargetCapability.FOCUSED_EDITABLE

        val expectedDiag = expectedElement.diagnosticSummary()

        val matches = if (isEditableCheck) {
            val targetIdentity = expectedElement.editableIdentity()
            // Match editable targets by stable structural identity (excluding mutable text),
            // requiring candidates to be editable so sibling labels cannot cause false matches.
            currentSnapshot.elements.filter { candidate ->
                candidate.editable &&
                    editableIdentitiesMatch(targetIdentity, candidate.editableIdentity())
            }
        } else {
            val targetFingerprint = expectedElement.fingerprint()
            // Keep strict fingerprint matching (including label/text) for clickable elements.
            currentSnapshot.elements.filter { candidate ->
                fingerprintsMatch(targetFingerprint, candidate.fingerprint())
            }
        }

        if (matches.isEmpty()) {
            // Never assume the element currently occupying positional ID `expectedElement.id`
            // is the same UI node. Search structurally for a moved/resized candidate first.
            val structurallyMoved = if (isEditableCheck) {
                val targetResId = expectedElement.resourceId?.takeIf { it.isNotBlank() }
                val targetClass = expectedElement.className?.takeIf { it.isNotBlank() }
                if (targetResId != null) {
                    currentSnapshot.elements.filter { candidate ->
                        candidate.editable &&
                            candidate.resourceId == targetResId &&
                            (targetClass == null || candidate.className == targetClass)
                    }
                } else {
                    emptyList()
                }
            } else {
                val targetResId = expectedElement.resourceId?.takeIf { it.isNotBlank() }
                val targetClass = expectedElement.className?.takeIf { it.isNotBlank() }
                if (targetResId != null) {
                    currentSnapshot.elements.filter { candidate ->
                        candidate.resourceId == targetResId &&
                            (targetClass == null || candidate.className == targetClass)
                    }
                } else {
                    emptyList()
                }
            }

            if (structurallyMoved.size == 1) {
                val moved = structurallyMoved.first()
                return VerificationResult.Rejected(
                    errorCode = ERROR_FINGERPRINT_MISMATCH,
                    reason = "Target '${expectedElement.id}' shifted identity/bounds on fresh snapshot (candidate '${moved.id}').",
                    debugInfo = "expected=[$expectedDiag] candidate=[${moved.diagnosticSummary()}]"
                )
            }

            val presentById = currentSnapshot.findById(expectedElement.id)
            return if (presentById != null) {
                val actualDiag = presentById.diagnosticSummary()
                if (isEditableCheck && !presentById.editable) {
                    val sameIdentity =
                        presentById.resourceId == expectedElement.resourceId &&
                            presentById.className == expectedElement.className
                    if (sameIdentity) {
                        VerificationResult.Rejected(
                            errorCode = ERROR_NOT_EDITABLE,
                            reason = "Target '${expectedElement.id}' is not editable.",
                            debugInfo = "expected=[$expectedDiag] actual=[$actualDiag]"
                        )
                    } else {
                        // Positional ID now points to a completely different non-editable node (e.g., ImageButton).
                        VerificationResult.Rejected(
                            errorCode = ERROR_TARGET_GONE,
                            reason = "Original editable target (${expectedElement.resourceId ?: expectedElement.className ?: expectedElement.id}) not found on fresh snapshot; positional '${expectedElement.id}' now points to a different non-editable node.",
                            debugInfo = "expected=[$expectedDiag] positionalActual=[$actualDiag]"
                        )
                    }
                } else {
                    VerificationResult.Rejected(
                        errorCode = ERROR_FINGERPRINT_MISMATCH,
                        reason = "Element '${expectedElement.id}' changed fingerprint on fresh snapshot.",
                        debugInfo = "expected=[$expectedDiag] actual=[$actualDiag]"
                    )
                }
            } else {
                VerificationResult.Rejected(
                    errorCode = ERROR_TARGET_GONE,
                    reason = "Target element '${expectedElement.id}' is no longer present.",
                    debugInfo = "expected=[$expectedDiag] freshElements=${currentSnapshot.elements.size}"
                )
            }
        }

        if (matches.size > 1) {
            val matchedIds = matches.joinToString(",") { it.id }
            return VerificationResult.Rejected(
                errorCode = ERROR_AMBIGUOUS_TARGET,
                reason = "Ambiguous target: ${matches.size} elements matched identity.",
                debugInfo = "expected=[$expectedDiag] matchedIds=[$matchedIds]"
            )
        }

        val resolved = matches.first()
        val resolvedDiag = "expected=[$expectedDiag] actual=[${resolved.diagnosticSummary()}]"

        if (!resolved.bounds.isValid) {
            return VerificationResult.Rejected(
                errorCode = ERROR_TARGET_INVISIBLE,
                reason = "Target '${resolved.id}' has invalid or invisible bounds.",
                debugInfo = resolvedDiag
            )
        }

        if (!resolved.enabled) {
            return VerificationResult.Rejected(
                errorCode = ERROR_TARGET_DISABLED,
                reason = "Target '${resolved.id}' is disabled.",
                debugInfo = resolvedDiag
            )
        }

        return when (requiredCapability) {
            TargetCapability.CLICKABLE -> {
                if (!resolved.clickable) {
                    VerificationResult.Rejected(
                        errorCode = ERROR_NOT_CLICKABLE,
                        reason = "Target '${resolved.id}' is not clickable.",
                        debugInfo = resolvedDiag
                    )
                } else {
                    VerificationResult.Verified(resolved, resolvedDiag)
                }
            }

            TargetCapability.EDITABLE -> {
                when {
                    resolved.sensitive -> VerificationResult.Rejected(
                        errorCode = ERROR_SENSITIVE_TARGET,
                        reason = "Refusing to enter text into sensitive target '${resolved.id}'.",
                        debugInfo = resolvedDiag
                    )
                    !resolved.editable -> VerificationResult.Rejected(
                        errorCode = ERROR_NOT_EDITABLE,
                        reason = "Target '${resolved.id}' is not editable.",
                        debugInfo = resolvedDiag
                    )
                    else -> VerificationResult.Verified(resolved, resolvedDiag)
                }
            }

            TargetCapability.FOCUSED_EDITABLE -> {
                when {
                    resolved.sensitive -> VerificationResult.Rejected(
                        errorCode = ERROR_SENSITIVE_TARGET,
                        reason = "Refusing to submit sensitive target '${resolved.id}'.",
                        debugInfo = resolvedDiag
                    )
                    !resolved.editable -> VerificationResult.Rejected(
                        errorCode = ERROR_NOT_EDITABLE,
                        reason = "Target '${resolved.id}' is not editable.",
                        debugInfo = resolvedDiag
                    )
                    !resolved.focused -> VerificationResult.Rejected(
                        errorCode = ERROR_NOT_FOCUSED,
                        reason = "Target '${resolved.id}' is not currently focused.",
                        debugInfo = resolvedDiag
                    )
                    else -> VerificationResult.Verified(resolved, resolvedDiag)
                }
            }
        }
    }

    /**
     * Checks whether two [TargetFingerprint] values identify the same UI target.
     */
    fun fingerprintsMatch(expected: TargetFingerprint, actual: TargetFingerprint): Boolean {
        if (!expected.resourceId.isNullOrBlank() || !actual.resourceId.isNullOrBlank()) {
            if (expected.resourceId != actual.resourceId) return false
        }

        if (!expected.className.isNullOrBlank() || !actual.className.isNullOrBlank()) {
            if (expected.className != actual.className) return false
        }

        // For non-editable controls, label must stay identical. Editable inputs may change text after typing.
        if (expected.label != actual.label && expected.label != null && actual.label != null) {
            return false
        }
        if (expected.label != actual.label && (expected.label == null || actual.label == null)) {
            return false
        }

        return boundsWithinTolerance(expected.bounds, actual.bounds)
    }

    /**
     * Checks whether two [EditableTargetIdentity] descriptors identify the same physical
     * editable field without relying on mutable text contents.
     */
    fun editableIdentitiesMatch(
        expected: EditableTargetIdentity,
        actual: EditableTargetIdentity
    ): Boolean {
        val expectedResId = expected.resourceId?.takeIf { it.isNotBlank() }
        val actualResId = actual.resourceId?.takeIf { it.isNotBlank() }
        if (expectedResId != null || actualResId != null) {
            if (expectedResId != actualResId) return false
        }

        val expectedClass = expected.className?.takeIf { it.isNotBlank() }
        val actualClass = actual.className?.takeIf { it.isNotBlank() }
        if (expectedClass != null || actualClass != null) {
            if (expectedClass != actualClass) return false
        }

        // If neither resourceId nor className is available, require contentDescription equality.
        if (expectedResId == null && expectedClass == null) {
            if (expected.contentDescription != actual.contentDescription) return false
        }

        return boundsWithinTolerance(expected.bounds, actual.bounds)
    }

    /**
     * Checks whether two [TargetFingerprint] values identify the same physical
     * editable field (delegates to [editableIdentitiesMatch] so verification and
     * live-node lookup share a single source of truth).
     */
    fun matchesEditableTarget(expected: TargetFingerprint, actual: TargetFingerprint): Boolean {
        return editableIdentitiesMatch(
            expected = EditableTargetIdentity(
                resourceId = expected.resourceId,
                className = expected.className,
                contentDescription = expected.label?.trim()?.lowercase()?.takeIf { it.isNotBlank() },
                bounds = expected.bounds
            ),
            actual = EditableTargetIdentity(
                resourceId = actual.resourceId,
                className = actual.className,
                contentDescription = actual.label?.trim()?.lowercase()?.takeIf { it.isNotBlank() },
                bounds = actual.bounds
            )
        )
    }

    /**
     * Returns true when [a] and [b] represent the same element within bounds tolerance.
     * Used by bounded UI stabilization checks before Tap/TypeText/SubmitText.
     */
    fun isStableAcrossSnapshots(
        a: UiElement,
        b: UiElement,
        editable: Boolean
    ): Boolean {
        return if (editable) {
            a.editable && b.editable && editableIdentitiesMatch(a.editableIdentity(), b.editableIdentity())
        } else {
            fingerprintsMatch(a.fingerprint(), b.fingerprint())
        }
    }

    private fun boundsWithinTolerance(a: ScreenBounds, b: ScreenBounds): Boolean {
        return abs(a.left - b.left) <= boundsTolerancePx &&
            abs(a.top - b.top) <= boundsTolerancePx &&
            abs(a.right - b.right) <= boundsTolerancePx &&
            abs(a.bottom - b.bottom) <= boundsTolerancePx
    }

    companion object {
        const val DEFAULT_BOUNDS_TOLERANCE_PX = 8

        const val ERROR_NO_SNAPSHOT = "NO_SNAPSHOT"
        const val ERROR_STALE_SNAPSHOT = "STALE_SNAPSHOT"
        const val ERROR_PACKAGE_MISMATCH = "PACKAGE_MISMATCH"
        const val ERROR_TARGET_NOT_FOUND = "TARGET_NOT_FOUND"
        const val ERROR_TARGET_GONE = "TARGET_GONE"
        const val ERROR_FINGERPRINT_MISMATCH = "FINGERPRINT_MISMATCH"
        const val ERROR_AMBIGUOUS_TARGET = "AMBIGUOUS_TARGET"
        const val ERROR_TARGET_INVISIBLE = "TARGET_INVISIBLE"
        const val ERROR_TARGET_DISABLED = "TARGET_DISABLED"
        const val ERROR_NOT_CLICKABLE = "NOT_CLICKABLE"
        const val ERROR_NOT_EDITABLE = "NOT_EDITABLE"
        const val ERROR_NOT_FOCUSED = "NOT_FOCUSED"
        const val ERROR_SENSITIVE_TARGET = "SENSITIVE_TARGET"
    }
}
