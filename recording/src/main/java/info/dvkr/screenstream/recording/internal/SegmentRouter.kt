package info.dvkr.screenstream.recording.internal

import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.recording.RecordingError
import java.nio.ByteBuffer

/** An encoded access unit, copied out of the codec. [data] spans exactly the sample (position..limit). */
internal class EncodedSample(val data: ByteBuffer, val ptsUs: Long, val isKeyFrame: Boolean) {
    val size: Int get() = data.remaining()
}

internal class RecordingFailure(val error: RecordingError, message: String, cause: Throwable? = null) : Exception(message, cause)

/** One output file: created (document + descriptor) first, its muxer started later with the track formats. */
internal interface SegmentTarget<F> {
    val name: String

    /** Free bytes on the file's volume, null when unknown. */
    fun availableBytes(): Long?

    fun start(videoFormat: F, audioFormat: F?)
    fun writeVideo(sample: EncodedSample)
    fun writeAudio(sample: EncodedSample)

    /** Stops the muxer and gives the file its final name. False when the file could not be finalized. */
    fun finish(): Boolean

    /** Removes a file that never started. */
    fun discard()
}

internal fun interface SegmentFactory<F> {
    /** @throws RecordingFailure with WRITE, FOLDER_UNAVAILABLE or NO_SPACE */
    fun create(): SegmentTarget<F>
}

/**
 * Decides which file every encoded sample goes to. Single-threaded: the writer thread calls everything.
 *
 * An input (one video encoder, from openVideo to closeVideo) writes a chain of files. A file starts on a video key
 * frame once every track format is known. After [rotateAfterUs] the next key frame starts the next file without
 * touching the encoder; audio with a pts below that key frame still goes to the previous file, which is closed by the
 * first audio sample at or after it (or after [audioWaitUs] of video if audio stalls).
 */
internal class SegmentRouter<F : Any>(
    private val factory: SegmentFactory<F>,
    audioExpected: Boolean,
    private val listener: Listener,
    private val rotateAfterUs: Long = SegmentPolicy.ROTATE_AFTER_US,
    private val audioWaitUs: Long = AUDIO_WAIT_US,
) {
    internal companion object {
        internal const val AUDIO_WAIT_US: Long = 2_000_000L
    }

    internal interface Listener {
        fun requestSyncFrame()
        fun onSegmentStarted(index: Int)

        /** The audio format never came: files from now on are video-only. */
        fun onAudioGivenUp()

        /** Called once; every file is already closed. */
        fun onFailed(error: RecordingError)
    }

    private class Segment<F>(val target: SegmentTarget<F>, val hasAudio: Boolean, val firstVideoPtsUs: Long) {
        var lastVideoPtsUs: Long = Long.MIN_VALUE
        var lastAudioPtsUs: Long = Long.MIN_VALUE
        var audioCount: Long = 0
    }

    internal var audioActive: Boolean = audioExpected
        private set

    /** What [abort] ended the files with; null until then. */
    internal var failure: RecordingError? = null
        private set

    internal val failed: Boolean
        get() = failure != null

    private var videoFormat: F? = null
    private var audioFormat: F? = null
    private var pending: SegmentTarget<F>? = null
    private var inputOpen = false
    private var inputFirstVideoPtsUs = -1L
    private var current: Segment<F>? = null
    private var previous: Segment<F>? = null
    private var syncRequested = false
    private var segmentsStarted = 0
    private var lastAudio: EncodedSample? = null

    /** A new video encoder: [target] is the file its first key frame starts. Closes the previous input if still open. */
    fun openInput(target: SegmentTarget<F>) {
        if (failed) {
            discardQuietly(target)
            return
        }
        if (inputOpen && closeInput().not()) {
            discardQuietly(target)
            abort(RecordingError.WRITE)
            return
        }
        pending = target
        inputOpen = true
        videoFormat = null
        inputFirstVideoPtsUs = -1L
        syncRequested = false
    }

    fun onVideoFormat(format: F) {
        if (inputOpen) videoFormat = format
    }

    fun onAudioFormat(format: F) {
        audioFormat = format
    }

    fun onVideo(sample: EncodedSample) {
        if (failed || inputOpen.not()) return
        if (inputFirstVideoPtsUs < 0) inputFirstVideoPtsUs = sample.ptsUs

        if (current == null && audioActive && audioFormat == null && sample.ptsUs - inputFirstVideoPtsUs >= audioWaitUs) {
            XLog.w(getLog("onVideo", "No audio format after ${audioWaitUs / 1000} ms of video: recording without audio"))
            audioActive = false
            listener.onAudioGivenUp()
        }

        val ready = videoFormat != null && (audioActive.not() || audioFormat != null)
        val action = SegmentPolicy.videoAction(current?.firstVideoPtsUs, sample.ptsUs, sample.isKeyFrame, ready, syncRequested, rotateAfterUs)
        when (action) {
            SegmentPolicy.VideoAction.DROP -> Unit
            SegmentPolicy.VideoAction.DROP_AND_REQUEST_SYNC -> requestSync()
            SegmentPolicy.VideoAction.OPEN_FIRST -> if (startFirst(sample.ptsUs)) writeVideo(sample)
            SegmentPolicy.VideoAction.WRITE -> writeVideo(sample)
            SegmentPolicy.VideoAction.WRITE_AND_REQUEST_SYNC -> {
                requestSync()
                writeVideo(sample)
            }

            SegmentPolicy.VideoAction.ROTATE -> if (rotate(sample.ptsUs)) writeVideo(sample)
        }
        if (failed) return

        val held = previous
        val cur = current
        if (held != null && cur != null && sample.ptsUs - cur.firstVideoPtsUs >= audioWaitUs) {
            XLog.w(getLog("onVideo", "No audio reached ${held.target.name} past the switch; closing it"))
            previous = null
            if (closeSegment(held).not()) abort(RecordingError.WRITE)
        }
    }

    fun onAudio(sample: EncodedSample) {
        if (failed || audioActive.not()) return
        lastAudio = sample
        val cur = current ?: return
        if (sample.ptsUs < cur.firstVideoPtsUs) {
            val held = previous ?: return
            writeAudio(held, sample)
        } else {
            val held = previous
            if (held != null) {
                previous = null
                if (closeSegment(held).not()) {
                    abort(RecordingError.WRITE)
                    return
                }
            }
            if (cur.hasAudio) writeAudio(cur, sample)
        }
    }

    /** The audio source stopped mid-session. The open file keeps what it has; later files are video-only. */
    fun onAudioEnded() {
        if (audioActive.not()) return
        audioActive = false
        val held = previous ?: return
        previous = null
        if (closeSegment(held).not()) abort(RecordingError.WRITE)
    }

    /** Ends the input: finalizes its files, discards a file that never started. False when a file could not be finalized. */
    fun closeInput(): Boolean {
        if (inputOpen.not()) return true
        inputOpen = false
        var ok = true
        previous?.let { previous = null; ok = closeSegment(it) && ok }
        current?.let { current = null; ok = closeSegment(it) && ok }
        pending?.let { pending = null; discardQuietly(it) }
        videoFormat = null
        inputFirstVideoPtsUs = -1L
        syncRequested = false
        return ok
    }

    fun checkSpace() {
        if (failed) return
        val cur = current ?: return
        val free = cur.target.availableBytes() ?: return
        if (FreeSpace.isEnough(free)) return
        XLog.w(getLog("checkSpace", "Free space ${free / (1024 * 1024)} MB in ${cur.target.name}: closing"))
        abort(RecordingError.NO_SPACE)
    }

    /** Closes every file cleanly, then reports [error]. Later samples are ignored. */
    fun abort(error: RecordingError) {
        if (failed) return
        failure = error
        inputOpen = false
        previous?.let { previous = null; closeSegment(it) }
        current?.let { current = null; closeSegment(it) }
        pending?.let { pending = null; discardQuietly(it) }
        listener.onFailed(error)
    }

    private fun requestSync() {
        syncRequested = true
        listener.requestSyncFrame()
    }

    private fun startFirst(ptsUs: Long): Boolean {
        val target = pending
        if (target == null) {
            XLog.e(getLog("startFirst", "Input has no file"))
            abort(RecordingError.WRITE)
            return false
        }
        pending = null
        if (startTarget(target).not()) return false
        current = Segment(target, audioActive, ptsUs)
        syncRequested = false
        listener.onSegmentStarted(segmentsStarted++)
        return true
    }

    private fun rotate(ptsUs: Long): Boolean {
        val next = try {
            factory.create()
        } catch (failure: RecordingFailure) {
            XLog.w(getLog("rotate", "Next file: ${failure.error} ${failure.message}"), failure)
            abort(failure.error)
            return false
        } catch (cause: Throwable) {
            XLog.w(getLog("rotate", "Next file: ${cause.message}"), cause)
            abort(RecordingError.FOLDER_UNAVAILABLE)
            return false
        }
        if (startTarget(next).not()) return false

        val forced = previous
        val old = current!!
        current = Segment(next, audioActive, ptsUs)
        previous = if (audioActive) old else null
        syncRequested = false
        listener.onSegmentStarted(segmentsStarted++)

        var ok = true
        if (forced != null) ok = closeSegment(forced)
        if (audioActive.not()) ok = closeSegment(old) && ok
        if (ok.not()) {
            abort(RecordingError.WRITE)
            return false
        }
        return true
    }

    private fun startTarget(target: SegmentTarget<F>): Boolean = try {
        target.start(videoFormat!!, if (audioActive) audioFormat else null)
        true
    } catch (cause: Throwable) {
        XLog.e(getLog("startTarget", "${target.name}: ${cause.message}"), cause)
        discardQuietly(target)
        abort(RecordingError.WRITE)
        false
    }

    private fun writeVideo(sample: EncodedSample) {
        val cur = current ?: return
        // MP4 rejects a decode time that goes backwards and stops the track; one lost frame is the smaller damage.
        if (sample.ptsUs <= cur.lastVideoPtsUs) {
            XLog.w(getLog("writeVideo", "Non-increasing pts ${sample.ptsUs} <= ${cur.lastVideoPtsUs}: dropped"))
            return
        }
        try {
            cur.target.writeVideo(sample)
            cur.lastVideoPtsUs = sample.ptsUs
        } catch (cause: Throwable) {
            XLog.e(getLog("writeVideo", "${cur.target.name}: ${cause.message}"), cause)
            abort(RecordingError.WRITE)
        }
    }

    private fun writeAudio(segment: Segment<F>, sample: EncodedSample) {
        if (sample.ptsUs <= segment.lastAudioPtsUs) return
        try {
            segment.target.writeAudio(sample)
            segment.lastAudioPtsUs = sample.ptsUs
            segment.audioCount++
        } catch (cause: Throwable) {
            XLog.e(getLog("writeAudio", "${segment.target.name}: ${cause.message}"), cause)
            abort(RecordingError.WRITE)
        }
    }

    private fun closeSegment(segment: Segment<F>): Boolean {
        // MediaMuxer.stop() fails on a track that got no sample (MPEG4Writer marks it malformed; from the AOSP source,
        // not yet seen on a device): a file closed within ~20 ms of its start, or audio that stalled right after a
        // switch. One repeated AAC frame keeps such a file valid.
        if (segment.hasAudio && segment.audioCount == 0L) {
            lastAudio?.let { last ->
                runCatching { segment.target.writeAudio(EncodedSample(last.data.duplicate(), segment.firstVideoPtsUs, false)) }
                    .onFailure { XLog.w(getLog("closeSegment", "Filler audio for ${segment.target.name}: ${it.message}")) }
            }
        }
        return runCatching { segment.target.finish() }
            .onFailure { XLog.e(getLog("closeSegment", "${segment.target.name}: ${it.message}"), it) }
            .getOrDefault(false)
    }

    private fun discardQuietly(target: SegmentTarget<F>) {
        runCatching { target.discard() }.onFailure { XLog.w(getLog("discard", "${target.name}: ${it.message}")) }
    }
}
