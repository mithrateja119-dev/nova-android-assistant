package com.skyagent.local

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Minimal debug-only status & lifecycle card for Stage 4 local model management.
 * Does NOT integrate with AgentCoordinator or AgentExecutionLoop yet.
 */
@Composable
fun LocalModelDebugCard(
    status: LocalModelStatus,
    onDownloadOrResume: () -> Unit,
    onCancelDownload: () -> Unit,
    onInitializeEngine: () -> Unit,
    onUnloadEngine: () -> Unit,
    onDeleteModel: () -> Unit,
    onSmokeTest: () -> Unit,
    lastSmokeOutput: String?
) {
    val (containerColor, contentColor) = when (status.state) {
        LocalModelState.MODEL_READY ->
            MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        LocalModelState.MODEL_ERROR ->
            MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        LocalModelState.MODEL_DOWNLOADING,
        LocalModelState.MODEL_INITIALIZING ->
            MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        LocalModelState.MODEL_INSTALLED,
        LocalModelState.MODEL_NOT_INSTALLED ->
            MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor
        )
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "Local Model (Stage 4 Lifecycle)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "${status.artifact.displayName} (~${status.artifact.approxSizeMb} MB, ${status.artifact.license})",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = "State: ${status.state.name}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium
            )
            if (status.state == LocalModelState.MODEL_DOWNLOADING ||
                (status.downloadedBytes > 0L && status.state == LocalModelState.MODEL_NOT_INSTALLED)
            ) {
                LinearProgressIndicator(
                    progress = { (status.progressPercent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = "${status.downloadedBytes / (1024L * 1024L)} / ${status.totalBytes / (1024L * 1024L)} MB (${status.progressPercent}%)",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (status.message.isNotBlank()) {
                Text(
                    text = status.message,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.sp
                )
            }
            if (!status.lastErrorCode.isNullOrBlank()) {
                Text(
                    text = "Error code: ${status.lastErrorCode}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    fontFamily = FontFamily.Monospace
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (status.state) {
                    LocalModelState.MODEL_NOT_INSTALLED,
                    LocalModelState.MODEL_ERROR -> {
                        Button(onClick = onDownloadOrResume, modifier = Modifier.weight(1f)) {
                            Text(if (status.downloadedBytes > 0L) "Resume DL" else "Download")
                        }
                    }
                    LocalModelState.MODEL_DOWNLOADING -> {
                        Button(
                            onClick = onCancelDownload,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Cancel DL")
                        }
                    }
                    LocalModelState.MODEL_INSTALLED -> {
                        Button(onClick = onInitializeEngine, modifier = Modifier.weight(1f)) {
                            Text("Load Engine")
                        }
                    }
                    LocalModelState.MODEL_INITIALIZING -> {
                        Button(onClick = {}, enabled = false, modifier = Modifier.weight(1f)) {
                            Text("Loading...")
                        }
                    }
                    LocalModelState.MODEL_READY -> {
                        Button(
                            onClick = onSmokeTest,
                            enabled = !status.isGenerating,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (status.isGenerating) "Running..." else "Smoke Test")
                        }
                        OutlinedButton(onClick = onUnloadEngine, modifier = Modifier.weight(1f)) {
                            Text("Unload")
                        }
                    }
                }
                if (status.state == LocalModelState.MODEL_INSTALLED ||
                    status.state == LocalModelState.MODEL_ERROR
                ) {
                    OutlinedButton(onClick = onDeleteModel) {
                        Text("Delete")
                    }
                }
            }

            if (!lastSmokeOutput.isNullOrBlank()) {
                Text(
                    text = lastSmokeOutput,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
            }
        }
    }
}
