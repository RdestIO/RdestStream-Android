package info.dvkr.screenstream.webrtc.internal

import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WhipExceptionTest {

    @Test
    fun status_isCarried() {
        val exception = WhipClient.WhipException("WHIP POST returned 401: unauthorized", status = 401)

        assertEquals(401, exception.status)
        assertEquals("WHIP POST returned 401: unauthorized", exception.message)
        assertNull(exception.cause)
    }

    @Test
    fun status_isNullForTransportFailures() {
        val cause = SocketTimeoutException("connect timed out")
        val exception = WhipClient.WhipException("WHIP POST failed: connect timed out", cause)

        assertNull(exception.status)
        assertEquals(cause, exception.cause)
    }

    @Test
    fun timeouts_initialAndReconnectBudgets() {
        assertEquals(10_000L, WhipClient.Timeouts.INITIAL.connectMs)
        assertEquals(15_000L, WhipClient.Timeouts.INITIAL.requestMs)
        assertEquals(6_000L, WhipClient.Timeouts.RECONNECT.connectMs)
        assertEquals(10_000L, WhipClient.Timeouts.RECONNECT.requestMs)
    }
}
