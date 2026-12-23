package info.dvkr.screenstream.common.remote

/**
 * Remembers the last remote-stop marker this PROCESS actually observed and answers the only question
 * the poll loop has: "did the operator press Stop since we last looked?".
 *
 * Why the memory cannot be per-poll-run: the loop used to take its baseline on the FIRST SUCCESSFUL
 * poll of a run. With auto-reconnect a session is designed to survive an arbitrarily long outage, so a
 * run can begin while the phone cannot reach the server; every poll then fails into the network catch
 * and `haveBaseline` stays false. The first poll that succeeds after connectivity returns therefore
 * adopted the operator's press as its own baseline and compared that value against itself forever -
 * the remote kill switch silently dead for the rest of the session, while capture, encoders, the
 * foreground service and the wake locks kept running with no way for the operator to end them. The
 * same re-baseline happened on every `isStreaming` flap (microphone toggle, restart), which the spec
 * forbids. Holding the marker for the life of the process fixes both: no run can adopt a value that
 * appeared while the device was blind, because a previous run already recorded what it saw.
 *
 * Comparing against the PREVIOUS observed value is equivalent to comparing against a session baseline:
 * the marker only ever changes when an operator presses Stop, so any change is a fresh command. The
 * marker is recorded on the acting path too, which is what keeps a command that already stopped one
 * session from stopping the next one.
 *
 * NOT thread-safe by design: the caller is a single coroutine on `Dispatchers.Main.immediate`.
 *
 * Residual gap, deliberately not closed here: a COLD process start whose very first successful poll
 * lands after the outage still adopts that marker. Closing it needs the marker persisted in settings
 * or a server-side ack of the applied marker. It must NOT be closed by treating an unseen marker as
 * fresh - `stop_requested_at` is never cleared server-side, so after any first remote stop the column
 * is permanently non-null and every offline-start session would be killed the moment connectivity
 * returned, regressing the designed start-while-offline path.
 */
public class RemoteStopMarkerTracker {

    private var lastMarker: String? = null
    private var observedOnce: Boolean = false

    /**
     * Feeds one successfully polled marker ([marker] is the server's `stopRequestedAt`, null when no
     * Stop was ever requested) and returns true when it is a fresh remote Stop that must be acted on.
     * Never call it for a FAILED poll: a network error must leave the memory untouched.
     */
    public fun onMarkerObserved(marker: String?): Boolean {
        val stopRequested = observedOnce && marker != null && marker != lastMarker
        lastMarker = marker
        observedOnce = true
        return stopRequested
    }
}
