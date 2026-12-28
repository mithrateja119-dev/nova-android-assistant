package com.skyagent.accessibility

/**
 * Pure Kotlin accessibility tree pruner and sensitive-field redactor.
 *
 * Optimization targets (soft budgets):
 * - Fewer than 40 relevant elements on controlled test screens.
 * - Approximately 400 tokens of useful context where practical.
 *
 * Note: Conservative keyword matching prevents false redaction of ordinary text,
 * and does not claim to detect every possible authentication field.
 */
class TreePruner(
    private val maxElements: Int = DEFAULT_MAX_ELEMENTS
) {
    fun prune(
        snapshotId: String,
        packageName: String,
        timestampMs: Long,
        root: RawUiNode?
    ): ScreenState {
        if (root == null) {
            return ScreenState(
                snapshotId = snapshotId,
                packageName = packageName,
                timestampMs = timestampMs,
                elements = emptyList()
            )
        }

        val candidates = mutableListOf<Candidate>()
        collectCandidates(root, parentSensitiveHint = false, out = candidates)

        // Deduplicate nodes that represent identical visible/interactive elements.
        val deduped = LinkedHashMap<DedupeKey, Candidate>()
        for (candidate in candidates) {
            val key = DedupeKey(
                text = candidate.text?.trim(),
                contentDescription = candidate.contentDescription?.trim(),
                resourceId = candidate.resourceId?.trim(),
                className = candidate.className?.trim(),
                bounds = candidate.bounds,
                clickable = candidate.clickable,
                editable = candidate.editable,
                sensitive = candidate.sensitive
            )
            if (!deduped.containsKey(key)) {
                deduped[key] = candidate
            }
        }

        // Prioritize focused, editable, and clickable controls if soft cap is exceeded.
        val selected = if (deduped.size <= maxElements) {
            deduped.values.toList()
        } else {
            val indexed = deduped.values.withIndex().toList()
            val prioritized = indexed
                .sortedWith(
                    compareByDescending<IndexedValue<Candidate>> { it.value.priorityScore() }
                        .thenBy { it.index }
                )
                .take(maxElements)
                .sortedBy { it.index }
            prioritized.map { it.value }
        }

        val elements = selected.mapIndexed { index, candidate ->
            UiElement(
                id = "e${index + 1}",
                text = candidate.text,
                contentDescription = candidate.contentDescription,
                resourceId = candidate.resourceId,
                className = candidate.className,
                bounds = candidate.bounds,
                clickable = candidate.clickable,
                editable = candidate.editable,
                sensitive = candidate.sensitive,
                focused = candidate.focused,
                enabled = candidate.enabled,
                supportsImeEnter = candidate.supportsImeEnter,
                supportsSetText = candidate.supportsSetText
            )
        }

        return ScreenState(
            snapshotId = snapshotId,
            packageName = packageName,
            timestampMs = timestampMs,
            elements = elements
        )
    }

    private fun collectCandidates(
        node: RawUiNode,
        parentSensitiveHint: Boolean,
        out: MutableList<Candidate>
    ) {
        if (!node.isVisible) {
            return
        }

        val cleanText = node.text?.trim()?.takeIf { it.isNotEmpty() }
        val cleanDesc = node.contentDescription?.trim()?.takeIf { it.isNotEmpty() }
        val cleanHint = node.hintText?.trim()?.takeIf { it.isNotEmpty() }
        val cleanResourceId = node.resourceId?.trim()?.takeIf { it.isNotEmpty() }

        val labelSignalsSensitive =
            containsSensitiveIndicator(cleanDesc) ||
                containsSensitiveIndicator(cleanHint) ||
                containsSensitiveIndicator(resourceIdTail(cleanResourceId))

        val isTextFieldSensitiveLabel =
            node.isEditable && (
                labelSignalsSensitive ||
                    parentSensitiveHint ||
                    containsSensitiveIndicator(cleanText)
                )

        val isSensitive = node.isPassword ||
            isTextFieldSensitiveLabel ||
            (node.isClickable && labelSignalsSensitive && node.isPassword)

        // Check whether this node itself carries meaning worth retaining.
        val hasMeaningfulText = cleanText != null || cleanDesc != null
        val isInteractive = node.isClickable || node.isEditable || node.isFocused
        val hasValidBounds = node.bounds.isValid

        val isLayoutContainer = isContainerClassName(node.className)
        val shouldKeep = hasValidBounds && (
            isInteractive ||
                isSensitive ||
                (hasMeaningfulText && !isLayoutContainer) ||
                (hasMeaningfulText && node.children.isEmpty())
            )

        if (shouldKeep) {
            val redactedText = if (isSensitive && cleanText != null) REDACTED else cleanText
            val preservedDesc = if (node.isPassword && cleanDesc != null && looksLikeSecretValue(cleanDesc)) {
                REDACTED
            } else {
                cleanDesc
            }
            out.add(
                Candidate(
                    text = redactedText,
                    contentDescription = preservedDesc,
                    resourceId = cleanResourceId,
                    className = node.className?.trim()?.takeIf { it.isNotEmpty() },
                    bounds = node.bounds,
                    clickable = node.isClickable,
                    editable = node.isEditable,
                    sensitive = isSensitive,
                    focused = node.isFocused,
                    enabled = node.isEnabled,
                    supportsImeEnter = node.supportsImeEnter,
                    supportsSetText = node.supportsSetText
                )
            )
        }

        // Propagate sensitivity hint only when a direct non-editable label describes a secret input.
        val childSensitiveHint = !node.isEditable && (
            containsSensitiveIndicator(cleanText) ||
                containsSensitiveIndicator(cleanDesc) ||
                containsSensitiveIndicator(resourceIdTail(cleanResourceId))
            )

        // If a sibling label explicitly names Password/PIN/OTP immediately before an editable node,
        // propagate that hint to that adjacent editable sibling.
        var previousSiblingSensitiveLabel = false
        for (child in node.children) {
            val propagateToChild = childSensitiveHint ||
                (child.isEditable && previousSiblingSensitiveLabel)
            collectCandidates(child, parentSensitiveHint = propagateToChild, out = out)

            val siblingText = child.text?.trim()
            val siblingDesc = child.contentDescription?.trim()
            previousSiblingSensitiveLabel = !child.isEditable && (
                containsSensitiveIndicator(siblingText) ||
                    containsSensitiveIndicator(siblingDesc)
                )
        }
    }

    private fun resourceIdTail(resourceId: String?): String? {
        if (resourceId.isNullOrBlank()) return null
        val slashIndex = resourceId.lastIndexOf('/')
        return if (slashIndex >= 0 && slashIndex + 1 < resourceId.length) {
            resourceId.substring(slashIndex + 1).replace('_', ' ').replace('-', ' ')
        } else {
            resourceId.replace('_', ' ').replace('-', ' ')
        }
    }

    private fun containsSensitiveIndicator(value: String?): Boolean {
        if (value.isNullOrBlank()) return false
        return SENSITIVE_INDICATOR_REGEX.containsMatchIn(value)
    }

    private fun looksLikeSecretValue(value: String): Boolean {
        // Redact pure digit strings (e.g., 4-8 digit PIN/OTP echoed in contentDescription)
        return PURE_DIGITS_REGEX.matches(value.trim())
    }

    private fun isContainerClassName(className: String?): Boolean {
        if (className.isNullOrBlank()) return false
        val simple = className.substringAfterLast('.')
        return CONTAINER_SIMPLE_NAMES.contains(simple)
    }

    private data class Candidate(
        val text: String?,
        val contentDescription: String?,
        val resourceId: String?,
        val className: String?,
        val bounds: ScreenBounds,
        val clickable: Boolean,
        val editable: Boolean,
        val sensitive: Boolean,
        val focused: Boolean,
        val enabled: Boolean,
        val supportsImeEnter: Boolean,
        val supportsSetText: Boolean
    ) {
        fun priorityScore(): Int = when {
            focused -> 4
            editable -> 3
            clickable -> 2
            else -> 1
        }
    }

    private data class DedupeKey(
        val text: String?,
        val contentDescription: String?,
        val resourceId: String?,
        val className: String?,
        val bounds: ScreenBounds,
        val clickable: Boolean,
        val editable: Boolean,
        val sensitive: Boolean
    )

    companion object {
        const val DEFAULT_MAX_ELEMENTS = 40
        const val REDACTED = "[REDACTED]"

        private val SENSITIVE_INDICATOR_REGEX = Regex(
            pattern = """\b(password|passcode|passwd|pwd|pin|otp|one[- ]time(?: password| passcode| code)?|verification code|security code|auth(?:entication)? code|login code|2fa|mfa|cvv|cvc)\b""",
            option = RegexOption.IGNORE_CASE
        )

        private val PURE_DIGITS_REGEX = Regex("""^\d{4,10}$""")

        private val CONTAINER_SIMPLE_NAMES = setOf(
            "View",
            "ViewGroup",
            "FrameLayout",
            "LinearLayout",
            "RelativeLayout",
            "ConstraintLayout",
            "ScrollView",
            "HorizontalScrollView",
            "NestedScrollView",
            "RecyclerView",
            "ListView",
            "GridView",
            "CardView"
        )
    }
}
