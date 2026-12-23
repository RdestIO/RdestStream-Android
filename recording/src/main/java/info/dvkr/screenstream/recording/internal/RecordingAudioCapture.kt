package info.dvkr.screenstream.recording.internal

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * The recording's audio track: AudioRecord (MIC, 48 kHz mono) -> AAC-LC 96 kb/s on one thread. Muted writes zeros, so
 * the track keeps its timing. Without a microphone (not allowed for the session, no permission, AudioRecord refused to
 * start or failed later) the track carries generated silence paced by the same clock, so every file has audio.
 * A microphone lost mid-session is reported once through [Output.onMicLost]; the track goes on silent. Only an AAC
 * encoder failure ends the track ([Output.onEnded], once).
 */
@RequiresApi(Build.VERSION_CODES.O)
internal class RecordingAudioCapture private constructor(
    record: AudioRecord?,
    private val codec: MediaCodec,
    muted: Boolean,
    private val output: Output,
) : EngineAudio {
    internal interface Output {
        fun onFormat(format: MediaFormat)
        fun onSample(sample: EncodedSample)

        /** The microphone failed mid-session: the track goes on with silence. */
        fun onMicLost()

        /** The track ends (the AAC encoder failed). */
        fun onEnded()
    }

    internal companion object {
        private const val SAMPLE_RATE = 48_000
        private const val BIT_RATE = 96_000
        private const val CHUNK_FRAMES = 1024
        private const val INPUT_TIMEOUT_US = 20_000L
        private const val MAX_READ_ERRORS = 10
        // getTimestamp() can fail for the first reads; after this the anchor falls back to the read time.
        private const val ANCHOR_FALLBACK_NS = 500_000_000L

        /**
         * [micAllowed]: the hosting service may use the microphone. Without it, or when the microphone cannot be
         * used, the track is silence. Null only when the AAC encoder refused to start: the files then have no audio.
         */
        fun start(context: Context, micAllowed: Boolean, muted: Boolean, output: Output): RecordingAudioCapture? {
            val record = if (micAllowed) openMic(context) else null

            val codec = try {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_FRAMES * 2 * 2)
                }
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    try {
                        configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        start()
                    } catch (cause: Exception) {
                        release()
                        throw cause
                    }
                }
            } catch (cause: Exception) {
                XLog.w(getLog("start", "AAC encoder: ${cause.message}"), cause)
                record?.release()
                return null
            }

            val mic = record?.takeIf { startMic(it) }
            XLog.i(getLog("start", "${if (mic != null) "MIC" else "SILENCE (micAllowed=$micAllowed)"} $SAMPLE_RATE Hz mono, AAC ${codec.name}, muted=$muted"))
            return RecordingAudioCapture(mic, codec, muted, output).also { it.thread.start() }
        }

        private fun openMic(context: Context): AudioRecord? {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                XLog.w(getLog("openMic", "RECORD_AUDIO not granted"))
                return null
            }
            val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuffer <= 0) {
                XLog.w(getLog("openMic", "getMinBufferSize: $minBuffer"))
                return null
            }
            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    max(minBuffer * 2, SAMPLE_RATE * 2 / 5)
                )
            } catch (cause: Exception) {
                XLog.w(getLog("openMic", "AudioRecord: ${cause.message}"), cause)
                return null
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                XLog.w(getLog("openMic", "AudioRecord state ${record.state}"))
                record.release()
                return null
            }
            return record
        }

        /** False (and [record] released) when it does not record. */
        private fun startMic(record: AudioRecord): Boolean {
            val recording = runCatching { record.startRecording() }
                .onFailure { XLog.w(getLog("startMic", "startRecording: ${it.message}"), it) }
                .isSuccess && record.recordingState == AudioRecord.RECORDSTATE_RECORDING
            if (recording.not()) {
                XLog.w(getLog("startMic", "Not recording (state ${record.recordingState})"))
                runCatching { record.stop() }
                record.release()
            }
            return recording
        }
    }

    @Volatile
    override var muted: Boolean = muted

    // Audio thread only, apart from stop() releasing a stalled read.
    @Volatile
    private var record: AudioRecord? = record

    /** The track carries the microphone (muted or not); false once it is silence. */
    override val micLive: Boolean get() = record != null

    @Volatile
    private var running = true

    private val thread = Thread(::loop, "RecordingAudio")
    private val clock = AudioClock(SAMPLE_RATE)
    private val outputInfo = MediaCodec.BufferInfo()
    private var droppedChunks = 0L

    /** Asks the thread to finish without waiting for it. */
    override fun requestStop() {
        running = false
    }

    override fun stop(timeoutMs: Long) {
        running = false
        thread.join(max(1L, timeoutMs / 2))
        if (thread.isAlive) {
            // A read() that does not return (a stalled HAL) is released by stop().
            runCatching { record?.stop() }
            thread.join(max(1L, timeoutMs / 2))
        }
        if (thread.isAlive) XLog.w(getLog("stop", "Audio thread still running after $timeoutMs ms"))
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val pcm = ShortArray(CHUNK_FRAMES)
        val timestamp = AudioTimestamp()
        val startNs = SystemClock.elapsedRealtimeNanos()
        var framesRead = 0L
        var framesSinceAnchor = 0L
        var silentFrames = 0L
        var readErrors = 0
        var failed = false
        try {
            while (running) {
                val mic = record
                if (mic == null) {
                    // Generated silence on the capture clock: anchored now unless the microphone already anchored it.
                    if (clock.isAnchored.not()) clock.anchorAt(SystemClock.elapsedRealtimeNanos())
                    val waitNs = clock.dueInNs(framesSinceAnchor + CHUNK_FRAMES, SystemClock.elapsedRealtimeNanos())
                    if (waitNs > 0) {
                        Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
                        continue
                    }
                    pcm.fill(0)
                    encode(pcm, CHUNK_FRAMES, clock.ptsUs(framesSinceAnchor))
                    framesSinceAnchor += CHUNK_FRAMES
                    silentFrames += CHUNK_FRAMES
                    continue
                }

                val read = mic.read(pcm, 0, pcm.size)
                if (read < 0) {
                    readErrors++
                    if (read == AudioRecord.ERROR_DEAD_OBJECT || read == AudioRecord.ERROR_INVALID_OPERATION || readErrors >= MAX_READ_ERRORS) {
                        if (running) {
                            XLog.w(getLog("loop", "AudioRecord.read: $read. Silence from now on."))
                            releaseMic(mic)
                            output.onMicLost()
                        }
                        continue
                    }
                    continue
                }
                readErrors = 0
                if (read == 0) continue
                framesRead += read

                if (clock.isAnchored.not()) {
                    if (mic.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) {
                        clock.anchor(timestamp.nanoTime, timestamp.framePosition, framesRead)
                    } else if (SystemClock.elapsedRealtimeNanos() - startNs > ANCHOR_FALLBACK_NS) {
                        clock.anchorAt(SystemClock.elapsedRealtimeNanos())
                        XLog.w(getLog("loop", "No AudioRecord timestamp: anchored on the read time"))
                    }
                    continue // these frames precede the anchor
                }

                if (muted) pcm.fill(0, 0, read)
                encode(pcm, read, clock.ptsUs(framesSinceAnchor))
                framesSinceAnchor += read
            }
        } catch (cause: Throwable) {
            XLog.e(getLog("loop", "${cause.message}"), cause)
            failed = true
        }

        record?.let { releaseMic(it) }
        if (failed.not()) runCatching { endOfStream(clock.ptsUs(framesSinceAnchor)) }
            .onFailure { XLog.w(getLog("loop", "AAC end of stream: ${it.message}")) }
        runCatching { codec.stop() }
        runCatching { codec.release() }
        XLog.i(getLog("loop", "Ended: frames=$framesRead silentFrames=$silentFrames failed=$failed droppedChunks=$droppedChunks"))
        if (failed) output.onEnded()
    }

    private fun releaseMic(mic: AudioRecord) {
        record = null
        runCatching { mic.stop() }
        runCatching { mic.release() }
    }

    private fun encode(pcm: ShortArray, frames: Int, ptsUs: Long) {
        val index = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (index >= 0) {
            val buffer = checkNotNull(codec.getInputBuffer(index)) { "No input buffer $index" }
            buffer.clear()
            val count = min(frames, buffer.capacity() / 2)
            buffer.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm, 0, count)
            codec.queueInputBuffer(index, 0, count * 2, ptsUs, 0)
        } else {
            droppedChunks++
        }
        drain(0L)
    }

    private fun endOfStream(ptsUs: Long) {
        if (clock.isAnchored.not()) return
        val index = codec.dequeueInputBuffer(50_000L)
        if (index < 0) return
        codec.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        val deadline = SystemClock.elapsedRealtime() + 300L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (drain(10_000L)) return
        }
    }

    /** Returns true once the end-of-stream buffer has come out. */
    private fun drain(timeoutUs: Long): Boolean {
        while (true) {
            val index = codec.dequeueOutputBuffer(outputInfo, timeoutUs)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> output.onFormat(codec.outputFormat)
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return false
                index >= 0 -> {
                    if (outputInfo.size > 0 && outputInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val source = codec.getOutputBuffer(index)
                        if (source != null) {
                            source.position(outputInfo.offset)
                            source.limit(outputInfo.offset + outputInfo.size)
                            val copy = ByteBuffer.allocateDirect(outputInfo.size).put(source)
                            copy.position(0)
                            output.onSample(EncodedSample(copy, outputInfo.presentationTimeUs, false))
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (outputInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
        }
    }
}
