package info.dvkr.screenstream.webrtc.internal

import com.elvishew.xlog.LogLevel
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WhipClientTest {

    /** HTTP/1.1 on loopback: records each request head and answers 201 with an SDP answer and [location]. */
    private class Server(private val location: String?) : AutoCloseable {
        private val socket = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        val heads = CopyOnWriteArrayList<String>()
        val baseUrl = "http://127.0.0.1:${socket.localPort}"

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    runCatching {
                        client.use {
                            it.soTimeout = 5_000
                            val input = it.getInputStream()
                            val head = StringBuilder()
                            while (!head.endsWith("\r\n\r\n")) head.append(input.read().takeIf { b -> b >= 0 }?.toChar() ?: break)
                            heads += head.toString()
                            val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                            repeat(length) { input.read() }
                            val body = "v=0\r\n"
                            it.getOutputStream().write(
                                ("HTTP/1.1 201 Created\r\nContent-Type: application/sdp\r\nContent-Length: ${body.length}\r\n" +
                                        (location?.let { l -> "Location: $l\r\n" } ?: "") + "Connection: close\r\n\r\n$body").toByteArray()
                            )
                        }
                    }
                }
            }
        }

        override fun close() = socket.close()
    }

    @BeforeTest fun setUp() {
        runCatching { XLog.init(LogLevel.NONE) }
    }

    private var server: Server? = null

    @AfterTest fun tearDown() {
        server?.close()
    }

    @Test fun releaseSendsNoOfferToAPlainHttpWhipAddress() = runBlocking {
        val s = Server("/s-1/whip/abc").also { server = it }
        val client = WhipClient("${s.baseUrl}/s-1/whip", "s-1", "PUBLISH-SECRET", serverUrlPolicy = ServerUrlPolicy(allowHttp = false))
        val refused = assertFailsWith<WhipClient.WhipException> { client.sendOffer("v=0\r\n") }
        client.close()
        assertTrue(s.heads.isEmpty())
        assertTrue(!refused.message.orEmpty().contains("PUBLISH-SECRET"))
    }

    @Test fun theDefaultPolicyIsTheReleaseOne() = runBlocking {
        val s = Server("/s-1/whip/abc").also { server = it }
        val client = WhipClient("${s.baseUrl}/s-1/whip", "s-1", "PUBLISH-SECRET")
        assertFailsWith<WhipClient.WhipException> { client.sendOffer("v=0\r\n") }
        client.close()
        assertTrue(s.heads.isEmpty())
    }

    @Test fun debugPublishesOverPlainHttpWithBasicAndKeepsTheResourceOnTheOrigin() = runBlocking {
        val s = Server("/s-1/whip/abc").also { server = it }
        val client = WhipClient("${s.baseUrl}/s-1/whip", "s-1", "PUBLISH-SECRET", serverUrlPolicy = ServerUrlPolicy(allowHttp = true))
        assertEquals("v=0\r\n", client.sendOffer("v=0\r\n"))
        val basic = "Basic " + Base64.getEncoder().encodeToString("s-1:PUBLISH-SECRET".toByteArray())
        assertTrue(s.heads.single().contains("Authorization: $basic"), s.heads.single())
        assertEquals("${s.baseUrl}/s-1/whip/abc", client.resourceUrl)
        client.close()
    }

    @Test fun aLocationOnAnotherOriginGetsNoDelete() = runBlocking {
        val s = Server("http://127.0.0.2:9/s-1/whip/abc").also { server = it }
        val client = WhipClient("${s.baseUrl}/s-1/whip", "s-1", "PUBLISH-SECRET", serverUrlPolicy = ServerUrlPolicy(allowHttp = true))
        client.sendOffer("v=0\r\n")
        assertNull(client.resourceUrl)
        client.delete(500)
        client.close()
        assertEquals(1, s.heads.size)
    }

    @Test fun theResourceMustBeOnTheWhipOrigin() {
        val whip = "https://rtc.example.com/s-1/whip"
        assertEquals("https://rtc.example.com/s-1/whip/abc", WhipClient.resourceOf(whip, "/s-1/whip/abc"))
        assertEquals("https://rtc.example.com:443/s-1/whip/abc", WhipClient.resourceOf(whip, "https://rtc.example.com:443/s-1/whip/abc"))
        listOf(
            "https://evil.example/s-1/whip/abc", "http://rtc.example.com/s-1/whip/abc", "https://rtc.example.com:8443/s-1/whip/abc",
            "https://user@rtc.example.com/s-1/whip/abc", "//evil.example/abc"
        ).forEach { assertNull(WhipClient.resourceOf(whip, it), it) }
    }
}
