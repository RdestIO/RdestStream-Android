package info.dvkr.screenstream.ui.tabs.stream

import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.LaunchedEffect
import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.findActivity
import info.dvkr.screenstream.common.getAppSettingsIntent
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.settings.VideoSourceType
import info.dvkr.screenstream.common.shouldShowPermissionRationale
import info.dvkr.screenstream.localrecording.CaptureLock
import info.dvkr.screenstream.localrecording.videoSourceLockedRes
import info.dvkr.screenstream.overlay.PreviewWindowService
import info.dvkr.screenstream.ui.preview.UsbGrabberInlinePreview
import info.dvkr.screenstream.ui.preview.UsbGrabberPreviewViewModel
import info.dvkr.screenstream.ui.preview.rememberFloatingWindowRequest
import info.dvkr.screenstream.usbgrabber.UsbGrabberPermission
import info.dvkr.screenstream.usbgrabber.UsbGrabberResolution
import info.dvkr.screenstream.usbgrabber.UsbGrabberResolutions
import info.dvkr.screenstream.usbgrabber.UsbGrabberSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import kotlin.time.Duration.Companion.seconds

/**
 * "Video source": the screen or a USB grabber. Locked while a stream or a recording holds the capture - the modules
 * read the source when the capture starts. Under the choice, whenever a grabber is attached (and always with the
 * grabber as the source): one line saying whether it can be used right now, and for a ready grabber the ways to watch its picture - the small
 * preview here, the full screen, the floating window. Those do not depend on the choice: the screen can be streamed
 * while it shows the grabber's picture, and switching the source neither closes nor restarts a preview.
 */
@Composable
internal fun VideoSourceCard(
    captureLock: CaptureLock?,
    modifier: Modifier = Modifier,
    appSettings: AppSettings = koinInject()
) {
    val context = LocalContext.current
    val appSettingsData = appSettings.data.collectAsStateWithLifecycle()
    val selected = appSettingsData.value.videoSource
    val scope = rememberCoroutineScope()

    // Read with either source selected: an attached grabber is what brings its section in.
    val refreshRequests = remember { MutableSharedFlow<Unit>(extraBufferCapacity = 1) }
    val grabberStateFlow = remember(context) { usbGrabberStateFlow(context.applicationContext, refreshRequests) }
    val initialGrabberState = remember(context) { UsbGrabberState(readUsbGrabberStatus(context)) }
    val grabberState = grabberStateFlow.collectAsStateWithLifecycle(initialValue = initialGrabberState)

    ElevatedCard(modifier = modifier) {
        Text(
            text = stringResource(id = R.string.app_video_source_title),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
            style = MaterialTheme.typography.titleMedium
        )
        Row(modifier = Modifier.fillMaxWidth().selectableGroup()) {
            VideoSourceType.entries.forEach { source ->
                VideoSourceOption(
                    text = stringResource(
                        id = when (source) {
                            VideoSourceType.SCREEN -> R.string.app_video_source_screen
                            VideoSourceType.USB_GRABBER -> R.string.app_video_source_usb_grabber
                        }
                    ),
                    selected = source == selected,
                    enabled = captureLock == null,
                    onSelect = {
                        if (source != selected) scope.launch { appSettings.updateData { copy(videoSource = source) } }
                    },
                    modifier = Modifier.weight(1F)
                )
            }
        }
        if (captureLock != null) {
            Text(
                text = stringResource(id = captureLock.videoSourceLockedRes()),
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
        }
        if (selected == VideoSourceType.USB_GRABBER || grabberState.value.status != UsbGrabberStatus.NOT_CONNECTED) {
            UsbGrabberStatusSection(
                state = grabberState.value,
                preferredResolution = appSettingsData.value.usbGrabberResolution,
                onRefresh = { refreshRequests.tryEmit(Unit) },
                modifier = Modifier.fillMaxWidth()
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
    }
}

@Composable
private fun VideoSourceOption(
    text: String,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .defaultMinSize(minHeight = 48.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled, modifier = Modifier.padding(start = 16.dp))
        Text(
            text = text,
            modifier = Modifier.padding(start = 12.dp, end = 8.dp),
            color = if (enabled) LocalContentColor.current else LocalContentColor.current.copy(alpha = 0.38F),
            style = MaterialTheme.typography.bodyLarge
        )
    }
}

internal enum class UsbGrabberStatus { NOT_CONNECTED, PERMISSION_NEEDED, READY }

internal fun readUsbGrabberStatus(context: Context): UsbGrabberStatus = when {
    UsbGrabberSource.findDevice(context) == null -> UsbGrabberStatus.NOT_CONNECTED
    UsbGrabberSource.isReadyForBackgroundStart(context) -> UsbGrabberStatus.READY
    else -> UsbGrabberStatus.PERMISSION_NEEDED
}

// The status line's input: the status and, for a ready grabber, what it offers (to name the size a start would use).
private data class UsbGrabberState(val status: UsbGrabberStatus, val resolutions: UsbGrabberResolutions? = null)

// Blocking: the first read for a ready grabber opens it once (later ones are answered from memory).
private fun readUsbGrabberState(context: Context): UsbGrabberState {
    val status = readUsbGrabberStatus(context)
    return UsbGrabberState(status, if (status == UsbGrabberStatus.READY) UsbGrabberSource.readResolutions(context) else null)
}

@Composable
private fun UsbGrabberStatusSection(
    state: UsbGrabberState,
    preferredResolution: String,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    previewViewModel: UsbGrabberPreviewViewModel = koinViewModel()
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val scope = rememberCoroutineScope()

    val status = state.status
    // The size the next start would request; the camera may still negotiate another one.
    val effectiveResolution = state.resolutions?.effective(UsbGrabberResolution.parse(preferredResolution))

    val requestInProgress = remember { mutableStateOf(false) }
    val cameraDeniedOnce = rememberSaveable { mutableStateOf(false) }
    val accessRequester = rememberUsbGrabberAccessRequester()
    val fullScreenPreview = previewViewModel.fullScreen.collectAsStateWithLifecycle()
    val inlinePreview = previewViewModel.inline.collectAsStateWithLifecycle()
    val showWindow = rememberFloatingWindowRequest(show = { PreviewWindowService.show(it) })

    Column(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 40.dp)
                .padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = when (status) {
                    UsbGrabberStatus.NOT_CONNECTED -> stringResource(id = R.string.app_usb_grabber_not_connected)
                    UsbGrabberStatus.PERMISSION_NEEDED -> stringResource(id = R.string.app_usb_grabber_permission_needed)
                    UsbGrabberStatus.READY -> effectiveResolution?.let { stringResource(R.string.app_usb_grabber_ready_resolution, it.format()) }
                        ?: stringResource(id = R.string.app_usb_grabber_ready)
                },
                modifier = Modifier.weight(1F),
                color = when (status) {
                    UsbGrabberStatus.NOT_CONNECTED -> MaterialTheme.colorScheme.onSurfaceVariant
                    UsbGrabberStatus.PERMISSION_NEEDED -> MaterialTheme.colorScheme.error
                    UsbGrabberStatus.READY -> MaterialTheme.colorScheme.primary
                },
                style = MaterialTheme.typography.bodyMedium
            )
            if (status == UsbGrabberStatus.PERMISSION_NEEDED) {
                TextButton(
                    onClick = {
                        requestInProgress.value = true
                        scope.launch {
                            try {
                                accessRequester.request()
                                // A CAMERA "no" that no longer shows a dialog can only be undone in the app's settings:
                                // the first such answer is remembered, the next tap goes there (same as the mic in RTSP).
                                if (UsbGrabberPermission.hasCameraPermission(context).not() &&
                                    activity.shouldShowPermissionRationale(Manifest.permission.CAMERA).not()
                                ) {
                                    if (cameraDeniedOnce.value) {
                                        runCatching { context.startActivity(context.getAppSettingsIntent()) }
                                    } else {
                                        cameraDeniedOnce.value = true
                                    }
                                }
                            } finally {
                                requestInProgress.value = false
                                onRefresh()
                            }
                        }
                    },
                    enabled = requestInProgress.value.not()
                ) {
                    Text(text = stringResource(id = R.string.app_usb_grabber_allow))
                }
            }
        }
        if (status == UsbGrabberStatus.READY) {
            UsbGrabberPreviewActions(
                inlineShown = inlinePreview.value,
                onToggleInline = previewViewModel::toggleInline,
                onFullScreen = previewViewModel::openFullScreen,
                onWindow = if (PreviewWindowService.isSupported) showWindow else null,
                modifier = Modifier.padding(horizontal = 12.dp)
            )
            // Off until asked for, and one preview surface at a time: this one is gone while the full screen shows.
            if (inlinePreview.value && fullScreenPreview.value.not()) {
                // The card usually ends at the bottom of the visible cards: scroll the picture into view when it opens.
                val bringIntoViewRequester = remember { BringIntoViewRequester() }
                LaunchedEffect(Unit) { bringIntoViewRequester.bringIntoView() }
                UsbGrabberInlinePreview(
                    viewModel = previewViewModel,
                    modifier = Modifier
                        .bringIntoViewRequester(bringIntoViewRequester)
                        .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp)
                        .fillMaxWidth()
                )
            }
        }
    }
}

/** The ready grabber's picture: the small preview here (a toggle), the full screen, the floating window. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UsbGrabberPreviewActions(
    inlineShown: Boolean,
    onToggleInline: () -> Unit,
    onFullScreen: () -> Unit,
    onWindow: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    // Wraps rather than squeezes on a narrow window.
    FlowRow(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(
            selected = inlineShown,
            onClick = onToggleInline,
            label = { Text(text = stringResource(id = R.string.app_usb_grabber_preview)) },
            leadingIcon = if (inlineShown) {
                { Icon(painter = painterResource(R.drawable.check_small_24px), contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize)) }
            } else {
                null
            }
        )
        AssistChip(onClick = onFullScreen, label = { Text(text = stringResource(id = R.string.app_usb_grabber_preview_full_screen)) })
        if (onWindow != null) {
            AssistChip(onClick = onWindow, label = { Text(text = stringResource(id = R.string.app_usb_grabber_window_short)) })
        }
    }
}

private fun usbGrabberStateFlow(context: Context, refreshRequests: Flow<Unit>): Flow<UsbGrabberState> =
    usbGrabberChanges(context, refreshRequests)
        .map { readUsbGrabberState(context) }
        .flowOn(Dispatchers.IO)
        .distinctUntilChanged()

/**
 * A cue to re-read the grabber state: on plug/unplug broadcasts, on [refreshRequests], and once a second while
 * collected. The polling is the safety net: ACTION_USB_DEVICE_ATTACHED does not reach a dynamically registered
 * receiver on every device, and a permission changed in Settings broadcasts nothing. Also used by Settings.
 */
internal fun usbGrabberChanges(context: Context, refreshRequests: Flow<Unit> = emptyFlow()): Flow<Unit> = merge(
    callbackFlow<Unit> {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context, intent: Intent) {
                trySend(Unit)
            }
        }
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        // System broadcasts reach a NOT_EXPORTED receiver too.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        awaitClose { runCatching { context.unregisterReceiver(receiver) } }
    },
    flow<Unit> {
        while (true) {
            emit(Unit)
            delay(1.seconds)
        }
    },
    refreshRequests
)

/**
 * Asks for what the USB grabber still needs, in the only order that works: CAMERA first (Android refuses USB
 * access to a video-class device without it, silently), then the USB permission for the attached grabber.
 * Shared by the status line's button and the floating-button auto-start in StreamTabContent.
 */
@Stable
internal class UsbGrabberAccessRequester(
    private val context: Context,
    private val cameraPermissionLauncher: ManagedActivityResultLauncher<String, Boolean>,
    private val cameraAnswer: CameraAnswerSlot
) {
    /** True when both permissions are held afterwards. Suspends while a system dialog is up. */
    internal suspend fun request(): Boolean {
        if (UsbGrabberPermission.hasCameraPermission(context).not()) {
            val answer = CompletableDeferred<Boolean>()
            cameraAnswer.pending = answer
            val launched = runCatching { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) }
                .onFailure { XLog.w(getLog("request", "CAMERA request failed: ${it.message}"), it) }
                .isSuccess
            if (launched.not() || answer.await().not()) return false
        }
        val device = UsbGrabberSource.findDevice(context) ?: return false
        return UsbGrabberPermission.request(context, device)
    }

    internal class CameraAnswerSlot {
        var pending: CompletableDeferred<Boolean>? = null
    }
}

@Composable
internal fun rememberUsbGrabberAccessRequester(): UsbGrabberAccessRequester {
    val context = LocalContext.current
    val cameraAnswer = remember { UsbGrabberAccessRequester.CameraAnswerSlot() }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraAnswer.pending?.complete(granted)
        cameraAnswer.pending = null
    }
    return remember(context, launcher) { UsbGrabberAccessRequester(context, launcher, cameraAnswer) }
}
