package com.skyagent.agent

/**
 * Scroll directions supported by [AgentAction.Scroll].
 */
enum class ScrollDirection {
    UP,
    DOWN,
    LEFT,
    RIGHT
}

/**
 * Closed set of typed Android automation actions permitted in Nova.
 * Arbitrary code, shell commands, or unvalidated packages are disallowed by design.
 */
sealed class AgentAction {
    abstract val actionName: String

    /**
     * Launch an explicitly allowlisted app identifier resolved via AppResolver.
     */
    data class OpenApp(val targetId: String) : AgentAction() {
        override val actionName: String = "OpenApp"
    }

    /**
     * Tap a verified UI element belonging to [snapshotId].
     */
    data class Tap(
        val snapshotId: String,
        val elementId: String
    ) : AgentAction() {
        override val actionName: String = "Tap"
    }

    /**
     * Enter [text] into a verified, non-sensitive editable element belonging to [snapshotId].
     */
    data class TypeText(
        val snapshotId: String,
        val elementId: String,
        val text: String
    ) : AgentAction() {
        override val actionName: String = "TypeText"

        override fun toString(): String =
            "TypeText(snapshotId=$snapshotId, elementId=$elementId, textLength=${text.length})"
    }

    /**
     * Submit text from the focused editable target belonging to [snapshotId].
     */
    data class SubmitText(
        val snapshotId: String,
        val elementId: String
    ) : AgentAction() {
        override val actionName: String = "SubmitText"
    }

    /**
     * Perform a directional scroll gesture on the active foreground window.
     */
    data class Scroll(val direction: ScrollDirection) : AgentAction() {
        override val actionName: String = "Scroll"
    }

    /**
     * Perform the Android global Back action.
     */
    data object Back : AgentAction() {
        override val actionName: String = "Back"
    }

    /**
     * Terminate the current scenario successfully. Does not count as an executed UI action.
     */
    data class Done(val summary: String) : AgentAction() {
        override val actionName: String = "Done"
    }

    /**
     * Pause/stop execution and ask the user for input or confirmation.
     * Does not count as an executed UI action.
     */
    data class AskUser(val reason: String) : AgentAction() {
        override val actionName: String = "AskUser"
    }

    /**
     * True for state-changing actions that count toward the 8-action execution limit.
     */
    val countsAsExecutedAction: Boolean
        get() = when (this) {
            is OpenApp,
            is Tap,
            is TypeText,
            is SubmitText,
            is Scroll,
            Back -> true
            is Done,
            is AskUser -> false
        }
}

/**
 * Structured outcome returned by ActionExecutor for every action attempt.
 */
sealed class ActionResult {
    abstract val actionName: String

    data class Success(
        val message: String,
        override val actionName: String
    ) : ActionResult()

    data class Failure(
        val errorCode: String,
        val message: String,
        override val actionName: String
    ) : ActionResult()

    data class NeedsConfirmation(
        val reason: String,
        override val actionName: String
    ) : ActionResult()
}
