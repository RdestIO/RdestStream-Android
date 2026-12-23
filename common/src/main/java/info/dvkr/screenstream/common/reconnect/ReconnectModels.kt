package info.dvkr.screenstream.common.reconnect

import java.util.concurrent.atomic.AtomicLong

/** How a transport failure should be retried. PERMANENT never starts a reconnect loop. */
public enum class FailureClass { TRANSIENT, SLOW_RETRY, PERMANENT }

/** Default-network state as reported by NetworkMonitor. */
public enum class NetworkState { UNKNOWN, LOST, AVAILABLE, VALIDATED }

/** Last known default network. [networkId] is `Network.toString()`, null when unknown. */
public data class NetworkSnapshot(val state: NetworkState, val networkId: String?)

public sealed interface ReconnectState {
    public data object Idle : ReconnectState

    /** [sinceMs] is the clock() value of the moment the transport came up (stability window source). */
    public data class Connected(val sinceMs: Long) : ReconnectState

    public data class Reconnecting(
        val attempt: Int,
        val token: Long,
        val failureClass: FailureClass,
        val reason: String,
        val waitingForNetwork: Boolean,
        val abortDone: Boolean,
        val attemptInFlight: Boolean,
        val pendingKick: Boolean
    ) : ReconnectState
}

public sealed interface ReconnectInput {
    /** Transport is really up (RTSP: OnStreaming, WebRTC: PublisherConnected). */
    public data object Connected : ReconnectInput
    public data class TransportFailed(val failureClass: FailureClass, val reason: String) : ReconnectInput
    public data class AbortCompleted(val token: Long) : ReconnectInput
    public data class TimerFired(val token: Long) : ReconnectInput
    public data class AttemptDeferred(val token: Long, val delayMs: Long) : ReconnectInput
    public data class Network(val snapshot: NetworkSnapshot, val changedNetwork: Boolean) : ReconnectInput
    public data object Stop : ReconnectInput
}

public sealed interface ReconnectEffect {
    /**
     * Abort the live transport. The caller owes two things: run the abort and post AbortCompleted(token)
     * once the closing job is joined, AND post a delayed AbortCompleted(token) after [watchdogDelayMs]
     * (join cap + 1 s) so a cancelled abort scope cannot wedge the state machine.
     *
     * A caller with nothing to join may feed AbortCompleted(token) back synchronously (an immediate
     * completion in place of the join) - but as well as the delayed copy, never instead of it: skip the
     * copy and that one call becomes the ONLY producer of the input, so if it throws the machine stays in
     * Reconnecting(abortDone = false) with nothing scheduled - precisely the wedge the delayed copy exists
     * to prevent. Rule 3 ignores whichever copy arrives second, so posting both is always safe.
     */
    public data class AbortTransport(val token: Long, val watchdogDelayMs: Long) : ReconnectEffect
    public data class Schedule(val token: Long, val delayMs: Long) : ReconnectEffect

    /** Clear the RECONNECT_TIMER queue only — never the RECONNECT_ABORT queue. */
    public data object CancelScheduled : ReconnectEffect
    public data class StartAttempt(val token: Long, val attempt: Int) : ReconnectEffect
    public data class StateChanged(val state: ReconnectState) : ReconnectEffect
    public data class GiveUp(val reason: String) : ReconnectEffect
}

/**
 * Tokens are process-wide on purpose: the RTSP client controller is recreated on InitState, so a
 * per-controller counter would let a late AbortCompleted from the old controller match a small token
 * of the fresh one.
 */
public object ReconnectTokens {
    public val GLOBAL: AtomicLong = AtomicLong(1)
}
