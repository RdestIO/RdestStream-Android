package info.dvkr.screenstream.recording.internal

import android.content.Context
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import androidx.annotation.RequiresApi
import info.dvkr.screenstream.recording.RecordingError

/** The engine's view of a video encoder: [RecordingVideoEncoder] on a device. */
internal interface EngineVideo {
    val width: Int
    val height: Int
    val fps: Int
    val bitrate: Int
    val inputSurface: Surface
    fun start()

    /** Drains to the end of stream (at most [eosTimeoutMs]) and releases the codec and its input Surface. */
    fun stop(eosTimeoutMs: Long)
    fun requestSyncFrame()
}

/** The engine's view of the audio capture: [RecordingAudioCapture] on a device. */
internal interface EngineAudio {
    val micLive: Boolean
    var muted: Boolean
    fun requestStop()
    fun stop(timeoutMs: Long)
}

/** The engine's view of the writer thread: [SegmentWriter]. Every method returns at once. */
internal interface EngineWriter<F : Any> {
    fun openInput(target: SegmentTarget<F>)
    fun onVideoFormat(format: F)
    fun onAudioFormat(format: F)
    fun onVideo(sample: EncodedSample)
    fun onAudio(sample: EncodedSample)
    fun onAudioEnded()
    fun closeInput()

    /** Removes a file that never started, on the writer thread. */
    fun discard(target: SegmentTarget<F>)
    fun finish(onFinalized: (RecordingError?) -> Unit)
}

/** What [RecordingEngineImpl] is built from. */
internal interface EngineParts {
    /** Null when the capture cannot start at all: every file then gets a silent track. */
    fun startAudio(micAllowed: Boolean, micMuted: Boolean, output: RecordingAudioCapture.Output): EngineAudio?

    /** @throws RecordingFailure ENCODER */
    fun createVideo(width: Int, height: Int, fps: Int, repeatPreviousFrame: Boolean, output: RecordingVideoEncoder.Output): EngineVideo

    /** [onOverflow]: the writer's queue passed its bound; called once, from the thread that queued the sample. */
    fun createWriter(factory: SegmentFactory<MediaFormat>, listener: SegmentRouter.Listener, onOverflow: () -> Unit): EngineWriter<MediaFormat>
}

@RequiresApi(Build.VERSION_CODES.O)
internal class AndroidEngineParts(context: Context) : EngineParts {
    private val context: Context = context.applicationContext

    override fun startAudio(micAllowed: Boolean, micMuted: Boolean, output: RecordingAudioCapture.Output): EngineAudio? =
        RecordingAudioCapture.start(context, micAllowed, micMuted, output)

    override fun createVideo(width: Int, height: Int, fps: Int, repeatPreviousFrame: Boolean, output: RecordingVideoEncoder.Output): EngineVideo =
        RecordingVideoEncoder.create(width, height, fps, repeatPreviousFrame, output)

    // Every file gets an audio track (silence without a microphone).
    override fun createWriter(factory: SegmentFactory<MediaFormat>, listener: SegmentRouter.Listener, onOverflow: () -> Unit): EngineWriter<MediaFormat> =
        SegmentWriter(factory, audioExpected = true, listener = listener, onOverflow = onOverflow)
}
