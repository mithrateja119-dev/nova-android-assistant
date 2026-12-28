package com.skyagent.agent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.skyagent.settings.BrainMode
import com.skyagent.settings.CloudLlmConfig
import com.skyagent.settings.CloudProvider
import com.skyagent.voice.SpeechInputMode

/**
 * Minimal provider-configuration and live-loop control card inside the debug Voice Test tab.
 * Speech provider and planning brain are strictly independent and persisted explicitly.
 */
@Composable
fun ProviderSettingsCard(
    speechMode: SpeechInputMode,
    activeSpeechProvider: SpeechInputMode,
    brainMode: BrainMode,
    cloudConfig: CloudLlmConfig,
    hasApiKey: Boolean,
    connectionTestStatus: String?,
    isTestingConnection: Boolean,
    isVoiceActive: Boolean,
    loopSnapshot: ExecutionLoopSnapshot,
    canRunLiveLoop: Boolean,
    onSelectSpeechMode: (SpeechInputMode) -> Unit,
    onSelectBrainMode: (BrainMode) -> Unit,
    onSelectCloudProvider: (CloudProvider) -> Unit,
    onSaveCloudSettings: (provider: CloudProvider, endpointUrl: String, modelName: String, apiKeyInput: String) -> Unit,
    onClearApiKey: (CloudProvider) -> Unit,
    onTestCloudConnection: () -> Unit,
    onRunLiveLoop: () -> Unit,
    onCancelLiveLoop: () -> Unit
) {
    var endpointInput by remember(cloudConfig.provider, cloudConfig.endpointUrl) {
        mutableStateOf(cloudConfig.endpointUrl)
    }
    var modelInput by remember(cloudConfig.provider, cloudConfig.modelName) {
        mutableStateOf(cloudConfig.modelName)
    }
    var apiKeyInput by remember(cloudConfig.provider) { mutableStateOf("") }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Chunk 4 — Provider Settings",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )

            Text(
                text = "Speech Mode: ${speechMode.displayName}",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "Active Provider: ${activeSpeechProvider.displayName}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SpeechInputMode.entries.forEach { mode ->
                    val selected = mode == speechMode
                    val label = when (mode) {
                        SpeechInputMode.AUTO_CONNECTIVITY -> "Auto"
                        SpeechInputMode.ANDROID_SPEECH_RECOGNIZER -> "Android"
                        SpeechInputMode.MOONSHINE_OFFLINE -> "Moonshine"
                    }
                    if (selected) {
                        Button(
                            onClick = { onSelectSpeechMode(mode) },
                            enabled = !isVoiceActive,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(label, fontSize = 11.sp)
                        }
                    } else {
                        OutlinedButton(
                            onClick = { onSelectSpeechMode(mode) },
                            enabled = !isVoiceActive,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(label, fontSize = 11.sp)
                        }
                    }
                }
            }
            if (activeSpeechProvider == SpeechInputMode.ANDROID_SPEECH_RECOGNIZER) {
                Text(
                    text = "Android SpeechRecognizer (en-IN) may use network-based processing depending on the system service.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF8A5300)
                )
            }

            Text(
                text = "Planning Brain: ${brainMode.displayName}",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                BrainMode.entries.forEach { mode ->
                    val selected = mode == brainMode
                    val label = if (mode == BrainMode.LOCAL) "Local" else "Cloud LLM"
                    if (selected) {
                        Button(
                            onClick = { onSelectBrainMode(mode) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(label, fontSize = 12.sp)
                        }
                    } else {
                        OutlinedButton(
                            onClick = { onSelectBrainMode(mode) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(label, fontSize = 12.sp)
                        }
                    }
                }
            }

            if (brainMode == BrainMode.CLOUD) {
                Text(
                    text = "Cloud Provider: ${cloudConfig.provider.displayName}",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Medium
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CloudProvider.entries.chunked(2).forEach { rowProviders ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            rowProviders.forEach { provider ->
                                val selected = provider == cloudConfig.provider
                                val label = when (provider) {
                                    CloudProvider.GEMINI_AI_STUDIO -> "Gemini AI Studio"
                                    CloudProvider.GROQ -> "Groq"
                                    CloudProvider.NVIDIA_NIM -> "NVIDIA NIM"
                                    CloudProvider.GROK_XAI -> "xAI Grok"
                                }
                                if (selected) {
                                    Button(
                                        onClick = { onSelectCloudProvider(provider) },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(label, fontSize = 11.sp)
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { onSelectCloudProvider(provider) },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(label, fontSize = 11.sp)
                                    }
                                }
                            }
                        }
                    }
                }
                if (cloudConfig.provider.isUsageBilled) {
                    Text(
                        text = "Usage-billed provider: API requests consume paid xAI credits (no free API tier assumed).",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF8A5300)
                    )
                }
                OutlinedTextField(
                    value = endpointInput,
                    onValueChange = { endpointInput = it },
                    label = { Text("Base / Endpoint URL (HTTPS)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = modelInput,
                    onValueChange = { modelInput = it },
                    label = { Text("Model Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = { apiKeyInput = it },
                    label = {
                        Text(
                            if (hasApiKey) "${cloudConfig.provider.displayName} Key (encrypted — enter to replace)"
                            else "${cloudConfig.provider.displayName} API Key"
                        )
                    },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Button(
                        onClick = {
                            onSaveCloudSettings(cloudConfig.provider, endpointInput, modelInput, apiKeyInput)
                            apiKeyInput = ""
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Save", fontSize = 11.sp)
                    }
                    OutlinedButton(
                        onClick = onTestCloudConnection,
                        enabled = !isTestingConnection,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (isTestingConnection) "Testing..." else "Test", fontSize = 11.sp)
                    }
                    if (hasApiKey) {
                        OutlinedButton(
                            onClick = { onClearApiKey(cloudConfig.provider) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Clear Key", fontSize = 11.sp)
                        }
                    }
                }
                if (!connectionTestStatus.isNullOrBlank()) {
                    Text(
                        text = connectionTestStatus,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = if (connectionTestStatus.startsWith("OK")) {
                            Color(0xFF137333)
                        } else {
                            Color(0xFFC5221F)
                        }
                    )
                }
            }

            Text(
                text = "Live Loop: ${loopSnapshot.stateLabel} (${loopSnapshot.actionsExecuted}/${loopSnapshot.maxActions})",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium
            )
            if (loopSnapshot.originalTranscript.isNotBlank()) {
                Text(
                    text = "Original: ${loopSnapshot.originalTranscript}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (!loopSnapshot.interpretedRequest.isNullOrBlank()) {
                Text(
                    text = "Interpreted (advisory): ${loopSnapshot.interpretedRequest}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (loopSnapshot.statusMessage.isNotBlank()) {
                Text(
                    text = loopSnapshot.statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (loopSnapshot.stateLabel == "FAILED" || loopSnapshot.stateLabel == "REJECTED") {
                        Color(0xFFC5221F)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            loopSnapshot.steps.forEach { step ->
                Text(
                    text = "${step.stepNumber}. ${step.actionName} [${if (step.succeeded) "OK" else "FAIL"}]: ${step.detail}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onRunLiveLoop,
                    enabled = canRunLiveLoop && !loopSnapshot.isRunning,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Execute Next-Action Loop", fontSize = 12.sp)
                }
                Button(
                    onClick = onCancelLiveLoop,
                    enabled = loopSnapshot.isRunning,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC5221F)),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Stop", fontSize = 12.sp)
                }
            }
        }
    }
}
