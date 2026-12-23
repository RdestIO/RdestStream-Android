package info.dvkr.screenstream.rtsp.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AbrControllerTest {

    private val ceiling = 800_000
    private val floor = AbrController.floorFor(ceiling) // max(150_000, 800_000/6) = 150_000

    private fun input(
        current: Int = ceiling,
        queueFill: Float = 0f,
        drops: Int = 0,
        throughput: Long = 0L,
        msSinceLastChange: Long = 10_000L
    ) = AbrController.Input(
        currentTargetBitrate = current,
        ceilingBitrate = ceiling,
        floorBitrate = floor,
        queueFillFraction = queueFill,
        dropsSinceLast = drops,
        measuredThroughputBps = throughput,
        msSinceLastChange = msSinceLastChange
    )

    @Test
    fun floorFor_isMaxOf150kAndCeilingOverSix() {
        assertEquals(150_000, AbrController.floorFor(800_000)) // max(150_000, 133_333) = 150_000
        assertEquals(200_000, AbrController.floorFor(1_200_000)) // 1_200_000/6 = 200_000
        assertEquals(150_000, AbrController.floorFor(500_000)) // max(150_000, 83_333) = 150_000
        assertEquals(100_000, AbrController.floorFor(100_000)) // never above ceiling
    }

    @Test
    fun decreasesMultiplicativelyOnHighQueue() {
        val d = AbrController.nextBitrate(input(current = ceiling, queueFill = 0.7f))
        assertEquals(AbrController.Reason.DECREASE_QUEUE, d.reason)
        assertEquals((ceiling * 0.6f).toInt(), d.targetBitrate)
        assertTrue(d.changed)
    }

    @Test
    fun decreasesOnDrops() {
        val d = AbrController.nextBitrate(input(current = ceiling, queueFill = 0.1f, drops = 3))
        assertEquals(AbrController.Reason.DECREASE_DROPS, d.reason)
        assertEquals((ceiling * 0.6f).toInt(), d.targetBitrate)
        assertTrue(d.changed)
    }

    @Test
    fun lowThroughputAloneDoesNotDecrease() {
        // Static/low-motion screen: encoder produces far below target, but the send buffer is empty
        // and nothing dropped -> NOT congestion. Must not decrease (regression guard).
        val current = 400_000
        val d = AbrController.nextBitrate(
            input(current = current, queueFill = 0.0f, drops = 0, throughput = 50_000L, msSinceLastChange = 1_000L)
        )
        assertEquals(AbrController.Reason.HOLD, d.reason)
        assertEquals(current, d.targetBitrate)
        assertTrue(!d.changed)
    }

    @Test
    fun staticScreenStillRampsBackToCeiling() {
        // Clear link (empty queue, no drops), hold elapsed, but throughput is tiny (static screen):
        // must still INCREASE toward the ceiling rather than being stuck low.
        val current = 200_000
        val d = AbrController.nextBitrate(
            input(current = current, queueFill = 0.0f, drops = 0, throughput = 40_000L, msSinceLastChange = 4_000L)
        )
        assertEquals(AbrController.Reason.INCREASE, d.reason)
        assertEquals(current + 80_000, d.targetBitrate)
        assertTrue(d.changed)
    }

    @Test
    fun noIncreaseBeforeHoldElapsed() {
        // Clear link but only 1s since the last change -> must HOLD (increase is cautious).
        val current = 300_000
        val d = AbrController.nextBitrate(
            input(current = current, queueFill = 0.1f, throughput = 320_000L, msSinceLastChange = 1_000L)
        )
        assertEquals(AbrController.Reason.HOLD, d.reason)
        assertEquals(current, d.targetBitrate)
        assertTrue(!d.changed)
    }

    @Test
    fun increasesAdditivelyAfterSustainedClear() {
        val current = 300_000
        val d = AbrController.nextBitrate(
            input(current = current, queueFill = 0.1f, throughput = 320_000L, msSinceLastChange = 4_000L)
        )
        assertEquals(AbrController.Reason.INCREASE, d.reason)
        // step = max(50_000, ceiling/10) = 80_000
        assertEquals(current + 80_000, d.targetBitrate)
        assertTrue(d.changed)
    }

    @Test
    fun clampsToFloorOnDecrease() {
        // current already near floor; 0.6 * floor would fall below floor -> clamp.
        val current = floor + 10_000
        val d = AbrController.nextBitrate(input(current = current, queueFill = 0.9f))
        assertEquals(floor, d.targetBitrate)
        assertEquals(AbrController.Reason.DECREASE_QUEUE, d.reason)
    }

    @Test
    fun clampsToCeilingOnIncrease() {
        // Just below ceiling; additive step would overshoot -> clamp to ceiling.
        val current = ceiling - 20_000
        val d = AbrController.nextBitrate(
            input(current = current, queueFill = 0.1f, throughput = ceiling.toLong(), msSinceLastChange = 5_000L)
        )
        assertEquals(AbrController.Reason.INCREASE, d.reason)
        assertEquals(ceiling, d.targetBitrate)
        assertTrue(d.changed)
    }

    @Test
    fun holdsAtCeilingOnFastLink() {
        // At ceiling, clear link, measured throughput ~= ceiling (CBR): no headroom -> HOLD.
        val d = AbrController.nextBitrate(
            input(current = ceiling, queueFill = 0.05f, throughput = ceiling.toLong(), msSinceLastChange = 10_000L)
        )
        assertEquals(AbrController.Reason.HOLD, d.reason)
        assertEquals(ceiling, d.targetBitrate)
        assertTrue(!d.changed)
    }

    @Test
    fun holdsInNeutralBand() {
        // Queue between low (0.25) and high (0.6), no drops, throughput fine, hold elapsed:
        // not congested, not clear enough to increase -> HOLD.
        val current = 400_000
        val d = AbrController.nextBitrate(
            input(current = current, queueFill = 0.4f, throughput = 390_000L, msSinceLastChange = 5_000L)
        )
        assertEquals(AbrController.Reason.HOLD, d.reason)
        assertEquals(current, d.targetBitrate)
        assertTrue(!d.changed)
    }

    @Test
    fun aRepreparedEncoderRestartsTheEvaluatorAtItsNewCeiling() {
        assertEquals(AbrController.Limits(ceilingBitrate = 1_658_880, floorBitrate = 276_480, targetBitrate = 1_658_880), AbrController.limitsFor(1_658_880))
        val smaller = AbrController.limitsFor(1_327_104)              // a target of 1.5 Mbit/s the old ceiling allowed is gone
        assertEquals(AbrController.Limits(1_327_104, 221_184, 1_327_104), smaller)
        val next = AbrController.nextBitrate(AbrController.Input(1_500_000, smaller.ceilingBitrate, smaller.floorBitrate, 0F, 0, 0L, 10_000L))
        assertEquals(1_327_104, next.targetBitrate)
    }

    @Test
    fun decreaseTakesPriorityOverIncreaseConditions() {
        // Hold elapsed and queue low would allow increase, but a drop occurred -> DECREASE wins.
        val current = 400_000
        val d = AbrController.nextBitrate(
            input(current = current, queueFill = 0.1f, drops = 1, throughput = 390_000L, msSinceLastChange = 9_000L)
        )
        assertEquals(AbrController.Reason.DECREASE_DROPS, d.reason)
    }
}
