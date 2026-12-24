package info.dvkr.screenstream.network

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.identity.AppHeaders
import info.dvkr.screenstream.update.AppUpdateApi
import info.dvkr.screenstream.update.AppUpdateError
import info.dvkr.screenstream.upload.TestLogger
import info.dvkr.screenstream.upload.UploadApi
import info.dvkr.screenstream.upload.UploadApiError
import info.dvkr.screenstream.viewer.ViewerApi
import info.dvkr.screenstream.viewer.ViewerApiError
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.prepareGet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A connection that fails in any phase, from the connect to the body, reaches the server clients as an exception that is not a
 * [CancellationException], so their `catch (cause: CancellationException) { throw cause }` passes on only a cancellation of the caller.
 * Below `HttpStatement`, CIO can hand such a failure up as a CancellationException whose cause is the I/O error; the statement unwraps it.
 */
class ConnectionFailureTest {

    private val headers = AppHeaders(emptyList(), pairedServer = { null }) { null }
    private val debug = ServerUrlPolicy(allowHttp = true)
    private val servers = CopyOnWriteArrayList<RawServer>()

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()
    @AfterTest fun tearDown() = servers.forEach { it.close() }

    // Bound and never listening, the socket keeps the port taken; the loopback answers the SYN with an RST.
    @Test fun aRefusedConnectionIsANetworkError() = runBlocking<Unit> {
        Socket().use { holder ->
            holder.reuseAddress = false
            holder.bind(InetSocketAddress(LOOPBACK, 0))
            val failure = withTimeout(LIMIT_MS) {
                assertFailsWith<ViewerApiError.Network> { ViewerApi(headers, debug).config("http://127.0.0.1:${holder.localPort}") }
            }
            assertTrue(failure.causes().any { it is ConnectException }, failure.cause.toString())
        }
    }

    // The progress callback fails the request body while CIO waits for the status line: CIO cancels the call with that error.
    // The server keeps the connection open: its close would race the cancellation and end the call in an EOF without that error.
    @Test fun aRequestBodyThatFailsToBeWrittenIsATransientUploadError() = runBlocking<Unit> {
        val server = server { socket -> socket.getInputStream().drain(); awaitClose() }
        val failure = withTimeout(LIMIT_MS) {
            assertFailsWith<UploadApiError.Transient> {
                UploadApi(headers, debug).service(server.baseUrl, "t").putChunk("u1", 0, ByteArray(256 * 1024)) { sent ->
                    if (sent > 0) throw IOException("probe")
                }
            }
        }
        assertTrue(failure.causes().any { it.message == "probe" }, failure.cause.toString())
    }

    @Test fun aResetWhileTheChunkIsSentIsATransientUploadError() = runBlocking<Unit> {
        val server = server { socket -> socket.getInputStream().readHead(); socket.reset() }
        withTimeout(LIMIT_MS) {
            assertFailsWith<UploadApiError.Transient> { UploadApi(headers, debug).service(server.baseUrl, "t").putChunk("u1", 0, ByteArray(8 shl 20)) {} }
        }
    }

    @Test fun aResetBeforeTheStatusLineIsANetworkError() = runBlocking<Unit> {
        val server = server { socket -> socket.getInputStream().readHead(); socket.reset() }
        withTimeout(LIMIT_MS) { assertFailsWith<ViewerApiError.Network> { ViewerApi(headers, debug).config(server.baseUrl) } }
    }

    // In the two thumbnail cases the client can see the reset before it has read the head or inside the body; each ends in Network.
    @Test fun aThumbnailCutByAResetIsANetworkError() = runBlocking<Unit> {
        val server = server { socket -> socket.answerPartly("Content-Length: 100000", ByteArray(1000)); socket.reset() }
        withTimeout(LIMIT_MS) { assertFailsWith<ViewerApiError.Network> { ViewerApi(headers, debug).thumbnail(server.baseUrl, "t", "s1") } }
    }

    @Test fun aChunkedThumbnailCutByAResetIsANetworkError() = runBlocking<Unit> {
        val server = server { socket ->
            socket.answerPartly("Transfer-Encoding: chunked", "186a0\r\n".toByteArray(Charsets.ISO_8859_1) + ByteArray(1000))
            socket.reset()
        }
        withTimeout(LIMIT_MS) { assertFailsWith<ViewerApiError.Network> { ViewerApi(headers, debug).thumbnail(server.baseUrl, "t", "s1") } }
    }

    // The connection ends with a FIN, so the client reads all 1000 bytes and then a clean end. A reset at the same point can end in
    // Network or in SizeMismatch, depending on whether CIO's body copy and the download loop are waiting for data when it arrives.
    @Test fun aDownloadThatEndsShortIsASizeMismatch() = runBlocking<Unit> {
        val server = server { socket ->
            socket.answerPartly("Content-Length: 100000", ByteArray(1000))
            socket.shutdownOutput()
            socket.getInputStream().drain()
        }
        val file = File.createTempFile("download", ".apk").apply { deleteOnExit() }
        val mismatch = withTimeout(LIMIT_MS) {
            assertFailsWith<AppUpdateError.SizeMismatch> { AppUpdateApi(headers, debug).downloadApk(server.baseUrl, file, 100_000) {} }
        }
        assertEquals(1000L, mismatch.actual)
    }

    // The server clients read a body inside `execute { }`, as here; their timeouts are too long for a test. The 300 ms can run out
    // before the head or inside the body.
    @Test fun aSocketTimeoutIsNotACancellation() = runBlocking<Unit> {
        val server = server { socket -> socket.answerPartly("Content-Length: 1000", ByteArray(10)); socket.getInputStream().drain() }
        val failure = HttpClient(CIO) { install(HttpTimeout) { socketTimeoutMillis = 300 } }.use { client ->
            withTimeout(LIMIT_MS) { runCatching { client.prepareGet("${server.baseUrl}/x").execute { it.boundedBytes(10_000) } }.exceptionOrNull() }
        }
        assertNotNull(failure)
        assertFalse(failure is CancellationException, failure.toString())
    }

    @Test fun aRequestTimeoutIsNotACancellation() = runBlocking<Unit> {
        val server = server { socket -> socket.getInputStream().drain() }
        val failure = HttpClient(CIO) { install(HttpTimeout) { requestTimeoutMillis = 300 } }.use { client ->
            withTimeout(LIMIT_MS) { runCatching { client.prepareGet("${server.baseUrl}/x").execute { it.boundedBytes(10_000) } }.exceptionOrNull() }
        }
        assertIs<HttpRequestTimeoutException>(failure)
    }

    @Test fun aCancelledCallerEndsWithACancellation() = runBlocking<Unit> {
        val requested = CompletableDeferred<Unit>()
        val server = server { socket -> socket.getInputStream().readHead(); requested.complete(Unit); socket.getInputStream().drain() }
        var outcome: Throwable? = null
        val job = launch {
            try {
                ViewerApi(headers, debug).config(server.baseUrl)
            } catch (cause: Throwable) {
                outcome = cause
                throw cause
            }
        }
        withTimeout(LIMIT_MS) { requested.await() }
        job.cancel()
        job.join()
        assertIs<CancellationException>(outcome)
    }

    private fun server(handler: RawServer.(Socket) -> Unit): RawServer = RawServer(handler).also { servers += it }

    /** HTTP/1.1 on the loopback, a thread per connection; [handler] gets the socket before the request is read. */
    private class RawServer(private val handler: RawServer.(Socket) -> Unit) : Closeable {
        private val serverSocket = ServerSocket(0, 50, LOOPBACK)
        private val sockets = CopyOnWriteArrayList<Socket>()
        private val closed = CountDownLatch(1)

        val baseUrl: String = "http://127.0.0.1:${serverSocket.localPort}"

        /** Blocks a handler until [close]. */
        fun awaitClose() = closed.await()

        init {
            thread(isDaemon = true, name = "RawServer") {
                while (true) {
                    val socket = runCatching { serverSocket.accept() }.getOrNull() ?: break
                    sockets += socket
                    thread(isDaemon = true, name = "RawServer-connection") {
                        try {
                            socket.use { handler(it) }
                        } catch (_: IOException) {
                        }
                    }
                }
            }
        }

        override fun close() {
            closed.countDown()
            serverSocket.close()
            sockets.forEach { it.close() }
        }
    }

    private companion object {
        const val LIMIT_MS = 15_000L
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

        fun Throwable.causes(): Sequence<Throwable> = generateSequence(cause) { it.cause }

        fun InputStream.readHead() {
            var last = 0
            while (true) {
                val byte = read()
                if (byte < 0) return
                last = (last shl 8) or byte
                if (last == 0x0D0A0D0A) return
            }
        }

        fun InputStream.drain() {
            val buffer = ByteArray(8192)
            var count = 0
            while (count >= 0) count = read(buffer)
        }

        fun Socket.answerPartly(header: String, body: ByteArray) {
            getInputStream().readHead()
            getOutputStream().apply {
                write("HTTP/1.1 200 OK\r\n$header\r\n\r\n".toByteArray(Charsets.ISO_8859_1) + body)
                flush()
            }
        }

        /** SO_LINGER 0: the close sends an RST. */
        fun Socket.reset() {
            setSoLinger(true, 0)
            close()
        }
    }
}
