package info.dvkr.screenstream.rtsp.internal.rtsp.client

import info.dvkr.screenstream.common.reconnect.FailureClass
import info.dvkr.screenstream.rtsp.R
import info.dvkr.screenstream.rtsp.internal.RtspFailureClassifier
import info.dvkr.screenstream.rtsp.internal.rtsp.core.RtspBaseMessageHandler.Method
import info.dvkr.screenstream.rtsp.ui.RtspError
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RtspClientMessageHandlerTest {

    private fun handler(): RtspClientMessageHandler =
        RtspClientMessageHandler("1.2.0", "stream.rtsp", 8322, "/s-7f3a2b", null, null, basicAllowed = true)

    private fun withCredentials(basicAllowed: Boolean): RtspClientMessageHandler =
        RtspClientMessageHandler("1.2.0", "stream.rtsp", 8554, "/s-7f3a2b", "s-7f3a2b", "PUBLISH-SECRET", basicAllowed)

    private fun challenge(vararg headers: String): String =
        "RTSP/1.0 401 Unauthorized\r\nCSeq: 1\r\n" + headers.joinToString("") { "WWW-Authenticate: $it\r\n" } + "\r\n"

    private val basic = "Basic realm=\"ipcam\""
    private val digest = "Digest realm=\"ipcam\", nonce=\"5f2a1b\""

    private fun RtspClientMessageHandler.authorizationLine(): String? = runBlocking {
        createOptions().header.decodeToString().split("\r\n").firstOrNull { it.startsWith("Authorization:") }
    }

    // sessionTimeoutSec is only ever set from a parsed server response; reflection is the cheapest
    // way to simulate "Session: ...;timeout=55" without a socket.
    private fun RtspClientMessageHandler.setServerSessionTimeout(seconds: Int?) {
        RtspClientMessageHandler::class.java.getDeclaredField("sessionTimeoutSec")
            .apply { isAccessible = true }
            .set(this, seconds)
    }

    @Test
    fun keepAliveDelay_defaultWhenNoSession() {
        assertEquals(5_000L, handler().getSuggestedKeepAliveDelayMs(5_000))
        assertEquals(60_000L, handler().getSuggestedKeepAliveDelayMs())
    }

    @Test
    fun keepAliveDelay_cappedAt5000WhenServerTimeout55() {
        val messageHandler = handler()
        messageHandler.setServerSessionTimeout(55) // server hint = (55 - 5) * 1000 = 50_000 ms
        assertEquals(5_000L, messageHandler.getSuggestedKeepAliveDelayMs(5_000))
        assertEquals(50_000L, messageHandler.getSuggestedKeepAliveDelayMs(60_000))
    }

    @Test
    fun defaultResponseTimeout_overridable() {
        val messageHandler = handler()
        assertEquals(15_000L, messageHandler.defaultResponseTimeoutMs)
        messageHandler.defaultResponseTimeoutMs = 5_000
        assertEquals(5_000L, messageHandler.defaultResponseTimeoutMs)
    }

    // MediaMTX with authMethod: http offers only Basic (measured on 1.22.1); without TLS the password must not go out.
    @Test
    fun basicOnlyChallengeWithoutTlsIsRefusedAndNothingIsSent() = runBlocking {
        val handler = withCredentials(basicAllowed = false)
        assertFailsWith<RtspError.ClientError.CleartextAuthRefused> { handler.applyAuthFor(Method.OPTIONS, "/s-7f3a2b", challenge(basic)) }
        assertNull(handler.authorizationLine())
    }

    @Test
    fun basicOnlyChallengeOverVerifiedTlsSendsBasic() = runBlocking {
        val handler = withCredentials(basicAllowed = true)
        handler.applyAuthFor(Method.OPTIONS, "/s-7f3a2b", challenge(basic))
        assertTrue(handler.authorizationLine().orEmpty().startsWith("Authorization: Basic "), handler.authorizationLine())
    }

    @Test
    fun withoutTlsADigestChallengeIsAnsweredWithDigestEvenWhenBasicIsOfferedFirst() = runBlocking {
        val handler = withCredentials(basicAllowed = false)
        handler.applyAuthFor(Method.OPTIONS, "/s-7f3a2b", challenge(basic, digest))
        val line = handler.authorizationLine().orEmpty()
        assertTrue(line.startsWith("Authorization: Digest "), line)
        assertFalse(line.contains("PUBLISH-SECRET"), line)
    }

    @Test
    fun theRefusalIsNotRetriedOrShownAsWrongCredentials() {
        val error = RtspError.ClientError.CleartextAuthRefused()
        assertEquals(FailureClass.PERMANENT, RtspFailureClassifier.classify(error))
        assertFalse(error.message.contains("PUBLISH-SECRET"))
        // The app has no encryption switch any more: the message names the cause only.
        assertFalse(error.message.contains("turn on", ignoreCase = true), error.message)
    }

    @Test
    fun theRefusalHasItsOwnMessageNotAccessDenied() {
        val error = RtspError.ClientError.CleartextAuthRefused()
        assertNotEquals(R.string.rtsp_connection_access_denied, error.id)
        assertNotEquals(R.string.rtsp_connection_invalid_credentials, error.id)
        assertEquals(R.string.rtsp_connection_encryption_required, error.id)
    }
}
