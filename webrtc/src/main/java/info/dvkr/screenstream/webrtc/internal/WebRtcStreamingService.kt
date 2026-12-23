package info.dvkr.screenstream.webrtc.internal

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.ProjectionCoordinator
import info.dvkr.screenstream.common.module.StreamSessionLocks
import info.dvkr.screenstream.common.module.isStreamingModuleStartBlocked
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.common.network.NetworkMonitor
import info.dvkr.screenstream.common.reconnect.FailureClass
import info.dvkr.screenstream.common.reconnect.NetworkSnapshot
import info.dvkr.screenstream.common.reconnect.ReconnectController
import info.dvkr.screenstream.common.reconnect.ReconnectEffect
import info.dvkr.screenstream.common.reconnect.ReconnectInput
import info.dvkr.screenstream.common.reconnect.ReconnectPolicy
import info.dvkr.screenstream.common.reconnect.ReconnectState
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.settings.VideoSourceType
import info.dvkr.screenstream.common.stop.StreamStopListener
import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingException
import info.dvkr.screenstream.recording.RecordingSession
import info.dvkr.screenstream.recording.RecordingState
import info.dvkr.screenstream.usbgrabber.UsbGrabberError
import info.dvkr.screenstream.usbgrabber.UsbGrabberException
import info.dvkr.screenstream.usbgrabber.UsbGrabberFormat
import info.dvkr.screenstream.usbgrabber.UsbGrabberResolution
import info.dvkr.screenstream.usbgrabber.UsbGrabberSource
import info.dvkr.screenstream.webrtc.WebRtcModuleService
import info.dvkr.screenstream.webrtc.internal.CaptureLifetime.Effect
import info.dvkr.screenstream.webrtc.settings.WebRtcSettings
import info.dvkr.screenstream.webrtc.ui.WebRtcConnectionStatus
import info.dvkr.screenstream.webrtc.ui.WebRtcError
import info.dvkr.screenstream.webrtc.ui.WebRtcState
import info.dvkr.screenstream.webrtc.ui.isStartupPolicyError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

internal class WebRtcStreamingService(
    private val service: WebRtcModuleService,
    private val mutableWebRtcStateFlow: MutableStateFlow<WebRtcState>,
    private val webRtcSettings: WebRtcSettings,
    private val appSettings: AppSettings,
    private val networkMonitor: NetworkMonitor,
    private val sessionLocks: StreamSessionLocks,
    private val stopListener: StreamStopListener,
    private val recordingController: RecordingController,
    private val serverUrlPolicy: ServerUrlPolicy = ServerUrlPolicy()
) : HandlerThread("WebRTC-HT", android.os.Process.THREAD_PRIORITY_DISPLAY), Handler.Callback {

    private companion object {
        private const val RECORDING_FPS: Int = 30
    }

    private val projectionManager = service.application.getSystemService(MediaProjectionManager::class.java)
    private val handler: Handler by lazy(LazyThreadSafetyMode.NONE) { Handler(looper, this) }
    private val coroutineDispatcher: CoroutineDispatcher by lazy(LazyThreadSafetyMode.NONE) { handler.asCoroutineDispatcher("WebRTC-HT_Dispatcher") }
    private val supervisorJob = SupervisorJob()
    private val coroutineScope by lazy(LazyThreadSafetyMode.NONE) { CoroutineScope(supervisorJob + coroutineDispatcher) }

    private val webRtcProjection by lazy(LazyThreadSafetyMode.NONE) { WebRtcProjectionManager(service) }

    private val projectionCoordinator by lazy(LazyThreadSafetyMode.NONE) {
        ProjectionCoordinator(
            tag = "WEBRTC",
            projectionManager = projectionManager,
            callbackHandler = handler,
            startForeground = { fgsType -> service.startForeground(fgsType, recordingOnly = captureStartMirror?.stream == false) },
            onProjectionStopped = { generation ->
                XLog.i(getLog("ProjectionCoordinator.onStop", "g=$generation"))
                // Not a StopStream: a lost projection ends the recording too, a stop request does not.
                sendEvent(InternalEvent.ProjectionStopped(generation))
            }
        )
    }

    // ---- state, HT-thread only ----
    private var publisher: WebRtcPublisher? = null
    private var whipClient: WhipClient? = null
    private var streaming: Boolean = false
    private var connected: Boolean = false
    // True when the current session negotiated the audio track (started with mic enabled + permission).
    private var micCaptureActive: Boolean = false
    private var currentError: WebRtcError? = null
    private var previousError: WebRtcError? = null
    private var settingsLoaded: Boolean = false

    private var pendingStartAttemptId: String? = null
    @Volatile private var foregroundPreflightStartAttemptId: String? = null
    private var waitingForPermission: Boolean = false
    private var cachedIntent: Intent? = null

    // USB grabber source of the current start, from the moment it is created (still opening) until
    // stopStream closes it. Every UsbGrabberOpened/OpenFailed/Lost is matched against THIS instance, so a
    // late callback from a source that was already closed can never touch the next session. @Volatile:
    // HT-confined otherwise, but destroyService reads it on main for the dropped-Destroy path.
    @Volatile private var usbGrabber: UsbGrabberSource? = null
    private var usbGrabberOpenJob: Job? = null

    // ---- capture lifetime (CaptureLifetime), HT-thread only ----
    /** A capture start in flight (consent, projection, grabber open), and what it is for. */
    private data class CaptureStart(val stream: Boolean, val recording: Boolean)

    private var captureStart: CaptureStart? = null
        set(value) {
            field = value
            captureStartMirror = value
        }

    // Read on main: the foreground service type and notification of a capture start.
    @Volatile private var captureStartMirror: CaptureStart? = null

    // The capture (projection or grabber) is up; it lives while the stream or the recording wants it.
    private var capturing: Boolean = false
    private var recordingWanted: Boolean = false

    // The foreground service got the microphone type (or needs none, below R) when the capture started.
    private var foregroundHasMic: Boolean = false

    // Set while the capture is the USB grabber: its size and fps are the recording's.
    private var grabberFormat: UsbGrabberFormat? = null

    private class RecorderLink(val token: Long, val session: RecordingSession, val drawer: RecorderDrawer)

    // @Volatile: destroyService reads it on main for the dropped-Destroy path.
    @Volatile private var recorder: RecorderLink? = null
    private var recorderToken: Long = 0

    // markStarting() was called on main and its StartRecording is queued: a Destroy purging it must abort the start.
    private val recordingStartQueued = AtomicBoolean(false)

    // Read in sendEvent (any thread): RecoverError keeps the queued capture events while a recording is involved.
    @Volatile private var recordingInvolved: Boolean = false

    private val lifetime: CaptureLifetime.State
        get() {
            val start = captureStart
            return when {
                capturing -> CaptureLifetime.State(CaptureLifetime.Capture.UP, stream = streaming, recording = recordingWanted)
                start != null -> CaptureLifetime.State(CaptureLifetime.Capture.STARTING, stream = start.stream, recording = start.recording)
                else -> CaptureLifetime.State()
            }
        }

    /**
     * Settings snapshot taken when the projection started. Every reconnect attempt republishes with
     * THESE values: a PairingViewModel.refresh() that rewrites the URL or credentials mid-session is
     * ignored until the user starts a new stream.
     */
    private data class PublishSession(
        val whipUrl: String,
        val username: String,
        val password: String,
        val videoBitrateBits: Int,
        val videoFps: Int,
        val videoResizeFactor: Float,
        val enableAudio: Boolean
    )

    private var session: PublishSession? = null

    // Monotonic id of the live publisher. Every publisher callback carries the id it was created with
    // and is dropped unless it still matches: this replaces upstream's isCurrentPeerAttempt check.
    private var attemptId: Long = 0

    private var reconnecting: Boolean = false
    private var reconnectAttempt: Int = 0
    private var lastReconnectCause: Throwable? = null
    private var attemptStartedMs: Long = 0

    private val reconnect = ReconnectController(ReconnectPolicy.DEFAULT, SystemClock::elapsedRealtime)

    // Kill switch: false == stop the stream on the first transport failure (the pre-reconnect
    // behaviour). The hardening (bounded timeouts, DELETE before close, gated callbacks, session
    // locks) stays active either way.
    private val AUTO_RECONNECT: Boolean = true

    internal sealed class InternalEvent(priority: Int) : WebRtcEvent(priority) {
        data object InitState : InternalEvent(Priority.DESTROY_IGNORE)
        data class StartStream(val permissionEducationShown: Boolean, val clearStartupPolicyError: Boolean = false) : InternalEvent(Priority.RECOVER_IGNORE)
        // DESTROY_IGNORE for the recording's events: RecoverError (stream only) must not purge them.
        data object StartRecording : InternalEvent(Priority.DESTROY_IGNORE)
        data class RecorderEnded(val token: Long, val error: RecordingError) : InternalEvent(Priority.DESTROY_IGNORE)
        data class RecorderDrawFailed(val token: Long, val cause: Throwable) : InternalEvent(Priority.DESTROY_IGNORE)
        data object CaptureContentResized : InternalEvent(Priority.DESTROY_IGNORE)
        data class ProjectionStopped(val generation: Long) : InternalEvent(Priority.RECOVER_IGNORE)
        data class PublisherConnected(val attemptId: Long) : InternalEvent(Priority.RECOVER_IGNORE)
        data class PublisherDisconnected(val attemptId: Long) : InternalEvent(Priority.RECOVER_IGNORE)
        data class PublisherDisconnectGrace(val attemptId: Long) : InternalEvent(Priority.RECONNECT_TIMER)
        data class PublisherFailed(val attemptId: Long, val cause: Throwable) : InternalEvent(Priority.RECOVER_IGNORE)
        data class ReconnectAttempt(val token: Long) : InternalEvent(Priority.RECONNECT_TIMER)
        // Spec rule 10(b): the delayed abort-completion copy, on its own what so CancelScheduled can
        // never purge it. Rule 3's idempotence makes it a no-op whenever apply()'s synchronous feed won.
        data class ReconnectAbortDone(val token: Long) : InternalEvent(Priority.RECONNECT_ABORT)
        data class NetworkStateChanged(val snapshot: NetworkSnapshot, val changedNetwork: Boolean) : InternalEvent(Priority.DESTROY_IGNORE)
        data class Error(val error: WebRtcError) : InternalEvent(Priority.RECOVER_IGNORE)
        data class CaptureFatal(val cause: Throwable) : InternalEvent(Priority.RECOVER_IGNORE)
        data class UsbGrabberOpened(
            val startAttemptId: String, val source: UsbGrabberSource, val format: UsbGrabberFormat, val enableAudio: Boolean
        ) : InternalEvent(Priority.RECOVER_IGNORE)
        data class UsbGrabberOpenFailed(val startAttemptId: String, val source: UsbGrabberSource, val cause: Throwable) : InternalEvent(Priority.RECOVER_IGNORE)
        data class UsbGrabberLost(val source: UsbGrabberSource, val error: UsbGrabberError) : InternalEvent(Priority.RECOVER_IGNORE)
        data class MicMuteChanged(val mute: Boolean) : InternalEvent(Priority.DESTROY_IGNORE)
        data class ConfigurationChange(val newConfig: Configuration) : InternalEvent(Priority.RECOVER_IGNORE)
        data class Destroy(val destroyJob: CompletableJob) : InternalEvent(Priority.DESTROY_IGNORE)
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // A grabber's picture does not come from the screen, so the screen going off is no reason to stop it
            // (same rule as RtspStreamingService's onScreenOff). usbGrabber is @Volatile: this runs on main.
            if (intent?.action == Intent.ACTION_SCREEN_OFF && webRtcSettings.data.value.stopOnSleep && usbGrabber == null) {
                sendEvent(WebRtcEvent.Intentable.StopStream("ScreenOff"))
            }
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    private val componentCallback = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) = sendEvent(InternalEvent.ConfigurationChange(newConfig))
        override fun onLowMemory() = Unit
    }

    @MainThread
    override fun start() {
        super.start()
        XLog.d(getLog("start"))

        mutableWebRtcStateFlow.value = buildViewState()

        fun <T> Flow<T>.listenForChange(scope: CoroutineScope, drop: Int = 0, action: suspend (T) -> Unit) =
            distinctUntilChanged().drop(drop).onEach { action(it) }.launchIn(scope)

        service.registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))

        // Live mic mute follows muteMic while streaming (the mic track exists
        // when enableMic was on at start). No mic captured => always muted.
        webRtcSettings.data.map { it.enableMic.not() || it.muteMic }.listenForChange(coroutineScope) { muted ->
            sendEvent(InternalEvent.MicMuteChanged(mute = muted))
        }

        // NetworkMonitor emits only on (state, networkId) transitions, so this cannot spam the loop.
        networkMonitor.events
            .onEach { event -> sendEvent(InternalEvent.NetworkStateChanged(event.snapshot, event.changedNetwork)) }
            .launchIn(coroutineScope)
        networkMonitor.start()

        coroutineScope.launch {
            delay(100.milliseconds)
            if (!settingsLoaded) sendEvent(InternalEvent.InitState)
        }
    }

    /** Main thread, after RecordingController.markStarting() succeeded. */
    @MainThread
    internal fun requestRecordingStart() {
        recordingStartQueued.set(true)
        sendEvent(InternalEvent.StartRecording)
    }

    @MainThread
    internal fun prepareStartProjectionForeground(startAttemptId: String): Boolean {
        if (pendingStartAttemptId != startAttemptId) {
            XLog.i(getLog("prepareStartProjectionForeground", "MP_UI stale id=$startAttemptId current=${pendingStartAttemptId ?: "none"}"))
            return false
        }
        if (foregroundPreflightStartAttemptId != null) {
            XLog.i(getLog("prepareStartProjectionForeground", "Foreground preflight already pending id=$foregroundPreflightStartAttemptId"))
            return false
        }
        foregroundPreflightStartAttemptId = startAttemptId
        return true
    }

    @MainThread
    internal fun tryStartProjectionForeground(): Throwable? {
        val settings = webRtcSettings.data.value
        val audioPermissionGranted =
            ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val forRecording = captureStartMirror?.recording == true
        if (!forRecording && settings.enableMic && !audioPermissionGranted) return WebRtcError.AudioPermissionRequired()
        return projectionCoordinator.startForegroundForProjection(wantsAudioForegroundService(settings.enableMic, audioPermissionGranted, forRecording))
    }

    // A stream wants the microphone type when it streams the mic; a recording whenever it may record audio, so a muted
    // or disabled mic can be turned on during the recording (the file then has a silent track until it is).
    private fun wantsAudioForegroundService(enableMic: Boolean, audioPermissionGranted: Boolean, forRecording: Boolean): Boolean =
        audioPermissionGranted && (enableMic || forRecording)

    private fun clearPreparedProjectionStartIfNeeded(foregroundStartProcessed: Boolean, foregroundStartError: Throwable?) {
        if (!foregroundStartProcessed || foregroundStartError != null) return
        projectionCoordinator.stop()
        service.stopForeground()
    }

    @MainThread
    suspend fun destroyService() {
        XLog.d(getLog("destroyService"))
        supervisorJob.cancel()

        val destroyJob = Job()
        sendEvent(InternalEvent.Destroy(destroyJob))
        val destroyed = withTimeoutOrNull(3000.milliseconds) { destroyJob.join() } != null
        if (!destroyed) XLog.w(getLog("destroyService", "Timeout"))

        // Destroy purges a queued StartRecording: the start markStarting() announced will never come.
        if (recordingStartQueued.getAndSet(false)) recordingController.abortStarting(RecordingError.CAPTURE_LOST)

        runCatching { networkMonitor.stop() }
        // Second release site, mirroring RtspStreamingService.destroyService: stopStream is the only
        // other one, and when the join above times out the handler is purged below, so the queued
        // Destroy - and with it stopStream - never runs. The platform locks are non reference-counted,
        // so without this the partial wake lock RdestStream:session would stay held for the rest of the
        // process lifetime. release() is @Synchronized, never throws and is a no-op for a non-holder.
        sessionLocks.release(this@WebRtcStreamingService)

        runCatching { service.unregisterReceiver(screenOffReceiver) }

        // Same dropped-Destroy path as the release above, for the transport this time: stopStream is the
        // only other site that stops the publisher and the projection coordinator, and the queued Destroy
        // is purged by removeCallbacksAndMessages below. Order is the whole point - webRtcProjection.destroy()
        // disposes the local tracks and then the PeerConnectionFactory, which is a native use-after-free
        // (not a catchable Kotlin exception) while this PeerConnection is still alive. publisher.stop() is
        // idempotent and non-blocking - it disposes the PeerConnection inline and runs its bounded DELETE +
        // client.close() on WebRtcPublisher's own ioScope, which is NOT the supervisorJob cancelled above -
        // so this adds no wait on the main thread, and supervisorJob.cancel() has already killed the
        // HT-side negotiate/ICE jobs, so nothing is left calling into that PeerConnection.
        if (!destroyed) {
            runCatching { publisher?.stop() }
            publisher = null
            whipClient = null
            runCatching { projectionCoordinator.stop() }
            // Off main: stop() waits for the encoders (not for storage; the writer finalizes the file afterwards). Idempotent,
            // so a stopStream still finishing on WEBRTC-HT and this one end the same session once.
            recorder?.let { link ->
                webRtcProjection.captureTap?.recorder = null
                thread(name = "WebRTC-RecStop") {
                    link.drawer.release()
                    link.session.stop(RecordingError.CAPTURE_LOST)
                }
            }
        }

        runCatching { webRtcProjection.destroy() }

        // Same dropped-Destroy path for the USB grabber: stopStream is the only other site that closes it,
        // and a source that is still opening is not in the projection yet - the supervisorJob.cancel() above
        // cancels its open coroutine, but that resume is dispatched to the handler purged below. After
        // destroy(), so a running capture keeps its release order (detach before close); close() is
        // idempotent, so on the normal path - stopStream already ran and cleared the field - this is a no-op.
        runCatching { usbGrabber?.close() }

        handler.removeCallbacksAndMessages(null)
        // A dropped Destroy never reached stopStream's stopForeground.
        service.stopForeground()
        service.stopSelfWhenReleased()
        quit()
    }

    private var destroyPending: Boolean = false

    @AnyThread
    @Synchronized
    internal fun sendEvent(event: WebRtcEvent, timeout: Long = 0) {
        if (destroyPending) {
            XLog.w(getLog("sendEvent", "Pending destroy: Ignoring event => $event"))
            return
        }
        if (event is InternalEvent.Destroy) destroyPending = true

        // RecoverError and Destroy swap the controller and the projection state, so they must clear
        // BOTH reconnect whats. CancelScheduled (see apply) clears RECONNECT_TIMER and nothing else:
        // wiping a queued abort completion would strand the state machine in RECONNECTING forever.
        if (event is WebRtcEvent.Intentable.RecoverError) {
            // RecoverError stops the stream only: while a recording is involved its capture (and any capture start
            // it waits for) stays, and so do the queued capture events.
            if (!recordingInvolved) {
                handler.removeMessages(WebRtcEvent.Priority.RECOVER_IGNORE)
                handler.removeMessages(WebRtcEvent.Priority.START_PROJECTION)
            }
            handler.removeMessages(WebRtcEvent.Priority.RECONNECT_TIMER)
            handler.removeMessages(WebRtcEvent.Priority.RECONNECT_ABORT)
        }
        if (event is InternalEvent.Destroy) {
            handler.removeMessages(WebRtcEvent.Priority.RECOVER_IGNORE)
            handler.removeMessages(WebRtcEvent.Priority.DESTROY_IGNORE)
            handler.removeMessages(WebRtcEvent.Priority.START_PROJECTION)
            handler.removeMessages(WebRtcEvent.Priority.RECONNECT_TIMER)
            handler.removeMessages(WebRtcEvent.Priority.RECONNECT_ABORT)
        }
        if (event is WebRtcEvent.StartProjection) {
            handler.removeMessages(WebRtcEvent.Priority.START_PROJECTION)
        }

        if (!handler.sendMessageDelayed(handler.obtainMessage(event.priority, event), timeout)) {
            XLog.e(getLog("sendEvent", "Failed to send event: $event"))
        }
    }

    private fun buildViewState(): WebRtcState {
        val start = captureStart
        val status = when {
            currentError != null -> WebRtcConnectionStatus.ERROR
            reconnecting -> WebRtcConnectionStatus.RECONNECTING
            connected -> WebRtcConnectionStatus.LIVE
            streaming || start?.stream == true -> WebRtcConnectionStatus.CONNECTING
            else -> WebRtcConnectionStatus.IDLE
        }
        val isBusy = destroyPending || !settingsLoaded || pendingStartAttemptId != null ||
                (currentError != null)
        recordingInvolved = lifetime.recording
        return WebRtcState(
            isBusy = isBusy,
            whipUrl = webRtcSettings.data.value.whipUrl,
            waitingCastPermission = waitingForPermission,
            startAttemptId = pendingStartAttemptId,
            isStreaming = streaming,
            isCapturing = capturing,
            startForRecording = start != null && start.stream.not(),
            hasCachedCastPermission = cachedIntent != null,
            audioTrackActive = micCaptureActive,
            connectionStatus = status,
            reconnectAttempt = reconnectAttempt,
            error = currentError
        )
    }

    override fun handleMessage(msg: Message): Boolean = runBlocking(Dispatchers.Unconfined) {
        val event: WebRtcEvent = msg.obj as WebRtcEvent
        try {
            processEvent(event)
        } catch (cause: Throwable) {
            XLog.e(this@WebRtcStreamingService.getLog("handleMessage.catch", cause.toString()), cause)
            pendingStartAttemptId = null
            foregroundPreflightStartAttemptId = null
            waitingForPermission = false
            stopStream("HandleMessageException")
            currentError = cause as? WebRtcError ?: WebRtcError.UnknownError(cause)
        } finally {
            if (event is InternalEvent.Destroy) event.destroyJob.complete()
            mutableWebRtcStateFlow.value = buildViewState()
            if (previousError != currentError) {
                previousError = currentError
                val notifyError = currentError?.takeUnless { it is WebRtcError.NotificationPermissionRequired }
                notifyError?.let { service.showErrorNotification(it) } ?: service.hideErrorNotification()
            }
        }
        true
    }

    private suspend fun processEvent(event: WebRtcEvent) {
        when (event) {
            is InternalEvent.InitState -> {
                settingsLoaded = true
                currentError = null
                previousError = null
            }

            is InternalEvent.StartRecording, is InternalEvent.StartStream -> {
                val forRecording = event is InternalEvent.StartRecording
                if (forRecording) recordingStartQueued.set(false)
                if (!settingsLoaded) {
                    XLog.i(getLog("StartStream", "Settings not initialized. Ignoring. recording=$forRecording"))
                    if (forRecording) recordingController.abortStarting(null)
                    return
                }
                val settings = webRtcSettings.data.value
                val audioPermissionGranted =
                    ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (event is InternalEvent.StartStream) {
                    if (event.clearStartupPolicyError && currentError?.isStartupPolicyError() == true) currentError = null
                    if (pendingStartAttemptId != null) {
                        XLog.i(getLog("StartStream", "Permission already pending id=$pendingStartAttemptId"))
                        return
                    }
                    if (streaming) {
                        XLog.d(getLog("StartStream", "Already streaming. Ignoring."))
                        return
                    }
                    if (settings.whipUrl.isBlank()) {
                        currentError = WebRtcError.WhipConfigMissing()
                        XLog.w(getLog("StartStream", "WHIP URL not configured"))
                        return
                    }
                    if (settings.enableMic && !audioPermissionGranted) {
                        currentError = WebRtcError.AudioPermissionRequired()
                        XLog.w(getLog("StartStream", "Audio permission required before startup"))
                        return
                    }
                    val blockedByError = currentError != null
                    if (blockedByError) {
                        XLog.i(getLog("StartStream", "Blocked by error=$currentError"))
                        return
                    }
                }

                val lifetimeEvent = if (forRecording) CaptureLifetime.Event.START_RECORDING else CaptureLifetime.Event.START_STREAM
                val decision = CaptureLifetime.reduce(lifetime, lifetimeEvent)
                XLog.i(getLog("StartStream", "CAPTURE[WEBRTC] $lifetimeEvent $lifetime -> ${decision.effects}"))
                if (Effect.START_CAPTURE !in decision.effects) {
                    applyEffects(decision.effects, if (forRecording) "StartRecording" else "StartStream")
                    return
                }

                pendingStartAttemptId = Uuid.random().toString()
                val startAttemptId = pendingStartAttemptId!!
                captureStart = CaptureStart(stream = !forRecording, recording = forRecording)

                // The source is read at start (the UI blocks switching it while streaming). The grabber needs
                // no MediaProjection, so none of the consent machinery below applies to it.
                if (appSettings.data.value.videoSource == VideoSourceType.USB_GRABBER) {
                    startUsbGrabber(
                        startAttemptId,
                        wantsAudio = wantsAudioForegroundService(settings.enableMic, audioPermissionGranted, forRecording),
                        recordingOnly = forRecording
                    )
                    return
                }

                cachedIntent?.let {
                    check(Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) { "StartStream: cached intent on U+" }
                    waitingForPermission = false
                    try {
                        WebRtcModuleService.dispatchProjectionIntent(service, startAttemptId, it)
                    } catch (cause: Throwable) {
                        if (!cause.isStreamingModuleStartBlocked()) throw cause
                        cancelCaptureStart(RecordingError.CAPTURE_LOST)
                        currentError = WebRtcError.ScreenCaptureStartBlocked(cause)
                    }
                } ?: run {
                    waitingForPermission = true
                    XLog.i(getLog("StartStream", "MP_UI request id=$startAttemptId recording=$forRecording"))
                }
            }

            is WebRtcEvent.CastPermissionsDenied -> {
                if (pendingStartAttemptId != event.startAttemptId) {
                    XLog.i(getLog("CastPermissionsDenied", "MP_UI stale id=${event.startAttemptId}"))
                    return
                }
                cancelCaptureStart(recordingError = null)
            }

            is WebRtcEvent.StartProjection -> processStartProjection(event)

            is InternalEvent.PublisherConnected -> {
                if (event.attemptId != attemptId) {
                    XLog.i(getLog("PublisherConnected", "Stale attempt id=${event.attemptId} current=$attemptId. Ignoring."))
                    return
                }
                connected = true
                reconnecting = false
                currentError = null
                // Drops the pending 4 s disconnect grace and any scheduled attempt (same what).
                handler.removeMessages(WebRtcEvent.Priority.RECONNECT_TIMER)
                val elapsed = if (attemptStartedMs == 0L) 0L else SystemClock.elapsedRealtime() - attemptStartedMs
                XLog.i(getLog("PublisherConnected", "RECONNECT[WEBRTC] attempt=$reconnectAttempt ok elapsed=${elapsed}ms"))
                apply(reconnect.reduce(ReconnectInput.Connected))
                service.setReconnecting(false, sessionActive = streaming)
            }

            is InternalEvent.PublisherDisconnected -> {
                if (event.attemptId != attemptId) {
                    XLog.i(getLog("PublisherDisconnected", "Stale attempt id=${event.attemptId} current=$attemptId. Ignoring."))
                    return
                }
                connected = false
                XLog.i(getLog("PublisherDisconnected", "attempt=${event.attemptId}; 4 s grace armed"))
                sendEvent(InternalEvent.PublisherDisconnectGrace(event.attemptId), timeout = 4_000)
            }

            is InternalEvent.PublisherDisconnectGrace -> {
                if (event.attemptId != attemptId) {
                    XLog.i(getLog("PublisherDisconnectGrace", "Stale attempt id=${event.attemptId} current=$attemptId. Ignoring."))
                    return
                }
                if (connected) {
                    XLog.i(getLog("PublisherDisconnectGrace", "Reconnected within grace attempt=${event.attemptId}. Ignoring."))
                    return
                }
                handleTransportFailure(event.attemptId, IllegalStateException("ICE disconnected > 4 s"))
            }

            is InternalEvent.PublisherFailed -> handleTransportFailure(event.attemptId, event.cause)

            is InternalEvent.ReconnectAttempt -> apply(reconnect.reduce(ReconnectInput.TimerFired(event.token)))

            // Spec rule 10(b) watchdog copy: normally inert, because apply()'s synchronous feed already set
            // abortDone for this token and rule 3 is idempotent. It matters only when that feed was lost.
            is InternalEvent.ReconnectAbortDone -> apply(reconnect.reduce(ReconnectInput.AbortCompleted(event.token)))

            is InternalEvent.NetworkStateChanged -> {
                XLog.i(
                    getLog(
                        "NetworkStateChanged",
                        "RECONNECT[WEBRTC] net=${event.snapshot.state} network=${event.snapshot.networkId} changed=${event.changedNetwork}"
                    )
                )
                apply(reconnect.reduce(ReconnectInput.Network(event.snapshot, event.changedNetwork)))
            }

            is InternalEvent.MicMuteChanged -> {
                webRtcProjection.setMicrophoneMute(event.mute)
                recorder?.session?.setMicMuted(event.mute)
            }

            // Without a recording the capture auto-mirrors and org.webrtc handles rotation, as in 1.8.0.
            is InternalEvent.ConfigurationChange -> onScreenRotatedWhileRecording()

            is InternalEvent.CaptureContentResized -> {
                if (recorder != null) reopenRecorderVideo(content = null, reason = "CaptureContentResized")
            }

            is WebRtcEvent.Intentable.StopRecording ->
                onLifetimeEvent(CaptureLifetime.Event.STOP_RECORDING, event.reason, recordingError = null)

            is InternalEvent.RecorderEnded -> {
                if (event.token != recorder?.token) {
                    XLog.i(getLog("RecorderEnded", "Stale token=${event.token}. Ignoring."))
                    return
                }
                XLog.w(getLog("RecorderEnded", "error=${event.error}"))
                onLifetimeEvent(CaptureLifetime.Event.RECORDING_ENDED, "RecorderEnded ${event.error}", recordingError = null)
            }

            is InternalEvent.RecorderDrawFailed -> {
                if (event.token != recorder?.token) return
                XLog.w(getLog("RecorderDrawFailed", "${event.cause.message}"))
                onLifetimeEvent(CaptureLifetime.Event.STOP_RECORDING, "RecorderDrawFailed", recordingError = RecordingError.ENCODER)
            }

            is InternalEvent.ProjectionStopped ->
                stopStream("ProjectionCoordinator.onStop[g=${event.generation}]", CaptureLifetime.Event.CAPTURE_LOST)

            is InternalEvent.CaptureFatal -> {
                stopStream("CaptureFatal")
                currentError = WebRtcError.VideoError(event.cause)
            }

            is InternalEvent.UsbGrabberOpened -> processUsbGrabberOpened(event)

            is InternalEvent.UsbGrabberOpenFailed -> {
                if (pendingStartAttemptId != event.startAttemptId || event.source !== usbGrabber) {
                    XLog.i(getLog("UsbGrabberOpenFailed", "Stale id=${event.startAttemptId} current=${pendingStartAttemptId ?: "none"}. Ignoring."))
                    event.source.close()
                    return
                }
                XLog.w(getLog("UsbGrabberOpenFailed", "id=${event.startAttemptId} cause=${event.cause}"))
                stopStream("UsbGrabberOpenFailed")
                currentError = (event.cause as? UsbGrabberException)?.let { WebRtcError.UsbGrabberFailure(it.error, it) }
                    ?: WebRtcError.UnknownError(event.cause)
            }

            // Posted by onLost from whatever thread the grabber library is on; torn down here, never there.
            is InternalEvent.UsbGrabberLost -> {
                if (event.source !== usbGrabber) {
                    XLog.i(getLog("UsbGrabberLost", "Stale source error=${event.error}. Ignoring."))
                    return
                }
                stopStream("UsbGrabberLost")
                currentError = WebRtcError.UsbGrabberFailure(event.error)
            }

            is InternalEvent.Error -> {
                stopStream("InternalError")
                currentError = event.error
            }

            // External stop requests (button, tile, overlay, notification, remote, unpair...) end the stream only.
            is WebRtcEvent.Intentable.StopStream -> stopStream(event.reason, CaptureLifetime.Event.STOP_STREAM)

            is WebRtcEvent.Intentable.RecoverError -> {
                stopStream("RecoverError")
                if (!lifetime.recording) {
                    handler.removeMessages(WebRtcEvent.Priority.RECOVER_IGNORE)
                    handler.removeMessages(WebRtcEvent.Priority.START_PROJECTION)
                }
                currentError = null
                previousError = null
            }

            is InternalEvent.Destroy -> stopStream("Destroy")

            else -> throw IllegalArgumentException("Unknown WebRtcEvent: ${event::class.java}")
        }
    }

    private suspend fun processStartProjection(event: WebRtcEvent.StartProjection) {
        if (pendingStartAttemptId != event.startAttemptId) {
            XLog.i(getLog("StartProjection", "MP_UI stale id=${event.startAttemptId} current=${pendingStartAttemptId ?: "none"}"))
            clearPreparedProjectionStartIfNeeded(event.foregroundStartProcessed, event.foregroundStartError)
            if (foregroundPreflightStartAttemptId == event.startAttemptId) foregroundPreflightStartAttemptId = null
            return
        }
        foregroundPreflightStartAttemptId = null
        waitingForPermission = false

        if (!settingsLoaded || streaming || capturing) {
            clearPreparedProjectionStartIfNeeded(event.foregroundStartProcessed, event.foregroundStartError)
            cancelCaptureStart(RecordingError.CAPTURE_LOST)
            XLog.i(getLog("StartProjection", "Not ready or already streaming. Ignoring."))
            return
        }

        val start = captureStart ?: CaptureStart(stream = true, recording = false).also { captureStart = it }
        val settings = webRtcSettings.data.value
        val audioPermissionGranted =
            ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val enableAudio = settings.enableMic && audioPermissionGranted
        val streamStartError = when {
            !start.stream -> null
            settings.enableMic && !audioPermissionGranted -> WebRtcError.AudioPermissionRequired()
            event.foregroundStartError is WebRtcError.AudioPermissionRequired -> event.foregroundStartError
            settings.whipUrl.isBlank() -> WebRtcError.WhipConfigMissing()
            else -> null
        }
        if (streamStartError != null) {
            currentError = streamStartError
            if (!start.recording) {
                clearPreparedProjectionStartIfNeeded(event.foregroundStartProcessed, event.foregroundStartError)
                cancelCaptureStart(recordingError = null)
                return
            }
            captureStart = start.copy(stream = false)
        }

        pendingStartAttemptId = null
        val starting = lifetime
        // 1.8.0: the stream's first publisher attempt is part of the pipeline. A recording does not wait for it.
        val publishWithCapture = starting.stream && !starting.recording

        val buildPipeline: (Long, MediaProjection, Boolean, () -> Boolean) -> Boolean =
            buildPipeline@{ _, mediaProjection, _, isStartupStillValid ->
                val started = webRtcProjection.start(
                    mediaProjection = mediaProjection,
                    videoResizeFactor = settings.videoResizeFactor,
                    fullSize = starting.recording,
                    onCaptureFatal = { cause -> sendEvent(InternalEvent.CaptureFatal(cause)) },
                    onContentResized = { sendEvent(InternalEvent.CaptureContentResized) },
                    isStartupStillValid = isStartupStillValid
                )
                if (!started) return@buildPipeline false
                if (!isStartupStillValid()) {
                    webRtcProjection.stop()
                    return@buildPipeline false
                }

                if (publishWithCapture) {
                    val publishSession = PublishSession(
                        whipUrl = settings.whipUrl,
                        username = settings.username,
                        password = settings.password,
                        videoBitrateBits = settings.videoBitrateBits,
                        videoFps = settings.videoFps,
                        videoResizeFactor = settings.videoResizeFactor,
                        enableAudio = enableAudio
                    )
                    if (!startFirstPublisher(publishSession, muteMic = enableAudio.not() || settings.muteMic)) {
                        webRtcProjection.stop()
                        return@buildPipeline false
                    }
                }

                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    cachedIntent = event.intent
                    service.registerComponentCallbacks(componentCallback)
                }
                true
            }

        val startResult = if (event.foregroundStartProcessed) {
            val foregroundStartError = event.foregroundStartError
            if (foregroundStartError != null) projectionCoordinator.asForegroundStartResult(foregroundStartError)
            else projectionCoordinator.startProjection(event.intent, buildPipeline)
        } else {
            val foregroundError = projectionCoordinator.startForegroundForProjection(
                wantsAudioForegroundService(settings.enableMic, audioPermissionGranted, starting.recording)
            )
            if (foregroundError != null) projectionCoordinator.asForegroundStartResult(foregroundError)
            else projectionCoordinator.startProjection(event.intent, buildPipeline)
        }

        when (startResult) {
            is ProjectionCoordinator.StartResult.Started -> {
                onCaptureStarted(startResult.audioCaptureAllowed, grabberFormat = null)
                if (publishWithCapture) onStreamStarted(enableAudio, "StartProjection")
                else if (starting.stream) startPublisherOnCapture()
                onCaptureUp(starting, "StartProjection")
            }

            is ProjectionCoordinator.StartResult.Interrupted -> {
                if (startResult.cachedIntentAction == ProjectionCoordinator.CachedIntentAction.INVALIDATE) cachedIntent = null
                stopStream("StartProjectionInterrupted")
                currentError = null
            }

            ProjectionCoordinator.StartResult.Busy -> {
                XLog.w(getLog("StartProjection", "Busy"))
                cancelCaptureStart(RecordingError.CAPTURE_LOST)
            }

            is ProjectionCoordinator.StartResult.Blocked -> {
                val cause = startResult.cause
                cancelCaptureStart(RecordingError.CAPTURE_LOST)
                currentError = WebRtcError.ScreenCaptureStartBlocked(cause)
            }

            is ProjectionCoordinator.StartResult.Fatal -> {
                val cause = startResult.cause
                if (startResult.cachedIntentAction == ProjectionCoordinator.CachedIntentAction.INVALIDATE) cachedIntent = null
                if (startResult.failureReason == ProjectionCoordinator.FailureReason.PROJECTION_ACQUIRE_REJECTED) {
                    currentError = WebRtcError.ProjectionAcquireRejected(cause)
                    stopStream("ProjectionAcquireRejected")
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && enableAudio && cause is SecurityException) {
                    currentError = WebRtcError.AudioStartBlocked(cause)
                    stopStream("AudioStartBlocked")
                } else {
                    stopStream("StartProjectionFailed")
                    currentError = cause as? WebRtcError ?: WebRtcError.UnknownError(cause)
                }
            }
        }
    }

    /**
     * USB grabber start, step 1 of 2 (WEBRTC-HT). No MediaProjection anywhere: no consent, no cached Intent,
     * no waitingForPermission, no ProjectionCoordinator, no componentCallbacks. Goes foreground as
     * connectedDevice, then opens the grabber OFF the event loop: open() suspends for up to 10 s (and may sit
     * behind the USB permission dialog), and awaiting it inside handleMessage would hold StopStream and
     * Destroy behind it - long enough for destroyService to hit its join timeout. The result comes back
     * through the queue as UsbGrabberOpened / UsbGrabberOpenFailed; [pendingStartAttemptId] stays set
     * meanwhile, which keeps the UI in CONNECTING and a second start out.
     */
    private fun startUsbGrabber(startAttemptId: String, wantsAudio: Boolean, recordingOnly: Boolean) {
        val enableAudio = try {
            startUsbGrabberForeground(wantsAudio, recordingOnly)
        } catch (cause: Throwable) {
            XLog.w(getLog("startUsbGrabber", "startForeground failed: ${cause.javaClass.simpleName}: ${cause.message}"), cause)
            stopStream("UsbGrabberForegroundFailed")
            currentError = WebRtcError.UnknownError(cause)
            return
        }

        // Read at start like the source itself: a change in Settings applies to the next start.
        val preferredResolution = UsbGrabberResolution.parse(appSettings.data.value.usbGrabberResolution)
        val source = UsbGrabberSource(service.applicationContext)
        usbGrabber = source
        XLog.i(getLog("startUsbGrabber", "Opening id=$startAttemptId audio=$enableAudio resolution=${preferredResolution ?: "auto"}"))
        usbGrabberOpenJob = coroutineScope.launch {
            val format = try {
                // Lock-free on purpose: onLost may run on any thread, even from inside close()/detachSurface()
                // while WEBRTC-HT holds WebRtcProjectionManager's lock. It only posts; the HT tears down.
                source.open(preferredResolution, onLost = { error -> sendEvent(InternalEvent.UsbGrabberLost(source, error)) })
            } catch (cause: Throwable) {
                // A real cancellation comes from stopStream/destroyService, which close the source themselves;
                // closing it here too is free. A timeout that leaked out of open() as a CancellationException,
                // with this job still active, is a plain failure and must reach the queue.
                if (cause is CancellationException && !isActive) {
                    source.close()
                    throw cause
                }
                sendEvent(InternalEvent.UsbGrabberOpenFailed(startAttemptId, source, cause))
                return@launch
            }
            sendEvent(InternalEvent.UsbGrabberOpened(startAttemptId, source, format, enableAudio))
        }
    }

    /**
     * startForeground for the grabber: connectedDevice, plus microphone when the session wants audio.
     * Returns whether the session runs with audio. A microphone type the platform refuses (Android 14+
     * throws SecurityException when the app is not eligible for while-in-use mic access, e.g. a start
     * from the floating button) is retried without it, and the stream then runs without audio. Any other
     * failure, or one on the retry, propagates.
     */
    private fun startUsbGrabberForeground(wantsAudio: Boolean, recordingOnly: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            service.startForeground(0, recordingOnly)
            return wantsAudio
        }
        val connectedDevice = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (wantsAudio && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                service.startForeground(connectedDevice or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, recordingOnly)
                return true
            } catch (cause: SecurityException) {
                XLog.w(getLog("startUsbGrabberForeground", "Microphone type refused. Running without audio. ${cause.message}"))
            }
            service.startForeground(connectedDevice, recordingOnly)
            return false
        }
        // Before R there is no microphone type (and no while-in-use rule for the mic).
        service.startForeground(connectedDevice, recordingOnly)
        return wantsAudio
    }

    /**
     * USB grabber start, step 2 of 2 (WEBRTC-HT): the source is open, so build what the projection path
     * builds - capture, session snapshot, first publisher attempt - and do the same "Started" bookkeeping.
     * Every failure is a full stopStream, which also closes the source, except a failed stream part while the
     * recording wants the capture.
     */
    private suspend fun processUsbGrabberOpened(event: InternalEvent.UsbGrabberOpened) {
        if (pendingStartAttemptId != event.startAttemptId || event.source !== usbGrabber) {
            XLog.i(getLog("UsbGrabberOpened", "Stale id=${event.startAttemptId} current=${pendingStartAttemptId ?: "none"}. Closing."))
            event.source.close()
            return
        }
        pendingStartAttemptId = null
        usbGrabberOpenJob = null

        val settings = webRtcSettings.data.value
        if (captureStart?.stream != false && settings.whipUrl.isBlank()) {
            if (captureStart?.recording != true) {
                stopStream("UsbGrabberWhipConfigMissing")
                currentError = WebRtcError.WhipConfigMissing()
                return
            }
            captureStart = captureStart?.copy(stream = false)
            currentError = WebRtcError.WhipConfigMissing()
        }

        val format = event.format
        if (!webRtcProjection.startUsbGrabber(event.source, format)) {
            stopStream("UsbGrabberCaptureFailed")
            currentError = WebRtcError.VideoError(IllegalStateException("USB grabber capture start failed"))
            return
        }
        val starting = lifetime
        onCaptureStarted(event.enableAudio, format)

        if (starting.stream) {
            val publishSession = PublishSession(
                whipUrl = settings.whipUrl,
                username = settings.username,
                password = settings.password,
                videoBitrateBits = settings.videoBitrateBits,
                // min(setting, grabber); a non-positive value on either side means "no cap" from that side.
                videoFps = listOf(settings.videoFps, format.fps).filter { it > 0 }.minOrNull() ?: 0,
                // Encoded at the grabber's own size: the resize factor is a screen-capture setting.
                videoResizeFactor = 100F,
                enableAudio = event.enableAudio
            )
            if (!startFirstPublisher(publishSession, muteMic = event.enableAudio.not() || settings.muteMic)) {
                stopStream("UsbGrabberPublisherFailed")
                currentError = WebRtcError.UnknownError(IllegalStateException("startPublisher failed"))
                if (!capturing) return
            } else {
                XLog.i(getLog("UsbGrabberOpened", "capture ${format.width}x${format.height}@${format.fps} fps=${publishSession.videoFps}"))
                onStreamStarted(event.enableAudio, "UsbGrabberOpened")
            }
        }
        onCaptureUp(starting, "UsbGrabberOpened")
    }

    /**
     * Shared by both sources once the capture runs: applies the start-time mic mute, takes the session
     * snapshot and starts the first publisher attempt. false == no publisher and no session; the caller
     * tears the capture down.
     */
    private fun startFirstPublisher(publishSession: PublishSession, muteMic: Boolean): Boolean {
        // Muted at start when there is no mic, or when the user muted it.
        webRtcProjection.setMicrophoneMute(muteMic)

        val localMediaStream = webRtcProjection.localMediaStream ?: return false
        XLog.d(getLog("buildPipeline", "localMediaStream=${localMediaStream.id}"))

        session = publishSession
        if (!startPublisher(++attemptId, WhipClient.Timeouts.INITIAL)) {
            session = null
            return false
        }
        return true
    }

    /** "Started" bookkeeping shared by both sources: the capture and the first publisher attempt are up. */
    private suspend fun onStreamStarted(enableAudio: Boolean, logTag: String) {
        streaming = true
        connected = false
        micCaptureActive = enableAudio
        currentError = null
        sessionLocks.acquire(this@WebRtcStreamingService)
        XLog.i(getLog(logTag, "Started"))
        // Seed the reducer with the current network so an offline start uses the blind
        // 15 s cadence instead of the fast backoff.
        apply(reconnect.reduce(ReconnectInput.Network(networkMonitor.current.value, changedNetwork = false)))
    }

    /** The capture a [captureStart] waited for is up, for either source. */
    private fun onCaptureStarted(audioForegroundService: Boolean, grabberFormat: UsbGrabberFormat?) {
        recordingWanted = captureStart?.recording == true
        captureStart = null
        capturing = true
        foregroundHasMic = audioForegroundService
        this.grabberFormat = grabberFormat
        sessionLocks.acquire(this@WebRtcStreamingService)
    }

    /** CAPTURE_UP for the state the start was in ([starting]): the stream part has been handled by the caller. */
    private suspend fun onCaptureUp(starting: CaptureLifetime.State, reason: String) {
        if (!starting.recording || !capturing) return
        val effects = CaptureLifetime.reduce(starting, CaptureLifetime.Event.CAPTURE_UP).effects
        XLog.i(getLog("onCaptureUp", "CAPTURE[WEBRTC] $starting -> $effects"))
        applyEffects(effects, reason)
        if (capturing) service.showForegroundNotification(recordingOnly = !streaming, noSound = recordingWithoutSound())
    }

    // Read when notification 200 is re-emitted; a later change of the session's audio does not re-emit it.
    private fun recordingWithoutSound(): Boolean =
        (recordingController.state.value as? RecordingState.Recording)?.audio == RecordingAudio.UNAVAILABLE

    /** START_PUBLISHER: the stream joins the running capture, the way a stream start ends up after its capture start. */
    private suspend fun startPublisherOnCapture() {
        val settings = webRtcSettings.data.value
        val audioPermissionGranted =
            ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        // The foreground service type is the one the capture started with: no re-promotion for the stream's mic.
        val enableAudio = settings.enableMic && audioPermissionGranted && foregroundHasMic
        val format = grabberFormat
        // The stream's size follows the current resize setting, like a new stream; the capture itself stays full-size.
        if (format == null) webRtcProjection.reconfigureCapture(fullSize = recordingWanted, resizeFactor = settings.videoResizeFactor)
        val publishSession = PublishSession(
            whipUrl = settings.whipUrl,
            username = settings.username,
            password = settings.password,
            videoBitrateBits = settings.videoBitrateBits,
            videoFps = if (format == null) settings.videoFps else listOf(settings.videoFps, format.fps).filter { it > 0 }.minOrNull() ?: 0,
            videoResizeFactor = if (format == null) settings.videoResizeFactor else 100F,
            enableAudio = enableAudio
        )
        if (!startFirstPublisher(publishSession, muteMic = enableAudio.not() || settings.muteMic)) {
            currentError = WebRtcError.UnknownError(IllegalStateException("startPublisher failed"))
            return
        }
        onStreamStarted(enableAudio, "StartStream")
        service.showForegroundNotification(recordingOnly = false)
    }

    /**
     * Entry for STOP_RECORDING and RECORDING_ENDED. When the capture goes with the recording (no stream) it is
     * stopStream that tears down: the listener then sees no live session, so nothing is reported.
     */
    private suspend fun onLifetimeEvent(event: CaptureLifetime.Event, reason: String, recordingError: RecordingError?) {
        val decision = CaptureLifetime.reduce(lifetime, event)
        if (Effect.RELEASE_CAPTURE in decision.effects || Effect.STOP_PUBLISHER in decision.effects) {
            // A variable, not a literal: no stream ends here (StopReasonCoverageTest covers the reported ones).
            stopStream(reason, event, recordingError)
            return
        }
        XLog.i(getLog("onLifetimeEvent", "CAPTURE[WEBRTC] $event $lifetime -> ${decision.effects} reason=$reason"))
        applyEffects(decision.effects, reason, recordingError)
    }

    /** Every effect but START_CAPTURE (the StartStream arm) and the teardown ones, which stopStream runs. */
    private suspend fun applyEffects(effects: List<Effect>, reason: String, recordingError: RecordingError? = null) {
        effects.forEach { effect ->
            when (effect) {
                Effect.RECORD_WHEN_CAPTURED -> captureStart = captureStart?.copy(recording = true)
                Effect.START_PUBLISHER -> startPublisherOnCapture()
                Effect.ATTACH_RECORDER -> if (!attachRecorder()) {
                    onLifetimeEvent(CaptureLifetime.Event.RECORDING_ENDED, reason, recordingError = null)
                    return
                }

                Effect.STOP_RECORDER -> releaseRecorder(stopSession = true, error = recordingError)
                Effect.DETACH_RECORDER -> releaseRecorder(stopSession = false, error = null)
                Effect.ABORT_RECORDING_START -> abortRecordingStart(recordingError)
                Effect.CAPTURE_STREAM_SIZE -> if (grabberFormat == null) webRtcProjection.reconfigureCapture(fullSize = false)
                Effect.START_CAPTURE, Effect.STOP_PUBLISHER, Effect.END_RECORDING_CAPTURE_LOST, Effect.RELEASE_CAPTURE ->
                    XLog.e(getLog("applyEffects", "$effect belongs to stopStream / StartStream"), IllegalStateException("$effect"))
            }
        }
    }

    /** The recording's part of a teardown: before anything it draws from goes. */
    private fun endRecording(effects: List<Effect>, error: RecordingError?) {
        when {
            Effect.END_RECORDING_CAPTURE_LOST in effects -> releaseRecorder(stopSession = true, error = RecordingError.CAPTURE_LOST)
            Effect.STOP_RECORDER in effects -> releaseRecorder(stopSession = true, error = error)
            Effect.DETACH_RECORDER in effects -> releaseRecorder(stopSession = false, error = null)
        }
        if (Effect.ABORT_RECORDING_START in effects) abortRecordingStart(error)
    }

    private fun abortRecordingStart(error: RecordingError?) {
        captureStart = captureStart?.copy(recording = false)
        recordingController.abortStarting(error)
    }

    /** A capture start that ends before the capture is up without a teardown (denied consent, blocked start). */
    private fun cancelCaptureStart(recordingError: RecordingError?) {
        pendingStartAttemptId = null
        waitingForPermission = false
        val start = captureStart ?: return
        captureStart = null
        if (start.recording) recordingController.abortStarting(recordingError)
    }

    /**
     * ATTACH_RECORDER: begins a session (blocking, creates the first file), puts the screen capture at full size and
     * opens the session's video input at the capture size. false == no recording; the caller feeds RECORDING_ENDED.
     */
    private fun attachRecorder(): Boolean {
        recordingWanted = true
        val settings = webRtcSettings.data.value
        val audioPermissionGranted =
            ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val token = ++recorderToken
        val session = recordingController.beginSession(
            micAllowed = audioPermissionGranted && foregroundHasMic,
            micMuted = settings.enableMic.not() || settings.muteMic,
            onEnded = { error -> sendEvent(InternalEvent.RecorderEnded(token, error)) }
        ) ?: run {
            XLog.w(getLog("attachRecorder", "No session: ${recordingController.state.value}"))
            return false
        }
        val format = grabberFormat
        val drawer = RecorderDrawer(webRtcProjection.eglContext, format?.fps?.takeIf { it > 0 } ?: RECORDING_FPS) { cause ->
            sendEvent(InternalEvent.RecorderDrawFailed(token, cause))
        }
        val link = RecorderLink(token, session, drawer)
        recorder = link
        webRtcProjection.captureTap?.recorder = drawer

        val content = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) webRtcProjection.screenSize() else null
        val size = if (format != null) CaptureSize(format.width, format.height)
        else webRtcProjection.reconfigureCapture(fullSize = true, content = content)
        if (size == null) {
            XLog.w(getLog("attachRecorder", "No capture to record"))
            session.stop(RecordingError.CAPTURE_LOST)
            return false
        }
        return openRecorderVideo(link, size)
    }

    private fun openRecorderVideo(link: RecorderLink, size: CaptureSize): Boolean {
        val fps = grabberFormat?.fps?.takeIf { it > 0 } ?: RECORDING_FPS
        val input = try {
            link.session.openVideo(size.width, size.height, fps, repeatPreviousFrame = true)
        } catch (cause: RecordingException) {
            // The session has ended with cause.error; its onEnded (token-gated) arrives later.
            XLog.w(getLog("openRecorderVideo", "${cause.error}: ${cause.message}"), cause)
            return false
        } catch (cause: Throwable) {
            XLog.e(getLog("openRecorderVideo", "${cause.message}"), cause)
            link.session.stop(RecordingError.ENCODER)
            return false
        }
        if (!link.drawer.setOutput(input.surface, input.width, input.height)) {
            link.session.stop(RecordingError.ENCODER)
            return false
        }
        XLog.i(getLog("openRecorderVideo", "capture $size -> file ${input.width}x${input.height}@${input.fps}"))
        return true
    }

    /** Stop drawing, then finalize ([stopSession]) or just drop a session that ended on its own. */
    private fun releaseRecorder(stopSession: Boolean, error: RecordingError?) {
        recordingWanted = false
        val link = recorder ?: return
        recorder = null
        webRtcProjection.captureTap?.recorder = null
        link.drawer.release()
        if (stopSession) link.session.stop(error)
        XLog.i(getLog("releaseRecorder", "stop=$stopSession error=$error -> ${recordingController.state.value}"))
    }

    /** A new file at the capture's new size: rotation below API 34, content resize on API 34+. */
    private suspend fun reopenRecorderVideo(content: CaptureSize?, reason: String) {
        val link = recorder ?: return
        link.drawer.clearOutput()
        link.session.closeVideo()
        val size = if (content != null) webRtcProjection.reconfigureCapture(fullSize = true, content = content)
        else webRtcProjection.screenCaptureSizes()?.first
        if (size == null || !openRecorderVideo(link, size)) {
            if (size == null) link.session.stop(RecordingError.CAPTURE_LOST)
            onLifetimeEvent(CaptureLifetime.Event.RECORDING_ENDED, reason, recordingError = null)
        }
    }

    // ConfigurationChange is registered below API 34 only (with the projection); API 34+ resizes in onCapturedContentResize.
    private suspend fun onScreenRotatedWhileRecording() {
        if (recorder == null || grabberFormat != null) return
        val screen = webRtcProjection.screenSize()
        val content = webRtcProjection.screenCaptureSizes()?.second ?: return
        if (screen == content) return
        XLog.i(getLog("ConfigurationChange", "Screen $content -> $screen while recording: new file"))
        reopenRecorderVideo(content = screen, reason = "ConfigurationChange")
    }

    /**
     * Executes reducer effects on WEBRTC-HT. Never throws: every step is either a pure Handler call,
     * a runCatching-wrapped start, or a log line — an escaped exception here would become
     * HandleMessageException and wipe the cached consent Intent.
     */
    private suspend fun apply(effects: List<ReconnectEffect>) {
        effects.forEach { effect ->
            when (effect) {
                is ReconnectEffect.AbortTransport -> {
                    val old = publisher
                    publisher = null
                    whipClient = null
                    attemptId++
                    connected = false
                    XLog.i(getLog("apply", "RECONNECT[WEBRTC] abort token=${effect.token} attemptId=$attemptId"))
                    // Spec rule 10(b): queue the delayed copy FIRST, ahead of anything that could fail, so
                    // the state machine moves even if the synchronous feed below never runs. CancelScheduled
                    // clears RECONNECT_TIMER only, so a Network input mid-abort cannot drop this message.
                    sendEvent(InternalEvent.ReconnectAbortDone(effect.token), timeout = effect.watchdogDelayMs)
                    // Rule 10(a) has nothing to join here: publisher.stop() is non-blocking (DELETE + close
                    // run on the publisher's IO scope), so the completion is fed back synchronously instead
                    // of after a join - that is what keeps the WebRTC abort instant, and rule 3's idempotence
                    // turns the 4 s copy above into a no-op on the happy path. runCatching keeps this
                    // function's never-throws contract and the feed on the next line unconditional: without
                    // it a throw would cost the whole watchdog delay before the reducer moved again.
                    runCatching { old?.stop() }
                        .onFailure { XLog.w(getLog("apply", "RECONNECT[WEBRTC] abort stop failed: ${it.message}"), it) }
                    apply(reconnect.reduce(ReconnectInput.AbortCompleted(effect.token)))
                }

                is ReconnectEffect.Schedule -> {
                    XLog.i(getLog("apply", "RECONNECT[WEBRTC] schedule token=${effect.token} delay=${effect.delayMs}ms"))
                    sendEvent(InternalEvent.ReconnectAttempt(effect.token), timeout = effect.delayMs)
                }

                ReconnectEffect.CancelScheduled -> handler.removeMessages(WebRtcEvent.Priority.RECONNECT_TIMER)

                is ReconnectEffect.StartAttempt -> {
                    attemptStartedMs = SystemClock.elapsedRealtime()
                    XLog.i(getLog("apply", "RECONNECT[WEBRTC] attempt=${effect.attempt} token=${effect.token} start"))
                    val started = streaming &&
                            webRtcProjection.localMediaStream != null &&
                            startPublisher(++attemptId, WhipClient.Timeouts.RECONNECT)
                    if (!started) {
                        apply(reconnect.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "startPublisherFailed")))
                    }
                }

                is ReconnectEffect.StateChanged -> when (val state = effect.state) {
                    is ReconnectState.Reconnecting -> {
                        reconnecting = true
                        connected = false
                        currentError = null
                        reconnectAttempt = state.attempt
                        XLog.i(
                            getLog(
                                "apply",
                                "RECONNECT[WEBRTC] state=RECONNECTING attempt=${state.attempt} class=${state.failureClass} " +
                                        "reason=\"${state.reason}\" net=${networkMonitor.current.value.state}"
                            )
                        )
                        service.setReconnecting(true, sessionActive = streaming)
                    }

                    is ReconnectState.Connected, ReconnectState.Idle -> {
                        reconnecting = false
                        service.setReconnecting(false, sessionActive = streaming)
                    }
                }

                is ReconnectEffect.GiveUp -> {
                    XLog.w(getLog("apply", "RECONNECT[WEBRTC] give-up reason=\"${effect.reason}\""))
                    // BEFORE stopStream, which sets lastReconnectCause = null: read after the teardown
                    // it is ALWAYS null and the permanent give-up would fall back to the generic
                    // ConnectionFailed(reason) even when the real cause was known. The RTSP twin arm
                    // regressed on exactly this ordering once; both modules now capture first.
                    val cause = lastReconnectCause
                    stopStream("PublisherPermanent")
                    currentError = cause?.toWebRtcError() ?: WebRtcError.ConnectionFailed(effect.reason)
                }
            }
        }
    }

    /**
     * Creates one publisher attempt on the EXISTING localMediaStream tracks (a fresh PeerConnection is
     * attached to them; tracks are disposed only in webRtcProjection.stop()). Never throws: the caller
     * runs on the module HandlerThread, where an escaped exception becomes HandleMessageException.
     */
    private fun startPublisher(id: Long, timeouts: WhipClient.Timeouts): Boolean {
        val currentSession = session ?: run {
            XLog.w(getLog("startPublisher", "No session snapshot"))
            return false
        }
        val stream = webRtcProjection.localMediaStream ?: run {
            XLog.w(getLog("startPublisher", "No localMediaStream"))
            return false
        }

        val client = WhipClient(currentSession.whipUrl, currentSession.username, currentSession.password, timeouts, serverUrlPolicy)
        val publisherAttempt = WebRtcPublisher(
            factory = webRtcProjection.peerConnectionFactory,
            videoCodecs = webRtcProjection.videoCodecs,
            audioCodecs = webRtcProjection.audioCodecs,
            whipClient = client,
            coroutineScope = coroutineScope,
            videoBitrateBits = currentSession.videoBitrateBits,
            videoFps = currentSession.videoFps,
            videoResizeFactor = currentSession.videoResizeFactor,
            enableAudio = currentSession.enableAudio,
            attemptId = id,
            onConnected = { sendEvent(InternalEvent.PublisherConnected(id)) },
            onDisconnected = { sendEvent(InternalEvent.PublisherDisconnected(id)) },
            onFailed = { cause -> sendEvent(InternalEvent.PublisherFailed(id, cause)) }
        )
        // Assign BEFORE start(): a synchronous failure inside start() must find the fields set so the
        // abort path has something to tear down.
        whipClient = client
        publisher = publisherAttempt

        return runCatching { publisherAttempt.start(stream) }
            .onFailure {
                XLog.w(getLog("startPublisher", "start failed: ${it.message}"), it)
                publisherAttempt.stop()
                publisher = null
                whipClient = null
            }
            .isSuccess
    }

    private suspend fun handleTransportFailure(id: Long, cause: Throwable) {
        if (id != attemptId) {
            XLog.i(getLog("handleTransportFailure", "Stale attempt id=$id current=$attemptId. Ignoring."))
            return
        }
        if (!AUTO_RECONNECT) {
            stopStream("InternalError")
            currentError = cause.toWebRtcError()
            return
        }
        val failureClass = WebRtcFailureClassifier.classify(cause)
        val reason = cause.message ?: "failed"
        XLog.i(getLog("handleTransportFailure", "RECONNECT[WEBRTC] attempt=$reconnectAttempt failed class=$failureClass reason=\"$reason\""))
        lastReconnectCause = cause
        apply(reconnect.reduce(ReconnectInput.TransportFailed(failureClass, reason)))
    }

    /**
     * The one teardown site. [event] decides what goes (CaptureLifetime): the stream (network) part always, the
     * recording first when it ends, the capture only when nothing else wants it. Our own reasons are classified by
     * [CaptureLifetime.stopEventFor]; external stop requests pass STOP_STREAM.
     */
    private fun stopStream(
        reason: String?,
        event: CaptureLifetime.Event = CaptureLifetime.stopEventFor(reason),
        recordingError: RecordingError? = null
    ) {
        XLog.d(getLog("stopStream", "reason=$reason, event=$event, streaming=$streaming"))
        val wasStreaming = streaming
        runCatching { stopListener.onSessionEnded(reason, wasStreaming) }
            .onFailure { XLog.w(getLog("stopStream", "Stop listener failed: ${it.message}"), it) }
        service.setReconnecting(false, sessionActive = wasStreaming)
        XLog.i(getLog("stopStream", "RECONNECT[WEBRTC] stop reason=$reason"))

        val lifetimeBefore = lifetime
        val effects = CaptureLifetime.reduce(lifetimeBefore, event).effects
        XLog.i(getLog("stopStream", "CAPTURE[WEBRTC] $event $lifetimeBefore -> $effects"))
        endRecording(effects, recordingError ?: if (event == CaptureLifetime.Event.CAPTURE_LOST) RecordingError.CAPTURE_LOST else null)

        // Rotates the reducer token (late AbortCompleted/TimerFired become no-ops) and clears both
        // reconnect whats; the effects are applied here directly, so the returned list is ignored.
        reconnect.reduce(ReconnectInput.Stop)
        handler.removeMessages(WebRtcEvent.Priority.RECONNECT_TIMER)
        handler.removeMessages(WebRtcEvent.Priority.RECONNECT_ABORT)

        publisher?.stop()
        publisher = null
        whipClient = null
        session = null
        // Invalidate every in-flight publisher callback: a late PublisherFailed/Connected from the
        // attempt we just tore down must not resurrect anything.
        attemptId++
        reconnecting = false
        reconnectAttempt = 0
        attemptStartedMs = 0
        lastReconnectCause = null

        streaming = false
        connected = false
        micCaptureActive = false
        captureStart = captureStart?.copy(stream = false)

        if (Effect.RELEASE_CAPTURE !in effects) {
            // The recording keeps the capture, the projection and the foreground service.
            if (wasStreaming) service.showForegroundNotification(recordingOnly = true, noSound = recordingWithoutSound())
            return
        }

        pendingStartAttemptId = null
        foregroundPreflightStartAttemptId = null
        waitingForPermission = false
        captureStart = null

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { service.unregisterComponentCallbacks(componentCallback) }
        }

        webRtcProjection.stop()
        projectionCoordinator.stop()

        // USB grabber: webRtcProjection.stop() has already closed a source its capturer was running, in the
        // capturer's release order. This covers one still opening, or opened but not handed over yet.
        usbGrabberOpenJob?.cancel()
        usbGrabberOpenJob = null
        usbGrabber?.let { runCatching { it.close() } }
        usbGrabber = null

        capturing = false
        recordingWanted = false
        foregroundHasMic = false
        grabberFormat = null

        sessionLocks.release(this@WebRtcStreamingService)
        service.stopForeground()
    }

    private fun Throwable.toWebRtcError(): WebRtcError = when (this) {
        is WebRtcError -> this
        is WhipClient.WhipException -> WebRtcError.WhipError(message)
        else -> WebRtcError.ConnectionFailed(message)
    }
}
