package info.dvkr.screenstream.remote

import info.dvkr.screenstream.pairing.ServerRecordingResult

/**
 * The paired stream's recording on the server, as the paired card shows it. [enabled] is null until the first read,
 * [pending] is true while a change waits for the server's answer, [failed] marks the last change as not applied.
 */
internal data class ServerRecordingState(
    val supported: Boolean = true,
    val enabled: Boolean? = null,
    val pending: Boolean = false,
    val failed: Boolean = false
)

/**
 * The rules of the "Recording on the server" switch, without I/O. Not thread-safe: [ServerRecordingController] calls
 * it under a lock.
 *
 * A read is dropped while a change is pending, when it began before the last change the server confirmed (its answer
 * may predate that change) or before the last [reset] (it describes the old pairing), and once the switch is hidden.
 * The answer to a change is dropped unless that change is pending, so one sent under the old pairing is ignored. A state
 * without `record_enabled`, or a change answered with 404/405, hides the switch until [reset].
 */
internal class ServerRecordingSwitch {

    var state: ServerRecordingState = ServerRecordingState()
        private set

    private var lastReadId = 0L

    // Reads with an id up to this one began before the last confirmed change or the last reset.
    private var lastStaleReadId = 0L

    fun beginRead(): Long = ++lastReadId

    fun onRead(readId: Long, recordEnabled: Boolean?) {
        if (state.supported.not() || state.pending || readId <= lastStaleReadId) return
        state = if (recordEnabled == null) state.copy(supported = false) else state.copy(enabled = recordEnabled)
    }

    fun beginWrite(): Boolean {
        if (state.supported.not() || state.enabled == null || state.pending) return false
        // A new attempt takes the place of the last failure: its line goes, and a second failure shows it anew.
        state = state.copy(pending = true, failed = false)
        return true
    }

    fun onWritten(enabled: Boolean) {
        if (state.pending.not()) return
        lastStaleReadId = lastReadId
        state = state.copy(enabled = enabled, pending = false)
    }

    fun onWriteNotSupported() {
        if (state.pending.not()) return
        state = state.copy(supported = false, pending = false)
    }

    fun onWriteFailed() {
        if (state.pending.not()) return
        state = state.copy(pending = false, failed = true)
    }

    /** Applies the outcome of the write [beginWrite] started. Any failure, of whatever type, leaves the old value. */
    fun onWriteFinished(outcome: Result<ServerRecordingResult>) {
        when (val result = outcome.getOrNull()) {
            is ServerRecordingResult.Applied -> onWritten(result.enabled)
            ServerRecordingResult.NotSupported -> onWriteNotSupported()
            null -> onWriteFailed()
        }
    }

    fun clearFailure() {
        state = state.copy(failed = false)
    }

    fun reset() {
        lastStaleReadId = lastReadId
        state = ServerRecordingState()
    }
}
