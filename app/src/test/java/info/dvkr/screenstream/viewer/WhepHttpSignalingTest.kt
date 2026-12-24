package info.dvkr.screenstream.viewer

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.identity.RecordedRequest
import info.dvkr.screenstream.identity.TestHttpServer
import info.dvkr.screenstream.identity.TestResponse
import info.dvkr.screenstream.upload.TestLogger
import info.dvkr.screenstream.whep.WhepSignalingException
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WhepHttpSignalingTest {

    private val password = "1786700000.dGhp"
    private val basic = "Basic " + Base64.getEncoder().encodeToString("web:$password".toByteArray())
    private val offer = "v=0\r\no=- 4611731400430051336 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n"
    private val answerSdp = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n"
    private val codecsNotSupported = """{"status":"error","error":"codecs not supported by client"}"""

    @Volatile private var answer: (RecordedRequest) -> TestResponse = { created() }
    private val server = TestHttpServer { answer(it) }
    private val clients = WhepHttpSignaling.newClients(serverUrlPolicy = ServerUrlPolicy(allowHttp = true))
    private val client = clients.forUrl(server.baseUrl)
    private val playback = Playback("${server.baseUrl}/s-1/whep", "web", password, "2026-12-09T12:05:00Z")

    private fun signaling(p: Playback = playback, c: HttpClient = client, closeTimeoutMs: Long = WhepHttpSignaling.CLOSE_TIMEOUT_MS) =
        WhepHttpSignaling(p, c, closeTimeoutMs)

    private fun created(location: String? = "/s-1/whep/abc", body: String = answerSdp) =
        TestResponse(201, body.encodeToByteArray(), "application/sdp", listOfNotNull(location?.let { "Location" to it }))

    private fun refused(status: Int, body: String, headers: List<Pair<String, String>> = emptyList()) =
        TestResponse(status, body.encodeToByteArray(), headers = headers)

    private val downServer = TestHttpServer().apply { resetConnections() }
    private fun deadAddress(): String = "${downServer.baseUrl}/s-1/whep"

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @AfterTest fun tearDown() {
        server.close()
        downServer.close()
        clients.close()
    }

    @Test fun theOfferIsPostedWithBasicAuth() = runBlocking {
        assertEquals(answerSdp, signaling().exchange(offer))
        val r = server.requests.single()
        assertEquals("POST", r.method); assertEquals("/s-1/whep", r.target)
        assertEquals("application/sdp", r.headers["content-type"]); assertEquals(basic, r.headers["authorization"])
        assertEquals(offer, r.body.decodeToString())
    }

    @Test fun closeDeletesTheCreatedResource() = runBlocking {
        val s = signaling()
        s.exchange(offer); s.close(); s.close()
        val (_, delete) = server.requests.also { assertEquals(2, it.size) }
        assertEquals("DELETE", delete.method); assertEquals("/s-1/whep/abc", delete.target); assertEquals(basic, delete.headers["authorization"])

        answer = { created(location = "${server.baseUrl}/s-1/whep/def") }
        signaling().run { exchange(offer); close() }
        assertEquals("/s-1/whep/def", server.requests.last().target)
    }

    @Test fun aStreamNobodyPublishesIs404() = runBlocking {
        answer = { refused(404, """{"status":"error","error":"no stream is available on path 's-1'"}""") }
        val s = signaling()
        val e = assertFailsWith<WhepSignalingException> { s.exchange(offer) }
        assertEquals(404, e.status); assertFalse(e.codecMismatch)
        s.close()
        assertEquals(1, server.requests.size)
    }

    @Test fun aCodecMismatchIsRecognised() = runBlocking {
        answer = { refused(400, codecsNotSupported) }
        val mismatch = assertFailsWith<WhepSignalingException> { signaling().exchange(offer) }
        assertEquals(400, mismatch.status); assertTrue(mismatch.codecMismatch)
        listOf(refused(400, """{"status":"error","error":"invalid SDP"}"""), refused(415, codecsNotSupported), refused(500, codecsNotSupported)).forEach { r ->
            answer = { r }
            val e = assertFailsWith<WhepSignalingException> { signaling().exchange(offer) }
            assertEquals(r.status, e.status); assertFalse(e.codecMismatch, "${r.status}")
        }
    }

    @Test fun noAppHeadersAndNoBearerTokenGoToTheWhepHost() = runBlocking {
        signaling().run { exchange(offer); close() }
        server.requests.forEach { r ->
            assertTrue(r.headers.keys.none { it.startsWith("x-rdest") }, "${r.method} ${r.headers.keys}")
            assertEquals(basic, r.headers["authorization"])
            assertFalse(String(r.rawHead, Charsets.ISO_8859_1).contains("Bearer", ignoreCase = true))
        }
    }

    @Test fun noAppHeadersAndNoPasswordInTheLog() {
        val failures = mutableListOf<Throwable>()
        val lines = TestLogger.capture {
            runBlocking {
                signaling().run { exchange(offer); close() }
                listOf(
                    refused(404, "{}"), refused(400, codecsNotSupported), refused(401, """{"error":"$basic $password"}"""), refused(500, password),
                    refused(307, "", listOf("Location" to "http://127.0.0.1:1/$password")), created(location = "http://web:$password@127.0.0.1:1/x"),
                    created(location = null, body = "")
                ).forEach { r -> answer = { r }; signaling().run { runCatching { exchange(offer) }.exceptionOrNull()?.let(failures::add); close() } }
                failures += assertFailsWith<WhepSignalingException> { signaling(playback.copyTo(deadAddress())).exchange(offer) }
            }
        }
        assertTrue(failures.size >= 7)
        assertTrue(lines.any { it.contains("Refused: HTTP 401") } && lines.any { it.contains("Session not kept") }, lines.joinToString("\n"))
        val texts = lines + failures.flatMap { listOf(it.toString(), it.stackTraceToString()) }
        listOf(password, basic.removePrefix("Basic "), "Basic ").forEach { secret -> assertTrue(texts.none { it.contains(secret) }, "$secret in\n${texts.joinToString("\n")}") }
        assertTrue(server.requests.size >= 9)
        server.requests.forEach { r ->
            assertFalse(r.target.contains(password), r.target)
            assertTrue(r.headers.keys.none { it.startsWith("x-rdest") }, "${r.method} ${r.headers.keys}")
            assertFalse(String(r.rawHead, Charsets.ISO_8859_1).contains("Bearer", ignoreCase = true), r.method)
        }
    }

    @Test fun redirectsAreNotFollowed() = runBlocking {
        TestHttpServer { created() }.use { other ->
            listOf(301, 302, 303, 307, 308).forEach { status ->
                answer = { refused(status, "", listOf("Location" to "${other.baseUrl}/s-1/whep")) }
                val s = signaling()
                assertEquals(status, assertFailsWith<WhepSignalingException> { s.exchange(offer) }.status)
                s.close()
            }
            assertTrue(other.requests.isEmpty())
            assertTrue(server.requests.all { it.method == "POST" })
        }
    }

    @Test fun aSessionOnAnotherHostIsNotSentTheCredentials() = runBlocking {
        TestHttpServer { TestResponse(200) }.use { other ->
            val otherHost = other.baseUrl.substringAfter("://")
            listOf("${other.baseUrl}/s-1/whep/abc", "//$otherHost/s-1/whep/abc", "https://${server.baseUrl.substringAfter("://")}/s-1/whep/abc").forEach { location ->
                answer = { created(location) }
                val s = signaling()
                assertEquals(answerSdp, s.exchange(offer)); s.close()
            }
            assertTrue(other.requests.isEmpty())
            assertTrue(server.requests.all { it.method == "POST" })
        }
    }

    // A TLS DELETE to the plain test server would never parse as a request there, so the scheme comparison is pinned on its own.
    @Test fun anotherSchemeHostOrPortIsAnotherOrigin() {
        val whep = URI("http://127.0.0.1:8889/s-1/whep")
        assertFalse(WhepHttpSignaling.sameOrigin(whep, URI("https://127.0.0.1:8889/s-1/whep/abc")))
        assertFalse(WhepHttpSignaling.sameOrigin(whep, URI("http://127.0.0.2:8889/s-1/whep/abc")))
        assertFalse(WhepHttpSignaling.sameOrigin(whep, URI("http://127.0.0.1:8890/s-1/whep/abc")))
        assertFalse(WhepHttpSignaling.sameOrigin(whep, URI("http://user@127.0.0.1:8889/s-1/whep/abc")))
        assertTrue(WhepHttpSignaling.sameOrigin(whep, URI("HTTP://127.0.0.1:8889/s-1/whep/abc")))
        assertTrue(WhepHttpSignaling.sameOrigin(URI("https://media.example/s-1/whep"), URI("https://MEDIA.example:443/s-1/whep/abc")))
    }

    @Test fun anAnswerOverTheSizeLimitIsARefusalAndItsSessionIsDeleted() = runBlocking {
        val long = answerSdp + "a=x-padding:" + "y".repeat(70_000) + "\r\n"
        answer = { created(body = long) }
        val s = signaling()
        val e = assertFailsWith<WhepSignalingException> { s.exchange(offer) }
        assertEquals(201, e.status); assertFalse(e.codecMismatch)
        s.close()
        assertEquals(listOf("POST", "DELETE"), server.requests.map { it.method })

        answer = { refused(400, codecsNotSupported + " ".repeat(70_000)) }
        assertFalse(assertFailsWith<WhepSignalingException> { signaling().exchange(offer) }.codecMismatch)

        val withinTheLimit = answerSdp + "a=x-padding:" + "y".repeat(60_000) + "\r\n"
        answer = { created(body = withinTheLimit) }
        assertEquals(withinTheLimit, signaling().exchange(offer))
    }

    @Test fun onlyACreatedSessionIsDeleted() = runBlocking {
        listOf(
            refused(400, codecsNotSupported, listOf("Location" to "/s-1/whep/abc")),
            refused(200, answerSdp, listOf("Location" to "/s-1/whep/abc")),
            created(location = "http://[::1"),
            created(location = "http://user:$password@${server.baseUrl.substringAfter("://")}/s-1/whep/abc")
        ).forEach { r ->
            answer = { r }
            signaling().run { runCatching { exchange(offer) }; close() }
        }
        assertTrue(server.requests.all { it.method == "POST" }, server.requests.map { "${it.method} ${it.target}" }.toString())
    }

    @Test fun aCreatedSessionWithoutAnAnswerIsRefusedAndDeleted() = runBlocking {
        answer = { created(body = "") }
        val s = signaling()
        val e = assertFailsWith<WhepSignalingException> { s.exchange(offer) }
        assertEquals(201, e.status); assertFalse(e.codecMismatch)
        s.close()
        assertEquals(listOf("POST", "DELETE"), server.requests.map { it.method })
    }

    @Test fun anAddressThatIsNotHttpSendsNothing() = runBlocking {
        listOf("http://[::1", "not a url", "", "ftp://127.0.0.1/s-1/whep", "http://web:$password@${server.baseUrl.substringAfter("://")}/s-1/whep", "http:///s-1/whep")
            .forEach { url ->
                val e = assertFailsWith<WhepSignalingException>(url) { signaling(playback.copyTo(url)).exchange(offer) }
                assertNull(e.status, url); assertFalse(e.codecMismatch, url)
            }
        assertTrue(server.requests.isEmpty())
    }

    @Test fun closeWithoutAResourceOrServerNeverThrows() = runBlocking {
        signaling().close()
        assertTrue(server.requests.isEmpty())

        val dead = signaling(playback.copyTo(deadAddress()))
        val e = assertFailsWith<WhepSignalingException> { dead.exchange(offer) }
        assertNull(e.status); assertFalse(e.codecMismatch)
        dead.close()

        val s = signaling()
        s.exchange(offer)
        server.resetConnections()
        s.close()
    }

    @Test fun aFailureInsideTheRequestIsARefusalAndCloseSwallowsIt() = runBlocking {
        listOf<() -> Throwable>({ CancellationException("inside") }, { IllegalStateException("inside") }).forEach { failure ->
            failingClient(HttpMethod.Post, failure).use { c ->
                val e = assertFailsWith<WhepSignalingException> { signaling(c = c).exchange(offer) }
                assertNull(e.status)
            }
            failingClient(HttpMethod.Delete, failure).use { c ->
                val s = signaling(c = c)
                assertEquals(answerSdp, s.exchange(offer))
                s.close()
            }
        }
        assertTrue(server.requests.all { it.method == "POST" })
    }

    @Test fun theDefaultLimitsAreThoseOfTheContract() {
        assertEquals(6_000L, WhepHttpSignaling.CONNECT_TIMEOUT_MS)
        assertEquals(10_000L, WhepHttpSignaling.REQUEST_TIMEOUT_MS)
        assertEquals(2_000L, WhepHttpSignaling.CLOSE_TIMEOUT_MS)
    }

    @Test fun aServerThatDoesNotAnswerIsARefusalAtTheRequestTimeout() = runBlocking {
        withTimeout(10_000) { aServerThatDoesNotAnswer() }
    }

    private suspend fun aServerThatDoesNotAnswer() {
        RawServer { _, _ -> null }.use { silent ->
            WhepHttpSignaling.newClients(requestTimeoutMs = 300, serverUrlPolicy = ServerUrlPolicy(allowHttp = true)).use { quicks ->
                val quick = quicks.forUrl(silent.whepUrl)
                val started = System.nanoTime()
                val e = assertFailsWith<WhepSignalingException> { signaling(playback.copyTo(silent.whepUrl), quick).exchange(offer) }
                assertNull(e.status); assertFalse(e.codecMismatch)
                assertTrue((System.nanoTime() - started) / 1_000_000 < 3_000)
            }
        }
    }

    @Test fun closeGivesUpAtItsTimeout() = runBlocking {
        withTimeout(10_000) { closeThatGetsNoAnswer() }
    }

    // The DELETE only has to leave within the 1 s limit; the server may record it later.
    private suspend fun closeThatGetsNoAnswer() {
        RawServer { method, _ -> if (method == "POST") Reply(createdHead(answerSdp.length) + answerSdp) else null }.use { raw ->
            val s = signaling(playback.copyTo(raw.whepUrl), closeTimeoutMs = 1_000)
            assertEquals(answerSdp, s.exchange(offer))
            val started = System.nanoTime()
            s.close()
            assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
            assertTrue(raw.awaitRequests(2))
            assertEquals(listOf("POST /s-1/whep", "DELETE /s-1/whep/abc"), raw.requests)
        }
    }

    @Test fun aSessionWhoseAnswerIsCutOffIsStillDeleted() = runBlocking {
        withTimeout(10_000) { anAnswerCutOff() }
    }

    // The connection ends before the length the head announced.
    private suspend fun anAnswerCutOff() {
        RawServer { method, _ -> if (method == "POST") Reply(createdHead(1_000) + "v=0\r\n", thenClose = true) else Reply(OK_EMPTY) }.use { raw ->
            val s = signaling(playback.copyTo(raw.whepUrl))
            assertNull(assertFailsWith<WhepSignalingException> { s.exchange(offer) }.status)
            s.close()
            assertTrue(raw.awaitRequests(2))
            assertEquals(listOf("POST /s-1/whep", "DELETE /s-1/whep/abc"), raw.requests)
        }
    }

    @Test fun aSessionCreatedWhileTheExchangeIsCancelledIsStillDeleted() = runBlocking {
        withTimeout(10_000) { anExchangeCancelledAfterTheHeaders() }
    }

    // Cancelled from the exchange itself the moment the client has the head, so at the same point every run; the server holds the body back.
    private suspend fun anExchangeCancelledAfterTheHeaders() {
        RawServer { method, _ -> if (method == "POST") Reply(createdHead(1_000) + "v=0\r\n") else Reply(OK_EMPTY) }.use { raw ->
            val toCancel = AtomicReference<Job>()
            val cancelling = HttpClient(CIO) {
                expectSuccess = false
                followRedirects = false
                install(createClientPlugin("CancelOnHead") { onResponse { if (it.status.value == 201) toCancel.get().cancel() } })
            }
            cancelling.use {
                val s = signaling(playback.copyTo(raw.whepUrl), cancelling)
                val exchange = CoroutineScope(Dispatchers.IO).async(start = CoroutineStart.LAZY) { s.exchange(offer) }
                toCancel.set(exchange)
                exchange.start(); exchange.join()
                val outcome = runCatching { exchange.await() }.exceptionOrNull()
                assertTrue(outcome is CancellationException, "$outcome")
                s.close()
                assertTrue(raw.awaitRequests(2))
                assertEquals(listOf("POST /s-1/whep", "DELETE /s-1/whep/abc"), raw.requests)
            }
        }
    }

    private fun Playback.copyTo(whepUrl: String) = Playback(whepUrl, username, password, expiresAt)

    private fun failingClient(on: HttpMethod, failure: () -> Throwable) = HttpClient(CIO) {
        expectSuccess = false
        followRedirects = false
        install(createClientPlugin("FailOn${on.value}") { onRequest { request, _ -> if (request.method == on) throw failure() } })
    }

    private fun createdHead(contentLength: Int) =
        "HTTP/1.1 201 Created\r\nContent-Type: application/sdp\r\nLocation: /s-1/whep/abc\r\nContent-Length: $contentLength\r\nConnection: close\r\n\r\n"

    /** Raw bytes to write; the connection then stays open, or ends with [thenClose]. */
    private class Reply(val bytes: String, val thenClose: Boolean = false)

    /** Loopback HTTP with a thread per connection; [respond] gives the reply, or null to stay silent. */
    private class RawServer(private val respond: (method: String, target: String) -> Reply?) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val connections = CopyOnWriteArrayList<Socket>()
        private val recorded = Semaphore(0)
        val requests: MutableList<String> = CopyOnWriteArrayList()
        val whepUrl = "http://127.0.0.1:${serverSocket.localPort}/s-1/whep"

        /** True once [count] requests have been recorded, within 5 s. */
        fun awaitRequests(count: Int): Boolean = recorded.tryAcquire(count, 5, TimeUnit.SECONDS).also { if (it) recorded.release(count) }

        init {
            thread(isDaemon = true, name = "RawServer") {
                while (!serverSocket.isClosed) {
                    val socket = runCatching { serverSocket.accept() }.getOrNull() ?: break
                    connections += socket
                    thread(isDaemon = true, name = "RawServer-connection") { runCatching { serve(socket) } }
                }
            }
        }

        private fun serve(socket: Socket) {
            val input = socket.getInputStream()
            val head = ByteArrayOutputStream()
            var tail = 0
            while (tail != 0x0D0A0D0A) {
                val b = input.read()
                if (b < 0) return
                head.write(b)
                tail = (tail shl 8) or b
            }
            val lines = head.toString(Charsets.ISO_8859_1).split("\r\n")
            val (method, target) = lines.first().split(' ')
            val length = lines.firstOrNull { it.startsWith("content-length:", ignoreCase = true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
            input.readNBytes(length)
            requests += "$method $target"
            recorded.release()
            val reply = respond(method, target) ?: return
            socket.getOutputStream().apply { write(reply.bytes.toByteArray(Charsets.ISO_8859_1)); flush() }
            if (reply.thenClose) socket.close()
        }

        override fun close() {
            serverSocket.close()
            connections.forEach { runCatching { it.close() } }
        }
    }

    private companion object {
        const val OK_EMPTY = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    }
}
