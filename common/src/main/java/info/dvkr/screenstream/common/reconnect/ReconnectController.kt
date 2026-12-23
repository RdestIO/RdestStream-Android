package info.dvkr.screenstream.common.reconnect

import java.util.concurrent.atomic.AtomicLong

/**
 * Pure reducer of the reconnect state machine. No coroutines, no Android classes, never throws:
 * both modules call [reduce] straight from their HandlerThread, where an escaped exception becomes
 * HandleMessageException and wipes the cached consent Intent.
 *
 * [clock] is SystemClock::elapsedRealtime in production and a fake clock in tests.
 * [tokens] defaults to the process-wide source; see ReconnectTokens.
 */
public class ReconnectController(
    private val policy: ReconnectPolicy,
    private val clock: () -> Long,
    private val tokens: AtomicLong = ReconnectTokens.GLOBAL
) {
    /**
     * Current machine state. Confined to the owning module HandlerThread exactly like [reduce] - it is
     * a plain non-volatile var, so it must never be read from another thread. Phase 2/3 consumers take
     * the state they render from the StateChanged effect, which [reduce] returns on that same thread.
     */
    public var state: ReconnectState = ReconnectState.Idle
        private set

    /** Last network snapshot seen, updated by every Network input (including in Idle, for seeding). */
    private var lastNetwork: NetworkSnapshot = NetworkSnapshot(NetworkState.UNKNOWN, null)

    /** Rate limiter base for rule 7. The sentinel keeps the first kick allowed right after boot. */
    private var lastKickMs: Long = Long.MIN_VALUE / 2

    /** Survives a Connected episode so a flapping link cannot reset the backoff (rules 2 and 5). */
    private var attemptCount: Int = 0

    public fun reduce(input: ReconnectInput): List<ReconnectEffect> = when (input) {
        is ReconnectInput.Connected -> onConnected()
        is ReconnectInput.TransportFailed -> onTransportFailed(input.failureClass, input.reason)
        is ReconnectInput.AbortCompleted -> onAbortCompleted(input.token)
        is ReconnectInput.TimerFired -> onTimerFired(input.token)
        is ReconnectInput.AttemptDeferred -> onAttemptDeferred(input.token, input.delayMs)
        is ReconnectInput.Network -> onNetwork(input.snapshot, input.changedNetwork)
        is ReconnectInput.Stop -> onStop()
    }

    // Rule 5: the attempt counter is NOT reset here; rule 2 judges the 10 s stability window instead.
    private fun onConnected(): List<ReconnectEffect> {
        val next = ReconnectState.Connected(clock())
        state = next
        return listOf(ReconnectEffect.StateChanged(next), ReconnectEffect.CancelScheduled)
    }

    // Rules 1 and 2.
    private fun onTransportFailed(failureClass: FailureClass, reason: String): List<ReconnectEffect> {
        if (failureClass == FailureClass.PERMANENT) {
            tokens.incrementAndGet()            // invalidate every in-flight timer and abort
            attemptCount = 0
            state = ReconnectState.Idle
            return listOf(ReconnectEffect.GiveUp(reason), ReconnectEffect.StateChanged(ReconnectState.Idle))
        }
        val current = state
        // Stale: the aborted transport's second terminal event (OnError then OnDisconnect).
        if (current is ReconnectState.Reconnecting && !current.attemptInFlight) return emptyList()
        return beginReconnect(failureClass, reason)
    }

    // Rule 3: idempotent on purpose - the abort watchdog delivers a second AbortCompleted.
    private fun onAbortCompleted(token: Long): List<ReconnectEffect> {
        val current = state as? ReconnectState.Reconnecting ?: return emptyList()
        if (current.token != token || current.abortDone) return emptyList()
        val next: ReconnectState.Reconnecting
        val delayMs: Long
        when {
            lastNetwork.state == NetworkState.LOST -> {
                delayMs = policy.config.blindRetryMs
                next = current.copy(abortDone = true, waitingForNetwork = true)
            }
            current.pendingKick -> {
                delayMs = policy.config.kickSettleMs
                next = current.copy(abortDone = true, pendingKick = false)
            }
            else -> {
                delayMs = policy.delayMs(current.attempt, current.failureClass)
                next = current.copy(abortDone = true)
            }
        }
        state = next
        return listOf(ReconnectEffect.Schedule(token, delayMs))
    }

    // Rule 4.
    private fun onTimerFired(token: Long): List<ReconnectEffect> {
        val current = state as? ReconnectState.Reconnecting ?: return emptyList()
        if (current.token != token || !current.abortDone || current.attemptInFlight) return emptyList()
        val next = current.copy(attemptInFlight = true)
        state = next
        return listOf(ReconnectEffect.StateChanged(next), ReconnectEffect.StartAttempt(token, next.attempt))
    }

    // Rule 9: the only legal way to defer an attempt; attempt and token stay put.
    private fun onAttemptDeferred(token: Long, delayMs: Long): List<ReconnectEffect> {
        val current = state as? ReconnectState.Reconnecting ?: return emptyList()
        if (current.token != token || !current.attemptInFlight) return emptyList()
        state = current.copy(attemptInFlight = false)
        return listOf(ReconnectEffect.Schedule(token, delayMs))
    }

    // Rule 8.
    private fun onStop(): List<ReconnectEffect> {
        tokens.incrementAndGet()
        attemptCount = 0
        state = ReconnectState.Idle
        return listOf(ReconnectEffect.CancelScheduled, ReconnectEffect.StateChanged(ReconnectState.Idle))
    }

    // Rules 6 and 7. lastNetwork is updated for EVERY network input, Idle included, so the reducer
    // can be seeded with the network state at stream start.
    private fun onNetwork(snapshot: NetworkSnapshot, changedNetwork: Boolean): List<ReconnectEffect> {
        lastNetwork = snapshot
        return when (snapshot.state) {
            NetworkState.LOST -> onNetworkLost()
            NetworkState.VALIDATED -> onNetworkUp(changedNetwork)
            NetworkState.AVAILABLE -> if (changedNetwork) onNetworkUp(true) else emptyList()
            NetworkState.UNKNOWN -> emptyList()
        }
    }

    // Rule 6.
    private fun onNetworkLost(): List<ReconnectEffect> {
        val current = state
        return when {
            current is ReconnectState.Connected -> beginReconnect(FailureClass.TRANSIENT, "network-lost")

            // An attempt burning 8 s connect + 20 s handshake on a dead interface is killed at once.
            current is ReconnectState.Reconnecting && current.attemptInFlight ->
                beginReconnect(FailureClass.TRANSIENT, "network-lost")

            current is ReconnectState.Reconnecting && current.abortDone -> {
                state = current.copy(waitingForNetwork = true)
                listOf(ReconnectEffect.CancelScheduled, ReconnectEffect.Schedule(current.token, policy.config.blindRetryMs))
            }

            // Abort still running: emitting CancelScheduled here would be caught by the module's
            // removeMessages and could also drop the queued abort-done message in a shared queue.
            // Rule 3 will pick the 15 s blind cadence from lastNetwork when the abort completes.
            current is ReconnectState.Reconnecting -> {
                state = current.copy(waitingForNetwork = true)
                emptyList()
            }

            else -> emptyList()
        }
    }

    // Rule 7: VALIDATED, or AVAILABLE on a new network id.
    private fun onNetworkUp(changedNetwork: Boolean): List<ReconnectEffect> {
        val current = state
        val now = clock()
        return when {
            // Old sockets are pinned to the dying network.
            current is ReconnectState.Connected ->
                if (changedNetwork) beginReconnect(FailureClass.TRANSIENT, "network-changed") else emptyList()

            current is ReconnectState.Reconnecting && current.attemptInFlight -> {
                state = current.copy(pendingKick = true)
                emptyList()
            }

            current is ReconnectState.Reconnecting && current.abortDone &&
                    now - lastKickMs >= policy.config.kickMinIntervalMs -> {
                lastKickMs = now
                state = current.copy(waitingForNetwork = false)
                listOf(ReconnectEffect.CancelScheduled, ReconnectEffect.Schedule(current.token, policy.config.kickSettleMs))
            }

            else -> emptyList()
        }
    }

    private fun beginReconnect(failureClass: FailureClass, reason: String): List<ReconnectEffect> {
        val now = clock()
        val current = state
        val attempt = when {
            current is ReconnectState.Idle -> 1
            current is ReconnectState.Connected && now - current.sinceMs >= policy.config.stableResetMs -> 1
            else -> attemptCount + 1
        }
        val token = tokens.incrementAndGet()
        attemptCount = attempt
        val next = ReconnectState.Reconnecting(
            attempt = attempt,
            token = token,
            failureClass = failureClass,
            reason = reason,
            waitingForNetwork = lastNetwork.state == NetworkState.LOST,
            abortDone = false,
            attemptInFlight = false,
            // Carried over so rule 7's pendingKick survives the attempt that was running when the
            // network came back; rule 3 then uses the 300 ms settle instead of the full backoff.
            pendingKick = (current as? ReconnectState.Reconnecting)?.pendingKick == true
        )
        state = next
        return listOf(
            ReconnectEffect.StateChanged(next),
            ReconnectEffect.AbortTransport(token, policy.config.abortWatchdogMs)
        )
    }
}
