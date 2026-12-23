package info.dvkr.screenstream.common.reconnect

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReconnectPolicyTest {

    // Schedule A ceilings: min(15_000, 1_000 * 1.6^(n-1)), truncated to Long. The spec table rounds
    // these up by one millisecond (n=5 "6554"); the implementation truncates, so 6553 is the contract.
    private val transientCeilings = longArrayOf(
        1_000, 1_600, 2_560, 4_096, 6_553, 10_485, 15_000, 15_000, 15_000, 15_000, 15_000, 15_000
    )

    // Schedule B ceilings: min(30_000, 5_000 * 1.6^(n-1)), with a 5_000 floor applied afterwards.
    private val slowCeilings = longArrayOf(
        5_000, 8_000, 12_800, 20_480, 30_000, 30_000, 30_000, 30_000, 30_000, 30_000, 30_000, 30_000
    )

    private fun policy(seed: Int) = ReconnectPolicy(ReconnectPolicy.Config(), Random(seed))

    // Both schedules are fenced at the top end with the same form, `max > ceiling * 98 / 100`
    // (Schedule A in transientCeilingsFollow1000x1_6Cap15000, Schedule B in slowNeverBelow5000AndCaps30000):
    // one contract, two call sites, so a change to either must change the other -- Schedule B's max equals
    // its ceiling too, because the 5 s floor only lifts the low end.
    // An exact `assertEquals(ceiling, max)` was considered for pinning the truncated ceiling (6553, not the
    // spec table's 6554) and deliberately rejected: from attempt 5 on the draw range is 15 001 values wide
    // against a 10 000-draw sample, so hitting the ceiling exactly is a ~49% coupon-collector bet. It is
    // deterministic per seed, but it would turn Random(1)/Random(4) into load-bearing constants that can
    // never be retuned, and it would be red for most other seeds. The 98% fence is the property that
    // actually matters: jitter must reach the top of the band.

    @Test
    fun transientCeilingsFollow1000x1_6Cap15000() {
        val policy = policy(seed = 1)
        for (attempt in 1..12) {
            val ceiling = transientCeilings[attempt - 1]
            var min = Long.MAX_VALUE
            var max = Long.MIN_VALUE
            repeat(2_000) {
                val d = policy.delayMs(attempt, FailureClass.TRANSIENT)
                if (d < min) min = d
                if (d > max) max = d
            }
            assertTrue(max <= ceiling, "attempt $attempt: max $max above ceiling $ceiling")
            assertTrue(min >= ceiling / 2, "attempt $attempt: min $min below half ceiling ${ceiling / 2}")
            assertTrue(max > ceiling * 98 / 100, "attempt $attempt: max $max never approached ceiling $ceiling")
        }
    }

    @Test
    fun transientAttempt1Between500And1000() {
        val policy = policy(seed = 2)
        var sawLowEnd = false
        var sawHighEnd = false
        repeat(10_000) {
            val d = policy.delayMs(1, FailureClass.TRANSIENT)
            assertTrue(d in 500L..1_000L, "attempt 1 delay $d outside 500..1000")
            if (d <= 510L) sawLowEnd = true
            if (d >= 990L) sawHighEnd = true
        }
        assertTrue(sawLowEnd, "equal jitter never approached the 500 ms floor")
        assertTrue(sawHighEnd, "equal jitter never approached the 1000 ms ceiling")
    }

    @Test
    fun equalJitterWithinHalfToCeiling() {
        val policy = policy(seed = 3)
        for (attempt in 1..12) {
            val ceiling = transientCeilings[attempt - 1]
            repeat(10_000) {
                val d = policy.delayMs(attempt, FailureClass.TRANSIENT)
                assertTrue(d in (ceiling / 2)..ceiling, "attempt $attempt delay $d outside ${ceiling / 2}..$ceiling")
            }
        }
    }

    @Test
    fun slowNeverBelow5000AndCaps30000() {
        val policy = policy(seed = 4)
        repeat(10_000) {
            assertEquals(5_000L, policy.delayMs(1, FailureClass.SLOW_RETRY))
        }
        for (attempt in 1..12) {
            val ceiling = slowCeilings[attempt - 1]
            // Schedule B lower bounds are part of the contract (n=2 >=5000, n=3 >=6400, n=4 >=10240,
            // n>=5 >=15000): the 5 s floor binds only while ceiling/2 is below it. Without this fence a
            // constant 5 s -- or SLOW_RETRY routed through Schedule A -- would pass, and 5 s is 12
            // requests/min/device against the authorization hook instead of the budgeted <=2.
            val lowerBound = maxOf(5_000L, ceiling / 2)
            var min = Long.MAX_VALUE
            var max = Long.MIN_VALUE
            repeat(10_000) {
                val d = policy.delayMs(attempt, FailureClass.SLOW_RETRY)
                assertTrue(d >= 5_000L, "attempt $attempt slow delay $d below the 5000 ms floor")
                assertTrue(d <= 30_000L, "attempt $attempt slow delay $d above the 30000 ms cap")
                assertTrue(d <= ceiling, "attempt $attempt slow delay $d above ceiling $ceiling")
                if (d < min) min = d
                if (d > max) max = d
            }
            assertTrue(min >= lowerBound, "attempt $attempt: slow min $min below lower bound $lowerBound")
            assertTrue(max > ceiling * 98 / 100, "attempt $attempt: slow max $max never approached ceiling $ceiling")
        }
    }

    @Test
    fun defaultConfigMatchesSpecNumbers() {
        val config = ReconnectPolicy.DEFAULT.config
        assertEquals(1_000L, config.baseMs)
        assertEquals(1.6, config.multiplier, 0.0)
        assertEquals(15_000L, config.capMs)
        assertEquals(5_000L, config.slowBaseMs)
        assertEquals(30_000L, config.slowCapMs)
        assertEquals(5_000L, config.slowMinMs)
        assertEquals(10_000L, config.stableResetMs)
        assertEquals(15_000L, config.blindRetryMs)
        assertEquals(300L, config.kickSettleMs)
        assertEquals(2_000L, config.kickMinIntervalMs)
        assertEquals(3_000L, config.abortJoinCapMs)
        assertEquals(4_000L, config.abortWatchdogMs)
        assertEquals(500L, config.attemptDeferMs)
        assertEquals(0L..15_000L, config.udpSuspectWindowMs)   // lower bound widened to 0 by defect D-2
    }
}
