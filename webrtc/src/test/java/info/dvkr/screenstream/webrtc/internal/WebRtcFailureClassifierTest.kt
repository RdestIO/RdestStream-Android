package info.dvkr.screenstream.webrtc.internal

import info.dvkr.screenstream.common.reconnect.FailureClass
import java.net.UnknownHostException
import kotlin.test.Test
import kotlin.test.assertEquals

class WebRtcFailureClassifierTest {

    private fun whip(status: Int?, message: String = "WHIP POST returned $status: body") =
        WhipClient.WhipException(message, status = status)

    @Test
    fun whip401_slow() {
        assertEquals(FailureClass.SLOW_RETRY, WebRtcFailureClassifier.classify(whip(401)))
        assertEquals(FailureClass.SLOW_RETRY, WebRtcFailureClassifier.classify(whip(403)))
        assertEquals(FailureClass.SLOW_RETRY, WebRtcFailureClassifier.classify(whip(400)))
    }

    @Test
    fun whip415_slow() {
        assertEquals(FailureClass.SLOW_RETRY, WebRtcFailureClassifier.classify(whip(415)))
    }

    @Test
    fun whip503_transient() {
        assertEquals(FailureClass.TRANSIENT, WebRtcFailureClassifier.classify(whip(503)))
        assertEquals(FailureClass.TRANSIENT, WebRtcFailureClassifier.classify(whip(429)))
        assertEquals(FailureClass.TRANSIENT, WebRtcFailureClassifier.classify(whip(408)))
        assertEquals(FailureClass.TRANSIENT, WebRtcFailureClassifier.classify(whip(409)))
    }

    @Test
    fun transportCause_transient() {
        val cause = UnknownHostException("stream.rtsp")
        val exception = WhipClient.WhipException("WHIP POST failed: stream.rtsp", cause)
        assertEquals(FailureClass.TRANSIENT, WebRtcFailureClassifier.classify(exception))
    }

    @Test
    fun peerFailed_transient() {
        assertEquals(FailureClass.TRANSIENT, WebRtcFailureClassifier.classify(IllegalStateException("PeerConnection FAILED")))
        assertEquals(FailureClass.TRANSIENT, WebRtcFailureClassifier.classify(IllegalStateException("ICE disconnected > 4 s")))
    }

    @Test
    fun iceTimeout_transient() {
        assertEquals(FailureClass.TRANSIENT, WebRtcFailureClassifier.classify(IllegalStateException("ICE connect timeout")))
    }

    @Test
    fun configurationChanged_transient() {
        val exception = WhipClient.WhipException("WHIP POST returned 400: configuration has changed", status = 400)
        // Status wins for 400 (slow retry keeps the auth-hook load bounded); the message branch only
        // matters for non-WhipException causes.
        assertEquals(FailureClass.SLOW_RETRY, WebRtcFailureClassifier.classify(exception))
        assertEquals(FailureClass.TRANSIENT, WebRtcFailureClassifier.classify(IllegalStateException("configuration has changed")))
    }

    @Test
    fun createOfferFailed_permanent() {
        assertEquals(FailureClass.PERMANENT, WebRtcFailureClassifier.classify(IllegalStateException("createOffer failed: null")))
        assertEquals(FailureClass.PERMANENT, WebRtcFailureClassifier.classify(IllegalStateException("Failed to create PeerConnection")))
        assertEquals(FailureClass.PERMANENT, WebRtcFailureClassifier.classify(IllegalStateException("setLocalDescription failed: null")))
    }

    @Test
    fun unknownAndMessageless_transient() {
        assertEquals(FailureClass.TRANSIENT, WebRtcFailureClassifier.classify(RuntimeException()))
        assertEquals(FailureClass.TRANSIENT, WebRtcFailureClassifier.classify(IllegalStateException("setRemoteDescription failed: null")))
    }
}
