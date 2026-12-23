package info.dvkr.screenstream.rtsp.internal

import info.dvkr.screenstream.common.reconnect.FailureClass
import info.dvkr.screenstream.common.reconnect.ReconnectPolicy
import info.dvkr.screenstream.rtsp.ui.RtspError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RtspFailureClassifierTest {

    /** The shipped window, so a config change has to travel through these tests. */
    private val window: LongRange = ReconnectPolicy.DEFAULT.config.udpSuspectWindowMs

    /** The shipped retraction window, same reason. */
    private val retraction: Long = ReconnectPolicy.DEFAULT.config.udpStrikeRetractionMs

    @Test
    fun authAndTlsAreSlowRetry() {
        assertEquals(FailureClass.SLOW_RETRY, RtspFailureClassifier.classify(RtspError.ClientError.AuthError()))
        assertEquals(FailureClass.SLOW_RETRY, RtspFailureClassifier.classify(RtspError.ClientError.NoCredentialsError()))
        assertEquals(FailureClass.SLOW_RETRY, RtspFailureClassifier.classify(RtspError.ClientError.AccessDenied()))
        assertEquals(FailureClass.SLOW_RETRY, RtspFailureClassifier.classify(RtspError.ClientError.Failed("TLS error")))
    }

    @Test
    fun keepAliveAndSocketClosedAndInvalidAddressAndNullAreTransient() {
        assertEquals(FailureClass.TRANSIENT, RtspFailureClassifier.classify(null))
        assertEquals(
            FailureClass.TRANSIENT,
            RtspFailureClassifier.classify(RtspError.ClientError.Failed("Keep-alive failed: Socket closed"))
        )
        assertEquals(
            FailureClass.TRANSIENT,
            RtspFailureClassifier.classify(RtspError.ClientError.Failed("Keep-alive failed: Keep-alive timeout"))
        )
        assertEquals(FailureClass.TRANSIENT, RtspFailureClassifier.classify(RtspError.ClientError.Failed("Invalid address")))
        assertEquals(FailureClass.TRANSIENT, RtspFailureClassifier.classify(RtspError.ClientError.Failed("Handshake timeout")))
        assertEquals(
            FailureClass.TRANSIENT,
            RtspFailureClassifier.classify(RtspError.ClientError.Failed("GET_PARAMETER: [500] RTSP/1.0 500 Internal Server Error"))
        )
    }

    @Test
    fun portUnreachableIsUdpMediaFailure() {
        assertTrue(
            RtspFailureClassifier.isUdpMediaFailure(
                RtspError.ClientError.Failed("Error sending packet: java.net.PortUnreachableException"), reachedRecord = true
            )
        )
        assertTrue(
            RtspFailureClassifier.isUdpMediaFailure(
                RtspError.ClientError.Failed("Error sending packet: ECONNREFUSED (Connection refused)"), reachedRecord = false
            )
        )
        assertFalse(
            RtspFailureClassifier.isUdpMediaFailure(
                RtspError.ClientError.Failed("Error sending packet: Write stalled > 5000 ms"), reachedRecord = true
            )
        )
    }

    /**
     * Defect D-2: on the measured blackhole the first datagram fails locally with
     * `PortUnreachableException`, whose `message` is null, so the exception CLASS is the only usable
     * text - and `sendingLoop` now puts it into the message ("Error sending packet: <Class>: <msg>").
     */
    @Test
    fun exceptionClassNameAloneIsUdpMediaFailure() {
        assertTrue(
            RtspFailureClassifier.isUdpMediaFailure(
                RtspError.ClientError.Failed("Error sending packet: PortUnreachableException: null"), reachedRecord = true
            )
        )
        assertTrue(
            RtspFailureClassifier.isUdpMediaFailure(
                RtspError.ClientError.Failed("Error sending packet: ConnectException: null"), reachedRecord = false
            )
        )
        // A write that stalled or a link blip is not evidence of a black-holed UDP path.
        assertFalse(
            RtspFailureClassifier.isUdpMediaFailure(
                RtspError.ClientError.Failed("Error sending packet: IOException: Write stalled > 5000 ms"), reachedRecord = true
            )
        )
        assertFalse(
            RtspFailureClassifier.isUdpMediaFailure(
                RtspError.ClientError.Failed("Error sending packet: SocketException: Broken pipe"), reachedRecord = true
            )
        )
    }

    /**
     * Defect D-2: the measured sessions died 15-72 ms after RECORD, below the window's old 8 s lower
     * bound, so the rule never fired and the app looped on UDP forever. An instant death after RECORD
     * is at least as suspicious as a 10 s one.
     */
    @Test
    fun instantDeathAfterRecordOnStableNetworkIsAStrike() {
        listOf(0L, 15L, 17L, 72L, 500L).forEach { sessionMs ->
            assertTrue(
                RtspFailureClassifier.isShortSessionOnStableNetwork(
                    reachedRecord = true, sessionMs = sessionMs, networkStableSinceRecord = true, window = window
                ),
                "sessionMs=$sessionMs must count as a strike"
            )
        }
    }

    @Test
    fun theWholeWindowUpToItsUpperBoundIsAStrikeAndNothingAbove() {
        listOf(0L, 7_999L, 8_000L, 10_000L, window.last).forEach { sessionMs ->
            assertTrue(
                RtspFailureClassifier.isShortSessionOnStableNetwork(
                    reachedRecord = true, sessionMs = sessionMs, networkStableSinceRecord = true, window = window
                ),
                "sessionMs=$sessionMs must count as a strike"
            )
        }
        // A session that outlived the window is a normal stream, not a blackhole.
        assertFalse(
            RtspFailureClassifier.isShortSessionOnStableNetwork(
                reachedRecord = true, sessionMs = window.last + 1, networkStableSinceRecord = true, window = window
            )
        )
    }

    @Test
    fun shortSessionNeedsRecordAndAStableNetwork() {
        // Never reached RECORD: a failed handshake is not a media blackhole.
        assertFalse(
            RtspFailureClassifier.isShortSessionOnStableNetwork(
                reachedRecord = false, sessionMs = 17, networkStableSinceRecord = true, window = window
            )
        )
        // A link blip (LOST / changed network after RECORD) must never switch the transport.
        assertFalse(
            RtspFailureClassifier.isShortSessionOnStableNetwork(
                reachedRecord = true, sessionMs = 17, networkStableSinceRecord = false, window = window
            )
        )
        // A bogus clock reading must not disable the rule either.
        assertTrue(
            RtspFailureClassifier.isShortSessionOnStableNetwork(
                reachedRecord = true, sessionMs = -5, networkStableSinceRecord = true, window = window
            )
        )
    }

    /** D-2 end to end: the measured failure still needs TWO strikes before the transport switches. */
    @Test
    fun measuredInstantDeathSwitchesToTcpOnlyOnTheSecondStrike() {
        val error = RtspError.ClientError.Failed("Error sending packet: PortUnreachableException: null")
        fun strike(count: Int) = RtspFailureClassifier.advanceUdpSuspicion(
            count = count,
            udpMedia = RtspFailureClassifier.isUdpMediaFailure(error, reachedRecord = true),
            shortSession = RtspFailureClassifier.isShortSessionOnStableNetwork(
                reachedRecord = true, sessionMs = 17, networkStableSinceRecord = true, window = window
            )
        )
        val first = strike(count = 0)
        assertEquals(RtspFailureClassifier.UdpSuspicion(count = 1, why = null), first)
        assertEquals(RtspFailureClassifier.UdpSuspicion(count = 0, why = "udpMedia"), strike(count = first.count))
    }

    @Test
    fun getParameter454AfterRecordIsUdpMediaFailure() {
        assertTrue(
            RtspFailureClassifier.isUdpMediaFailure(
                RtspError.ClientError.Failed("GET_PARAMETER: [454] RTSP/1.0 454 Session Not Found"), reachedRecord = true
            )
        )
    }

    @Test
    fun getParameter454BeforeRecordIsNot() {
        assertFalse(
            RtspFailureClassifier.isUdpMediaFailure(
                RtspError.ClientError.Failed("GET_PARAMETER: [454] RTSP/1.0 454 Session Not Found"), reachedRecord = false
            )
        )
    }

    @Test
    fun setupTransportErrorsDetected() {
        assertTrue(
            RtspFailureClassifier.isSetupTransportError(
                RtspError.ClientError.Failed("SETUP track 0: Missing/invalid Transport header")
            )
        )
        assertTrue(
            RtspFailureClassifier.isSetupTransportError(
                RtspError.ClientError.Failed("SETUP track 0: Unexpected TCP Transport")
            )
        )
        assertFalse(
            RtspFailureClassifier.isSetupTransportError(
                RtspError.ClientError.Failed("SETUP track 0: [500] RTSP/1.0 500 Internal Server Error")
            )
        )
        assertFalse(RtspFailureClassifier.isSetupTransportError(null))
    }

    @Test
    fun statusCodedSetupRejectionsAreUdpSetupRejections() {
        assertTrue(
            RtspFailureClassifier.isUdpSetupRejected(
                RtspError.ClientError.Failed("SETUP track 0: [461] RTSP/1.0 461 Unsupported Transport")
            )
        )
        assertTrue(
            RtspFailureClassifier.isUdpSetupRejected(
                RtspError.ClientError.Failed("SETUP track 1: [551] RTSP/1.0 551 Option not supported")
            )
        )
        // Text-only SETUP failures stay with isSetupTransportError; a blip's socket error is not a refusal.
        assertFalse(
            RtspFailureClassifier.isUdpSetupRejected(RtspError.ClientError.Failed("SETUP track 0: Unexpected TCP Transport"))
        )
        assertFalse(RtspFailureClassifier.isUdpSetupRejected(RtspError.ClientError.Failed("Keep-alive failed: Socket closed")))
        assertFalse(RtspFailureClassifier.isUdpSetupRejected(null))
    }

    /** Regression guard for the only UDP failure this deployment is known to produce. */
    @Test
    fun setup461IsRetryableButStillSwitchesTransport() {
        val error = RtspError.ClientError.Failed("SETUP track 0: [461] RTSP/1.0 461 Unsupported Transport")
        assertEquals(FailureClass.TRANSIENT, RtspFailureClassifier.classify(error))
        assertFalse(RtspFailureClassifier.isSetupTransportError(error))
        assertTrue(RtspFailureClassifier.isUdpSetupRejected(error))
    }

    @Test
    fun oneFailureIsOneStrikeEvenWhenBothUdpSignalsFire() {
        assertEquals(
            RtspFailureClassifier.UdpSuspicion(count = 1, why = null),
            RtspFailureClassifier.advanceUdpSuspicion(count = 0, udpMedia = true, shortSession = true)
        )
        assertEquals(
            RtspFailureClassifier.UdpSuspicion(count = 0, why = "udpMedia"),
            RtspFailureClassifier.advanceUdpSuspicion(count = 1, udpMedia = true, shortSession = true)
        )
    }

    @Test
    fun shortSessionAloneReachesTwoStrikesAndLabelsTheSwitch() {
        val first = RtspFailureClassifier.advanceUdpSuspicion(count = 0, udpMedia = false, shortSession = true)
        assertEquals(RtspFailureClassifier.UdpSuspicion(count = 1, why = null), first)
        assertEquals(
            RtspFailureClassifier.UdpSuspicion(count = 0, why = "shortSession"),
            RtspFailureClassifier.advanceUdpSuspicion(count = first.count, udpMedia = false, shortSession = true)
        )
    }

    @Test
    fun udpMediaAloneReachesTwoStrikes() {
        val first = RtspFailureClassifier.advanceUdpSuspicion(count = 0, udpMedia = true, shortSession = false)
        assertEquals(RtspFailureClassifier.UdpSuspicion(count = 1, why = null), first)
        assertEquals(
            RtspFailureClassifier.UdpSuspicion(count = 0, why = "udpMedia"),
            RtspFailureClassifier.advanceUdpSuspicion(count = first.count, udpMedia = true, shortSession = false)
        )
    }

    // A late NetworkMonitor transition retracts the strike that the same link event had already caused
    // (ConnectivityManager's onLost lands after the socket error on the removed route). Without this a
    // flapping hotspot earned two shortSession strikes in seconds and pinned TCP for the session.
    @Test
    fun aNetworkTransitionRetractsAStrikeTakenInsideTheWindow() {
        assertEquals(0, RtspFailureClassifier.retractUdpSuspicion(count = 1, msSinceStrike = 0, retractionWindowMs = retraction))
        assertEquals(0, RtspFailureClassifier.retractUdpSuspicion(count = 1, msSinceStrike = 30, retractionWindowMs = retraction))
        assertEquals(
            0,
            RtspFailureClassifier.retractUdpSuspicion(count = 1, msSinceStrike = retraction, retractionWindowMs = retraction)
        )
    }

    @Test
    fun twoWiFiFlapsNeverReachTheSecondStrike() {
        // Flap 1: the media socket dies on the removed route before onLost arrives, so the strike is
        // taken with the "stable network" guard still true...
        val afterFirstFailure =
            RtspFailureClassifier.advanceUdpSuspicion(count = 0, udpMedia = false, shortSession = true)
        assertEquals(1, afterFirstFailure.count)
        // ...and NetworkMonitor's LOST, 30 ms later, withdraws it.
        val afterFirstEvent =
            RtspFailureClassifier.retractUdpSuspicion(afterFirstFailure.count, msSinceStrike = 30, retractionWindowMs = retraction)
        assertEquals(0, afterFirstEvent)
        // Flap 2 of the same outage must therefore still be strike one, i.e. no udp_to_tcp switch.
        val afterSecondFailure =
            RtspFailureClassifier.advanceUdpSuspicion(count = afterFirstEvent, udpMedia = false, shortSession = true)
        assertEquals(RtspFailureClassifier.UdpSuspicion(count = 1, why = null), afterSecondFailure)
    }

    @Test
    fun aStrikeOlderThanTheWindowOrWithNoStrikeAtAllSurvives() {
        assertEquals(
            1,
            RtspFailureClassifier.retractUdpSuspicion(count = 1, msSinceStrike = retraction + 1, retractionWindowMs = retraction)
        )
        // A stale "never struck" timestamp (elapsedRealtime since boot) must not underflow the counter.
        assertEquals(0, RtspFailureClassifier.retractUdpSuspicion(count = 0, msSinceStrike = 0, retractionWindowMs = retraction))
        // A clock that went backwards must not retract either.
        assertEquals(
            1,
            RtspFailureClassifier.retractUdpSuspicion(count = 1, msSinceStrike = -5, retractionWindowMs = retraction)
        )
    }

    // The real UDP blackhole (T8 / defect D-2) produces NO network transition, so nothing retracts and
    // the second strike still switches the transport - this is the regression guard for the fix above.
    @Test
    fun aBlackholeWithNoNetworkTransitionStillSwitchesOnTheSecondStrike() {
        val first = RtspFailureClassifier.advanceUdpSuspicion(count = 0, udpMedia = true, shortSession = true)
        assertEquals(1, first.count)
        assertEquals(
            RtspFailureClassifier.UdpSuspicion(count = 0, why = "udpMedia"),
            RtspFailureClassifier.advanceUdpSuspicion(count = first.count, udpMedia = true, shortSession = true)
        )
    }

    @Test
    fun failureWithNoUdpSignalLeavesTheCounterUntouched() {
        assertEquals(
            RtspFailureClassifier.UdpSuspicion(count = 1, why = null),
            RtspFailureClassifier.advanceUdpSuspicion(count = 1, udpMedia = false, shortSession = false)
        )
        assertEquals(
            RtspFailureClassifier.UdpSuspicion(count = 0, why = null),
            RtspFailureClassifier.advanceUdpSuspicion(count = 0, udpMedia = false, shortSession = false)
        )
    }
}
