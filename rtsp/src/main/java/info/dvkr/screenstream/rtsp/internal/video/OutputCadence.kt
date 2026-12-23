package info.dvkr.screenstream.rtsp.internal.video

/**
 * Which renderer ticks draw which output. The renderer ticks at the highest output fps; every tick adds
 * `fps / tickFps` to an output's credit and the output is drawn when the credit reaches 1. An output at the tick rate
 * is drawn on every tick, a 15 fps one under 30 fps ticks on every second one, and a 25 fps one 25 times in 30 ticks,
 * evenly. Pure, so the arithmetic has a JVM test.
 */
internal object OutputCadence {
    private const val EPSILON = 1e-9

    /** The tick rate for these output rates; 0 when there is none. */
    fun tickFps(outputFps: List<Int>): Int = outputFps.maxOrNull()?.coerceAtLeast(1) ?: 0

    /** Credit of a newly added output, so it is drawn on the next tick. */
    fun initialCredit(fps: Int, tickFps: Int): Double =
        if (tickFps <= 0) 0.0 else (1.0 - fps.toDouble() / tickFps).coerceIn(0.0, 1.0)

    /** One tick: whether the output is drawn on it, and its credit after it. */
    fun advance(credit: Double, fps: Int, tickFps: Int): Pair<Boolean, Double> {
        if (tickFps <= 0 || fps <= 0) return false to credit
        val next = credit + (fps.toDouble() / tickFps).coerceAtMost(1.0)
        return if (next >= 1.0 - EPSILON) true to (next - 1.0).coerceAtLeast(0.0) else false to next
    }
}
