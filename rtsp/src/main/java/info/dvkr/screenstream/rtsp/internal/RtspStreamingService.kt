package info.dvkr.screenstream.rtsp.internal

import android.Manifest
import android.content.ComponentCallbacks
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.Surface
import android.widget.Toast
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import androidx.core.util.toClosedRange
import androidx.window.layout.WindowMetricsCalculator
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.analytics.EntryPoint
import info.dvkr.screenstream.common.analytics.StartFailGroup
import info.dvkr.screenstream.common.analytics.StreamMode
import info.dvkr.screenstream.common.analytics.StreamingAnalytics
import info.dvkr.screenstream.common.analytics.StreamingSessionAnalyticsTracker
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.getVersionName
import info.dvkr.screenstream.common.isLocalNetworkPermissionGranted
import info.dvkr.screenstream.common.module.ProjectionCoordinator
import info.dvkr.screenstream.common.module.StreamSessionLocks
import info.dvkr.screenstream.common.module.isStreamingModuleStartBlocked
import info.dvkr.screenstream.common.net.LogSafe
import info.dvkr.screenstream.common.network.NetworkMonitor
import info.dvkr.screenstream.common.reconnect.FailureClass
import info.dvkr.screenstream.common.reconnect.NetworkSnapshot
import info.dvkr.screenstream.common.reconnect.NetworkState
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
import info.dvkr.screenstream.rtsp.R
import info.dvkr.screenstream.rtsp.RtspModuleService
import info.dvkr.screenstream.rtsp.internal.EncoderUtils.adjustResizeFactor
import info.dvkr.screenstream.rtsp.internal.audio.AudioEncoder
import info.dvkr.screenstream.rtsp.internal.audio.AudioSource
import info.dvkr.screenstream.rtsp.internal.onvif.OnvifServer
import info.dvkr.screenstream.rtsp.internal.rtsp.RtspUrl
import info.dvkr.screenstream.rtsp.internal.rtsp.isPublishAddress
import info.dvkr.screenstream.rtsp.internal.rtsp.mediaTransport
import info.dvkr.screenstream.rtsp.internal.rtsp.client.RtspClient
import info.dvkr.screenstream.rtsp.internal.rtsp.server.ClientStats
import info.dvkr.screenstream.rtsp.internal.rtsp.server.NetworkHelper
import info.dvkr.screenstream.rtsp.internal.rtsp.server.RtspServer
import info.dvkr.screenstream.rtsp.internal.video.EglRenderer
import info.dvkr.screenstream.rtsp.internal.video.VideoEncoder
import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.rtsp.settings.effective
import info.dvkr.screenstream.rtsp.settings.requestedAudioEncoder
import info.dvkr.screenstream.rtsp.settings.requestedVideoEncoder
import info.dvkr.screenstream.rtsp.ui.RtspBindError
import info.dvkr.screenstream.rtsp.ui.RtspBinding
import info.dvkr.screenstream.rtsp.ui.RtspClientStatus
import info.dvkr.screenstream.rtsp.ui.RtspError
import info.dvkr.screenstream.rtsp.ui.RtspState
import info.dvkr.screenstream.rtsp.ui.isStartupPolicyError
import info.dvkr.screenstream.usbgrabber.UsbGrabberError
import info.dvkr.screenstream.usbgrabber.UsbGrabberException
import info.dvkr.screenstream.usbgrabber.UsbGrabberFormat
import info.dvkr.screenstream.usbgrabber.UsbGrabberResolution
import info.dvkr.screenstream.usbgrabber.UsbGrabberSource
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URISyntaxException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

internal class RtspStreamingService(
    private val service: RtspModuleService,
    private val mutableRtspStateFlow: MutableStateFlow<RtspState>,
    private val rtspSettings: RtspSettings,
    private val appSettings: AppSettings,
    private val networkHelper: NetworkHelper,
    private val streamingAnalytics: StreamingAnalytics,
    private val networkMonitor: NetworkMonitor,
    private val sessionLocks: StreamSessionLocks,
    private val stopListener: StreamStopListener,
    private val recordingController: RecordingController
) : HandlerThread("RTSP-HT", android.os.Process.THREAD_PRIORITY_DISPLAY), Handler.Callback {

    private val appVersion = service.getVersionName()
    private val projectionManager = service.application.getSystemService(MediaProjectionManager::class.java)
    private val handler: Handler by lazy(LazyThreadSafetyMode.NONE) { Handler(looper, this) }
    private val mainHandler: Handler by lazy(LazyThreadSafetyMode.NONE) { Handler(Looper.getMainLooper()) }
    private val coroutineDispatcher: CoroutineDispatcher by lazy(LazyThreadSafetyMode.NONE) { handler.asCoroutineDispatcher("RTSP-HT_Dispatcher") }
    private val supervisorJob = SupervisorJob()
    private val coroutineScope by lazy(LazyThreadSafetyMode.NONE) { CoroutineScope(supervisorJob + coroutineDispatcher) }
    private val projectionCoordinator by lazy(LazyThreadSafetyMode.NONE) {
        ProjectionCoordinator(
            tag = "RTSP",
            projectionManager = projectionManager,
            callbackHandler = handler,
            startForeground = { fgsType -> service.startForeground(fgsType, captureOnly = projectionState.pendingStartForRecording) },
            onProjectionStopped = { generation ->
                XLog.i(getLog("ProjectionCoordinator.onStop", "g=$generation, mode=${rtspSettings.data.value.mode}, active=${projectionState.active != null}"))
                sendEvent(InternalEvent.CaptureLost("ProjectionCoordinator.onStop[generation=$generation]"))
            }
        )
    }

    @MainThread
    internal fun prepareStartProjectionForeground(startAttemptId: String): Boolean {
        val currentStartAttemptId = projectionState.pendingStartAttemptId
        if (currentStartAttemptId != startAttemptId) {
            XLog.i(getLog("prepareStartProjectionForeground", "MP_UI stale id=$startAttemptId current=${currentStartAttemptId ?: "none"}"))
            return false
        }
        val currentForegroundPreflightStartAttemptId = projectionState.foregroundPreflightStartAttemptId
        if (currentForegroundPreflightStartAttemptId != null) {
            XLog.i(getLog("prepareStartProjectionForeground", "Foreground preflight already pending id=$currentForegroundPreflightStartAttemptId"))
            return false
        }
        projectionState.foregroundPreflightStartAttemptId = startAttemptId
        return true
    }

    @MainThread
    internal fun tryStartProjectionForeground(): Throwable? {
        val settings = effectiveSettings()
        val audioPermissionGranted =
            ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (projectionState.pendingStartForRecording) {
            // A recording takes the microphone whenever it may, whatever the stream's audio settings say.
            val foregroundStartError = projectionCoordinator.startForegroundForProjection(audioPermissionGranted)
            XLog.i(getLog("tryStartProjectionForeground", "SP_TRACE route=preflight_v1 stage=foreground_preflight purpose=recording hasAudioPermission=$audioPermissionGranted result=${foregroundStartError?.javaClass?.simpleName ?: "ok"}"))
            return foregroundStartError
        }
        val wantsAudio = settings.enableMic || settings.enableDeviceAudio
        if (!audioPermissionGranted && wantsAudio) {
            return RtspError.AudioPermissionRequired()
        }
        val wantsMicrophoneForSession = audioPermissionGranted && settings.enableMic
        val wantsDeviceAudioForSession = audioPermissionGranted && settings.enableDeviceAudio
        val wantsAudioForegroundService = wantsMicrophoneForSession || wantsDeviceAudioForSession
        val foregroundStartError = projectionCoordinator.startForegroundForProjection(wantsAudioForegroundService)
        val audioMode = when {
            wantsMicrophoneForSession && wantsDeviceAudioForSession -> "both"
            wantsMicrophoneForSession -> "mic"
            wantsDeviceAudioForSession -> "device"
            else -> "none"
        }
        XLog.i(getLog("tryStartProjectionForeground", "SP_TRACE route=preflight_v1 stage=foreground_preflight mode=${settings.mode} audioMode=$audioMode hasAudioPermission=$audioPermissionGranted result=${foregroundStartError?.javaClass?.simpleName ?: "ok"}"))
        return foregroundStartError
    }

    private fun clearPreparedProjectionStartIfNeeded(foregroundStartProcessed: Boolean, foregroundStartError: Throwable?) {
        if (!foregroundStartProcessed || foregroundStartError != null) return
        projectionCoordinator.stop()
        service.stopForeground()
    }

    private val sessionAnalyticsTracker by lazy(LazyThreadSafetyMode.NONE) {
        StreamingSessionAnalyticsTracker(
            analytics = streamingAnalytics,
            streamModeProvider = {
                when (rtspSettings.data.value.mode) {
                    RtspSettings.Values.Mode.SERVER -> StreamMode.RTSP_SERVER
                    RtspSettings.Values.Mode.CLIENT -> StreamMode.RTSP_CLIENT
                }
            },
            nowElapsedRealtimeMs = { SystemClock.elapsedRealtime() }
        )
    }

    /**
     * What renders into [ActiveCapture.captureSurface]: the screen through a VirtualDisplay of the session's
     * MediaProjection, or a USB grabber, which queues its frames into the same surface and has no MediaProjection at all.
     */
    private sealed interface CaptureSource {
        /** Stops rendering into [surface] ahead of a size change. */
        fun detach(surface: Surface)

        /** Renders into [surface] at the new size. */
        fun attach(surface: Surface, width: Int, height: Int, densityDpi: Int)

        class Screen(val mediaProjection: MediaProjection, var virtualDisplay: VirtualDisplay) : CaptureSource {
            override fun detach(surface: Surface) {
                virtualDisplay.surface = null
            }

            override fun attach(surface: Surface, width: Int, height: Int, densityDpi: Int) {
                virtualDisplay.resize(width, height, densityDpi)
                virtualDisplay.surface = surface
            }

            /** A new VirtualDisplay of the same projection on [surface] (API < 34 only: one per projection from 34). */
            fun recreate(surface: Surface, width: Int, height: Int, densityDpi: Int) {
                virtualDisplay.release()
                virtualDisplay = mediaProjection.createVirtualDisplay(
                    "ScreenStreamVirtualDisplay", width, height, densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface, null, null
                ) ?: throw IllegalStateException("createVirtualDisplay returned null")
            }
        }

        class UsbGrabber(val grabber: UsbGrabberSource) : CaptureSource {
            override fun detach(surface: Surface) = grabber.detachSurface(surface)

            // The grabber keeps its own frame size; the GL renderer scales it to each output.
            override fun attach(surface: Surface, width: Int, height: Int, densityDpi: Int) = grabber.attachSurface(surface)
        }
    }

    /** The stream's part of a capture: its encoders and its renderer output. [bitRate]: what the video encoder was last prepared with. */
    private class StreamPipeline(
        val videoEncoder: VideoEncoder,
        var output: EglRenderer.Output,
        var audioEncoder: AudioEncoder?,
        val micCaptureActive: Boolean,
        val onVideoReconfigureStart: () -> Unit,
        var bitRate: Int
    ) {
        fun stop(renderer: EglRenderer) {
            renderer.removeOutput(output)
            videoEncoder.stop()
            audioEncoder?.stop()
        }
    }

    /**
     * The recording's part of a capture. Also the identity its events carry: an event for an attachment that is no
     * longer [ActiveCapture.recording] is stale.
     */
    private class RecordingAttachment {
        lateinit var session: RecordingSession
        var output: EglRenderer.Output? = null
    }

    /**
     * The capture: [source] renders into [captureSurface], the input of [renderer], which draws into the encoders'
     * inputs - the stream's ([stream]) and the recording's ([recording]). It lives while either needs it.
     * [captureWidth] x [captureHeight] is the VirtualDisplay's and the input texture's size; [sourceWidth] x
     * [sourceHeight] what is captured at full size (the screen's bounds, the captured content, the grabber's frame).
     * [audioForegroundService]: the foreground service may record the microphone (it holds the microphone type, or
     * needs none). Fixed for the capture's life: a stream or recording joining later does not promote it again.
     */
    private class ActiveCapture(
        val source: CaptureSource,
        val renderer: EglRenderer,
        var captureSurface: Surface,
        var captureWidth: Int,
        var captureHeight: Int,
        var sourceWidth: Int,
        var sourceHeight: Int,
        val sourceFps: Int?,
        var deviceConfiguration: Configuration,
        val audioForegroundService: Boolean
    ) {
        var stream: StreamPipeline? = null
        var recording: RecordingAttachment? = null

        val holders: CaptureHolders
            get() = CaptureHolders(stream = stream != null, recording = recording != null)

        val recordingFps: Int = CaptureLifetime.recordingFps(sourceFps)

        override fun toString(): String =
            "${source.javaClass.simpleName} capture=${captureWidth}x$captureHeight source=${sourceWidth}x$sourceHeight " +
                    "stream=${stream?.let { "${it.videoEncoder.width}x${it.videoEncoder.height}@${it.videoEncoder.fps}" }} " +
                    "recording=${recording?.output?.toString() ?: (recording != null).toString()}"

        /** Releases the capture. A recording is detached before this. */
        fun stop(projectionCallback: MediaProjection.Callback) {
            val stream = stream
            this.stream = null
            when (source) {
                is CaptureSource.Screen -> {
                    renderer.stop()
                    stream?.videoEncoder?.stop()
                    // Already released when a re-creation failed half way.
                    val virtualDisplay = source.virtualDisplay
                    runCatching { virtualDisplay.surface = null }
                    runCatching { virtualDisplay.release() }
                    runCatching { captureSurface.release() }

                    stream?.audioEncoder?.stop()

                    source.mediaProjection.unregisterCallback(projectionCallback)
                }

                is CaptureSource.UsbGrabber -> {
                    // Producer first: tell the grabber to stop rendering into captureSurface before the renderer
                    // releases the SurfaceTexture behind it. The library applies both on its own (main) thread, so
                    // this orders the requests; it does not wait for them. UVCAndroid tolerates the SurfaceTexture
                    // going away first: its EGL calls on an abandoned surface return error codes and log.
                    // A local: the smart cast of `source` does not reach into runCatching's receiver lambda.
                    val grabber = source.grabber
                    runCatching { grabber.detachSurface(captureSurface) }
                    grabber.close()
                    renderer.stop()
                    stream?.videoEncoder?.stop()
                    runCatching { captureSurface.release() }

                    stream?.audioEncoder?.stop()
                }
            }
        }
    }

    private class ProjectionState(
        @Volatile var pendingStartAttemptId: String? = null,
        @Volatile var foregroundPreflightStartAttemptId: String? = null,
        var waitingForPermission: Boolean = false,
        var cachedIntent: Intent? = null,
        var active: ActiveCapture? = null,
        // Written on the encoder threads (onVideoParams / onAudioParams), read on RTSP-HT in
        // startReconnectAttempt, so both need to be visible across threads.
        @Volatile var lastVideoParams: VideoParams? = null,
        @Volatile var lastAudioParams: AudioParams? = null,
        // The pending start (pendingStartAttemptId) brings the capture up for a recording, not for a stream. Read on
        // the main thread for the foreground promotion.
        @Volatile var pendingStartForRecording: Boolean = false
    )

    private data class DiscoveredBinding(val bindKey: String, val label: String, val fullAddress: String)

    private data class ServerBindConfig(
        val interfaceFilter: Int,
        val addressFilter: Int,
        val enableIPv4: Boolean,
        val enableIPv6: Boolean,
        val serverPort: Int,
        val serverPath: String,
        val serverProtocol: RtspSettings.Values.ProtocolPolicy
    )

    // All vars must be read/write on this (RTSP_HT) thread
    private var selectedVideoEncoderInfo: VideoCodecInfo? = null
    private var selectedAudioEncoderInfo: AudioCodecInfo? = null
    private var projectionState: ProjectionState = ProjectionState()

    // @Volatile, single-writer exception to the rule above: both references are assigned ONLY on
    // RTSP-HT (InitState), but destroyService() reads them from @MainThread on the dropped-Destroy
    // emergency path (cancelAbortScope / abortTransportNow / the server branch). Without @Volatile
    // that read is a data race that may see a stale null and skip the emergency teardown entirely.
    // The controllers' own state stays RTSP-HT-confined - see RtspClientController.abortTransportNow.
    @Volatile
    private var serverController: RtspServerController? = null

    @Volatile
    private var clientController: RtspClientController? = null

    // @Volatile for the same reason as the two controllers: assigned only on RTSP-HT, from the moment a
    // grabber start opens the device until stopStream closes it, and read by destroyService() on the
    // dropped-Destroy path. A grabber session has no MediaProjection whose stop() would end the capture,
    // so nothing else releases the device there.
    @Volatile
    private var usbGrabber: UsbGrabberSource? = null

    // @Volatile for the same reason: the recording's session from attach to detach, read by destroyService() on the
    // dropped-Destroy path, where the file must still be closed.
    @Volatile
    private var recordingSession: RecordingSession? = null

    private var currentError: RtspError? = null
    private var previousError: RtspError? = null
    private var audioCaptureDisabled: Boolean = false
    private var audioIssueToastShown: Boolean = false
    private var resizeActor: ResizeConflateActor? = null
    private var usbGrabberOpenJob: Job? = null
    private var settingsLoaded: Boolean = false
    private var initializedMode: RtspSettings.Values.Mode? = null
    private var codecChangeDeferred: Boolean = false
    // All vars must be read/write on this (RTSP_HT) thread

    /** Debug options off: the stream's size, rate and bitrate come from [StreamVideoPolicy], not from the stored values. */
    private val autoVideo: Boolean get() = appSettings.data.value.debugOptionsEnabled.not()

    /** The values the stream runs with; nothing is written back. */
    private fun effectiveSettings(): RtspSettings.Data = rtspSettings.data.value.effective(appSettings.data.value.debugOptionsEnabled)

    /**
     * Rotation and captured-content size changes of a screen capture, conflated, applied on RTSP-HT. Part of the
     * capture, so a recording alone follows a rotation too.
     */
    private inner class ResizeConflateActor(private val capture: ActiveCapture) {
        private val resizeRequests = Channel<Pair<Int, Int>>(Channel.CONFLATED)
        private val job: Job = coroutineScope.launch {
            for (source in resizeRequests) {
                if (projectionState.active !== capture) continue
                try {
                    onSourceResized(capture, source.first, source.second)
                } catch (failure: CaptureResizeFailure) {
                    sendEvent(InternalEvent.Error(failure.cause.toVideoReconfigureError(), stopReason = "CaptureFatal"))
                    return@launch
                } catch (cause: Throwable) {
                    // The stream's encoder failed: the stream ends, a recording keeps the capture and its rotations.
                    sendEvent(InternalEvent.Error(cause.toVideoReconfigureError()))
                    if (capture.recording == null) return@launch
                }
            }
        }

        fun offer(sourceWidth: Int, sourceHeight: Int) {
            if (sourceWidth <= 0 || sourceHeight <= 0) return
            resizeRequests.trySend(sourceWidth to sourceHeight)
        }

        fun close() {
            resizeRequests.close()
            job.cancel()
        }
    }

    /** The capture itself could not change size: the capture is lost, not only the stream. */
    private class CaptureResizeFailure(override val cause: Throwable) : Exception(cause.message, cause)

    private inner class RtspServerController {
        var isActive: Boolean = false

        var bindings: List<RtspBinding> = emptyList()
            private set

        val statsSnapshot: List<ClientStats>
            get() = server?.getClientStatsSnapshot().orEmpty()

        private var generation: Long = 0L
        private var statsHeartbeatJob: Job? = null
        private var discoveredBindings: List<DiscoveredBinding> = emptyList()
        private var onvifServer: OnvifServer? = null

        private var server: RtspServer? = null

        suspend fun onEvent(event: InternalEvent.RtspServer) {
            if (event !is InternalEvent.RtspServer.DiscoverAddress &&
                event !is InternalEvent.RtspServer.OnvifDiscoveryChanged &&
                event.generation != generation
            ) {
                XLog.d(getLog("RtspServer:${event::class.simpleName}", "Stale generation=${event.generation}. Ignoring."))
                return
            }

            when (event) {
                is InternalEvent.RtspServer.DiscoverAddress -> {
                    if (service.isLocalNetworkPermissionGranted().not()) {
                        clearServer()
                        currentError = RtspError.LocalNetworkPermissionRequired()
                        return
                    }

                    clearServer()

                    runCatching {
                        val netInterfaces = networkHelper.getNetInterfaces(
                            rtspSettings.data.value.interfaceFilter,
                            rtspSettings.data.value.addressFilter,
                            rtspSettings.data.value.enableIPv4,
                            rtspSettings.data.value.enableIPv6,
                        )

                        XLog.d(getLog("DiscoverAddress", "${netInterfaces.size} interfaces discovered (${event.reason})"))

                        if (netInterfaces.isEmpty()) {
                            if (event.attempt < 4) {
                                sendEvent(
                                    InternalEvent.RtspServer.DiscoverAddress(reason = event.reason, attempt = event.attempt + 1),
                                    1000
                                )
                            } else {
                                XLog.w(getLog("RtspServer", "No interfaces to bind. Stopping stream and give up."))
                                stopStream(true)
                                currentError = RtspError.ServerError.AddressNotFoundException()
                            }
                        } else {
                            if (currentError is RtspError.ServerError.AddressNotFoundException) currentError = null

                            val port = rtspSettings.data.value.serverPort
                            val path = rtspSettings.data.value.serverPath
                            val protocolPolicy = rtspSettings.data.value.serverProtocol

                            discoveredBindings = netInterfaces.map { netInterface ->
                                DiscoveredBinding(
                                    bindKey = netInterface.bindKey,
                                    label = netInterface.label,
                                    fullAddress = netInterface.buildUrl(port, path)
                                )
                            }
                            bindings = discoveredBindings.map { item ->
                                RtspBinding(label = item.label, fullAddress = item.fullAddress, bindError = null)
                            }

                            server = RtspServer(
                                appVersion = appVersion,
                                generation = ++generation,
                                onEvent = {
                                    XLog.d(getLog("RtspServer.onEvent", it.toString()))
                                    sendEvent(it)
                                },
                                onRequestKeyFrame = { projectionState.active?.stream?.videoEncoder?.requestKeyFrame() }
                            ).apply {
                                start(netInterfaces.toList(), port, path, protocolPolicy)
                            }

                            projectionState.lastVideoParams?.let { params ->
                                server?.setVideoData(params.codec, params.sps, params.pps, params.vps)
                                projectionState.active?.stream?.videoEncoder?.requestKeyFrame()
                            }
                            projectionState.lastAudioParams?.let { params ->
                                server?.setAudioData(params)
                            }

                            XLog.d(getLog("RtspServer", "(Re)start on ${netInterfaces.size} interfaces, protocol=$protocolPolicy"))
                        }
                    }.onFailure {
                        XLog.w(getLog("DiscoverAddress", "Failed: ${it.message}"), it)
                        stopStream(true)
                        currentError = RtspError.UnknownError(it)
                    }
                }

                is InternalEvent.RtspServer.OnStart -> {
                    isActive = true
                    currentError = null
                    onvifServer = OnvifServer(
                        context = service,
                        deviceId = rtspSettings.data.value.onvifDeviceId,
                        appVersion = appVersion,
                        protocolPolicy = rtspSettings.data.value.serverProtocol,
                        endpoints = event.endpoints
                    ).also { server ->
                        updateOnvifVideoMetadata(server, projectionState.lastVideoParams)
                        server.setEnabled(rtspSettings.data.value.onvifDiscoveryEnabled)
                    }
                }

                is InternalEvent.RtspServer.OnBindFailures -> {
                    bindings = discoveredBindings.map { item ->
                        RtspBinding(label = item.label, fullAddress = item.fullAddress, bindError = event.failures[item.bindKey])
                    }
                }

                is InternalEvent.RtspServer.OnError -> {
                    stopStream(stopServer = true, stopReason = "RtspServerError")
                    currentError = event.error
                    isActive = false
                }

                is InternalEvent.RtspServer.OnStop -> clearServer()
                is InternalEvent.RtspServer.OnClientStats -> Unit // Intentional to trigger serverClientStats update
                is InternalEvent.RtspServer.OnvifDiscoveryChanged -> {
                    onvifServer?.setEnabled(rtspSettings.data.value.onvifDiscoveryEnabled)
                }
            }
        }

        fun start(coroutineScope: CoroutineScope) {
            statsHeartbeatJob?.cancel()
            statsHeartbeatJob = coroutineScope.launch {
                while (isActive) {
                    sendEvent(InternalEvent.RtspServer.OnClientStats(generation))
                    delay(1000.milliseconds)
                }
            }
        }

        suspend fun stop(stopServer: Boolean) {
            if (server == null) return

            statsHeartbeatJob?.cancel()
            statsHeartbeatJob = null

            if (stopServer) {
                clearServer()
            } else {
                server?.disconnectAllClients()
                server?.clearMediaParams()
                onvifServer?.let { updateOnvifVideoMetadata(it, null) }
            }
        }

        fun setVideoParams(video: VideoParams, width: Int = 0, height: Int = 0) {
            server?.setVideoData(video.codec, video.sps, video.pps, video.vps)
            val currentOnvifServer = onvifServer
            if (currentOnvifServer != null) {
                coroutineScope.launch {
                    if (onvifServer === currentOnvifServer && projectionState.lastVideoParams === video) {
                        updateOnvifVideoMetadata(currentOnvifServer, video, width, height)
                    }
                }
            }
        }

        fun setAudioParams(audio: AudioParams?) {
            server?.setAudioData(audio)
        }

        fun onFrame(frame: MediaFrame) = when (frame) {
            is MediaFrame.VideoFrame -> server?.onVideoFrame(frame) ?: frame.release()
            is MediaFrame.AudioFrame -> server?.onAudioFrame(frame) ?: frame.release()
        }

        private suspend fun updateOnvifVideoMetadata(onvifServer: OnvifServer, videoParams: VideoParams?, width: Int = 0, height: Int = 0) {
            val videoEncoder = projectionState.active?.stream?.videoEncoder
            onvifServer.setVideoMetadata(
                videoParams = videoParams,
                width = width.takeIf { it > 0 } ?: videoEncoder?.width ?: 0,
                height = height.takeIf { it > 0 } ?: videoEncoder?.height ?: 0,
                fps = effectiveSettings().videoFps
            )
        }

        private suspend fun clearServer() {
            statsHeartbeatJob?.cancel()
            statsHeartbeatJob = null
            onvifServer?.close()
            onvifServer = null
            generation++
            server?.stop()
            server = null
            isActive = false
            discoveredBindings = emptyList()
            bindings = emptyList()
        }
    }

    private inner class RtspClientController {
        var status: RtspClientStatus = RtspClientStatus.IDLE

        // Read per frame from encoder threads (onFrame), written on RTSP-HT.
        @Volatile
        private var client: RtspClient? = null
        private var generation: Long = 0L

        // Transport actually used for the current session (may differ from the persisted setting
        // after a sticky UDP->TCP switch). The persisted RtspSettings.clientProtocol is never mutated.
        private var effectiveProtocol: RtspSettings.Values.ProtocolPolicy = RtspSettings.Values.ProtocolPolicy.AUTO
        private var startedRtspUrl: RtspUrl? = null
        private var startedOnlyVideo: Boolean = true

        // Adaptive bitrate (AIMD) evaluator. Runs only in CLIENT mode while streaming AND when
        // AppSettings.LOW_LATENCY_MODE is on. Reads congestion signals from whatever RtspClient is
        // current (so it keeps working across reconnect attempts, which swap the client instance)
        // and drives VideoEncoder.setBitrate(). abrCeilingBitrate is the bitrate the stream's encoder was prepared with,
        // 0 while no evaluator runs.
        private var abrJob: Job? = null
        private var abrCurrentTarget: Int = 0
        private var abrCeilingBitrate: Int = 0

        // Compile-time kill switch. false == "stop on the first transport failure"; it does NOT
        // restore the old one-shot UDP->TCP fallback (that code is gone). All hardening - closeNow,
        // bounded timeouts, session locks - works regardless of this flag.
        private val AUTO_RECONNECT = true

        private val reconnect = ReconnectController(ReconnectPolicy.DEFAULT, SystemClock::elapsedRealtime)

        // @Volatile: replaced from @MainThread (cancelAbortScope, called by destroyService) and read
        // from RTSP-HT (apply -> AbortTransport).
        @Volatile
        private var abortScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        var reconnectAttempt: Int = 0
        var lastReconnectError: RtspError.ClientError? = null
        private var udpSuspectCount = 0
        private var reachedRecord = false
        private var recordAtMs = 0L
        // Last NetworkMonitor transition of ANY kind, not just LOST / changedNetwork. NetworkMonitor
        // already emits transitions only (it dedups on (state, networkId)), so a VALIDATED->AVAILABLE
        // flip on the same id - an IP-level blip that never produced onLost - also means "the link
        // moved" and must not read as a stable network to isShortSessionOnStableNetwork().
        private var lastNetworkEventAtMs = 0L
        private var lastUdpStrikeAtMs = 0L          // for retractUdpSuspicion, see onNetwork()
        private var attemptStartedAtMs = 0L

        fun cancelAbortScope() {
            abortScope.cancel()
            abortScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }

        suspend fun startClient(rtspUrl: RtspUrl, onlyVideo: Boolean) {
            if (service.isLocalNetworkPermissionGranted().not()) {
                stop()
                currentError = RtspError.LocalNetworkPermissionRequired()
                status = RtspClientStatus.ERROR
                return
            }
            currentError = null
            startedRtspUrl = rtspUrl
            startedOnlyVideo = onlyVideo
            effectiveProtocol = mediaTransport(rtspUrl.tlsEnabled, rtspSettings.data.value.clientProtocol)
            udpSuspectCount = 0
            reconnectAttempt = 0
            lastReconnectError = null
            reachedRecord = false
            recordAtMs = 0L
            lastNetworkEventAtMs = 0L
            lastUdpStrikeAtMs = 0L
            apply(reconnect.reduce(ReconnectInput.Stop))
            // Seed the reducer: `events` is a SharedFlow without replay, so a stream started while
            // already offline would otherwise never enter the 15 s blind cadence.
            apply(reconnect.reduce(ReconnectInput.Network(networkMonitor.current.value, changedNetwork = false)))
            client = RtspClient(
                appVersion, ++generation, rtspUrl, effectiveProtocol, onlyVideo,
                timeouts = RtspClient.Timeouts.INITIAL
            ) {
                XLog.d(getLog("RtspClient.sendEvent", it.toString()))
                sendEvent(it)
            }
            startAbrEvaluator()
        }

        // Periodic AIMD evaluator. Deliberately reads `client` fresh each tick instead of capturing a
        // reference, so a reconnect attempt (which replaces `client`) is picked up transparently. The
        // encoder is shared across attempts (projectionState.active.videoEncoder), so setBitrate keeps working.
        private fun startAbrEvaluator() {
            abrJob?.cancel()
            abrJob = null
            // Set again below only when the evaluator runs: a reconnect holds the floor and re-primes while a ceiling is set.
            abrCeilingBitrate = 0
            abrCurrentTarget = 0

            if (!appSettings.data.value.lowLatencyMode) {
                XLog.i(getLog("ABR", "Disabled (LOW_LATENCY_MODE off); using fixed bitrate"))
                return
            }

            // Already clamped to the encoder's range by streamGeometry.
            val streamBitrate = projectionState.active?.stream?.bitRate
            if (streamBitrate == null || streamBitrate <= 0) {
                XLog.w(getLog("ABR", "Invalid ceiling bitrate=$streamBitrate; ABR not started"))
                return
            }
            val limits = AbrController.limitsFor(streamBitrate)
            val floor = limits.floorBitrate

            abrCeilingBitrate = limits.ceilingBitrate
            abrCurrentTarget = limits.targetBitrate
            XLog.i(getLog("ABR", "Started. ceiling=${limits.ceilingBitrate} floor=$floor initialTarget=${limits.targetBitrate}"))

            abrJob = coroutineScope.launch {
                var lastChangeAt = SystemClock.elapsedRealtime()
                // Prime the drop-delta baseline so the first evaluation is not skewed by pre-stream state.
                client?.congestionSnapshot()
                while (isActive) {
                    delay(1500.milliseconds)
                    val currentClient = client ?: continue
                    val snapshot = currentClient.congestionSnapshot()
                    if (!snapshot.isStreaming) continue

                    val now = SystemClock.elapsedRealtime()
                    val decision = AbrController.nextBitrate(
                        AbrController.Input(
                            currentTargetBitrate = abrCurrentTarget,
                            ceilingBitrate = abrCeilingBitrate,
                            floorBitrate = floor,
                            queueFillFraction = snapshot.queueFillFraction,
                            dropsSinceLast = snapshot.dropsDelta,
                            measuredThroughputBps = snapshot.throughputBps,
                            msSinceLastChange = now - lastChangeAt
                        )
                    )
                    if (decision.changed) {
                        XLog.i(
                            getLog(
                                "ABR",
                                "$abrCurrentTarget -> ${decision.targetBitrate} bps (${decision.reason}) " +
                                    "queueFill=${"%.2f".format(snapshot.queueFillFraction)} drops=${snapshot.dropsDelta} throughput=${snapshot.throughputBps}"
                            )
                        )
                        abrCurrentTarget = decision.targetBitrate
                        lastChangeAt = now
                        projectionState.active?.stream?.videoEncoder?.setBitrate(abrCurrentTarget)
                    }
                }
            }
        }

        suspend fun connect() {
            if (service.isLocalNetworkPermissionGranted().not()) {
                stop()
                currentError = RtspError.LocalNetworkPermissionRequired()
                status = RtspClientStatus.ERROR
                return
            }
            currentError = null
            status = RtspClientStatus.STARTING
            // The OnStreaming marker prints elapsed = now - attemptStartedAtMs. Without this the
            // initial connect would print the time since boot, and that marker is the evidence
            // channel the device scenarios grep.
            attemptStartedAtMs = SystemClock.elapsedRealtime()
            client?.connect()
        }

        suspend fun stop() {
            handler.removeMessages(RtspEvent.Priority.RECONNECT_TIMER)
            handler.removeMessages(RtspEvent.Priority.RECONNECT_ABORT)
            apply(reconnect.reduce(ReconnectInput.Stop))
            abrJob?.cancel()
            abrJob = null
            abrCeilingBitrate = 0
            abrCurrentTarget = 0
            if (client != null) {
                generation++
                client?.stop(graceful = true)      // bounded TEARDOWN, off the handler thread
                client = null
            }
            // Mirrors WebRtcStreamingService.stopStream, which resets its twin fields: without this a
            // clean stop leaves the last episode's number in RtspState.reconnectAttempt (toString()
            // prints rc=<n> on an idle state) and a stale error in reconnectError. Invisible in the UI
            // today (the string is rendered only in RECONNECTING), but the next episode would open on
            // top of the previous one's numbers for as long as it takes rule 2 to overwrite them.
            //
            // ORDERING RULE for every caller: this runs inside stopStream(), so anything that needs
            // the finished episode's numbers - canonically apply()'s GiveUp arm, which reports
            // lastReconnectError as the terminal error - must read them into a local BEFORE calling
            // stopStream(). A read placed after it always sees 0/null.
            reconnectAttempt = 0
            lastReconnectError = null
            status = RtspClientStatus.IDLE
        }

        /**
         * Emergency, **transport-only** teardown for `destroyService()`'s dropped-`Destroy` path, which
         * runs on the MAIN thread while RTSP-HT may still be alive (a timed-out `destroyJob.join()` is
         * the evidence that it is). It deliberately does NOT call [stop]: that drives the reducer
         * (`apply(reduce(Stop))`) and writes `status`, `generation`, `reconnectAttempt` and
         * `ReconnectController`'s non-volatile `state`/`attemptCount`, whose KDoc states the opposite
         * invariant - "confined to the owning module HandlerThread ... must never be read from another
         * thread". WebRTC's twin path has always called only `publisher?.stop()`; this is the same shape.
         *
         * Everything touched here is thread-safe on its own: [client] is `@Volatile` and
         * `RtspClient.stop()` is `@AnyThread` and non-blocking (it closes the FD and hands the join to a
         * companion scope). `abrJob` needs no cancel - it is a child of `supervisorJob`, which
         * `destroyService()` cancels before it gets here - and the handler is purged by
         * `removeCallbacksAndMessages(null)` immediately after, so queued reconnect messages need no
         * explicit removal either. Nothing below can park the main thread.
         */
        @AnyThread
        fun abortTransportNow() {
            val old = client
            client = null
            old?.stop(graceful = false)
        }

        fun beginVideoReconfigure() {
            client?.beginVideoReconfigure()
        }

        /** The encoder runs at the stream's new full bitrate: a running evaluator starts over at that ceiling. */
        fun onVideoEncoderPrepared() {
            if (abrJob != null) startAbrEvaluator()
        }

        suspend fun onEvent(event: InternalEvent.RtspClient) {
            if (event.generation != generation) {
                XLog.d(getLog("RtspClient:${event::class.simpleName}", "Stale generation=${event.generation}. Ignoring."))
                return
            }

            when (event) {
                is InternalEvent.RtspClient.OnConnectionSuccess -> {
                    currentError = null
                    reachedRecord = true
                    recordAtMs = SystemClock.elapsedRealtime()
                    XLog.i(getLog("RtspClient.OnConnectionSuccess", "RECONNECT[RTSP] handshake ok generation=${event.generation}"))
                }

                is InternalEvent.RtspClient.OnStreaming -> {
                    val wasReconnecting = status == RtspClientStatus.RECONNECTING
                    status = RtspClientStatus.ACTIVE
                    // Deliberately NOT udpSuspectCount = 0 here, against the spec's ORIGINAL
                    // "OnStreaming -> status = ACTIVE; udpSuspectCount = 0" (the spec now carries this
                    // shape and the reasoning, at its own OnStreaming bullet): OnStreaming arrives a few
                    // ms after the handshake, at the top of the sending loop, so every reconnect that
                    // gets that far would clear the strike and the two-strike rules could never
                    // accumulate ACROSS sessions - a UDP blackhole would loop on ~10 s sessions
                    // forever, exactly the regression rule 3 exists to prevent. The counter is a
                    // per-stream tally: reset in startClient (a new stream) and in switchToTcp.

                    // CLIENT mode never asked for this before: H265Packet injects VPS/SPS/PPS only on
                    // an IDR, so without it the viewer's picture returns only at the next IDR (up to
                    // 2 s at KEY_I_FRAME_INTERVAL = 2).
                    // Captured for the marker below instead of a hard-coded "true": with no encoder
                    // (session already gone) nothing was asked for a keyframe, and a marker that lies
                    // makes the device runs worthless. true == the request reached VideoEncoder, which
                    // still drops it when the codec is not RUNNING - that case logs its own line.
                    val keyframeRequested = projectionState.active?.stream?.videoEncoder
                        ?.let { it.requestKeyFrame(); true } ?: false
                    if (wasReconnecting && abrCeilingBitrate > 0) {
                        // Re-prime AIMD: congestion before the failure pushed the target to the floor,
                        // and the drop baseline is stale after a fresh client instance.
                        abrCurrentTarget = maxOf(AbrController.floorFor(abrCeilingBitrate), abrCeilingBitrate / 2)
                        projectionState.active?.stream?.videoEncoder?.setBitrate(abrCurrentTarget)
                        client?.congestionSnapshot()
                    }
                    apply(reconnect.reduce(ReconnectInput.Connected))
                    XLog.i(
                        getLog(
                            "RtspClient.OnStreaming",
                            "RECONNECT[RTSP] attempt=$reconnectAttempt ok " +
                                    "elapsed=${SystemClock.elapsedRealtime() - attemptStartedAtMs}ms keyframeRequested=$keyframeRequested"
                        )
                    )
                }

                is InternalEvent.RtspClient.OnDisconnect -> handleTransportFailure(null)

                is InternalEvent.RtspClient.OnError -> handleTransportFailure(event.error)

                is InternalEvent.RtspClient.OnBitrate -> Unit //TODO Skip for now
            }
        }

        private suspend fun handleTransportFailure(error: RtspError.ClientError?) {
            if (!AUTO_RECONNECT) {
                stopStream(stopServer = true, stopReason = if (error == null) "RtspClientDisconnect" else "RtspClientError")
                status = if (error == null) RtspClientStatus.IDLE else RtspClientStatus.ERROR
                currentError = error
                return
            }
            val failureClass = RtspFailureClassifier.classify(error)
            if (effectiveProtocol == RtspSettings.Values.ProtocolPolicy.UDP) {
                if (RtspFailureClassifier.isSetupTransportError(error) ||
                    RtspFailureClassifier.isUdpSetupRejected(error)
                ) {
                    // Rule 1: the server refused the UDP transport we asked for - an unusable
                    // Transport header, or an error status such as the 461 Unsupported Transport this
                    // deployment answers. A retry re-sends the same header, so switch at once.
                    switchToTcp("setup")
                } else {
                    // Rules 2 and 3 share one counter, so each predicate is read exactly once and one
                    // failure is ONE strike even when both signals fire (the canonical blackhole
                    // trips both). advanceUdpSuspicion picks the why= from the signal that was true.
                    val suspicion = RtspFailureClassifier.advanceUdpSuspicion(
                        count = udpSuspectCount,
                        udpMedia = RtspFailureClassifier.isUdpMediaFailure(error, reachedRecord),
                        shortSession = isShortSessionOnStableNetwork()
                    )
                    if (suspicion.count > udpSuspectCount) lastUdpStrikeAtMs = SystemClock.elapsedRealtime()
                    udpSuspectCount = suspicion.count
                    suspicion.why?.let { switchToTcp(it) }
                }
            }
            lastReconnectError = error
            XLog.i(
                getLog(
                    "handleTransportFailure",
                    "RECONNECT[RTSP] attempt=$reconnectAttempt failed class=$failureClass reason=\"${error?.message ?: "disconnect"}\""
                )
            )
            apply(reconnect.reduce(ReconnectInput.TransportFailed(failureClass, error?.message ?: "disconnect")))
        }

        /** Sticky for the rest of the session (product decision 3: no periodic UDP re-probing). */
        private fun switchToTcp(why: String) {
            effectiveProtocol = RtspSettings.Values.ProtocolPolicy.TCP
            udpSuspectCount = 0
            XLog.i(getLog("switchToTcp", "RECONNECT[RTSP] udp_to_tcp why=$why"))
        }

        /**
         * Third UDP-suspicion rule, independent of the server's error text: a session dying inside
         * `udpSuspectWindowMs` after RECORD while NetworkMonitor reported nothing is the signature of
         * a UDP blackhole, even when the control channel closes with EOF instead of answering
         * GET_PARAMETER with 454. Without it a UDP-blocking link would loop forever on short
         * sessions - a regression against today's one-shot fallback. The arithmetic lives in the
         * JVM-tested [RtspFailureClassifier.isShortSessionOnStableNetwork]; this reads the clock.
         */
        private fun isShortSessionOnStableNetwork(): Boolean = RtspFailureClassifier.isShortSessionOnStableNetwork(
            reachedRecord = reachedRecord,
            sessionMs = SystemClock.elapsedRealtime() - recordAtMs,
            networkStableSinceRecord = lastNetworkEventAtMs < recordAtMs,
            window = ReconnectPolicy.DEFAULT.config.udpSuspectWindowMs
        )

        private suspend fun apply(effects: List<ReconnectEffect>) {
            effects.forEach { effect ->
                when (effect) {
                    is ReconnectEffect.AbortTransport -> {
                        generation++                              // the old OnError+OnDisconnect pair goes stale
                        val old = client
                        client = null
                        // Spec rule 10(b): the delayed copy goes FIRST, ahead of anything that can throw
                        // (join cap 3 s + 1 s). If the join below never reports (abort scope cancelled,
                        // exception), the state machine still moves; rule 3 is idempotent, so the second
                        // AbortCompleted is ignored. Posting it after stop() would mean a throwing stop()
                        // leaves NEITHER copy queued - Reconnecting(abortDone = false) with no timer, an
                        // amber bubble until the user stops - and the exception escapes apply() ->
                        // HandleMessageException -> the cached consent Intent is wiped.
                        sendEvent(InternalEvent.ReconnectAbortDone(effect.token), timeout = effect.watchdogDelayMs)
                        runCatching { old?.stop(graceful = false) }
                            .onFailure { XLog.w(getLog("apply", "RECONNECT[RTSP] abort stop failed: ${it.message}"), it) }
                        abortScope.launch {
                            val startedAtMs = SystemClock.elapsedRealtime()
                            val joined = old?.awaitClosed() ?: true
                            XLog.i(
                                getLog(
                                    "apply",
                                    "RECONNECT[RTSP] abort token=${effect.token} " +
                                            "done=${SystemClock.elapsedRealtime() - startedAtMs}ms joined=$joined"
                                )
                            )
                            sendEvent(InternalEvent.ReconnectAbortDone(effect.token))
                        }
                    }

                    is ReconnectEffect.Schedule -> {
                        XLog.i(getLog("apply", "RECONNECT[RTSP] schedule token=${effect.token} delay=${effect.delayMs}ms"))
                        sendEvent(InternalEvent.ReconnectAttempt(effect.token), timeout = effect.delayMs)
                    }

                    // NEVER RECONNECT_ABORT: a queued ReconnectAbortDone must survive this.
                    ReconnectEffect.CancelScheduled -> handler.removeMessages(RtspEvent.Priority.RECONNECT_TIMER)

                    is ReconnectEffect.StartAttempt -> startReconnectAttempt(effect.token, effect.attempt)

                    is ReconnectEffect.StateChanged -> when (val state = effect.state) {
                        is ReconnectState.Reconnecting -> {
                            status = RtspClientStatus.RECONNECTING
                            currentError = null
                            reconnectAttempt = state.attempt
                            reachedRecord = false
                            // Product decision 5 (battery): hold the encoder at the ABR floor while
                            // reconnecting. The ABR evaluator skips ticks when client == null, so the
                            // floor cannot creep back up during the outage. Guarded on ceiling > 0
                            // because ABR is off (ceiling 0) when LOW_LATENCY_MODE is disabled.
                            if (abrCeilingBitrate > 0) {
                                val floorBitrate = AbrController.floorFor(abrCeilingBitrate)
                                abrCurrentTarget = floorBitrate
                                projectionState.active?.stream?.videoEncoder?.setBitrate(floorBitrate)
                            }
                            XLog.i(
                                getLog(
                                    "apply",
                                    "RECONNECT[RTSP] state=RECONNECTING attempt=${state.attempt} class=${state.failureClass} " +
                                            "reason=\"${state.reason}\" net=${networkMonitor.current.value.state}"
                                )
                            )
                            service.setReconnecting(true, sessionActive = projectionState.active != null)
                        }

                        is ReconnectState.Connected, ReconnectState.Idle ->
                            service.setReconnecting(false, sessionActive = projectionState.active != null)
                    }

                    is ReconnectEffect.GiveUp -> {
                        XLog.w(getLog("apply", "RECONNECT[RTSP] stop reason=\"${effect.reason}\""))
                        // BEFORE stopStream, which runs clientController.stop() and clears this field
                        // (see stop()'s idle-hygiene reset). Read after the teardown it is ALWAYS null,
                        // and what that costs is the episode's SPECIFIC reason, not the fact of the
                        // give-up. Where a ClientError does and does not land:
                        //  - ClientMode ERROR status line (ClientMode.kt:34-39): the one surface that
                        //    RENDERS it, and the one this capture keeps specific instead of falling back
                        //    to the generic rtsp_connection_error text;
                        //  - ErrorCard: never (RtspMainScreenUI.kt:134-139 admits only UnknownError, the
                        //    two permission errors and the startup-policy ones);
                        //  - error notification: never (the takeUnless in processEvent's finally drops
                        //    every ClientError);
                        //  - the start gates isBusy/errorBlocks (buildViewState) and blockedByError
                        //    (the StartStream arm) EXCLUDE it, so Start stays live after a give-up;
                        //  - RtspStreamState: excluded there too since 2026-09-20
                        //    (RtspStreamingModule.mapStreamState), so the floating button's auto-start
                        //    route reads IDLE here instead of ERROR and can actually restart the stream;
                        //  - RtspMainScreenUI's LaunchedEffect(state.error) still fires and scrolls the
                        //    grid to item 0 - harmless, there is no ErrorCard at item 0 to scroll to.
                        // Same ordering as WebRTC's twin arm.
                        val episodeError = lastReconnectError
                        stopStream(stopServer = true, stopReason = "RtspClientPermanent")
                        status = RtspClientStatus.ERROR
                        // ?: currentError - the GiveUp producer may just have set a more specific error
                        // (startReconnectAttempt's LocalNetworkPermissionRequired); overwriting it
                        // unconditionally would drop the better one.
                        // The third member is DEFENSIVE TOTALITY, not a reachable path. GiveUp exists only
                        // for ReconnectInput.TransportFailed(PERMANENT) (ReconnectController.kt:54-58).
                        // RtspFailureClassifier.classify returns PERMANENT only for CleartextAuthRefused,
                        // which arrives as lastReconnectError (member 1). The other PERMANENT inputs this
                        // module raises are startReconnectAttempt's guards: "localNetworkPermission" sets
                        // currentError first (member 2 wins), and "noUrl" is itself unreachable -
                        // startedRtspUrl is assigned in startClient and never cleared, and an episode can
                        // only exist after startClient. The member stays because status = ERROR with a null
                        // error would render the generic text, and because WebRTC's twin is the same
                        // ConnectionFailed(effect.reason) shape.
                        currentError = episodeError ?: currentError ?: RtspError.ClientError.Failed(effect.reason)
                    }
                }
            }
        }

        suspend fun onTimer(token: Long) = apply(reconnect.reduce(ReconnectInput.TimerFired(token)))

        suspend fun onAbortDone(token: Long) = apply(reconnect.reduce(ReconnectInput.AbortCompleted(token)))

        suspend fun onNetwork(event: InternalEvent.NetworkStateChanged) {
            val nowMs = SystemClock.elapsedRealtime()
            // EVERY transition marks the link as having moved, not only LOST / changedNetwork: the
            // VALIDATED->AVAILABLE hint below is an IP-level change that onLost never reports, and
            // treating it as a stable network is what let a Wi-Fi flap earn shortSession strikes.
            lastNetworkEventAtMs = nowMs
            // ... and a strike taken in the last 2 s is withdrawn: the ConnectivityManager callback can
            // land AFTER the socket error it caused, so the strike was counted while the guard still
            // read "stable". A UDP blackhole emits no transition at all, so neither line can weaken
            // rules 2 and 3 - both only ever SUPPRESS a false strike.
            udpSuspectCount = RtspFailureClassifier.retractUdpSuspicion(
                count = udpSuspectCount,
                msSinceStrike = nowMs - lastUdpStrikeAtMs,
                retractionWindowMs = ReconnectPolicy.DEFAULT.config.udpStrikeRetractionMs
            )
            // Pure hint: AVAILABLE on the SAME network id means something moved at IP level without
            // onLost. Probe now (<=5 s detection) instead of waiting for the next keep-alive tick.
            // A repeated VALIDATED on the same id does NOT probe (NetworkMonitor emits transitions
            // only, but the guarantee is held on both sides).
            if (status == RtspClientStatus.ACTIVE &&
                event.snapshot.state == NetworkState.AVAILABLE &&
                event.changedNetwork.not()
            ) {
                client?.probeNow()
            }
            apply(reconnect.reduce(ReconnectInput.Network(event.snapshot, event.changedNetwork)))
        }

        private suspend fun startReconnectAttempt(token: Long, attempt: Int) {
            try {
                val url = startedRtspUrl
                    ?: return apply(reconnect.reduce(ReconnectInput.TransportFailed(FailureClass.PERMANENT, "noUrl")))
                if (projectionState.active?.stream == null) return  // stream stopped meanwhile
                if (service.isLocalNetworkPermissionGranted().not()) {
                    currentError = RtspError.LocalNetworkPermissionRequired()
                    return apply(
                        reconnect.reduce(ReconnectInput.TransportFailed(FailureClass.PERMANENT, "localNetworkPermission"))
                    )
                }
                // No SPS yet (encoder still starting): the reducer reschedules without bumping the
                // attempt counter. lastAudioParams == null after AudioCaptureError is legal and must
                // NOT defer - otherwise a session never resumes after a microphone failure.
                val video = projectionState.lastVideoParams ?: return apply(
                    reconnect.reduce(
                        ReconnectInput.AttemptDeferred(token, ReconnectPolicy.DEFAULT.config.attemptDeferMs)
                    )
                )

                val newClient = RtspClient(
                    appVersion, ++generation, url, effectiveProtocol, startedOnlyVideo,
                    timeouts = RtspClient.Timeouts.RECONNECT
                ) {
                    XLog.d(getLog("RtspClient.sendEvent", it.toString()))
                    sendEvent(it)
                }
                // Before connect(): RtspClient waits only 5 s for video params.
                newClient.setVideoData(video.codec, video.sps, video.pps, video.vps)
                if (!startedOnlyVideo) newClient.setAudioData(projectionState.lastAudioParams)
                client = newClient
                attemptStartedAtMs = SystemClock.elapsedRealtime()
                newClient.connect()
                XLog.i(
                    getLog("startReconnectAttempt", "RECONNECT[RTSP] attempt=$attempt token=$token start protocol=$effectiveProtocol")
                )
            } catch (cause: Throwable) {
                // Must never escape: HandleMessageException would wipe the cached consent Intent.
                XLog.w(getLog("startReconnectAttempt", "RECONNECT[RTSP] attempt=$attempt threw: ${cause.message}"), cause)
                apply(reconnect.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "attemptThrew")))
            }
        }

        fun setVideoParams(video: VideoParams) {
            client?.setVideoData(video.codec, video.sps, video.pps, video.vps)
        }

        fun setAudioParams(audio: AudioParams?) {
            client?.setAudioData(audio)
        }

        fun onFrame(frame: MediaFrame) {
            client?.enqueueFrame(frame) ?: frame.release()
        }
    }

    internal sealed class InternalEvent(priority: Int) : RtspEvent(priority) {
        data class InitState(val clearIntent: Boolean, val mode: RtspSettings.Values.Mode, val pendingStartAttemptId: String? = null) : InternalEvent(Priority.DESTROY_IGNORE)
        data class OnVideoCodecChange(val name: String?) : InternalEvent(Priority.DESTROY_IGNORE)
        data class OnAudioCodecChange(val name: String?) : InternalEvent(Priority.DESTROY_IGNORE)
        data class ModeChanged(val mode: RtspSettings.Values.Mode) : InternalEvent(Priority.RECOVER_IGNORE)
        data class StartStream(val permissionEducationShown: Boolean, val clearStartupPolicyError: Boolean = false) : InternalEvent(Priority.RECOVER_IGNORE)
        data object RetryBindings : InternalEvent(Priority.RECOVER_IGNORE)
        data class AudioCaptureError(val cause: Throwable) : InternalEvent(Priority.RECOVER_IGNORE)

        data class OnAudioParamsChange(
            val micEnabled: Boolean, val micMute: Boolean, val deviceMute: Boolean, val micVolume: Float, val deviceVolume: Float
        ) : InternalEvent(Priority.DESTROY_IGNORE)

        // Recording events are purged by Destroy only: a RecoverError must not drop them (RecordingController would
        // stay Starting, or a capture nobody needs any more would stay up).
        data class StartRecording(val reason: String) : InternalEvent(Priority.DESTROY_IGNORE)
        data class StopRecording(val reason: String) : InternalEvent(Priority.DESTROY_IGNORE)

        // The recording ended on its own: RecordingSession's onEnded, its renderer output failed, or its next file could
        // not be opened. [attachment] tells a stale event from the current recording's.
        class RecordingEnded internal constructor(internal val attachment: Any, val error: RecordingError) : InternalEvent(Priority.DESTROY_IGNORE) {
            override fun toString(): String = "RecordingEnded(error=$error)"
        }

        // The capture itself is gone (the MediaProjection stopped): ends the stream and the recording.
        data class CaptureLost(val reason: String) : InternalEvent(Priority.DESTROY_IGNORE)

        data class ConfigurationChange(val newConfig: Configuration) : InternalEvent(Priority.RECOVER_IGNORE) {
            override fun toString(): String = "ConfigurationChange"
        }

        data class CapturedContentResize(val width: Int, val height: Int) : InternalEvent(Priority.RECOVER_IGNORE)

        // The USB grabber's twin of RtspEvent.StartProjection: UsbGrabberSource.open() finished for this attempt.
        data class UsbGrabberOpened(
            val startAttemptId: String, val grabber: UsbGrabberSource, val result: Result<UsbGrabberFormat>, val microphoneAllowed: Boolean
        ) : InternalEvent(Priority.START_PROJECTION)

        // Not purged by a RecoverError, which keeps a recording's capture: a lost grabber must still end it.
        data class UsbGrabberLost(val grabber: UsbGrabberSource, val error: UsbGrabberError) : InternalEvent(Priority.DESTROY_IGNORE)

        // stopReason is the raw reason the session ends with (StopCauses classifies it for the server report). An error
        // that loses the capture is not purged by a RecoverError, for the same reason as UsbGrabberLost.
        data class Error(val error: RtspError, val stopReason: String = "InternalError") : InternalEvent(
            if (CaptureLifetime.scopeOf(stopReason) == StopScope.CAPTURE) Priority.DESTROY_IGNORE else Priority.RECOVER_IGNORE
        )
        data class Destroy(val destroyJob: CompletableJob) : InternalEvent(Priority.DESTROY_IGNORE)

        data class ReconnectAttempt(val token: Long) : InternalEvent(Priority.RECONNECT_TIMER)
        data class ReconnectAbortDone(val token: Long) : InternalEvent(Priority.RECONNECT_ABORT)
        data class NetworkStateChanged(val snapshot: NetworkSnapshot, val changedNetwork: Boolean) :
            InternalEvent(Priority.DESTROY_IGNORE)

        sealed class RtspClient(priority: Int) : InternalEvent(priority) {
            abstract val generation: Long

            data class OnConnectionSuccess(override val generation: Long) : RtspClient(Priority.RECOVER_IGNORE)

            // RTP actually flows only after sendingLoop enters STREAMING: OnConnectionSuccess is
            // emitted earlier, before the UDP sockets are even connected.
            data class OnStreaming(override val generation: Long) : RtspClient(Priority.RECOVER_IGNORE)
            data class OnDisconnect(override val generation: Long) : RtspClient(Priority.DESTROY_IGNORE)
            data class OnBitrate(override val generation: Long, val bitrate: Long) : RtspClient(Priority.DESTROY_IGNORE)
            data class OnError(override val generation: Long, val error: RtspError.ClientError) : RtspClient(Priority.RECOVER_IGNORE)
        }

        sealed class RtspServer(priority: Int) : InternalEvent(priority) {
            abstract val generation: Long

            data class DiscoverAddress(override val generation: Long = -1L, val reason: String, val attempt: Int = 0) :
                RtspServer(Priority.RESTART_IGNORE)

            data class OnBindFailures(override val generation: Long, val failures: Map<String, RtspBindError>) :
                RtspServer(Priority.RECOVER_IGNORE)

            data class OnError(override val generation: Long, val error: RtspError) : RtspServer(Priority.RECOVER_IGNORE)
            data class OnStart(override val generation: Long, val endpoints: List<RtspServerEndpoint>) : RtspServer(Priority.RECOVER_IGNORE)
            data class OnStop(override val generation: Long) : RtspServer(Priority.DESTROY_IGNORE)
            data class OnClientStats(override val generation: Long) : RtspServer(Priority.DESTROY_IGNORE)
            data object OnvifDiscoveryChanged : RtspServer(Priority.RECOVER_IGNORE) {
                override val generation: Long = -1L
            }
        }

        data class OnVideoFps(val fps: Int) : InternalEvent(Priority.DESTROY_IGNORE)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    private val componentCallback = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) = sendEvent(InternalEvent.ConfigurationChange(newConfig))
        override fun onLowMemory() = Unit
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            XLog.i(this@RtspStreamingService.getLog("MediaProjection.Callback", "onStop (handled by coordinator)"))
        }

        // TODO https://android-developers.googleblog.com/2024/03/enhanced-screen-sharing-capabilities-in-android-14.html
        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            XLog.d(this@RtspStreamingService.getLog("MediaProjection.Callback", "onCapturedContentVisibilityChanged: $isVisible"))
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            XLog.d(this@RtspStreamingService.getLog("MediaProjection.Callback", "onCapturedContentResize: width: $width, height: $height"))
            sendEvent(InternalEvent.CapturedContentResize(width, height))
        }
    }

    init {
        XLog.d(getLog("init"))
    }

    @MainThread
    override fun start() {
        super.start()
        XLog.d(getLog("start"))

        mutableRtspStateFlow.value = buildViewState()

        fun <T> Flow<T>.listenForChange(scope: CoroutineScope, drop: Int = 0, action: suspend (T) -> Unit) =
            distinctUntilChanged().drop(drop).onEach { action(it) }.launchIn(scope)

        service.startListening(
            supervisorJob,
            // A grabber's picture does not come from the screen, so the screen going off is no reason to stop it.
            onScreenOff = { if (rtspSettings.data.value.stopOnSleep && usbGrabber == null) sendEvent(RtspEvent.Intentable.StopStream("ScreenOff")) },
            onConnectionChanged = {
                if (rtspSettings.data.value.mode == RtspSettings.Values.Mode.SERVER)
                    sendEvent(InternalEvent.RtspServer.DiscoverAddress(reason = "ConnectionChanged"), timeout = 150)
            }
        )

        // Replaces the default-network callback removed from extensions.kt in Task 8. startListening()
        // stays: it still serves ACTION_SCREEN_OFF and the WIFI_AP_STATE_CHANGED broadcast.
        networkMonitor.events
            .onEach { sendEvent(InternalEvent.NetworkStateChanged(it.snapshot, it.changedNetwork)) }
            .launchIn(coroutineScope)
        networkMonitor.start()

        val effectiveEncoders = combine(rtspSettings.data, appSettings.data) { rtsp, app -> rtsp.effective(app.debugOptionsEnabled) }

        effectiveEncoders.map { it.requestedVideoEncoder() }.listenForChange(coroutineScope) {
            sendEvent(InternalEvent.OnVideoCodecChange(it))
        }

        effectiveEncoders.map { it.requestedAudioEncoder() }.listenForChange(coroutineScope) {
            sendEvent(InternalEvent.OnAudioCodecChange(it))
        }

        rtspSettings.data.map { InternalEvent.OnAudioParamsChange(it.enableMic, it.muteMic, it.muteDeviceAudio, it.volumeMic, it.volumeDeviceAudio) }
            .listenForChange(coroutineScope) { sendEvent(it) }

        rtspSettings.data.map { it.mode }.listenForChange(coroutineScope, 1) { mode ->
            if (!settingsLoaded) {
                settingsLoaded = true
                sendEvent(InternalEvent.InitState(clearIntent = true, mode = mode))
                if (mode == RtspSettings.Values.Mode.SERVER) {
                    sendEvent(InternalEvent.RtspServer.DiscoverAddress(reason = "InitState"))
                }
            } else {
                sendEvent(InternalEvent.ModeChanged(mode))
            }
        }

        rtspSettings.data.map {
            ServerBindConfig(
                interfaceFilter = it.interfaceFilter,
                addressFilter = it.addressFilter,
                enableIPv4 = it.enableIPv4,
                enableIPv6 = it.enableIPv6,
                serverPort = it.serverPort,
                serverPath = it.serverPath,
                serverProtocol = it.serverProtocol
            )
        }.listenForChange(coroutineScope, 1) { config ->
            XLog.i(getLog("SettingsChanged", config.toString()))
            sendEvent(InternalEvent.RtspServer.DiscoverAddress(reason = "SettingsChanged"), timeout = 200)
        }

        rtspSettings.data.map { it.onvifDiscoveryEnabled }.listenForChange(coroutineScope, 1) {
            sendEvent(InternalEvent.RtspServer.OnvifDiscoveryChanged)
        }

        coroutineScope.launch {
            delay(250.milliseconds)
            if (settingsLoaded) return@launch

            settingsLoaded = true
            val mode = rtspSettings.data.value.mode
            sendEvent(InternalEvent.InitState(clearIntent = true, mode = mode))
            if (mode == RtspSettings.Values.Mode.SERVER) {
                sendEvent(InternalEvent.RtspServer.DiscoverAddress(reason = "InitStateFallback"))
            }
        }
    }

    @MainThread
    suspend fun destroyService() {
        XLog.d(getLog("destroyService"))

        supervisorJob.cancel()

        val destroyJob = Job()
        sendEvent(InternalEvent.Destroy(destroyJob))
        val destroyed = withTimeoutOrNull(3000.milliseconds) { destroyJob.join() } != null
        if (!destroyed) XLog.w(getLog("destroyService", "Timeout"))

        clientController?.cancelAbortScope()
        networkMonitor.stop()
        // Phase 1 carry-over (b). stopStream is the only other release site, and if the join above
        // times out the two statements below drop the queued Destroy - stopStream never runs.
        // StreamSessionLocks unlocks only when the last holder is gone (setReferenceCounted(false) on
        // the Wi-Fi lock), so without this the partial wake lock RdestStream:session and the Wi-Fi
        // lock would stay held for the rest of the process lifetime. release() is @Synchronized and a
        // no-op for a non-holder, so having it on both paths is safe.
        sessionLocks.release(this@RtspStreamingService)

        // Same dropped-Destroy path, for the transport this time. stopStream is the only other site that
        // stops the client and the server, so without this the RtspClient's TLS socket, its four UDP
        // sockets, the ktor selector and keepAliveLoop (a probe every 5 s) outlive the HandlerThread that
        // quit() kills below - for the rest of the process lifetime. projectionState.active is
        // deliberately NOT stopped here: its MediaCodec encoders are RTSP-HT-confined and a concurrent
        // stop() from the main thread can abort natively, while projectionCoordinator.stop() already kills
        // the frame source (MediaProjection), so nothing is captured or streamed once this block has run.
        // A USB grabber session has no MediaProjection, so its device is closed here explicitly instead.
        //
        // Split in two (Phase 4, third revision) because this whole block runs on the MAIN thread while
        // RTSP-HT may still be alive - the timed-out join above is the evidence that it is:
        //  (a) the client transport goes inline through abortTransportNow(), which is @AnyThread, touches
        //      only the @Volatile client and the @AnyThread non-blocking RtspClient.stop(), and - unlike
        //      clientController.stop() - never drives the reducer or writes controller state from here;
        //  (b) everything that can BLOCK goes to Dispatchers.IO behind a bounded wait. RtspServer.stop()
        //      joins its acceptor/session coroutines (two runBlocking inside) and OnvifServer.close()
        //      closes a multicast socket; ProjectionCoordinator.stop() is @Synchronized with the
        //      projection callbacks. Uncancellable work of that kind on the main thread in
        //      Service.onDestroy is an ANR. The job survives an expired wait (cancellation is
        //      cooperative and those calls do not suspend), so the sockets still get closed - we just
        //      stop waiting. The scope is standalone on purpose: stopModule wraps destroyService in
        //      withContext(NonCancellable), but supervisorJob is already cancelled above, so anything
        //      hung on THIS service's scope would never run.
        if (!destroyed) {
            runCatching { clientController?.abortTransportNow() }
                .onFailure { XLog.w(getLog("destroyService", "client abort failed: ${it.message}"), it) }

            // SERVER mode is hidden in this fork, so this is normally false and the server branch below
            // is skipped entirely. rtspSettings.data is a StateFlow - a thread-safe read, unlike the
            // RTSP-HT-confined initializedMode. Honest residual: when it IS true, that stop() still
            // touches RtspServerController's RTSP-HT-confined fields from another thread, exactly as the
            // previous main-thread version did. Gating it on the mode is what keeps that off every CLIENT
            // teardown, and the alternative - leaving the listening socket and the ONVIF multicast socket
            // open for the rest of the process - is worse. A SERVER-mode fix needs its own pass.
            val stopServerToo = serverController != null &&
                    rtspSettings.data.value.mode == RtspSettings.Values.Mode.SERVER
            val teardownScope = CoroutineScope(
                SupervisorJob() + Dispatchers.IO +
                        CoroutineExceptionHandler { _, e ->
                            XLog.w(getLog("destroyService", "Swallowed emergency teardown failure: $e"), e)
                        }
            )
            val teardownJob = teardownScope.launch {
                if (stopServerToo) {
                    runCatching { serverController?.stop(stopServer = true) }
                        .onFailure { XLog.w(getLog("destroyService", "server stop failed: ${it.message}"), it) }
                }
                runCatching { projectionCoordinator.stop() }
                    .onFailure { XLog.w(getLog("destroyService", "projection stop failed: ${it.message}"), it) }
                // Any thread, idempotent and non-blocking (it only posts the release to the main thread, which
                // this suspended wait leaves free); kept here with the rest of the emergency teardown.
                runCatching { usbGrabber?.close() }
                    .onFailure { XLog.w(getLog("destroyService", "grabber close failed: ${it.message}"), it) }
                // The recording's file must still be closed. stop() stops the encoders and hands the file to the writer
                // without waiting for storage, and is idempotent; the renderer may still draw into its input until RTSP-HT
                // dies, which only fails that output.
                runCatching { recordingSession?.stop(RecordingError.CAPTURE_LOST) }
                    .onFailure { XLog.w(getLog("destroyService", "recording stop failed: ${it.message}"), it) }
                // A recording start the dropped Destroy never ended (RecordingController is app-wide).
                runCatching { recordingController.abortStarting(RecordingError.CAPTURE_LOST) }
            }
            // 1500 ms on top of the 3000 ms join above: Service.onDestroy has a ~10 s platform budget,
            // and this is a suspend wait on the main dispatcher, not a blocked main thread.
            val teardownDone = withTimeoutOrNull(1500.milliseconds) { teardownJob.join() } != null
            if (!teardownDone) XLog.w(getLog("destroyService", "Emergency teardown still running; continuing"))
        }

        handler.removeCallbacksAndMessages(null)

        // A dropped Destroy never reached stopStream's stopForeground.
        service.stopForeground()
        service.stopSelfWhenReleased()

        quit() // Only after everything else is destroyed
    }

    private var destroyPending: Boolean = false

    @AnyThread
    @Synchronized
    internal fun sendEvent(event: RtspEvent, timeout: Long = 0) {
        if (destroyPending) {
            when (event) {
                is InternalEvent.StartStream,
                is RtspEvent.CastPermissionsDenied,
                is RtspEvent.StartProjection -> sessionAnalyticsTracker.onStartAborted()

                // markStarting() came first: never leave RecordingController in Starting.
                is InternalEvent.StartRecording -> recordingController.abortStarting(RecordingError.CAPTURE_LOST)
            }
            XLog.w(getLog("sendEvent", "Pending destroy: Ignoring event => $event"))
            return
        }
        if (event is InternalEvent.Destroy) destroyPending = true

        if (timeout > 0) XLog.d(getLog("sendEvent", "New event [Timeout: $timeout] => $event"))
        else XLog.v(getLog("sendEvent", "New event => $event"))

        if (event is InternalEvent.RtspServer.DiscoverAddress) {
            handler.removeMessages(RtspEvent.Priority.RESTART_IGNORE)
        }
        if (event is RtspEvent.Intentable.RecoverError) {
            handler.removeMessages(RtspEvent.Priority.RESTART_IGNORE)
            handler.removeMessages(RtspEvent.Priority.RECOVER_IGNORE)
            handler.removeMessages(RtspEvent.Priority.START_PROJECTION)
            handler.removeMessages(RtspEvent.Priority.RECONNECT_TIMER)
            handler.removeMessages(RtspEvent.Priority.RECONNECT_ABORT)
        }
        if (event is InternalEvent.Destroy) {
            handler.removeMessages(RtspEvent.Priority.RESTART_IGNORE)
            handler.removeMessages(RtspEvent.Priority.RECOVER_IGNORE)
            handler.removeMessages(RtspEvent.Priority.DESTROY_IGNORE)
            handler.removeMessages(RtspEvent.Priority.START_PROJECTION)
            handler.removeMessages(RtspEvent.Priority.RECONNECT_TIMER)
            handler.removeMessages(RtspEvent.Priority.RECONNECT_ABORT)
        }
        if (event is RtspEvent.StartProjection) {
            if (handler.hasMessages(RtspEvent.Priority.START_PROJECTION)) {
                XLog.i(getLog("sendEvent", "Replacing pending StartProjection"))
            }
            handler.removeMessages(RtspEvent.Priority.START_PROJECTION)
        }

        val wasSent = handler.sendMessageDelayed(handler.obtainMessage(event.priority, event), timeout)
        if (!wasSent) XLog.e(getLog("sendEvent", "Failed to send event: $event"))
    }

    private fun buildViewState(): RtspState {
        val selectedMode = initializedMode ?: rtspSettings.data.value.mode
        val isServerMode = selectedMode == RtspSettings.Values.Mode.SERVER
        val serverActive = serverController?.isActive == true
        val status = if (isServerMode) {
            if (serverActive) RtspClientStatus.ACTIVE else RtspClientStatus.IDLE
        } else {
            clientController?.status ?: RtspClientStatus.IDLE
        }
        val readinessBusy = when (selectedMode) {
            RtspSettings.Values.Mode.SERVER -> serverActive.not()
            RtspSettings.Values.Mode.CLIENT -> {
                val audioEnabled = rtspSettings.data.value.enableMic || rtspSettings.data.value.enableDeviceAudio
                val clientReady = clientController != null
                val videoReady = selectedVideoEncoderInfo != null
                val audioReady = audioEnabled.not() || selectedAudioEncoderInfo != null
                (clientReady && videoReady && audioReady).not()
            }
        }
        val errorBlocks = currentError != null && currentError !is RtspError.ClientError
        val isBusy = destroyPending || !settingsLoaded || initializedMode == null || projectionState.pendingStartAttemptId != null || errorBlocks || readinessBusy

        return RtspState(
            mode = selectedMode,
            clientStatus = status,
            reconnectAttempt = clientController?.reconnectAttempt ?: 0,
            reconnectError = clientController?.lastReconnectError,
            serverBindings = if (isServerMode) serverController?.bindings.orEmpty() else emptyList(),
            isBusy = isBusy,
            waitingCastPermission = projectionState.waitingForPermission,
            startAttemptId = projectionState.pendingStartAttemptId,
            isStreaming = projectionState.active?.stream != null,
            isCapturing = projectionState.active != null,
            startForRecording = projectionState.pendingStartAttemptId != null && projectionState.pendingStartForRecording,
            hasCachedCastPermission = projectionState.cachedIntent != null,
            micCaptureActive = projectionState.active?.stream?.let { it.micCaptureActive && it.audioEncoder != null } == true,
            selectedVideoEncoder = selectedVideoEncoderInfo,
            selectedAudioEncoder = selectedAudioEncoderInfo,
            serverClientStats = serverController?.statsSnapshot.orEmpty(),
            error = currentError
        )
    }

    override fun handleMessage(msg: Message): Boolean = runBlocking(Dispatchers.Unconfined) {
        val event: RtspEvent = msg.obj as RtspEvent
        try {
            processEvent(event)
        } catch (cause: Throwable) {
            XLog.e(this@RtspStreamingService.getLog("handleMessage.catch", cause.toString()), cause)

            sessionAnalyticsTracker.onStartFailedIfPending(StartFailGroup.UNKNOWN)
            // A recording start in flight ends with the module's failure; a running recording is stopped by stopStream.
            recordingController.abortStarting(RecordingError.CAPTURE_LOST)
            projectionState.cachedIntent = null
            projectionState.pendingStartAttemptId = null
            projectionState.pendingStartForRecording = false
            projectionState.foregroundPreflightStartAttemptId = null
            projectionState.waitingForPermission = false
            stopStream(stopServer = true, stopReason = "HandleMessageException")

            currentError = cause as? RtspError ?: RtspError.UnknownError(cause)
            if ((initializedMode ?: rtspSettings.data.value.mode) == RtspSettings.Values.Mode.SERVER) {
                serverController?.isActive = false
            } else {
                clientController?.status = RtspClientStatus.ERROR
            }
        } finally {
            if (event is InternalEvent.Destroy) event.destroyJob.complete()
            sessionAnalyticsTracker.onActiveConsumersChanged(currentActiveConsumersCount())

            mutableRtspStateFlow.value = buildViewState()

            if (previousError != currentError) {
                previousError = currentError
                val notifyError = currentError?.takeUnless {
                    it is RtspError.ClientError ||
                            it is RtspError.NotificationPermissionRequired ||
                            it is RtspError.LocalNetworkPermissionRequired
                }
                notifyError?.let { service.showErrorNotification(it) } ?: service.hideErrorNotification()
            }
        }

        true
    }

    // On RTSP-HT only
    private suspend fun processEvent(event: RtspEvent) {
        when (event) {
            is InternalEvent.InitState -> {
                // The outgoing controller must not post ReconnectAbortDone into the fresh one; the
                // process-global token counter is the second layer of the same protection.
                clientController?.cancelAbortScope()
                serverController = null
                clientController = null
                if (event.mode == RtspSettings.Values.Mode.SERVER) {
                    serverController = RtspServerController()
                } else {
                    clientController = RtspClientController()
                }
                initializedMode = event.mode
                // A capture a recording still holds, and a recording start in flight, outlive the reset: the stream's
                // stop before it left them on purpose (RecoverError, ModeChanged), and a new ProjectionState would
                // orphan them. The consent stays with the capture.
                val previous = projectionState
                val capture = previous.active
                val keepRecordingStart = event.pendingStartAttemptId == null && previous.pendingStartAttemptId != null &&
                        previous.pendingStartForRecording
                projectionState = ProjectionState(
                    pendingStartAttemptId = if (keepRecordingStart) previous.pendingStartAttemptId else event.pendingStartAttemptId,
                    foregroundPreflightStartAttemptId = if (keepRecordingStart) previous.foregroundPreflightStartAttemptId else null,
                    waitingForPermission = keepRecordingStart && previous.waitingForPermission,
                    cachedIntent = if (event.clearIntent && capture == null && !keepRecordingStart) null else previous.cachedIntent,
                    active = capture,
                    pendingStartForRecording = keepRecordingStart
                )
                if (capture != null || keepRecordingStart) {
                    XLog.i(getLog("InitState", "LIFETIME kept capture=$capture recordingStart=$keepRecordingStart"))
                }
                if (capture == null) {
                    resizeActor?.close()
                    resizeActor = null
                }
                currentError = null
                previousError = null
                audioCaptureDisabled = false
                audioIssueToastShown = false
            }

            is InternalEvent.OnVideoCodecChange -> {
                if (deferCodecChangeWhileStreaming("OnVideoCodecChange")) return

                selectedVideoEncoderInfo = null
                val available = EncoderUtils.availableVideoEncoders
                selectedVideoEncoderInfo = when {
                    available.isEmpty() -> throw IllegalStateException("No suitable video encoders available")
                    // Auto select
                    event.name.isNullOrBlank() -> available.first()

                    // We have saved codec, checking if it's available
                    else -> available.firstOrNull { it.name.equals(event.name, ignoreCase = true) } ?: available.first()
                }
            }

            is InternalEvent.OnAudioCodecChange -> {
                if (deferCodecChangeWhileStreaming("OnAudioCodecChange")) return

                selectedAudioEncoderInfo = null
                val available = EncoderUtils.availableAudioEncoders
                selectedAudioEncoderInfo = when {
                    available.isEmpty() -> {
                        if (rtspSettings.data.value.enableMic || rtspSettings.data.value.enableDeviceAudio) {
                            throw IllegalStateException("No suitable audio encoders available")
                        }
                        null
                    }
                    // Auto select
                    event.name.isNullOrBlank() -> available.first()

                    // We have saved codec, checking if it's available
                    else -> available.firstOrNull { it.name.equals(event.name, ignoreCase = true) } ?: available.first()
                }
            }

            is InternalEvent.ModeChanged -> {
                if (event.mode == initializedMode) {
                    XLog.d(getLog("ModeChanged", "Already initialized for mode=$initializedMode. Ignoring."))
                    return
                }
                stopStream(stopServer = true, stopReason = "ModeChanged")

                sendEvent(InternalEvent.InitState(clearIntent = false, mode = event.mode))

                if (event.mode == RtspSettings.Values.Mode.SERVER) {
                    sendEvent(InternalEvent.RtspServer.DiscoverAddress(reason = "ModeChanged"))
                }
            }

            is InternalEvent.StartStream -> {
                if (!settingsLoaded || initializedMode == null) {
                    XLog.i(getLog("StartStream", "Settings are not initialized yet. Ignoring."))
                    return
                }
                if (event.clearStartupPolicyError && currentError?.isStartupPolicyError() == true) currentError = null
                if (projectionState.pendingStartAttemptId != null) {
                    XLog.i(getLog("StartStream", "Permission already pending id=${projectionState.pendingStartAttemptId ?: "none"}"))
                    return
                }
                val capture = projectionState.active
                if (capture?.stream != null) {
                    XLog.d(getLog("StartStream", "Already streaming. Ignoring."))
                    return
                }
                // No address to publish to: no consent for a start that cannot connect. The status card says why.
                if (isPublishAddress(rtspSettings.data.value.serverAddress).not()) {
                    XLog.i(getLog("StartStream", "No usable publish address. Ignoring."))
                    return
                }
                val mode = initializedMode ?: rtspSettings.data.value.mode
                val settings = effectiveSettings()
                // Read once per start: the UI blocks switching the source while a session runs, and every
                // later decision follows the session's own CaptureSource, not this setting.
                val usbGrabberSource = capture?.let { it.source is CaptureSource.UsbGrabber }
                    ?: (appSettings.data.value.videoSource == VideoSourceType.USB_GRABBER)
                // Device audio is captured through the MediaProjection, so a grabber session can only use the mic.
                val audioEnabled = settings.enableMic || (settings.enableDeviceAudio && !usbGrabberSource)
                val audioPermissionGranted =
                    ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (audioEnabled && !audioPermissionGranted) {
                    sessionAnalyticsTracker.onStartAttempt(
                        entryPoint = EntryPoint.BUTTON,
                        usedCachedPermission = projectionState.cachedIntent != null && !usbGrabberSource,
                        permissionEducationShown = event.permissionEducationShown
                    )
                    sessionAnalyticsTracker.onStartFailed(StartFailGroup.BLOCKED)
                    val error = RtspError.AudioPermissionRequired()
                    currentError = error
                    XLog.w(getLog("StartStream", "Audio permission required before startup. mode=$mode"), error)
                    return
                }
                val blockedByError = currentError != null && currentError !is RtspError.ClientError
                val notReady =
                    blockedByError ||
                            when (mode) {
                                RtspSettings.Values.Mode.SERVER -> serverController?.isActive != true
                                RtspSettings.Values.Mode.CLIENT ->
                                    clientController == null || selectedVideoEncoderInfo == null || (audioEnabled && selectedAudioEncoderInfo == null)
                            }
                if (notReady) {
                    XLog.i(
                        getLog(
                            "StartStream",
                            "Not ready. mode=$mode blockedByError=$blockedByError serverReady=${serverController?.isActive == true} clientReady=${clientController != null} videoReady=${selectedVideoEncoderInfo != null} audioReady=${!audioEnabled || selectedAudioEncoderInfo != null}"
                        )
                    )
                    return
                }
                if (service.isLocalNetworkPermissionGranted().not()) {
                    currentError = RtspError.LocalNetworkPermissionRequired()
                    if (mode == RtspSettings.Values.Mode.CLIENT) clientController?.status = RtspClientStatus.ERROR
                    return
                }
                sessionAnalyticsTracker.onStartAttempt(
                    entryPoint = EntryPoint.BUTTON,
                    usedCachedPermission = capture == null && projectionState.cachedIntent != null && !usbGrabberSource,
                    permissionEducationShown = event.permissionEducationShown
                )

                // A recording holds the capture: the stream joins it, without consent and without a second VirtualDisplay.
                if (capture != null) return joinStream(capture, mode, settings, audioPermissionGranted)

                projectionState.pendingStartForRecording = false
                projectionState.pendingStartAttemptId = Uuid.random().toString()
                val startAttemptId = projectionState.pendingStartAttemptId!!

                // No consent, no cached Intent, no waitingForPermission: the grabber needs no MediaProjection.
                if (usbGrabberSource) return startUsbGrabber(startAttemptId, wantsMicrophone = audioPermissionGranted && settings.enableMic)

                projectionState.cachedIntent?.let {
                    check(Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) { "RtspEvent.StartStream: UPSIDE_DOWN_CAKE" }
                    projectionState.waitingForPermission = false
                    XLog.i(getLog("StartStream", "SP_TRACE route=service_cached_permission stage=dispatch_source source=button startAttemptId=$startAttemptId"))
                    try {
                        RtspModuleService.dispatchProjectionIntent(service, startAttemptId, it)
                    } catch (cause: Throwable) {
                        if (!cause.isStreamingModuleStartBlocked()) throw cause
                        projectionState.pendingStartAttemptId = null
                        projectionState.waitingForPermission = false
                        sessionAnalyticsTracker.onStartFailed(StartFailGroup.BLOCKED)
                        val error = RtspError.ScreenCaptureStartBlocked(cause)
                        XLog.w(getLog("StartStream", "Cached projection dispatch blocked. startAttemptId=$startAttemptId mode=$mode"), error)
                        currentError = error
                        return
                    }
                } ?: run {
                    projectionState.waitingForPermission = true
                    XLog.i(getLog("Permission", "MP_UI request id=$startAttemptId source=button"))
                }
            }

            is InternalEvent.RetryBindings -> {
                if (rtspSettings.data.value.mode != RtspSettings.Values.Mode.SERVER) {
                    XLog.d(getLog("RetryBindings", "Not in server mode. Ignoring."))
                    return
                }
                if (projectionState.active?.stream != null) {
                    XLog.d(getLog("RetryBindings", "Streaming active. Ignoring."))
                    return
                }
                sendEvent(InternalEvent.RtspServer.DiscoverAddress(reason = "RetryBindings"))
            }

            is RtspEvent.CastPermissionsDenied -> {
                val currentStartAttemptId = projectionState.pendingStartAttemptId
                if (currentStartAttemptId != event.startAttemptId) {
                    XLog.i(getLog("CastPermissionsDenied", "MP_UI stale id=${event.startAttemptId} current=${currentStartAttemptId ?: "none"}"))
                    return
                }
                projectionState.pendingStartAttemptId = null
                projectionState.waitingForPermission = false
                if (projectionState.pendingStartForRecording) {
                    projectionState.pendingStartForRecording = false
                    XLog.i(getLog("CastPermissionsDenied", "LIFETIME recording start denied"))
                    recordingController.abortStarting(null)
                    return
                }
                sessionAnalyticsTracker.onStartFailed(StartFailGroup.PERMISSION_DENIED)
            }

            is RtspEvent.StartProjection -> {
                val currentStartAttemptId = projectionState.pendingStartAttemptId
                if (currentStartAttemptId != event.startAttemptId) {
                    XLog.i(getLog("StartProjection", "MP_UI stale id=${event.startAttemptId} current=${currentStartAttemptId ?: "none"}"))
                    clearPreparedProjectionStartIfNeeded(event.foregroundStartProcessed, event.foregroundStartError)
                    if (projectionState.foregroundPreflightStartAttemptId == event.startAttemptId) projectionState.foregroundPreflightStartAttemptId = null
                    return
                }
                projectionState.foregroundPreflightStartAttemptId = null
                projectionState.waitingForPermission = false

                if (!settingsLoaded || initializedMode == null) {
                    clearPreparedProjectionStartIfNeeded(event.foregroundStartProcessed, event.foregroundStartError)
                    projectionState.pendingStartAttemptId = null
                    projectionState.foregroundPreflightStartAttemptId = null
                    abortPendingRecordingStart(null)
                    sessionAnalyticsTracker.onStartAborted()
                    XLog.i(getLog("StartProjection", "Settings are not initialized yet. Ignoring."))
                    return
                }

                if (projectionState.active != null) {
                    clearPreparedProjectionStartIfNeeded(event.foregroundStartProcessed, event.foregroundStartError)
                    projectionState.pendingStartAttemptId = null
                    projectionState.foregroundPreflightStartAttemptId = null
                    abortPendingRecordingStart(null)
                    sessionAnalyticsTracker.onStartAborted()
                    XLog.d(getLog("StartProjection", "Already streaming. Ignoring."))
                    return
                }

                if (projectionState.pendingStartForRecording) return startProjectionForRecording(event)

                val settings = effectiveSettings()
                val modeLocal = settings.mode
                val audioEnabled = settings.enableMic || settings.enableDeviceAudio
                val audioPermissionGranted =
                    ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (audioEnabled && !audioPermissionGranted) {
                    clearPreparedProjectionStartIfNeeded(event.foregroundStartProcessed, event.foregroundStartError)
                    projectionState.pendingStartAttemptId = null
                    projectionState.foregroundPreflightStartAttemptId = null
                    sessionAnalyticsTracker.onStartFailed(StartFailGroup.BLOCKED)
                    val error = RtspError.AudioPermissionRequired()
                    currentError = error
                    XLog.w(getLog("StartProjection", "Audio permission required before projection startup. mode=$modeLocal"), error)
                    return
                }
                if (event.foregroundStartError is RtspError.AudioPermissionRequired) {
                    projectionState.pendingStartAttemptId = null
                    projectionState.foregroundPreflightStartAttemptId = null
                    sessionAnalyticsTracker.onStartFailed(StartFailGroup.BLOCKED)
                    currentError = event.foregroundStartError
                    XLog.w(getLog("StartProjection", "Audio permission required during foreground preflight. mode=$modeLocal"), event.foregroundStartError)
                    return
                }

                if (selectedVideoEncoderInfo == null) {
                    clearPreparedProjectionStartIfNeeded(event.foregroundStartProcessed, event.foregroundStartError)
                    projectionState.pendingStartAttemptId = null
                    projectionState.foregroundPreflightStartAttemptId = null
                    throw IllegalStateException("No video encoder selected")
                }

                if (audioEnabled && selectedAudioEncoderInfo == null) {
                    clearPreparedProjectionStartIfNeeded(event.foregroundStartProcessed, event.foregroundStartError)
                    projectionState.pendingStartAttemptId = null
                    projectionState.foregroundPreflightStartAttemptId = null
                    throw IllegalStateException("No audio encoder selected")
                }

                val serverController = if (modeLocal == RtspSettings.Values.Mode.SERVER) serverController else null
                val clientController = if (modeLocal == RtspSettings.Values.Mode.CLIENT) clientController else null
                var clientRtspUrl: RtspUrl? = null

                if (modeLocal == RtspSettings.Values.Mode.SERVER) {
                    if (serverController == null) {
                        XLog.w(getLog("StartProjection", "Server controller is null for mode=$modeLocal. Reinitializing."))
                        sendEvent(InternalEvent.InitState(clearIntent = false, mode = modeLocal, pendingStartAttemptId = event.startAttemptId))
                        sendEvent(InternalEvent.RtspServer.DiscoverAddress(reason = "StartProjectionControllerRecovery"), timeout = 25)
                        sendEvent(event, timeout = 50)
                        return
                    }
                    if (!serverController.isActive) {
                        clearPreparedProjectionStartIfNeeded(event.foregroundStartProcessed, event.foregroundStartError)
                        projectionState.pendingStartAttemptId = null
                        projectionState.foregroundPreflightStartAttemptId = null
                        throw IllegalStateException("RtspServer is not ready")
                    }
                } else {
                    if (clientController == null) {
                        XLog.w(getLog("StartProjection", "Client controller is null for mode=$modeLocal. Reinitializing."))
                        sendEvent(InternalEvent.InitState(clearIntent = false, mode = modeLocal, pendingStartAttemptId = event.startAttemptId))
                        sendEvent(event, timeout = 50)
                        return
                    }

                    clientRtspUrl = try {
                        RtspUrl.parse(settings.serverAddress)
                    } catch (e: URISyntaxException) {
                        clearPreparedProjectionStartIfNeeded(event.foregroundStartProcessed, event.foregroundStartError)
                        projectionState.pendingStartAttemptId = null
                        projectionState.foregroundPreflightStartAttemptId = null
                        XLog.w(getLog("StartProjection", "Bad RTSP URL: ${LogSafe.url(settings.serverAddress)}"), e)
                        sessionAnalyticsTracker.onStartFailed(StartFailGroup.UNKNOWN)
                        stopStream(stopServer = true, stopReason = "StartProjectionInvalidRtspUrl")
                        currentError = RtspError.ClientError.Failed(e.reason ?: e.message)
                        clientController.status = RtspClientStatus.ERROR
                        return
                    }
                }

                val sinks = mediaSinks(modeLocal, serverController, clientController)

                val wantsMicrophoneForSession = audioPermissionGranted && settings.enableMic
                val wantsDeviceAudioForSession = audioPermissionGranted && settings.enableDeviceAudio
                // Playback capture also records audio and shares the same audio FGS path on Android 14+.
                val wantsAudioForegroundService = wantsMicrophoneForSession || wantsDeviceAudioForSession
                val audioMode = when {
                    wantsMicrophoneForSession && wantsDeviceAudioForSession -> "both"
                    wantsMicrophoneForSession -> "mic"
                    wantsDeviceAudioForSession -> "device"
                    else -> "none"
                }
                projectionState.pendingStartAttemptId = null
                projectionState.foregroundPreflightStartAttemptId = null
                XLog.i(getLog("StartProjection", "SP_TRACE route=preflight_v1 stage=async_start startAttemptId=${event.startAttemptId} mode=$modeLocal audioMode=$audioMode settingsLoaded=$settingsLoaded cachedIntent=${projectionState.cachedIntent != null}"))
                val startProjection = {
                    projectionCoordinator.startProjection(event.intent) { _, mediaProjection, audioCaptureAllowed, isStartupStillValid ->
                        // TODO Starting from Android R, if your application requests the SYSTEM_ALERT_WINDOW permission, and the user has
                        //  not explicitly denied it, the permission will be automatically granted until the projection is stopped.
                        //  The permission allows your app to display user controls on top of the screen being captured.
                        val capture = buildScreenCapture(mediaProjection, audioCaptureAllowed, isStartupStillValid, forRecording = false)
                            ?: return@startProjection false
                        try {
                            attachStream(capture, sinks, settings, wantsMicrophoneForSession, wantsDeviceAudioForSession) {
                                clientController?.beginVideoReconfigure()
                            }
                        } catch (cause: Throwable) {
                            capture.stop(projectionCallback)
                            throw cause
                        }
                        if (!isStartupStillValid()) {
                            XLog.i(getLog("StartProjection", "Startup invalidated after encoder startup."))
                            capture.stop(projectionCallback)
                            return@startProjection false
                        }
                        onScreenCaptureStarted(capture, event.intent)
                        true
                    }
                }
                val startPhase: String
                val startResult = if (event.foregroundStartProcessed) {
                    val foregroundStartError = event.foregroundStartError
                    if (foregroundStartError != null) {
                        startPhase = "foreground promotion"
                        projectionCoordinator.asForegroundStartResult(foregroundStartError)
                    } else {
                        startPhase = "projection startup"
                        startProjection()
                    }
                } else {
                    val foregroundError = projectionCoordinator.startForegroundForProjection(wantsAudioForegroundService)
                    if (foregroundError != null) {
                        startPhase = "foreground promotion"
                        projectionCoordinator.asForegroundStartResult(foregroundError)
                    } else {
                        startPhase = "projection startup"
                        startProjection()
                    }
                }
                when (startResult) {
                    is ProjectionCoordinator.StartResult.Started -> {
                        val microphoneEnabledForSession = wantsMicrophoneForSession && startResult.audioCaptureAllowed
                        val audioEnabledForSession = wantsDeviceAudioForSession || microphoneEnabledForSession
                        onCaptureStarted(modeLocal, serverController, clientController, clientRtspUrl, audioEnabledForSession)
                        XLog.i(getLog("StartProjection", "SP_TRACE route=preflight_v1 stage=result status=started startAttemptId=${event.startAttemptId} mode=$modeLocal audioMode=$audioMode phase=$startPhase cachedIntent=${projectionState.cachedIntent != null}"))
                        XLog.i(getLog("StartProjection", "Started. mode=$modeLocal, intent=${projectionState.cachedIntent != null}, audioFgs=${startResult.audioCaptureAllowed}"))
                    }

                    is ProjectionCoordinator.StartResult.Interrupted -> {
                        if (startResult.cachedIntentAction == ProjectionCoordinator.CachedIntentAction.INVALIDATE) {
                            projectionState.cachedIntent = null
                        }
                        sessionAnalyticsTracker.onStartAborted()
                        XLog.i(getLog("StartProjection", "SP_TRACE route=preflight_v1 stage=result status=interrupted startAttemptId=${event.startAttemptId} mode=$modeLocal audioMode=$audioMode phase=$startPhase cachedIntent=${projectionState.cachedIntent != null}"))
                        XLog.i(getLog("StartProjection", "Interrupted. mode=$modeLocal, intent=${startResult.cachedIntentAction}/${projectionState.cachedIntent != null}"), startResult.cause)
                        stopStream(stopServer = false, stopReason = "StartProjectionInterrupted")
                        currentError = null
                    }

                    ProjectionCoordinator.StartResult.Busy -> {
                        sessionAnalyticsTracker.onStartFailed(StartFailGroup.BUSY)
                        XLog.i(getLog("StartProjection", "SP_TRACE route=preflight_v1 stage=result status=busy startAttemptId=${event.startAttemptId} mode=$modeLocal audioMode=$audioMode phase=$startPhase cachedIntent=${projectionState.cachedIntent != null}"))
                        XLog.w(getLog("StartProjection", "Busy during $startPhase. mode=$modeLocal, intent=${projectionState.cachedIntent != null}"))
                    }

                    is ProjectionCoordinator.StartResult.Blocked, is ProjectionCoordinator.StartResult.Fatal -> {
                        val cause = startResult.cause ?: error("Missing cause for failed start result")
                        if (startResult.cachedIntentAction == ProjectionCoordinator.CachedIntentAction.INVALIDATE) {
                            projectionState.cachedIntent = null
                        }
                        if (startResult.failureReason == ProjectionCoordinator.FailureReason.PROJECTION_ACQUIRE_REJECTED) {
                            sessionAnalyticsTracker.onStartFailed(StartFailGroup.BLOCKED)
                            val error = RtspError.ProjectionAcquireRejected(cause)
                            XLog.w(getLog("StartProjection", "Projection acquire rejected during $startPhase. mode=$modeLocal, intent=${startResult.cachedIntentAction}/${projectionState.cachedIntent != null}"), error)
                            currentError = error
                            stopStream(stopServer = false, stopReason = "ProjectionAcquireRejected")
                            return
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && wantsAudioForegroundService && cause is SecurityException) {
                            sessionAnalyticsTracker.onStartFailed(StartFailGroup.BLOCKED)
                            val error = RtspError.AudioStartBlocked(cause)
                            XLog.w(getLog("StartProjection", "Audio foreground start blocked during $startPhase. mode=$modeLocal"), error)
                            currentError = error
                            stopStream(stopServer = false, stopReason = "AudioStartBlocked")
                            return
                        }
                        sessionAnalyticsTracker.onStartFailed(
                            if (startResult is ProjectionCoordinator.StartResult.Blocked) StartFailGroup.BLOCKED else StartFailGroup.FATAL
                        )
                        val logMessage = if (startResult is ProjectionCoordinator.StartResult.Blocked) {
                            "Blocked during $startPhase. mode=$modeLocal, intent=${startResult.cachedIntentAction}/${projectionState.cachedIntent != null}"
                        } else {
                            "Fatal during $startPhase. mode=$modeLocal, intent=${startResult.cachedIntentAction}/${projectionState.cachedIntent != null}"
                        }
                        XLog.i(getLog("StartProjection", "SP_TRACE route=preflight_v1 stage=result status=${if (startResult is ProjectionCoordinator.StartResult.Blocked) "blocked" else "fatal"} startAttemptId=${event.startAttemptId} mode=$modeLocal audioMode=$audioMode phase=$startPhase cachedIntent=${projectionState.cachedIntent != null}"))
                        if (startResult is ProjectionCoordinator.StartResult.Blocked) {
                            val error = RtspError.ScreenCaptureStartBlocked(cause)
                            XLog.w(getLog("StartProjection", logMessage), error)
                            currentError = error
                        } else {
                            XLog.e(getLog("StartProjection", logMessage), cause)
                            stopStream(stopServer = true, stopReason = "StartProjectionFailed")
                            currentError = cause as? RtspError ?: RtspError.UnknownError(cause)
                            if (rtspSettings.data.value.mode == RtspSettings.Values.Mode.SERVER) {
                                serverController?.isActive = false
                            } else {
                                clientController?.status = RtspClientStatus.ERROR
                            }
                        }
                    }
                }
            }

            is InternalEvent.UsbGrabberOpened -> {
                if (projectionState.pendingStartAttemptId != event.startAttemptId || usbGrabber !== event.grabber) {
                    XLog.i(getLog("UsbGrabberOpened", "Stale id=${event.startAttemptId} current=${projectionState.pendingStartAttemptId ?: "none"}"))
                    event.grabber.close()
                    return
                }
                usbGrabberOpenJob = null
                projectionState.pendingStartAttemptId = null
                val forRecording = projectionState.pendingStartForRecording
                projectionState.pendingStartForRecording = false
                val format = event.result.getOrElse { cause ->
                    XLog.w(getLog("UsbGrabberOpened", "Open failed. startAttemptId=${event.startAttemptId} recording=$forRecording"), cause)
                    if (forRecording) recordingController.abortStarting(RecordingError.CAPTURE_LOST)
                    val grabberError = (cause as? UsbGrabberException)?.error
                    return stopOnUsbGrabberFailure(
                        error = grabberError?.toRtspError() ?: RtspError.UnknownError(cause),
                        startFailGroup = when (grabberError) {
                            UsbGrabberError.CAMERA_PERMISSION_MISSING, UsbGrabberError.USB_PERMISSION_DENIED -> StartFailGroup.PERMISSION_DENIED
                            UsbGrabberError.NO_DEVICE -> StartFailGroup.BLOCKED
                            else -> StartFailGroup.FATAL
                        }
                    )
                }
                startUsbGrabberPipeline(event.grabber, format, event.microphoneAllowed, forRecording)
            }

            is InternalEvent.UsbGrabberLost -> {
                if (event.grabber !== usbGrabber) {
                    XLog.d(getLog("UsbGrabberLost", "Stale grabber, error=${event.error}. Ignoring."))
                    return
                }
                XLog.w(getLog("UsbGrabberLost", "error=${event.error} capture=${projectionState.active}"))
                stopOnUsbGrabberFailure(event.error.toRtspError(), StartFailGroup.FATAL, stopReason = "UsbGrabberLost")
            }

            is InternalEvent.OnAudioParamsChange -> {
                projectionState.active?.stream?.audioEncoder?.setVolume(event.micVolume, event.deviceVolume)
                projectionState.active?.stream?.audioEncoder?.setMute(event.micMute, event.deviceMute)
                projectionState.active?.recording?.session?.let { session ->
                    val muted = CaptureLifetime.recordingMicMuted(event.micEnabled, event.micMute)
                    runCatching { session.setMicMuted(muted) }
                        .onFailure { XLog.w(getLog("OnAudioParamsChange", "setMicMuted($muted): ${it.message}"), it) }
                }
            }

            is InternalEvent.AudioCaptureError -> {
                if (audioCaptureDisabled) return

                audioCaptureDisabled = true
                projectionState.lastAudioParams = null
                projectionState.active?.stream?.audioEncoder?.stop()
                projectionState.active?.stream?.audioEncoder = null
                serverController?.setAudioParams(null)
                clientController?.setAudioParams(null)
                showAudioCaptureIssueToastOnce()
            }

            is InternalEvent.ConfigurationChange -> {
                val projection = projectionState.active ?: run {
                    XLog.d(getLog("ConfigurationChange", "No capture. Ignoring."))
                    return
                }
                // Rotation and screen bounds mean nothing to a grabber: it keeps encoding at the device's size.
                if (projection.source !is CaptureSource.Screen) {
                    XLog.d(getLog("ConfigurationChange", "Not a screen capture. Ignoring."))
                    return
                }

                if (rtspSettings.data.value.stopOnConfigurationChange) { //TODO Not yet exposed in UI
                    sendEvent(RtspEvent.Intentable.StopStream("ConfigurationChange"))
                    return
                }

                val newConfig = Configuration(event.newConfig)
                val configDiff = projection.deviceConfiguration.diff(newConfig)
                projection.deviceConfiguration = newConfig
                if (configDiff and ActivityInfo.CONFIG_ORIENTATION != 0
                    || configDiff and ActivityInfo.CONFIG_SCREEN_LAYOUT != 0
                    || configDiff and ActivityInfo.CONFIG_SCREEN_SIZE != 0
                    || configDiff and ActivityInfo.CONFIG_DENSITY != 0
                ) {
                    val bounds = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(service).bounds
                    resizeActor?.offer(sourceWidth = bounds.width(), sourceHeight = bounds.height())
                } else {
                    XLog.d(getLog("ConfigurationChange", "No change relevant for streaming. Ignoring."))
                }
            }

            is InternalEvent.CapturedContentResize -> {
                if (projectionState.active == null) {
                    XLog.d(getLog("CapturedContentResize", "No capture. Ignoring."))
                    return
                }
                if (event.width <= 0 || event.height <= 0) {
                    XLog.e(
                        getLog("CapturedContentResize", "Invalid size: ${event.width} x ${event.height}. Ignoring."),
                        IllegalArgumentException("Invalid capture size: ${event.width} x ${event.height}")
                    )
                    return
                }
                resizeActor?.offer(sourceWidth = event.width, sourceHeight = event.height)
            }

            // Whatever the reason says, a stop through this door is the stream's: the app's buttons, tile, bubble,
            // notification, remote stop, unpairing, ScreenOff. Losing the capture arrives as CaptureLost.
            is RtspEvent.Intentable.StopStream -> stopStream(stopServer = false, stopReason = event.reason, scope = StopScope.STREAM)

            is RtspEvent.Intentable.StopCapture -> {
                XLog.i(getLog("StopCapture", "LIFETIME ${event.reason} capture=${projectionState.active}"))
                projectionState.active?.let { capture -> detachRecorder(capture, error = null) }
                stopStream(stopServer = false, stopReason = event.reason, scope = StopScope.STREAM)
            }

            is InternalEvent.CaptureLost -> stopStream(stopServer = false, stopReason = event.reason, scope = StopScope.CAPTURE)

            is InternalEvent.StartRecording -> onStartRecording(event.reason)

            is InternalEvent.StopRecording -> onStopRecording(event.reason)

            is InternalEvent.RecordingEnded -> {
                val capture = projectionState.active
                if (capture == null || capture.recording !== event.attachment) {
                    XLog.d(getLog("RecordingEnded", "Stale, error=${event.error}. Ignoring."))
                    return
                }
                XLog.w(getLog("RecordingEnded", "LIFETIME error=${event.error} capture=$capture"))
                endRecording(capture, event.error, reason = "RecordingEnded")
            }

            is RtspEvent.Intentable.RecoverError,
            is InternalEvent.Destroy,
            is InternalEvent.Error -> {
                val stopReason = when (event) {
                    is RtspEvent.Intentable.RecoverError -> "RecoverError"
                    is InternalEvent.Destroy -> "Destroy"
                    is InternalEvent.Error -> event.stopReason
                    else -> null
                }
                if (event is InternalEvent.Destroy) {
                    sessionAnalyticsTracker.onStartAborted()
                }
                if (event is RtspEvent.Intentable.RecoverError && projectionState.pendingStartForRecording) {
                    // sendEvent purged its StartProjection or UsbGrabberOpened: the start can never finish. stopStream
                    // ends it like a stream's; a recording that is already running keeps the capture.
                    projectionState.pendingStartForRecording = false
                    XLog.i(getLog("RecoverError", "LIFETIME recording start in flight ended"))
                    recordingController.abortStarting(null)
                }
                stopStream(stopServer = true, stopReason = stopReason)
                if (event is InternalEvent.Destroy) {
                    // A StartRecording purged by the Destroy never reached the module.
                    recordingController.abortStarting(RecordingError.CAPTURE_LOST)
                }

                if (event is InternalEvent.Error) {
                    currentError = event.error
                    if (rtspSettings.data.value.mode == RtspSettings.Values.Mode.SERVER) {
                        serverController?.isActive = false
                    } else {
                        clientController?.status = RtspClientStatus.ERROR
                    }
                }

                if (event is RtspEvent.Intentable.RecoverError) {
                    handler.removeMessages(RtspEvent.Priority.RECOVER_IGNORE)
                    handler.removeMessages(RtspEvent.Priority.START_PROJECTION)
                    val mode = rtspSettings.data.value.mode
                    sendEvent(InternalEvent.InitState(clearIntent = true, mode = mode))
                    if (mode == RtspSettings.Values.Mode.SERVER) {
                        sendEvent(InternalEvent.RtspServer.DiscoverAddress(reason = "RecoverError"))
                    }
                }
            }

            is InternalEvent.RtspClient -> {
                val clientController = clientController ?: run {
                    XLog.d(getLog("RtspClient:${event::class.simpleName}", "Controller is null. Ignoring."))
                    return
                }
                clientController.onEvent(event)
            }

            is InternalEvent.RtspServer -> {
                val serverController = serverController ?: run {
                    XLog.d(getLog("RtspServer:${event::class.simpleName}", "Controller is null. Ignoring."))
                    return
                }
                serverController.onEvent(event)
            }

            is InternalEvent.OnVideoFps -> Unit //TODO Skipp for now

            is InternalEvent.NetworkStateChanged -> {
                if (rtspSettings.data.value.mode == RtspSettings.Values.Mode.SERVER) {
                    sendEvent(InternalEvent.RtspServer.DiscoverAddress(reason = "ConnectionChanged"), timeout = 150)
                } else {
                    clientController?.onNetwork(event)
                }
            }

            is InternalEvent.ReconnectAttempt -> clientController?.onTimer(event.token)

            is InternalEvent.ReconnectAbortDone -> clientController?.onAbortDone(event.token)

            else -> throw IllegalArgumentException("Unknown RtspEvent: ${event::class.java}")
        }
    }

    /**
     * Ends the stream: the network side and the stream's encoders. The capture goes with it unless a recording still
     * holds it (CaptureLifetime); [scope] CAPTURE ends the capture in any case, and a recording with it (CAPTURE_LOST).
     * A recording start waiting for consent or for the grabber survives a STREAM stop.
     */
    private suspend fun stopStream(stopServer: Boolean, stopReason: String? = null, scope: StopScope = CaptureLifetime.scopeOf(stopReason)) {
        val capture = projectionState.active
        val activeConsumersAtStop = currentActiveConsumersCount()
        // Not the capture: projectionState.active is already set for a start that fails before capture starts.
        val wasLive = sessionAnalyticsTracker.isSessionActive
        runCatching { stopListener.onSessionEnded(stopReason, wasLive) }
            .onFailure { XLog.w(getLog("stopStream", "Stop listener failed: ${it.message}"), it) }
        service.setReconnecting(false, sessionActive = capture != null)
        val decision = CaptureLifetime.decide(capture?.holders ?: CaptureHolders.NONE, CaptureLifetime.Event.Stop(scope))
        val keepCapture = capture != null && !decision.releaseCapture
        val pendingRecordingStart = projectionState.pendingStartAttemptId != null && projectionState.pendingStartForRecording
        val keepRecordingStart = pendingRecordingStart && scope == StopScope.STREAM
        val keepCaptureResources = keepCapture || keepRecordingStart
        if (capture != null) {
            XLog.i(
                getLog(
                    "stopStream",
                    "stop=$stopReason, mode=${rtspSettings.data.value.mode}, server=$stopServer, consumers=$activeConsumersAtStop, intent=${projectionState.cachedIntent != null}"
                )
            )
            XLog.i(getLog("stopStream", "LIFETIME scope=$scope holders=${capture.holders} decision=$decision capture=$capture"))
        } else {
            XLog.d(
                getLog(
                    "stopStream",
                    "skip. stop=$stopReason, scope=$scope, mode=${rtspSettings.data.value.mode}, server=$stopServer, intent=${projectionState.cachedIntent != null}, recordingStart=$pendingRecordingStart"
                )
            )
        }

        if (!keepCapture) {
            resizeActor?.close()
            resizeActor = null
        }
        if (!keepRecordingStart) {
            if (pendingRecordingStart) recordingController.abortStarting(RecordingError.CAPTURE_LOST)
            projectionState.pendingStartAttemptId = null
            projectionState.foregroundPreflightStartAttemptId = null
            projectionState.waitingForPermission = false
            projectionState.pendingStartForRecording = false
        }

        if (!keepCapture && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { service.unregisterComponentCallbacks(componentCallback) }
        }

        audioCaptureDisabled = false
        audioIssueToastShown = false

        clientController?.stop()
        serverController?.stop(stopServer)

        if (capture != null && keepCapture) {
            capture.stream?.let { stream ->
                capture.stream = null
                stream.stop(capture.renderer)
                XLog.i(getLog("stopStream", "LIFETIME stream detached, the recording keeps the capture: $capture"))
            }
        } else {
            if (capture != null && decision.detachRecorder) detachRecorder(capture, decision.recordingError)
            projectionState.active?.stop(projectionCallback)
            projectionState.active = null
            if (capture != null) XLog.i(getLog("stopStream", "LIFETIME capture released"))
        }
        if (!keepCaptureResources) {
            // No MediaProjection stands behind a grabber, and a start still inside open() has no session to stop
            // yet: cancel the open and close the device here. close() is idempotent after ActiveCapture.stop().
            usbGrabberOpenJob?.let {
                it.cancel()
                sessionAnalyticsTracker.onStartAborted()
            }
            usbGrabberOpenJob = null
            usbGrabber?.close()
            usbGrabber = null
        }
        projectionState.lastVideoParams = null
        projectionState.lastAudioParams = null
        if (!keepCaptureResources) projectionCoordinator.stop()

        // Not gated on the capture (onEnded no-ops without a session): when a teardown throws after
        // projectionState.active = null, the re-entry must still clear the session flag that wasLive reads.
        sessionAnalyticsTracker.onEnded(stopReason, activeConsumersAtStop)

        when {
            keepCapture -> service.setCaptureOnly(true, noSound = recordingWithoutSound())
            keepRecordingStart -> Unit
            else -> service.stopForeground()
        }
        sessionLocks.release(this@RtspStreamingService)

        if (codecChangeDeferred && projectionState.active?.stream == null) {
            codecChangeDeferred = false
            sendCodecChanges(effectiveSettings())
        }
    }

    /** Where one session's encoders deliver: the controller of the session's mode, captured at start. */
    private class MediaSinks(
        val setVideoParams: (VideoParams, Int, Int) -> Unit,
        val setAudioParams: (AudioParams?) -> Unit,
        val onFrame: (MediaFrame) -> Unit
    )

    private fun mediaSinks(
        mode: RtspSettings.Values.Mode, serverController: RtspServerController?, clientController: RtspClientController?
    ): MediaSinks = if (mode == RtspSettings.Values.Mode.SERVER) {
        MediaSinks(
            setVideoParams = { video, width, height -> serverController?.setVideoParams(video, width, height) },
            setAudioParams = { audio -> serverController?.setAudioParams(audio) },
            onFrame = { frame -> serverController?.onFrame(frame) ?: frame.release() }
        )
    } else {
        MediaSinks(
            setVideoParams = { video, _, _ -> clientController?.setVideoParams(video) },
            setAudioParams = { audio -> clientController?.setAudioParams(audio) },
            onFrame = { frame -> clientController?.onFrame(frame) ?: frame.release() }
        )
    }

    private fun createVideoEncoder(
        videoEncoderInfo: VideoCodecInfo, sinks: MediaSinks, encodedWidth: Int, encodedHeight: Int
    ): VideoEncoder =
        VideoEncoder(
            codecInfo = videoEncoderInfo,
            lowLatency = appSettings.data.value.lowLatencyMode,
            onVideoInfo = { sps, pps, vps ->
                val params = VideoParams(videoEncoderInfo.codec, sps, pps, vps)
                projectionState.lastVideoParams = params
                sinks.setVideoParams(params, encodedWidth, encodedHeight)
            },
            onVideoFrame = sinks.onFrame,
            onFps = { sendEvent(InternalEvent.OnVideoFps(it)) },
            onError = {
                XLog.w(getLog("VideoEncoder.onError", it.message), it)
                sendEvent(InternalEvent.Error(it.toVideoPipelineError()))
            }
        )

    // The input side failing (the latch, the GL objects) loses the capture, not only the stream.
    private fun createRenderer(inputWidth: Int, inputHeight: Int, latchEveryFrame: Boolean): EglRenderer =
        EglRenderer(inputWidth, inputHeight, latchEveryFrame) {
            XLog.w(getLog("EglRenderer.onError", it.message), it)
            sendEvent(InternalEvent.Error(it.toVideoPipelineError(), stopReason = "CaptureFatal"))
        }

    // A GL failure on the stream encoder's input: the stream's video pipeline failed, as before.
    private fun onStreamOutputError(cause: Throwable) {
        XLog.w(getLog("EglRenderer.streamOutput", cause.message), cause)
        sendEvent(InternalEvent.Error(cause.toVideoPipelineError()))
    }

    /**
     * Starts the session's audio pipeline, or clears the audio params when neither source is on.
     * [mediaProjection] backs device audio only: a grabber session passes null and never enables it.
     */
    private fun startAudioEncoder(
        settings: RtspSettings.Data,
        sinks: MediaSinks,
        enableMic: Boolean,
        enableDeviceAudio: Boolean,
        mediaProjection: MediaProjection?
    ): AudioEncoder? {
        if (!enableMic && !enableDeviceAudio) {
            projectionState.lastAudioParams = null
            sinks.setAudioParams(null)
            return null
        }
        val audioEncoderInfo = selectedAudioEncoderInfo!!
        return AudioEncoder(
            codecInfo = audioEncoderInfo,
            onAudioInfo = { params ->
                val audioParams = AudioParams(audioEncoderInfo.codec, params.sampleRate, params.isStereo)
                projectionState.lastAudioParams = audioParams
                sinks.setAudioParams(audioParams)
            },
            onAudioFrame = sinks.onFrame,
            onAudioCaptureError = { sendEvent(InternalEvent.AudioCaptureError(it)) },
            onError = {
                XLog.w(getLog("AudioEncoder.onError", it.message), it)
                sendEvent(InternalEvent.Error(it.toAudioPipelineError()))
            }
        ).apply {
            val requestedBitrate = settings.audioBitrateBits
            val requestedStereo = settings.stereoAudio
            val paramsFromSettings = when (audioEncoderInfo.codec) {
                is Codec.Audio.G711 -> AudioSource.Params.DEFAULT_G711.copy(
                    bitrate = 64 * 1000,
                    echoCanceler = settings.audioEchoCanceller,
                    noiseSuppressor = settings.audioNoiseSuppressor
                )

                is Codec.Audio.OPUS -> AudioSource.Params.DEFAULT_OPUS.copy(
                    bitrate = requestedBitrate,
                    echoCanceler = settings.audioEchoCanceller,
                    noiseSuppressor = settings.audioNoiseSuppressor,
                    isStereo = true
                )

                else -> AudioSource.Params.DEFAULT.copy(
                    bitrate = requestedBitrate,
                    isStereo = requestedStereo,
                    echoCanceler = settings.audioEchoCanceller,
                    noiseSuppressor = settings.audioNoiseSuppressor
                )
            }

            prepare(
                enableMic = enableMic,
                enableDeviceAudio = enableDeviceAudio,
                dispatcher = Dispatchers.IO,
                audioParams = paramsFromSettings,
                audioSource = MediaRecorder.AudioSource.DEFAULT,
                mediaProjection = mediaProjection,
            )

            setMute(settings.muteMic, settings.muteDeviceAudio)
            setVolume(settings.volumeMic, settings.volumeDeviceAudio)
            start()
        }
    }

    // A codec change while streaming (a setting, or the debug options switching the effective encoder): the stream keeps
    // its encoders and the change applies once it has ended (stopStream). Throwing here would end the stream, and a
    // recording on the same capture, as HandleMessageException.
    private fun deferCodecChangeWhileStreaming(tag: String): Boolean {
        if (projectionState.active?.stream == null) return false
        codecChangeDeferred = true
        XLog.w(getLog(tag, "Deferred until the stream ends"))
        return true
    }

    // The listeners are distinctUntilChanged: a deferred change is not delivered again on its own.
    private fun sendCodecChanges(settings: RtspSettings.Data) {
        sendEvent(InternalEvent.OnVideoCodecChange(settings.requestedVideoEncoder()))
        sendEvent(InternalEvent.OnAudioCodecChange(settings.requestedAudioEncoder()))
    }

    /** A recording start that ends before its capture came up: RecordingController must not stay Starting. */
    private fun abortPendingRecordingStart(error: RecordingError?) {
        if (!projectionState.pendingStartForRecording) return
        projectionState.pendingStartForRecording = false
        XLog.i(getLog("abortPendingRecordingStart", "LIFETIME recording start aborted error=$error"))
        recordingController.abortStarting(error)
    }

    private class StreamGeometry(val width: Int, val height: Int, val fps: Int, val bitRate: Int) {
        override fun toString(): String = "${width}x$height@$fps"
    }

    /**
     * The stream encoder's size, rate and bitrate for the capture's source: [StreamVideoPolicy] with debug options off,
     * the stored values with them on; fitted to the encoder either way. A grabber keeps its own size, only aligned.
     */
    private fun streamGeometry(grabber: Boolean, sourceWidth: Int, sourceHeight: Int, sourceFps: Int?, settings: RtspSettings.Data): StreamGeometry {
        val videoCapabilities = selectedVideoEncoderInfo?.capabilities?.videoCapabilities
            ?: throw IllegalStateException("No video encoder selected")
        val factor = StreamVideoPolicy.resizeFactor(autoVideo, grabber, sourceWidth, sourceHeight, settings.videoResizeFactor)
        val (_, width, height) = videoCapabilities.adjustResizeFactor(sourceWidth, sourceHeight, factor)
        val fps = StreamVideoPolicy.fps(grabber, settings.videoFps, sourceFps, videoCapabilities.supportedFrameRates.toClosedRange())
        val bitRate = StreamVideoPolicy.bitrate(autoVideo, width, height, fps, settings.videoBitrateBits, videoCapabilities.bitrateRange.toClosedRange())
        return StreamGeometry(width, height, fps, bitRate)
    }

    private fun streamGeometry(capture: ActiveCapture, settings: RtspSettings.Data): StreamGeometry =
        streamGeometry(capture.source is CaptureSource.UsbGrabber, capture.sourceWidth, capture.sourceHeight, capture.sourceFps, settings)

    /**
     * The screen capture of a projection that has just started: renderer, input surface, VirtualDisplay. A stream start
     * captures at the stream's size, as it always has; a recording start at the full screen size. Null, with nothing
     * left behind, when the startup became invalid or a piece could not be created.
     */
    private fun buildScreenCapture(
        mediaProjection: MediaProjection, audioCaptureAllowed: Boolean, isStartupStillValid: () -> Boolean, forRecording: Boolean
    ): ActiveCapture? {
        mediaProjection.registerCallback(projectionCallback, handler)
        val settings = effectiveSettings()
        val deviceConfiguration = Configuration(service.resources.configuration)
        val bounds = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(service).bounds
        val sourceWidth = bounds.width()
        val sourceHeight = bounds.height()
        val (captureWidth, captureHeight) = if (forRecording) sourceWidth to sourceHeight else {
            val geometry = streamGeometry(grabber = false, sourceWidth, sourceHeight, null, settings)
            geometry.width to geometry.height
        }

        val renderer = createRenderer(captureWidth, captureHeight, latchEveryFrame = false)
        // Missing when the renderer's setup failed; that failure is already on its way as an Error event.
        val inputTexture = runCatching { renderer.inputSurfaceTexture }.getOrNull()
        if (inputTexture == null || !isStartupStillValid()) {
            XLog.i(getLog("StartProjection", "Startup invalidated before virtual display creation. renderer=${inputTexture != null}"))
            renderer.stop()
            mediaProjection.unregisterCallback(projectionCallback)
            return null
        }

        val captureSurface = Surface(inputTexture)
        val virtualDisplay = try {
            mediaProjection.createVirtualDisplay(
                "ScreenStreamVirtualDisplay",
                captureWidth,
                captureHeight,
                service.resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                captureSurface,
                null,
                null
            )
        } catch (cause: Throwable) {
            renderer.stop()
            runCatching { captureSurface.release() }
            mediaProjection.unregisterCallback(projectionCallback)
            throw cause
        }

        if (virtualDisplay == null || !isStartupStillValid()) {
            val reason = if (virtualDisplay == null) "virtualDisplay is null" else "startup invalidated"
            XLog.i(getLog("startDisplayCapture", "$reason. Stopping projection."))
            renderer.stop()
            virtualDisplay?.release()
            runCatching { captureSurface.release() }
            mediaProjection.unregisterCallback(projectionCallback)
            return null
        }

        return ActiveCapture(
            source = CaptureSource.Screen(mediaProjection, virtualDisplay),
            renderer = renderer,
            captureSurface = captureSurface,
            captureWidth = captureWidth,
            captureHeight = captureHeight,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            sourceFps = null,
            deviceConfiguration = deviceConfiguration,
            audioForegroundService = audioCaptureAllowed
        ).also {
            XLog.i(getLog("buildScreenCapture", "LIFETIME capture up for ${if (forRecording) "recording" else "stream"}: $it audioFgs=$audioCaptureAllowed"))
        }
    }

    // A screen capture is in place: it is the module's, its rotations are followed, and below API 34 its consent is kept.
    private fun onScreenCaptureStarted(capture: ActiveCapture, intent: Intent) {
        projectionState.active = capture
        resizeActor?.close()
        resizeActor = ResizeConflateActor(capture)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            projectionState.cachedIntent = intent
            service.registerComponentCallbacks(componentCallback)
        }
    }

    /**
     * The stream's encoders on [capture]: the video encoder as a renderer output at the stream's own size and rate, the
     * audio encoder as before. MasterClock restarts here; it stamps the stream only. Throws, leaving no stream behind,
     * when a part cannot start (a video encoder failure also arrives as an Error event, as before).
     */
    private fun attachStream(
        capture: ActiveCapture, sinks: MediaSinks, settings: RtspSettings.Data,
        wantsMicrophone: Boolean, wantsDeviceAudio: Boolean, onVideoReconfigureStart: () -> Unit
    ) {
        val videoEncoderInfo = selectedVideoEncoderInfo ?: throw IllegalStateException("No video encoder selected")
        val geometry = streamGeometry(capture, settings)

        MasterClock.reset()
        MasterClock.ensureStarted()

        val videoEncoder = createVideoEncoder(videoEncoderInfo, sinks, geometry.width, geometry.height)
        videoEncoder.prepare(geometry.width, geometry.height, geometry.fps, geometry.bitRate)
        val output = try {
            val encoderSurface = videoEncoder.inputSurface ?: throw IllegalStateException("VideoEncoder input surface is null")
            videoEncoder.start()
            capture.renderer.addStreamOutput(encoderSurface, geometry.width, geometry.height, geometry.fps, ::onStreamOutputError)
        } catch (cause: Throwable) {
            videoEncoder.stop()
            throw cause
        }

        // The capture's foreground service decides, as for a start: a stream joining a recording is not promoted again.
        val audioReady = selectedAudioEncoderInfo != null && capture.audioForegroundService
        val microphone = wantsMicrophone && audioReady
        val deviceAudio = wantsDeviceAudio && audioReady && capture.source is CaptureSource.Screen
        val audioEncoder = try {
            startAudioEncoder(settings, sinks, microphone, deviceAudio, (capture.source as? CaptureSource.Screen)?.mediaProjection)
        } catch (cause: Throwable) {
            capture.renderer.removeOutput(output)
            videoEncoder.stop()
            throw cause
        }
        capture.stream = StreamPipeline(videoEncoder, output, audioEncoder, microphone, onVideoReconfigureStart, bitRate = geometry.bitRate)
        XLog.i(getLog("attachStream", "LIFETIME stream attached $geometry mic=$microphone deviceAudio=$deviceAudio: $capture"))
    }

    /** Row "recording only -> start stream": the stream joins the running capture, no consent, no second VirtualDisplay. */
    private suspend fun joinStream(capture: ActiveCapture, mode: RtspSettings.Values.Mode, settings: RtspSettings.Data, audioPermissionGranted: Boolean) {
        val serverController = if (mode == RtspSettings.Values.Mode.SERVER) serverController else null
        val clientController = if (mode == RtspSettings.Values.Mode.CLIENT) clientController else null
        val clientRtspUrl = if (clientController == null) null else try {
            RtspUrl.parse(settings.serverAddress)
        } catch (e: URISyntaxException) {
            XLog.w(getLog("joinStream", "Bad RTSP URL: ${LogSafe.url(settings.serverAddress)}"), e)
            sessionAnalyticsTracker.onStartFailed(StartFailGroup.UNKNOWN)
            stopStream(stopServer = true, stopReason = "StartProjectionInvalidRtspUrl")
            currentError = RtspError.ClientError.Failed(e.reason ?: e.message)
            clientController.status = RtspClientStatus.ERROR
            return
        }
        val sinks = mediaSinks(mode, serverController, clientController)
        try {
            attachStream(
                capture, sinks, settings,
                wantsMicrophone = audioPermissionGranted && settings.enableMic,
                wantsDeviceAudio = audioPermissionGranted && settings.enableDeviceAudio
            ) { clientController?.beginVideoReconfigure() }
        } catch (cause: Throwable) {
            XLog.w(getLog("joinStream", "Stream pipeline failed"), cause)
            sessionAnalyticsTracker.onStartFailed(StartFailGroup.FATAL)
            processEvent(InternalEvent.Error(cause.toVideoPipelineError()))
            return
        }
        onCaptureStarted(mode, serverController, clientController, clientRtspUrl, capture.stream?.audioEncoder != null)
        service.setCaptureOnly(false)
        XLog.i(getLog("joinStream", "LIFETIME stream joined the recording's capture. mode=$mode $capture"))
    }

    /** RtspEvent.StartProjection for a recording start: the capture at full size and the recorder on it, no network side. */
    private suspend fun startProjectionForRecording(event: RtspEvent.StartProjection) {
        val audioPermissionGranted =
            ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        projectionState.pendingStartAttemptId = null
        projectionState.foregroundPreflightStartAttemptId = null
        XLog.i(getLog("StartProjection", "SP_TRACE route=preflight_v1 stage=async_start startAttemptId=${event.startAttemptId} purpose=recording hasAudioPermission=$audioPermissionGranted cachedIntent=${projectionState.cachedIntent != null}"))
        val startProjection = {
            projectionCoordinator.startProjection(event.intent) { _, mediaProjection, audioCaptureAllowed, isStartupStillValid ->
                val capture = buildScreenCapture(mediaProjection, audioCaptureAllowed, isStartupStillValid, forRecording = true)
                    ?: return@startProjection false
                onScreenCaptureStarted(capture, event.intent)
                true
            }
        }
        val startResult = if (event.foregroundStartProcessed) {
            event.foregroundStartError?.let { projectionCoordinator.asForegroundStartResult(it) } ?: startProjection()
        } else {
            // Still marked as a recording start: the foreground notification is the record-only one.
            projectionCoordinator.startForegroundForProjection(audioPermissionGranted)
                ?.let { projectionCoordinator.asForegroundStartResult(it) } ?: startProjection()
        }
        projectionState.pendingStartForRecording = false
        XLog.i(getLog("StartProjection", "SP_TRACE route=preflight_v1 stage=result purpose=recording status=${startResult.javaClass.simpleName} startAttemptId=${event.startAttemptId}"))

        when (startResult) {
            is ProjectionCoordinator.StartResult.Started -> {
                val capture = projectionState.active ?: return recordingController.abortStarting(RecordingError.CAPTURE_LOST)
                startRecordingOn(capture, reason = "RecordingStartProjection")
            }

            is ProjectionCoordinator.StartResult.Interrupted -> {
                if (startResult.cachedIntentAction == ProjectionCoordinator.CachedIntentAction.INVALIDATE) projectionState.cachedIntent = null
                recordingController.abortStarting(null)
                XLog.i(getLog("StartProjection", "Interrupted. purpose=recording"), startResult.cause)
                stopStream(stopServer = false, stopReason = "StartProjectionInterrupted")
            }

            ProjectionCoordinator.StartResult.Busy -> {
                recordingController.abortStarting(null)
                XLog.w(getLog("StartProjection", "Busy. purpose=recording"))
            }

            is ProjectionCoordinator.StartResult.Blocked, is ProjectionCoordinator.StartResult.Fatal -> {
                val cause = startResult.cause ?: error("Missing cause for failed start result")
                if (startResult.cachedIntentAction == ProjectionCoordinator.CachedIntentAction.INVALIDATE) projectionState.cachedIntent = null
                recordingController.abortStarting(RecordingError.CAPTURE_LOST)
                when {
                    startResult.failureReason == ProjectionCoordinator.FailureReason.PROJECTION_ACQUIRE_REJECTED -> {
                        currentError = RtspError.ProjectionAcquireRejected(cause)
                        stopStream(stopServer = false, stopReason = "ProjectionAcquireRejected")
                    }

                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && audioPermissionGranted && cause is SecurityException -> {
                        currentError = RtspError.AudioStartBlocked(cause)
                        stopStream(stopServer = false, stopReason = "AudioStartBlocked")
                    }

                    startResult is ProjectionCoordinator.StartResult.Blocked -> currentError = RtspError.ScreenCaptureStartBlocked(cause)

                    else -> stopStream(stopServer = false, stopReason = "StartProjectionFailed")
                }
                XLog.w(getLog("StartProjection", "Failed. purpose=recording result=${startResult.javaClass.simpleName}"), cause)
            }
        }
    }

    /** InternalEvent.StartRecording. The module called markStarting(): this ends in beginSession or abortStarting. */
    private suspend fun onStartRecording(reason: String) {
        if (recordingController.state.value != RecordingState.Starting) {
            XLog.i(getLog("StartRecording", "Not starting (${recordingController.state.value}). Ignoring. reason=$reason"))
            return
        }
        if (!settingsLoaded || initializedMode == null) {
            XLog.i(getLog("StartRecording", "Settings are not initialized yet. reason=$reason"))
            return recordingController.abortStarting(null)
        }
        val capture = projectionState.active
        val decision = CaptureLifetime.decide(capture?.holders ?: CaptureHolders.NONE, CaptureLifetime.Event.StartRecording)
        XLog.i(getLog("StartRecording", "LIFETIME reason=$reason decision=$decision capture=$capture"))
        when {
            capture != null && decision.attachRecorder -> startRecordingOn(capture, reason)
            decision.startCapture && projectionState.pendingStartAttemptId != null -> {
                XLog.i(getLog("StartRecording", "Another start is pending id=${projectionState.pendingStartAttemptId}. Not starting."))
                recordingController.abortStarting(null)
            }

            decision.startCapture -> startCaptureForRecording()
            else -> recordingController.abortStarting(null)
        }
    }

    /** Row "nothing -> start recording": consent (or the cached one), or the grabber; no controller, no URL needed. */
    private suspend fun startCaptureForRecording() {
        val usbGrabberSource = appSettings.data.value.videoSource == VideoSourceType.USB_GRABBER
        val audioPermissionGranted =
            ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        projectionState.pendingStartForRecording = true
        projectionState.pendingStartAttemptId = Uuid.random().toString()
        val startAttemptId = projectionState.pendingStartAttemptId!!
        XLog.i(getLog("StartRecording", "LIFETIME capture start for recording id=$startAttemptId grabber=$usbGrabberSource cachedIntent=${projectionState.cachedIntent != null}"))

        if (usbGrabberSource) return startUsbGrabber(startAttemptId, wantsMicrophone = audioPermissionGranted)

        projectionState.cachedIntent?.let {
            check(Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) { "StartRecording: UPSIDE_DOWN_CAKE" }
            projectionState.waitingForPermission = false
            XLog.i(getLog("StartRecording", "SP_TRACE route=service_cached_permission stage=dispatch_source source=recording startAttemptId=$startAttemptId"))
            try {
                RtspModuleService.dispatchProjectionIntent(service, startAttemptId, it)
            } catch (cause: Throwable) {
                if (!cause.isStreamingModuleStartBlocked()) throw cause
                projectionState.pendingStartAttemptId = null
                projectionState.waitingForPermission = false
                projectionState.pendingStartForRecording = false
                recordingController.abortStarting(RecordingError.CAPTURE_LOST)
                currentError = RtspError.ScreenCaptureStartBlocked(cause)
                XLog.w(getLog("StartRecording", "Cached projection dispatch blocked. startAttemptId=$startAttemptId"), cause)
            }
        } ?: run {
            projectionState.waitingForPermission = true
            XLog.i(getLog("Permission", "MP_UI request id=$startAttemptId source=recording"))
        }
    }

    /** InternalEvent.StopRecording: rows "... -> stop recording", or a recording start cancelled before its capture came up. */
    private suspend fun onStopRecording(reason: String) {
        val capture = projectionState.active
        if (capture?.recording != null) {
            XLog.i(getLog("StopRecording", "LIFETIME reason=$reason capture=$capture"))
            return endRecording(capture, error = null, reason = reason)
        }
        if (projectionState.pendingStartAttemptId != null && projectionState.pendingStartForRecording) {
            XLog.i(getLog("StopRecording", "LIFETIME recording start cancelled. reason=$reason"))
            recordingController.abortStarting(null)
            // Now an ordinary pending start: stopStream ends the consent wait or the grabber open and the foreground.
            projectionState.pendingStartForRecording = false
            return stopStream(stopServer = false, stopReason = reason, scope = StopScope.STREAM)
        }
        XLog.d(getLog("StopRecording", "Not recording. reason=$reason"))
        recordingController.abortStarting(null)
    }

    /**
     * Rows "nothing / stream -> start recording": the recorder joins [capture]. RecordingController ends in Recording
     * or, on any failure, in Idle(error); a capture nobody needs afterwards is released.
     */
    private suspend fun startRecordingOn(capture: ActiveCapture, reason: String) {
        val settings = effectiveSettings()
        val audioPermissionGranted =
            ContextCompat.checkSelfPermission(service, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val micAllowed = CaptureLifetime.recordingMicAllowed(audioPermissionGranted, Build.VERSION.SDK_INT, capture.audioForegroundService)
        val micMuted = CaptureLifetime.recordingMicMuted(settings.enableMic, settings.muteMic)
        val attachment = RecordingAttachment()
        val session = try {
            recordingController.beginSession(micAllowed, micMuted) { error -> sendEvent(InternalEvent.RecordingEnded(attachment, error)) }
        } catch (cause: Throwable) {
            XLog.e(getLog("startRecording", "beginSession: ${cause.message}"), cause)
            recordingController.abortStarting(RecordingError.WRITE)
            null
        }
        if (session == null) {
            XLog.w(getLog("startRecording", "LIFETIME recorder not started: ${recordingController.state.value} reason=$reason $capture"))
            if (!capture.holders.any) stopStream(stopServer = false, stopReason = reason, scope = StopScope.STREAM)
            return
        }
        attachment.session = session
        capture.recording = attachment
        recordingSession = session
        XLog.i(getLog("startRecording", "LIFETIME recorder attached micAllowed=$micAllowed micMuted=$micMuted reason=$reason $capture"))

        try {
            resizeForHolders(capture)
        } catch (cause: Throwable) {
            XLog.e(getLog("startRecording", "Capture resize failed"), cause)
            sendEvent(InternalEvent.Error(cause.toVideoReconfigureError(), stopReason = "CaptureFatal"))
            return
        }
        openRecordingInput(capture, attachment)
        service.setCaptureOnly(capture.stream == null, noSound = recordingWithoutSound())
    }

    // Read when the record-only notification is shown; a later change of the session's audio does not re-emit it.
    private fun recordingWithoutSound(): Boolean =
        (recordingController.state.value as? RecordingState.Recording)?.audio == RecordingAudio.UNAVAILABLE

    /** The recording's next file: its encoder input at the capture's size, drawn into by the renderer. A failure ends the recording only. */
    private fun openRecordingInput(capture: ActiveCapture, attachment: RecordingAttachment) {
        val input = try {
            attachment.session.openVideo(capture.captureWidth, capture.captureHeight, capture.recordingFps, repeatPreviousFrame = false)
        } catch (cause: Throwable) {
            XLog.w(getLog("openRecordingInput", "openVideo: ${cause.message}"), cause)
            sendEvent(InternalEvent.RecordingEnded(attachment, (cause as? RecordingException)?.error ?: RecordingError.ENCODER))
            return
        }
        attachment.output = try {
            capture.renderer.addOutput(
                "record", input.surface, input.width, input.height, input.fps, primary = false, presentationTime = true
            ) { cause ->
                XLog.w(getLog("EglRenderer.recordOutput", cause.message), cause)
                sendEvent(InternalEvent.RecordingEnded(attachment, RecordingError.ENCODER))
            }
        } catch (cause: Throwable) {
            XLog.w(getLog("openRecordingInput", "Renderer output: ${cause.message}"), cause)
            sendEvent(InternalEvent.RecordingEnded(attachment, RecordingError.ENCODER))
            return
        }
        XLog.i(getLog("openRecordingInput", "LIFETIME record output ${input.width}x${input.height}@${input.fps} capture=${capture.captureWidth}x${capture.captureHeight}"))
    }

    /**
     * Stops drawing into the recording, then ends it with [error] (null: the user's stop). The writer finalizes the file after this
     * returns (RecordingState.Stopping until then).
     */
    private fun detachRecorder(capture: ActiveCapture, error: RecordingError?) {
        val attachment = capture.recording ?: return
        capture.recording = null
        recordingSession = null
        attachment.output?.let { capture.renderer.removeOutput(it) }
        attachment.output = null
        val startMs = SystemClock.elapsedRealtime()
        runCatching { attachment.session.stop(error) }
            .onFailure { XLog.e(getLog("detachRecorder", "stop: ${it.message}"), it) }
        XLog.i(
            getLog(
                "detachRecorder",
                "LIFETIME recorder detached error=$error stopMs=${SystemClock.elapsedRealtime() - startMs} state=${recordingController.state.value} $capture"
            )
        )
    }

    /** Rows "... -> stop recording" and the recorder's own end: a stream goes on, a capture nobody needs is released. */
    private suspend fun endRecording(capture: ActiveCapture, error: RecordingError?, reason: String) {
        val event = if (error == null) CaptureLifetime.Event.StopRecording else CaptureLifetime.Event.RecordingEnded
        val decision = CaptureLifetime.decide(capture.holders, event)
        XLog.i(getLog("endRecording", "LIFETIME error=$error reason=$reason decision=$decision"))
        if (!decision.detachRecorder) return
        detachRecorder(capture, error)
        if (decision.releaseCapture) return stopStream(stopServer = false, stopReason = reason, scope = StopScope.STREAM)
        try {
            resizeForHolders(capture)
        } catch (cause: Throwable) {
            XLog.e(getLog("endRecording", "Capture resize failed"), cause)
            sendEvent(InternalEvent.Error(cause.toVideoReconfigureError(), stopReason = "CaptureFatal"))
        }
    }

    /** Gives a screen capture [width] x [height]; a grabber keeps its own size. Throws when the VirtualDisplay cannot follow. */
    private fun resizeCapture(capture: ActiveCapture, width: Int, height: Int, path: CaptureResizePath) {
        val source = capture.source as? CaptureSource.Screen ?: return
        if (capture.captureWidth == width && capture.captureHeight == height) return
        val densityDpi = service.resources.displayMetrics.densityDpi
        val oldSurface = capture.captureSurface
        val startMs = SystemClock.elapsedRealtime()
        when (path) {
            CaptureResizePath.SWAP_SURFACE -> {
                source.detach(oldSurface)
                capture.renderer.replaceInput(width, height)
                val newSurface = Surface(capture.renderer.inputSurfaceTexture)
                capture.captureSurface = newSurface
                source.attach(newSurface, width, height, densityDpi)
            }

            CaptureResizePath.RECREATE -> {
                capture.renderer.resizeInput(width, height)
                val newSurface = Surface(capture.renderer.inputSurfaceTexture)
                capture.captureSurface = newSurface
                source.recreate(newSurface, width, height, densityDpi)
            }
        }
        runCatching { oldSurface.release() }
        XLog.i(
            getLog(
                "resizeCapture",
                "LIFETIME capture ${capture.captureWidth}x${capture.captureHeight} -> ${width}x$height path=$path " +
                        "sdk=${Build.VERSION.SDK_INT} ms=${SystemClock.elapsedRealtime() - startMs}"
            )
        )
        capture.captureWidth = width
        capture.captureHeight = height
    }

    /** The size the capture's holders need now: the stream's alone, the full source with a recording. Throws like [resizeCapture]. */
    private fun resizeForHolders(capture: ActiveCapture) {
        val streamSize = capture.stream?.let { it.videoEncoder.width to it.videoEncoder.height }
        val (width, height) = CaptureLifetime.captureSize(capture.recording != null, streamSize, capture.sourceWidth to capture.sourceHeight)
        resizeCapture(capture, width, height, CaptureLifetime.resizePath(Build.VERSION.SDK_INT, streamOnly = false))
    }

    /**
     * The captured source changed size (rotation, captured content). A stream alone takes the path it always took:
     * its encoder restarts at the new size and the VirtualDisplay gets a fresh surface. With a recording, the capture
     * follows the full size and the recording starts its next file. Throws [CaptureResizeFailure] when the capture
     * itself fails; anything else thrown is the stream encoder's.
     */
    private fun onSourceResized(capture: ActiveCapture, sourceWidth: Int, sourceHeight: Int) {
        val settings = effectiveSettings()
        capture.sourceWidth = sourceWidth
        capture.sourceHeight = sourceHeight
        val stream = capture.stream
        val recording = capture.recording
        val streamTarget = stream?.let { streamGeometry(capture, settings) }
        val streamChanges = stream != null && streamTarget != null &&
                (streamTarget.width != stream.videoEncoder.width || streamTarget.height != stream.videoEncoder.height)
        val (captureWidth, captureHeight) = CaptureLifetime.captureSize(
            recording != null, streamTarget?.let { it.width to it.height }, sourceWidth to sourceHeight
        )
        val captureChanges = captureWidth != capture.captureWidth || captureHeight != capture.captureHeight
        if (!streamChanges && !captureChanges) return
        XLog.i(getLog("onSourceResized", "LIFETIME source ${sourceWidth}x$sourceHeight stream=$streamTarget capture=${captureWidth}x$captureHeight $capture"))

        if (stream != null && streamChanges) {
            stream.onVideoReconfigureStart()
            capture.renderer.removeOutput(stream.output)
            stream.videoEncoder.stop()
        }
        val reopenRecording = recording != null && captureChanges
        if (recording != null && reopenRecording) {
            recording.output?.let { capture.renderer.removeOutput(it) }
            recording.output = null
            runCatching { recording.session.closeVideo() }
                .onFailure { XLog.w(getLog("onSourceResized", "closeVideo: ${it.message}"), it) }
        }

        try {
            resizeCapture(capture, captureWidth, captureHeight, CaptureLifetime.resizePath(Build.VERSION.SDK_INT, streamOnly = recording == null))
        } catch (cause: Throwable) {
            throw CaptureResizeFailure(cause)
        }

        if (recording != null && reopenRecording) openRecordingInput(capture, recording)

        if (stream != null && streamTarget != null && streamChanges) {
            stream.videoEncoder.prepare(streamTarget.width, streamTarget.height, streamTarget.fps, streamTarget.bitRate)
            stream.bitRate = streamTarget.bitRate
            val encoderSurface = stream.videoEncoder.inputSurface ?: throw IllegalStateException("VideoEncoder input surface is null")
            stream.videoEncoder.start()
            stream.output = capture.renderer.addStreamOutput(encoderSurface, streamTarget.width, streamTarget.height, streamTarget.fps, ::onStreamOutputError)
            clientController?.onVideoEncoderPrepared()
        }
    }

    /** Bookkeeping once frames flow, shared by the projection and the USB grabber start paths. */
    private suspend fun onCaptureStarted(
        mode: RtspSettings.Values.Mode,
        serverController: RtspServerController?,
        clientController: RtspClientController?,
        clientRtspUrl: RtspUrl?,
        audioEnabledForSession: Boolean
    ) {
        when (mode) {
            RtspSettings.Values.Mode.SERVER -> serverController?.start(coroutineScope)

            RtspSettings.Values.Mode.CLIENT -> {
                val onlyVideo = audioCaptureDisabled || !audioEnabledForSession
                clientController?.startClient(clientRtspUrl!!, onlyVideo)
                projectionState.lastVideoParams?.let { clientController?.setVideoParams(it) }
                clientController?.setAudioParams(projectionState.lastAudioParams)
                clientController?.connect()
                sessionLocks.acquire(this@RtspStreamingService)
            }
        }
        currentError = null
        sessionAnalyticsTracker.onStarted(currentActiveConsumersCount())
    }

    /**
     * USB grabber start, step 1 (RTSP-HT). The grabber needs no MediaProjection, so instead of the consent
     * round trip the service promotes itself to the foreground and opens the device. open() can take
     * seconds (USB permission dialog, first frame), so it runs as a coroutine that leaves RTSP-HT free and
     * reports back through [InternalEvent.UsbGrabberOpened]; until then pendingStartAttemptId keeps the
     * module busy exactly like a pending consent does, and stopStream cancels the open.
     */
    private suspend fun startUsbGrabber(startAttemptId: String, wantsMicrophone: Boolean) {
        val forRecording = projectionState.pendingStartForRecording
        val microphoneAllowed = try {
            startUsbGrabberForeground(wantsMicrophone, captureOnly = forRecording)
        } catch (cause: Throwable) {
            XLog.w(getLog("startUsbGrabber", "Foreground start failed. startAttemptId=$startAttemptId recording=$forRecording"), cause)
            if (forRecording) {
                projectionState.pendingStartForRecording = false
                recordingController.abortStarting(RecordingError.CAPTURE_LOST)
            }
            return stopOnUsbGrabberFailure(RtspError.UnknownError(cause), StartFailGroup.BLOCKED)
        }
        // Read at start like the source itself: a change in Settings applies to the next start.
        val preferredResolution = UsbGrabberResolution.parse(appSettings.data.value.usbGrabberResolution)
        val grabber = UsbGrabberSource(service.applicationContext)
        usbGrabber = grabber
        XLog.i(getLog("startUsbGrabber", "Opening. startAttemptId=$startAttemptId microphone=$microphoneAllowed resolution=${preferredResolution ?: "auto"}"))
        usbGrabberOpenJob = coroutineScope.launch {
            val result = runCatching {
                grabber.open(preferredResolution) { error -> sendEvent(InternalEvent.UsbGrabberLost(grabber, error)) }
            }
            // A cancelled open belongs to a start that stopStream already ended; it closes the device itself.
            if (isActive) sendEvent(InternalEvent.UsbGrabberOpened(startAttemptId, grabber, result, microphoneAllowed))
        }
    }

    /**
     * Foreground promotion for a grabber session: connectedDevice instead of mediaProjection, plus microphone
     * when the session wants the mic. The microphone type is a while-in-use one that Android refuses with a
     * SecurityException for a start from the background (the bubble); that retries without it and the
     * session runs without audio. Returns whether the microphone may be captured. Anything else propagates.
     */
    private fun startUsbGrabberForeground(wantsMicrophone: Boolean, captureOnly: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            service.startForeground(0, captureOnly)
            return wantsMicrophone
        }
        if (wantsMicrophone && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                service.startForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, captureOnly)
                return true
            } catch (cause: SecurityException) {
                XLog.w(getLog("startUsbGrabberForeground", "Microphone type refused, streaming without audio: ${cause.message}"))
            }
        }
        service.startForeground(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, captureOnly)
        // Before R a foreground service needs no type to record the microphone.
        return wantsMicrophone && Build.VERSION.SDK_INT < Build.VERSION_CODES.R
    }

    /**
     * USB grabber start, step 2 (RTSP-HT): frames can flow, so build the capture around the grabber - at the device's
     * own size, never the screen's - and on it the stream (with the microphone as the only possible audio source) or
     * the recording. No ResizeConflateActor, no componentCallbacks and no cached Intent.
     */
    private suspend fun startUsbGrabberPipeline(
        grabber: UsbGrabberSource, format: UsbGrabberFormat, microphoneAllowed: Boolean, forRecording: Boolean
    ) {
        val settings = effectiveSettings()
        val modeLocal = settings.mode
        val serverController = if (modeLocal == RtspSettings.Values.Mode.SERVER) serverController else null
        val clientController = if (modeLocal == RtspSettings.Values.Mode.CLIENT) clientController else null
        var clientRtspUrl: RtspUrl? = null
        if (!forRecording) {
            val videoEncoderInfo = selectedVideoEncoderInfo
            val controllerReady = when (modeLocal) {
                RtspSettings.Values.Mode.SERVER -> serverController?.isActive == true
                RtspSettings.Values.Mode.CLIENT -> clientController != null
            }
            if (videoEncoderInfo == null || !controllerReady) {
                XLog.i(getLog("startUsbGrabberPipeline", "Not ready. mode=$modeLocal videoReady=${videoEncoderInfo != null} controllerReady=$controllerReady"))
                sessionAnalyticsTracker.onStartAborted()
                stopStream(stopServer = false, stopReason = "UsbGrabberNotReady")
                return
            }

            clientRtspUrl = if (clientController == null) null else try {
                RtspUrl.parse(settings.serverAddress)
            } catch (e: URISyntaxException) {
                XLog.w(getLog("startUsbGrabberPipeline", "Bad RTSP URL: ${LogSafe.url(settings.serverAddress)}"), e)
                sessionAnalyticsTracker.onStartFailed(StartFailGroup.UNKNOWN)
                stopStream(stopServer = true, stopReason = "UsbGrabberInvalidRtspUrl")
                currentError = RtspError.ClientError.Failed(e.reason ?: e.message)
                clientController.status = RtspClientStatus.ERROR
                return
            }
        }

        // The grabber's renderer also feeds the on-screen preview: this renderer must never hold it back. Its input
        // has the grabber's native frame size, so the only scaling is the renderer's GL pass.
        val renderer = createRenderer(format.width, format.height, latchEveryFrame = true)
        val capture = try {
            val surface = Surface(renderer.inputSurfaceTexture)
            try {
                grabber.attachSurface(surface)
            } catch (cause: Throwable) {
                surface.release()
                throw cause
            }
            ActiveCapture(
                source = CaptureSource.UsbGrabber(grabber),
                renderer = renderer,
                captureSurface = surface,
                captureWidth = format.width,
                captureHeight = format.height,
                sourceWidth = format.width,
                sourceHeight = format.height,
                sourceFps = format.fps,
                deviceConfiguration = Configuration(service.resources.configuration),
                audioForegroundService = microphoneAllowed
            )
        } catch (cause: Throwable) {
            XLog.w(getLog("startUsbGrabberPipeline", "Capture failed"), cause)
            renderer.stop()
            if (forRecording) recordingController.abortStarting(RecordingError.CAPTURE_LOST)
            return stopOnUsbGrabberFailure(RtspError.UnknownError(cause), StartFailGroup.FATAL)
        }
        XLog.i(getLog("startUsbGrabberPipeline", "LIFETIME capture up for ${if (forRecording) "recording" else "stream"}: $capture audioFgs=$microphoneAllowed"))

        if (forRecording) {
            projectionState.active = capture
            startRecordingOn(capture, reason = "UsbGrabberRecordingStart")
            return
        }

        val sinks = mediaSinks(modeLocal, serverController, clientController)
        try {
            attachStream(capture, sinks, settings, wantsMicrophone = microphoneAllowed, wantsDeviceAudio = false) {
                clientController?.beginVideoReconfigure()
            }
        } catch (cause: Throwable) {
            XLog.w(getLog("startUsbGrabberPipeline", "Video pipeline failed"), cause)
            capture.stop(projectionCallback)
            return stopOnUsbGrabberFailure(RtspError.UnknownError(cause), StartFailGroup.FATAL)
        }
        projectionState.active = capture
        val stream = capture.stream!!
        onCaptureStarted(modeLocal, serverController, clientController, clientRtspUrl, stream.audioEncoder != null)
        XLog.i(
            getLog(
                "startUsbGrabberPipeline",
                "Started. mode=$modeLocal grabber=${format.width}x${format.height}@${format.fps} " +
                        "encoded=${stream.videoEncoder.width}x${stream.videoEncoder.height}@${stream.videoEncoder.fps} mic=${stream.micCaptureActive}"
            )
        )
    }

    /**
     * Ends a grabber start or session exactly as [InternalEvent.Error] does - stopStream also closes the
     * device - and leaves a blocking, visible module error. Never a reconnect: the reducer only ever sees
     * RtspClient transport failures, and stopStream drives it back to Idle. Only the loss of a grabber
     * passes its own [stopReason]; open/foreground/pipeline failures stay "InternalError".
     */
    private suspend fun stopOnUsbGrabberFailure(error: RtspError, startFailGroup: StartFailGroup, stopReason: String = "InternalError") {
        sessionAnalyticsTracker.onStartFailedIfPending(startFailGroup)
        processEvent(InternalEvent.Error(error, stopReason))
    }

    // Inline Only
    @Suppress("NOTHING_TO_INLINE")
    private inline fun currentActiveConsumersCount(): Int {
        val serverConsumers = serverController?.statsSnapshot?.count { it.lastSentAtMs > 0L } ?: 0
        val clientConsumers = if (clientController?.status == RtspClientStatus.ACTIVE) 1 else 0
        return maxOf(serverConsumers, clientConsumers)
    }

    private fun showAudioCaptureIssueToastOnce() {
        if (audioIssueToastShown) return
        audioIssueToastShown = true
        mainHandler.post { Toast.makeText(service, R.string.rtsp_audio_capture_issue_detected, Toast.LENGTH_LONG).show() }
    }

    private fun Throwable.toVideoPipelineError(): RtspError.UnknownError =
        if (this is MediaCodec.CodecException) RtspError.VideoCodecError(this)
        else RtspError.VideoRendererError(this)

    private fun Throwable.toVideoReconfigureError(): RtspError.UnknownError = RtspError.VideoReconfigureError(this)

    private fun Throwable.toAudioPipelineError(): RtspError.UnknownError =
        if (this is MediaCodec.CodecException) RtspError.AudioCodecError(this)
        else RtspError.UnknownError(this)

    private fun UsbGrabberError.toRtspError(): RtspError.UsbGrabberFailure =
        RtspError.UsbGrabberFailure(this, UsbGrabberSource.errorMessageRes(this))
}

/** The stream encoder's input: drawn at its own fps, made current for the latch, stamped by the encoder itself. */
private fun EglRenderer.addStreamOutput(surface: Surface, width: Int, height: Int, fps: Int, onError: (Throwable) -> Unit): EglRenderer.Output =
    addOutput("stream", surface, width, height, fps, primary = true, presentationTime = false, onError = onError)
