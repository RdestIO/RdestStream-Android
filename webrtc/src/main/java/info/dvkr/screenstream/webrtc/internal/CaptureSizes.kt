package info.dvkr.screenstream.webrtc.internal

import kotlin.math.abs

internal data class CaptureSize(val width: Int, val height: Int) {
    override fun toString(): String = "${width}x$height"
}

/** The stream size of 1.8.0: capture-side downscale by [resizeFactor] percent (1..99; anything else is 100), even sides. */
internal fun scaledCaptureSize(width: Int, height: Int, resizeFactor: Float): CaptureSize {
    val f = if (resizeFactor in 1f..99f) resizeFactor / 100f else 1f
    fun even(v: Int) = (v - (v % 2)).coerceAtLeast(2)
    return CaptureSize(even((width * f).toInt()), even((height * f).toInt()))
}

/**
 * Which captured frames [CaptureTap] scales for the stream: a frame at a known full capture size goes to the stream
 * at that size's stream size, every other frame goes through untouched. Without a recording the capture runs at the
 * stream size, so nothing is scaled and the VideoSource sees exactly the frames of 1.8.0.
 *
 * The previous mapping is kept so a frame captured just before a change of the content size (rotation, API 34+
 * content resize) is still mapped by the size it was captured with.
 */
internal class StreamSizes private constructor(
    private val full: CaptureSize,
    private val stream: CaptureSize,
    private val previousFull: CaptureSize?,
    private val previousStream: CaptureSize?
) {
    constructor(full: CaptureSize, stream: CaptureSize) : this(full, stream, null, null)

    fun next(full: CaptureSize, stream: CaptureSize): StreamSizes =
        if (full == this.full && stream == this.stream) this else StreamSizes(full, stream, this.full, this.stream)

    /** The size to scale a [width]x[height] frame to, or null when it goes to the stream as it is. Allocation-free. */
    fun streamSizeFor(width: Int, height: Int): CaptureSize? {
        val target = when {
            full.width == width && full.height == height -> stream
            previousFull != null && previousFull.width == width && previousFull.height == height -> previousStream
            else -> null
        } ?: return null
        return if (target.width == width && target.height == height) null else target
    }

    override fun toString(): String = "StreamSizes($full->$stream, previous=$previousFull->$previousStream)"
}

/**
 * `VideoFrame.timestampNs` of a SurfaceTextureHelper frame is `SurfaceTexture.getTimestamp()`, on `System.nanoTime()`
 * (CLOCK_MONOTONIC); RecordingSession wants `SystemClock.elapsedRealtimeNanos` (CLOCK_BOOTTIME, its audio clock).
 * A timestamp far from the monotonic now was set by a producer on some other clock: the arrival time stands in for it.
 */
internal object RecordingClock {
    private const val FOREIGN_CLOCK_NS: Long = 1_000_000_000L

    fun toElapsedRealtimeNs(frameTimestampNs: Long, nowMonotonicNs: Long, nowElapsedRealtimeNs: Long): Long =
        if (abs(nowMonotonicNs - frameTimestampNs) > FOREIGN_CLOCK_NS) nowElapsedRealtimeNs
        else frameTimestampNs + (nowElapsedRealtimeNs - nowMonotonicNs)
}

/**
 * Frame-rate cap on presentation times, as a credit: frame time adds to it (up to two intervals of 1/[maxFps]), a drawn
 * frame takes one interval but never leaves it below zero, and a frame is drawn when the credit covers an interval less
 * [EARLY_NS] of jitter. A frame the source skipped when a pick was due is made up by the next one; an early frame
 * leaves no debt, so jitter does not move the cadence. Draws at most one frame per 1/[maxFps] - [EARLY_NS] on average.
 * Keeps the drawn times strictly increasing. Single-threaded: the SurfaceTextureHelper thread.
 */
internal class FrameRateCap(maxFps: Int) {
    private companion object {
        private const val EARLY_NS: Long = 4_000_000L
    }

    private val intervalNs: Long = if (maxFps > 0) 1_000_000_000L / maxFps else 0L
    private val maxCreditNs: Long = 2 * intervalNs
    private var creditNs: Long = intervalNs
    private var lastSeenNs: Long = Long.MIN_VALUE
    private var lastDrawnNs: Long = Long.MIN_VALUE

    fun accept(timestampNs: Long): Boolean {
        if (lastDrawnNs != Long.MIN_VALUE && timestampNs <= lastDrawnNs) return false
        if (lastSeenNs == Long.MIN_VALUE || timestampNs > lastSeenNs) {
            if (lastSeenNs != Long.MIN_VALUE) creditNs = minOf(maxCreditNs, creditNs + (timestampNs - lastSeenNs))
            lastSeenNs = timestampNs
        }
        if (creditNs < intervalNs - EARLY_NS) return false
        creditNs = maxOf(0L, creditNs - intervalNs)
        lastDrawnNs = timestampNs
        return true
    }
}
