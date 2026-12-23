package info.dvkr.screenstream.rtsp.ui

import android.Manifest
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessStarted
import info.dvkr.screenstream.common.findActivity
import info.dvkr.screenstream.common.getAppSettingsIntent
import info.dvkr.screenstream.common.isPermissionGranted
import info.dvkr.screenstream.common.module.StreamingModule
import info.dvkr.screenstream.common.notification.NotificationHelper
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.settings.VideoSourceType
import info.dvkr.screenstream.common.ui.DoubleClickProtection
import info.dvkr.screenstream.common.ui.get
import info.dvkr.screenstream.common.ui.mediaprojection.ScreenCapturePermissionFlow
import info.dvkr.screenstream.common.ui.mediaprojection.rememberScreenCaptureStartRequester
import info.dvkr.screenstream.common.shouldShowPermissionRationale
import info.dvkr.screenstream.rtsp.R
import info.dvkr.screenstream.rtsp.internal.RtspEvent
import info.dvkr.screenstream.rtsp.internal.RtspStreamingService
import info.dvkr.screenstream.rtsp.internal.rtsp.isPublishAddress
import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.rtsp.ui.main.cards.AudioCard
import info.dvkr.screenstream.rtsp.ui.main.cards.ClientSettingsCard
import info.dvkr.screenstream.rtsp.ui.main.cards.ErrorCard
import info.dvkr.screenstream.rtsp.ui.main.cards.StatusCard
import info.dvkr.screenstream.rtsp.ui.main.cards.VideoCard
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RtspMainScreenUI(
    rtspStateFlow: StateFlow<RtspState>,
    sendEvent: (event: RtspEvent) -> Unit,
    onProjectionGranted: (startAttemptId: String, intent: Intent) -> Unit,
    startRecording: () -> Unit,
    windowWidthSizeClass: StreamingModule.WindowWidthSizeClass,
    header: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    rtspSettings: RtspSettings = koinInject(),
    appSettings: AppSettings = koinInject(),
    notificationHelper: NotificationHelper = koinInject()
) {
    val rtspState = rtspStateFlow.collectAsStateWithLifecycle()
    val rtspSettingsState = rtspSettings.data.collectAsStateWithLifecycle()
    val rtspSettingsLoaded = rtspSettings.loaded.collectAsStateWithLifecycle()
    val appSettingsState = appSettings.data.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val screenCaptureStartRequester = rememberScreenCaptureStartRequester()
    val context = LocalContext.current
    val state = rtspState.value
    val settings = rtspSettingsState.value
    val selectedMode = settings.mode
    val usbGrabberSource = appSettingsState.value.videoSource == VideoSourceType.USB_GRABBER
    val debugOptionsEnabled = appSettingsState.value.debugOptionsEnabled
    // A consent denied for a recording start: the Retry dialog's "Try again" starts the recording again, not a stream.
    val retryRecording = rememberSaveable { mutableStateOf(false) }
    // The USB grabber needs no MediaProjection: no education dialog and no consent, straight to the service. Neither
    // does a stream joining a capture a recording holds.
    val requestStreamStart: () -> Unit = {
        retryRecording.value = false
        if (usbGrabberSource || state.isCapturing) {
            sendEvent(
                RtspStreamingService.InternalEvent.StartStream(
                    permissionEducationShown = false,
                    clearStartupPolicyError = state.error?.isStartupPolicyError() == true
                )
            )
        } else {
            screenCaptureStartRequester.request()
        }
    }
    val activity = remember(context) { context.findActivity() }
    val recordAudioDeniedOnce = rememberSaveable { mutableStateOf(false) }
    val appSettingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.isPermissionGranted(Manifest.permission.RECORD_AUDIO)) requestStreamStart()
    }
    val recordAudioLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            recordAudioDeniedOnce.value = false
            requestStreamStart()
        } else if (activity.shouldShowPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            recordAudioDeniedOnce.value = true
        } else if (recordAudioDeniedOnce.value) {
            appSettingsLauncher.launch(context.getAppSettingsIntent())
        } else {
            recordAudioDeniedOnce.value = true
        }
    }
    val updateSettings: (RtspSettings.Data.() -> RtspSettings.Data) -> Unit = { transform ->
        scope.launch { rtspSettings.updateData(transform) }
    }

    // This fork only exposes CLIENT (push) mode in the UI. SERVER/ONVIF code is kept but its UI is
    // hidden, so coerce any previously persisted SERVER selection back to CLIENT to keep the
    // streaming service and the UI consistent.
    LaunchedEffect(settings.mode) {
        if (settings.mode != RtspSettings.Values.Mode.CLIENT) {
            rtspSettings.updateData { copy(mode = RtspSettings.Values.Mode.CLIENT) }
        }
    }

    BoxWithConstraints(modifier = modifier) {
        ScreenCapturePermissionFlow(
            startRequester = screenCaptureStartRequester,
            permissionScopeKey = "rtsp",
            startAttemptId = state.startAttemptId?.takeIf { state.waitingCastPermission },
            onStartRequested = onStartRequested@{ educationShown ->
                if (retryRecording.value) {
                    retryRecording.value = false
                    startRecording()
                    return@onStartRequested
                }
                if (state.isStreaming) return@onStartRequested
                sendEvent(
                    RtspStreamingService.InternalEvent.StartStream(
                        permissionEducationShown = educationShown,
                        clearStartupPolicyError = state.error?.isStartupPolicyError() == true
                    )
                )
            },
            onPermissionGranted = { startAttemptId, intent -> if (state.startAttemptId == startAttemptId) onProjectionGranted(startAttemptId, intent) },
            onPermissionDenied = { startAttemptId ->
                if (state.startAttemptId == startAttemptId) {
                    retryRecording.value = state.startForRecording
                    sendEvent(RtspEvent.CastPermissionsDenied(startAttemptId))
                }
            },
        )

        // One scroll for the whole screen: the app's header, then this module's cards. Not a lazy grid: the header
        // must stay composed while scrolled away (it can hold the grabber's live picture), and the cards are few.
        val scrollState = rememberScrollState()
        // Where this module's cards start in the scrolled content - right under the header.
        val cardsTop = remember { mutableIntStateOf(0) }
        val outerBringIntoViewSpec = LocalBringIntoViewSpec.current
        val buttonClearancePx = with(LocalDensity.current) { BUTTON_CLEARANCE.toPx() }
        val clearOfButton = remember(buttonClearancePx) { ClearOfButtonBringIntoViewSpec(buttonClearancePx) }
        val columns = if (maxWidth >= 800.dp) 2 else 1
        // Read by the scroll below only; what it holds (dialogs included) gets the usual spec back.
        CompositionLocalProvider(LocalBringIntoViewSpec provides clearOfButton) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
            ) {
                CompositionLocalProvider(LocalBringIntoViewSpec provides outerBringIntoViewSpec) {
                    header()
                    StaggeredColumns(
                        columns = columns,
                        modifier = Modifier
                            .onPlaced { cardsTop.intValue = it.positionInParent().y.roundToInt() }
                            .padding(start = 8.dp, end = 8.dp, bottom = BUTTON_CLEARANCE)
                    ) {
                        state.error?.takeIf { error ->
                            error is RtspError.UnknownError ||
                                    error is RtspError.NotificationPermissionRequired ||
                                    error is RtspError.LocalNetworkPermissionRequired ||
                                    error is RtspError.UsbGrabberFailure ||
                                    error.isStartupPolicyError()
                        }?.let { error ->
                            ErrorCard(
                                error = error,
                                sendEvent = sendEvent,
                                audioEnabled = settings.enableMic || settings.enableDeviceAudio,
                                retryStartupPolicyError = { requestStreamStart() },
                                allowMicrophone = { recordAudioLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                                openNotificationSettings = {
                                    context.startActivity(notificationHelper.getStreamNotificationSettingsIntent())
                                },
                                openLocalNetworkSettings = {
                                    context.startActivity(context.getAppSettingsIntent())
                                },
                                modifier = Modifier.padding(8.dp)
                            )
                        }

                        StatusCard(
                            clientStatus = state.clientStatus,
                            error = state.error,
                            reconnectAttempt = state.reconnectAttempt,
                            reconnectError = state.reconnectError,
                            settingsLoaded = rtspSettingsLoaded.value,
                            settings = settings,
                            modifier = Modifier.padding(8.dp)
                        )
                        if (selectedMode == RtspSettings.Values.Mode.CLIENT && debugOptionsEnabled) {
                            ClientSettingsCard(
                                settings = settings,
                                updateSettings = updateSettings,
                                windowWidthSizeClass = windowWidthSizeClass,
                                enabled = state.isStreaming.not(),
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                        // The encoder settings stay locked while the capture is up: a recording holds it, and a stream
                        // joining it takes them as they are.
                        if (debugOptionsEnabled) {
                            VideoCard(
                                isStreaming = state.isCapturing,
                                usbGrabberSource = usbGrabberSource,
                                selectedVideoEncoder = state.selectedVideoEncoder,
                                settings = settings,
                                updateSettings = updateSettings,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                        AudioCard(
                            isStreaming = state.isStreaming || state.waitingCastPermission || state.startAttemptId != null,
                            encoderLocked = state.isCapturing || state.waitingCastPermission || state.startAttemptId != null,
                            deviceAudioAvailable = usbGrabberSource.not(),
                            showEncoder = debugOptionsEnabled,
                            selectedAudioEncoder = state.selectedAudioEncoder,
                            settings = settings,
                            updateSettings = updateSettings,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }
            }
        }

        // A new error shows first among this module's cards: bring their top to the top of the screen. Not for the one
        // already there when the screen opens - it opens at the top, the header in view.
        LaunchedEffect(scrollState) {
            snapshotFlow { rtspState.value.error }
                .drop(1)
                .filterNotNull()
                .collect { scrollState.animateScrollTo(cardsTop.intValue) }
        }

        val doubleClickProtection = remember { DoubleClickProtection.get() }

        val mediaServerUrlError = selectedMode == RtspSettings.Values.Mode.CLIENT && isPublishAddress(settings.serverAddress).not()

        Button(
            onClick = dropUnlessStarted {
                doubleClickProtection.processClick {
                    if (state.isStreaming) {
                        sendEvent(RtspEvent.Intentable.StopStream("User action: Button"))
                    } else {
                        requestStreamStart()
                    }
                }
            },
            modifier = Modifier
                .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                .align(alignment = Alignment.BottomCenter),
            enabled = state.isBusy.not() && mediaServerUrlError.not(),
            shape = MaterialTheme.shapes.medium,
            contentPadding = PaddingValues(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 16.dp),
            elevation = ButtonDefaults.buttonElevation(
                defaultElevation = 3.0.dp,
                pressedElevation = 3.0.dp,
                focusedElevation = 3.0.dp,
                hoveredElevation = 6.0.dp
            )
        ) {
            Crossfade(targetState = state.isStreaming, label = "StreamingButtonCrossfade") { isStreaming ->
                Icon(
                    painter = painterResource(if (isStreaming) R.drawable.stop_24px else R.drawable.play_arrow_24px),
                    contentDescription = null
                )
            }
            Spacer(modifier = Modifier.size(ButtonDefaults.IconSpacing))
            Text(
                text = stringResource(id = if (state.isStreaming) R.string.rtsp_stream_stop else R.string.rtsp_stream_start),
                style = MaterialTheme.typography.titleMedium
            )
        }
    }
}

// The bottom of the scroll the Start button floats over (its height and margin, and a little air): the content ends
// this far up, and what is brought into view stops above it.
private val BUTTON_CLEARANCE = 64.dp

/**
 * [columns] side by side, each card going to the one that ends highest - the staggered grid this screen used to be, but
 * composed whole, so it can sit in the screen's single scroll under the header. Every card is as wide as its column.
 */
@Composable
private fun StaggeredColumns(columns: Int, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val columnWidth = constraints.maxWidth / columns
        val columnHeights = IntArray(columns)
        val placed = measurables.map { measurable ->
            val placeable = measurable.measure(Constraints.fixedWidth(columnWidth))
            val column = columnHeights.indices.minBy { columnHeights[it] }
            val position = IntOffset(column * columnWidth, columnHeights[column])
            columnHeights[column] += placeable.height
            placeable to position
        }
        layout(constraints.maxWidth, columnHeights.max().coerceIn(constraints.minHeight, constraints.maxHeight)) {
            placed.forEach { (placeable, position) -> placeable.place(position) }
        }
    }
}

/**
 * The default bring-into-view - the least scroll that shows the whole thing - for a viewport whose bottom [clearancePx]
 * the Start button covers: what is brought into view (the grabber's preview as it opens, a focused field) ends above
 * the button, not behind it.
 */
@OptIn(ExperimentalFoundationApi::class)
private class ClearOfButtonBringIntoViewSpec(private val clearancePx: Float) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val visibleSize = (containerSize - clearancePx).coerceAtLeast(0F)
        val trailingEdge = offset + size
        return when {
            offset >= 0F && trailingEdge <= visibleSize -> 0F // Already in view.
            offset < 0F && trailingEdge > visibleSize -> 0F // Larger than the view, and filling it.
            abs(offset) < abs(trailingEdge - visibleSize) -> offset
            else -> trailingEdge - visibleSize
        }
    }
}
