package info.dvkr.screenstream.identity

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread

/** A request as it arrived; header names are lower case, a repeated header is joined with ", ". */
internal class RecordedRequest(
    val method: String,
    val target: String,
    val headers: Map<String, String>,
    val rawHead: ByteArray,
    val body: ByteArray = ByteArray(0)
)

internal class TestResponse(
    val status: Int = 200,
    val body: ByteArray = "{}".encodeToByteArray(),
    val contentType: String = "application/json",
    val headers: List<Pair<String, String>> = emptyList()
)

/**
 * HTTP/1.1 on [bind], one request per connection; a body is read by its `Content-Length`, up to 1 MiB. With [tls] (a key store with the
 * key entry `server`, as [TestCertificates] makes it) it serves HTTPS, TLS 1.2, as Ktor's CIO engine speaks it.
 *
 * A server that is down is [resetConnections], not [close]: after [close] the port is free for any socket of the machine, and a
 * connection that arrives before the accept thread has woken up is still accepted and answered (the JDK closes the listening socket only
 * when that thread leaves `accept`).
 */
internal class TestHttpServer(
    tls: KeyStore? = null,
    bind: InetAddress = InetAddress.getLoopbackAddress(),
    private val respond: (RecordedRequest) -> TestResponse = { TestResponse() }
) : AutoCloseable {

    private val serverSocket: ServerSocket = if (tls == null) ServerSocket(0, 50, bind) else {
        val context = SSLContext.getInstance("TLS").apply {
            init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(tls, TestCertificates.PASSWORD.toCharArray()) }.keyManagers, null, null)
        }
        (context.serverSocketFactory.createServerSocket(0, 50, bind) as SSLServerSocket).apply { enabledProtocols = arrayOf("TLSv1.2") }
    }
    private val recorded = CopyOnWriteArrayList<RecordedRequest>()
    @Volatile private var resetting = false

    val port: Int = serverSocket.localPort

    val baseUrl: String = "http://127.0.0.1:$port"

    /** `https://[host]:port`, for a server started with a key store. */
    fun httpsUrl(host: String): String = "https://$host:$port"

    val requests: List<RecordedRequest>
        get() = recorded.toList()

    init {
        thread(isDaemon = true, name = "TestHttpServer") {
            while (!serverSocket.isClosed) {
                val socket = runCatching { serverSocket.accept() }.getOrNull() ?: break
                runCatching { socket.use { if (resetting) it.setSoLinger(true, 0) else serve(it) } }
            }
        }
    }

    /**
     * From now on every connection is reset as soon as it is accepted (SO_LINGER 0, so the close sends an RST), nothing read or recorded;
     * the port stays taken.
     */
    fun resetConnections() {
        resetting = true
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 10_000
        val input = socket.getInputStream()
        val head = readHead(input) ?: return
        val request = parse(head, input) ?: return
        recorded.add(request)
        val response = respond(request)
        val out = socket.getOutputStream()
        out.write(
            ("HTTP/1.1 ${response.status} X\r\n" +
                    "Content-Type: ${response.contentType}\r\n" +
                    "Content-Length: ${response.body.size}\r\n" +
                    response.headers.joinToString("") { (name, value) -> "$name: $value\r\n" } +
                    "Connection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1)
        )
        out.write(response.body)
        out.flush()
    }

    private fun readHead(input: InputStream): ByteArray? {
        val head = ByteArrayOutputStream()
        var tail = 0
        while (true) {
            val b = input.read()
            if (b < 0 || head.size() >= MAX_HEAD) return null
            head.write(b)
            tail = (tail shl 8) or b
            if (tail == CRLF_CRLF) return head.toByteArray()
        }
    }

    private fun parse(rawHead: ByteArray, input: InputStream): RecordedRequest? {
        val lines = String(rawHead, Charsets.ISO_8859_1).removeSuffix("\r\n\r\n").split("\r\n")
        val (method, target) = lines.first().split(' ')
        val headers = LinkedHashMap<String, String>()
        lines.drop(1).forEach { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) return@forEach
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            headers[name] = headers[name]?.let { "$it, $value" } ?: value
        }
        val length = headers["content-length"]?.let { it.toIntOrNull() ?: return null } ?: 0
        if (length !in 0..MAX_BODY) return null
        val body = input.readNBytes(length)
        if (body.size != length) return null
        return RecordedRequest(method, target, headers, rawHead, body)
    }

    override fun close() {
        serverSocket.close()
    }

    private companion object {
        const val CRLF_CRLF = 0x0D0A0D0A
        const val MAX_HEAD = 64 * 1024
        const val MAX_BODY = 1024 * 1024
    }
}
