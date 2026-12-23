package info.dvkr.screenstream.common.reconnect

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Beyond the spec's named test list on purpose: it is the smoke test proving the new
// :common test source set really runs inside docker/Dockerfile.test, and it pins the
// process-wide token invariant the reducer depends on (a per-controller counter would let a
// late AbortCompleted from a recreated controller hit a small token of the fresh controller).
class ReconnectTokensTest {

    @Test
    fun globalTokenSourceIsMonotonic() {
        val first = ReconnectTokens.GLOBAL.incrementAndGet()
        val second = ReconnectTokens.GLOBAL.incrementAndGet()
        assertTrue(second > first, "expected monotonic tokens, got $first then $second")
    }

    @Test
    fun modelsCarryTheFieldsTheReducerNeeds() {
        val reconnecting = ReconnectState.Reconnecting(
            attempt = 3,
            token = 7L,
            failureClass = FailureClass.SLOW_RETRY,
            reason = "AuthError",
            waitingForNetwork = true,
            abortDone = true,
            attemptInFlight = false,
            pendingKick = true
        )
        assertEquals(3, reconnecting.attempt)
        assertEquals(7L, reconnecting.token)
        assertEquals(FailureClass.SLOW_RETRY, reconnecting.failureClass)
        assertEquals(reconnecting, reconnecting.copy())

        assertEquals(NetworkSnapshot(NetworkState.LOST, null), NetworkSnapshot(NetworkState.LOST, null))
        assertEquals(ReconnectState.Idle, ReconnectState.Idle)
        assertEquals(ReconnectEffect.CancelScheduled, ReconnectEffect.CancelScheduled)
        assertEquals(4_000L, ReconnectEffect.AbortTransport(token = 1L, watchdogDelayMs = 4_000L).watchdogDelayMs)
        assertEquals(ReconnectInput.Stop, ReconnectInput.Stop)
        assertEquals(500L, ReconnectInput.AttemptDeferred(token = 1L, delayMs = 500L).delayMs)
    }
}
