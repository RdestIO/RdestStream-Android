package info.dvkr.screenstream.common.stop

/**
 * Called on every `stopStream` of a module, with its raw stop reason (see [StopCauses]): also for a stop
 * with no live session behind it, and again when a teardown that threw re-enters `stopStream`.
 * Called on the module's own thread inside its teardown: an implementation must return at once and must
 * not throw - anything slow (the server report) belongs in its own scope.
 *
 * @param wasLive a real (live) session ended: capture had started. `false` for a start that failed or was
 * cancelled, and for a stop with no session running.
 */
public fun interface StreamStopListener {
    public fun onSessionEnded(reason: String?, wasLive: Boolean)
}
