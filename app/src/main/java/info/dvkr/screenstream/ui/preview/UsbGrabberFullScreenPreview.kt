package info.dvkr.screenstream.ui.preview

import android.content.Context
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.R
import info.dvkr.screenstream.SingleActivity
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.StreamingModule
import info.dvkr.screenstream.common.module.StreamingModuleManager
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.settings.VideoSourceType
import info.dvkr.screenstream.common.ui.OverlayBubbleState
import info.dvkr.screenstream.overlay.OverlayAutoStart
import info.dvkr.screenstream.overlay.PreviewWindowService
import info.dvkr.screenstream.rtsp.RtspStreamingModule
import info.dvkr.screenstream.ui.tabs.stream.rememberUsbGrabberAccessRequester
import info.dvkr.screenstream.usbgrabber.UsbGrabberPreviewScale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val CONTROLS_TIMEOUT = 3.seconds

// recoverError() goes through the module's event queue; the start waits this long for it to land.
private val RECOVER_WAIT = 3.seconds

// The screen without a cached consent never becomes startable from here, so its start waits only for the recovery.
private val RECOVER_SETTLE = 500.milliseconds

// Long enough for the grabber start of either module; the stream itself may take longer to reach a viewer.
private val START_WAIT = 10.seconds

private val HINT_DURATION = 5.seconds

/**
 * The full-screen preview, over the whole app while [UsbGrabberPreviewViewModel.fullScreen] is set - whichever
 * video source the stream uses: the screen can be streamed while it shows the grabber's picture. A layer of
 * SingleActivity, not an activity of its own: the streaming modules live and take their start/stop calls with
 * SingleActivity, and a USB attach - a re-plugged grabber, mid-flight - reaches it through onNewIntent instead of
 * stacking a second SingleActivity over a preview activity.
 */
@Composable
internal fun UsbGrabberFullScreenPreviewHost(
    modifier: Modifier = Modifier,
    viewModel: UsbGrabberPreviewViewModel = koinViewModel()
) {
    val fullScreen = viewModel.fullScreen.collectAsStateWithLifecycle()
    if (fullScreen.value) UsbGrabberFullScreenPreview(viewModel = viewModel, modifier = modifier)
}

/** The stream preview's full screen takes over from this one: the picture goes back to its floating window where it can. */
internal fun UsbGrabberPreviewViewModel.leaveFullScreenForAnother(context: Context) {
    if (PreviewWindowService.isSupported && Settings.canDrawOverlays(context)) PreviewWindowService.show(context)
    closeFullScreen()
}

@Composable
private fun UsbGrabberFullScreenPreview(
    viewModel: UsbGrabberPreviewViewModel,
    modifier: Modifier = Modifier,
    streamingModulesManager: StreamingModuleManager = koinInject()
) {
    val context = LocalContext.current
    FullScreenWindow(viewModel) { viewModel.leaveFullScreenForAnother(context) }
    UsbGrabberPreviewUser(viewModel)
    BackHandler { viewModel.closeFullScreen() }

    // The window takes over: the full screen closes and the app goes to the back, so the user lands where they were
    // before it (the launcher, or the app they came from). The full screen closes first, in this same call: its
    // orientation and system bars are restored on the next frame, before the activity stops - a stopped activity's
    // composition would only catch up when the user comes back.
    val activity = LocalActivity.current
    val showWindow = rememberFloatingWindowRequest(show = { PreviewWindowService.show(it) }, onShown = {
        viewModel.closeFullScreen()
        if (activity is SingleActivity) activity.moveToBackForFloatingWindow() else activity?.moveTaskToBack(true)
    })

    val state = viewModel.state.collectAsStateWithLifecycle()
    val scale = rememberSaveable { mutableStateOf(UsbGrabberPreviewScale.FIT) }
    val showingPicture = state.value is UsbGrabberPreviewViewModel.State.Showing

    val activeModule = streamingModulesManager.activeModuleStateFlow.collectAsStateWithLifecycle()
    val streamState = remember(activeModule.value) {
        activeModule.value?.let { module ->
            combine(module.isStreaming, module.hasActiveConsumer) { streaming, activeConsumer -> OverlayBubbleState.of(streaming, activeConsumer) }
        }
            ?: flowOf(OverlayBubbleState.IDLE)
    }.collectAsStateWithLifecycle(initialValue = OverlayBubbleState.IDLE)

    // The controls hide after a few seconds without a touch and come back on a tap, and on any change of the
    // stream's state. With no picture there is nothing to uncover: they stay.
    val controlsVisible = remember { mutableStateOf(true) }
    val touches = remember { mutableIntStateOf(0) }
    val onTouch: () -> Unit = { touches.intValue++ }
    LaunchedEffect(streamState.value) {
        controlsVisible.value = true
        onTouch()
    }
    LaunchedEffect(controlsVisible.value, touches.intValue, showingPicture) {
        if (controlsVisible.value && showingPicture) {
            delay(CONTROLS_TIMEOUT)
            controlsVisible.value = false
        }
    }

    Box(modifier = modifier.background(Color.Black)) {
        val current = state.value
        if (current is UsbGrabberPreviewViewModel.State.Showing) {
            UsbGrabberPicture(current.format, scale.value, viewModel, Modifier.fillMaxSize())
        }

        // Over the picture (the SurfaceView would otherwise take the touch) and over the app underneath.
        Box(
            modifier = Modifier
                .matchParentSize()
                .pointerInput(Unit) {
                    detectTapGestures {
                        controlsVisible.value = controlsVisible.value.not()
                        onTouch()
                    }
                }
        )

        when (current) {
            is UsbGrabberPreviewViewModel.State.Unavailable -> UnavailableContent(
                state = current,
                viewModel = viewModel,
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 48.dp)
            )

            UsbGrabberPreviewViewModel.State.Idle, UsbGrabberPreviewViewModel.State.Opening ->
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center), color = Color.White)

            is UsbGrabberPreviewViewModel.State.Showing -> Unit
        }

        AnimatedVisibility(
            visible = controlsVisible.value || showingPicture.not(),
            modifier = Modifier.matchParentSize(),
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            FullScreenControls(
                format = (current as? UsbGrabberPreviewViewModel.State.Showing)?.format?.let {
                    stringResource(id = R.string.app_usb_grabber_preview_format, it.width, it.height, it.fps)
                },
                scale = scale.value,
                onScaleChange = {
                    scale.value = it
                    onTouch()
                },
                streamState = streamState.value,
                module = activeModule.value,
                onClose = viewModel::closeFullScreen,
                onFloatingWindow = if (PreviewWindowService.isSupported) showWindow else null,
                onTouch = onTouch,
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(16.dp)
            )
        }
    }
}

@Composable
private fun UnavailableContent(
    state: UsbGrabberPreviewViewModel.State.Unavailable,
    viewModel: UsbGrabberPreviewViewModel,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val accessRequester = rememberUsbGrabberAccessRequester()
    val requestInProgress = remember { mutableStateOf(false) }

    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        UsbGrabberPreviewMessage(state)
        Spacer(modifier = Modifier.size(16.dp))
        ControlPill(
            onClick = {
                if (state.needsAccess) {
                    // The Stream tab's Allow flow: CAMERA, then the USB permission.
                    requestInProgress.value = true
                    scope.launch {
                        try {
                            accessRequester.request()
                        } finally {
                            requestInProgress.value = false
                            viewModel.retry()
                        }
                    }
                } else {
                    viewModel.retry()
                }
            },
            enabled = requestInProgress.value.not()
        ) {
            Text(
                text = stringResource(id = if (state.needsAccess) R.string.app_usb_grabber_allow else R.string.app_usb_grabber_preview_retry),
                style = MaterialTheme.typography.labelLarge
            )
        }
    }
}

@Composable
private fun FullScreenControls(
    format: String?,
    scale: UsbGrabberPreviewScale,
    onScaleChange: (UsbGrabberPreviewScale) -> Unit,
    streamState: OverlayBubbleState,
    module: StreamingModule?,
    onClose: () -> Unit,
    onFloatingWindow: (() -> Unit)?,
    onTouch: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier) {
        ControlPill(onClick = onClose, modifier = Modifier.align(Alignment.TopStart)) {
            Icon(
                painter = painterResource(R.drawable.arrow_back_24px),
                contentDescription = stringResource(id = R.string.app_usb_grabber_preview_close),
                modifier = Modifier.size(20.dp)
            )
        }

        if (format != null) {
            ControlPill(onClick = null, modifier = Modifier.align(Alignment.TopCenter)) {
                Text(text = format, style = MaterialTheme.typography.labelLarge)
            }

            ControlPill(
                onClick = { onScaleChange(if (scale == UsbGrabberPreviewScale.FIT) UsbGrabberPreviewScale.FILL else UsbGrabberPreviewScale.FIT) },
                modifier = Modifier.align(Alignment.TopEnd)
            ) {
                Icon(painter = painterResource(R.drawable.aspect_ratio_24px), contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(
                        id = when (scale) {
                            UsbGrabberPreviewScale.FIT -> R.string.app_usb_grabber_preview_fit
                            UsbGrabberPreviewScale.FILL -> R.string.app_usb_grabber_preview_fill
                        }
                    ),
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }

        if (module != null) {
            StreamControl(
                module = module,
                streamState = streamState,
                onTouch = onTouch,
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }

        if (onFloatingWindow != null) {
            ControlPill(onClick = onFloatingWindow, modifier = Modifier.align(Alignment.BottomEnd)) {
                Icon(painter = painterResource(R.drawable.picture_in_picture_24px), contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(text = stringResource(id = R.string.app_usb_grabber_window_short), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/**
 * Starts and stops the stream, of whichever video source is selected, through the active module's generic API -
 * the floating button's way. The grabber needs no screen-capture consent, and neither does the screen with a consent
 * cached earlier in this process (Android 13 and older): those start directly. The screen without one goes through
 * the Stream tab's own start, which shows the system consent over the full screen - the floating button's route
 * through the app, without its return to the previous app, so the full screen stays when the stream goes live. An
 * error an earlier session left (the grabber unplugged...) blocks a start: it is cleared first, as the Retry on the
 * Stream tab's error card does.
 */
@Composable
private fun StreamControl(
    module: StreamingModule,
    streamState: OverlayBubbleState,
    onTouch: () -> Unit,
    modifier: Modifier = Modifier,
    appSettings: AppSettings = koinInject(),
    overlayAutoStart: OverlayAutoStart = koinInject()
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val starting = remember(module) { mutableStateOf(false) }
    val startFailed = remember(module) { mutableStateOf(false) }
    val streaming = streamState != OverlayBubbleState.IDLE

    LaunchedEffect(startFailed.value) {
        if (startFailed.value) {
            delay(HINT_DURATION)
            startFailed.value = false
        }
    }

    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (startFailed.value) {
            Text(
                text = stringResource(id = R.string.app_usb_grabber_preview_stream_failed),
                modifier = Modifier
                    .padding(bottom = 8.dp)
                    .background(Color.Black.copy(alpha = 0.6F), MaterialTheme.shapes.small)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                color = Color.White,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodySmall
            )
        }
        ControlPill(
            onClick = {
                onTouch()
                if (streaming) {
                    module.stopStream("UsbGrabberPreview")
                } else {
                    starting.value = true
                    startFailed.value = false
                    scope.launch {
                        try {
                            // No address: nothing can start, so the hint at once. recoverError() is not sent: it would drop a
                            // cached consent and abort a recording start.
                            if (module is RtspStreamingModule) {
                                module.awaitSettingsLoaded()
                                if (module.hasPublishAddress().not()) {
                                    XLog.i(module.getLog("UsbGrabberPreview", "No usable publish address"))
                                    startFailed.value = true
                                    return@launch
                                }
                            }
                            val screen = appSettings.data.value.videoSource != VideoSourceType.USB_GRABBER
                            if (module.canStartStreamFromBackground().not()) {
                                module.recoverError()
                                withTimeoutOrNull(if (screen) RECOVER_SETTLE else RECOVER_WAIT) {
                                    while (module.canStartStreamFromBackground().not()) delay(100.milliseconds)
                                }
                            }
                            val started = when {
                                module.canStartStreamFromBackground() -> {
                                    module.startStream("UsbGrabberPreview")
                                    withTimeoutOrNull(START_WAIT) { module.isStreaming.first { it } } != null
                                }

                                // The consent, through the Stream tab (selected underneath for it). Done once the stream
                                // runs or the system dialog took over the screen (pausing the activity); a start that
                                // shows neither was refused by the module, which says why on the Stream tab.
                                screen -> {
                                    overlayAutoStart.request()
                                    withTimeoutOrNull(START_WAIT) {
                                        merge(
                                            module.isStreaming.filter { it },
                                            lifecycle.currentStateFlow.filter { it.isAtLeast(Lifecycle.State.RESUMED).not() }
                                        ).first()
                                    } != null
                                }

                                else -> false
                            }
                            if (started.not()) {
                                XLog.i(module.getLog("UsbGrabberPreview", "Stream did not start"))
                                startFailed.value = true
                            }
                        } finally {
                            starting.value = false
                        }
                    }
                }
            },
            enabled = starting.value.not()
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .background(
                            color = when (streamState) {
                                // The floating button's colours.
                                OverlayBubbleState.IDLE -> Color(0xFF78909C)
                                OverlayBubbleState.CONNECTING -> Color(0xFFF9A825)
                                OverlayBubbleState.ACTIVE -> Color(0xFF43A047)
                            },
                            shape = CircleShape
                        )
                )
                val stateText = when {
                    starting.value -> stringResource(id = R.string.app_usb_grabber_preview_stream_starting)
                    streamState == OverlayBubbleState.CONNECTING -> stringResource(id = R.string.app_usb_grabber_preview_stream_connecting)
                    streamState == OverlayBubbleState.ACTIVE -> stringResource(id = R.string.app_usb_grabber_preview_stream_live)
                    else -> null
                }
                if (stateText != null) Text(text = stateText, style = MaterialTheme.typography.labelLarge)
                if (starting.value.not()) {
                    Text(
                        text = stringResource(id = if (streaming) R.string.app_usb_grabber_preview_stream_stop else R.string.app_usb_grabber_preview_stream_start),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }
    }
}
