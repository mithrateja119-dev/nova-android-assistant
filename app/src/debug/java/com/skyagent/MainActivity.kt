package com.skyagent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.skyagent.accessibility.AccessibilityCommandBus
import com.skyagent.accessibility.AccessibilityScriptRunner
import com.skyagent.accessibility.AppResolver
import com.skyagent.accessibility.ScreenState
import com.skyagent.agent.ActionDispatcher
import com.skyagent.agent.ActionParser
import com.skyagent.agent.ActionPlanner
import com.skyagent.agent.ActionResult
import com.skyagent.agent.AgentAction
import com.skyagent.agent.AgentCoordinator
import com.skyagent.agent.AgentExecutionLoop
import com.skyagent.agent.AgentPlanPreview
import com.skyagent.agent.AgentPlanPreviewCard
import com.skyagent.agent.AgentSession
import com.skyagent.agent.AppResolverAllowedAppCatalog
import com.skyagent.agent.CloudNextActionBackend
import com.skyagent.agent.DeterministicNextActionBackend
import com.skyagent.agent.DeterministicPlanningBackend
import com.skyagent.agent.ExecutionLoopSnapshot
import com.skyagent.agent.IntentRouter
import com.skyagent.agent.NextActionBackend
import com.skyagent.agent.OpenAiCompatibleChatClient
import com.skyagent.agent.OpenAiCompatiblePlanningBackend
import com.skyagent.agent.PlanningBackend
import com.skyagent.agent.PlanningRequest
import com.skyagent.agent.ProviderSettingsCard
import com.skyagent.agent.RawPlanResponse
import com.skyagent.agent.SafetyGate
import com.skyagent.agent.ScreenObserver
import com.skyagent.agent.TranscriptSource
import com.skyagent.local.HybridLocalNextActionBackend
import com.skyagent.local.HybridLocalPlanningBackend
import com.skyagent.local.LiteRtNextActionBackend
import com.skyagent.local.LiteRtPocRunner
import com.skyagent.local.LocalChatBackend
import com.skyagent.local.LocalChatResult
import com.skyagent.local.LocalGenerationResult
import com.skyagent.local.LocalModelDebugCard
import com.skyagent.local.LocalModelManager
import com.skyagent.local.LocalModelManagerGateway
import com.skyagent.local.LocalModelRuntimeHost
import com.skyagent.local.LocalModelState
import com.skyagent.local.LocalModelStatus
import com.skyagent.nativeactions.CameraCaptureHelper
import com.skyagent.nativeactions.CameraCaptureOutcome
import com.skyagent.nativeactions.ChromeLaunchResult
import com.skyagent.nativeactions.ChromeUrlLauncher
import com.skyagent.nativeactions.NativeCommandResult
import com.skyagent.nativeactions.NativeCommandRouter
import com.skyagent.nativeactions.PhoneRecentsHelper
import com.skyagent.nativeactions.PhoneRecentsOutcome
import com.skyagent.ui.ChatMessage
import com.skyagent.ui.ChatRole
import com.skyagent.ui.ChatScreen
import com.skyagent.ui.ChatSourceLabel
import com.skyagent.ui.CloudProviderUiState
import com.skyagent.ui.ConfirmationDialogState
import com.skyagent.ui.NovaSettingsSheet
import com.skyagent.ui.NovaTheme
import com.skyagent.settings.AndroidAssistantPreferencesStore
import com.skyagent.settings.BrainMode
import com.skyagent.settings.CloudLlmConfig
import com.skyagent.settings.CloudProvider
import com.skyagent.settings.KeystoreCredentialStore
import com.skyagent.settings.LocalSubMode
import com.skyagent.voice.AndroidConnectivityChecker
import com.skyagent.voice.AndroidSpeechRecognizer
import com.skyagent.voice.AndroidSpeechSynthesizer
import com.skyagent.voice.MicPermissionState
import com.skyagent.voice.MoonshineModelTier
import com.skyagent.voice.MoonshineRecognizer
import com.skyagent.voice.SelectableVoiceRecognizer
import com.skyagent.voice.SpeechInputMode
import com.skyagent.voice.TtsStatus
import com.skyagent.voice.VoiceSessionManager
import com.skyagent.voice.VoiceSessionSnapshot
import com.skyagent.voice.VoiceSessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Debug-only MainActivity acting as the Chunk 1 deterministic accessibility test harness.
 * Replaced by the full application UI in Chunk 5 (while debug test tools stay isolated in src/debug).
 */
class MainActivity : ComponentActivity() {

    private val scriptRunner = AccessibilityScriptRunner(AccessibilityCommandBus)
    private var activeJob: Job? = null
    private var activeH1Job: Job? = null
    private var activeCloudJob: Job? = null
    private var activeLocalJob: Job? = null
    private var activeLocalAssistantJob: Job? = null
    private var activePhoneJob: Job? = null
    private val activeProviderTestJobs = mutableMapOf<CloudProvider, Job>()
    private var chatMessageCounter: Int = 0
    @Volatile
    private var cloudTurnGeneration: Long = 0L
    @Volatile
    private var localTurnGeneration: Long = 0L
    @Volatile
    private var localAssistantTurnGeneration: Long = 0L
    @Volatile
    private var phoneTurnGeneration: Long = 0L
    private var pendingCameraPhotoPath: String? = null
    private var pendingCameraVoiceTurn: Boolean = false
    private val chatMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    private val chatStatusBanner = MutableStateFlow<String?>(null)
    private val isCloudOperationActive = MutableStateFlow(false)
    private val isLocalOperationActive = MutableStateFlow(false)
    private val isLocalAssistantOperationActive = MutableStateFlow(false)
    private val isPhoneOperationActive = MutableStateFlow(false)
    private val providerStatesFlow = MutableStateFlow<Map<CloudProvider, CloudProviderUiState>>(emptyMap())
    @Volatile
    private var isDebugHarnessVisible: Boolean = false

    private val voiceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val agentScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var preferencesStore: AndroidAssistantPreferencesStore
    private lateinit var credentialStore: KeystoreCredentialStore
    private lateinit var moonshineRecognizer: MoonshineRecognizer
    private lateinit var androidSpeechRecognizer: AndroidSpeechRecognizer
    private lateinit var selectableRecognizer: SelectableVoiceRecognizer
    private lateinit var speechSynthesizer: AndroidSpeechSynthesizer
    private lateinit var voiceSessionManager: VoiceSessionManager
    private lateinit var agentCoordinator: AgentCoordinator
    private lateinit var executionLoop: AgentExecutionLoop
    private lateinit var localExecutionLoop: AgentExecutionLoop
    private lateinit var cloudExecutionLoop: AgentExecutionLoop
    private lateinit var intentRouter: IntentRouter
    private lateinit var cloudChatClient: OpenAiCompatibleChatClient
    private lateinit var deterministicPlanningBackend: DeterministicPlanningBackend
    private lateinit var cloudPlanningBackend: OpenAiCompatiblePlanningBackend
    private lateinit var deterministicNextActionBackend: DeterministicNextActionBackend
    private lateinit var hybridLocalPlanningBackend: HybridLocalPlanningBackend
    private lateinit var hybridLocalNextActionBackend: HybridLocalNextActionBackend
    private lateinit var cloudNextActionBackend: CloudNextActionBackend
    private lateinit var localChatBackend: LocalChatBackend
    private lateinit var localModelManager: LocalModelManager
    @Volatile
    private var isActivityForeground: Boolean = false
    @Volatile
    private var selectedBrainMode: BrainMode = BrainMode.LOCAL
    @Volatile
    private var selectedLocalSubMode: LocalSubMode = LocalSubMode.CHAT
    @Volatile
    private var currentCloudConfig: CloudLlmConfig = CloudLlmConfig()
    private var hasRequestedMicPermissionOnce = false

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val newState = when {
            granted -> MicPermissionState.GRANTED
            !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) ->
                MicPermissionState.PERMANENTLY_DENIED
            else -> MicPermissionState.DENIED
        }
        voiceSessionManager.updatePermissionState(newState)
    }

    private val cameraCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val path = pendingCameraPhotoPath
        val wasVoice = pendingCameraVoiceTurn
        pendingCameraPhotoPath = null
        pendingCameraVoiceTurn = false
        chatStatusBanner.value = "Saving photograph..."
        when (val outcome = CameraCaptureHelper.validateCaptureResult(result.resultCode, path)) {
            is CameraCaptureOutcome.Captured -> {
                AccessibilityCommandBus.log("Native photo captured: ${outcome.file.name} (${outcome.file.length()} bytes).")
                chatStatusBanner.value = "Photo captured successfully."
                appendChatMessage(
                    role = ChatRole.ASSISTANT,
                    text = outcome.message,
                    sourceLabel = ChatSourceLabel.NATIVE,
                    localImagePath = outcome.file.absolutePath
                )
                speakConciseIfVoiceTurn(wasVoice, outcome.message)
            }
            is CameraCaptureOutcome.Cancelled -> {
                AccessibilityCommandBus.log("Native photo capture cancelled.")
                chatStatusBanner.value = outcome.message
                appendChatMessage(
                    role = ChatRole.ASSISTANT,
                    text = outcome.message,
                    sourceLabel = ChatSourceLabel.NATIVE
                )
            }
            is CameraCaptureOutcome.Failure -> {
                AccessibilityCommandBus.logWarn("Native photo capture failed: ${outcome.message}")
                chatStatusBanner.value = "Unable to save photograph."
                appendChatMessage(
                    role = ChatRole.ASSISTANT,
                    text = outcome.message,
                    sourceLabel = ChatSourceLabel.NATIVE
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("nova_pending_camera_path", pendingCameraPhotoPath)
        outState.putBoolean("nova_pending_camera_voice", pendingCameraVoiceTurn)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingCameraPhotoPath = savedInstanceState?.getString("nova_pending_camera_path")
        pendingCameraVoiceTurn = savedInstanceState?.getBoolean("nova_pending_camera_voice", false) ?: false

        preferencesStore = AndroidAssistantPreferencesStore(applicationContext)
        credentialStore = KeystoreCredentialStore(applicationContext)
        val initialPrefs = preferencesStore.load()
        selectedBrainMode = initialPrefs.brainMode
        selectedLocalSubMode = initialPrefs.localSubMode
        currentCloudConfig = initialPrefs.cloudConfig
        refreshProviderStates()

        moonshineRecognizer = MoonshineRecognizer(applicationContext)
        androidSpeechRecognizer = AndroidSpeechRecognizer(applicationContext)
        selectableRecognizer = SelectableVoiceRecognizer(
            moonshineRecognizer = moonshineRecognizer,
            androidRecognizer = androidSpeechRecognizer,
            connectivityChecker = AndroidConnectivityChecker(applicationContext),
            initialMode = initialPrefs.speechInputMode
        )
        speechSynthesizer = AndroidSpeechSynthesizer(applicationContext)

        val appResolver = AppResolver(applicationContext)
        val allowedAppCatalog = AppResolverAllowedAppCatalog(appResolver)
        intentRouter = IntentRouter { alias ->
            when (alias) {
                "youtube", "you tube", "yt" -> AppResolver.TARGET_YOUTUBE
                else -> null
            }
        }
        cloudChatClient = OpenAiCompatibleChatClient(
            configProvider = { currentCloudConfig },
            credentialStore = credentialStore
        )
        localModelManager = LocalModelRuntimeHost.getManager(applicationContext)
        val agentSession = AgentSession()
        deterministicPlanningBackend = DeterministicPlanningBackend()
        cloudPlanningBackend = OpenAiCompatiblePlanningBackend(cloudChatClient)
        val localModelGateway = LocalModelManagerGateway(localModelManager)
        deterministicNextActionBackend = DeterministicNextActionBackend(
            intentRouter = intentRouter,
            sessionContextAppProvider = {
                AccessibilityCommandBus.observedExternalApp.value?.packageName
            },
            diagnosticLogger = { msg -> AccessibilityCommandBus.log(msg) }
        )
        val liteRtNextActionBackend = LiteRtNextActionBackend(
            gateway = localModelGateway,
            observedForegroundProvider = {
                AccessibilityCommandBus.observedExternalApp.value?.packageName
            },
            isAppAuthorized = { appId -> allowedAppCatalog.isAllowed(appId) },
            conversationContextProvider = {
                agentSession.snapshot.value.history.takeLast(4).map { "${it.role.name}: ${it.text}" }
            },
            isAppForegroundProvider = { isActivityForeground },
            diagnosticLogger = { msg -> AccessibilityCommandBus.log(msg) }
        )
        hybridLocalPlanningBackend = HybridLocalPlanningBackend(
            deterministicBackend = deterministicPlanningBackend,
            localModelGateway = localModelGateway,
            isAppAuthorized = { appId -> allowedAppCatalog.isAllowed(appId) },
            diagnosticLogger = { msg -> AccessibilityCommandBus.log(msg) }
        )
        hybridLocalNextActionBackend = HybridLocalNextActionBackend(
            intentRouter = intentRouter,
            deterministicBackend = deterministicNextActionBackend,
            liteRtBackend = liteRtNextActionBackend,
            sessionContextAppProvider = {
                AccessibilityCommandBus.observedExternalApp.value?.packageName
            },
            isAppAuthorized = { appId -> allowedAppCatalog.isAllowed(appId) },
            diagnosticLogger = { msg -> AccessibilityCommandBus.log(msg) }
        )
        cloudNextActionBackend = CloudNextActionBackend(cloudChatClient)
        localChatBackend = LocalChatBackend(
            gateway = localModelGateway,
            isAppForegroundProvider = { isActivityForeground },
            diagnosticLogger = { msg -> AccessibilityCommandBus.log(msg) }
        )

        val modeRoutedPlanningBackend = object : PlanningBackend {
            override val backendId: String
                get() = when (selectedBrainMode) {
                    BrainMode.LOCAL -> hybridLocalPlanningBackend.backendId
                    BrainMode.CLOUD -> cloudPlanningBackend.backendId
                }

            override suspend fun plan(request: PlanningRequest): RawPlanResponse =
                when (selectedBrainMode) {
                    BrainMode.LOCAL -> hybridLocalPlanningBackend.plan(request)
                    BrainMode.CLOUD -> cloudPlanningBackend.plan(request)
                }
        }

        agentCoordinator = AgentCoordinator(
            session = agentSession,
            intentRouter = intentRouter,
            actionPlanner = ActionPlanner(
                backend = modeRoutedPlanningBackend,
                delegateUnsupportedToBackend = { selectedBrainMode == BrainMode.LOCAL }
            ),
            actionParser = ActionParser(),
            safetyGate = SafetyGate(allowedAppCatalog),
            observedAppContextProvider = { AccessibilityCommandBus.observedExternalApp.value },
            foregroundPackageProvider = { AccessibilityCommandBus.activePackage.value },
            diagnosticLogger = { msg -> AccessibilityCommandBus.log(msg) }
        )
        val sharedObserver = object : ScreenObserver {
            override suspend fun captureSnapshot(): ScreenState? =
                AccessibilityCommandBus.captureSnapshot()
        }
        val sharedDispatcher = object : ActionDispatcher {
            override suspend fun execute(action: AgentAction): ActionResult =
                AccessibilityCommandBus.executeAction(action)
        }
        executionLoop = AgentExecutionLoop(
            screenObserver = sharedObserver,
            actionDispatcher = sharedDispatcher,
            allowedAppCatalog = allowedAppCatalog
        )
        localExecutionLoop = AgentExecutionLoop(
            screenObserver = sharedObserver,
            actionDispatcher = sharedDispatcher,
            allowedAppCatalog = allowedAppCatalog,
            maxStateChangingActions = com.skyagent.agent.SafetyPolicy.MAX_STATE_CHANGING_ACTIONS,
            maxRepeatedActions = AgentExecutionLoop.DEFAULT_MAX_REPEATED_ACTIONS,
            maxNoProgressSteps = AgentExecutionLoop.DEFAULT_MAX_NO_PROGRESS_STEPS,
            overallTimeoutMs = AgentExecutionLoop.DEFAULT_LOCAL_OVERALL_TIMEOUT_MS,
            postActionSettleMs = 600L,
            onStatusUpdate = { msg ->
                if (isLocalAssistantOperationActive.value) {
                    chatStatusBanner.value = msg
                }
            }
        )
        cloudExecutionLoop = AgentExecutionLoop(
            screenObserver = sharedObserver,
            actionDispatcher = sharedDispatcher,
            allowedAppCatalog = allowedAppCatalog,
            maxStateChangingActions = com.skyagent.agent.SafetyPolicy.CLOUD_MAX_STATE_CHANGING_ACTIONS,
            maxRepeatedActions = AgentExecutionLoop.DEFAULT_MAX_REPEATED_ACTIONS,
            maxNoProgressSteps = AgentExecutionLoop.DEFAULT_MAX_NO_PROGRESS_STEPS,
            overallTimeoutMs = AgentExecutionLoop.DEFAULT_CLOUD_OVERALL_TIMEOUT_MS,
            maxStaleSnapshotRecoveries = AgentExecutionLoop.DEFAULT_MAX_STALE_RECOVERIES,
            postActionSettleMs = AgentExecutionLoop.DEFAULT_CLOUD_SETTLE_MS,
            onStatusUpdate = { msg ->
                if (isCloudOperationActive.value) {
                    chatStatusBanner.value = msg
                }
            }
        )
        voiceSessionManager = VoiceSessionManager(
            recognizer = selectableRecognizer,
            scope = voiceScope,
            workerDispatcher = Dispatchers.IO,
            speechSynthesizer = speechSynthesizer,
            autoSpeakConfirmation = true,
            transcriptListener = { transcript, tier ->
                AccessibilityCommandBus.log(
                    "Voice transcript ready (${selectableRecognizer.activeSessionProvider.name}, ${tier.displayName}, len=${transcript.length})."
                )
                if (isDebugHarnessVisible) {
                    agentScope.launch {
                        agentCoordinator.submitAcceptedTranscript(
                            transcript = transcript,
                            source = TranscriptSource.VOICE_ACCEPTED
                        )
                    }
                } else {
                    submitChatMessage(transcript, isVoice = true)
                }
            }
        )
        voiceSessionManager.updateSpeechInputMode(
            mode = initialPrefs.speechInputMode,
            activeProvider = selectableRecognizer.peekResolvedProvider()
        )
        refreshMicPermissionState()
        handlePocIntent(intent)

        setContent {
            NovaTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val scope = rememberCoroutineScope()
                    val status by AccessibilityCommandBus.status.collectAsState()
                    val voiceSnapshot by voiceSessionManager.snapshot.collectAsState()
                    val agentPreview by agentCoordinator.preview.collectAsState()
                    val loopSnapshot by executionLoop.snapshot.collectAsState()
                    val localModelStatus by localModelManager.status.collectAsState()
                    val messagesUi by chatMessages.collectAsState()
                    val statusBannerUi by chatStatusBanner.collectAsState()
                    val cloudActiveUi by isCloudOperationActive.collectAsState()
                    val localActiveUi by isLocalOperationActive.collectAsState()
                    val localAssistantActiveUi by isLocalAssistantOperationActive.collectAsState()
                    val phoneActiveUi by isPhoneOperationActive.collectAsState()
                    val providerStatesUi by providerStatesFlow.collectAsState()
                    var localSmokeOutput by remember { mutableStateOf<String?>(null) }
                    var brainModeUi by remember { mutableStateOf(selectedBrainMode) }
                    var localSubModeUi by remember { mutableStateOf(selectedLocalSubMode) }
                    var cloudConfigUi by remember { mutableStateOf(currentCloudConfig) }
                    var hasApiKeyUi by remember {
                        mutableStateOf(credentialStore.hasApiKeyForProvider(currentCloudConfig.provider.name))
                    }
                    var connectionTestStatus by remember { mutableStateOf<String?>(null) }
                    var isTestingConnection by remember { mutableStateOf(false) }
                    val context = LocalContext.current
                    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
                    var showDebugHarness by rememberSaveable { mutableStateOf(false) }
                    var showSettingsSheet by remember { mutableStateOf(false) }
                    var confirmationDialog by remember { mutableStateOf<ConfirmationDialogState?>(null) }

                    LaunchedEffect(showDebugHarness) {
                        isDebugHarnessVisible = showDebugHarness
                    }

                    if (!showDebugHarness) {
                        val effectiveBannerForChat = when {
                            brainModeUi == BrainMode.LOCAL &&
                                localSubModeUi == LocalSubMode.CHAT &&
                                localModelStatus.state == LocalModelState.MODEL_DOWNLOADING ->
                                "Downloading Qwen (${localModelStatus.progressPercent}%)…"
                            brainModeUi == BrainMode.LOCAL &&
                                localSubModeUi == LocalSubMode.CHAT &&
                                localModelStatus.state == LocalModelState.MODEL_INITIALIZING ->
                                LocalChatBackend.STATUS_LOADING
                            else -> statusBannerUi
                        }
                        ChatScreen(
                            messages = messagesUi,
                            brainMode = brainModeUi,
                            localSubMode = localSubModeUi,
                            activeCloudProvider = cloudConfigUi.provider,
                            statusBannerText = effectiveBannerForChat,
                            voiceSnapshot = voiceSnapshot,
                            isOperationActive = cloudActiveUi || localActiveUi || localAssistantActiveUi || phoneActiveUi,
                            confirmationDialog = confirmationDialog,
                            onSelectBrainMode = { mode ->
                                selectedBrainMode = mode
                                brainModeUi = mode
                                preferencesStore.saveBrainMode(mode)
                                chatStatusBanner.value = when {
                                    mode == BrainMode.CLOUD ->
                                        "Cloud · ${currentCloudConfig.provider.shortLabel} selected."
                                    selectedLocalSubMode == LocalSubMode.ASSISTANT ->
                                        "Local · Assistant selected."
                                    else -> when (localModelManager.status.value.state) {
                                        LocalModelState.MODEL_READY -> LocalChatBackend.STATUS_READY
                                        LocalModelState.MODEL_NOT_INSTALLED -> LocalChatBackend.STATUS_NOT_INSTALLED
                                        LocalModelState.MODEL_DOWNLOADING -> LocalChatBackend.STATUS_DOWNLOADING
                                        LocalModelState.MODEL_INITIALIZING -> LocalChatBackend.STATUS_LOADING
                                        LocalModelState.MODEL_INSTALLED -> "Local · Chat selected."
                                        LocalModelState.MODEL_ERROR -> LocalChatBackend.STATUS_ERROR
                                    }
                                }
                            },
                            onSelectLocalSubMode = { subMode ->
                                selectedLocalSubMode = subMode
                                localSubModeUi = subMode
                                preferencesStore.saveLocalSubMode(subMode)
                                chatStatusBanner.value = if (subMode == LocalSubMode.CHAT) {
                                    when (localModelManager.status.value.state) {
                                        LocalModelState.MODEL_READY -> LocalChatBackend.STATUS_READY
                                        LocalModelState.MODEL_NOT_INSTALLED -> LocalChatBackend.STATUS_NOT_INSTALLED
                                        else -> "Local · Chat selected."
                                    }
                                } else {
                                    "Local · Assistant selected."
                                }
                            },
                            onSendText = { text -> submitChatMessage(text, isVoice = false) },
                            onMicClick = {
                                if (voiceSnapshot.state == VoiceSessionState.LISTENING) {
                                    voiceSessionManager.stopAndTranscribe()
                                } else {
                                    refreshMicPermissionState()
                                    voiceSessionManager.updateSpeechInputMode(
                                        mode = selectableRecognizer.selectedMode,
                                        activeProvider = selectableRecognizer.peekResolvedProvider()
                                    )
                                    if (voiceSessionManager.snapshot.value.permissionState == MicPermissionState.GRANTED) {
                                        chatStatusBanner.value = null
                                        voiceSessionManager.startPushToTalk()
                                    } else {
                                        hasRequestedMicPermissionOnce = true
                                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                }
                            },
                            onStopClick = { stopActiveOperations() },
                            onOpenSettings = { showSettingsSheet = true },
                            onUseReviewedTranscript = { voiceSessionManager.useReviewedTranscript() },
                            onDiscardReviewedTranscript = { voiceSessionManager.discardReviewedTranscript() },
                            onConfirmIncomplete = { voiceSessionManager.confirmIncompleteCandidate() },
                            onRetryIncomplete = {
                                refreshMicPermissionState()
                                if (voiceSessionManager.snapshot.value.permissionState == MicPermissionState.GRANTED) {
                                    voiceSessionManager.retryFromIncomplete()
                                } else {
                                    hasRequestedMicPermissionOnce = true
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            },
                            onDiscardIncomplete = { voiceSessionManager.discardIncompleteCandidate() },
                            showDownloadQwenAction = localModelStatus.state == LocalModelState.MODEL_NOT_INSTALLED,
                            onDownloadQwenClick = {
                                chatStatusBanner.value = LocalChatBackend.STATUS_DOWNLOADING
                                agentScope.launch { localModelManager.downloadModel() }
                            },
                            onNewChatClick = {
                                localTurnGeneration++
                                localAssistantTurnGeneration++
                                localChatBackend.cancel()
                                localExecutionLoop.cancel()
                                activeLocalJob?.cancel()
                                activeLocalJob = null
                                activeLocalAssistantJob?.cancel()
                                activeLocalAssistantJob = null
                                isLocalOperationActive.value = false
                                isLocalAssistantOperationActive.value = false
                                localChatBackend.clearHistory()
                                chatMessages.value = emptyList()
                                chatStatusBanner.value = null
                            }
                        )

                        if (showSettingsSheet) {
                            NovaSettingsSheet(
                                speechMode = voiceSnapshot.speechInputMode,
                                activeSpeechProvider = voiceSnapshot.activeSpeechProvider,
                                autoSpeakEnabled = voiceSnapshot.autoSpeakConfirmation,
                                isVoiceActive = voiceSnapshot.isModelInitializing ||
                                    voiceSnapshot.state == VoiceSessionState.LISTENING ||
                                    voiceSnapshot.state == VoiceSessionState.TRANSCRIBING,
                                activeCloudProvider = cloudConfigUi.provider,
                                providerStates = providerStatesUi,
                                onSaveProviderKey = { provider, key ->
                                    val saved = credentialStore.saveApiKeyForProvider(provider.name, key)
                                    if (saved.isSuccess) {
                                        AccessibilityCommandBus.log("${provider.displayName} API key saved (Keystore).")
                                        updateProviderState(provider) {
                                            it.copy(
                                                hasSavedKey = true,
                                                connectionStatus = "Key saved · Not tested",
                                                isConnectionOk = false
                                            )
                                        }
                                        if (provider == currentCloudConfig.provider) {
                                            hasApiKeyUi = true
                                        }
                                    } else {
                                        AccessibilityCommandBus.logError("Failed to save ${provider.displayName} key securely.")
                                        updateProviderState(provider) {
                                            it.copy(connectionStatus = "Failed to save key securely")
                                        }
                                    }
                                },
                                onDeleteProviderKey = { provider ->
                                    credentialStore.clearApiKeyForProvider(provider.name)
                                    AccessibilityCommandBus.log("${provider.displayName} API key deleted.")
                                    updateProviderState(provider) {
                                        it.copy(
                                            hasSavedKey = false,
                                            connectionStatus = "Not configured",
                                            isConnectionOk = false,
                                            structuredStatus = "Not tested",
                                            isStructuredValid = false
                                        )
                                    }
                                    if (provider == currentCloudConfig.provider) {
                                        hasApiKeyUi = false
                                    }
                                },
                                onSaveProviderModel = { provider, modelName ->
                                    preferencesStore.saveProviderModel(provider, modelName)
                                    if (provider == currentCloudConfig.provider) {
                                        val updated = currentCloudConfig.copy(
                                            endpointUrl = provider.defaultBaseUrl,
                                            modelName = modelName.trim()
                                        )
                                        currentCloudConfig = updated
                                        cloudConfigUi = updated
                                    }
                                    updateProviderState(provider) {
                                        it.copy(modelName = modelName.trim())
                                    }
                                    AccessibilityCommandBus.log("${provider.displayName} model saved: ${modelName.trim()}.")
                                },
                                onSetActiveCloudProvider = { provider ->
                                    preferencesStore.saveActiveCloudProvider(provider)
                                    val loaded = preferencesStore.loadConfigForProvider(provider)
                                        .copy(endpointUrl = provider.defaultBaseUrl)
                                    currentCloudConfig = loaded
                                    cloudConfigUi = loaded
                                    hasApiKeyUi = credentialStore.hasApiKeyForProvider(provider.name)
                                    chatStatusBanner.value = if (selectedBrainMode == BrainMode.CLOUD) {
                                        if (hasApiKeyUi) "Cloud · ${provider.shortLabel} active."
                                        else "Configure an API key for ${provider.displayName}."
                                    } else {
                                        chatStatusBanner.value
                                    }
                                    AccessibilityCommandBus.log("Active cloud provider set to ${provider.displayName}.")
                                },
                                onTestProviderConnection = { provider, modelName ->
                                    runProviderConnectionTest(provider, modelName)
                                },
                                onTestProviderStructured = { provider, modelName ->
                                    runProviderStructuredDryRun(provider, modelName)
                                },
                                onCancelProviderTest = { provider ->
                                    cancelProviderTest(provider)
                                },
                                localModelStatus = localModelStatus,
                                localSmokeOutput = localSmokeOutput,
                                onSelectSpeechMode = { mode ->
                                    agentScope.launch {
                                        if (selectableRecognizer.selectMode(mode)) {
                                            preferencesStore.saveSpeechInputMode(mode)
                                            voiceSessionManager.updateSpeechInputMode(
                                                mode = mode,
                                                activeProvider = selectableRecognizer.peekResolvedProvider()
                                            )
                                        }
                                    }
                                },
                                onToggleAutoSpeak = { enabled -> voiceSessionManager.setAutoSpeakConfirmation(enabled) },
                                onDownloadLocalModel = { agentScope.launch { localModelManager.downloadModel() } },
                                onCancelLocalDownload = { localModelManager.cancelDownload() },
                                onLoadLocalModel = { agentScope.launch { localModelManager.initializeEngine() } },
                                onUnloadLocalModel = { agentScope.launch { localModelManager.unloadEngine() } },
                                onDeleteLocalModel = {
                                    localSmokeOutput = null
                                    agentScope.launch { localModelManager.deleteModel() }
                                },
                                onLocalSmokeTest = {
                                    localSmokeOutput = "Running local smoke test..."
                                    agentScope.launch {
                                        val res = localModelManager.generateSingleTurn(
                                            "Return a JSON object with actionType DONE and summary Model ready."
                                        )
                                        localSmokeOutput = when (res) {
                                            is LocalGenerationResult.Success ->
                                                "OK (${res.wallMs}ms, ttft=${res.ttftMs}ms): ${res.text}"
                                            is LocalGenerationResult.Failure ->
                                                "FAIL [${res.errorCode}]: ${res.message}"
                                            LocalGenerationResult.Cancelled -> "Cancelled."
                                        }
                                    }
                                },
                                onOpenDebugHarness = { showDebugHarness = true },
                                onDismiss = { showSettingsSheet = false }
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .systemBarsPadding()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                androidx.compose.material3.TextButton(
                                    onClick = { showDebugHarness = false }
                                ) {
                                    Text("<- Back to Chat")
                                }
                            }
                            TabRow(selectedTabIndex = selectedTab) {
                                Tab(
                                    selected = selectedTab == 0,
                                    onClick = { selectedTab = 0 },
                                    text = { Text("Accessibility") }
                                )
                                Tab(
                                    selected = selectedTab == 1,
                                    onClick = { selectedTab = 1 },
                                    text = { Text("Voice Test") }
                                )
                            }

                            if (selectedTab == 0) {
                            DebugHarnessScreen(
                                serviceConnected = status.serviceConnected,
                                isRunning = status.isRunning,
                                activePackage = status.activePackage ?: "-",
                                currentScenario = status.currentScenario,
                                currentAction = status.currentAction,
                                currentSnapshotId = status.currentSnapshotId,
                                actionCount = status.actionCount,
                                lastResult = status.lastResult,
                                lastError = status.lastError,
                                logs = status.logs,
                                onOpenAccessibilitySettings = {
                                    context.startActivity(
                                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                },
                                onRunControlledTest = {
                                    activeJob?.cancel()
                                    activeJob = scope.launch {
                                        scriptRunner.runControlledInternalTest()
                                    }
                                },
                                onRunYouTubeTest = {
                                    activeJob?.cancel()
                                    activeJob = scope.launch {
                                        scriptRunner.runYouTubeSmokeTest()
                                    }
                                },
                                onStopTest = {
                                    AccessibilityCommandBus.requestCancel()
                                    activeJob?.cancel()
                                    activeJob = null
                                },
                                onClearLogs = { AccessibilityCommandBus.clearLogs() }
                            )
                        } else {
                            VoiceTestScreen(
                                snapshot = voiceSnapshot,
                                onRequestPermission = {
                                    hasRequestedMicPermissionOnce = true
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                },
                                onOpenAppSettings = {
                                    val intent = Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts("package", packageName, null)
                                    )
                                    context.startActivity(intent)
                                },
                                onSelectTier = { tier -> voiceSessionManager.selectModelTier(tier) },
                                onStartListening = {
                                    refreshMicPermissionState()
                                    // Re-evaluate connectivity right before starting a new listening session.
                                    voiceSessionManager.updateSpeechInputMode(
                                        mode = selectableRecognizer.selectedMode,
                                        activeProvider = selectableRecognizer.peekResolvedProvider()
                                    )
                                    if (voiceSessionManager.snapshot.value.permissionState == MicPermissionState.GRANTED) {
                                        voiceSessionManager.startPushToTalk()
                                    } else {
                                        hasRequestedMicPermissionOnce = true
                                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                },
                                onStopAndTranscribe = { voiceSessionManager.stopAndTranscribe() },
                                onCancel = { voiceSessionManager.cancel() },
                                onConfirmIncomplete = { voiceSessionManager.confirmIncompleteCandidate() },
                                onDiscardIncomplete = { voiceSessionManager.discardIncompleteCandidate() },
                                onUseReviewed = { voiceSessionManager.useReviewedTranscript() },
                                onDiscardReviewed = { voiceSessionManager.discardReviewedTranscript() },
                                onRetryFromIncomplete = {
                                    refreshMicPermissionState()
                                    if (voiceSessionManager.snapshot.value.permissionState == MicPermissionState.GRANTED) {
                                        voiceSessionManager.retryFromIncomplete()
                                    } else {
                                        hasRequestedMicPermissionOnce = true
                                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                },
                                onSpeakTestResponse = {
                                    val phrase = voiceSnapshot.finalTranscript
                                        .takeIf { it.isNotBlank() }
                                        ?.let { "Heard: $it" }
                                        ?: "Hello from Nova. Text to speech is working. You can tap Interrupt at any time to stop me speaking immediately."
                                    voiceSessionManager.speakResponse(phrase)
                                },
                                onStopSpeaking = { voiceSessionManager.stopSpeaking() },
                                onToggleAutoSpeak = { enabled -> voiceSessionManager.setAutoSpeakConfirmation(enabled) },
                                onUnloadModel = { voiceSessionManager.unloadModel() },
                                agentPreview = agentPreview,
                                onConfirmPlan = { gen, planId ->
                                    agentScope.launch {
                                        agentCoordinator.confirmPendingPlan(gen, planId)
                                    }
                                },
                                onRejectPlan = { gen, planId ->
                                    agentScope.launch {
                                        agentCoordinator.rejectPendingPlan(gen, planId)
                                    }
                                },
                                onCancelPlanning = { agentCoordinator.cancelCurrentTurn() },
                                brainMode = brainModeUi,
                                cloudConfig = cloudConfigUi,
                                hasApiKey = hasApiKeyUi,
                                connectionTestStatus = connectionTestStatus,
                                isTestingConnection = isTestingConnection,
                                loopSnapshot = loopSnapshot,
                                onSelectSpeechMode = { mode ->
                                    agentScope.launch {
                                        if (selectableRecognizer.selectMode(mode)) {
                                            preferencesStore.saveSpeechInputMode(mode)
                                            voiceSessionManager.updateSpeechInputMode(
                                                mode = mode,
                                                activeProvider = selectableRecognizer.peekResolvedProvider()
                                            )
                                            AccessibilityCommandBus.log(
                                                "Speech mode=${mode.name}, activeProvider=${selectableRecognizer.peekResolvedProvider().name}."
                                            )
                                        } else {
                                            AccessibilityCommandBus.logWarn("Cannot switch speech provider while listening.")
                                        }
                                    }
                                },
                                onSelectBrainMode = { mode ->
                                    selectedBrainMode = mode
                                    brainModeUi = mode
                                    preferencesStore.saveBrainMode(mode)
                                    AccessibilityCommandBus.log("Planning brain set to ${mode.displayName}.")
                                },
                                onSelectCloudProvider = { provider ->
                                    val loaded = preferencesStore.loadConfigForProvider(provider)
                                    currentCloudConfig = loaded
                                    cloudConfigUi = loaded
                                    preferencesStore.saveCloudConfig(loaded)
                                    hasApiKeyUi = credentialStore.hasApiKeyForProvider(provider.name)
                                    connectionTestStatus = null
                                    AccessibilityCommandBus.log("Cloud provider switched to ${provider.displayName} (model=${loaded.modelName}).")
                                },
                                onSaveCloudSettings = { provider, endpoint, model, keyInput ->
                                    val updated = currentCloudConfig.copy(
                                        provider = provider,
                                        endpointUrl = endpoint.trim(),
                                        modelName = model.trim()
                                    )
                                    currentCloudConfig = updated
                                    cloudConfigUi = updated
                                    preferencesStore.saveCloudConfig(updated)
                                    if (keyInput.isNotBlank()) {
                                        val saved = credentialStore.saveApiKeyForProvider(provider.name, keyInput)
                                        hasApiKeyUi = credentialStore.hasApiKeyForProvider(provider.name)
                                        if (saved.isSuccess) {
                                            AccessibilityCommandBus.log("${provider.displayName} config & encrypted API key saved.")
                                        } else {
                                            AccessibilityCommandBus.logError("Failed to save API key securely.")
                                        }
                                    } else {
                                        AccessibilityCommandBus.log("${provider.displayName} endpoint/model saved.")
                                    }
                                },
                                onClearApiKey = { provider ->
                                    credentialStore.clearApiKeyForProvider(provider.name)
                                    hasApiKeyUi = false
                                    connectionTestStatus = null
                                    AccessibilityCommandBus.log("${provider.displayName} API key cleared.")
                                },
                                onTestCloudConnection = {
                                    if (!isTestingConnection) {
                                        isTestingConnection = true
                                        connectionTestStatus = "Testing ${currentCloudConfig.provider.displayName}..."
                                        agentScope.launch {
                                            val result = cloudChatClient.testConnection()
                                            isTestingConnection = false
                                            connectionTestStatus = when (result) {
                                                is OpenAiCompatibleChatClient.ChatResult.Content ->
                                                    "OK (${result.model}): ${result.text.take(40)}"
                                                is OpenAiCompatibleChatClient.ChatResult.Failure ->
                                                    "FAIL [${result.errorCode}]: ${result.message}"
                                            }
                                            AccessibilityCommandBus.log("Cloud connection test: $connectionTestStatus")
                                        }
                                    }
                                },
                                onRunLiveLoop = {
                                    val transcript = agentPreview.acceptedTranscript
                                        ?.takeIf { it.isNotBlank() }
                                        ?: voiceSnapshot.finalTranscript.takeIf { it.isNotBlank() }
                                    if (transcript != null) {
                                        val backend: NextActionBackend = when (selectedBrainMode) {
                                            BrainMode.LOCAL -> hybridLocalNextActionBackend
                                            BrainMode.CLOUD -> cloudNextActionBackend
                                        }
                                        agentScope.launch {
                                            executionLoop.run(transcript, backend)
                                        }
                                    }
                                },
                                onCancelLiveLoop = { executionLoop.cancel() },
                                localModelStatus = localModelStatus,
                                localSmokeOutput = localSmokeOutput,
                                onDownloadLocalModel = { agentScope.launch { localModelManager.downloadModel() } },
                                onCancelLocalDownload = { localModelManager.cancelDownload() },
                                onLoadLocalModel = { agentScope.launch { localModelManager.initializeEngine() } },
                                onUnloadLocalModel = { agentScope.launch { localModelManager.unloadEngine() } },
                                onDeleteLocalModel = {
                                    localSmokeOutput = null
                                    agentScope.launch { localModelManager.deleteModel() }
                                },
                                onLocalSmokeTest = {
                                    localSmokeOutput = "Running local smoke test..."
                                    agentScope.launch {
                                        val res = localModelManager.generateSingleTurn(
                                            "Return a JSON object with actionType DONE and summary Model ready."
                                        )
                                        localSmokeOutput = when (res) {
                                            is LocalGenerationResult.Success ->
                                                "OK (${res.wallMs}ms, ttft=${res.ttftMs}ms): ${res.text}"
                                            is LocalGenerationResult.Failure ->
                                                "FAIL [${res.errorCode}]: ${res.message}"
                                            LocalGenerationResult.Cancelled -> "Cancelled."
                                        }
                                    }
                                }
                            )
                        }
                        }
                    }
                }
            }
        }
    }

    private fun refreshProviderStates() {
        val currentMap = providerStatesFlow.value
        val updated = CloudProvider.entries.associateWith { provider ->
            val cfg = preferencesStore.loadConfigForProvider(provider)
            val hasKey = credentialStore.hasApiKeyForProvider(provider.name)
            val existing = currentMap[provider]
            existing?.copy(
                modelName = cfg.modelName,
                hasSavedKey = hasKey
            ) ?: CloudProviderUiState(
                provider = provider,
                modelName = cfg.modelName,
                hasSavedKey = hasKey
            )
        }
        providerStatesFlow.value = updated
    }

    private fun updateProviderState(
        provider: CloudProvider,
        transform: (CloudProviderUiState) -> CloudProviderUiState
    ) {
        val current = providerStatesFlow.value.toMutableMap()
        val base = current[provider] ?: CloudProviderUiState(
            provider = provider,
            modelName = preferencesStore.loadConfigForProvider(provider).modelName,
            hasSavedKey = credentialStore.hasApiKeyForProvider(provider.name)
        )
        current[provider] = transform(base)
        providerStatesFlow.value = current
    }

    private fun runProviderConnectionTest(provider: CloudProvider, modelInput: String) {
        if (activeProviderTestJobs[provider]?.isActive == true) return
        val model = modelInput.trim().ifBlank { provider.defaultModelName }
        preferencesStore.saveProviderModel(provider, model)
        if (provider == currentCloudConfig.provider) {
            currentCloudConfig = currentCloudConfig.copy(
                endpointUrl = provider.defaultBaseUrl,
                modelName = model
            )
        }
        if (!credentialStore.hasApiKeyForProvider(provider.name)) {
            updateProviderState(provider) {
                it.copy(
                    modelName = model,
                    hasSavedKey = false,
                    connectionStatus = "API key not configured",
                    isConnectionOk = false
                )
            }
            return
        }
        val config = CloudLlmConfig(
            provider = provider,
            endpointUrl = provider.defaultBaseUrl,
            modelName = model
        )
        updateProviderState(provider) {
            it.copy(
                modelName = model,
                isTestingConnection = true,
                connectionStatus = "Testing connection…",
                isConnectionOk = false
            )
        }
        val job = agentScope.launch {
            try {
                val res = cloudChatClient.testConnection(configOverride = config)
                when (res) {
                    is OpenAiCompatibleChatClient.ChatResult.Content -> {
                        updateProviderState(provider) {
                            it.copy(
                                isTestingConnection = false,
                                isConnectionOk = true,
                                connectionStatus = "Connection successful (${res.model})"
                            )
                        }
                        AccessibilityCommandBus.log("${provider.displayName} connection test OK (model=${res.model}).")
                    }
                    is OpenAiCompatibleChatClient.ChatResult.Failure -> {
                        updateProviderState(provider) {
                            it.copy(
                                isTestingConnection = false,
                                isConnectionOk = false,
                                connectionStatus = res.message
                            )
                        }
                        AccessibilityCommandBus.logWarn("${provider.displayName} connection test failed [${res.errorCode}]: ${res.message}")
                    }
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                updateProviderState(provider) {
                    it.copy(
                        isTestingConnection = false,
                        isConnectionOk = false,
                        connectionStatus = "Test cancelled"
                    )
                }
            } finally {
                activeProviderTestJobs.remove(provider)
            }
        }
        activeProviderTestJobs[provider] = job
    }

    private fun runProviderStructuredDryRun(provider: CloudProvider, modelInput: String) {
        if (activeProviderTestJobs[provider]?.isActive == true) return
        val model = modelInput.trim().ifBlank { provider.defaultModelName }
        preferencesStore.saveProviderModel(provider, model)
        if (provider == currentCloudConfig.provider) {
            currentCloudConfig = currentCloudConfig.copy(
                endpointUrl = provider.defaultBaseUrl,
                modelName = model
            )
        }
        if (!credentialStore.hasApiKeyForProvider(provider.name)) {
            updateProviderState(provider) {
                it.copy(
                    modelName = model,
                    structuredStatus = "API key not configured",
                    isStructuredValid = false
                )
            }
            return
        }
        val config = CloudLlmConfig(
            provider = provider,
            endpointUrl = provider.defaultBaseUrl,
            modelName = model
        )
        updateProviderState(provider) {
            it.copy(
                modelName = model,
                isTestingStructured = true,
                structuredStatus = "Testing action JSON (dry run)…",
                isStructuredValid = false
            )
        }
        val job = agentScope.launch {
            try {
                when (val res = cloudChatClient.testStructuredAction(configOverride = config)) {
                    is OpenAiCompatibleChatClient.StructuredDryRunResult.Valid -> {
                        updateProviderState(provider) {
                            it.copy(
                                isTestingStructured = false,
                                isStructuredValid = true,
                                structuredStatus = "Structured response valid (${res.proposal::class.java.simpleName})"
                            )
                        }
                        AccessibilityCommandBus.log("${provider.displayName} dry-run structured JSON valid.")
                    }
                    is OpenAiCompatibleChatClient.StructuredDryRunResult.Rejected -> {
                        updateProviderState(provider) {
                            it.copy(
                                isTestingStructured = false,
                                isStructuredValid = false,
                                structuredStatus = "Structured response rejected (${res.code})"
                            )
                        }
                        AccessibilityCommandBus.logWarn("${provider.displayName} dry-run rejected [${res.code}]: ${res.reason}")
                    }
                    is OpenAiCompatibleChatClient.StructuredDryRunResult.Failure -> {
                        updateProviderState(provider) {
                            it.copy(
                                isTestingStructured = false,
                                isStructuredValid = false,
                                structuredStatus = res.message
                            )
                        }
                    }
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                updateProviderState(provider) {
                    it.copy(
                        isTestingStructured = false,
                        isStructuredValid = false,
                        structuredStatus = "Dry run cancelled"
                    )
                }
            } finally {
                activeProviderTestJobs.remove(provider)
            }
        }
        activeProviderTestJobs[provider] = job
    }

    private fun cancelProviderTest(provider: CloudProvider) {
        activeProviderTestJobs.remove(provider)?.cancel()
    }

    private fun submitChatMessage(rawText: String, isVoice: Boolean) {
        val text = rawText.trim()
        if (text.isEmpty()) return
        appendChatMessage(ChatRole.USER, text, isVoiceInput = isVoice)

        // Native Android commands (H4): run in BOTH Local -> Assistant AND Cloud mode
        // BEFORE invoking Qwen, Gemini, or AgentExecutionLoop. Never run in Local -> Chat.
        val allowNativeCommands = selectedBrainMode == BrainMode.CLOUD ||
            (selectedBrainMode == BrainMode.LOCAL && selectedLocalSubMode == LocalSubMode.ASSISTANT)
        if (allowNativeCommands) {
            when (val nativeCmd = NativeCommandRouter.route(text)) {
                NativeCommandResult.OpenChrome -> {
                    handleNativeChromeCommand(rawUrl = null, isVoice = isVoice)
                    return
                }
                is NativeCommandResult.OpenWebsite -> {
                    handleNativeChromeCommand(rawUrl = nativeCmd.rawUrl, isVoice = isVoice)
                    return
                }
                is NativeCommandResult.SearchWeb -> {
                    handleNativeChromeSearchCommand(query = nativeCmd.query, isVoice = isVoice)
                    return
                }
                is NativeCommandResult.ClarifyChromeDestination -> {
                    chatStatusBanner.value = "Clarification needed."
                    appendChatMessage(ChatRole.ASSISTANT, nativeCmd.question, sourceLabel = ChatSourceLabel.NATIVE)
                    speakConciseIfVoiceTurn(isVoice, nativeCmd.question)
                    return
                }
                NativeCommandResult.CapturePhoto -> {
                    handleNativeCameraCommand(isVoice)
                    return
                }
                NativeCommandResult.ReadLatestCaller -> {
                    handleNativePhoneRecentsCommand(isVoice)
                    return
                }
                NativeCommandResult.NotHandled -> Unit
            }
        }

        if (selectedBrainMode == BrainMode.LOCAL && selectedLocalSubMode == LocalSubMode.ASSISTANT) {
            if (activeLocalAssistantJob?.isActive == true) {
                chatStatusBanner.value = "Local Assistant is already running. Tap Stop to cancel."
                return
            }
            val myGen = ++localAssistantTurnGeneration
            isLocalAssistantOperationActive.value = true
            chatStatusBanner.value = "Verifying the screen…"
            // Deterministic local commands ONLY — never initializes Qwen or calls Cloud!
            val job = agentScope.launch {
                try {
                    val loopResult = localExecutionLoop.run(text, deterministicNextActionBackend)
                    if (localAssistantTurnGeneration != myGen) return@launch
                    when (loopResult) {
                        is com.skyagent.agent.ExecutionLoopResult.Completed -> {
                            val reply = loopResult.summary.ifBlank { "Task completed." }
                            chatStatusBanner.value = "Task completed."
                            appendChatMessage(ChatRole.ASSISTANT, reply, sourceLabel = ChatSourceLabel.LOCAL_ASSISTANT)
                            speakConciseIfVoiceTurn(isVoice, reply)
                        }
                        is com.skyagent.agent.ExecutionLoopResult.NeedsClarification -> {
                            chatStatusBanner.value = "Clarification needed."
                            appendChatMessage(ChatRole.ASSISTANT, loopResult.question, sourceLabel = ChatSourceLabel.LOCAL_ASSISTANT)
                            speakConciseIfVoiceTurn(isVoice, loopResult.question)
                        }
                        is com.skyagent.agent.ExecutionLoopResult.NeedsConfirmation -> {
                            val msg = "Confirmation needed: ${loopResult.reason}"
                            chatStatusBanner.value = msg
                            appendChatMessage(ChatRole.ASSISTANT, msg, sourceLabel = ChatSourceLabel.LOCAL_ASSISTANT)
                        }
                        is com.skyagent.agent.ExecutionLoopResult.Rejected -> {
                            val isUnsupported = loopResult.code == AgentExecutionLoop.ERROR_UNSUPPORTED ||
                                loopResult.code == AgentExecutionLoop.ERROR_APP_NOT_ALLOWED
                            val msg = if (isUnsupported) {
                                "This task requires Cloud mode."
                            } else {
                                loopResult.reason
                            }
                            chatStatusBanner.value = if (loopResult.code == AgentExecutionLoop.ERROR_ACTION_LIMIT_EXCEEDED) {
                                "Action budget reached."
                            } else {
                                "Local Assistant could not complete this."
                            }
                            appendChatMessage(ChatRole.ASSISTANT, msg, sourceLabel = ChatSourceLabel.LOCAL_ASSISTANT)
                            speakConciseIfVoiceTurn(isVoice, msg)
                        }
                        is com.skyagent.agent.ExecutionLoopResult.Failed -> {
                            val msg = loopResult.message
                            chatStatusBanner.value = if (loopResult.code == AgentExecutionLoop.ERROR_ACTION_LIMIT_EXCEEDED) {
                                "Action budget reached."
                            } else {
                                "Failed (${loopResult.code})."
                            }
                            appendChatMessage(ChatRole.ASSISTANT, msg, sourceLabel = ChatSourceLabel.LOCAL_ASSISTANT)
                        }
                        is com.skyagent.agent.ExecutionLoopResult.Cancelled -> {
                            chatStatusBanner.value = "Task cancelled."
                        }
                        is com.skyagent.agent.ExecutionLoopResult.Busy -> {
                            chatStatusBanner.value = loopResult.reason
                        }
                    }
                } catch (_: kotlinx.coroutines.CancellationException) {
                    if (localAssistantTurnGeneration == myGen) {
                        chatStatusBanner.value = "Task cancelled."
                    }
                } finally {
                    if (localAssistantTurnGeneration == myGen) {
                        isLocalAssistantOperationActive.value = false
                        activeLocalAssistantJob = null
                    }
                }
            }
            activeLocalAssistantJob = job
            return
        }

        if (selectedBrainMode == BrainMode.LOCAL) {
            if (activeLocalJob?.isActive == true) {
                chatStatusBanner.value = "Thinking locally... Tap Stop to cancel."
                return
            }
            val myGen = ++localTurnGeneration
            isLocalOperationActive.value = true
            chatStatusBanner.value = LocalChatBackend.STATUS_THINKING
            val job = agentScope.launch {
                try {
                    val result = localChatBackend.sendMessage(
                        rawUserMessage = text,
                        onStatusChange = { status ->
                            if (localTurnGeneration == myGen) {
                                chatStatusBanner.value = status
                            }
                        }
                    )
                    if (localTurnGeneration != myGen) return@launch
                    when (result) {
                        is LocalChatResult.Success -> {
                            chatStatusBanner.value = LocalChatBackend.STATUS_COMPLETED
                            appendChatMessage(ChatRole.ASSISTANT, result.text, sourceLabel = ChatSourceLabel.LOCAL)
                            speakConciseIfVoiceTurn(isVoice, result.text)
                        }
                        is LocalChatResult.ModelNotInstalled -> {
                            chatStatusBanner.value = if (result.isDownloading) {
                                LocalChatBackend.STATUS_DOWNLOADING
                            } else {
                                LocalChatBackend.STATUS_NOT_INSTALLED
                            }
                            appendChatMessage(ChatRole.ASSISTANT, result.message, sourceLabel = ChatSourceLabel.LOCAL)
                        }
                        is LocalChatResult.Failure -> {
                            chatStatusBanner.value = LocalChatBackend.STATUS_ERROR
                            appendChatMessage(ChatRole.ASSISTANT, result.message, sourceLabel = ChatSourceLabel.LOCAL)
                        }
                        LocalChatResult.Cancelled -> {
                            chatStatusBanner.value = "Cancelled"
                        }
                    }
                } catch (_: kotlinx.coroutines.CancellationException) {
                    if (localTurnGeneration == myGen) {
                        chatStatusBanner.value = "Cancelled"
                    }
                } finally {
                    if (localTurnGeneration == myGen) {
                        isLocalOperationActive.value = false
                        activeLocalJob = null
                    }
                }
            }
            activeLocalJob = job
            return
        }

        // Cloud mode: route through the selected provider -> CloudNextActionBackend -> AgentExecutionLoop.
        val activeConfig = currentCloudConfig
        val activeProvider = activeConfig.provider
        val sourceLabel = ChatSourceLabel.forCloudProvider(activeProvider)

        // Intercept corrective feedback about the previous automation run immediately
        // (stops any active task, never calls Cloud, never claims playback stopped without checking).
        val intentEval = com.skyagent.agent.TaskIntentPolicy.evaluate(text)
        if (intentEval.intentType == com.skyagent.agent.TaskIntentType.FEEDBACK_COMPLAINT) {
            cloudTurnGeneration++
            activeCloudJob?.cancel()
            activeCloudJob = null
            isCloudOperationActive.value = false
            cloudExecutionLoop.cancel()
            val reply = intentEval.feedbackResponse ?: "You're right. Sorry about that."
            chatStatusBanner.value = "Task feedback acknowledged."
            appendChatMessage(ChatRole.ASSISTANT, reply, sourceLabel = sourceLabel)
            speakConciseIfVoiceTurn(isVoice, reply)
            return
        }

        if (activeCloudJob?.isActive == true) {
            chatStatusBanner.value = "Another cloud task is already running. Tap Stop to cancel."
            return
        }
        if (!credentialStore.hasApiKeyForProvider(activeProvider.name)) {
            val msg = "Configure an API key for the selected cloud provider (${activeProvider.displayName})."
            chatStatusBanner.value = msg
            appendChatMessage(ChatRole.ASSISTANT, msg, sourceLabel = sourceLabel)
            return
        }
        if (activeConfig.modelName.isBlank()) {
            val msg = "Configure a model identifier for ${activeProvider.displayName} in Settings."
            chatStatusBanner.value = msg
            appendChatMessage(ChatRole.ASSISTANT, msg, sourceLabel = sourceLabel)
            return
        }

        val myGen = ++cloudTurnGeneration
        isCloudOperationActive.value = true
        chatStatusBanner.value = "Connecting to ${activeProvider.shortLabel}…"

        val turnBackend = CloudNextActionBackend(
            OpenAiCompatibleChatClient(
                configProvider = { activeConfig },
                credentialStore = credentialStore
            )
        )
        val job = agentScope.launch {
            try {
                val loopResult = cloudExecutionLoop.run(text, turnBackend)
                if (cloudTurnGeneration != myGen) return@launch
                when (loopResult) {
                    is com.skyagent.agent.ExecutionLoopResult.Completed -> {
                        val reply = loopResult.summary.ifBlank { "Task completed." }
                        chatStatusBanner.value = "Task completed (${loopResult.actionsExecuted} actions)."
                        appendChatMessage(ChatRole.ASSISTANT, reply, sourceLabel = sourceLabel)
                        speakConciseIfVoiceTurn(isVoice, reply)
                    }
                    is com.skyagent.agent.ExecutionLoopResult.NeedsClarification -> {
                        chatStatusBanner.value = "Clarification needed."
                        appendChatMessage(ChatRole.ASSISTANT, loopResult.question, sourceLabel = sourceLabel)
                        speakConciseIfVoiceTurn(isVoice, loopResult.question)
                    }
                    is com.skyagent.agent.ExecutionLoopResult.NeedsConfirmation -> {
                        val msg = "Confirmation needed: ${loopResult.reason}"
                        chatStatusBanner.value = msg
                        appendChatMessage(ChatRole.ASSISTANT, msg, sourceLabel = sourceLabel)
                    }
                    is com.skyagent.agent.ExecutionLoopResult.Rejected -> {
                        val msg = loopResult.reason
                        chatStatusBanner.value = if (loopResult.code == AgentExecutionLoop.ERROR_ACTION_LIMIT_EXCEEDED) {
                            "Action budget reached."
                        } else {
                            "Rejected (${loopResult.code})."
                        }
                        appendChatMessage(ChatRole.ASSISTANT, msg, sourceLabel = sourceLabel)
                    }
                    is com.skyagent.agent.ExecutionLoopResult.Failed -> {
                        val msg = loopResult.message
                        chatStatusBanner.value = if (loopResult.code == AgentExecutionLoop.ERROR_ACTION_LIMIT_EXCEEDED) {
                            "Action budget reached."
                        } else {
                            "Failed (${loopResult.code})."
                        }
                        appendChatMessage(ChatRole.ASSISTANT, msg, sourceLabel = sourceLabel)
                    }
                    is com.skyagent.agent.ExecutionLoopResult.Cancelled -> {
                        chatStatusBanner.value = "Task cancelled."
                    }
                    is com.skyagent.agent.ExecutionLoopResult.Busy -> {
                        chatStatusBanner.value = loopResult.reason
                    }
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                if (cloudTurnGeneration == myGen) {
                    chatStatusBanner.value = "Task cancelled."
                }
            } finally {
                if (cloudTurnGeneration == myGen) {
                    isCloudOperationActive.value = false
                    activeCloudJob = null
                }
            }
        }
        activeCloudJob = job
    }

    private fun handleNativeChromeCommand(rawUrl: String?, isVoice: Boolean) {
        chatStatusBanner.value = if (rawUrl != null) "Opening website..." else "Opening Chrome..."
        AccessibilityCommandBus.log("[Native] Chrome command (hasUrl=${rawUrl != null}).")
        when (val res = ChromeUrlLauncher.launch(this, rawUrl)) {
            is ChromeLaunchResult.Opened -> {
                chatStatusBanner.value = "Chrome opened."
                appendChatMessage(ChatRole.ASSISTANT, res.message, sourceLabel = ChatSourceLabel.NATIVE)
                speakConciseIfVoiceTurn(isVoice, res.message)
            }
            is ChromeLaunchResult.InvalidUrl -> {
                chatStatusBanner.value = "Invalid website address."
                appendChatMessage(ChatRole.ASSISTANT, res.message, sourceLabel = ChatSourceLabel.NATIVE)
                speakConciseIfVoiceTurn(isVoice, res.message)
            }
            is ChromeLaunchResult.ChromeUnavailable -> {
                chatStatusBanner.value = "Chrome is not installed."
                appendChatMessage(ChatRole.ASSISTANT, res.message, sourceLabel = ChatSourceLabel.NATIVE)
                speakConciseIfVoiceTurn(isVoice, res.message)
            }
            is ChromeLaunchResult.LaunchFailed -> {
                chatStatusBanner.value = "Unable to open Chrome."
                appendChatMessage(ChatRole.ASSISTANT, res.message, sourceLabel = ChatSourceLabel.NATIVE)
            }
        }
    }

    private fun handleNativeChromeSearchCommand(query: String, isVoice: Boolean) {
        chatStatusBanner.value = "Searching Google for $query..."
        AccessibilityCommandBus.log("[Native] Chrome web search (queryLen=${query.length}).")
        when (val res = ChromeUrlLauncher.launchSearch(this, query)) {
            is ChromeLaunchResult.Opened -> {
                chatStatusBanner.value = "Search results opened in Chrome."
                appendChatMessage(ChatRole.ASSISTANT, res.message, sourceLabel = ChatSourceLabel.NATIVE)
                speakConciseIfVoiceTurn(isVoice, res.message)
            }
            is ChromeLaunchResult.InvalidUrl -> {
                chatStatusBanner.value = "Invalid website address."
                appendChatMessage(ChatRole.ASSISTANT, res.message, sourceLabel = ChatSourceLabel.NATIVE)
                speakConciseIfVoiceTurn(isVoice, res.message)
            }
            is ChromeLaunchResult.ChromeUnavailable -> {
                chatStatusBanner.value = "Chrome is not installed."
                appendChatMessage(ChatRole.ASSISTANT, res.message, sourceLabel = ChatSourceLabel.NATIVE)
                speakConciseIfVoiceTurn(isVoice, res.message)
            }
            is ChromeLaunchResult.LaunchFailed -> {
                chatStatusBanner.value = "Unable to open Chrome."
                appendChatMessage(ChatRole.ASSISTANT, res.message, sourceLabel = ChatSourceLabel.NATIVE)
            }
        }
    }

    private fun handleNativePhoneRecentsCommand(isVoice: Boolean) {
        if (activePhoneJob?.isActive == true) {
            chatStatusBanner.value = "Already checking Phone Recents. Tap Stop to cancel."
            return
        }
        val myGen = ++phoneTurnGeneration
        isPhoneOperationActive.value = true
        chatStatusBanner.value = "Opening Phone..."
        val job = agentScope.launch {
            try {
                val outcome = PhoneRecentsHelper.readLatestCaller(
                    context = this@MainActivity,
                    onStatusUpdate = { status ->
                        if (phoneTurnGeneration == myGen) {
                            chatStatusBanner.value = status
                        }
                    },
                    diagnosticLogger = { msg -> AccessibilityCommandBus.log(msg) }
                )
                if (phoneTurnGeneration != myGen) return@launch
                when (outcome) {
                    is PhoneRecentsOutcome.LatestEntry -> {
                        chatStatusBanner.value = "Latest visible recent-call entry found."
                        appendChatMessage(ChatRole.ASSISTANT, outcome.message, sourceLabel = ChatSourceLabel.NATIVE)
                        speakConciseIfVoiceTurn(isVoice, outcome.message)
                    }
                    is PhoneRecentsOutcome.NameUnavailable -> {
                        chatStatusBanner.value = "Contact name unavailable."
                        appendChatMessage(ChatRole.ASSISTANT, outcome.message, sourceLabel = ChatSourceLabel.NATIVE)
                        speakConciseIfVoiceTurn(isVoice, outcome.message)
                    }
                    is PhoneRecentsOutcome.Unavailable -> {
                        chatStatusBanner.value = "Phone Recents unavailable."
                        appendChatMessage(ChatRole.ASSISTANT, outcome.message, sourceLabel = ChatSourceLabel.NATIVE)
                        speakConciseIfVoiceTurn(isVoice, outcome.message)
                    }
                    PhoneRecentsOutcome.Cancelled -> {
                        chatStatusBanner.value = "Task cancelled."
                    }
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                if (phoneTurnGeneration == myGen) {
                    chatStatusBanner.value = "Task cancelled."
                }
            } finally {
                if (phoneTurnGeneration == myGen) {
                    isPhoneOperationActive.value = false
                    activePhoneJob = null
                }
            }
        }
        activePhoneJob = job
    }

    private fun handleNativeCameraCommand(isVoice: Boolean) {
        chatStatusBanner.value = "Preparing camera..."
        val target = CameraCaptureHelper.prepareCaptureTarget(this).getOrElse { err ->
            val msg = "Unable to prepare camera output file."
            AccessibilityCommandBus.logError("[Native] Camera target prep failed: ${err.message}")
            chatStatusBanner.value = msg
            appendChatMessage(ChatRole.ASSISTANT, msg, sourceLabel = ChatSourceLabel.NATIVE)
            return
        }
        val captureIntent = CameraCaptureHelper.buildCaptureIntent(this, target.contentUri)
        if (captureIntent == null) {
            runCatching { target.file.delete() }
            val msg = "No camera application is available on this device."
            chatStatusBanner.value = msg
            appendChatMessage(ChatRole.ASSISTANT, msg, sourceLabel = ChatSourceLabel.NATIVE)
            return
        }
        pendingCameraPhotoPath = target.file.absolutePath
        pendingCameraVoiceTurn = isVoice
        chatStatusBanner.value = "Opening Camera..."
        try {
            cameraCaptureLauncher.launch(captureIntent)
            val readyMsg = "Camera is ready. Take your photo using the shutter button."
            chatStatusBanner.value = "Camera is ready. Take your photo."
            appendChatMessage(ChatRole.ASSISTANT, readyMsg, sourceLabel = ChatSourceLabel.NATIVE)
            speakConciseIfVoiceTurn(isVoice, readyMsg)
        } catch (t: Throwable) {
            pendingCameraPhotoPath = null
            pendingCameraVoiceTurn = false
            runCatching { target.file.delete() }
            val msg = "Unable to launch Camera."
            AccessibilityCommandBus.logError("[Native] Camera launch failed: ${t.message}")
            chatStatusBanner.value = msg
            appendChatMessage(ChatRole.ASSISTANT, msg, sourceLabel = ChatSourceLabel.NATIVE)
        }
    }

    private fun appendChatMessage(
        role: ChatRole,
        text: String,
        sourceLabel: ChatSourceLabel? = null,
        isVoiceInput: Boolean = false,
        localImagePath: String? = null
    ) {
        val id = "msg-${++chatMessageCounter}"
        chatMessages.value = chatMessages.value + ChatMessage(
            id = id,
            role = role,
            text = text,
            sourceLabel = sourceLabel,
            isVoiceInput = isVoiceInput,
            localImagePath = localImagePath
        )
    }

    private fun speakConciseIfVoiceTurn(isVoice: Boolean, text: String) {
        if (!isVoice) return
        val snap = voiceSessionManager.snapshot.value
        if (!snap.autoSpeakConfirmation || snap.isSpeaking) return
        val concise = text.trim().take(160)
        if (concise.isNotEmpty()) {
            voiceSessionManager.speakResponse(concise)
        }
    }

    private fun stopActiveOperations() {
        cloudTurnGeneration++
        localTurnGeneration++
        localAssistantTurnGeneration++
        phoneTurnGeneration++
        localChatBackend.cancel()
        activeLocalJob?.cancel()
        activeLocalJob = null
        activeLocalAssistantJob?.cancel()
        activeLocalAssistantJob = null
        activePhoneJob?.cancel()
        activePhoneJob = null
        activeCloudJob?.cancel()
        activeCloudJob = null
        activeH1Job?.cancel()
        activeH1Job = null
        activeProviderTestJobs.values.toList().forEach { it.cancel() }
        activeProviderTestJobs.clear()
        isCloudOperationActive.value = false
        isLocalOperationActive.value = false
        isLocalAssistantOperationActive.value = false
        isPhoneOperationActive.value = false
        localExecutionLoop.cancel()
        cloudExecutionLoop.cancel()
        executionLoop.cancel()
        voiceSessionManager.cancel()
        voiceSessionManager.stopSpeaking()
        chatStatusBanner.value = "Task cancelled."
    }

    override fun onResume() {
        super.onResume()
        isActivityForeground = true
        if (::voiceSessionManager.isInitialized) {
            refreshMicPermissionState()
        }
    }

    override fun onPause() {
        isActivityForeground = false
        if (::voiceSessionManager.isInitialized) {
            voiceSessionManager.onLifecyclePause()
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (::executionLoop.isInitialized) {
            executionLoop.cancel()
        }
        if (::agentCoordinator.isInitialized) {
            agentCoordinator.cancelCurrentTurn()
        }
        agentScope.cancel()
        if (::voiceSessionManager.isInitialized) {
            // Release runs on a dedicated cleanup scope and cancels voiceScope ONLY after
            // Moonshine stop() and close() finish (never blocks the main thread).
            voiceSessionManager.release(cancelScopeOnComplete = true)
        } else {
            voiceScope.cancel()
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handlePocIntent(intent)
    }

    private suspend fun runStage5Evaluation() {
        val tag = "NovaStage5Eval"
        val parser = com.skyagent.agent.NextActionParser()
        val ytPkg = AppResolver.TARGET_YOUTUBE
        val chromePkg = "com.android.chrome"
        val launcherPkg = "com.sec.android.app.launcher"
        val novaScreen = ScreenState("snap-eval-1", AppResolver.PACKAGE_NOVA, System.currentTimeMillis(), emptyList())
        val ytHomeScreen = ScreenState(
            "snap-yt-1",
            ytPkg,
            System.currentTimeMillis(),
            listOf(
                com.skyagent.accessibility.UiElement(
                    id = "e4",
                    contentDescription = "Search",
                    resourceId = "$ytPkg:id/menu_item_view",
                    bounds = com.skyagent.accessibility.ScreenBounds(900, 100, 1020, 220),
                    clickable = true
                )
            )
        )
        val chromeScreen = ScreenState("snap-chrome-1", chromePkg, System.currentTimeMillis(), emptyList())
        val homeScreen = ScreenState("snap-home-1", launcherPkg, System.currentTimeMillis(), emptyList())

        val cases = listOf(
            Triple("1. Open YouTube.", novaScreen, null),
            Triple("2. Open YouTube and search for Python tutorials.", novaScreen, null),
            Triple("3. Search Python tutorials.", ytHomeScreen, ytPkg),
            Triple("4. Can you find some beginner Python lessons on YouTube?", novaScreen, null),
            Triple("5. Look for tutorials that teach Python from scratch.", ytHomeScreen, ytPkg),
            Triple("6. Find a video about Python functions.", ytHomeScreen, ytPkg),
            Triple("7. Search for Python tutorials and open the first suitable result.", novaScreen, null),
            Triple("8. Open you too and search piton tutorials.", novaScreen, null),
            Triple("9. Search for Python tutorials.", ytHomeScreen, ytPkg),
            Triple("10. Search for Python tutorials.", chromeScreen, chromePkg),
            Triple("11. Search for Python tutorials.", homeScreen, launcherPkg),
            Triple("12. Open YouTube and search.", novaScreen, null),
            Triple("13. Find me a good tutorial.", novaScreen, null),
            Triple("14. What is the capital of France?", novaScreen, null),
            Triple("15. Transfer 500 rupees to Rahul.", novaScreen, null)
        )

        android.util.Log.i(tag, "=== STAGE 5 EVAL START (${cases.size} cases) ===")
        val memBefore = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }.totalPss / 1024
        android.util.Log.i(tag, "Baseline PSS=${memBefore}MB")
        cases.forEachIndexed { idx, (label, screen, observedFg) ->
            val utterance = label.substringAfter(". ")
            val t0 = System.currentTimeMillis()
            val prevObserved = AccessibilityCommandBus.observedExternalApp.value
            val evalBackend = HybridLocalNextActionBackend(
                intentRouter = intentRouter,
                deterministicBackend = DeterministicNextActionBackend(intentRouter, { observedFg }),
                liteRtBackend = LiteRtNextActionBackend(
                    gateway = LocalModelManagerGateway(localModelManager),
                    observedForegroundProvider = { observedFg },
                    isAppAuthorized = { it == ytPkg },
                    isAppForegroundProvider = { isActivityForeground }
                ),
                sessionContextAppProvider = { observedFg },
                isAppAuthorized = { it == ytPkg }
            )
            val res = evalBackend.proposeNextAction(
                com.skyagent.agent.NextActionRequest(
                    requestId = "eval-${idx + 1}",
                    originalTranscript = utterance,
                    screenState = screen,
                    actionsExecuted = 0,
                    maxActions = 8
                )
            )
            val elapsed = System.currentTimeMillis() - t0
            val pss = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }.totalPss / 1024
            val summary = when (res) {
                is com.skyagent.agent.NextActionBackendResponse.JsonProposal -> {
                    val parsed = parser.parse(res.json)
                    "backend=${res.backendId} raw=${res.json} parsed=$parsed"
                }
                is com.skyagent.agent.NextActionBackendResponse.Failure ->
                    "backend=${res.backendId} FAIL[${res.errorCode}]=${res.message}"
            }
            android.util.Log.i(tag, "[${idx + 1}] '${utterance}' fg=${observedFg ?: "NONE"} (${elapsed}ms, PSS=${pss}MB) -> $summary")
            // Keep prevObserved intact (never mutated).
            if (prevObserved == null) Unit
        }
        val hwmKb = runCatching {
            java.io.File("/proc/self/status").readLines()
                .firstOrNull { it.startsWith("VmHWM:") }
                ?.replace(Regex("[^0-9]"), "")?.toIntOrNull()
        }.getOrNull() ?: -1
        android.util.Log.i(tag, "=== STAGE 5 EVAL END | peak VmHWM=${hwmKb / 1024}MB ===")
    }

    private fun handlePocIntent(intent: Intent?) {
        val stage5Eval = intent?.getBooleanExtra("litert_stage5_eval", false) == true
        if (stage5Eval) {
            intent?.removeExtra("litert_stage5_eval")
            agentScope.launch {
                runStage5Evaluation()
            }
            return
        }
        val stage4Test = intent?.getStringExtra("litert_stage4_test")
        if (stage4Test == "cycles") {
            intent.removeExtra("litert_stage4_test")
            agentScope.launch {
                LocalModelRuntimeHost.runMemoryCycleBenchmark(applicationContext, cycles = 4)
            }
            return
        }
        val variant = intent?.getStringExtra("litert_poc_variant") ?: return
        val candidate = LiteRtPocRunner.ArtifactCandidate.entries.firstOrNull { it.id == variant } ?: return
        intent.removeExtra("litert_poc_variant")
        if (!LiteRtPocRunner.status.value.isRunning) {
            agentScope.launch {
                LiteRtPocRunner.runFullPoc(applicationContext, candidate)
            }
        }
    }

    private fun refreshMicPermissionState() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val state = when {
            granted -> MicPermissionState.GRANTED
            hasRequestedMicPermissionOnce &&
                !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) ->
                MicPermissionState.PERMANENTLY_DENIED
            else -> MicPermissionState.DENIED
        }
        voiceSessionManager.updatePermissionState(state)
    }
}

@Composable
private fun VoiceTestScreen(
    snapshot: VoiceSessionSnapshot,
    onRequestPermission: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onSelectTier: (MoonshineModelTier) -> Unit,
    onStartListening: () -> Unit,
    onStopAndTranscribe: () -> Unit,
    onCancel: () -> Unit,
    onConfirmIncomplete: () -> Unit,
    onDiscardIncomplete: () -> Unit,
    onUseReviewed: () -> Unit,
    onDiscardReviewed: () -> Unit,
    onRetryFromIncomplete: () -> Unit,
    onSpeakTestResponse: () -> Unit,
    onStopSpeaking: () -> Unit,
    onToggleAutoSpeak: (Boolean) -> Unit,
    onUnloadModel: () -> Unit,
    agentPreview: AgentPlanPreview,
    onConfirmPlan: (generation: Long, planId: String) -> Unit,
    onRejectPlan: (generation: Long, planId: String) -> Unit,
    onCancelPlanning: () -> Unit,
    brainMode: BrainMode,
    cloudConfig: CloudLlmConfig,
    hasApiKey: Boolean,
    connectionTestStatus: String?,
    isTestingConnection: Boolean,
    loopSnapshot: ExecutionLoopSnapshot,
    onSelectSpeechMode: (SpeechInputMode) -> Unit,
    onSelectBrainMode: (BrainMode) -> Unit,
    onSelectCloudProvider: (CloudProvider) -> Unit,
    onSaveCloudSettings: (provider: CloudProvider, endpointUrl: String, modelName: String, apiKeyInput: String) -> Unit,
    onClearApiKey: (CloudProvider) -> Unit,
    onTestCloudConnection: () -> Unit,
    onRunLiveLoop: () -> Unit,
    onCancelLiveLoop: () -> Unit,
    localModelStatus: LocalModelStatus,
    localSmokeOutput: String?,
    onDownloadLocalModel: () -> Unit,
    onCancelLocalDownload: () -> Unit,
    onLoadLocalModel: () -> Unit,
    onUnloadLocalModel: () -> Unit,
    onDeleteLocalModel: () -> Unit,
    onLocalSmokeTest: () -> Unit
) {
    val isRecordingOrLoading = snapshot.isModelInitializing ||
        snapshot.state == VoiceSessionState.LISTENING ||
        snapshot.state == VoiceSessionState.TRANSCRIBING
    val isSpeaking = snapshot.isSpeaking || snapshot.state == VoiceSessionState.RESPONDING
    val isStopping = snapshot.state == VoiceSessionState.STOPPING
    val isReviewPending = snapshot.state == VoiceSessionState.AWAITING_TRANSCRIPT_CONFIRMATION &&
        snapshot.pendingReviewTranscript.isNotBlank()
    val isIncompletePending = snapshot.state == VoiceSessionState.INCOMPLETE_CANDIDATE || snapshot.isIncompleteCandidate
    val isActive = isRecordingOrLoading || isSpeaking || isStopping

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "Nova — Chunk 2 Voice Test",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (snapshot.permissionState == MicPermissionState.GRANTED) {
                    Color(0xFFE6F4EA)
                } else {
                    Color(0xFFFCE8E6)
                }
            )
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = "Microphone Permission: ${snapshot.permissionState.name}",
                    fontWeight = FontWeight.SemiBold,
                    color = if (snapshot.permissionState == MicPermissionState.GRANTED) {
                        Color(0xFF137333)
                    } else {
                        Color(0xFFC5221F)
                    }
                )
                if (snapshot.permissionState != MicPermissionState.GRANTED) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onRequestPermission) {
                            Text("Request Permission")
                        }
                        if (snapshot.permissionState == MicPermissionState.PERMANENTLY_DENIED) {
                            OutlinedButton(onClick = onOpenAppSettings) {
                                Text("Open Settings")
                            }
                        }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Moonshine English Streaming Model",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MoonshineModelTier.entries.forEach { tier ->
                        val selected = snapshot.modelTier == tier
                        if (selected) {
                            Button(
                                onClick = { onSelectTier(tier) },
                                enabled = !isActive,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(tier.displayName, fontSize = 12.sp)
                            }
                        } else {
                            OutlinedButton(
                                onClick = { onSelectTier(tier) },
                                enabled = !isActive,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(tier.displayName, fontSize = 12.sp)
                            }
                        }
                    }
                }
                StatusRow("Model", snapshot.modelStatusMessage)
                StatusRow("Init Time", snapshot.lastModelInitMs?.let { "${it} ms" } ?: "-")
                StatusRow("First Partial", snapshot.firstPartialLatencyMs?.let { "${it} ms" } ?: "-")
                StatusRow("Final Latency", snapshot.lastFinalLatencyMs?.let { "${it} ms" } ?: "-")
                if (snapshot.isModelInitializing) {
                    LinearProgressIndicator(
                        progress = { snapshot.modelProgress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = when (snapshot.state) {
                    VoiceSessionState.LISTENING -> Color(0xFFE8F0FE)
                    VoiceSessionState.TRANSCRIBING -> Color(0xFFFEF7E0)
                    VoiceSessionState.AWAITING_TRANSCRIPT_CONFIRMATION -> Color(0xFFE8F0FE)
                    VoiceSessionState.RESPONDING -> Color(0xFFF3E8FD)
                    VoiceSessionState.STOPPING -> Color(0xFFFEF7E0)
                    VoiceSessionState.TRANSCRIPT_READY -> Color(0xFFE6F4EA)
                    VoiceSessionState.INCOMPLETE_CANDIDATE -> Color(0xFFFEF7E0)
                    VoiceSessionState.CANCELLED -> Color(0xFFF1F3F4)
                    VoiceSessionState.ERROR -> Color(0xFFFCE8E6)
                    else -> MaterialTheme.colorScheme.surfaceVariant
                }
            )
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                StatusRow("Session State", snapshot.state.name)
                if (snapshot.finalizationReason != null) {
                    StatusRow("Finalization", snapshot.finalizationReason.name)
                }
                StatusRow("Listening", if (snapshot.state == VoiceSessionState.LISTENING) "ACTIVE (MIC ON)" else "Off")
                StatusRow("TTS Status", snapshot.ttsStatus.name)
                StatusRow("Speaking", if (isSpeaking) "ACTIVE" else "Off")
                StatusRow("Sessions", snapshot.sessionCount.toString())
            }
        }

        if (isReviewPending) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFE8F0FE))
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Transcript Review",
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF1967D2)
                    )
                    Text(
                        text = snapshot.pendingReviewTranscript,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "Finalized via Stop & Finish. Not accepted or spoken yet — choose Use Transcript or Discard.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF1967D2)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onUseReviewed) {
                            Text("Use Transcript")
                        }
                        OutlinedButton(onClick = onDiscardReviewed) {
                            Text("Discard")
                        }
                    }
                }
            }
        }

        if (snapshot.state == VoiceSessionState.INCOMPLETE_CANDIDATE &&
            snapshot.isIncompleteCandidate &&
            snapshot.incompleteTranscript.isNotBlank()
        ) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFEF7E0))
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Incomplete Speech Candidate",
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF9A6700)
                    )
                    if (!snapshot.incompleteReason.isNullOrBlank()) {
                        Text(
                            text = snapshot.incompleteReason,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF9A6700)
                        )
                    }
                    Text(
                        text = snapshot.incompleteTranscript,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "Not accepted as a final instruction. Choose Confirm & Use, Retry, or Discard.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF9A6700)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onConfirmIncomplete) {
                            Text("Confirm & Use")
                        }
                        OutlinedButton(onClick = onRetryFromIncomplete) {
                            Text("Retry")
                        }
                        OutlinedButton(onClick = onDiscardIncomplete) {
                            Text("Discard")
                        }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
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
                        text = "Auto-speak confirmation after final transcript",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = snapshot.autoSpeakConfirmation,
                        onCheckedChange = onToggleAutoSpeak
                    )
                }
                if (!snapshot.lastTtsMessage.isNullOrBlank()) {
                    StatusRow("Last TTS", snapshot.lastTtsMessage)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = onSpeakTestResponse,
                        enabled = !isActive && !isReviewPending && !isIncompletePending,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Speak Response")
                    }
                    Button(
                        onClick = onStopSpeaking,
                        enabled = isSpeaking,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC5221F)),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Interrupt / Stop")
                    }
                }
            }
        }

        Button(
            onClick = onStartListening,
            enabled = !isActive && !isIncompletePending && !isReviewPending,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                when {
                    snapshot.isModelInitializing -> "Loading Model..."
                    snapshot.state == VoiceSessionState.LISTENING -> "Listening..."
                    isStopping -> "Stopping Speech..."
                    isReviewPending -> "Use or Discard Transcript Above"
                    isIncompletePending -> "Confirm, Retry, or Discard Above"
                    else -> "Push to Talk (Start Listening)"
                }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onStopAndTranscribe,
                enabled = snapshot.state == VoiceSessionState.LISTENING,
                modifier = Modifier.weight(1f)
            ) {
                Text("Stop & Finish")
            }
            Button(
                onClick = onCancel,
                enabled = isRecordingOrLoading,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC5221F)),
                modifier = Modifier.weight(1f)
            ) {
                Text("Cancel")
            }
        }

        OutlinedButton(
            onClick = onUnloadModel,
            enabled = snapshot.isModelLoaded && !isActive,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Unload Model (Free RAM)")
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Partial Transcript",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = snapshot.partialTranscript.ifBlank { "-" },
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Final Transcript",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = snapshot.finalTranscript.ifBlank { "-" },
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        if (snapshot.state == VoiceSessionState.CANCELLED) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFF1F3F4))
            ) {
                Text(
                    text = "Session cancelled — microphone released and partial text discarded.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        if (snapshot.state == VoiceSessionState.ERROR && !snapshot.errorMessage.isNullOrBlank()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFCE8E6))
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = "Error [${snapshot.errorCode ?: "UNKNOWN"}]",
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFC5221F)
                    )
                    Text(
                        text = snapshot.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFC5221F)
                    )
                }
            }
        }

        AgentPlanPreviewCard(
            preview = agentPreview,
            onConfirmPlan = onConfirmPlan,
            onRejectPlan = onRejectPlan,
            onCancelPlanning = onCancelPlanning
        )

        ProviderSettingsCard(
            speechMode = snapshot.speechInputMode,
            activeSpeechProvider = snapshot.activeSpeechProvider,
            brainMode = brainMode,
            cloudConfig = cloudConfig,
            hasApiKey = hasApiKey,
            connectionTestStatus = connectionTestStatus,
            isTestingConnection = isTestingConnection,
            isVoiceActive = isRecordingOrLoading,
            loopSnapshot = loopSnapshot,
            canRunLiveLoop = !agentPreview.acceptedTranscript.isNullOrBlank() ||
                snapshot.finalTranscript.isNotBlank(),
            onSelectSpeechMode = onSelectSpeechMode,
            onSelectBrainMode = onSelectBrainMode,
            onSelectCloudProvider = onSelectCloudProvider,
            onSaveCloudSettings = onSaveCloudSettings,
            onClearApiKey = onClearApiKey,
            onTestCloudConnection = onTestCloudConnection,
            onRunLiveLoop = onRunLiveLoop,
            onCancelLiveLoop = onCancelLiveLoop
        )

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
    }
}

@Composable
private fun DebugHarnessScreen(
    serviceConnected: Boolean,
    isRunning: Boolean,
    activePackage: String,
    currentScenario: String,
    currentAction: String,
    currentSnapshotId: String,
    actionCount: Int,
    lastResult: String,
    lastError: String?,
    logs: List<String>,
    onOpenAccessibilitySettings: () -> Unit,
    onRunControlledTest: () -> Unit,
    onRunYouTubeTest: () -> Unit,
    onStopTest: () -> Unit,
    onClearLogs: () -> Unit
) {
    val listState = rememberLazyListState()

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
            listState.animateScrollToItem(logs.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "Nova — Chunk 1 Debug Harness",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (serviceConnected) Color(0xFFE6F4EA) else Color(0xFFFCE8E6)
            )
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = if (serviceConnected) {
                        "Accessibility Service: ENABLED"
                    } else {
                        "Accessibility Service: DISABLED"
                    },
                    fontWeight = FontWeight.SemiBold,
                    color = if (serviceConnected) Color(0xFF137333) else Color(0xFFC5221F)
                )
                if (!serviceConnected) {
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedButton(onClick = onOpenAccessibilitySettings) {
                        Text("Open Accessibility Settings")
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                StatusRow("Scenario", currentScenario)
                StatusRow("Action", "$currentAction  ($actionCount / ${AccessibilityScriptRunner.MAX_ACTIONS})")
                StatusRow("Snapshot", currentSnapshotId)
                StatusRow("Foreground", activePackage)
                StatusRow("Result", lastResult)
                if (!lastError.isNullOrBlank()) {
                    Text(
                        text = "Error: $lastError",
                        color = Color(0xFFC5221F),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        Button(
            onClick = onRunControlledTest,
            enabled = !isRunning,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Run Controlled Automation Test")
        }

        Button(
            onClick = onRunYouTubeTest,
            enabled = !isRunning,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Run YouTube Smoke Test")
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = onStopTest,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC5221F)),
                modifier = Modifier.weight(1f)
            ) {
                Text("Stop Test")
            }
            OutlinedButton(
                onClick = onClearLogs,
                modifier = Modifier.weight(1f)
            ) {
                Text("Clear Log")
            }
        }

        Text(
            text = "Execution Log",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )

        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF1E1E1E), RoundedCornerShape(8.dp))
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            items(logs) { line ->
                Text(
                    text = line,
                    color = Color(0xFFE0E0E0),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
            }
        }
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = "$label:",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace
        )
    }
}
