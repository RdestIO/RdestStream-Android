package info.dvkr.screenstream.rtsp.internal.video

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OutputCadenceTest {

    /** Draw pattern of one output over [ticks] ticks, starting from a freshly added output. */
    private fun pattern(fps: Int, tickFps: Int, ticks: Int): List<Boolean> {
        var credit = OutputCadence.initialCredit(fps, tickFps)
        return List(ticks) {
            val (due, next) = OutputCadence.advance(credit, fps, tickFps)
            credit = next
            due
        }
    }

    @Test
    fun tickRateIsTheHighestOutputRate() {
        assertEquals(15, OutputCadence.tickFps(listOf(15)))
        assertEquals(30, OutputCadence.tickFps(listOf(15, 30)))
        assertEquals(60, OutputCadence.tickFps(listOf(60, 30)))
        assertEquals(0, OutputCadence.tickFps(emptyList()))
    }

    @Test
    fun theOnlyOutputIsDrawnOnEveryTickAsBefore() {
        listOf(1, 10, 15, 24, 25, 30, 60).forEach { fps ->
            assertTrue(pattern(fps, OutputCadence.tickFps(listOf(fps)), 1000).all { it }, "fps=$fps")
        }
    }

    @Test
    fun aHalfRateOutputIsDrawnOnEverySecondTickStartingWithTheFirst() {
        val drawn = pattern(15, 30, 8)
        assertEquals(listOf(true, false, true, false, true, false, true, false), drawn)
    }

    @Test
    fun aNonDividingRateKeepsItsExactCountEvenlySpread() {
        listOf(20 to 30, 25 to 30, 24 to 30, 10 to 30, 30 to 60, 25 to 60).forEach { (fps, tickFps) ->
            val ticks = tickFps * 600
            val drawn = pattern(fps, tickFps, ticks)
            assertEquals(fps * 600, drawn.count { it }, "fps=$fps tick=$tickFps")
            // Never two skipped ticks in a row when fps > tickFps / 2, never two draws in a row when fps <= tickFps / 2.
            val runs = drawn.zipWithNext()
            if (fps * 2 > tickFps) assertTrue(runs.none { !it.first && !it.second }, "fps=$fps tick=$tickFps")
            else assertTrue(runs.none { it.first && it.second }, "fps=$fps tick=$tickFps")
        }
    }

    @Test
    fun aJoiningOutputDoesNotChangeTheOtherOnesCount() {
        // A 15 fps stream alone, then a 30 fps recording joins and the ticks double, then it leaves again.
        var credit = OutputCadence.initialCredit(15, 15)
        var drawn = 0
        fun run(tickFps: Int, ticks: Int) = repeat(ticks) {
            val (due, next) = OutputCadence.advance(credit, 15, tickFps)
            credit = next
            if (due) drawn++
        }
        run(15, 150)
        run(30, 300)
        run(15, 150)
        assertTrue(drawn in 449..451, "drawn=$drawn")
    }

    @Test
    fun noRateNeverDraws() {
        assertEquals(false, OutputCadence.advance(0.5, 15, 0).first)
        assertEquals(false, OutputCadence.advance(0.5, 0, 30).first)
    }
}
