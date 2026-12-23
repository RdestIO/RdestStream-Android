package info.dvkr.screenstream.common.module

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ForegroundReleaseTest {

    private val release = ForegroundRelease()
    private var held = false
    private val calls = mutableListOf<String>()

    private fun stopForeground() = release.stopForeground({ held }) { calls += "stopForeground" }
    private fun stopSelf() = release.stopSelf({ held }) { calls += "stopSelf" }
    private fun startForeground() = release.startForeground { calls += "startForeground" }
    private fun released() = release.released({ calls += "released:stopForeground" }, { calls += "released:stopSelf" })

    @Test
    fun withoutAHoldBothRunAtOnceAndNothingWaits() {
        assertTrue(stopForeground())
        assertTrue(stopSelf())
        released()
        assertEquals(listOf("stopForeground", "stopSelf"), calls)
    }

    @Test
    fun aHeldStopForegroundRunsOnceWhenTheHoldEnds() {
        held = true
        assertFalse(stopForeground())
        assertEquals(emptyList<String>(), calls)
        held = false
        released()
        released()
        assertEquals(listOf("released:stopForeground"), calls)
    }

    @Test
    fun aHeldStopSelfRunsOnceAfterTheForegroundWhenTheHoldEnds() {
        held = true
        assertFalse(stopForeground())
        assertFalse(stopSelf())
        released()
        released()
        assertEquals(listOf("released:stopForeground", "released:stopSelf"), calls)
    }

    @Test
    fun startingTheForegroundAgainCancelsAWaitingStopForegroundOnly() {
        held = true
        stopForeground()
        stopSelf()
        startForeground()
        released()
        assertEquals(listOf("startForeground", "released:stopSelf"), calls)
    }

    @Test
    fun anIntentForTheActiveModuleCancelsAWaitingStopSelfOnly() {
        held = true
        stopForeground()
        stopSelf()
        release.inUse()
        released()
        assertEquals(listOf("released:stopForeground"), calls)
    }

    @Test
    fun aStopWithoutAHoldDropsAnEarlierWaitingOne() {
        held = true
        stopForeground()
        held = false
        assertTrue(stopForeground())
        released()
        assertEquals(listOf("stopForeground"), calls)
    }

    @Test
    fun theHoldIsReadWhenTheStopIsAsked() {
        var reads = 0
        release.stopForeground({ reads++; false }) {}
        assertEquals(1, reads)
    }

    @Test
    fun aDestroyedServiceRunsNothingLater() {
        held = true
        stopForeground()
        stopSelf()
        release.destroyed()
        released()
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun aStartThatThrowsKeepsTheWaitingStopForeground() {
        held = true
        stopForeground()
        runCatching { release.startForeground { throw IllegalStateException("start refused") } }
        released()
        assertEquals(listOf("released:stopForeground"), calls)
    }

    @Test
    fun aStartOnAnotherThreadWaitsForAReleasedStopToFinish() {
        held = true
        stopForeground()
        val order: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val inStop = CountDownLatch(1)
        val finishStop = CountDownLatch(1)
        val releaser = thread {
            release.released({
                order += "stop:begin"
                inStop.countDown()
                finishStop.await(5, TimeUnit.SECONDS)
                order += "stop:end"
            }, {})
        }
        assertTrue(inStop.await(5, TimeUnit.SECONDS))
        val starter = thread { release.startForeground { order += "start" } }
        // The start is either blocked on the lock or (without it) already done; give it the chance to run inside the stop.
        val deadline = System.nanoTime() + 5_000_000_000L
        while (starter.state != Thread.State.BLOCKED && starter.state != Thread.State.TERMINATED && System.nanoTime() < deadline) Thread.yield()
        finishStop.countDown()
        releaser.join(5_000)
        starter.join(5_000)
        assertEquals(listOf("stop:begin", "stop:end", "start"), order)
    }
}
