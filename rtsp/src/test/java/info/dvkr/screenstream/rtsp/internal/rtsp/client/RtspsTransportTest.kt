package info.dvkr.screenstream.rtsp.internal.rtsp.client

import com.elvishew.xlog.LogLevel
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.rtsp.internal.AudioParams
import info.dvkr.screenstream.rtsp.internal.Codec
import info.dvkr.screenstream.rtsp.internal.RtspStreamingService
import info.dvkr.screenstream.rtsp.internal.rtsp.RtspUrl
import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.rtsp.ui.RtspError
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An RTSPS session against a JSSE server on loopback: whatever transport the settings ask for, the client's SETUPs (video and audio)
 * ask for RTP interleaved in the TLS stream, and a reply with UDP ports only ends the session. UDP would carry the media as plain RTP
 * beside it. Key pairs come from the JDK's keytool on each run.
 */
class RtspsTransportTest {

    private companion object {
        private const val PASSWORD = "changeit"
        private val SPS = byteArrayOf(0x67, 0x42, 0xC0.toByte(), 0x1F, 0xDA.toByte(), 0x01, 0x40, 0x16, 0xE8.toByte(), 0x40)
        private val PPS = byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
    }

    private val dir: File = Files.createTempDirectory("rtsps-transport").toFile()

    @BeforeTest fun setUp() { runCatching { XLog.init(LogLevel.NONE) } }
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    // One key pair per test: every session of the test uses it.
    private val store: KeyStore by lazy { keyStore() }

    private fun keyStore(): KeyStore {
        val file = File(dir, "server.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val process = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "server", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2", "-dname", "CN=rtsps-test",
            "-ext", "SAN=IP:127.0.0.1", "-storetype", "PKCS12", "-keystore", file.path, "-storepass", PASSWORD, "-keypass", PASSWORD
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0, "keytool: $output")
        return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, PASSWORD.toCharArray()) } }
    }

    private fun trustManager(store: KeyStore): X509TrustManager {
        val anchors = KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("server", store.getCertificate("server")) }
        return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(anchors) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    /**
     * Answers OPTIONS, ANNOUNCE and RECORD, and each SETUP with [setupReply] for its Transport header; records every request.
     * Closes after [closeAfterSetups] SETUPs, else when the client closes. [done] completes when it has closed.
     */
    private class Server(store: KeyStore, private val closeAfterSetups: Int, private val setupReply: (index: Int) -> String) : AutoCloseable {
        private val socket = (SSLContext.getInstance("TLS").apply {
            init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, PASSWORD.toCharArray()) }.keyManagers, null, null)
        }.serverSocketFactory.createServerSocket(0, 1, InetAddress.getLoopbackAddress()) as SSLServerSocket).apply { enabledProtocols = arrayOf("TLSv1.2") }
        val port: Int = socket.localPort
        val methods: MutableList<String> = CopyOnWriteArrayList()
        val setupTransports: MutableList<String> = CopyOnWriteArrayList()
        val done: CompletableFuture<Unit> = CompletableFuture()

        private fun InputStream.readHead(): String? {
            val head = ByteArrayOutputStream()
            while (true) {
                val byte = read()
                if (byte < 0) return null
                head.write(byte)
                if (head.size() >= 4 && head.toByteArray().takeLast(4) == listOf<Byte>(13, 10, 13, 10)) return head.toString(Charsets.US_ASCII)
            }
        }

        private fun String.header(name: String): String? = Regex("(?im)^$name:\\s*(.+?)\\s*$").find(this)?.groupValues?.get(1)

        init {
            Thread {
                try {
                    socket.accept().use { client ->
                        client.soTimeout = 20_000
                        val input = client.inputStream
                        val output = client.outputStream
                        while (setupTransports.size < closeAfterSetups) {
                            val head = input.readHead() ?: break
                            head.header("Content-Length")?.toInt()?.let { input.readNBytes(it) }
                            val method = head.substringBefore(' ').also { methods.add(it) }
                            val extra = when (method) {
                                "SETUP" -> {
                                    setupTransports.add(head.header("Transport").orEmpty())
                                    "Transport: ${setupReply(setupTransports.size - 1)}\r\nSession: 12345678\r\n"
                                }

                                "OPTIONS" -> "Public: OPTIONS, ANNOUNCE, SETUP, RECORD, TEARDOWN\r\n"
                                else -> ""
                            }
                            output.write("RTSP/1.0 200 OK\r\nCSeq: ${head.header("CSeq")}\r\n$extra\r\n".toByteArray(Charsets.US_ASCII))
                            output.flush()
                        }
                    }
                    done.complete(Unit)
                } catch (cause: Exception) {
                    done.completeExceptionally(cause)
                }
            }.apply { isDaemon = true }.start()
        }

        override fun close() = socket.close()
    }

    private fun client(server: Server, policy: RtspSettings.Values.ProtocolPolicy, onlyVideo: Boolean, onEvent: (RtspStreamingService.InternalEvent) -> Unit) =
        RtspClient(
            "1.15.0", 1, RtspUrl.parse("rtsps://s-7f3a2b:PUBLISH-SECRET@127.0.0.1:${server.port}/s-7f3a2b"), policy, onlyVideo = onlyVideo,
            trustManager = trustManager(store), onEvent = onEvent
        ).apply {
            setVideoData(Codec.Video.H264, SPS, PPS, null)
            if (onlyVideo.not()) setAudioData(AudioParams(Codec.Audio.OPUS, 48_000, isStereo = true))
        }

    private fun setupTransport(policy: RtspSettings.Values.ProtocolPolicy): String =
        Server(store, closeAfterSetups = 1) { "RTP/AVP/TCP;unicast;interleaved=0-1" }.use { server ->
            client(server, policy, onlyVideo = true) { }.connect()
            server.done.get(60, TimeUnit.SECONDS)
            server.setupTransports.single()
        }

    @Test fun anRtspsSetupAsksForInterleavedTcpWhateverTheSetting() {
        val transports = RtspSettings.Values.ProtocolPolicy.entries.associateWith(::setupTransport)
        val notTcp = transports.filterValues { it.startsWith("RTP/AVP/TCP;unicast;interleaved=").not() || "client_port" in it }
        assertEquals(emptyMap(), notTcp)
    }

    // The audio track's SETUP follows the video's: TCP interleaved on its own channels.
    @Test fun theAudioSetupAsksForInterleavedTcpToo() {
        val transports = RtspSettings.Values.ProtocolPolicy.entries.associateWith { policy ->
            Server(store, closeAfterSetups = 2) { index -> "RTP/AVP/TCP;unicast;interleaved=${index * 2}-${index * 2 + 1}" }.use { server ->
                client(server, policy, onlyVideo = false) { }.connect()
                server.done.get(60, TimeUnit.SECONDS)
                server.setupTransports.toList()
            }
        }
        val notTcp = transports.filterValues { it.size != 2 || it.any { t -> t.startsWith("RTP/AVP/TCP;unicast;interleaved=").not() || "client_port" in t } }
        assertEquals(emptyMap(), notTcp)
        transports.values.forEach { assertTrue(it[1].startsWith("RTP/AVP/TCP;unicast;interleaved=2-3"), it[1]) }
    }

    // A server that answers with UDP ports only: the session fails before RECORD, and nothing is sent over UDP.
    @Test fun aSetupReplyWithOnlyServerPortsIsRefused() {
        RtspSettings.Values.ProtocolPolicy.entries.forEach { policy ->
            val errors = CopyOnWriteArrayList<RtspError.ClientError>()
            Server(store, closeAfterSetups = Int.MAX_VALUE) { "RTP/AVP;unicast;client_port=5000-5001;server_port=8004-8005;mode=record" }.use { server ->
                client(server, policy, onlyVideo = true) { event ->
                    if (event is RtspStreamingService.InternalEvent.RtspClient.OnError) errors.add(event.error)
                }.connect()
                server.done.get(60, TimeUnit.SECONDS)
                assertEquals(listOf("OPTIONS", "ANNOUNCE", "SETUP"), server.methods.filter { it != "TEARDOWN" }, "$policy")
            }
            val error = errors.singleOrNull()
            assertTrue(error is RtspError.ClientError.Failed && "Missing/invalid Transport header" in error.message.orEmpty(), "$policy: $errors")
        }
    }
}
