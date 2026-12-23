package info.dvkr.screenstream.viewer

/** Why a preview closed; [Closed][PreviewPhase.Closed] without one is a close the user asked for or a logout. */
internal sealed interface CloseMessage {
    data object NoAccess : CloseMessage
    data object StreamGone : CloseMessage

    /** [codec]: null when the server found no codec of the stream in the offer. */
    data class NoDecoder(val codec: String?) : CloseMessage
    data class Overloaded(val codec: String) : CloseMessage

    /** The player cannot receive on this phone at all. */
    data object PlayerUnavailable : CloseMessage

    /** The playback's WHEP address is one the player cannot send to. */
    data object UnsupportedAddress : CloseMessage
}

internal sealed interface PreviewPhase {
    data class Connecting(val failures: Int) : PreviewPhase

    /** [failures]: those before this connection, which a loss continues from until it has stayed up [PreviewMachine.CONNECTED_FOR_MS]; 0 after. */
    data class Playing(val failures: Int) : PreviewPhase
    data class Reconnecting(val failures: Int, val delayMs: Long) : PreviewPhase
    data class Stopped(val reason: StopReasonText?, val failures: Int) : PreviewPhase
    data class Closed(val message: CloseMessage?) : PreviewPhase
}

/**
 * [seq]: the last id handed out. [attempt]: the WHEP attempt that runs. [pending]: the playback request, wait, poll or connection watch
 * the machine awaits. [check]: the access check it awaits while playing, never together with [pending]. Each is [PreviewMachine.NONE]
 * when there is none; an input whose id is none of them is stale.
 */
internal data class PreviewState(val phase: PreviewPhase, val seq: Long, val attempt: Long, val pending: Long, val check: Long = PreviewMachine.NONE)

/**
 * What the controller does after a step, in the step's order. A [RequestPlayback] is answered with [PreviewInput.PlaybackIssued],
 * [PreviewInput.PlaybackUnusable] or [PreviewInput.PlaybackFailed]; after its delay, a [Wait] with [PreviewInput.TimerFired], a [Poll]
 * with [PreviewInput.Polled] or [PreviewInput.PollFailed], a [WatchConnection] with [PreviewInput.ConnectedFor10s] and a [CheckAccess]
 * with [PreviewInput.AccessChecked] or [PreviewInput.AccessCheckFailed]; each with its id.
 *
 * Each of them is answered exactly once while its id is [PreviewState.pending] ([PreviewState.check] for a [CheckAccess]): the state that
 * awaits it moves on only then. Once its id is no longer awaited, it is not acted on (a stale [Poll] or [CheckAccess] would cost a list
 * read) and its answer changes nothing; it may be cancelled.
 *
 * The effect that starts work which answers the machine ([RequestPlayback], [StartWhep], [Wait], [Poll], [WatchConnection],
 * [CheckAccess]) comes last in its step, and there is at most one: run in place, that work may step the machine again before the step's
 * other effects are carried out.
 */
internal sealed interface PreviewEffect {
    data class RequestPlayback(val id: Long) : PreviewEffect
    data class StartWhep(val attempt: Long) : PreviewEffect
    data object StopWhep : PreviewEffect
    data class Wait(val id: Long, val delayMs: Long) : PreviewEffect
    data class Poll(val id: Long, val delayMs: Long) : PreviewEffect
    data class WatchConnection(val id: Long, val delayMs: Long) : PreviewEffect

    /** Reads the stream list through the session after [delayMs]. */
    data class CheckAccess(val id: Long, val delayMs: Long) : PreviewEffect
    data object RefreshList : PreviewEffect
}

/**
 * The answers to [PreviewEffect]s and the player's events. `WhepEvent.SurfaceFailed` concerns one surface whatever its
 * attempt, and sound follows `WhepEvent.AudioReceived`: neither goes through the machine.
 */
internal sealed interface PreviewInput {
    data class PlaybackIssued(val id: Long) : PreviewInput

    /** The playback was issued with a WHEP address the player cannot send to, such as a host name `java.net.URI` refuses. */
    data class PlaybackUnusable(val id: Long) : PreviewInput
    data class PlaybackFailed(val id: Long, val error: ViewerApiError) : PreviewInput
    data class Connected(val attempt: Long) : PreviewInput

    /** The connection has stayed up [PreviewMachine.CONNECTED_FOR_MS]. */
    data class ConnectedFor10s(val id: Long) : PreviewInput
    data class Lost(val attempt: Long) : PreviewInput
    data class WhepRejected(val attempt: Long, val status: Int?, val codecMismatch: Boolean) : PreviewInput
    data class CannotDecode(val attempt: Long, val codec: String?, val overloaded: Boolean) : PreviewInput
    data class Unavailable(val attempt: Long) : PreviewInput
    data class TimerFired(val id: Long) : PreviewInput
    data class Polled(val id: Long, val stream: ViewerStream?) : PreviewInput

    /** [error]: null when the list could not be read for a reason the controller does not name. */
    data class PollFailed(val id: Long, val error: ViewerApiError? = null) : PreviewInput

    /** [stream]: the preview's stream as the list shows it, null when the list no longer has it. */
    data class AccessChecked(val id: Long, val stream: ViewerStream?) : PreviewInput

    /** [error]: as for [PollFailed]. */
    data class AccessCheckFailed(val id: Long, val error: ViewerApiError? = null) : PreviewInput
    data object Close : PreviewInput
}

internal class PreviewStep(val state: PreviewState, val effects: List<PreviewEffect>)

/**
 * One preview from its open to its close, as a function of (state, input). An input of another attempt or request, any
 * input to [PreviewPhase.Closed] and any pair the table in [next] does not name leave the state as it is, with no effects.
 */
internal object PreviewMachine {
    val RECONNECT_DELAYS_MS: List<Long> = listOf(1_000L, 2_000L, 5_000L, 10_000L)
    const val POLL_INTERVAL_MS: Long = 10_000L

    /** A connection that stays up this long starts the delays over. */
    const val CONNECTED_FOR_MS: Long = 10_000L

    /** While playing, from [CONNECTED_FOR_MS] on, the session and the stream's place in the list are checked this often. */
    const val ACCESS_CHECK_INTERVAL_MS: Long = 300_000L
    const val NONE: Long = -1L

    /** Ids start after [baseId], which must be at least every id of the preview before, so none of its late inputs matches; below 0 it is 0. */
    fun start(baseId: Long): PreviewStep {
        val id = baseId.coerceAtLeast(0L) + 1
        return PreviewStep(PreviewState(PreviewPhase.Connecting(0), seq = id, attempt = NONE, pending = id), listOf(PreviewEffect.RequestPlayback(id)))
    }

    /** 1 s, 2 s, 5 s, then 10 s; a count below 1 counts as 1. */
    fun delayFor(failures: Int): Long = RECONNECT_DELAYS_MS[failures.coerceIn(1, RECONNECT_DELAYS_MS.size) - 1]

    fun next(state: PreviewState, input: PreviewInput): PreviewStep {
        val phase = state.phase
        if (phase is PreviewPhase.Closed || !isCurrent(state, input)) return PreviewStep(state, emptyList())
        return when {
            input is PreviewInput.Close -> closed(state, null, PreviewEffect.StopWhep)

            phase is PreviewPhase.Connecting && input is PreviewInput.PlaybackIssued -> {
                val attempt = state.seq + 1
                PreviewStep(state.copy(seq = attempt, attempt = attempt, pending = NONE), listOf(PreviewEffect.StartWhep(attempt)))
            }

            phase is PreviewPhase.Connecting && input is PreviewInput.PlaybackUnusable ->
                closed(state, CloseMessage.UnsupportedAddress, PreviewEffect.StopWhep)

            phase is PreviewPhase.Connecting && input is PreviewInput.PlaybackFailed -> when (input.error) {
                is ViewerApiError.NoAccess -> closed(state, CloseMessage.NoAccess, PreviewEffect.StopWhep, PreviewEffect.RefreshList)
                is ViewerApiError.StreamNotFound -> closed(state, CloseMessage.StreamGone, PreviewEffect.StopWhep, PreviewEffect.RefreshList)
                is ViewerApiError.Unauthorized, is ViewerApiError.AccountBlocked -> closed(state, null, PreviewEffect.StopWhep)
                is ViewerApiError.Network, is ViewerApiError.Unexpected -> reconnect(state, phase.failures + 1, stopWhep = false)
            }

            phase is PreviewPhase.Connecting && input is PreviewInput.Connected -> {
                val id = state.seq + 1
                PreviewStep(
                    state.copy(phase = PreviewPhase.Playing(phase.failures), seq = id, pending = id),
                    listOf(PreviewEffect.WatchConnection(id, CONNECTED_FOR_MS))
                )
            }

            phase is PreviewPhase.Playing && input is PreviewInput.ConnectedFor10s -> checkAccess(state.copy(phase = PreviewPhase.Playing(0), pending = NONE))

            // Only a session that has ended, or a stream the list no longer has, closes: the connection itself decides the rest.
            phase is PreviewPhase.Playing && input is PreviewInput.AccessChecked ->
                if (input.stream == null) closed(state, CloseMessage.StreamGone, PreviewEffect.StopWhep, PreviewEffect.RefreshList) else checkAccess(state)

            phase is PreviewPhase.Playing && input is PreviewInput.AccessCheckFailed -> when (input.error) {
                is ViewerApiError.Unauthorized, is ViewerApiError.AccountBlocked -> closed(state, null, PreviewEffect.StopWhep)
                else -> checkAccess(state)
            }

            phase is PreviewPhase.Connecting && input is PreviewInput.Lost -> reconnect(state, phase.failures + 1, stopWhep = true)
            phase is PreviewPhase.Playing && input is PreviewInput.Lost -> reconnect(state, phase.failures + 1, stopWhep = true)

            phase is PreviewPhase.Connecting && input is PreviewInput.WhepRejected -> when {
                input.codecMismatch -> closed(state, CloseMessage.NoDecoder(null), PreviewEffect.StopWhep)
                input.status == 404 -> {
                    val firstDelay = if (phase.failures == 0) 0L else delayFor(phase.failures)
                    poll(state, PreviewPhase.Stopped(null, phase.failures), firstDelay, PreviewEffect.StopWhep)
                }

                else -> reconnect(state, phase.failures + 1, stopWhep = true)
            }

            input is PreviewInput.CannotDecode -> {
                val message = if (input.overloaded) CloseMessage.Overloaded(input.codec ?: "?") else CloseMessage.NoDecoder(input.codec)
                closed(state, message, PreviewEffect.StopWhep)
            }

            input is PreviewInput.Unavailable -> closed(state, CloseMessage.PlayerUnavailable, PreviewEffect.StopWhep)

            phase is PreviewPhase.Reconnecting && input is PreviewInput.TimerFired -> requestPlayback(state, PreviewPhase.Connecting(phase.failures))

            phase is PreviewPhase.Stopped && input is PreviewInput.Polled -> {
                val stream = input.stream
                when {
                    stream == null -> closed(state, CloseMessage.StreamGone, PreviewEffect.RefreshList)
                    stream.online -> requestPlayback(state, PreviewPhase.Connecting(phase.failures + 1))
                    else -> poll(state, PreviewPhase.Stopped(StopReasonText.of(stream.stopReason, stream.kind), phase.failures), POLL_INTERVAL_MS)
                }
            }

            phase is PreviewPhase.Stopped && input is PreviewInput.PollFailed -> when (input.error) {
                is ViewerApiError.Unauthorized, is ViewerApiError.AccountBlocked -> closed(state, null, PreviewEffect.StopWhep)
                else -> poll(state, phase, POLL_INTERVAL_MS)
            }

            else -> PreviewStep(state, emptyList())
        }
    }

    private fun isCurrent(state: PreviewState, input: PreviewInput): Boolean = when (input) {
        is PreviewInput.PlaybackIssued -> awaited(input.id, state.pending)
        is PreviewInput.PlaybackUnusable -> awaited(input.id, state.pending)
        is PreviewInput.PlaybackFailed -> awaited(input.id, state.pending)
        is PreviewInput.ConnectedFor10s -> awaited(input.id, state.pending)
        is PreviewInput.TimerFired -> awaited(input.id, state.pending)
        is PreviewInput.Polled -> awaited(input.id, state.pending)
        is PreviewInput.PollFailed -> awaited(input.id, state.pending)
        is PreviewInput.AccessChecked -> awaited(input.id, state.check)
        is PreviewInput.AccessCheckFailed -> awaited(input.id, state.check)
        is PreviewInput.Connected -> awaited(input.attempt, state.attempt)
        is PreviewInput.Lost -> awaited(input.attempt, state.attempt)
        is PreviewInput.WhepRejected -> awaited(input.attempt, state.attempt)
        is PreviewInput.CannotDecode -> awaited(input.attempt, state.attempt)
        is PreviewInput.Unavailable -> awaited(input.attempt, state.attempt)
        PreviewInput.Close -> true
    }

    private fun awaited(id: Long, current: Long): Boolean = id != NONE && id == current

    private fun closed(state: PreviewState, message: CloseMessage?, vararg effects: PreviewEffect): PreviewStep =
        PreviewStep(state.copy(phase = PreviewPhase.Closed(message), attempt = NONE, pending = NONE, check = NONE), effects.toList())

    private fun reconnect(state: PreviewState, failures: Int, stopWhep: Boolean): PreviewStep {
        val id = state.seq + 1
        val delayMs = delayFor(failures)
        val wait = PreviewEffect.Wait(id, delayMs)
        return PreviewStep(
            state.copy(phase = PreviewPhase.Reconnecting(failures, delayMs), seq = id, attempt = NONE, pending = id, check = NONE),
            if (stopWhep) listOf(PreviewEffect.StopWhep, wait) else listOf(wait)
        )
    }

    private fun checkAccess(state: PreviewState): PreviewStep {
        val id = state.seq + 1
        return PreviewStep(state.copy(seq = id, check = id), listOf(PreviewEffect.CheckAccess(id, ACCESS_CHECK_INTERVAL_MS)))
    }

    private fun requestPlayback(state: PreviewState, phase: PreviewPhase.Connecting): PreviewStep {
        val id = state.seq + 1
        return PreviewStep(state.copy(phase = phase, seq = id, attempt = NONE, pending = id), listOf(PreviewEffect.RequestPlayback(id)))
    }

    private fun poll(state: PreviewState, phase: PreviewPhase.Stopped, delayMs: Long, vararg before: PreviewEffect): PreviewStep {
        val id = state.seq + 1
        return PreviewStep(state.copy(phase = phase, seq = id, attempt = NONE, pending = id), before.toList() + PreviewEffect.Poll(id, delayMs))
    }
}
