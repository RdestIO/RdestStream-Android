package info.dvkr.screenstream.common.remote

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The reported defect in one line: with the banner up and the network back, nothing tried again.
 * These pin when a retry is owed and when it is not.
 */
class PairingRefreshPolicyTest {

    private val interval = PairingRefreshPolicy.MIN_INTERVAL_MS

    @Test
    fun onlineNeverRetries() {
        assertFalse(PairingRefreshPolicy.shouldRetry(offline = false, nowMs = 1_000_000, lastAttemptAtMs = null))
        assertFalse(PairingRefreshPolicy.shouldRetry(offline = false, nowMs = 1_000_000, lastAttemptAtMs = 1L))
    }

    @Test
    fun offlineWithNoAttemptYetRetries() {
        assertTrue(PairingRefreshPolicy.shouldRetry(offline = true, nowMs = 0, lastAttemptAtMs = null))
    }

    @Test
    fun offlineRetriesOnceTheFloorHasPassed() {
        val last = 10_000L
        assertFalse(PairingRefreshPolicy.shouldRetry(offline = true, nowMs = last, lastAttemptAtMs = last))
        assertFalse(PairingRefreshPolicy.shouldRetry(offline = true, nowMs = last + interval - 1, lastAttemptAtMs = last))
        assertTrue(PairingRefreshPolicy.shouldRetry(offline = true, nowMs = last + interval, lastAttemptAtMs = last))
        assertTrue(PairingRefreshPolicy.shouldRetry(offline = true, nowMs = last + interval * 100, lastAttemptAtMs = last))
    }

    @Test
    fun aBackwardsClockDoesNotLockTheRetryOut() {
        // Better one extra round trip than a banner that can never clear again.
        assertTrue(PairingRefreshPolicy.shouldRetry(offline = true, nowMs = 5, lastAttemptAtMs = 10_000))
    }

    @Test
    fun burstsOfTriggersCollapseToOneAttempt() {
        // Wi-Fi flapping plus the app being reopened: many triggers, one attempt inside the floor.
        val last = 50_000L
        val triggers = listOf(last + 1, last + 100, last + 2_500, last + interval - 1)
        assertTrue(triggers.none { PairingRefreshPolicy.shouldRetry(offline = true, nowMs = it, lastAttemptAtMs = last) })
    }
}
