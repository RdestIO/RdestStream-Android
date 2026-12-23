package info.dvkr.screenstream.rtsp.internal

/**
 * Pure, side-effect-free AIMD (Additive-Increase / Multiplicative-Decrease) decision function for
 * adaptive bitrate (ABR) on the RTSP CLIENT push path.
 *
 * There is NO RTCP receiver feedback on this path (no REMB/transport-cc/NACK), so the decision is
 * driven purely by send-side backpressure signals gathered from [info.dvkr.screenstream.rtsp.internal.rtsp.client.RtspClient]:
 *   - queueFillFraction : how full the bounded send buffer (MediaFramesBuffer, capacity 32) is.
 *   - dropsSinceLast    : frames the send buffer discarded since the previous evaluation.
 *
 * Measured throughput is deliberately NOT a congestion signal: on a static or low-motion screen the
 * encoder legitimately produces far below the target bitrate, so "throughput below target" does not
 * mean the link is congested. Only the send buffer filling up (socket can't drain) or discarding
 * frames reliably indicates the uplink can't keep up. `measuredThroughputBps` is kept in [Input] for
 * logging only.
 *
 * The loop that calls this (RtspClientController's evaluator, ~every 1500 ms) owns sampling and
 * timing; this function is deterministic and unit-testable in isolation.
 *
 * DECREASE is prompt (allowed every interval) and multiplicative so we shed a backlog quickly on a
 * congested uplink. INCREASE is cautious (additive, only after a sustained clear hold) so we do not
 * oscillate. This keeps latency low instead of building a backlog and dropping frames.
 */
internal object AbrController {

    internal data class Params(
        // Multiplicative decrease factor applied to the current target when congested.
        val decreaseFactor: Float = 0.6f,
        // Queue fill (0..1) at/above which we treat the link as congested -> DECREASE.
        val queueHighFraction: Float = 0.6f,
        // Queue fill (0..1) strictly below which the link is considered clear enough to INCREASE.
        val queueLowFraction: Float = 0.25f,
        // Minimum time the link must stay clear before an additive INCREASE is allowed.
        val increaseHoldMs: Long = 3_000L
    )

    internal data class Input(
        val currentTargetBitrate: Int,
        val ceilingBitrate: Int,
        val floorBitrate: Int,
        val queueFillFraction: Float,
        val dropsSinceLast: Int,
        val measuredThroughputBps: Long,
        val msSinceLastChange: Long
    )

    internal enum class Reason { DECREASE_QUEUE, DECREASE_DROPS, INCREASE, HOLD }

    internal data class Decision(val targetBitrate: Int, val reason: Reason, val changed: Boolean)

    internal fun nextBitrate(input: Input, params: Params = Params()): Decision {
        val floor = input.floorBitrate.coerceAtMost(input.ceilingBitrate).coerceAtLeast(1)
        val ceiling = input.ceilingBitrate.coerceAtLeast(floor)
        val current = input.currentTargetBitrate.coerceIn(floor, ceiling)

        val queueCongested = input.queueFillFraction >= params.queueHighFraction
        val dropped = input.dropsSinceLast > 0

        // Multiplicative decrease, allowed every interval (prompt reaction to real backpressure).
        if (queueCongested || dropped) {
            val reason = if (queueCongested) Reason.DECREASE_QUEUE else Reason.DECREASE_DROPS
            val next = (current * params.decreaseFactor).toInt().coerceAtLeast(floor)
            return Decision(next, reason, changed = next != current)
        }

        // Additive increase, only after a sustained clear hold (empty queue, no drops) and while
        // there is headroom. Not gated on throughput, so a static screen still ramps back to ceiling.
        val clear = input.msSinceLastChange >= params.increaseHoldMs &&
            input.queueFillFraction < params.queueLowFraction &&
            input.dropsSinceLast == 0
        if (clear && current < ceiling) {
            val step = maxOf(50_000, ceiling / 10)
            val next = (current + step).coerceAtMost(ceiling)
            return Decision(next, Reason.INCREASE, changed = next != current)
        }

        return Decision(current, Reason.HOLD, changed = false)
    }

    /** Floor per the ABR design: never drop below ~150 kbps, and no lower than ceiling/6. */
    internal fun floorFor(ceilingBitrate: Int): Int = maxOf(150_000, ceilingBitrate / 6).coerceAtMost(ceilingBitrate)

    internal data class Limits(val ceilingBitrate: Int, val floorBitrate: Int, val targetBitrate: Int)

    /** An evaluator (re)started for an encoder prepared at [bitrate]: that bitrate is both the ceiling and the target. */
    internal fun limitsFor(bitrate: Int): Limits = Limits(bitrate, floorFor(bitrate), bitrate)
}
