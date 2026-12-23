package info.dvkr.screenstream.webrtc

import android.app.ActivityManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Looper
import androidx.annotation.MainThread
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.StreamingModule
import info.dvkr.screenstream.common.module.isStreamingModuleStartBlocked
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.settings.VideoSourceType
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.usbgrabber.UsbGrabberSource
import info.dvkr.screenstream.webrtc.internal.WebRtcEvent
import info.dvkr.screenstream.webrtc.internal.WebRtcStreamingService
import info.dvkr.screenstream.webrtc.settings.WebRtcSettings
import info.dvkr.screenstream.webrtc.ui.WebRtcConnectionStatus
import info.dvkr.screenstream.webrtc.ui.WebRtcMainScreenUI
import info.dvkr.screenstream.webrtc.ui.WebRtcState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.koin.core.parameter.parametersOf
import kotlin.uuid.Uuid

public class WebRtcStreamingModule(
    private val context: Context,
    private val webRtcSettings: WebRtcSettings,
    private val appSettings: AppSettings,
    private val recordingController: RecordingController
) : StreamingModule {

    public companion object {
        public val Id: StreamingModule.Id = StreamingModule.Id("WEBRTC")
    }

    private val _streamingServiceState: MutableStateFlow<StreamingModule.State> = MutableStateFlow(StreamingModule.State.Initiated)
    private val _webRtcStateFlow: MutableStateFlow<WebRtcState> = MutableStateFlow(WebRtcState())
    private var startToken: String? = null
    private var streamingService: WebRtcStreamingService? = null

    override val id: StreamingModule.Id = Id

    // Lower than RTSP (20): RTSP is the default mode; WHIP stays selectable.
    override val priority: Int = 10

    override val isRunning: Flow<Boolean>
        get() = _streamingServiceState.map { it is StreamingModule.State.Running }

    override val isStreaming: Flow<Boolean>
        get() = _webRtcStateFlow.map { it.isStreaming }

    override val isCapturing: Flow<Boolean>
        get() = _webRtcStateFlow.map { it.isCapturing }

    override val supportsRecording: Boolean = recordingController.isSupported

    override val hasActiveConsumer: Flow<Boolean>
        get() = _webRtcStateFlow.map { it.connectionStatus == WebRtcConnectionStatus.LIVE }.distinctUntilChanged()

    override val requiresLocalNetworkPermission: Boolean = true

    override val nameResource: Int = R.string.webrtc_stream_mode
    override val descriptionResource: Int = R.string.webrtc_stream_mode_description
    override val detailsResource: Int = R.string.webrtc_stream_mode_details

    @Composable
    override fun StreamUIContent(
        windowWidthSizeClass: StreamingModule.WindowWidthSizeClass,
        modifier: Modifier,
        header: @Composable () -> Unit
    ): Unit =
        WebRtcMainScreenUI(
            webRtcStateFlow = _webRtcStateFlow.asStateFlow(),
            sendEvent = ::sendEvent,
            onStartRecording = { startRecording("User action: Retry") },
            onProjectionGranted = ::startProjection,
            header = header,
            modifier = modifier
        )

    @MainThread
    override fun startModule(context: Context) {
        XLog.d(getLog("startModule"))
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }

        when (val state = _streamingServiceState.value) {
            StreamingModule.State.Initiated -> {
                startToken = Uuid.random().toString()
                _streamingServiceState.value = StreamingModule.State.PendingStart
                val intent = WebRtcEvent.Intentable.StartService(startToken!!).toIntent(context)
                try {
                    WebRtcModuleService.startService(context, intent)
                } catch (error: Throwable) {
                    startToken = null
                    _streamingServiceState.value = StreamingModule.State.Initiated
                    if (error.isStreamingModuleStartBlocked()) {
                        val importance = ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance
                        throw StreamingModule.StartBlockedException(id, importance, error)
                    }
                    throw error
                }
            }

            StreamingModule.State.PendingStart -> XLog.i(getLog("startModule", "Already starting. Ignoring."))
            is StreamingModule.State.Running -> XLog.w(getLog("startModule", "Already running. Ignoring."), RuntimeException("Unexpected state: $state"))
            StreamingModule.State.PendingStop -> XLog.w(getLog("startModule", "Stopping. Ignoring."), RuntimeException("Unexpected state: $state"))
        }
    }

    @MainThread
    internal fun onServiceStart(service: Service, token: String) {
        XLog.d(getLog("onServiceStart", "Service: $service"))

        when (val state = _streamingServiceState.value) {
            StreamingModule.State.PendingStart -> {
                if (token != startToken) {
                    XLog.w(getLog("onServiceStart", "Invalid token. Ignoring."))
                    return
                }
                startToken = null
                val scope = WebRtcKoinScope().scope
                try {
                    val createdStreamingService = scope.get<WebRtcStreamingService> { parametersOf(service, _webRtcStateFlow) }
                    streamingService = createdStreamingService
                    _streamingServiceState.value = StreamingModule.State.Running(scope)
                    createdStreamingService.start()
                } catch (t: Throwable) {
                    streamingService = null
                    scope.close()
                    _streamingServiceState.value = StreamingModule.State.Initiated
                    throw t
                }
            }

            else -> XLog.w(getLog("onServiceStart", "Unexpected state. Ignoring."), RuntimeException("Unexpected state: $state"))
        }
    }

    @MainThread
    override suspend fun stopModule() {
        XLog.d(getLog("stopModule"))
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }

        when (val state = _streamingServiceState.value) {
            StreamingModule.State.Initiated -> XLog.d(getLog("stopModule", "Already stopped. Ignoring"))

            StreamingModule.State.PendingStart -> {
                startToken = null
                streamingService = null
                _webRtcStateFlow.value = WebRtcState()
                _streamingServiceState.value = StreamingModule.State.Initiated
            }

            is StreamingModule.State.Running -> {
                _streamingServiceState.value = StreamingModule.State.PendingStop
                _webRtcStateFlow.value = WebRtcState()
                val activeStreamingService = streamingService
                try {
                    withContext(NonCancellable) {
                        if (activeStreamingService != null) activeStreamingService.destroyService()
                        else XLog.w(getLog("stopModule", "Running state without WebRtcStreamingService"))
                    }
                } finally {
                    streamingService = null
                    _webRtcStateFlow.value = WebRtcState()
                    startToken = null
                    state.scope.close()
                    _streamingServiceState.value = StreamingModule.State.Initiated
                }
            }

            StreamingModule.State.PendingStop -> XLog.d(getLog("stopModule", "Already stopping. Ignoring"))
        }
    }

    @MainThread
    override fun canStartStreamFromBackground(): Boolean {
        // A running capture (a recording) is joined: no consent, no grabber start. Not while an error is shown, for
        // the reason below.
        if (_streamingServiceState.value is StreamingModule.State.Running) {
            val state = _webRtcStateFlow.value
            if (state.isCapturing && state.error == null) return true
        }
        // The grabber has no MediaProjection consent to cache, so no API cut-off either: it is ready when it
        // is attached and both the CAMERA and the USB permission are already held - nothing left to ask for.
        // Not while an error is shown (typically DISCONNECTED after an unplug): startStream would ignore the
        // call as busy, so the overlay must open the app, where the error card's Retry is, instead.
        if (appSettings.data.value.videoSource == VideoSourceType.USB_GRABBER) {
            return _streamingServiceState.value is StreamingModule.State.Running &&
                    _webRtcStateFlow.value.error == null &&
                    UsbGrabberSource.isReadyForBackgroundStart(context)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        if (_streamingServiceState.value !is StreamingModule.State.Running) return false
        return _webRtcStateFlow.value.hasCachedCastPermission
    }

    @MainThread
    override fun startStream(reason: String) {
        XLog.d(getLog("startStream", "reason: $reason"))
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }

        val state = _webRtcStateFlow.value
        if (state.isStreaming || state.isBusy || state.waitingCastPermission || state.startAttemptId != null) {
            XLog.i(getLog("startStream", "Not ready or already streaming: $state. Ignoring."))
            return
        }
        sendEvent(WebRtcStreamingService.InternalEvent.StartStream(permissionEducationShown = false))
    }

    override fun stopStream(reason: String) {
        XLog.d(getLog("stopStream", "reason: $reason"))
        sendEvent(WebRtcEvent.Intentable.StopStream(reason))
    }

    @MainThread
    override fun canStartRecordingFromBackground(): Boolean {
        if (!supportsRecording) return false
        if (_streamingServiceState.value !is StreamingModule.State.Running) return false
        val state = _webRtcStateFlow.value
        if (state.isCapturing) return true
        if (state.startAttemptId != null) return false
        if (appSettings.data.value.videoSource == VideoSourceType.USB_GRABBER) return UsbGrabberSource.isReadyForBackgroundStart(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        return state.hasCachedCastPermission
    }

    @MainThread
    override fun startRecording(reason: String) {
        XLog.d(getLog("startRecording", "reason: $reason"))
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }

        // First, so a blocker (no folder, no space, unsupported) always reaches RecordingController.state.
        if (!recordingController.markStarting()) {
            XLog.i(getLog("startRecording", "Not started: ${recordingController.state.value}"))
            return
        }
        val activeStreamingService = streamingService
        if (_streamingServiceState.value !is StreamingModule.State.Running || activeStreamingService == null) {
            XLog.i(getLog("startRecording", "Module not running: ${_streamingServiceState.value}. Aborting."))
            recordingController.abortStarting(null)
            return
        }
        activeStreamingService.requestRecordingStart()
    }

    @MainThread
    override fun stopRecording(reason: String) {
        XLog.d(getLog("stopRecording", "reason: $reason"))
        sendEvent(WebRtcEvent.Intentable.StopRecording(reason))
    }

    // Button visibility follows enableMic (Stream microphone audio); when shown
    // it reflects the live mute state. UNAVAILABLE hides it.
    override val micStateFlow: Flow<StreamingModule.MicState>
        get() = webRtcSettings.data.map {
            when {
                it.enableMic.not() -> StreamingModule.MicState.UNAVAILABLE
                it.muteMic -> StreamingModule.MicState.OFF
                else -> StreamingModule.MicState.ON
            }
        }

    @MainThread
    override suspend fun toggleMic(): Boolean {
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }
        // The floating button only mutes/unmutes; it never disables audio, so the
        // button stays visible. enableMic (visibility) is unchanged.
        val newMuted = webRtcSettings.data.value.muteMic.not()
        XLog.d(getLog("toggleMic", "muteMic: $newMuted"))
        webRtcSettings.updateData { copy(muteMic = newMuted) }
        // The live mute listener applies instantly when the session has the mic
        // track. Unmuting a session that started without it needs a restart.
        val state = _webRtcStateFlow.value
        return !(state.isStreaming && !newMuted && !state.audioTrackActive)
    }

    override fun recoverError() {
        XLog.d(getLog("recoverError"))
        sendEvent(WebRtcEvent.Intentable.RecoverError)
    }

    @MainThread
    internal fun startProjection(startAttemptId: String, intent: Intent) {
        XLog.d(getLog("startProjection", "startAttemptId=$startAttemptId"))
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }

        when (val state = _streamingServiceState.value) {
            is StreamingModule.State.Running -> {
                val activeStreamingService = streamingService
                if (activeStreamingService != null) {
                    if (activeStreamingService.prepareStartProjectionForeground(startAttemptId)) {
                        val foregroundStartError = activeStreamingService.tryStartProjectionForeground()
                        activeStreamingService.sendEvent(
                            WebRtcEvent.StartProjection(startAttemptId, intent, foregroundStartProcessed = true, foregroundStartError)
                        )
                    }
                } else XLog.w(getLog("startProjection", "Running state without WebRtcStreamingService"))
            }

            else -> XLog.i(getLog("startProjection", "Ignoring stale intent in state $state"))
        }
    }

    @MainThread
    internal fun sendEvent(event: WebRtcEvent) {
        XLog.d(getLog("sendEvent", "Event $event"))
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }

        when (val state = _streamingServiceState.value) {
            is StreamingModule.State.Running -> {
                val activeStreamingService = streamingService
                if (activeStreamingService != null) activeStreamingService.sendEvent(event)
                else XLog.w(getLog("sendEvent", "Running state without WebRtcStreamingService for event $event"))
            }

            else -> XLog.i(getLog("sendEvent", "Ignoring event in state=$state: $event"))
        }
    }
}
