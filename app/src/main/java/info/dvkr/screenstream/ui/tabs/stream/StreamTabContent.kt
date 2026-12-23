package info.dvkr.screenstream.ui.tabs.stream

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.window.core.layout.WindowSizeClass
import info.dvkr.screenstream.AnchoredAdaptiveBanner
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.module.StreamingModule
import info.dvkr.screenstream.common.module.StreamingModuleManager
import info.dvkr.screenstream.common.network.NetworkMonitor
import info.dvkr.screenstream.common.reconnect.NetworkState
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.settings.VideoSourceType
import info.dvkr.screenstream.common.ui.ExpandableCard
import info.dvkr.screenstream.localrecording.CaptureLock
import info.dvkr.screenstream.overlay.OverlayAutoStart
import info.dvkr.screenstream.pairing.PairingScreen
import info.dvkr.screenstream.pairing.PairingViewModel
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.RecordingState
import info.dvkr.screenstream.remote.ServerRecordingController
import info.dvkr.screenstream.remote.ServerRecordingState
import info.dvkr.screenstream.rtsp.RtspStreamState
import info.dvkr.screenstream.rtsp.RtspStreamingModule
import info.dvkr.screenstream.update.AppUpdateController
import info.dvkr.screenstream.update.AppUpdateState
import info.dvkr.screenstream.usbgrabber.UsbGrabberSource
import info.dvkr.screenstream.webrtc.WebRtcStreamingModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.seconds

@Composable
internal fun StreamTabContent(
    boundsInWindow: Rect,
    onOpenAboutTab: () -> Unit,
    modifier: Modifier = Modifier,
    streamingModulesManager: StreamingModuleManager = koinInject(),
    pairingViewModel: PairingViewModel = koinViewModel(),
    overlayAutoStart: OverlayAutoStart = koinInject(),
    appSettings: AppSettings = koinInject(),
    recordingController: RecordingController = koinInject(),
    serverRecording: ServerRecordingController = koinInject(),
    networkMonitor: NetworkMonitor = koinInject()
) {
    val pairingState = pairingViewModel.state.collectAsStateWithLifecycle()
    val pairingSettingsData = pairingViewModel.pairingSettingsData.collectAsStateWithLifecycle()
    val serverRecordingState = serverRecording.state.collectAsStateWithLifecycle()
    // PairingViewModel keeps the monitor started.
    val network = networkMonitor.current.collectAsStateWithLifecycle()

    // The offline banner below reports the LAST refresh, and that refresh runs once per view model.
    // Coming back to this screen is the other moment worth retrying on, next to connectivity
    // returning; PairingRefreshPolicy decides whether the attempt is actually owed.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { pairingViewModel.onAppForegrounded() }

    val context = LocalContext.current
    val grabberAccessRequester = rememberUsbGrabberAccessRequester()
    val autoStartRequested = overlayAutoStart.requestFlow.collectAsStateWithLifecycle()
    if (autoStartRequested.value) {
        when (pairingState.value) {
            is PairingViewModel.State.Paired -> LaunchedEffect(Unit) {
                // The USB grabber needs no MediaProjection consent, but it needs CAMERA and the USB device
                // permission, and only an activity can ask for them. A grabber that has both is started by the
                // bubble in the background, so landing here with the grabber usually means one is missing: ask
                // first. Whatever the answer, start below - a refusal then shows up as the module's error.
                if (appSettings.data.value.videoSource == VideoSourceType.USB_GRABBER &&
                    UsbGrabberSource.isReadyForBackgroundStart(context).not()
                ) {
                    grabberAccessRequester.request()
                }
                withTimeoutOrNull(10.seconds) {
                    when (val module = streamingModulesManager.activeModuleStateFlow.mapNotNull { it }.first()) {
                        is RtspStreamingModule -> { // RTSP can be started programmatically
                            val streamState = module.streamStateFlow.first { it != RtspStreamState.CONNECTING }
                            module.awaitSettingsLoaded()
                            // Without an address the start would fail after the consent; the module's status card says why.
                            if (module.hasPublishAddress() && streamState == RtspStreamState.IDLE) module.startStream("OverlayAutoStart")
                        }

                        // WHIP: startStream sets startAttemptId, which the WebRTC UI's
                        // ScreenCapturePermissionFlow turns into the MediaProjection consent dialog —
                        // exactly like the in-app Start button. (On Android 14+ the consent dialog is
                        // mandatory per session, so this can't be a silent background start.)
                        // With the USB grabber source there is no consent: the module starts directly.
                        is WebRtcStreamingModule -> module.startStream("OverlayAutoStart")

                        else -> Unit
                    }
                }
                overlayAutoStart.consume()
            }

            PairingViewModel.State.Unpaired, is PairingViewModel.State.Error -> LaunchedEffect(Unit) { overlayAutoStart.consume() }

            else -> Unit
        }
    }

    // The record bubble's start that needs this activity: the module's own start shows the consent, as for a stream.
    val autoStartRecordingRequested = overlayAutoStart.recordingRequestFlow.collectAsStateWithLifecycle()
    if (autoStartRecordingRequested.value) {
        when (pairingState.value) {
            is PairingViewModel.State.Paired -> LaunchedEffect(Unit) {
                if (appSettings.data.value.videoSource == VideoSourceType.USB_GRABBER &&
                    UsbGrabberSource.isReadyForBackgroundStart(context).not()
                ) {
                    grabberAccessRequester.request()
                }
                withTimeoutOrNull(10.seconds) {
                    val module = streamingModulesManager.activeModuleStateFlow.mapNotNull { it }.first()
                    if (module.supportsRecording && recordingController.state.value is RecordingState.Idle) {
                        module.startRecording("OverlayAutoStart")
                    }
                }
                overlayAutoStart.consumeRecording()
            }

            PairingViewModel.State.Unpaired, is PairingViewModel.State.Error -> LaunchedEffect(Unit) { overlayAutoStart.consumeRecording() }

            else -> Unit
        }
    }

    when (val state = pairingState.value) {
        is PairingViewModel.State.Paired -> StreamingModuleContent(
            boundsInWindow = boundsInWindow,
            streamingModulesManager = streamingModulesManager,
            leadingCards = {
                AppUpdateBanner(
                    onClick = onOpenAboutTab,
                    modifier = Modifier
                        .padding(top = 8.dp, start = 16.dp, end = 16.dp)
                        .fillMaxWidth()
                )
                PairedCard(
                    state = state,
                    serverRecording = serverRecordingState.value,
                    online = network.value.state.let { it == NetworkState.AVAILABLE || it == NetworkState.VALIDATED },
                    onServerRecordingChange = serverRecording::setEnabled,
                    onServerRecordingFailureShown = serverRecording::clearFailure,
                    onUnpair = pairingViewModel::unpair,
                    modifier = Modifier
                        .padding(top = 8.dp, start = 16.dp, end = 16.dp)
                        .fillMaxWidth()
                )
            },
            modifier = modifier
        )

        else -> PairingScreen(
            state = state,
            settingsData = pairingSettingsData.value,
            onPair = pairingViewModel::pair,
            modifier = modifier.fillMaxSize()
        )
    }
}

/**
 * One discreet line offering the update that a check already found, and nothing else: no size, no
 * progress, no button. Tapping it opens the About tab, where the whole flow lives.
 *
 * Emits nothing unless the state is exactly [AppUpdateState.Available] - once a download is in flight
 * (or a verified file is waiting to be installed) the Stream tab stays out of the way, and the About
 * tab is the single place that reports it.
 */
@Composable
private fun AppUpdateBanner(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    appUpdateController: AppUpdateController = koinInject()
) {
    val updateState = appUpdateController.state.collectAsStateWithLifecycle()
    val available = updateState.value as? AppUpdateState.Available ?: return

    Surface(
        modifier = modifier.clickable(onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = painterResource(R.drawable.download_24px),
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = stringResource(id = R.string.app_update_banner, available.info.version),
                modifier = Modifier
                    .padding(start = 12.dp)
                    .weight(1F),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

@Composable
private fun PairedCard(
    state: PairingViewModel.State.Paired,
    serverRecording: ServerRecordingState,
    online: Boolean,
    onServerRecordingChange: (Boolean) -> Unit,
    onServerRecordingFailureShown: () -> Unit,
    onUnpair: () -> Unit,
    modifier: Modifier = Modifier
) {
    val showUnpairDialog = rememberSaveable { mutableStateOf(false) }

    ElevatedCard(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1F)) {
                Text(
                    text = stringResource(id = R.string.app_pairing_paired, state.streamName),
                    style = MaterialTheme.typography.titleMedium
                )
                if (state.offline) {
                    Text(
                        text = stringResource(id = R.string.app_pairing_offline),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
            TextButton(onClick = { showUnpairDialog.value = true }) {
                Text(text = stringResource(id = R.string.app_pairing_unpair))
            }
        }
        if (serverRecording.supported) {
            val checked = serverRecording.enabled == true
            val switchEnabled = online && serverRecording.enabled != null && serverRecording.pending.not()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(value = checked, enabled = switchEnabled, role = Role.Switch, onValueChange = onServerRecordingChange)
                    .padding(start = 16.dp, end = 10.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(id = R.string.app_server_recording),
                    modifier = Modifier
                        .padding(vertical = 8.dp)
                        .weight(1F),
                    style = MaterialTheme.typography.bodyLarge
                )
                Switch(checked = checked, onCheckedChange = null, modifier = Modifier.scale(0.7F), enabled = switchEnabled)
            }
            if (serverRecording.failed) {
                Text(
                    text = stringResource(id = R.string.app_server_recording_failed),
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                LaunchedEffect(serverRecording.failed) {
                    delay(5.seconds)
                    onServerRecordingFailureShown()
                }
            }
        }
    }

    if (showUnpairDialog.value) {
        AlertDialog(
            onDismissRequest = { showUnpairDialog.value = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        showUnpairDialog.value = false
                        onUnpair.invoke()
                    }
                ) {
                    Text(text = stringResource(id = R.string.app_pairing_unpair))
                }
            },
            dismissButton = {
                TextButton(onClick = { showUnpairDialog.value = false }) {
                    Text(text = stringResource(id = android.R.string.cancel))
                }
            },
            title = { Text(text = stringResource(id = R.string.app_pairing_unpair_title)) },
            text = { Text(text = stringResource(id = R.string.app_pairing_unpair_message)) },
            shape = MaterialTheme.shapes.large
        )
    }
}

/**
 * The active module's screen, with the cards ([leadingCards], the mode and the video source) as its header: the module
 * puts them over its own cards in one scroll, so the whole tab scrolls as one surface - a drag anywhere, the grabber's
 * preview included, moves all of it - while the module's Start button stays pinned to the bottom.
 */
@Composable
private fun StreamingModuleContent( //TODO Add foldable support
    boundsInWindow: Rect,
    streamingModulesManager: StreamingModuleManager,
    leadingCards: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    recordingController: RecordingController = koinInject()
) {
    val activeModule = streamingModulesManager.activeModuleStateFlow.collectAsStateWithLifecycle()
    val windowWidthSizeClass = with(currentWindowAdaptiveInfo().windowSizeClass) {
        when {
            isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_EXPANDED_LOWER_BOUND) -> StreamingModule.WindowWidthSizeClass.EXPANDED
            isWidthAtLeastBreakpoint(WindowSizeClass.WIDTH_DP_MEDIUM_LOWER_BOUND) -> StreamingModule.WindowWidthSizeClass.MEDIUM
            else -> StreamingModule.WindowWidthSizeClass.COMPACT
        }
    }

    // The video source is read when the capture starts, so it stays locked while a stream or a recording holds it.
    val captureLock = remember(activeModule.value, recordingController) {
        val module = activeModule.value
        combine(
            module?.isStreaming ?: flowOf(false),
            module?.isCapturing ?: flowOf(false),
            recordingController.state
        ) { streaming, capturing, recording -> CaptureLock.of(streaming, capturing, recording) }
    }.collectAsStateWithLifecycle(initialValue = null)

    // Movable: a mode switch hands the cards from one module's screen to the next - through the moment with no module
    // below - instead of building them anew, so they keep their state (the mode card stays open, an open preview is
    // not reopened nor scrolled to again).
    val cards = remember(streamingModulesManager) {
        movableContentOf { bounds: Rect, lock: CaptureLock?, leading: @Composable () -> Unit ->
            StreamTabCards(
                boundsInWindow = bounds,
                streamingModulesManager = streamingModulesManager,
                captureLock = lock,
                leadingCards = leading
            )
        }
    }
    val header: @Composable () -> Unit = { cards(boundsInWindow, captureLock.value, leadingCards) }

    val module = activeModule.value
    if (module != null) {
        module.StreamUIContent(windowWidthSizeClass = windowWidthSizeClass, modifier = modifier, header = header)
    } else {
        // A mode switch stops one module before it starts the next: meanwhile the cards stand alone.
        Column(modifier = modifier.verticalScroll(rememberScrollState())) { header() }
    }
}

/** With debug options off the stored choice does not run (StreamingModuleManager.selectedModuleIdFlow). */
internal fun showModuleSelector(moduleCount: Int, debugOptionsEnabled: Boolean): Boolean = moduleCount > 1 && debugOptionsEnabled

/** The header of the Stream tab, emitted into the scrolled column of the module's screen. */
@Composable
private fun StreamTabCards(
    boundsInWindow: Rect,
    streamingModulesManager: StreamingModuleManager,
    captureLock: CaptureLock?,
    leadingCards: @Composable () -> Unit,
    appSettings: AppSettings = koinInject()
) {
    leadingCards()
    val width = with(LocalDensity.current) { boundsInWindow.width.toDp() }
    val appSettingsData = appSettings.data.collectAsStateWithLifecycle()
    val showSelector = showModuleSelector(streamingModulesManager.modules.size, appSettingsData.value.debugOptionsEnabled)
    if (width >= 800.dp) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1F), verticalArrangement = Arrangement.Center) {
                if (showSelector) {
                    StreamingModuleSelector(
                        streamingModulesManager = streamingModulesManager,
                        modifier = Modifier
                            .padding(top = 8.dp, start = 16.dp, end = 8.dp, bottom = 8.dp)
                            .fillMaxWidth()
                    )
                }
                VideoSourceCard(
                    captureLock = captureLock,
                    modifier = Modifier
                        .padding(top = if (showSelector) 0.dp else 8.dp, start = 16.dp, end = 8.dp, bottom = 8.dp)
                        .fillMaxWidth()
                )
                RecordingCardIfSupported(
                    streamingModulesManager = streamingModulesManager,
                    modifier = Modifier
                        .padding(start = 16.dp, end = 8.dp, bottom = 8.dp)
                        .fillMaxWidth()
                )
            }
            Column(modifier = Modifier.weight(1F)) {
                AnchoredAdaptiveBanner(modifier = Modifier.fillMaxWidth())
            }
        }
    } else {
        Column(modifier = Modifier.fillMaxWidth()) {
            AnchoredAdaptiveBanner(modifier = Modifier.fillMaxWidth())
            if (showSelector) {
                StreamingModuleSelector(
                    streamingModulesManager = streamingModulesManager,
                    modifier = Modifier
                        .padding(top = 8.dp, start = 16.dp, end = 16.dp, bottom = 8.dp)
                        .fillMaxWidth()
                )
            }
            VideoSourceCard(
                captureLock = captureLock,
                modifier = Modifier
                    .padding(top = if (showSelector) 0.dp else 8.dp, start = 16.dp, end = 16.dp, bottom = 8.dp)
                    .fillMaxWidth()
            )
            RecordingCardIfSupported(
                streamingModulesManager = streamingModulesManager,
                modifier = Modifier
                    .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                    .fillMaxWidth()
            )
        }
    }
}

@Composable
private fun StreamingModuleSelector(
    streamingModulesManager: StreamingModuleManager,
    modifier: Modifier = Modifier,
    scope: CoroutineScope = rememberCoroutineScope(),
) {
    val selectedModuleId = streamingModulesManager.selectedModuleIdFlow
        .collectAsStateWithLifecycle(initialValue = AppSettings.Default.STREAMING_MODULE)

    val adaptiveInfo = currentWindowAdaptiveInfo()
    val expanded = rememberSaveable {
        mutableStateOf(adaptiveInfo.windowSizeClass.isHeightAtLeastBreakpoint(WindowSizeClass.HEIGHT_DP_MEDIUM_LOWER_BOUND))
    }

    ExpandableCard(
        expanded = expanded.value,
        onExpandedChange = { expanded.value = it },
        headerContent = {
            Column(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 48.dp),
            ) {
                Text(
                    text = stringResource(id = R.string.app_tab_stream_select_mode),
                    style = MaterialTheme.typography.titleMedium
                )
            }
        },
        modifier = modifier,
        contentModifier = Modifier.selectableGroup(),
    ) {
        streamingModulesManager.modules.forEach { module ->
            ModuleSelectorRow(
                module = module,
                selectedModuleId = selectedModuleId.value,
                onModuleSelect = { moduleId -> scope.launch { streamingModulesManager.selectStreamingModule(moduleId) } },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun ModuleSelectorRow(
    module: StreamingModule,
    selectedModuleId: StreamingModule.Id,
    onModuleSelect: (StreamingModule.Id) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.selectable(
            selected = module.id == selectedModuleId,
            onClick = { onModuleSelect.invoke(module.id) },
            role = Role.RadioButton
        ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val openDescriptionDialog = rememberSaveable { mutableStateOf(false) }

        RadioButton(selected = module.id == selectedModuleId, onClick = null, modifier = Modifier.padding(start = 8.dp))

        Text(
            text = stringResource(id = module.nameResource),
            modifier = Modifier
                .padding(start = 16.dp)
                .weight(1F),
            style = MaterialTheme.typography.titleMedium
        )

        IconButton(onClick = { openDescriptionDialog.value = true }) {
            Icon(
                painter = painterResource(R.drawable.help_24px),
                contentDescription = stringResource(id = module.descriptionResource),
                tint = MaterialTheme.colorScheme.primary
            )
        }

        if (openDescriptionDialog.value) {
            AlertDialog(
                onDismissRequest = { openDescriptionDialog.value = false },
                confirmButton = {
                    TextButton(onClick = { openDescriptionDialog.value = false }) {
                        Text(text = stringResource(id = android.R.string.ok))
                    }
                },
                title = {
                    Text(
                        text = stringResource(id = module.nameResource),
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center
                    )
                },
                text = {
                    Text(
                        text = stringResource(id = module.detailsResource),
                        modifier = Modifier.verticalScroll(rememberScrollState())
                    )
                },
                shape = MaterialTheme.shapes.large
            )
        }
    }
}
