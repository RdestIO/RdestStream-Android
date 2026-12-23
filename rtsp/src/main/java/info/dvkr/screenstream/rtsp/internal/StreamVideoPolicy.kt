package info.dvkr.screenstream.rtsp.internal

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The stream's video size, frame rate and bitrate. `auto` (debug options off): a screen scaled down to a long side of at
 * most [AUTO_MAX_LONG_SIDE], [AUTO_FPS] and 0.12 bit per pixel per frame; otherwise the stored values. A USB grabber
 * keeps its own size either way.
 */
internal object StreamVideoPolicy {
    internal const val AUTO_MAX_LONG_SIDE: Int = 1280
    internal const val AUTO_FPS: Int = 15

    /** The factor for [scaledSize], before the encoder fit. Never above 1 in auto. */
    internal fun resizeFactor(auto: Boolean, grabber: Boolean, sourceWidth: Int, sourceHeight: Int, resizePercent: Float): Float = when {
        grabber -> 1F
        auto -> min(1F, AUTO_MAX_LONG_SIDE.toFloat() / max(sourceWidth, sourceHeight))
        else -> resizePercent / 100
    }

    internal fun scaledSize(sourceWidth: Int, sourceHeight: Int, factor: Float): Pair<Int, Int> =
        (sourceWidth * factor).roundToInt() to (sourceHeight * factor).roundToInt()

    /** A grabber never runs faster than its own rate; null or 0 means unknown. */
    internal fun fps(grabber: Boolean, fps: Int, sourceFps: Int?, encoderRange: ClosedRange<Int>): Int {
        val rate = if (grabber) min(fps, sourceFps?.takeIf { it > 0 } ?: fps) else fps
        return rate.coerceIn(encoderRange)
    }

    /** From the size after the encoder fit. Integer arithmetic: 0.12 as a Double gives 3 732 479 for 1920x1080@15. */
    internal fun bitrate(auto: Boolean, width: Int, height: Int, fps: Int, storedBitrate: Int, encoderRange: ClosedRange<Int>): Int {
        if (!auto) return storedBitrate.coerceIn(encoderRange)
        val bitsPerSecond = (width.toLong() * height * fps * 12 + 50) / 100
        return bitsPerSecond.coerceIn(encoderRange.start.toLong(), encoderRange.endInclusive.toLong()).toInt()
    }
}
