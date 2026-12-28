package com.skyagent.ui

/**
 * Author role for a single message inside [ChatScreen].
 */
enum class ChatRole {
    USER,
    ASSISTANT
}

/**
 * Subtle source tag shown under assistant responses (per Q3B).
 */
enum class ChatSourceLabel(val displayText: String) {
    LOCAL("Qwen Local"),
    LOCAL_ASSISTANT("Local Assistant"),
    GEMINI("Cloud · Gemini"),
    GROQ("Cloud · Groq"),
    NVIDIA("Cloud · NVIDIA"),
    XAI("Cloud · xAI"),
    NATIVE("Native");

    companion object {
        fun forCloudProvider(provider: com.skyagent.settings.CloudProvider): ChatSourceLabel = when (provider) {
            com.skyagent.settings.CloudProvider.GEMINI_AI_STUDIO -> GEMINI
            com.skyagent.settings.CloudProvider.GROQ -> GROQ
            com.skyagent.settings.CloudProvider.NVIDIA_NIM -> NVIDIA
            com.skyagent.settings.CloudProvider.GROK_XAI -> XAI
        }
    }
}

/**
 * Per-provider UI state inside the Settings bottom sheet.
 * Never holds plaintext saved API secrets.
 */
data class CloudProviderUiState(
    val provider: com.skyagent.settings.CloudProvider,
    val modelName: String,
    val hasSavedKey: Boolean,
    val connectionStatus: String = if (hasSavedKey) "Key saved · Not tested" else "Not configured",
    val isConnectionOk: Boolean = false,
    val isTestingConnection: Boolean = false,
    val structuredStatus: String = "Not tested",
    val isStructuredValid: Boolean = false,
    val isTestingStructured: Boolean = false,
    val physicalStatus: String = "Physical workflow not tested"
)

/**
 * Immutable chat message entry displayed in [ChatScreen].
 */
data class ChatMessage(
    val id: String,
    val role: ChatRole,
    val text: String,
    val sourceLabel: ChatSourceLabel? = null,
    val isVoiceInput: Boolean = false,
    val localImagePath: String? = null
)

/**
 * Reusable confirmation dialog shell shown only when explicit user approval is required.
 */
data class ConfirmationDialogState(
    val title: String,
    val message: String,
    val confirmLabel: String = "Confirm",
    val dismissLabel: String = "Cancel",
    val onConfirm: () -> Unit,
    val onDismiss: () -> Unit
)
