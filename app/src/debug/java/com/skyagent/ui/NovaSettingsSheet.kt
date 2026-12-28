package com.skyagent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.skyagent.local.LocalModelDebugCard
import com.skyagent.local.LocalModelStatus
import com.skyagent.settings.CloudProvider
import com.skyagent.voice.SpeechInputMode

/**
 * Single-sheet Settings interface (no separate Activity).
 *
 * Includes:
 * - Speech input routing (Auto / Android / Moonshine) + active provider.
 * - Voice response (TTS) mute toggle.
 * - Multi-provider Cloud configuration for all 4 fixed presets:
 *   Google Gemini, Groq, NVIDIA NIM, xAI (Grok).
 * - Existing Local Qwen3 0.6B controls (per Q4A).
 * - Entry point to the existing Accessibility & Voice Test debug harness (per Q1A).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NovaSettingsSheet(
    speechMode: SpeechInputMode,
    activeSpeechProvider: SpeechInputMode,
    autoSpeakEnabled: Boolean,
    isVoiceActive: Boolean,
    activeCloudProvider: CloudProvider,
    providerStates: Map<CloudProvider, CloudProviderUiState>,
    onSaveProviderKey: (CloudProvider, String) -> Unit,
    onDeleteProviderKey: (CloudProvider) -> Unit,
    onSaveProviderModel: (CloudProvider, String) -> Unit,
    onSetActiveCloudProvider: (CloudProvider) -> Unit,
    onTestProviderConnection: (CloudProvider, String) -> Unit,
    onTestProviderStructured: (CloudProvider, String) -> Unit,
    onCancelProviderTest: (CloudProvider) -> Unit,
    localModelStatus: LocalModelStatus,
    localSmokeOutput: String?,
    onSelectSpeechMode: (SpeechInputMode) -> Unit,
    onToggleAutoSpeak: (Boolean) -> Unit,
    onDownloadLocalModel: () -> Unit,
    onCancelLocalDownload: () -> Unit,
    onLoadLocalModel: () -> Unit,
    onUnloadLocalModel: () -> Unit,
    onDeleteLocalModel: () -> Unit,
    onLocalSmokeTest: () -> Unit,
    onOpenDebugHarness: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedProvider by remember { mutableStateOf(activeCloudProvider) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "Settings",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )

            // --- Cloud Providers (H2) ---
            CloudProvidersSection(
                activeProvider = activeCloudProvider,
                selectedProvider = selectedProvider,
                providerStates = providerStates,
                onSelectProvider = { selectedProvider = it },
                onSaveKey = onSaveProviderKey,
                onDeleteKey = onDeleteProviderKey,
                onSaveModel = onSaveProviderModel,
                onSetActive = onSetActiveCloudProvider,
                onTestConnection = onTestProviderConnection,
                onTestStructured = onTestProviderStructured,
                onCancelTest = onCancelProviderTest
            )

            HorizontalDivider()

            // --- Speech Recognition ---
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Speech Recognition",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "Active: ${activeSpeechProvider.displayName}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SpeechInputMode.entries.forEach { mode ->
                        val label = when (mode) {
                            SpeechInputMode.AUTO_CONNECTIVITY -> "Auto"
                            SpeechInputMode.ANDROID_SPEECH_RECOGNIZER -> "Android"
                            SpeechInputMode.MOONSHINE_OFFLINE -> "Moonshine"
                        }
                        if (speechMode == mode) {
                            Button(
                                onClick = { onSelectSpeechMode(mode) },
                                enabled = !isVoiceActive,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(label, fontSize = 12.sp, maxLines = 1)
                            }
                        } else {
                            OutlinedButton(
                                onClick = { onSelectSpeechMode(mode) },
                                enabled = !isVoiceActive,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(label, fontSize = 12.sp, maxLines = 1)
                            }
                        }
                    }
                }
            }

            // --- TTS Toggle ---
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Speak responses (TTS)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "Read short confirmations aloud during voice turns",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = autoSpeakEnabled,
                    onCheckedChange = onToggleAutoSpeak
                )
            }

            HorizontalDivider()

            // --- Existing Local Qwen3 0.6B Controls (per Q4A) ---
            LocalModelDebugCard(
                status = localModelStatus,
                onDownloadOrResume = onDownloadLocalModel,
                onCancelDownload = onCancelLocalDownload,
                onInitializeEngine = onLoadLocalModel,
                onUnloadEngine = onUnloadLocalModel,
                onDeleteModel = onDeleteLocalModel,
                onSmokeTest = onLocalSmokeTest,
                lastSmokeOutput = localSmokeOutput
            )

            HorizontalDivider()

            OutlinedButton(
                onClick = {
                    onDismiss()
                    onOpenDebugHarness()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Open Debug Harness")
            }

            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}

@Composable
private fun CloudProvidersSection(
    activeProvider: CloudProvider,
    selectedProvider: CloudProvider,
    providerStates: Map<CloudProvider, CloudProviderUiState>,
    onSelectProvider: (CloudProvider) -> Unit,
    onSaveKey: (CloudProvider, String) -> Unit,
    onDeleteKey: (CloudProvider) -> Unit,
    onSaveModel: (CloudProvider, String) -> Unit,
    onSetActive: (CloudProvider) -> Unit,
    onTestConnection: (CloudProvider, String) -> Unit,
    onTestStructured: (CloudProvider, String) -> Unit,
    onCancelTest: (CloudProvider) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "Cloud Providers",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = "Active: ${activeProvider.displayName}. Keys are stored separately via Android Keystore.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // 2x2 provider selector grid (fixed 4 presets; single xAI (Grok) entry).
        val pairs = listOf(
            CloudProvider.GEMINI_AI_STUDIO to CloudProvider.GROQ,
            CloudProvider.NVIDIA_NIM to CloudProvider.GROK_XAI
        )
        pairs.forEach { (left, right) ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(left, right).forEach { provider ->
                    val isSelected = selectedProvider == provider
                    val isActive = activeProvider == provider
                    val hasKey = providerStates[provider]?.hasSavedKey == true
                    val chipText = buildString {
                        append(provider.shortLabel)
                        if (isActive) append(" *")
                        else if (hasKey) append(" (ok)")
                    }
                    if (isSelected) {
                        Button(
                            onClick = { onSelectProvider(provider) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(chipText, fontSize = 12.sp, maxLines = 1)
                        }
                    } else {
                        OutlinedButton(
                            onClick = { onSelectProvider(provider) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(chipText, fontSize = 12.sp, maxLines = 1)
                        }
                    }
                }
            }
        }

        val state = providerStates[selectedProvider]
            ?: CloudProviderUiState(
                provider = selectedProvider,
                modelName = selectedProvider.defaultModelName,
                hasSavedKey = false
            )

        ProviderConfigPanel(
            state = state,
            isActive = activeProvider == selectedProvider,
            onSaveKey = { key -> onSaveKey(selectedProvider, key) },
            onDeleteKey = { onDeleteKey(selectedProvider) },
            onSaveModel = { model -> onSaveModel(selectedProvider, model) },
            onSetActive = { onSetActive(selectedProvider) },
            onTestConnection = { model -> onTestConnection(selectedProvider, model) },
            onTestStructured = { model -> onTestStructured(selectedProvider, model) },
            onCancelTest = { onCancelTest(selectedProvider) }
        )
    }
}

@Composable
private fun ProviderConfigPanel(
    state: CloudProviderUiState,
    isActive: Boolean,
    onSaveKey: (String) -> Unit,
    onDeleteKey: () -> Unit,
    onSaveModel: (String) -> Unit,
    onSetActive: () -> Unit,
    onTestConnection: (String) -> Unit,
    onTestStructured: (String) -> Unit,
    onCancelTest: () -> Unit
) {
    // Key input is NEVER repopulated with the saved secret.
    var apiKeyInput by remember(state.provider) { mutableStateOf("") }
    var revealKey by remember(state.provider) { mutableStateOf(false) }
    var modelInput by remember(state.provider, state.modelName) { mutableStateOf(state.modelName) }
    val clipboard = LocalClipboardManager.current

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = state.provider.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (state.hasSavedKey) "Key saved" else "No key",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (state.hasSavedKey) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            // Fixed verified API root (read-only; prevents redirecting requests to untrusted hosts).
            Text(
                text = "API root: ${state.provider.defaultBaseUrl}",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (state.provider.isUsageBilled) {
                Text(
                    text = "Usage-billed provider: requests may incur charges.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            // API key input (masked by default; never pre-filled with saved secret).
            OutlinedTextField(
                value = apiKeyInput,
                onValueChange = { apiKeyInput = it },
                label = { Text(if (state.hasSavedKey) "Replace API key" else "API key") },
                placeholder = { Text(if (state.hasSavedKey) "Enter new key to replace" else "Paste API key") },
                singleLine = true,
                visualTransformation = if (revealKey) VisualTransformation.None else PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TextButton(
                    onClick = {
                        val pasted = clipboard.getText()?.text?.trim().orEmpty()
                        if (pasted.isNotEmpty()) apiKeyInput = pasted
                    }
                ) { Text("Paste", fontSize = 12.sp) }
                TextButton(onClick = { revealKey = !revealKey }) {
                    Text(if (revealKey) "Hide" else "Reveal", fontSize = 12.sp)
                }
                Spacer(modifier = Modifier.weight(1f))
                if (state.hasSavedKey) {
                    TextButton(onClick = {
                        apiKeyInput = ""
                        onDeleteKey()
                    }) {
                        Text("Delete Key", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                    }
                }
            }

            Button(
                onClick = {
                    val trimmed = apiKeyInput.trim()
                    if (trimmed.isNotEmpty()) {
                        onSaveKey(trimmed)
                        apiKeyInput = ""
                        revealKey = false
                    }
                },
                enabled = apiKeyInput.isNotBlank(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (state.hasSavedKey) "Replace Key" else "Save Key", fontSize = 13.sp)
            }

            // Model identifier (editable, saved independently per provider).
            OutlinedTextField(
                value = modelInput,
                onValueChange = { modelInput = it },
                label = { Text("Model identifier") },
                placeholder = { Text("e.g. ${state.provider.defaultModelName.ifBlank { "provider/model-name" }}") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { onSaveModel(modelInput.trim()) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Save Model", fontSize = 12.sp)
                }
                if (isActive) {
                    Button(
                        onClick = {},
                        enabled = false,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Active Provider", fontSize = 12.sp)
                    }
                } else {
                    Button(
                        onClick = {
                            if (modelInput.isNotBlank()) onSaveModel(modelInput.trim())
                            onSetActive()
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Set Active", fontSize = 12.sp)
                    }
                }
            }

            Text(
                text = "Testing sends a real inference request and may consume quota or incur usage charges.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (state.isTestingConnection || state.isTestingStructured) {
                    Button(
                        onClick = onCancelTest,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Cancel Test", fontSize = 12.sp)
                    }
                } else {
                    OutlinedButton(
                        onClick = { onTestConnection(modelInput.trim()) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Test Connection", fontSize = 12.sp, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { onTestStructured(modelInput.trim()) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Test Action JSON", fontSize = 12.sp, maxLines = 1)
                    }
                }
            }

            Text(
                text = "Connection: ${state.connectionStatus}",
                style = MaterialTheme.typography.bodySmall,
                color = if (state.isConnectionOk) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Structured JSON: ${state.structuredStatus}",
                style = MaterialTheme.typography.bodySmall,
                color = if (state.isStructuredValid) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Physical YouTube: ${state.physicalStatus}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
