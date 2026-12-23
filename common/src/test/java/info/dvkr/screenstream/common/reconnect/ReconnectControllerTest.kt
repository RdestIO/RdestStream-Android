package info.dvkr.screenstream.common.reconnect

import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReconnectControllerTest {

    // Fake clock; starts well above kickMinIntervalMs so the rate limiter is exercised, not bypassed.
    private var now: Long = 100_000L

    // Isolated token source: production uses the process-wide ReconnectTokens.GLOBAL.
    private val tokens = AtomicLong(1)
    private val policy = ReconnectPolicy(ReconnectPolicy.Config(), Random(42))
    private val controller = ReconnectController(policy, { now }, tokens)

    private fun advance(ms: Long) {
        now += ms
    }

    private fun reconnecting(): ReconnectState.Reconnecting = controller.state as ReconnectState.Reconnecting

    private fun failure(reason: String = "boom"): ReconnectEffect.AbortTransport {
        val effects = controller.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, reason))
        return effects.last() as ReconnectEffect.AbortTransport
    }

    /** Connected -> failure -> abort done -> timer fired: leaves the machine with an attempt in flight. */
    private fun driveToAttemptInFlight(): Long {
        controller.reduce(ReconnectInput.Connected)
        val token = failure().token
        controller.reduce(ReconnectInput.AbortCompleted(token))
        controller.reduce(ReconnectInput.TimerFired(token))
        return token
    }

    @Test
    fun failureFromConnected_emitsStateChangedThenAbort() {
        controller.reduce(ReconnectInput.Connected)
        val effects = controller.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "keep-alive"))

        assertEquals(2, effects.size, "expected StateChanged + AbortTransport, got $effects")
        val state = (effects[0] as ReconnectEffect.StateChanged).state as ReconnectState.Reconnecting
        assertEquals(1, state.attempt)
        assertEquals(FailureClass.TRANSIENT, state.failureClass)
        assertEquals("keep-alive", state.reason)
        assertTrue(!state.abortDone && !state.attemptInFlight && !state.pendingKick && !state.waitingForNetwork)

        val abort = effects[1] as ReconnectEffect.AbortTransport
        assertEquals(state.token, abort.token)
        assertEquals(4_000L, abort.watchdogDelayMs)
    }

    @Test
    fun abortCompleted_schedulesPolicyDelay() {
        controller.reduce(ReconnectInput.Connected)
        val token = failure().token

        val effects = controller.reduce(ReconnectInput.AbortCompleted(token))

        assertEquals(1, effects.size, "expected exactly one Schedule, got $effects")
        val schedule = effects[0] as ReconnectEffect.Schedule
        assertEquals(token, schedule.token)
        assertTrue(schedule.delayMs in 500L..1_000L, "attempt 1 Schedule A delay out of range: ${schedule.delayMs}")
        assertTrue(reconnecting().abortDone)
    }

    @Test
    fun abortCompletedTwice_isIdempotent() {
        controller.reduce(ReconnectInput.Connected)
        val token = failure().token

        assertEquals(1, controller.reduce(ReconnectInput.AbortCompleted(token)).size)
        assertEquals(emptyList(), controller.reduce(ReconnectInput.AbortCompleted(token)))
    }

    @Test
    fun abortCompletedStaleToken_ignored() {
        controller.reduce(ReconnectInput.Connected)
        val token = failure().token

        assertEquals(emptyList(), controller.reduce(ReconnectInput.AbortCompleted(token - 1)))
        assertEquals(1, controller.reduce(ReconnectInput.AbortCompleted(token)).size)
    }

    /**
     * Rule 3's state-level idempotence: whichever AbortCompleted copy arrives first wins and the other
     * one changes nothing. Rule 3 never reads the clock, so the reducer cannot tell the watchdog copy
     * from the real one and this test deliberately does NOT claim to cover the watchdog itself - the
     * watchdog lives entirely in the consumers (spec rule 10(b): both producers must exist and the
     * delayed copy must be posted before anything that can throw), so it is a named acceptance item in
     * the Phase 2 and Phase 3 reviews, not something `common` can test.
     */
    @Test
    fun secondAbortCompletedForSameTokenIsIgnored() {
        controller.reduce(ReconnectInput.Connected)
        val abort = failure()

        val effects = controller.reduce(ReconnectInput.AbortCompleted(abort.token))
        val schedule = effects.single() as ReconnectEffect.Schedule
        assertEquals(abort.token, schedule.token)
        val afterFirst = reconnecting()

        assertEquals(emptyList(), controller.reduce(ReconnectInput.AbortCompleted(abort.token)))
        assertEquals(afterFirst, reconnecting(), "the second copy must not touch the state")
        assertEquals(1, reconnecting().attempt)
    }

    @Test
    fun timerFired_startsAttemptOnlyAfterAbortDone() {
        controller.reduce(ReconnectInput.Connected)
        val token = failure().token

        assertEquals(emptyList(), controller.reduce(ReconnectInput.TimerFired(token)))
        controller.reduce(ReconnectInput.AbortCompleted(token))

        val effects = controller.reduce(ReconnectInput.TimerFired(token))
        assertEquals(2, effects.size, "expected StateChanged + StartAttempt, got $effects")
        val state = (effects[0] as ReconnectEffect.StateChanged).state as ReconnectState.Reconnecting
        assertTrue(state.attemptInFlight)
        assertEquals(ReconnectEffect.StartAttempt(token, 1), effects[1])

        // A second timer for the same token is a no-op (the attempt is already running).
        assertEquals(emptyList(), controller.reduce(ReconnectInput.TimerFired(token)))
    }

    @Test
    fun attemptFailed_incrementsAndRotatesToken() {
        val firstToken = driveToAttemptInFlight()

        val effects = controller.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "again"))
        val state = (effects[0] as ReconnectEffect.StateChanged).state as ReconnectState.Reconnecting
        assertEquals(2, state.attempt)
        assertTrue(state.token > firstToken, "token did not rotate: ${state.token} vs $firstToken")
        assertEquals(state.token, (effects[1] as ReconnectEffect.AbortTransport).token)
    }

    @Test
    fun staleFailureWhileWaiting_ignored() {
        // Rule 2: TransportFailed with attemptInFlight == false is stale (the aborted transport's
        // second terminal event) and must not rotate the token or bump the attempt counter.
        controller.reduce(ReconnectInput.Connected)
        val token = failure().token
        val before = reconnecting()

        assertEquals(emptyList(), controller.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "late")))
        assertEquals(before, reconnecting())
        assertEquals(1, controller.reduce(ReconnectInput.AbortCompleted(token)).size)
    }

    @Test
    fun failureWithin10sOfConnected_keepsCounter() {
        driveToAttemptInFlight()
        controller.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "again")) // attempt 2
        assertEquals(2, reconnecting().attempt)

        controller.reduce(ReconnectInput.Connected)
        advance(5_000)
        val effects = controller.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "flap"))

        val state = (effects[0] as ReconnectEffect.StateChanged).state as ReconnectState.Reconnecting
        assertEquals(3, state.attempt, "a flapping link must not reset the backoff")
    }

    @Test
    fun stable10s_thenFailure_resetsTo1() {
        driveToAttemptInFlight()
        controller.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "again")) // attempt 2

        controller.reduce(ReconnectInput.Connected)
        advance(10_000)
        val effects = controller.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "fresh"))

        val state = (effects[0] as ReconnectEffect.StateChanged).state as ReconnectState.Reconnecting
        assertEquals(1, state.attempt)
    }

    @Test
    fun connected_cancelsScheduledTimer() {
        controller.reduce(ReconnectInput.Connected)
        val token = failure().token
        controller.reduce(ReconnectInput.AbortCompleted(token))
        controller.reduce(ReconnectInput.TimerFired(token))

        val effects = controller.reduce(ReconnectInput.Connected)
        assertEquals(2, effects.size, "expected StateChanged + CancelScheduled, got $effects")
        assertEquals(ReconnectState.Connected(now), (effects[0] as ReconnectEffect.StateChanged).state)
        assertEquals(ReconnectEffect.CancelScheduled, effects[1])
    }

    @Test
    fun attemptDeferred_reschedulesWithoutIncrement() {
        val token = driveToAttemptInFlight()
        val attemptBefore = reconnecting().attempt

        val effects = controller.reduce(ReconnectInput.AttemptDeferred(token, 500))

        assertEquals(listOf(ReconnectEffect.Schedule(token, 500)), effects)
        assertEquals(attemptBefore, reconnecting().attempt)
        assertEquals(token, reconnecting().token)
        assertTrue(!reconnecting().attemptInFlight && reconnecting().abortDone)

        // The deferred attempt must be startable again through the normal rule 4 path.
        val restarted = controller.reduce(ReconnectInput.TimerFired(token))
        assertEquals(ReconnectEffect.StartAttempt(token, attemptBefore), restarted[1])
    }

    @Test
    fun permanent_emitsGiveUpAndIdle() {
        val token = driveToAttemptInFlight()

        val effects = controller.reduce(ReconnectInput.TransportFailed(FailureClass.PERMANENT, "noUrl"))

        assertEquals(listOf(ReconnectEffect.GiveUp("noUrl"), ReconnectEffect.StateChanged(ReconnectState.Idle)), effects)
        assertEquals(ReconnectState.Idle, controller.state)
        assertEquals(emptyList(), controller.reduce(ReconnectInput.TimerFired(token)))
    }

    @Test
    fun permanentFromEveryState_givesUpWithoutSchedule() {
        // Rule 1 holds from EVERY state, not only with an attempt in flight (the single state
        // permanent_emitsGiveUpAndIdle covers): the PERMANENT branch must stay ahead of the stale
        // attemptInFlight guard. If it ever moved below it, a PERMANENT failure arriving while the
        // machine waits for the abort or the timer would be dropped silently - no GiveUp, no Idle,
        // stuck in Reconnecting - and every other test here would stay green.
        fun freshController(): ReconnectController = ReconnectController(policy, { now }, AtomicLong(1))

        fun assertGivesUp(label: String, c: ReconnectController) {
            val effects = c.reduce(ReconnectInput.TransportFailed(FailureClass.PERMANENT, "noUrl"))
            assertEquals(
                listOf(ReconnectEffect.GiveUp("noUrl"), ReconnectEffect.StateChanged(ReconnectState.Idle)),
                effects,
                "PERMANENT from $label"
            )
            assertTrue(effects.none { it is ReconnectEffect.Schedule }, "PERMANENT from $label scheduled a retry")
            assertEquals(ReconnectState.Idle, c.state, "PERMANENT from $label left the machine out of Idle")
        }

        // 1) fresh Idle
        assertGivesUp("Idle", freshController())

        // 2) Connected
        assertGivesUp("Connected", freshController().also { it.reduce(ReconnectInput.Connected) })

        // 3) Reconnecting, attemptInFlight == false (still waiting for the abort/timer)
        assertGivesUp("Reconnecting(waiting)", freshController().also {
            it.reduce(ReconnectInput.Connected)
            it.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "boom"))
        })

        // 4) Reconnecting, attemptInFlight == true
        assertGivesUp("Reconnecting(attemptInFlight)", freshController().also {
            it.reduce(ReconnectInput.Connected)
            val token = (it.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "boom"))
                .last() as ReconnectEffect.AbortTransport).token
            it.reduce(ReconnectInput.AbortCompleted(token))
            it.reduce(ReconnectInput.TimerFired(token))
        })
    }

    @Test
    fun stop_invalidatesToken_lateTimerNoop() {
        controller.reduce(ReconnectInput.Connected)
        val token = failure().token
        controller.reduce(ReconnectInput.AbortCompleted(token))

        val effects = controller.reduce(ReconnectInput.Stop)

        assertEquals(listOf(ReconnectEffect.CancelScheduled, ReconnectEffect.StateChanged(ReconnectState.Idle)), effects)
        assertEquals(emptyList(), controller.reduce(ReconnectInput.TimerFired(token)))
        assertEquals(emptyList(), controller.reduce(ReconnectInput.AbortCompleted(token)))

        // A fresh session starts from attempt 1.
        val restart = controller.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "boom"))
        assertEquals(1, ((restart[0] as ReconnectEffect.StateChanged).state as ReconnectState.Reconnecting).attempt)
    }

    private fun snapshot(state: NetworkState, id: String? = "net-1") = NetworkSnapshot(state, id)

    private fun network(state: NetworkState, id: String? = "net-1", changed: Boolean = false) =
        controller.reduce(ReconnectInput.Network(snapshot(state, id), changed))

    /** Connected -> LOST -> AbortCompleted: the machine is waiting on the 15 s blind cadence. */
    private fun driveToWaitingForNetwork(): Long {
        controller.reduce(ReconnectInput.Connected)
        val token = (network(NetworkState.LOST).last() as ReconnectEffect.AbortTransport).token
        controller.reduce(ReconnectInput.AbortCompleted(token))
        return token
    }

    @Test
    fun networkLostWhileConnected_abortsNow() {
        controller.reduce(ReconnectInput.Connected)

        val effects = network(NetworkState.LOST)

        assertEquals(2, effects.size, "expected StateChanged + AbortTransport, got $effects")
        val state = (effects[0] as ReconnectEffect.StateChanged).state as ReconnectState.Reconnecting
        assertEquals("network-lost", state.reason)
        assertEquals(FailureClass.TRANSIENT, state.failureClass)
        assertEquals(1, state.attempt)
        assertTrue(state.waitingForNetwork)
        assertEquals(4_000L, (effects[1] as ReconnectEffect.AbortTransport).watchdogDelayMs)
    }

    @Test
    fun networkLostDuringAbort_doesNotLoseAbortCompleted() {
        controller.reduce(ReconnectInput.Connected)
        val token = failure().token

        // Critical: no CancelScheduled here - the queued ReconnectAbortDone must survive, otherwise
        // rule 3 never runs and nothing is ever scheduled again.
        assertEquals(emptyList(), network(NetworkState.LOST))
        assertTrue(reconnecting().waitingForNetwork)

        val effects = controller.reduce(ReconnectInput.AbortCompleted(token))
        assertEquals(listOf(ReconnectEffect.Schedule(token, 15_000L)), effects)
    }

    @Test
    fun networkLostDuringAttempt_abortsAttempt() {
        val firstToken = driveToAttemptInFlight()

        val effects = network(NetworkState.LOST)

        assertEquals(2, effects.size, "expected StateChanged + AbortTransport, got $effects")
        val state = (effects[0] as ReconnectEffect.StateChanged).state as ReconnectState.Reconnecting
        assertEquals("network-lost", state.reason)
        assertEquals(2, state.attempt)
        assertTrue(state.token > firstToken)
        assertTrue(state.waitingForNetwork && !state.attemptInFlight && !state.abortDone)
    }

    @Test
    fun networkLostWhileWaiting_cancelsAndArms15s() {
        controller.reduce(ReconnectInput.Connected)
        val token = failure().token
        controller.reduce(ReconnectInput.AbortCompleted(token)) // policy delay armed

        val effects = network(NetworkState.LOST)

        assertEquals(listOf(ReconnectEffect.CancelScheduled, ReconnectEffect.Schedule(token, 15_000L)), effects)
        assertTrue(reconnecting().waitingForNetwork)
    }

    @Test
    fun validatedWhileWaiting_schedules300ms() {
        val token = driveToWaitingForNetwork()

        val effects = network(NetworkState.VALIDATED, id = "net-2", changed = true)

        assertEquals(listOf(ReconnectEffect.CancelScheduled, ReconnectEffect.Schedule(token, 300L)), effects)
        assertTrue(!reconnecting().waitingForNetwork)
    }

    @Test
    fun secondValidatedWithin2s_rateLimited() {
        val token = driveToWaitingForNetwork()
        assertEquals(2, network(NetworkState.VALIDATED, id = "net-2", changed = true).size)

        advance(1_500)
        assertEquals(emptyList(), network(NetworkState.VALIDATED, id = "net-2"))

        advance(600) // 2100 ms since the kick
        assertEquals(
            listOf(ReconnectEffect.CancelScheduled, ReconnectEffect.Schedule(token, 300L)),
            network(NetworkState.VALIDATED, id = "net-2")
        )
    }

    @Test
    fun availableSameId_ignored_newId_kicks() {
        val token = driveToWaitingForNetwork()

        assertEquals(emptyList(), network(NetworkState.AVAILABLE, id = "net-1"))
        assertEquals(
            listOf(ReconnectEffect.CancelScheduled, ReconnectEffect.Schedule(token, 300L)),
            network(NetworkState.AVAILABLE, id = "net-2", changed = true)
        )
    }

    @Test
    fun validatedDuringAttempt_setsPendingKick() {
        driveToAttemptInFlight()

        assertEquals(emptyList(), network(NetworkState.VALIDATED))
        assertTrue(reconnecting().pendingKick)

        // When the in-flight attempt fails, rule 3 uses the 300 ms settle instead of the backoff.
        val token = failure("again").token
        assertEquals(listOf(ReconnectEffect.Schedule(token, 300L)), controller.reduce(ReconnectInput.AbortCompleted(token)))
        assertTrue(!reconnecting().pendingKick)
    }

    @Test
    fun networkChangedWhileConnected_abortsNow() {
        controller.reduce(ReconnectInput.Connected)

        val effects = network(NetworkState.VALIDATED, id = "net-2", changed = true)

        assertEquals(2, effects.size, "expected StateChanged + AbortTransport, got $effects")
        val state = (effects[0] as ReconnectEffect.StateChanged).state as ReconnectState.Reconnecting
        assertEquals("network-changed", state.reason)
        assertTrue(!state.waitingForNetwork)
    }

    @Test
    fun validatedSameNetworkWhileConnected_ignored() {
        controller.reduce(ReconnectInput.Connected)
        assertEquals(emptyList(), network(NetworkState.VALIDATED))
        assertTrue(controller.state is ReconnectState.Connected)
    }

    @Test
    fun networkSeededWhileOffline_usesBlindCadence() {
        // Seeding in Idle: events is a replay-less SharedFlow, so a stream started while already
        // offline would otherwise never enter the 15 s blind cadence.
        assertEquals(emptyList(), controller.reduce(ReconnectInput.Network(snapshot(NetworkState.LOST, null), false)))

        val effects = controller.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "boom"))
        val state = (effects[0] as ReconnectEffect.StateChanged).state as ReconnectState.Reconnecting
        assertEquals(1, state.attempt)
        assertTrue(state.waitingForNetwork)

        assertEquals(
            listOf(ReconnectEffect.Schedule(state.token, 15_000L)),
            controller.reduce(ReconnectInput.AbortCompleted(state.token))
        )
    }

    /**
     * Seeding rule (spec:271-272) for EVERY NetworkState, not just the LOST case the round-0 tests cover:
     * in `Idle` a `Network(...)` input returns `[]`, leaves the state `Idle` and only remembers the snapshot,
     * which rule 2 then reads for `waitingForNetwork` and rule 3 for the cadence. This is the whole contract
     * the Phase 2/3 seed call `reduce(Network(networkMonitor.current.value, changedNetwork = false))`
     * (spec:693 RTSP, spec:1033 WebRTC) depends on, and the reducer half of it is complete here.
     */
    @Test
    fun seedingInIdle_isEffectFreeForEveryNetworkState() {
        for (seed in NetworkState.entries) {
            val fresh = ReconnectController(policy, { now }, tokens)

            assertEquals(emptyList(), fresh.reduce(ReconnectInput.Network(snapshot(seed, null), false)), "seed $seed")
            assertEquals(ReconnectState.Idle, fresh.state, "seed $seed")

            // The seeded snapshot is observable only through the next episode: LOST takes rule 3's 15 s blind
            // cadence, every other seed takes the Schedule A backoff (attempt 1 -> ceiling 1000, so 500..1000).
            val state = (fresh.reduce(ReconnectInput.TransportFailed(FailureClass.TRANSIENT, "boom"))[0]
                    as ReconnectEffect.StateChanged).state as ReconnectState.Reconnecting
            assertEquals(seed == NetworkState.LOST, state.waitingForNetwork, "seed $seed")

            val delayMs = (fresh.reduce(ReconnectInput.AbortCompleted(state.token)).single()
                    as ReconnectEffect.Schedule).delayMs
            if (seed == NetworkState.LOST) assertEquals(15_000L, delayMs, "seed $seed")
            else assertTrue(delayMs in 500L..1_000L, "seed $seed: expected Schedule A backoff, got $delayMs")
        }
    }
}
