package com.skyagent.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.skyagent.agent.ActionResult
import com.skyagent.agent.AgentAction
import java.util.concurrent.atomic.AtomicLong

/**
 * Production Android AccessibilityService for Nova.
 *
 * Responsibilities:
 * - Observe accessibility window/content events.
 * - Convert AccessibilityNodeInfo trees into pruned, serializable ScreenState snapshots.
 * - Never retain AccessibilityNodeInfo references between observations.
 * - Execute validated actions from AccessibilityCommandBus via ActionExecutor.
 *
 * Does NOT reference any debug-only script runner or test target Activity.
 */
class SkyAccessibilityService : AccessibilityService(), ServiceCommandHandler {

    private val snapshotCounter = AtomicLong(0L)
    private val treePruner = TreePruner()
    private val targetVerifier = TargetVerifier()

    private lateinit var appResolver: AppResolver
    private lateinit var actionExecutor: ActionExecutor

    @Volatile
    private var latestSnapshot: ScreenState? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        appResolver = AppResolver(this)
        actionExecutor = ActionExecutor(
            service = this,
            appResolver = appResolver,
            treePruner = treePruner,
            targetVerifier = targetVerifier,
            snapshotProvider = { latestSnapshot },
            rawNodeConverter = ::toRawUiNode,
            nodeBoundsProvider = ::extractBounds
        )
        AccessibilityCommandBus.attachService(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() }
        val eventTimeMs = System.currentTimeMillis()
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val cls = event.className?.toString()?.takeIf { it.isNotBlank() }
                if (pkg != null) {
                    val changed = AccessibilityCommandBus.onForegroundPackageChanged(
                        packageName = pkg,
                        source = "WINDOW_STATE_CHANGED",
                        timestampMs = eventTimeMs,
                        className = cls
                    )
                    if (changed || pkg == "com.sec.android.app.launcher" || pkg == "com.samsung.android.honeyboard") {
                        val obs = AccessibilityCommandBus.observedExternalApp.value
                        AccessibilityCommandBus.log(
                            "[FgEvent] type=WINDOW_STATE_CHANGED pkg=$pkg class=${cls ?: "<null>"} -> " +
                                "observed=${obs?.packageName ?: "<null>"} " +
                                "source=${obs?.source ?: "<null>"} " +
                                "retained=${obs?.retainedThroughTransient ?: false}"
                        )
                    }
                }
                AccessibilityCommandBus.emitUiEvent(event.eventTime)
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                if (pkg != null) {
                    AccessibilityCommandBus.log(
                        "[FgEvent] type=WINDOWS_CHANGED pkg=$pkg"
                    )
                }
                AccessibilityCommandBus.emitUiEvent(event.eventTime)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                AccessibilityCommandBus.emitUiEvent(event.eventTime)
            }
        }
    }

    override fun onInterrupt() {
        AccessibilityCommandBus.requestCancel()
        AccessibilityCommandBus.log("AccessibilityService interrupted by system.")
    }

    override fun onDestroy() {
        AccessibilityCommandBus.detachService()
        latestSnapshot = null
        super.onDestroy()
    }

    override suspend fun captureFreshSnapshot(): ScreenState? {
        val root = rootInActiveWindow ?: return null
        return try {
            val packageName = root.packageName?.toString().orEmpty()
            val snapshotId = "snap-${snapshotCounter.incrementAndGet()}"
            val state = treePruner.prune(
                snapshotId = snapshotId,
                packageName = packageName,
                timestampMs = System.currentTimeMillis(),
                root = toRawUiNode(root)
            )
            latestSnapshot = state
            AccessibilityCommandBus.onForegroundPackageChanged(
                packageName = packageName.ifBlank { null },
                source = "SNAPSHOT",
                timestampMs = state.timestampMs
            )
            state
        } finally {
            recycleIfNeeded(root)
        }
    }

    override suspend fun captureRawTree(): Pair<String, RawUiNode>? {
        val root = rootInActiveWindow ?: return null
        return try {
            val packageName = root.packageName?.toString().orEmpty()
            if (packageName.isBlank()) return null
            packageName to toRawUiNode(root)
        } finally {
            recycleIfNeeded(root)
        }
    }

    override suspend fun executeAction(action: AgentAction): ActionResult {
        if (!::actionExecutor.isInitialized) {
            return ActionResult.Failure(
                errorCode = AccessibilityCommandBus.ERROR_SERVICE_NOT_CONNECTED,
                message = "ActionExecutor not initialized.",
                actionName = action.actionName
            )
        }
        return actionExecutor.execute(action)
    }

    private fun toRawUiNode(node: AccessibilityNodeInfo): RawUiNode {
        val childList = mutableListOf<RawUiNode>()
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                childList.add(toRawUiNode(child))
            } finally {
                recycleIfNeeded(child)
            }
        }

        val actionList = node.actionList
        val supportsImeEnter = actionList.any {
            it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
        }
        val supportsSetText = actionList.any {
            it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT.id
        }

        return RawUiNode(
            text = node.text?.toString(),
            contentDescription = node.contentDescription?.toString(),
            resourceId = node.viewIdResourceName,
            className = node.className?.toString(),
            hintText = node.hintText?.toString(),
            isVisible = node.isVisibleToUser,
            isEnabled = node.isEnabled,
            isClickable = node.isClickable,
            isEditable = node.isEditable,
            isPassword = node.isPassword,
            isFocused = node.isFocused,
            supportsImeEnter = supportsImeEnter,
            supportsSetText = supportsSetText,
            bounds = extractBounds(node),
            children = childList
        )
    }

    private fun extractBounds(node: AccessibilityNodeInfo): ScreenBounds {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return ScreenBounds(rect.left, rect.top, rect.right, rect.bottom)
    }

    @Suppress("DEPRECATION")
    private fun recycleIfNeeded(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            try {
                node.recycle()
            } catch (_: IllegalStateException) {
                // Already recycled.
            }
        }
    }
}
