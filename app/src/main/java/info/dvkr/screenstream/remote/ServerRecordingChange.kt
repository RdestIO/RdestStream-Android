package info.dvkr.screenstream.remote

/**
 * Which changes of the paired stream's recording on the server are signalled: a value that a read brings in while
 * the stream runs and that this phone did not set. Without I/O; [ServerRecordingController] applies it to every step
 * of its [ServerRecordingSwitch].
 */
internal object ServerRecordingChange {

    data class Notify(val enabled: Boolean)

    /**
     * [previous] is the value known before, null when there is none (process start, a new pairing). [byThisPhone] is
     * true for a value this phone's own change set, or while that change is pending.
     */
    fun of(previous: Boolean?, current: Boolean, byThisPhone: Boolean, streaming: Boolean): Notify? = when {
        previous == null || previous == current || byThisPhone -> null
        // The server records only a stream; outside one the switch shows the value.
        streaming.not() -> null
        else -> Notify(current)
    }

    /**
     * The rule for one step of the switch. The step out of a pending change is this phone's own write: reads are
     * dropped while a change is pending, so its answer is the only thing that step can apply.
     */
    fun of(before: ServerRecordingState, after: ServerRecordingState, streaming: Boolean): Notify? {
        val current = after.known ?: return null
        return of(before.known, current, byThisPhone = before.pending || after.pending, streaming)
    }
}

/** The stream button's dot: the stream runs and the server last said it records. */
internal fun ServerRecordingState.recordsStream(streaming: Boolean): Boolean = streaming && known == true

// A switch hidden for a server without `record_enabled` may still hold a value from before.
private val ServerRecordingState.known: Boolean?
    get() = enabled.takeIf { supported }
