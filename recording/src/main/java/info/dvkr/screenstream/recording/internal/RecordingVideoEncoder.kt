package info.dvkr.screenstream.recording.internal

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Surface
import androidx.annotation.RequiresApi
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.DiagnosticStats
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.recording.RecordingError
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** H.264 from a Surface, asynchronous MediaCodec on its own thread; every output buffer is copied to [Output.onSample]. */
@RequiresApi(Build.VERSION_CODES.O)
internal class RecordingVideoEncoder private constructor(
    info: MediaCodecInfo,
    requestedWidth: Int,
    requestedHeight: Int,
    requestedFps: Int,
    repeatPreviousFrame: Boolean,
    private val output: Output,
) : EngineVideo {
    internal interface Output {
        fun onFormat(format: MediaFormat)
        fun onSample(sample: EncodedSample)
        fun onError(cause: Throwable)
    }

    internal companion object {
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private val SOFTWARE_PREFIXES = listOf("OMX.google.", "c2.android.", "c2.google.")

        /** Hardware encoders first; the next candidate is tried when one refuses the configuration. @throws RecordingFailure ENCODER */
        fun create(width: Int, height: Int, fps: Int, repeatPreviousFrame: Boolean, output: Output): RecordingVideoEncoder {
            val candidates = runCatching { avcEncoders() }.getOrElse {
                throw RecordingFailure(RecordingError.ENCODER, "MediaCodecList: ${it.message}", it)
            }
            if (candidates.isEmpty()) throw RecordingFailure(RecordingError.ENCODER, "No H.264 encoder")
            var lastCause: Throwable? = null
            for (info in candidates) {
                try {
                    return RecordingVideoEncoder(info, width, height, fps.coerceAtLeast(1), repeatPreviousFrame, output)
                } catch (cause: Throwable) {
                    lastCause = cause
                    XLog.w(getLog("create", "${info.name} refused ${width}x$height@$fps: ${cause.message}"), cause)
                }
            }
            throw RecordingFailure(RecordingError.ENCODER, "No H.264 encoder accepted ${width}x$height@$fps", lastCause)
        }

        private fun avcEncoders(): List<MediaCodecInfo> =
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { info -> info.isEncoder && info.supportedTypes.any { it.equals(MIME, ignoreCase = true) } }
                .sortedBy { if (isHardware(it)) 0 else 1 }

        private fun isHardware(info: MediaCodecInfo): Boolean =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isHardwareAccelerated && info.isSoftwareOnly.not()
            else SOFTWARE_PREFIXES.none { info.name.startsWith(it, ignoreCase = true) }
    }

    override val width: Int
    override val height: Int
    override val fps: Int = requestedFps
    override val bitrate: Int
    override val inputSurface: Surface

    private val codec: MediaCodec
    private val thread = HandlerThread("RecordingVideoEncoder", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val endOfStream = CountDownLatch(1)

    @Volatile
    private var stopping = false

    init {
        var createdCodec: MediaCodec? = null
        try {
            val capabilities = info.getCapabilitiesForType(MIME)
            val video = checkNotNull(capabilities.videoCapabilities) { "No video capabilities" }
            val size = VideoParams.size(
                requestedWidth, requestedHeight, video.supportedWidths.upper, video.supportedHeights.upper
            ) { w, h -> video.isSizeSupported(w, h) } ?: error("No supported size for ${requestedWidth}x$requestedHeight")
            width = size.width
            height = size.height
            bitrate = VideoParams.bitrate(width, height, fps, video.bitrateRange.lower, video.bitrateRange.upper)

            val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, VideoParams.KEY_FRAME_INTERVAL_S)
                val vbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                if (capabilities.encoderCapabilities?.isBitrateModeSupported(vbr) == true) setInteger(MediaFormat.KEY_BITRATE_MODE, vbr)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                if (repeatPreviousFrame) setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, VideoParams.repeatPreviousFrameAfterUs(fps))
            }

            val codec = MediaCodec.createByCodecName(info.name)
            createdCodec = codec
            codec.setCallback(Callback(), Handler(thread.looper))
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
            this.codec = codec
            XLog.i(
                getLog(
                    "init", "${info.name} ${width}x$height (asked ${requestedWidth}x$requestedHeight) $fps fps " +
                            "$bitrate b/s repeat=$repeatPreviousFrame"
                )
            )
        } catch (cause: Throwable) {
            createdCodec?.let { runCatching { it.release() } }
            thread.quitSafely()
            throw cause
        }
    }

    override fun start() {
        codec.start()
    }

    override fun requestSyncFrame() {
        runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
            .onFailure { XLog.w(getLog("requestSyncFrame", it.message)) }
    }

    /** Drains to end of stream (bounded by [eosTimeoutMs]) and releases the codec. The caller has stopped drawing. */
    override fun stop(eosTimeoutMs: Long) {
        val signalled = runCatching { codec.signalEndOfInputStream() }
            .onFailure { XLog.w(getLog("stop", "signalEndOfInputStream: ${it.message}")) }
            .isSuccess
        if (signalled && endOfStream.await(eosTimeoutMs, TimeUnit.MILLISECONDS).not())
            XLog.w(getLog("stop", "No end of stream within $eosTimeoutMs ms"))
        stopping = true
        runCatching { codec.stop() }.onFailure { XLog.w(getLog("stop", "codec.stop: ${it.message}")) }
        runCatching { codec.release() }
        runCatching { inputSurface.release() }
        thread.quitSafely()
    }

    private inner class Callback : MediaCodec.Callback() {
        // Codec thread: encoded frames per 2 s, one debug RECENC line, while [DiagnosticStats] is on.
        private val statsOn = DiagnosticStats.enabled()
        private var windowStartNs = 0L
        private var windowFrames = 0

        private fun countFrame() {
            if (!statsOn) return
            val now = System.nanoTime()
            if (windowStartNs == 0L) windowStartNs = now
            windowFrames++
            if (now - windowStartNs < 2_000_000_000L) return
            XLog.d(getLog("Callback", "RECENC out=$windowFrames (%.1f fps)".format(windowFrames / ((now - windowStartNs) / 1e9))))
            windowStartNs = now
            windowFrames = 0
        }

        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    countFrame()
                    val source = codec.getOutputBuffer(index)
                    if (source != null) {
                        source.position(info.offset)
                        source.limit(info.offset + info.size)
                        val copy = ByteBuffer.allocateDirect(info.size).put(source)
                        copy.position(0)
                        val isKeyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        output.onSample(EncodedSample(copy, info.presentationTimeUs, isKeyFrame))
                    }
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) endOfStream.countDown()
            } catch (cause: Throwable) {
                if (stopping.not()) output.onError(cause)
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            XLog.e(getLog("onError", "${e.diagnosticInfo} transient=${e.isTransient} recoverable=${e.isRecoverable}"), e)
            if (stopping.not()) output.onError(e)
            endOfStream.countDown()
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            XLog.i(getLog("onOutputFormatChanged", "$format"))
            output.onFormat(format)
        }
    }
}
