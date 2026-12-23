package info.dvkr.screenstream.recording.internal

import info.dvkr.screenstream.recording.RecordingAudio
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.min

internal object SegmentNaming {
    private const val PREFIX = "RdestStream_"
    private const val EXTENSION = ".mp4"
    private const val PART_SUFFIX = ".part"

    // Locale.US: digits and calendar must not follow the device locale (Arabic digits, Buddhist year).
    fun baseName(startWallMs: Long, timeZone: TimeZone): String =
        PREFIX + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply { this.timeZone = timeZone }.format(Date(startWallMs))

    fun finalName(baseName: String, attempt: Int): String =
        if (attempt <= 1) baseName + EXTENSION else "${baseName}_$attempt$EXTENSION"

    fun partName(finalName: String): String = finalName + PART_SUFFIX
}

/** Final file names for one session; a second file starting within the same second gets a `_2`, `_3`... suffix. */
internal class SegmentNamer(private val timeZone: () -> TimeZone = { TimeZone.getDefault() }) {
    private val used = HashSet<String>()

    @Synchronized
    fun next(startWallMs: Long): String {
        val base = SegmentNaming.baseName(startWallMs, timeZone.invoke())
        var attempt = 1
        while (true) {
            val name = SegmentNaming.finalName(base, attempt)
            if (used.add(name)) return name
            attempt++
        }
    }
}

internal object FreeSpace {
    const val MIN_BYTES: Long = 500L * 1024 * 1024
    const val CHECK_INTERVAL_MS: Long = 30_000L

    /** statvfs: f_bavail counts blocks of f_frsize bytes. */
    fun availableBytes(availableBlocks: Long, fragmentSize: Long): Long = when {
        availableBlocks <= 0 || fragmentSize <= 0 -> 0L
        availableBlocks > Long.MAX_VALUE / fragmentSize -> Long.MAX_VALUE
        else -> availableBlocks * fragmentSize
    }

    fun isEnough(availableBytes: Long): Boolean = availableBytes >= MIN_BYTES
}

internal data class VideoSize(val width: Int, val height: Int)

internal object VideoParams {
    const val KEY_FRAME_INTERVAL_S: Int = 2

    /** 0.12 bit per pixel per frame, in integer arithmetic (0.12 as a double turns 3 732 480 into 3 732 479). */
    fun bitrate(width: Int, height: Int, fps: Int, minBitrate: Int, maxBitrate: Int): Int {
        val wanted = (width.toLong() * height * fps * 12 + 50) / 100
        return wanted.coerceIn(minBitrate.toLong(), maxBitrate.toLong()).toInt()
    }

    fun evenDown(value: Int): Int = max(2, value and 1.inv())

    /**
     * The requested size rounded down to even; when [isSupported] rejects it, the largest proportionally reduced size it
     * accepts, searched from the codec's maximum width/height downwards in 2 px steps of the longer side.
     * Integer arithmetic so an exact ratio (2160 -> 1088) does not lose a pixel to floating point.
     */
    fun size(width: Int, height: Int, maxWidth: Int, maxHeight: Int, isSupported: (Int, Int) -> Boolean): VideoSize? {
        if (width <= 0 || height <= 0) return null
        val w0 = evenDown(width)
        val h0 = evenDown(height)
        if (isSupported(w0, h0)) return VideoSize(w0, h0)

        val long = max(w0, h0).toLong()
        var start = long
        if (maxWidth > 0) start = min(start, long * maxWidth / w0)
        if (maxHeight > 0) start = min(start, long * maxHeight / h0)
        var l = evenDown(start.toInt())
        while (l >= 2) {
            val w = evenDown(scaled(w0, l, long))
            val h = evenDown(scaled(h0, l, long))
            if (isSupported(w, h)) return VideoSize(w, h)
            l -= 2
        }
        return null
    }

    private fun scaled(value: Int, longSide: Int, fullLongSide: Long): Int =
        ((value.toLong() * longSide * 2 + fullLongSide) / (2 * fullLongSide)).toInt()

    /**
     * KEY_REPEAT_PREVIOUS_FRAME_AFTER. The encoder re-submits the last frame, stamped last pts + this delay, whenever no
     * new frame has ARRIVED within the delay. At one frame period every real frame that arrived a little late (draw and
     * GPU jitter) was preceded by such a repeat and landed a few ms after it: a WebRTC recording capped at 30 fps came
     * out at ~35 fps with ~30% of its intervals under 29 ms. The delay has to clear the arrival jitter of a moving
     * picture by a wide margin (spike A: frame gaps up to 111 ms with two encoders running) and still keep frames
     * coming on a static screen, so key frames, the 10-minute rotation and the router's audio wait keep working:
     * 200 ms, at least six frame periods at 30 fps, at most 5 repeats a second.
     */
    const val REPEAT_PREVIOUS_FRAME_AFTER_US: Long = 200_000L

    fun repeatPreviousFrameAfterUs(fps: Int): Long = max(REPEAT_PREVIOUS_FRAME_AFTER_US, 3 * 1_000_000L / max(1, fps))
}

internal object SegmentPolicy {
    const val ROTATE_AFTER_US: Long = 10L * 60 * 1_000_000

    enum class VideoAction { DROP, DROP_AND_REQUEST_SYNC, OPEN_FIRST, WRITE, WRITE_AND_REQUEST_SYNC, ROTATE }

    /**
     * [segmentStartPtsUs] is the first video pts of the open file, null while the input has no file yet.
     * [ready]: every track format the next file needs is known. A file always starts on a key frame.
     */
    fun videoAction(
        segmentStartPtsUs: Long?, ptsUs: Long, isKeyFrame: Boolean, ready: Boolean, syncRequested: Boolean,
        rotateAfterUs: Long = ROTATE_AFTER_US
    ): VideoAction = if (segmentStartPtsUs == null) when {
        ready.not() -> VideoAction.DROP
        isKeyFrame -> VideoAction.OPEN_FIRST
        syncRequested -> VideoAction.DROP
        else -> VideoAction.DROP_AND_REQUEST_SYNC
    } else when {
        ptsUs - segmentStartPtsUs < rotateAfterUs -> VideoAction.WRITE
        isKeyFrame -> VideoAction.ROTATE
        syncRequested -> VideoAction.WRITE
        else -> VideoAction.WRITE_AND_REQUEST_SYNC
    }
}

/** Audio pts: anchored once on the capture timestamp (CLOCK_BOOTTIME, as the video pts), then advanced by sample count. */
internal class AudioClock(private val sampleRate: Int) {
    var anchorNs: Long = -1L
        private set

    val isAnchored: Boolean get() = anchorNs >= 0

    /** [framesRead] counts every frame read so far; the anchor is the frame right after them. */
    fun anchor(timestampNs: Long, timestampFramePosition: Long, framesRead: Long) {
        anchorNs = timestampNs + framesToNs(framesRead - timestampFramePosition)
    }

    fun anchorAt(nowNs: Long) {
        anchorNs = nowNs
    }

    fun ptsUs(framesSinceAnchor: Long): Long = (anchorNs + framesToNs(framesSinceAnchor)) / 1000

    /**
     * Nanoseconds from [nowNs] until the frame [framesSinceAnchor] is due on this clock; zero or less when it is
     * already. A silent chunk is handed on once its last frame is due, as a microphone read would return it.
     */
    fun dueInNs(framesSinceAnchor: Long, nowNs: Long): Long = anchorNs + framesToNs(framesSinceAnchor) - nowNs

    private fun framesToNs(frames: Long): Long =
        frames / sampleRate * 1_000_000_000L + frames % sampleRate * 1_000_000_000L / sampleRate
}

internal object AudioPolicy {
    /**
     * [track]: the file's AAC track goes on; [mic]: the track carries the microphone (otherwise it is generated
     * silence: no permission, mic not allowed for the session, AudioRecord failed at the start or later).
     */
    fun state(track: Boolean, mic: Boolean, muted: Boolean): RecordingAudio = when {
        track.not() || mic.not() -> RecordingAudio.UNAVAILABLE
        muted -> RecordingAudio.MUTED
        else -> RecordingAudio.ON
    }
}
