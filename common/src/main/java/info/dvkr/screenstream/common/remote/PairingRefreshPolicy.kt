package info.dvkr.screenstream.common.remote

/**
 * Answers one question for the paired-device screen: may we ask the companion server for the
 * configuration again right now?
 *
 * The refresh used to run exactly once, when the screen's view model was created. A single failure -
 * the phone was in a lift, the server was restarting - left the "Offline, using saved configuration"
 * banner on screen for as long as that view model lived, with no retry when the network came back.
 * Measured on a Cat S62 Pro: banner up, then 40 s with the network restored and the device answering
 * `GET /api/v1/healthz` with 200, and still no second attempt. Worse than the stale banner, the
 * device also kept whatever publish address it had cached, so a server-side change made while it was
 * offline could not reach it until someone re-opened the screen.
 *
 * Two rules, and they are both here so a JVM test can hold them (`:app` has no test source set):
 *
 * 1. Retry only while we believe we are offline. A refresh that succeeded is not re-run on every
 *    network blip or every return to the app; picking up later server-side edits is a different
 *    feature with a different cost.
 * 2. Never retry more often than [MIN_INTERVAL_MS]. Both triggers - connectivity returning and the
 *    app coming back to the foreground - can fire together and repeatedly (Wi-Fi flapping at the edge
 *    of a cell), and each refresh is a network round trip that also rewrites settings.
 */
public object PairingRefreshPolicy {

    /** Floor between two refresh attempts, on any trigger. */
    public const val MIN_INTERVAL_MS: Long = 5_000

    /**
     * @param offline the last refresh failed and the screen is showing cached configuration.
     * @param nowMs a monotonic clock (`SystemClock.elapsedRealtime`), not wall time.
     * @param lastAttemptAtMs when the last refresh was STARTED on that same clock, or null if none has been.
     */
    public fun shouldRetry(offline: Boolean, nowMs: Long, lastAttemptAtMs: Long?): Boolean {
        if (offline.not()) return false
        if (lastAttemptAtMs == null) return true
        val elapsed = nowMs - lastAttemptAtMs
        // A negative gap means the caller handed us a clock that moved backwards. Treat it as "long
        // enough ago" rather than locking the retry out forever on a value we cannot trust.
        return elapsed < 0 || elapsed >= MIN_INTERVAL_MS
    }
}
