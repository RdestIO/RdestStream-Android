package info.dvkr.screenstream.rtsp.internal

import info.dvkr.screenstream.common.reconnect.FailureClass
import info.dvkr.screenstream.rtsp.ui.RtspError

/**
 * Pure routing of RtspClient failures to reconnect classes (spec: "Event classification / RTSP").
 *
 * Everything that is not auth/TLS is TRANSIENT: DNS offline looks exactly like a bad host
 * ("Invalid address"), and in this deployment a 401 also appears when the Go server or Postgres is
 * down, so auth failures retry slowly forever instead of giving up. The one PERMANENT failure is a
 * server that accepts the password only as Basic over plain RTSP, which the client never sends.
 */
internal object RtspFailureClassifier {

    internal fun classify(error: RtspError.ClientError?): FailureClass = when {
        error == null -> FailureClass.TRANSIENT                                  // OnDisconnect
        // The server offers only Basic without TLS: a retry would be refused the same way.
        error is RtspError.ClientError.CleartextAuthRefused -> FailureClass.PERMANENT
        error is RtspError.ClientError.AuthError -> FailureClass.SLOW_RETRY
        error is RtspError.ClientError.NoCredentialsError -> FailureClass.SLOW_RETRY
        error is RtspError.ClientError.AccessDenied -> FailureClass.SLOW_RETRY
        error is RtspError.ClientError.Failed && error.message == "TLS error" -> FailureClass.SLOW_RETRY
        else -> FailureClass.TRANSIENT
    }

    /** SETUP negotiated a transport we cannot use: switch UDP->TCP immediately (no strike count). */
    internal fun isSetupTransportError(error: RtspError.ClientError?): Boolean {
        val message = (error as? RtspError.ClientError.Failed)?.message ?: return false
        return message.startsWith("SETUP track") &&
                (message.contains("Transport header") || message.contains("Unexpected TCP Transport"))
    }

    /**
     * The server answered SETUP with an error status instead of 200: it refused the transport we
     * asked for. Callers evaluate this only while the client is on UDP, where the only useful
     * response is an immediate switch to TCP - a retry re-sends the same Transport header and loops
     * forever. This is the one UDP failure the deployment is known to produce
     * ("SETUP track 0: [461] RTSP/1.0 461 Unsupported Transport"), and [isSetupTransportError]
     * matches message text only, never a status code. 401/403 never arrive here (RtspClient raises
     * them as AuthError/AccessDenied), and a SETUP that failed without a status - a socket error
     * during a link blip - is not a refusal.
     *
     * Deliberately broad: ANY status-coded SETUP failure counts, 5xx included. A transient server-side
     * 500/503 on SETUP therefore pins TCP for the rest of the session (sticky by product decision 3).
     * Accepted cost - the block is reached only when the user explicitly chose UDP, and the penalty is
     * losing low-latency UDP until the next stream start, against looping forever on a real refusal.
     */
    internal fun isUdpSetupRejected(error: RtspError.ClientError?): Boolean {
        val message = (error as? RtspError.ClientError.Failed)?.message ?: return false
        return SETUP_STATUS_REGEX.containsMatchIn(message)
    }

    /**
     * Evidence that the UDP media path is black-holed (needs two strikes before switching).
     *
     * Matches the exception CLASS as well as the errno text, because the canonical failure - a
     * `PortUnreachableException` on the very first `send`, i.e. the datagram never leaving the device
     * (defect D-2) - carries a null `message`. `sendingLoop` formats
     * "Error sending packet: <SimpleName>: <message>" precisely so this rule has something to match;
     * before that fix the text was "Error sending packet: null" and no rule fired at all.
     *
     * Deliberately narrow: only "nothing is listening there" markers count. A stalled write, a broken
     * pipe, ECONNRESET or ENETUNREACH is a link blip, which must never switch the transport.
     */
    internal fun isUdpMediaFailure(error: RtspError.ClientError?, reachedRecord: Boolean): Boolean {
        val message = (error as? RtspError.ClientError.Failed)?.message ?: return false
        return when {
            message.startsWith("Error sending packet:") &&
                    UDP_UNREACHABLE_MARKERS.any { message.contains(it) } -> true

            message.startsWith("GET_PARAMETER: [454]") && reachedRecord -> true

            else -> false
        }
    }

    /**
     * Third UDP-suspicion rule, independent of the server's error text: a session that reached
     * RECORD and then died while NetworkMonitor reported nothing is the signature of a UDP
     * blackhole, even when the control channel closes with EOF instead of answering GET_PARAMETER
     * with 454. Pure so the window is JVM-testable; the caller passes
     * `ReconnectPolicy.DEFAULT.config.udpSuspectWindowMs` and reads the clock.
     *
     * [sessionMs] is `now - recordAtMs`, coerced because a caller must never be able to disable the
     * rule with a negative value. [networkStableSinceRecord] is the caller's
     * `lastNetworkEventAtMs < recordAtMs` guard: a link blip must never switch the transport.
     */
    internal fun isShortSessionOnStableNetwork(
        reachedRecord: Boolean,
        sessionMs: Long,
        networkStableSinceRecord: Boolean,
        window: LongRange
    ): Boolean = reachedRecord && networkStableSinceRecord && sessionMs.coerceAtLeast(0) in window

    /**
     * Retracts a UDP strike that a late `NetworkMonitor` transition explains.
     *
     * `ConnectivityManager.NetworkCallback` latency is the hole in
     * [isShortSessionOnStableNetwork]'s `networkStableSinceRecord` guard: when a Wi-Fi interface goes
     * down the next datagram (or the TCP keep-alive) fails on the removed route within one frame, so
     * `OnError` reaches RTSP-HT and counts a strike BEFORE `onLost` has crossed Binder, the events
     * SharedFlow and the handler queue - with `lastNetworkEventAtMs < recordAtMs` still true. Two such
     * flaps in one stream would then pin TCP for the rest of the session, which is exactly what the
     * two guards exist to prevent.
     *
     * A reported link transition proves the failure was the LINK, not UDP, so the strike is withdrawn
     * when it was taken within [retractionWindowMs] of the transition. Strictly one-directional: it
     * can only ever REMOVE a strike, and a real UDP blackhole produces no network transition at all,
     * so the two-strike accumulation rules 2 and 3 rely on is untouched.
     */
    internal fun retractUdpSuspicion(count: Int, msSinceStrike: Long, retractionWindowMs: Long): Int =
        if (count > 0 && msSinceStrike in 0..retractionWindowMs) count - 1 else count

    /** Outcome of one strike: the new counter value and, when it trips, the reason to log. */
    internal data class UdpSuspicion(val count: Int, val why: String?)

    /**
     * Two-strike bookkeeping shared by the UDP media rule and the "short session on a stable
     * network" rule. One failure advances the shared counter by exactly ONE, whichever of the two
     * signals fired, and `udpMedia` labels the switch when both fired.
     *
     * Deliberate fix over the spec's original `when { B && ++c >= 2 -> ...; C && ++c >= 2 -> ... }`
     * in the `handleTransportFailure` block, where a failure tripping both signals incremented the
     * counter twice and switched on the very first failure: the canonical blackhole trips both (a
     * [454] after RECORD IS a short session on a stable network, and so is the instant local send
     * failure of defect D-2), so "two strikes" was one strike
     * there and `why=udpMedia` could practically never be logged. The spec now carries this shape
     * (see the spec's "Correction to the original `when`" note next to `handleTransportFailure`).
     */
    internal fun advanceUdpSuspicion(count: Int, udpMedia: Boolean, shortSession: Boolean): UdpSuspicion = when {
        !udpMedia && !shortSession -> UdpSuspicion(count, null)
        count + 1 >= UDP_SUSPECT_STRIKES -> UdpSuspicion(0, if (udpMedia) "udpMedia" else "shortSession")
        else -> UdpSuspicion(count + 1, null)
    }

    private const val UDP_SUSPECT_STRIKES = 2

    // Exception class names (the message carries `javaClass.simpleName`) next to the errno/text
    // spellings of the same thing. "PortUnreachable" covers both "PortUnreachableException" and the
    // bare text some stacks put in `message`; "ConnectException" is how a connected UDP socket
    // reports ECONNREFUSED on some Android versions.
    private val UDP_UNREACHABLE_MARKERS = listOf(
        "PortUnreachable", "ConnectException", "ECONNREFUSED", "Connection refused"
    )

    // RtspClient raises a status-coded SETUP rejection as "SETUP track <id>: [<status>] <text>".
    private val SETUP_STATUS_REGEX = Regex("""^SETUP track \d+: \[\d+\]""")
}
