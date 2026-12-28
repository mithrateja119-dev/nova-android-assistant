package com.skyagent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.skyagent.agent.ActionResult
import com.skyagent.agent.AgentAction
import com.skyagent.agent.ScrollDirection
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Executes validated [AgentAction]s against live accessibility windows without ever
 * retaining AccessibilityNodeInfo objects across observations.
 */
class ActionExecutor(
    private val service: AccessibilityService,
    private val appResolver: AppResolver,
    private val treePruner: TreePruner,
    private val targetVerifier: TargetVerifier,
    private val snapshotProvider: () -> ScreenState?,
    private val rawNodeConverter: (AccessibilityNodeInfo) -> RawUiNode,
    private val nodeBoundsProvider: (AccessibilityNodeInfo) -> ScreenBounds
) {

    suspend fun execute(action: AgentAction): ActionResult {
        return when (action) {
            is AgentAction.OpenApp -> executeOpenApp(action)
            is AgentAction.Tap -> executeTap(action)
            is AgentAction.TypeText -> executeTypeText(action)
            is AgentAction.SubmitText -> executeSubmitText(action)
            is AgentAction.Scroll -> executeScroll(action)
            AgentAction.Back -> executeBack()
            is AgentAction.Done -> ActionResult.Success(action.summary, action.actionName)
            is AgentAction.AskUser -> ActionResult.NeedsConfirmation(action.reason, action.actionName)
        }
    }

    private fun executeOpenApp(action: AgentAction.OpenApp): ActionResult {
        return when (val resolved = appResolver.launch(action.targetId)) {
            is ResolvedApp.Allowed -> {
                AccessibilityCommandBus.log(
                    "  [OpenApp] targetId=${action.targetId} resolvedPkg=${resolved.packageName} launched=true"
                )
                ActionResult.Success(
                    message = "Launched ${resolved.displayName} (${resolved.packageName}).",
                    actionName = action.actionName
                )
            }
            is ResolvedApp.Rejected -> {
                AccessibilityCommandBus.logError(
                    "  [OpenApp] targetId=${action.targetId} REJECTED ${resolved.errorCode}: ${resolved.reason}"
                )
                ActionResult.Failure(
                    errorCode = resolved.errorCode,
                    message = resolved.reason,
                    actionName = action.actionName
                )
            }
        }
    }

    private suspend fun executeTap(action: AgentAction.Tap): ActionResult {
        val lastSnapshot = snapshotProvider()
            ?: return ActionResult.Failure(
                errorCode = TargetVerifier.ERROR_NO_SNAPSHOT,
                message = "No snapshot captured yet.",
                actionName = action.actionName
            )

        if (lastSnapshot.snapshotId != action.snapshotId) {
            return ActionResult.Failure(
                errorCode = TargetVerifier.ERROR_STALE_SNAPSHOT,
                message = "Stale snapshot: expected '${action.snapshotId}', current is '${lastSnapshot.snapshotId}'.",
                actionName = action.actionName
            )
        }

        val expectedElement = lastSnapshot.findById(action.elementId)
        val root = service.rootInActiveWindow
            ?: return ActionResult.Failure(
                errorCode = ERROR_NO_ACTIVE_WINDOW,
                message = "Active accessibility window is unavailable.",
                actionName = action.actionName
            )

        val verifiedBounds: ScreenBounds
        val clickSucceeded: Boolean
        try {
            val freshState = treePruner.prune(
                snapshotId = lastSnapshot.snapshotId,
                packageName = root.packageName?.toString().orEmpty(),
                timestampMs = System.currentTimeMillis(),
                root = rawNodeConverter(root)
            )
            val verification = targetVerifier.verify(
                expectedSnapshotId = action.snapshotId,
                expectedElement = expectedElement,
                currentSnapshot = freshState,
                requiredCapability = TargetCapability.CLICKABLE,
                expectedPackageName = lastSnapshot.packageName
            )
            if (verification is VerificationResult.Rejected) {
                AccessibilityCommandBus.log(
                    "  [Verify Tap] REJECTED ${verification.errorCode}: ${verification.debugInfo}"
                )
                return ActionResult.Failure(
                    errorCode = verification.errorCode,
                    message = verification.reason,
                    actionName = action.actionName
                )
            }

            val verifiedElement = (verification as VerificationResult.Verified).element
            val resolvedNote = if (verifiedElement.id != action.elementId) " (re-resolved ${action.elementId}->${verifiedElement.id})" else ""
            AccessibilityCommandBus.log("  [Verify Tap] OK$resolvedNote: ${verification.debugInfo}")
            verifiedBounds = verifiedElement.bounds

            val liveNode = findLiveNode(
                root = root,
                fingerprint = verifiedElement.fingerprint(),
                requireEditable = false,
                requireClickable = true
            ) ?: return ActionResult.Failure(
                errorCode = ERROR_LIVE_NODE_NOT_FOUND,
                message = "Could not re-resolve live clickable node for '${verifiedElement.id}'.",
                actionName = action.actionName
            )

            clickSucceeded = try {
                if (!liveNode.isVisibleToUser || !liveNode.isEnabled) {
                    return ActionResult.Failure(
                        errorCode = TargetVerifier.ERROR_TARGET_INVISIBLE,
                        message = "Live node is no longer visible or enabled.",
                        actionName = action.actionName
                    )
                }
                liveNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } finally {
                recycleIfNeeded(liveNode)
            }
        } finally {
            recycleIfNeeded(root)
        }

        if (clickSucceeded) {
            return ActionResult.Success(
                message = "Tapped element '${action.elementId}' via ACTION_CLICK.",
                actionName = action.actionName
            )
        }

        // Fallback gesture strictly inside the verified fresh target bounds.
        if (!verifiedBounds.isValid) {
            return ActionResult.Failure(
                errorCode = ERROR_CLICK_FAILED,
                message = "ACTION_CLICK failed and target bounds are invalid.",
                actionName = action.actionName
            )
        }

        val gestureOk = dispatchTapGesture(verifiedBounds.centerX.toFloat(), verifiedBounds.centerY.toFloat())
        return if (gestureOk) {
            ActionResult.Success(
                message = "Tapped element '${action.elementId}' via verified bounds gesture.",
                actionName = action.actionName
            )
        } else {
            ActionResult.Failure(
                errorCode = ERROR_CLICK_FAILED,
                message = "Both ACTION_CLICK and verified bounds gesture failed for '${action.elementId}'.",
                actionName = action.actionName
            )
        }
    }

    private fun executeTypeText(action: AgentAction.TypeText): ActionResult {
        val lastSnapshot = snapshotProvider()
            ?: return ActionResult.Failure(
                errorCode = TargetVerifier.ERROR_NO_SNAPSHOT,
                message = "No snapshot captured yet.",
                actionName = action.actionName
            )

        if (lastSnapshot.snapshotId != action.snapshotId) {
            return ActionResult.Failure(
                errorCode = TargetVerifier.ERROR_STALE_SNAPSHOT,
                message = "Stale snapshot: expected '${action.snapshotId}', current is '${lastSnapshot.snapshotId}'.",
                actionName = action.actionName
            )
        }

        val expectedElement = lastSnapshot.findById(action.elementId)
        val root = service.rootInActiveWindow
            ?: return ActionResult.Failure(
                errorCode = ERROR_NO_ACTIVE_WINDOW,
                message = "Active accessibility window is unavailable.",
                actionName = action.actionName
            )

        try {
            val freshState = treePruner.prune(
                snapshotId = lastSnapshot.snapshotId,
                packageName = root.packageName?.toString().orEmpty(),
                timestampMs = System.currentTimeMillis(),
                root = rawNodeConverter(root)
            )
            val verification = targetVerifier.verify(
                expectedSnapshotId = action.snapshotId,
                expectedElement = expectedElement,
                currentSnapshot = freshState,
                requiredCapability = TargetCapability.EDITABLE,
                expectedPackageName = lastSnapshot.packageName
            )
            if (verification is VerificationResult.Rejected) {
                AccessibilityCommandBus.log(
                    "  [Verify TypeText] REJECTED ${verification.errorCode}: ${verification.debugInfo}"
                )
                return ActionResult.Failure(
                    errorCode = verification.errorCode,
                    message = verification.reason,
                    actionName = action.actionName
                )
            }

            val verified = verification as VerificationResult.Verified
            val verifiedElement = verified.element
            val resolvedNote = if (verifiedElement.id != action.elementId) " (re-resolved ${action.elementId}->${verifiedElement.id})" else ""
            AccessibilityCommandBus.log("  [Verify TypeText] OK$resolvedNote: ${verified.debugInfo}")

            val liveNode = findLiveNode(
                root = root,
                fingerprint = verifiedElement.fingerprint(),
                requireEditable = true,
                requireClickable = false,
                editableIdentity = verifiedElement.editableIdentity()
            ) ?: return ActionResult.Failure(
                errorCode = ERROR_LIVE_NODE_NOT_FOUND,
                message = "Could not re-resolve live editable node for '${verifiedElement.id}'.",
                actionName = action.actionName
            )

            return try {
                if (liveNode.isPassword) {
                    return ActionResult.Failure(
                        errorCode = TargetVerifier.ERROR_SENSITIVE_TARGET,
                        message = "Refusing to enter text into a password node.",
                        actionName = action.actionName
                    )
                }
                if (!liveNode.isVisibleToUser || !liveNode.isEnabled) {
                    return ActionResult.Failure(
                        errorCode = TargetVerifier.ERROR_TARGET_INVISIBLE,
                        message = "Editable node is no longer visible or enabled.",
                        actionName = action.actionName
                    )
                }

                // Focus only when needed; never re-click an already-focused editable field.
                val wasFocused = liveNode.isFocused
                if (!wasFocused) {
                    val focusOk = liveNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    val focusRefreshOk = liveNode.refresh()
                    if (!liveNode.isFocused) {
                        val clickFallbackOk = liveNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        val clickRefreshOk = liveNode.refresh()
                        AccessibilityCommandBus.log(
                            "  [TypeText Focus] wasFocused=false actionFocus=$focusOk refresh1=$focusRefreshOk " +
                                "clickFallback=$clickFallbackOk refresh2=$clickRefreshOk nowFocused=${liveNode.isFocused}"
                        )
                    } else {
                        AccessibilityCommandBus.log(
                            "  [TypeText Focus] wasFocused=false actionFocus=$focusOk refresh=$focusRefreshOk nowFocused=true (no click)"
                        )
                    }
                } else {
                    AccessibilityCommandBus.log("  [TypeText Focus] already focused=true (skipping click/focus)")
                }

                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        action.text
                    )
                }
                val setOk = liveNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (setOk) {
                    val setRefreshOk = liveNode.refresh()
                    val observedLen = liveNode.text?.length ?: -1
                    val postFocused = liveNode.isFocused
                    // Never log entered text contents.
                    AccessibilityCommandBus.log(
                        "  [TypeText Dispatch] setText=true refresh=$setRefreshOk expectedLen=${action.text.length} " +
                            "observedLen=$observedLen postFocused=$postFocused"
                    )
                    ActionResult.Success(
                        message = "Entered text (${action.text.length} chars) into '${action.elementId}' (focused=$postFocused).",
                        actionName = action.actionName
                    )
                } else {
                    AccessibilityCommandBus.logError("  [TypeText Dispatch] setText=false expectedLen=${action.text.length}")
                    ActionResult.Failure(
                        errorCode = ERROR_SET_TEXT_FAILED,
                        message = "ACTION_SET_TEXT returned false for '${action.elementId}'.",
                        actionName = action.actionName
                    )
                }
            } finally {
                recycleIfNeeded(liveNode)
            }
        } finally {
            recycleIfNeeded(root)
        }
    }

    private fun executeSubmitText(action: AgentAction.SubmitText): ActionResult {
        val lastSnapshot = snapshotProvider()
            ?: return ActionResult.Failure(
                errorCode = TargetVerifier.ERROR_NO_SNAPSHOT,
                message = "No snapshot captured yet.",
                actionName = action.actionName
            )

        if (lastSnapshot.snapshotId != action.snapshotId) {
            return ActionResult.Failure(
                errorCode = TargetVerifier.ERROR_STALE_SNAPSHOT,
                message = "Stale snapshot: expected '${action.snapshotId}', current is '${lastSnapshot.snapshotId}'.",
                actionName = action.actionName
            )
        }

        val expectedElement = lastSnapshot.findById(action.elementId)
        val root = service.rootInActiveWindow
            ?: return ActionResult.Failure(
                errorCode = ERROR_NO_ACTIVE_WINDOW,
                message = "Active accessibility window is unavailable.",
                actionName = action.actionName
            )

        val imeEnterResult: Boolean
        try {
            val freshState = treePruner.prune(
                snapshotId = lastSnapshot.snapshotId,
                packageName = root.packageName?.toString().orEmpty(),
                timestampMs = System.currentTimeMillis(),
                root = rawNodeConverter(root)
            )
            val verification = targetVerifier.verify(
                expectedSnapshotId = action.snapshotId,
                expectedElement = expectedElement,
                currentSnapshot = freshState,
                requiredCapability = TargetCapability.FOCUSED_EDITABLE,
                expectedPackageName = lastSnapshot.packageName
            )
            if (verification is VerificationResult.Rejected) {
                AccessibilityCommandBus.log(
                    "  [Verify SubmitText] REJECTED ${verification.errorCode}: ${verification.debugInfo}"
                )
                return ActionResult.Failure(
                    errorCode = verification.errorCode,
                    message = verification.reason,
                    actionName = action.actionName
                )
            }

            val verified = verification as VerificationResult.Verified
            val verifiedElement = verified.element
            val resolvedNote = if (verifiedElement.id != action.elementId) " (re-resolved ${action.elementId}->${verifiedElement.id})" else ""
            AccessibilityCommandBus.log("  [Verify SubmitText] OK$resolvedNote: ${verified.debugInfo}")

            val liveNode = findLiveNode(
                root = root,
                fingerprint = verifiedElement.fingerprint(),
                requireEditable = true,
                requireClickable = false,
                editableIdentity = verifiedElement.editableIdentity()
            ) ?: return ActionResult.Failure(
                errorCode = ERROR_LIVE_NODE_NOT_FOUND,
                message = "Could not re-resolve live editable node for submit.",
                actionName = action.actionName
            )

            imeEnterResult = try {
                if (liveNode.isPassword) {
                    return ActionResult.Failure(
                        errorCode = TargetVerifier.ERROR_SENSITIVE_TARGET,
                        message = "Refusing to submit a password field.",
                        actionName = action.actionName
                    )
                }
                if (!liveNode.isFocused) {
                    val liveRefreshOk = liveNode.refresh()
                    AccessibilityCommandBus.logWarn(
                        "  [SubmitText] REJECTED: live node lost focus before dispatch (refresh=$liveRefreshOk, isFocused=${liveNode.isFocused})."
                    )
                    return ActionResult.Failure(
                        errorCode = TargetVerifier.ERROR_NOT_FOCUSED,
                        message = "Editable target lost focus before SubmitText dispatch.",
                        actionName = action.actionName
                    )
                }
                val actionIdsCount = liveNode.actionList.size
                val supportsImeEnter = liveNode.actionList.any {
                    it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                }
                val dispatched = if (supportsImeEnter) {
                    liveNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } else {
                    false
                }
                AccessibilityCommandBus.log(
                    "  [SubmitText] mechanism=ACTION_IME_ENTER available=$supportsImeEnter dispatched=$dispatched " +
                        "focused=true actionCount=$actionIdsCount textLen=${liveNode.text?.length ?: 0}"
                )
                dispatched
            } finally {
                recycleIfNeeded(liveNode)
            }
        } finally {
            recycleIfNeeded(root)
        }

        if (imeEnterResult) {
            return ActionResult.Success(
                message = "Submit dispatched via ACTION_IME_ENTER (results not yet verified).",
                actionName = action.actionName
            )
        }

        // Fallback: inspect interactive soft-keyboard windows for a positively identified Search/Submit action.
        val keyboardOutcome = tryClickKeyboardSubmitAction()
        return if (keyboardOutcome.dispatched) {
            ActionResult.Success(
                message = "Submit dispatched via KEYBOARD_IME_BUTTON [${keyboardOutcome.detail}] (results not yet verified).",
                actionName = action.actionName
            )
        } else {
            AccessibilityCommandBus.log("  [SubmitText] fallback=KEYBOARD_IME_BUTTON failed: ${keyboardOutcome.detail}")
            ActionResult.Failure(
                errorCode = ERROR_SUBMIT_UNAVAILABLE,
                message = "ACTION_IME_ENTER unavailable/failed and keyboard fallback failed: ${keyboardOutcome.detail}",
                actionName = action.actionName
            )
        }
    }

    private data class KeyboardSubmitOutcome(
        val dispatched: Boolean,
        val detail: String
    )

    private fun tryClickKeyboardSubmitAction(): KeyboardSubmitOutcome {
        val interactiveWindows = service.windows
            ?: return KeyboardSubmitOutcome(false, "service.windows returned null")
        var sawImeWindow = false
        for (window in interactiveWindows) {
            if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            sawImeWindow = true
            val imeRoot = window.root ?: continue
            try {
                val actionNode = findKeyboardSubmitNode(imeRoot)
                if (actionNode != null) {
                    val label = actionNode.contentDescription?.toString()?.takeIf { it.isNotBlank() }
                        ?: actionNode.text?.toString()?.takeIf { it.isNotBlank() }
                        ?: actionNode.viewIdResourceName?.substringAfterLast('/')
                        ?: "<matched>"
                    val resId = actionNode.viewIdResourceName?.substringAfterLast('/') ?: "<none>"
                    return try {
                        val ok = actionNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        AccessibilityCommandBus.log(
                            "  [SubmitText] mechanism=KEYBOARD_IME_BUTTON label='$label' resId='$resId' dispatched=$ok"
                        )
                        KeyboardSubmitOutcome(ok, "label='$label' resId='$resId' dispatched=$ok")
                    } finally {
                        recycleIfNeeded(actionNode)
                    }
                }
            } finally {
                recycleIfNeeded(imeRoot)
            }
        }
        return if (!sawImeWindow) {
            KeyboardSubmitOutcome(false, "no TYPE_INPUT_METHOD window present")
        } else {
            KeyboardSubmitOutcome(false, "IME window visible but no identifiable Search/Submit key found")
        }
    }

    private fun findKeyboardSubmitNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (!node.isVisibleToUser) return null

        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val text = node.text?.toString()?.trim().orEmpty()
        val idTail = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()

        val matchesSubmit = KEYBOARD_SUBMIT_REGEX.containsMatchIn(desc) ||
            KEYBOARD_SUBMIT_REGEX.containsMatchIn(text) ||
            KEYBOARD_SUBMIT_ID_REGEX.containsMatchIn(idTail)

        if (matchesSubmit && node.isClickable && node.isEnabled) {
            return AccessibilityNodeInfo.obtain(node)
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findKeyboardSubmitNode(child)
            recycleIfNeeded(child)
            if (found != null) return found
        }
        return null
    }

    private suspend fun executeScroll(action: AgentAction.Scroll): ActionResult {
        val root = service.rootInActiveWindow
            ?: return ActionResult.Failure(
                errorCode = ERROR_NO_ACTIVE_WINDOW,
                message = "Active accessibility window is unavailable for scroll.",
                actionName = action.actionName
            )
        val bounds = try {
            nodeBoundsProvider(root)
        } finally {
            recycleIfNeeded(root)
        }

        if (!bounds.isValid) {
            return ActionResult.Failure(
                errorCode = ERROR_SCROLL_FAILED,
                message = "Invalid window bounds for scroll gesture.",
                actionName = action.actionName
            )
        }

        val cx = bounds.centerX.toFloat()
        val cy = bounds.centerY.toFloat()
        val dy = bounds.height * 0.30f
        val dx = bounds.width * 0.30f

        val (startX, startY, endX, endY) = when (action.direction) {
            ScrollDirection.DOWN -> floatArrayOf(cx, cy + dy, cx, cy - dy)
            ScrollDirection.UP -> floatArrayOf(cx, cy - dy, cx, cy + dy)
            ScrollDirection.RIGHT -> floatArrayOf(cx + dx, cy, cx - dx, cy)
            ScrollDirection.LEFT -> floatArrayOf(cx - dx, cy, cx + dx, cy)
        }

        val ok = dispatchSwipeGesture(startX, startY, endX, endY)
        return if (ok) {
            ActionResult.Success(
                message = "Scrolled ${action.direction}.",
                actionName = action.actionName
            )
        } else {
            ActionResult.Failure(
                errorCode = ERROR_SCROLL_FAILED,
                message = "Scroll gesture ${action.direction} failed or timed out.",
                actionName = action.actionName
            )
        }
    }

    private fun executeBack(): ActionResult {
        val ok = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        return if (ok) {
            ActionResult.Success(
                message = "Performed global Back action.",
                actionName = AgentAction.Back.actionName
            )
        } else {
            ActionResult.Failure(
                errorCode = ERROR_BACK_FAILED,
                message = "performGlobalAction(GLOBAL_ACTION_BACK) returned false.",
                actionName = AgentAction.Back.actionName
            )
        }
    }

    private fun findLiveNode(
        root: AccessibilityNodeInfo,
        fingerprint: TargetFingerprint,
        requireEditable: Boolean,
        requireClickable: Boolean,
        editableIdentity: EditableTargetIdentity? = null
    ): AccessibilityNodeInfo? {
        val matches = mutableListOf<AccessibilityNodeInfo>()
        collectMatchingNodes(root, fingerprint, requireEditable, requireClickable, editableIdentity, matches)
        return if (matches.size == 1) {
            matches.first()
        } else {
            matches.forEach { recycleIfNeeded(it) }
            null
        }
    }

    private fun collectMatchingNodes(
        node: AccessibilityNodeInfo,
        fingerprint: TargetFingerprint,
        requireEditable: Boolean,
        requireClickable: Boolean,
        editableIdentity: EditableTargetIdentity?,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        if (!node.isVisibleToUser) return

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val candidateBounds = ScreenBounds(rect.left, rect.top, rect.right, rect.bottom)
        val candidateLabel = node.text?.toString()?.takeIf { it.isNotBlank() }
            ?: node.contentDescription?.toString()?.takeIf { it.isNotBlank() }
        val candidateFp = TargetFingerprint(
            resourceId = node.viewIdResourceName?.takeIf { it.isNotBlank() },
            className = node.className?.toString()?.takeIf { it.isNotBlank() },
            label = candidateLabel?.trim()?.lowercase(),
            bounds = candidateBounds
        )

        val capabilityMatches = (!requireEditable || node.isEditable) &&
            (!requireClickable || node.isClickable)

        val fpMatches = if (requireEditable && editableIdentity != null) {
            val candidateEditableId = EditableTargetIdentity(
                resourceId = node.viewIdResourceName?.takeIf { it.isNotBlank() },
                className = node.className?.toString()?.takeIf { it.isNotBlank() },
                contentDescription = node.contentDescription?.toString()?.trim()?.lowercase()?.takeIf { it.isNotBlank() },
                bounds = candidateBounds
            )
            targetVerifier.editableIdentitiesMatch(editableIdentity, candidateEditableId)
        } else if (requireEditable) {
            targetVerifier.matchesEditableTarget(fingerprint, candidateFp)
        } else {
            targetVerifier.fingerprintsMatch(fingerprint, candidateFp)
        }

        if (capabilityMatches && fpMatches) {
            out.add(AccessibilityNodeInfo.obtain(node))
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectMatchingNodes(child, fingerprint, requireEditable, requireClickable, editableIdentity, out)
            recycleIfNeeded(child)
        }
    }

    private suspend fun dispatchTapGesture(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture)
    }

    private suspend fun dispatchSwipeGesture(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float
    ): Boolean {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 280L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture)
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription): Boolean {
        return withTimeoutOrNull(GESTURE_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val handler = Handler(Looper.getMainLooper())
                val dispatched = service.dispatchGesture(
                    gesture,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (continuation.isActive) continuation.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (continuation.isActive) continuation.resume(false)
                        }
                    },
                    handler
                )
                if (!dispatched && continuation.isActive) {
                    continuation.resume(false)
                }
            }
        } ?: false
    }

    @Suppress("DEPRECATION")
    private fun recycleIfNeeded(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                node.recycle()
            } catch (_: IllegalStateException) {
                // Node already recycled by framework.
            }
        }
    }

    companion object {
        private const val GESTURE_TIMEOUT_MS = 2_000L

        private val KEYBOARD_SUBMIT_REGEX = Regex(
            pattern = """^(search|submit|go|done|send|enter)$""",
            option = RegexOption.IGNORE_CASE
        )
        private val KEYBOARD_SUBMIT_ID_REGEX = Regex(
            pattern = """(key_pos_ime_action|ime_action|search_button|action_search|action_go|action_done|action_send)""",
            option = RegexOption.IGNORE_CASE
        )

        const val ERROR_NO_ACTIVE_WINDOW = "NO_ACTIVE_WINDOW"
        const val ERROR_LIVE_NODE_NOT_FOUND = "LIVE_NODE_NOT_FOUND"
        const val ERROR_CLICK_FAILED = "CLICK_FAILED"
        const val ERROR_SET_TEXT_FAILED = "SET_TEXT_FAILED"
        const val ERROR_SUBMIT_UNAVAILABLE = "SUBMIT_ACTION_UNAVAILABLE"
        const val ERROR_SCROLL_FAILED = "SCROLL_FAILED"
        const val ERROR_BACK_FAILED = "BACK_FAILED"
    }
}
