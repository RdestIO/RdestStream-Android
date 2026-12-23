package info.dvkr.screenstream.webrtc.internal

import android.content.Context
import android.media.projection.MediaProjection
import androidx.window.layout.WindowMetricsCalculator
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.DiagnosticStats
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.WebRtcLibraryInit
import info.dvkr.screenstream.common.randomString
import info.dvkr.screenstream.usbgrabber.UsbGrabberFormat
import info.dvkr.screenstream.usbgrabber.UsbGrabberSource
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.HardwareVideoEncoderFactory
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpCapabilities
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.YuvConverter
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class LocalMediaStream(val id: String, val videoTrack: VideoTrack, val audioTrack: AudioTrack)

/**
 * The seam between [WebRtcProjectionManager] and whatever feeds its VideoSource: the screen
 * ([ScreenCapturerAndroid], MediaProjection -> VirtualDisplay) or the USB grabber ([UsbGrabberCapturer]).
 * Both render into a SurfaceTextureHelper texture and forward its frames to the CapturerObserver; starting
 * them differs per source, tearing them down does not.
 */
internal interface LocalVideoCapturer {
    fun stopCapture()
    fun dispose()
}

/**
 * Owns the WebRTC PeerConnectionFactory, EGL context and the capture + microphone pipeline.
 * Ported and simplified from the reference WebRtcProjection: screen (or USB grabber) video + optional
 * mic only. Device/internal-audio capture (AudioRecordDataCallback mixing) is intentionally dropped — it
 * needs a patched WebRTC runtime that this fork avoids.
 */
internal class WebRtcProjectionManager(private val serviceContext: Context) {

    private companion object {
        private val audioMediaConstraints = MediaConstraints().apply {
            optional.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            optional.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            optional.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
            optional.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            optional.add(MediaConstraints.KeyValuePair("googTypingNoiseDetection", "true"))
        }
    }

    private enum class AudioCodec { OPUS }
    private enum class VideoCodec(val priority: Int) { VP8(1), VP9(2), H265(3), H264(4); }

    private val rootEglBase: EglBase = EglBase.create()
    private val audioDeviceModule = JavaAudioDeviceModule.builder(serviceContext.applicationContext)
        .createAudioDeviceModule()

    internal val peerConnectionFactory: PeerConnectionFactory
    internal val videoCodecs: List<RtpCapabilities.CodecCapability>
    internal val audioCodecs: List<RtpCapabilities.CodecCapability>

    // ReentrantLock, not a monitor: a MediaProjection.Callback runs on the capturer's
    // SurfaceTextureHelper thread (ScreenCapturerAndroid registers it with surfaceTextureHelper.handler),
    // and start()/stop() hold this lock across ThreadUtils.invokeAtFrontUninterruptibly on exactly that
    // thread. A callback that WAITS for the lock therefore deadlocks both threads for the life of the
    // process (uninterruptible, and invokeAtFront cannot preempt a callback that is already running).
    // tryLock() in [changeCaptureFormat] is what makes the callback path non-blocking.
    private val lock = ReentrantLock()

    private var mediaProjection: MediaProjection? = null
    private var capturer: LocalVideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var audioSource: AudioSource? = null

    internal var localMediaStream: LocalMediaStream? = null
        private set
    // AtomicBoolean, not a plain @Volatile: the flag is written from two lock-free paths on the
    // SurfaceTextureHelper thread (MediaProjection.Callback.onStop and the onCaptureFatal lambda - see
    // the lock comment above) as well as from start()/stop() under the lock, and with a plain volatile
    // those writers lost updates: start() cleared the flag at its TAIL, i.e. after startCapture() had
    // already called mediaProjection.registerCallback, so a stop reported during startup was silently
    // overwritten with "running" - isStopped == false with a dead MediaProjection, and
    // changeCaptureFormat happily poking a capturer whose projection is gone. The flag is now cleared
    // exactly ONCE, in start(), BEFORE the callback can fire, and every later write only ever SETS it
    // ([markStopped] is a compareAndSet(false, true)), so no racing writer can un-stop it.
    // The flag belongs to the MediaProjection capture: [startUsbGrabber] never clears it (a lost grabber
    // reaches the service as UsbGrabberSource's onLost, on its event queue), so it stays set - and the
    // screen-only resize path stays a no-op - for the whole of a grabber session.
    private val stopped = AtomicBoolean(true)

    internal val isStopped: Boolean
        get() = stopped.get()
    internal var isRunning: Boolean = false
        private set

    init {
        XLog.d(getLog("init"))
        CaptureStats.enabled = DiagnosticStats.enabled()

        val initializationOptions = PeerConnectionFactory.InitializationOptions.builder(serviceContext.applicationContext)
            .createInitializationOptions()

        WebRtcLibraryInit.process.ensure { PeerConnectionFactory.initialize(initializationOptions) }

        peerConnectionFactory = PeerConnectionFactory.builder()
            .setOptions(PeerConnectionFactory.Options())
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(rootEglBase.eglBaseContext))
            // H264 High profile disabled -> Constrained Baseline (no B-frames), broadly compatible with MediaMTX.
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(rootEglBase.eglBaseContext, true, false))
            .setAudioDeviceModule(audioDeviceModule)
            .createPeerConnectionFactory()

        val hardwareSupportedCodecs = HardwareVideoEncoderFactory(rootEglBase.eglBaseContext, true, true)
            .supportedCodecs.map { it.name }

        // H264 sorts to the top (highest base priority, +10 when hardware backed).
        videoCodecs = peerConnectionFactory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
            .codecs.filter { it.isSupportedVideo() }.sortedByDescending { it.priority(it.name in hardwareSupportedCodecs) }

        audioCodecs = peerConnectionFactory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO)
            .codecs.filter { it.isSupportedAudio() }
    }

    private fun RtpCapabilities.CodecCapability.isSupportedVideo(): Boolean = VideoCodec.entries.any { it.name == name.uppercase() }
    private fun RtpCapabilities.CodecCapability.isSupportedAudio(): Boolean = AudioCodec.entries.any { it.name == name.uppercase() }
    private fun RtpCapabilities.CodecCapability.priority(isHardwareSupported: Boolean): Int =
        VideoCodec.entries.first { it.name == name.uppercase() }.let { if (isHardwareSupported) it.priority + 10 else it.priority }

    internal fun setMicrophoneMute(mute: Boolean) {
        XLog.d(getLog("setMicrophoneMute", "$mute"))
        audioDeviceModule.setMicrophoneMute(mute)
    }

    internal val eglContext: EglBase.Context
        get() = rootEglBase.eglBaseContext

    // Capture-side downscale factor (percent 1..100). Resolution is reduced at CAPTURE, not via the
    // encoder's scaleResolutionDownBy — the latter is reset by WebRTC on renegotiation and lets the
    // encoder revert to full screen resolution (stutter). Capturing smaller is deterministic.
    private var captureResizeFactor: Float = 100F

    // Guarded by lock. The full size of what is captured: the screen at start, then onCapturedContentResize (API 34+)
    // or a rotation while recording. The screen capture runs at this size while a recording is attached
    // ([fullSizeCapture]), at its stream size otherwise; the stream always gets the stream size (CaptureTap).
    private var contentSize: CaptureSize = CaptureSize(0, 0)
    private var fullSizeCapture: Boolean = false
    private var onContentResized: (() -> Unit)? = null

    @Volatile
    internal var captureTap: CaptureTap? = null
        private set

    private fun scaledCapture(content: CaptureSize): CaptureSize =
        scaledCaptureSize(content.width, content.height, captureResizeFactor)

    private fun captureSizeLocked(): CaptureSize = if (fullSizeCapture) contentSize else scaledCapture(contentSize)

    private fun applyContentLocked(content: CaptureSize) {
        contentSize = content
        captureTap?.setStreamSizes(content, scaledCapture(content))
    }

    internal fun screenSize(): CaptureSize =
        WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(serviceContext).bounds.let { CaptureSize(it.width(), it.height()) }

    /**
     * [fullSize]: capture at the screen size (a recording is attached) instead of the stream size. [onContentResized]
     * runs on the SurfaceTextureHelper thread after an API 34+ content resize was applied; it must only post.
     */
    internal fun start(
        mediaProjection: MediaProjection,
        videoResizeFactor: Float,
        fullSize: Boolean,
        onCaptureFatal: (Throwable) -> Unit,
        onContentResized: () -> Unit,
        isStartupStillValid: () -> Boolean
    ): Boolean = lock.withLock {
        XLog.d(getLog("start"))
        captureResizeFactor = videoResizeFactor
        fullSizeCapture = fullSize
        this.onContentResized = onContentResized

        val videoSource = peerConnectionFactory.createVideoSource(true)
        val audioSource = peerConnectionFactory.createAudioSource(audioMediaConstraints)

        val screenCapturer = ScreenCapturerAndroid(
            SurfaceTextureHelper.create(
                "ScreenStreamSurfaceTexture", rootEglBase.eglBaseContext, false, YuvConverter(), CaptureStats.holdMonitor
            ),
            object : MediaProjection.Callback() {
                override fun onStop() {
                    XLog.i(this@WebRtcProjectionManager.getLog("MediaProjection.Callback", "onStop"))
                    markStopped()             // no lock: this runs on the thread stop() blocks on
                }

                override fun onCapturedContentResize(width: Int, height: Int) {
                    XLog.v(this@WebRtcProjectionManager.getLog("MediaProjection.Callback", "onCapturedContentResize: $width x $height"))
                    changeCaptureFormat(width, height)
                }
            },
            onCaptureFatal = { cause ->
                // Also lock-free: on API < 34 ScreenCapturerAndroid raises this from inside its
                // invokeAtFrontUninterruptibly block, i.e. on the SurfaceTextureHelper thread, while the
                // thread that initiated the reconfigure still holds `lock`.
                markStopped()
                onCaptureFatal(cause)
            }
        )

        val screenSize = screenSize()
        contentSize = screenSize
        val tap = CaptureTap(videoSource.capturerObserver, StreamSizes(screenSize, scaledCapture(screenSize)))
        val (captureWidth, captureHeight) = captureSizeLocked()
        XLog.d(getLog("start", "capture ${captureWidth}x${captureHeight} (screen $screenSize, resize $captureResizeFactor%, full=$fullSize)"))
        // The ONE place [stopped] is cleared, and deliberately BEFORE startCapture() - which is what
        // registers the MediaProjection.Callback. From here on every write to the flag only sets it, so
        // a stop reported while the rest of this function runs is never lost.
        stopped.set(false)
        val captureStarted = try {
            screenCapturer.startCapture(
                mediaProjection, captureWidth, captureHeight, tap, isStartupStillValid
            )
        } catch (cause: Throwable) {
            stopped.set(true)     // keep the flag honest; the throw still propagates to the caller
            throw cause
        }
        if (!captureStarted) {
            XLog.i(getLog("start", "Capture start failed. Cleaning up."))
            stopped.set(true)
            screenCapturer.dispose()
            videoSource.dispose()
            audioSource.dispose()
            return false
        }
        if (!isStartupStillValid()) {
            XLog.i(getLog("start", "Startup invalidated after capture start."))
            stopped.set(true)
            screenCapturer.stopCapture()
            screenCapturer.dispose()
            videoSource.dispose()
            audioSource.dispose()
            return false
        }
        // The lost update this replaces: a MediaProjection.Callback that fired between startCapture()
        // and here has already marked the flag, and instead of clearing it again we unwind.
        if (isStopped) {
            XLog.i(getLog("start", "MediaProjection stopped during startup. Cleaning up."))
            screenCapturer.stopCapture()
            screenCapturer.dispose()
            videoSource.dispose()
            audioSource.dispose()
            return false
        }

        this.mediaProjection = mediaProjection
        publishLocalMediaStream(videoSource, audioSource, screenCapturer, tap)
        return true
    }

    /**
     * Reached from `MediaProjection.Callback.onCapturedContentResize`, which runs on the capturer's
     * SurfaceTextureHelper thread, with the new size of the captured content. It must NEVER wait for [lock]:
     * `stop()` holds the lock across `ScreenCapturerAndroid.stopCapture()`, which parks in
     * `ThreadUtils.invokeAtFrontUninterruptibly(surfaceTextureHelper.handler)` - on this very thread -
     * so waiting here freezes the module's HandlerThread forever (ANR when the teardown came from
     * `destroyService()` on the main thread). A busy lock means start()/stop()/reconfigureCapture() is in
     * flight, and a resize is best-effort, so dropping it is the correct answer: `stop()` tears the capture
     * down anyway and the next `start()` picks the current size up from `computeMaximumWindowMetrics`.
     */
    internal fun changeCaptureFormat(contentWidth: Int, contentHeight: Int) {
        if (!lock.tryLock()) {
            XLog.d(getLog("changeCaptureFormat", "Lock busy (start/stop in flight). Skipping $contentWidth x $contentHeight"))
            return
        }
        val notify = try {
            if (isStopped || !isRunning) return
            if (contentWidth <= 0 || contentHeight <= 0) return
            val screenCapturer = capturer as? ScreenCapturerAndroid ?: return
            val content = CaptureSize(contentWidth, contentHeight)
            if (content == contentSize) return
            applyContentLocked(content)
            val size = captureSizeLocked()
            XLog.d(getLog("changeCaptureFormat", "$size (content $contentWidth x $contentHeight, full=$fullSizeCapture)"))
            screenCapturer.changeCaptureFormat(size.width, size.height)
            onContentResized
        } finally {
            lock.unlock()
        }
        notify?.invoke()
    }

    internal fun stop() = lock.withLock {
        XLog.d(getLog("stop"))

        capturer?.stopCapture()
        capturer?.dispose()
        capturer = null
        captureTap = null
        onContentResized = null
        fullSizeCapture = false

        mediaProjection = null

        localMediaStream?.videoTrack?.dispose()
        localMediaStream?.audioTrack?.dispose()
        localMediaStream = null

        audioSource?.dispose()
        audioSource = null

        videoSource?.dispose()
        videoSource = null

        stopped.set(true)
        isRunning = false
    }

    /**
     * Sticky, lock-free "the capture is gone" mark, called from the SurfaceTextureHelper thread by both
     * `MediaProjection.Callback.onStop` and the `onCaptureFatal` lambda (one dying projection can raise
     * both). `compareAndSet(false, true)` rather than a plain write: it can only ever move the flag
     * towards "stopped", so no write from here or from `stop()` can be lost, and nothing but [start] -
     * once, before the callback is even registered - ever clears it.
     */
    private fun markStopped() {
        stopped.compareAndSet(false, true)
    }

    /**
     * Waiting twin of [changeCaptureFormat], for WEBRTC-HT only: recording start and stop, a rotation while
     * recording, a stream joining a recording. Waiting for [lock] is safe on that thread and only there: every
     * holder of the lock (start/stop/startUsbGrabber on WEBRTC-HT, destroy on main) finishes without waiting for
     * WEBRTC-HT, and the SurfaceTextureHelper thread, which ScreenCapturerAndroid.changeCaptureFormat waits for
     * inside invokeAtFrontUninterruptibly, never waits for the lock (its callbacks tryLock). Null arguments keep
     * the current value. Returns the capture size, or null when no screen capture runs or the resize failed.
     */
    internal fun reconfigureCapture(fullSize: Boolean, content: CaptureSize? = null, resizeFactor: Float? = null): CaptureSize? =
        lock.withLock {
            if (isStopped || !isRunning) return null
            val screenCapturer = capturer as? ScreenCapturerAndroid ?: return null
            fullSizeCapture = fullSize
            if (resizeFactor != null) captureResizeFactor = resizeFactor
            applyContentLocked(content ?: contentSize)
            val size = captureSizeLocked()
            XLog.i(getLog("reconfigureCapture", "$size (content $contentSize, full=$fullSize, resize $captureResizeFactor%)"))
            if (screenCapturer.changeCaptureFormat(size.width, size.height).not()) return null
            size
        }

    /** The screen capture's size and the size it captures from, or null when no screen capture runs. */
    internal fun screenCaptureSizes(): Pair<CaptureSize, CaptureSize>? = lock.withLock {
        if (isStopped || !isRunning || capturer !is ScreenCapturerAndroid) null else captureSizeLocked() to contentSize
    }

    /**
     * USB grabber twin of [start]: the same tracks on the same factory, a different capturer. No
     * MediaProjection, so no callback, no [stopped] write and no isStartupStillValid - the service calls
     * this from inside one WEBRTC-HT message, which nothing can interleave with (onLost only posts to its
     * queue). The VideoSource is NOT a screencast one: grabber frames are camera-like and get the normal
     * adaptation. Capture runs at the grabber's own size; [captureResizeFactor] is a screen setting.
     * Takes ownership of [source]: [stop] closes it, and so does this function when it returns false.
     */
    internal fun startUsbGrabber(source: UsbGrabberSource, format: UsbGrabberFormat): Boolean = lock.withLock {
        XLog.d(getLog("startUsbGrabber", "capture ${format.width}x${format.height}@${format.fps}"))

        val videoSource = peerConnectionFactory.createVideoSource(false)
        val audioSource = peerConnectionFactory.createAudioSource(audioMediaConstraints)

        // create() returns null when the helper's EGL setup fails.
        val surfaceTextureHelper = SurfaceTextureHelper.create("UsbGrabberSurfaceTexture", rootEglBase.eglBaseContext)
        if (surfaceTextureHelper == null) {
            XLog.w(getLog("startUsbGrabber", "SurfaceTextureHelper.create failed. Cleaning up."))
            source.close()
            videoSource.dispose()
            audioSource.dispose()
            return false
        }

        // The grabber's frames go to the stream at their own size: the tap only feeds the recorder.
        val grabberSize = CaptureSize(format.width, format.height)
        val tap = CaptureTap(videoSource.capturerObserver, StreamSizes(grabberSize, grabberSize))
        val grabberCapturer = UsbGrabberCapturer(surfaceTextureHelper, source)
        if (!grabberCapturer.startCapture(format.width, format.height, tap)) {
            XLog.i(getLog("startUsbGrabber", "Capture start failed. Cleaning up."))
            grabberCapturer.dispose()
            videoSource.dispose()
            audioSource.dispose()
            return false
        }

        publishLocalMediaStream(videoSource, audioSource, grabberCapturer, tap)
        return true
    }

    // Shared tail of both start paths, under the lock: the tracks every publisher attempt attaches to.
    private fun publishLocalMediaStream(videoSource: VideoSource, audioSource: AudioSource, capturer: LocalVideoCapturer, tap: CaptureTap) {
        val mediaStreamId = "ScreenStream#${randomString(8)}"
        localMediaStream = LocalMediaStream(
            mediaStreamId,
            peerConnectionFactory.createVideoTrack("VideoTrack@$mediaStreamId", videoSource),
            peerConnectionFactory.createAudioTrack("AudioTrack@$mediaStreamId", audioSource)
        )

        this.videoSource = videoSource
        this.audioSource = audioSource
        this.capturer = capturer
        captureTap = tap
        isRunning = true
        XLog.d(getLog("start", "MediaStreamId: $mediaStreamId"))
    }

    internal fun destroy() {
        XLog.d(getLog("destroy"))
        stop()
        peerConnectionFactory.dispose()
        rootEglBase.release()
        audioDeviceModule.release()
    }
}
