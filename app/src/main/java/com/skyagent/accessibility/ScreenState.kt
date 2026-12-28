package com.skyagent.accessibility

/**
 * Pure Kotlin representation of screen coordinates (avoids android.graphics.Rect in domain models
 * so TreePruner and TargetVerifier can run as pure JVM unit tests).
 */
data class ScreenBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = left + (width / 2)
    val centerY: Int get() = top + (height / 2)
    val isValid: Boolean get() = width > 0 && height > 0
}

/**
 * Serializable snapshot of a raw accessibility node captured before pruning.
 * Never retains Android AccessibilityNodeInfo references.
 */
data class RawUiNode(
    val text: String? = null,
    val contentDescription: String? = null,
    val resourceId: String? = null,
    val className: String? = null,
    val hintText: String? = null,
    val isVisible: Boolean = true,
    val isEnabled: Boolean = true,
    val isClickable: Boolean = false,
    val isEditable: Boolean = false,
    val isPassword: Boolean = false,
    val isFocused: Boolean = false,
    val supportsImeEnter: Boolean = false,
    val supportsSetText: Boolean = false,
    val bounds: ScreenBounds = ScreenBounds(0, 0, 0, 0),
    val children: List<RawUiNode> = emptyList()
)

/**
 * Stable, comparable fingerprint for verifying a UI element on a fresh screen snapshot.
 */
data class TargetFingerprint(
    val resourceId: String?,
    val className: String?,
    val label: String?,
    val bounds: ScreenBounds
)

/**
 * Identity descriptor for editable targets. Intentionally excludes mutable [UiElement.text]
 * so typing into an input field does not invalidate its own identity.
 */
data class EditableTargetIdentity(
    val resourceId: String?,
    val className: String?,
    val contentDescription: String?,
    val bounds: ScreenBounds
)

/**
 * Pruned, application-owned UI element exposed to verifiers, scripts, and future planners.
 */
data class UiElement(
    val id: String,
    val text: String? = null,
    val contentDescription: String? = null,
    val resourceId: String? = null,
    val className: String? = null,
    val bounds: ScreenBounds,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val sensitive: Boolean = false,
    val focused: Boolean = false,
    val enabled: Boolean = true,
    val supportsImeEnter: Boolean = false,
    val supportsSetText: Boolean = false
) {
    val primaryLabel: String?
        get() = text?.takeIf { it.isNotBlank() }
            ?: contentDescription?.takeIf { it.isNotBlank() }

    fun fingerprint(): TargetFingerprint = TargetFingerprint(
        resourceId = resourceId?.takeIf { it.isNotBlank() },
        className = className?.takeIf { it.isNotBlank() },
        label = primaryLabel?.trim()?.lowercase(),
        bounds = bounds
    )

    fun editableIdentity(): EditableTargetIdentity = EditableTargetIdentity(
        resourceId = resourceId?.takeIf { it.isNotBlank() },
        className = className?.takeIf { it.isNotBlank() },
        contentDescription = contentDescription?.trim()?.lowercase()?.takeIf { it.isNotBlank() },
        bounds = bounds
    )

    /**
     * Structural metadata safe for diagnostic logging (never includes raw text values).
     */
    fun diagnosticSummary(): String {
        val textLen = text?.length ?: 0
        return "id=$id resId=${resourceId ?: "<none>"} class=${className?.substringAfterLast('.') ?: "<none>"} " +
            "bounds=[${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}] " +
            "clickable=$clickable editable=$editable focused=$focused enabled=$enabled sensitive=$sensitive " +
            "textLen=$textLen imeEnter=$supportsImeEnter"
    }
}

/**
 * Immutable snapshot of the active foreground screen.
 */
data class ScreenState(
    val snapshotId: String,
    val packageName: String,
    val timestampMs: Long,
    val elements: List<UiElement>
) {
    fun findById(elementId: String): UiElement? = elements.firstOrNull { it.id == elementId }
}
