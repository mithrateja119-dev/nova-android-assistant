package com.skyagent.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.skyagent.nativeactions.CameraCaptureHelper
import com.skyagent.settings.BrainMode
import com.skyagent.settings.CloudProvider
import com.skyagent.settings.LocalSubMode
import com.skyagent.voice.VoiceSessionSnapshot
import com.skyagent.voice.VoiceSessionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Primary minimalistic single-screen chat interface for Nova (H1 shell).
 *
 * Provides:
 * - Compact header with Local / Cloud toggle and Settings trigger.
 * - Thin inline status banner (Listening, Transcribing, Speaking, honest H1 status).
 * - Scrollable message list with rounded bubbles and subtle source labels.
 * - Voice transcript review / incomplete-candidate inline controls when needed.
 * - Text input, Send, Push-to-Talk Mic, and Stop button when active.
 * - Reusable confirmation dialog shell.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    messages: List<ChatMessage>,
    brainMode: BrainMode,
    localSubMode: LocalSubMode,
    activeCloudProvider: CloudProvider,
    statusBannerText: String?,
    voiceSnapshot: VoiceSessionSnapshot,
    isOperationActive: Boolean,
    confirmationDialog: ConfirmationDialogState?,
    onSelectBrainMode: (BrainMode) -> Unit,
    onSelectLocalSubMode: (LocalSubMode) -> Unit,
    onSendText: (String) -> Unit,
    onMicClick: () -> Unit,
    onStopClick: () -> Unit,
    onOpenSettings: () -> Unit,
    onUseReviewedTranscript: () -> Unit,
    onDiscardReviewedTranscript: () -> Unit,
    onConfirmIncomplete: () -> Unit,
    onRetryIncomplete: () -> Unit,
    onDiscardIncomplete: () -> Unit,
    showDownloadQwenAction: Boolean = false,
    onDownloadQwenClick: () -> Unit = {},
    onNewChatClick: () -> Unit = {}
) {
    var inputText by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()

    val isListening = voiceSnapshot.state == VoiceSessionState.LISTENING
    val isTranscribing = voiceSnapshot.state == VoiceSessionState.TRANSCRIBING ||
        voiceSnapshot.isModelInitializing
    val isSpeaking = voiceSnapshot.isSpeaking || voiceSnapshot.state == VoiceSessionState.RESPONDING
    val showStop = isOperationActive || isListening || isTranscribing || isSpeaking

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    val effectiveBanner = when {
        voiceSnapshot.isModelInitializing -> "Loading speech model…"
        isListening -> "Listening… (${voiceSnapshot.activeSpeechProvider.displayName})"
        voiceSnapshot.state == VoiceSessionState.TRANSCRIBING -> "Transcribing…"
        voiceSnapshot.state == VoiceSessionState.STOPPING -> "Stopping…"
        isSpeaking -> "Speaking…"
        voiceSnapshot.state == VoiceSessionState.ERROR && !voiceSnapshot.errorMessage.isNullOrBlank() ->
            "Voice error: ${voiceSnapshot.errorMessage}"
        !statusBannerText.isNullOrBlank() -> statusBannerText
        else -> null
    }

    val isErrorBanner = voiceSnapshot.state == VoiceSessionState.ERROR &&
        !voiceSnapshot.errorMessage.isNullOrBlank()

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                title = {
                    Column {
                        Text(
                            text = "Nova",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        val subtitle = when {
                            brainMode == BrainMode.CLOUD -> "Cloud · ${activeCloudProvider.shortLabel}"
                            localSubMode == LocalSubMode.CHAT -> "Local · Chat"
                            else -> "Local · Assistant"
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    BrainModePill(
                        selected = brainMode,
                        onSelect = onSelectBrainMode
                    )
                    if (messages.isNotEmpty()) {
                        TextButton(
                            onClick = onNewChatClick,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                        ) {
                            Text("New", fontSize = 12.sp)
                        }
                    }
                    Spacer(modifier = Modifier.width(2.dp))
                    TextButton(
                        onClick = onOpenSettings,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text("Settings", fontSize = 13.sp)
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
        ) {
            if (brainMode == BrainMode.LOCAL) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        LocalSubModePill(
                            selected = localSubMode,
                            onSelect = onSelectLocalSubMode
                        )
                        Text(
                            text = if (localSubMode == LocalSubMode.CHAT) {
                                "Offline Qwen conversation"
                            } else {
                                "Offline Android commands"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            val showDownloadBanner = showDownloadQwenAction &&
                brainMode == BrainMode.LOCAL &&
                localSubMode == LocalSubMode.CHAT

            if (!effectiveBanner.isNullOrBlank()) {
                InlineStatusBanner(
                    text = effectiveBanner,
                    isError = isErrorBanner,
                    isActive = isListening || isTranscribing || isSpeaking || isOperationActive,
                    actionLabel = if (showDownloadBanner) "Download Qwen" else null,
                    onActionClick = onDownloadQwenClick
                )
            } else if (showDownloadBanner) {
                InlineStatusBanner(
                    text = "Model not installed",
                    isError = false,
                    isActive = false,
                    actionLabel = "Download Qwen",
                    onActionClick = onDownloadQwenClick
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))

            if (messages.isEmpty()) {
                EmptyChatState(
                    brainMode = brainMode,
                    localSubMode = localSubMode,
                    activeCloudProvider = activeCloudProvider,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(messages, key = { it.id }) { msg ->
                        ChatBubble(msg)
                    }
                }
            }

            if (voiceSnapshot.state == VoiceSessionState.AWAITING_TRANSCRIPT_CONFIRMATION &&
                voiceSnapshot.pendingReviewTranscript.isNotBlank()
            ) {
                InlineTranscriptActionCard(
                    title = "Review transcript",
                    body = voiceSnapshot.pendingReviewTranscript,
                    primaryLabel = "Use",
                    onPrimary = onUseReviewedTranscript,
                    secondaryLabel = "Discard",
                    onSecondary = onDiscardReviewedTranscript
                )
            }

            if (voiceSnapshot.state == VoiceSessionState.INCOMPLETE_CANDIDATE &&
                voiceSnapshot.isIncompleteCandidate &&
                voiceSnapshot.incompleteTranscript.isNotBlank()
            ) {
                InlineTranscriptActionCard(
                    title = "Incomplete speech",
                    body = voiceSnapshot.incompleteTranscript,
                    primaryLabel = "Use",
                    onPrimary = onConfirmIncomplete,
                    secondaryLabel = "Retry",
                    onSecondary = onRetryIncomplete,
                    tertiaryLabel = "Discard",
                    onTertiary = onDiscardIncomplete
                )
            }

            if (isListening && voiceSnapshot.partialTranscript.isNotBlank()) {
                Text(
                    text = voiceSnapshot.partialTranscript,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                )
            }

            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = inputText,
                        onValueChange = { inputText = it },
                        placeholder = {
                            Text(
                                text = when {
                                    brainMode == BrainMode.CLOUD ->
                                        "Command Nova (Cloud · ${activeCloudProvider.shortLabel})…"
                                    localSubMode == LocalSubMode.CHAT ->
                                        "Message Nova (Local Chat)…"
                                    else ->
                                        "Command Nova (Local Assistant)…"
                                },
                                fontSize = 14.sp
                            )
                        },
                        singleLine = false,
                        maxLines = 3,
                        shape = RoundedCornerShape(24.dp),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                val trimmed = inputText.trim()
                                if (trimmed.isNotEmpty()) {
                                    onSendText(trimmed)
                                    inputText = ""
                                }
                            }
                        ),
                        modifier = Modifier.weight(1f)
                    )

                    if (showStop) {
                        Button(
                            onClick = onStopClick,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ),
                            shape = RoundedCornerShape(20.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text("Stop", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }

                    val trimmedInput = inputText.trim()
                    if (trimmedInput.isNotEmpty()) {
                        Button(
                            onClick = {
                                onSendText(trimmedInput)
                                inputText = ""
                            },
                            shape = RoundedCornerShape(20.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text("Send", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    } else if (!isListening && !isTranscribing && !isSpeaking) {
                        OutlinedButton(
                            onClick = onMicClick,
                            shape = RoundedCornerShape(20.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text("Mic", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    } else if (isListening) {
                        Button(
                            onClick = onMicClick,
                            shape = RoundedCornerShape(20.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Text("Done", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }

    confirmationDialog?.let { dialog ->
        AlertDialog(
            onDismissRequest = dialog.onDismiss,
            title = { Text(dialog.title) },
            text = { Text(dialog.message) },
            confirmButton = {
                TextButton(onClick = dialog.onConfirm) {
                    Text(dialog.confirmLabel)
                }
            },
            dismissButton = {
                TextButton(onClick = dialog.onDismiss) {
                    Text(dialog.dismissLabel)
                }
            }
        )
    }
}

@Composable
private fun BrainModePill(
    selected: BrainMode,
    onSelect: (BrainMode) -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ModeSegment("Local", selected == BrainMode.LOCAL) { onSelect(BrainMode.LOCAL) }
        ModeSegment("Cloud", selected == BrainMode.CLOUD) { onSelect(BrainMode.CLOUD) }
    }
}

@Composable
private fun LocalSubModePill(
    selected: LocalSubMode,
    onSelect: (LocalSubMode) -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ModeSegment("Chat", selected == LocalSubMode.CHAT) { onSelect(LocalSubMode.CHAT) }
        ModeSegment("Assistant", selected == LocalSubMode.ASSISTANT) { onSelect(LocalSubMode.ASSISTANT) }
    }
}

@Composable
private fun ModeSegment(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (isSelected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.surfaceVariant
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (isSelected) MaterialTheme.colorScheme.onPrimary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun InlineStatusBanner(
    text: String,
    isError: Boolean,
    isActive: Boolean,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null
) {
    val bgColor = when {
        isError -> MaterialTheme.colorScheme.error.copy(alpha = 0.12f)
        isActive -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
    }
    val fgColor = when {
        isError -> MaterialTheme.colorScheme.error
        isActive -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bgColor)
            .padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (isActive && !isError) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(fgColor)
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = fgColor,
            fontWeight = if (isActive || isError) FontWeight.Medium else FontWeight.Normal,
            modifier = Modifier.weight(1f)
        )
        if (!actionLabel.isNullOrBlank() && onActionClick != null) {
            TextButton(
                onClick = onActionClick,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text(actionLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun EmptyChatState(
    brainMode: BrainMode,
    localSubMode: LocalSubMode,
    activeCloudProvider: CloudProvider,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier.padding(horizontal = 32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = when {
                    brainMode == BrainMode.CLOUD -> "Cloud · ${activeCloudProvider.shortLabel}"
                    localSubMode == LocalSubMode.CHAT -> "Local · Chat"
                    else -> "Local · Assistant"
                },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = when {
                    brainMode == BrainMode.CLOUD ->
                        "Try: \"Open YouTube and search Python tutorials.\""
                    localSubMode == LocalSubMode.CHAT ->
                        "Ask a question or tap Mic to chat offline with Qwen."
                    else ->
                        "Try: \"Open YouTube\" or \"Open YouTube and search Python tutorials.\""
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ChatBubble(message: ChatMessage) {
    val isUser = message.role == ChatRole.USER
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        Surface(
            color = if (isUser) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(
                topStart = 18.dp,
                topEnd = 18.dp,
                bottomStart = if (isUser) 18.dp else 4.dp,
                bottomEnd = if (isUser) 4.dp else 18.dp
            ),
            modifier = Modifier.widthIn(max = 300.dp)
        ) {
            Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                if (!message.localImagePath.isNullOrBlank()) {
                    var thumbnail by remember(message.localImagePath) { mutableStateOf<ImageBitmap?>(null) }
                    LaunchedEffect(message.localImagePath) {
                        thumbnail = withContext(Dispatchers.IO) {
                            CameraCaptureHelper.decodeThumbnail(message.localImagePath)?.asImageBitmap()
                        }
                    }
                    thumbnail?.let { bmp ->
                        Image(
                            bitmap = bmp,
                            contentDescription = "Captured photo",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 220.dp)
                                .clip(RoundedCornerShape(12.dp))
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                }
                Text(
                    text = message.text,
                    color = if (isUser) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
        val subtitle = when {
            isUser && message.isVoiceInput -> "Voice"
            !isUser && message.sourceLabel != null -> message.sourceLabel.displayText
            else -> null
        }
        if (subtitle != null) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                modifier = Modifier.padding(horizontal = 6.dp)
            )
        }
    }
}

@Composable
private fun InlineTranscriptActionCard(
    title: String,
    body: String,
    primaryLabel: String,
    onPrimary: () -> Unit,
    secondaryLabel: String,
    onSecondary: () -> Unit,
    tertiaryLabel: String? = null,
    onTertiary: (() -> Unit)? = null
) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onPrimary) { Text(primaryLabel) }
                TextButton(onClick = onSecondary) { Text(secondaryLabel) }
                if (tertiaryLabel != null && onTertiary != null) {
                    TextButton(onClick = onTertiary) { Text(tertiaryLabel) }
                }
            }
        }
    }
}
