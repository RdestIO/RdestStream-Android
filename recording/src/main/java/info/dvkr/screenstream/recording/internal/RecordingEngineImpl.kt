package info.dvkr.screenstream.recording.internal

import android.media.MediaFormat
import android.os.Build
import androidx.annotation.RequiresApi
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingException
import info.dvkr.screenstream.recording.VideoInput

/**
 * One session: the audio capture lives for the whole session, a video encoder per openVideo/closeVideo, and one
 * writer thread for all files. Caller-thread methods are serialized by [lock] and wait for the codecs, never for
 * storage; the encoders and the writer report through [events] from their own threads.
 */
@RequiresApi(Build.VERSION_CODES.O)
internal class RecordingEngineImpl(
    private val factory: SegmentFactory<MediaFormat>,
    firstTarget: SegmentTarget<MediaFormat>,
    micAllowed: Boolean,
    micMuted: Boolean,
    private val events: EngineEvents,
    private val parts: EngineParts,
) : RecordingEngine {

    private companion object {
        private const val VIDEO_EOS_TIMEOUT_MS = 1_500L
        private const val AUDIO_STOP_TIMEOUT_MS = 1_000L
    }

    private val lock = Any()

    // Guarded by lock.
    private var nextTarget: SegmentTarget<MediaFormat>? = firstTarget
    private var finished = false

    @Volatile
    private var video: EngineVideo? = null

    @Volatile
    private var audioCapture: EngineAudio? = null

    @Volatile
    private var audioFailed = false

    @Volatile
    private var micMuted: Boolean = micMuted

    override val audio: RecordingAudio
        get() {
            val capture = audioCapture
            return AudioPolicy.state(track = capture != null && audioFailed.not(), mic = capture?.micLive == true, muted = micMuted)
        }

    private val routerListener = object : SegmentRouter.Listener {
        override fun requestSyncFrame() {
            video?.requestSyncFrame()
        }

        override fun onSegmentStarted(index: Int) {
            events.onSegmentStarted(index)
        }

        override fun onAudioGivenUp() {
            audioFailed = true
            audioCapture?.requestStop()
            events.onAudioChanged(audio)
        }

        override fun onFailed(error: RecordingError) {
            events.onFailed(error)
        }
    }

    private val videoOutput = object : RecordingVideoEncoder.Output {
        override fun onFormat(format: MediaFormat) = writer.onVideoFormat(format)
        override fun onSample(sample: EncodedSample) = writer.onVideo(sample)
        override fun onError(cause: Throwable) {
            XLog.e(this@RecordingEngineImpl.getLog("videoOutput", "Encoder error: ${cause.message}"), cause)
            events.onFailed(RecordingError.ENCODER)
        }
    }

    private val audioOutput = object : RecordingAudioCapture.Output {
        override fun onFormat(format: MediaFormat) = writer.onAudioFormat(format)
        override fun onSample(sample: EncodedSample) = writer.onAudio(sample)
        override fun onMicLost() {
            XLog.w(this@RecordingEngineImpl.getLog("audioOutput", "Microphone lost: the audio track goes on silent"))
            events.onAudioChanged(audio)
        }

        override fun onEnded() {
            XLog.w(this@RecordingEngineImpl.getLog("audioOutput", "AAC encoder lost: recording goes on without audio"))
            audioFailed = true
            writer.onAudioEnded()
            events.onAudioChanged(audio)
        }
    }

    // A full queue means storage has stopped taking data: the session ends now, its files are closed when the stalled call returns.
    private val writer: EngineWriter<MediaFormat> = parts.createWriter(factory, routerListener) {
        XLog.e(getLog("writer", "Queue full: ending the session"))
        events.onFailed(RecordingError.WRITE)
    }

    // A capture that cannot start at all is just "ended".
    init {
        val capture = parts.startAudio(micAllowed, micMuted, audioOutput)
        if (capture == null) writer.onAudioEnded()
        audioCapture = capture
        XLog.i(getLog("init", "micAllowed=$micAllowed audio=$audio"))
    }

    override fun openVideo(width: Int, height: Int, fps: Int, repeatPreviousFrame: Boolean): VideoInput = synchronized(lock) {
        if (finished) throw RecordingException(null, "Recording has finished")
        if (video != null) {
            XLog.w(getLog("openVideo", "Input still open: closing it first"))
            closeVideoLocked()
        }

        val target = nextTarget ?: try {
            factory.create()
        } catch (failure: RecordingFailure) {
            events.onFailed(failure.error)
            throw RecordingException(failure.error, failure.message ?: "Next file", failure)
        } catch (cause: Throwable) {
            events.onFailed(RecordingError.FOLDER_UNAVAILABLE)
            throw RecordingException(RecordingError.FOLDER_UNAVAILABLE, cause.message ?: "Next file", cause)
        }
        nextTarget = null

        val encoder = try {
            parts.createVideo(width, height, fps, repeatPreviousFrame, videoOutput)
        } catch (cause: Throwable) {
            runCatching { target.discard() }
            events.onFailed(RecordingError.ENCODER)
            throw RecordingException(RecordingError.ENCODER, cause.message ?: "Video encoder", cause)
        }

        writer.openInput(target)
        try {
            encoder.start()
        } catch (cause: Throwable) {
            encoder.stop(0L)
            events.onFailed(RecordingError.ENCODER)
            throw RecordingException(RecordingError.ENCODER, cause.message ?: "Video encoder start", cause)
        }
        video = encoder
        XLog.i(getLog("openVideo", "${encoder.width}x${encoder.height}@${encoder.fps} ${encoder.bitrate} b/s"))
        VideoInput(encoder.inputSurface, encoder.width, encoder.height, encoder.fps)
    }

    override fun closeVideo() {
        synchronized(lock) {
            if (finished.not()) closeVideoLocked()
        }
    }

    // The encoder's last samples are queued before the close, and the next input's file behind it.
    private fun closeVideoLocked() {
        val encoder = video ?: return
        video = null
        encoder.stop(VIDEO_EOS_TIMEOUT_MS)
        writer.closeInput()
        XLog.i(getLog("closeVideo", "Input handed to the writer"))
    }

    override fun setMicMuted(muted: Boolean) {
        micMuted = muted
        val capture = audioCapture ?: return
        capture.muted = muted
        if (audioFailed.not()) events.onAudioChanged(audio)
    }

    override fun finish(onFinalized: (RecordingError?) -> Unit) = synchronized(lock) {
        if (finished) {
            XLog.w(getLog("finish", "Called again: ignored"))
            return@synchronized
        }
        finished = true

        // Video first, then audio, so the last file's audio is queued before the writer closes it. A step that throws is logged and
        // the next one still runs: the writer must get the files, or the last one is never finalized.
        video?.let {
            video = null
            runCatching { it.stop(VIDEO_EOS_TIMEOUT_MS) }.onFailure { XLog.e(getLog("finish", "Video stop: ${it.message}"), it) }
        }
        audioCapture?.let { capture ->
            runCatching { capture.stop(AUDIO_STOP_TIMEOUT_MS) }.onFailure { XLog.e(getLog("finish", "Audio stop: ${it.message}"), it) }
        }
        nextTarget?.let {
            nextTarget = null
            writer.discard(it)
        }
        writer.finish(onFinalized)
        XLog.i(getLog("finish", "Files handed to the writer"))
    }
}
