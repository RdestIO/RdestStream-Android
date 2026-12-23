package info.dvkr.screenstream.rtsp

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
import info.dvkr.screenstream.recording.RecordingState
import info.dvkr.screenstream.rtsp.internal.RtspEvent
import info.dvkr.screenstream.rtsp.internal.RtspStreamingService
import info.dvkr.screenstream.rtsp.internal.rtsp.isPublishAddress
import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.rtsp.ui.RtspClientStatus
import info.dvkr.screenstream.rtsp.ui.RtspError
import info.dvkr.screenstream.rtsp.ui.RtspMainScreenUI
import info.dvkr.screenstream.rtsp.ui.RtspState
import info.dvkr.screenstream.usbgrabber.UsbGrabberSource
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.koin.core.parameter.parametersOf
import kotlin.uuid.Uuid

public enum class RtspStreamState { IDLE, CONNECTING, STREAMING, ERROR }

public class RtspStreamingModule(
    private val context: Context,
    private val rtspSettings: RtspSettings,
    private val appSettings: AppSettings,
    private val recordingController: RecordingController
) : StreamingModule {

    public companion object {
        public val Id: StreamingModule.Id = StreamingModule.Id("RTSP")

        /**
         * Pure projection of [RtspState] onto [RtspStreamState] - the only thing `app/` ever sees of
         * this module's state machine. Kept pure so it has a JVM gate at all
         * (`RtspStreamStateMappingTest`): the flow itself needs the whole Android service to produce a
         * single value.
         *
         * `error !is RtspError.ClientError` is the SAME exclusion the service applies to `errorBlocks`
         * (`buildViewState`) and to `blockedByError` (the `StartStream` arm): a `ClientError` is not a
         * blocking error, so `isBusy` stays false and the in-app Start button stays live after one.
         * Without the exclusion HERE, a permanent give-up - which leaves a `ClientError` in
         * `RtspState.error` until the next manual Start - made this flow report ERROR, and the floating
         * button's auto-start route (`StreamTabContent.kt:79-80` waits for the first state that is not
         * CONNECTING and starts only on IDLE) silently consumed the request instead of restarting the
         * stream. A `ClientError` therefore maps to whatever the other fields imply.
         *
         * `RECONNECTING` joins `STARTING` in the CONNECTING arm as belt and braces: an episode in
         * flight always has `isStreaming == true`, so the arm above wins and the spec's RECONNECTING
         * invariant (`RtspStreamState == STREAMING` during a reconnect) is unchanged. It only covers a
         * RECONNECTING that has somehow lost its session, which must not read as IDLE and invite an
         * auto-start on top of a live episode.
         */
        internal fun mapStreamState(
            isStreaming: Boolean,
            isBusy: Boolean,
            waitingCastPermission: Boolean,
            startAttemptId: String?,
            clientStatus: RtspClientStatus,
            error: RtspError?
        ): RtspStreamState = when {
            error != null && error !is RtspError.ClientError -> RtspStreamState.ERROR
            isStreaming -> RtspStreamState.STREAMING
            isBusy || waitingCastPermission || startAttemptId != null ||
                    clientStatus == RtspClientStatus.STARTING ||
                    clientStatus == RtspClientStatus.RECONNECTING -> RtspStreamState.CONNECTING

            else -> RtspStreamState.IDLE
        }
    }

    private val _streamingServiceState: MutableStateFlow<StreamingModule.State> = MutableStateFlow(StreamingModule.State.Initiated)
    private val _rtspStateFlow: MutableStateFlow<RtspState> = MutableStateFlow(RtspState())
    private var startToken: String? = null
    private var streamingService: RtspStreamingService? = null

    override val id: StreamingModule.Id = Id

    // Higher than WebRTC (10) so a fresh install selects RTSP by default; WHIP stays available.
    override val priority: Int = 20

    override val isRunning: Flow<Boolean>
        get() = _streamingServiceState.map { it is StreamingModule.State.Running }

    override val isStreaming: Flow<Boolean>
        get() = _rtspStateFlow.map { it.isStreaming }

    override val isCapturing: Flow<Boolean>
        get() = _rtspStateFlow.map { it.isCapturing }.distinctUntilChanged()

    override val supportsRecording: Boolean = recordingController.isSupported

    public val streamStateFlow: Flow<RtspStreamState>
        get() = _rtspStateFlow
            .map { state ->
                mapStreamState(
                    isStreaming = state.isStreaming,
                    isBusy = state.isBusy,
                    waitingCastPermission = state.waitingCastPermission,
                    startAttemptId = state.startAttemptId,
                    clientStatus = state.clientStatus,
                    error = state.error
                )
            }
            .distinctUntilChanged()

    override val hasActiveConsumer: Flow<Boolean>
        get() = _rtspStateFlow
            .map { state ->
                when (state.mode) {
                    RtspSettings.Values.Mode.SERVER -> state.serverClientStats.any { it.lastSentAtMs > 0L }
                    RtspSettings.Values.Mode.CLIENT -> state.clientStatus == RtspClientStatus.ACTIVE
                }
            }
            .distinctUntilChanged()

    override val requiresLocalNetworkPermission: Boolean = true

    override val nameResource: Int = R.string.rtsp_stream_mode
    override val descriptionResource: Int = R.string.rtsp_stream_mode_description
    override val detailsResource: Int = R.string.rtsp_stream_mode_details

    @Composable
    override fun StreamUIContent(
        windowWidthSizeClass: StreamingModule.WindowWidthSizeClass,
        modifier: Modifier,
        header: @Composable () -> Unit
    ): Unit =
        RtspMainScreenUI(
            rtspStateFlow = _rtspStateFlow.asStateFlow(),
            sendEvent = ::sendEvent,
            onProjectionGranted = ::startProjection,
            startRecording = { startRecording("RetryConsent") },
            windowWidthSizeClass = windowWidthSizeClass,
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
                val intent = RtspEvent.Intentable.StartService(startToken!!).toIntent(context)
                try {
                    RtspModuleService.startService(context, intent)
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

            StreamingModule.State.PendingStart ->
                XLog.i(getLog("startModule", "Already starting (PendingStart). Ignoring."))

            is StreamingModule.State.Running ->
                XLog.w(getLog("startModule", "Already running. Ignoring."), RuntimeException("Unexpected state: $state"))

            StreamingModule.State.PendingStop ->
                XLog.w(getLog("startModule", "Stopping (PendingStop). Ignoring."), RuntimeException("Unexpected state: $state"))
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
                val scope = RtspKoinScope().scope
                try {
                    val createdStreamingService = scope.get<RtspStreamingService> { parametersOf(service, _rtspStateFlow) }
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

            StreamingModule.State.Initiated ->
                XLog.w(getLog("onServiceStart", "Unexpected Initiated state. Ignoring."), RuntimeException("Unexpected state: $state"))

            is StreamingModule.State.Running ->
                XLog.w(getLog("onServiceStart", "Already running. Ignoring."), RuntimeException("Unexpected state: $state"))

            StreamingModule.State.PendingStop ->
                XLog.w(getLog("onServiceStart", "Stopping (PendingStop). Ignoring."), RuntimeException("Unexpected state: $state"))
        }
    }

    @MainThread
    override suspend fun stopModule() {
        XLog.d(getLog("stopModule"))
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }

        when (val state = _streamingServiceState.value) {
            StreamingModule.State.Initiated -> XLog.d(getLog("stopModule", "Already stopped (Initiated). Ignoring"))

            StreamingModule.State.PendingStart -> {
                XLog.d(getLog("stopModule", "Not started (PendingStart)"))
                startToken = null
                streamingService = null
                _rtspStateFlow.value = RtspState()
                _streamingServiceState.value = StreamingModule.State.Initiated
            }

            is StreamingModule.State.Running -> {
                _streamingServiceState.value = StreamingModule.State.PendingStop
                _rtspStateFlow.value = RtspState()
                val activeStreamingService = streamingService
                try {
                    withContext(NonCancellable) {
                        if (activeStreamingService != null) activeStreamingService.destroyService()
                        else XLog.w(getLog("stopModule", "Running state without RtspStreamingService"))
                    }
                } finally {
                    streamingService = null
                    _rtspStateFlow.value = RtspState()
                    startToken = null
                    state.scope.close()
                    _streamingServiceState.value = StreamingModule.State.Initiated
                }
            }

            StreamingModule.State.PendingStop -> XLog.d(getLog("stopModule", "Already stopping (PendingStop). Ignoring"))
        }

        XLog.d(getLog("stopModule", "Done"))
    }

    /**
     * Whether the stored address is one the client can publish to; false until the stored settings are read ([awaitSettingsLoaded]).
     * Without one nothing starts, and the status card says why.
     */
    public fun hasPublishAddress(): Boolean = isPublishAddress(rtspSettings.data.value.serverAddress)

    public suspend fun awaitSettingsLoaded() {
        rtspSettings.loaded.first { it }
    }

    /**
     * True when the stream can be (re)started silently from the background: a MediaProjection permission
     * intent granted earlier in this process is still cached and reuse is allowed (API < 34 only).
     * Android 14+ requires fresh user consent for every capture session, so this is always false there.
     * The USB grabber needs no consent at all, so with it the answer is the device's readiness, on every API.
     * Always false without a usable publish address ([hasPublishAddress]).
     */
    @MainThread
    override fun canStartStreamFromBackground(): Boolean {
        // No address: the floating button opens the app, whose Stream tab says why.
        if (hasPublishAddress().not()) return false
        // A recording holds the capture: the stream joins it without consent, on every API.
        val state = _rtspStateFlow.value
        if (_streamingServiceState.value is StreamingModule.State.Running && state.isCapturing && !state.isStreaming) return true
        if (appSettings.data.value.videoSource == VideoSourceType.USB_GRABBER) {
            // Not while a blocking error is shown (typically the grabber's DISCONNECTED after an unplug): the
            // service ignores a start then, so the overlay must open the app, where the error card's Retry is
            // (same rule as WebRtcStreamingModule). A ClientError does not block a start, as in StartStream.
            val error = _rtspStateFlow.value.error
            return _streamingServiceState.value is StreamingModule.State.Running &&
                    (error == null || error is RtspError.ClientError) &&
                    UsbGrabberSource.isReadyForBackgroundStart(context)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        if (_streamingServiceState.value !is StreamingModule.State.Running) return false
        return _rtspStateFlow.value.hasCachedCastPermission
    }

    @MainThread
    override fun startStream(reason: String) {
        XLog.d(getLog("startStream", "reason: $reason"))
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }

        if (hasPublishAddress().not()) {
            XLog.i(getLog("startStream", "No usable publish address. Ignoring."))
            return
        }
        val state = _rtspStateFlow.value
        if (state.isStreaming || state.isBusy || state.waitingCastPermission || state.startAttemptId != null) {
            XLog.i(getLog("startStream", "Not ready or already streaming: $state. Ignoring."))
            return
        }
        sendEvent(RtspStreamingService.InternalEvent.StartStream(permissionEducationShown = false))
    }

    @MainThread
    override fun stopStream(reason: String) {
        XLog.d(getLog("stopStream", "reason: $reason"))
        sendEvent(RtspEvent.Intentable.StopStream(reason))
    }

    /**
     * The capture is up already (the recorder joins it), or the stream's own background rules hold: a cached consent
     * (API < 34) or a ready USB grabber.
     */
    @MainThread
    override fun canStartRecordingFromBackground(): Boolean {
        if (!supportsRecording) return false
        if (_streamingServiceState.value !is StreamingModule.State.Running) return false
        val state = _rtspStateFlow.value
        if (state.isCapturing) return true
        if (state.startAttemptId != null) return false
        if (appSettings.data.value.videoSource == VideoSourceType.USB_GRABBER) {
            val error = state.error
            return (error == null || error is RtspError.ClientError) && UsbGrabberSource.isReadyForBackgroundStart(context)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        return state.hasCachedCastPermission
    }

    @MainThread
    override fun startRecording(reason: String) {
        XLog.d(getLog("startRecording", "reason: $reason"))
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }
        if (!supportsRecording) return
        val activeStreamingService = streamingService
        if (_streamingServiceState.value !is StreamingModule.State.Running || activeStreamingService == null) {
            XLog.i(getLog("startRecording", "Module not running. Ignoring."))
            return
        }
        if (!recordingController.markStarting()) {
            XLog.i(getLog("startRecording", "Not started: ${recordingController.state.value}"))
            return
        }
        activeStreamingService.sendEvent(RtspStreamingService.InternalEvent.StartRecording(reason))
    }

    @MainThread
    override fun stopRecording(reason: String) {
        XLog.d(getLog("stopRecording", "reason: $reason"))
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }
        if (!supportsRecording) return
        // A start still on its way ends here; the service then finds nothing to start and releases what it began.
        if (recordingController.state.value == RecordingState.Starting) recordingController.abortStarting(null)
        val activeStreamingService = streamingService
        if (_streamingServiceState.value is StreamingModule.State.Running && activeStreamingService != null) {
            activeStreamingService.sendEvent(RtspStreamingService.InternalEvent.StopRecording(reason))
        }
    }

    // UNAVAILABLE hides the floating mic button; it appears only while audio
    // streaming (enableMic) is enabled, then reflects the live mute state.
    override val micStateFlow: Flow<StreamingModule.MicState>
        get() = rtspSettings.data.map {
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
        // button stays visible (enableMic controls that, set in settings).
        val newMuted = rtspSettings.data.value.muteMic.not()
        val state = _rtspStateFlow.value
        XLog.d(getLog("toggleMic", "muteMic: $newMuted, micCaptureActive: ${state.micCaptureActive}"))
        rtspSettings.updateData { copy(muteMic = newMuted) }
        // Mute applies live via OnAudioParamsChange when the session captures the
        // mic. Unmuting a session that started without mic capture needs a restart.
        return !(state.isStreaming && !newMuted && state.micCaptureActive.not())
    }

    override fun recoverError() {
        XLog.d(getLog("recoverError"))
        sendEvent(RtspEvent.Intentable.RecoverError)
    }

    @MainThread
    internal fun startProjection(startAttemptId: String, intent: Intent) {
        XLog.d(getLog("startProjection", "startAttemptId=$startAttemptId, intent=$intent"))
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }

        when (val state = _streamingServiceState.value) {
            is StreamingModule.State.Running -> {
                val activeStreamingService = streamingService
                if (activeStreamingService != null) {
                    if (activeStreamingService.prepareStartProjectionForeground(startAttemptId)) {
                        val foregroundStartError = activeStreamingService.tryStartProjectionForeground()
                        activeStreamingService.sendEvent(RtspEvent.StartProjection(startAttemptId, intent, foregroundStartProcessed = true, foregroundStartError))
                    }
                } else XLog.w(getLog("startProjection", "Running state without RtspStreamingService"))
            }

            else -> XLog.i(getLog("startProjection", "Ignoring stale intent in state $state"))
        }
    }

    @MainThread
    internal fun sendEvent(event: RtspEvent) {
        XLog.d(getLog("sendEvent", "Event $event"))
        check(Looper.getMainLooper().isCurrentThread) { "Only main thread allowed" }

        when (val state = _streamingServiceState.value) {
            is StreamingModule.State.Running -> {
                val activeStreamingService = streamingService
                if (activeStreamingService != null) activeStreamingService.sendEvent(event)
                else XLog.w(
                    getLog("sendEvent", "Running state without RtspStreamingService for event $event"),
                    RuntimeException("Unexpected state: $state for event $event")
                )
            }
            else -> when (event) {
                is RtspEvent.StartProjection,
                is RtspEvent.CastPermissionsDenied,
                is RtspEvent.Intentable.RecoverError,
                is RtspEvent.Intentable.StopStream,
                is RtspStreamingService.InternalEvent.StartStream ->
                    XLog.i(getLog("sendEvent", "Ignoring stale event in state=$state: $event"))

                else -> XLog.w(
                    getLog("sendEvent", "Unexpected state: $state for event $event"),
                    RuntimeException("Unexpected state: $state for event $event")
                )
            }
        }
    }
}
