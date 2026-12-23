package info.dvkr.screenstream.webrtc.ui

import android.Manifest
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessStarted
import info.dvkr.screenstream.common.findActivity
import info.dvkr.screenstream.common.getAppSettingsIntent
import info.dvkr.screenstream.common.isPermissionGranted
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.settings.VideoSourceType
import info.dvkr.screenstream.common.shouldShowPermissionRationale
import info.dvkr.screenstream.common.ui.DoubleClickProtection
import info.dvkr.screenstream.common.ui.get
import info.dvkr.screenstream.common.ui.mediaprojection.ScreenCapturePermissionFlow
import info.dvkr.screenstream.common.ui.mediaprojection.rememberScreenCaptureStartRequester
import info.dvkr.screenstream.webrtc.R
import info.dvkr.screenstream.webrtc.internal.WebRtcEvent
import info.dvkr.screenstream.webrtc.internal.WebRtcStreamingService
import info.dvkr.screenstream.webrtc.settings.WebRtcSettings
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
internal fun WebRtcMainScreenUI(
    webRtcStateFlow: StateFlow<WebRtcState>,
    sendEvent: (event: WebRtcEvent) -> Unit,
    onStartRecording: () -> Unit,
    onProjectionGranted: (startAttemptId: String, intent: Intent) -> Unit,
    header: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    webRtcSettings: WebRtcSettings = koinInject(),
    appSettings: AppSettings = koinInject()
) {
    val webRtcState = webRtcStateFlow.collectAsStateWithLifecycle()
    val settingsState = webRtcSettings.data.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val screenCaptureStartRequester = rememberScreenCaptureStartRequester()
    val context = LocalContext.current
    val state = webRtcState.value
    val settings = settingsState.value
    val activity = remember(context) { context.findActivity() }
    val recordAudioDeniedOnce = rememberSaveable { mutableStateOf(false) }
    // What the last capture start was for: the consent flow's "Try again" repeats that start.
    val lastStartForRecording = rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.startAttemptId) {
        if (state.startAttemptId != null) lastStartForRecording.value = state.startForRecording
    }

    val appSettingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.isPermissionGranted(Manifest.permission.RECORD_AUDIO)) {
            scope.launch { webRtcSettings.updateData { copy(enableMic = true) } }
        }
    }
    val recordAudioLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            recordAudioDeniedOnce.value = false
            scope.launch { webRtcSettings.updateData { copy(enableMic = true) } }
        } else if (activity.shouldShowPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            recordAudioDeniedOnce.value = true
        } else if (recordAudioDeniedOnce.value) {
            appSettingsLauncher.launch(context.getAppSettingsIntent())
        } else {
            recordAudioDeniedOnce.value = true
        }
    }

    fun requestStartStream(educationShown: Boolean) {
        if (state.isStreaming) return
        sendEvent(
            WebRtcStreamingService.InternalEvent.StartStream(
                permissionEducationShown = educationShown,
                clearStartupPolicyError = state.error?.isStartupPolicyError() == true
            )
        )
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Inert with the USB grabber: it only launches the consent for a startAttemptId the service marks
        // waitingCastPermission, and the grabber start never does.
        ScreenCapturePermissionFlow(
            startRequester = screenCaptureStartRequester,
            permissionScopeKey = "webrtc",
            startAttemptId = state.startAttemptId?.takeIf { state.waitingCastPermission },
            onStartRequested = { educationShown ->
                if (lastStartForRecording.value) onStartRecording() else requestStartStream(educationShown)
            },
            onPermissionGranted = { startAttemptId, intent -> if (state.startAttemptId == startAttemptId) onProjectionGranted(startAttemptId, intent) },
            onPermissionDenied = { startAttemptId -> if (state.startAttemptId == startAttemptId) sendEvent(WebRtcEvent.CastPermissionsDenied(startAttemptId)) },
        )

        // One scroll for the whole screen: the app's header, then this module's cards. Not a lazy list: the header
        // must stay composed while scrolled away (it can hold the grabber's live picture), and the cards are few.
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
        ) {
            header()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                state.error?.let { error ->
                    ErrorCard(
                        error = error,
                        onRecover = { sendEvent(WebRtcEvent.Intentable.RecoverError) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(text = stringResource(R.string.webrtc_card_status_title), style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = when (state.connectionStatus) {
                                WebRtcConnectionStatus.IDLE -> stringResource(R.string.webrtc_status_idle)
                                WebRtcConnectionStatus.CONNECTING -> stringResource(R.string.webrtc_status_connecting)
                                WebRtcConnectionStatus.LIVE -> stringResource(R.string.webrtc_status_live)
                                WebRtcConnectionStatus.RECONNECTING ->
                                    stringResource(R.string.webrtc_status_reconnecting, state.reconnectAttempt)
                                WebRtcConnectionStatus.ERROR -> stringResource(R.string.webrtc_status_error)
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }

                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(text = stringResource(R.string.webrtc_card_server_title), style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = settings.whipUrl.ifBlank { stringResource(R.string.webrtc_whip_url_not_configured) },
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }

                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(text = stringResource(R.string.webrtc_enable_microphone), style = MaterialTheme.typography.bodyLarge)
                        Switch(
                            enabled = state.isStreaming.not() && state.waitingCastPermission.not() && state.startAttemptId == null,
                            checked = settings.enableMic,
                            onCheckedChange = { enabled ->
                                if (enabled) {
                                    if (context.isPermissionGranted(Manifest.permission.RECORD_AUDIO)) {
                                        scope.launch { webRtcSettings.updateData { copy(enableMic = true) } }
                                    } else {
                                        recordAudioLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                } else {
                                    scope.launch { webRtcSettings.updateData { copy(enableMic = false) } }
                                }
                            }
                        )
                    }
                }
            }
        }

        val doubleClickProtection = remember { DoubleClickProtection.get() }
        Button(
            onClick = dropUnlessStarted {
                doubleClickProtection.processClick {
                    lastStartForRecording.value = false
                    when {
                        state.isStreaming -> sendEvent(WebRtcEvent.Intentable.StopStream("User action: Button"))
                        // No MediaProjection with the grabber: no education dialog, no consent - straight to the
                        // service, which reads the same setting when it handles StartStream.
                        appSettings.data.value.videoSource == VideoSourceType.USB_GRABBER -> requestStartStream(educationShown = false)
                        else -> screenCaptureStartRequester.request()
                    }
                }
            },
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp).align(Alignment.CenterHorizontally),
            enabled = state.isBusy.not() || state.isStreaming,
            shape = MaterialTheme.shapes.medium
        ) {
            Text(
                text = stringResource(id = if (state.isStreaming) R.string.webrtc_stream_stop else R.string.webrtc_stream_start),
                style = MaterialTheme.typography.titleMedium
            )
        }
    }
}

@Composable
private fun ErrorCard(error: WebRtcError, onRecover: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Card(modifier = modifier) {
        Column(Modifier.padding(16.dp)) {
            Text(text = stringResource(R.string.webrtc_status_error), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error)
            Text(text = error.toString(context), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
            if (!error.isStartupPolicyError()) {
                OutlinedButton(onClick = onRecover, modifier = Modifier.padding(top = 8.dp)) {
                    Text(text = stringResource(R.string.webrtc_error_retry))
                }
            }
        }
    }
}
