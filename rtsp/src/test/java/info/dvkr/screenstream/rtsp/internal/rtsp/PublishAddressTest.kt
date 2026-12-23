package info.dvkr.screenstream.rtsp.internal.rtsp

import info.dvkr.screenstream.rtsp.settings.RtspSettings
import info.dvkr.screenstream.rtsp.settings.RtspSettings.Values.ProtocolPolicy
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/** One check for "an address the client can publish to", and the media transport an address allows. */
class PublishAddressTest {

    private companion object {
        private const val RTSPS = "rtsps://s-7f3a2b:PUBLISH-SECRET@rtc.example.com:8322/s-7f3a2b"
        private const val PLAIN = "rtsp://s-7f3a2b:PUBLISH-SECRET@rtc.example.com:8554/s-7f3a2b"
        private const val UI = "src/main/java/info/dvkr/screenstream/rtsp/ui"
        private const val MODULE = "src/main/java/info/dvkr/screenstream/rtsp/RtspStreamingModule.kt"
        private const val SERVICE = "src/main/java/info/dvkr/screenstream/rtsp/internal/RtspStreamingService.kt"
        private const val CLIENT = "src/main/java/info/dvkr/screenstream/rtsp/internal/rtsp/client/RtspClient.kt"
    }

    private fun moduleFile(relativePath: String): File =
        listOf(File(relativePath), File("rtsp/$relativePath"), File("../rtsp/$relativePath")).firstOrNull { it.exists() }
            ?: fail("cannot locate $relativePath from ${File("").absolutePath}")

    private fun body(source: String, declaration: String): String =
        source.substringAfter(declaration, "").substringBefore("\n    }\n").also { assertTrue(it.isNotBlank(), "$declaration not found") }

    @Test fun anAddressIsUsableWhenTheClientCanParseIt() {
        assertTrue(isPublishAddress(RTSPS))
        assertTrue(isPublishAddress(PLAIN))
        assertFalse(isPublishAddress(RtspSettings.Default.SERVER_ADDRESS))
        listOf("", "rtc.example.com:8322/s-7f3a2b", "https://rtc.example.com/s-7f3a2b").forEach { assertFalse(isPublishAddress(it), it) }
    }

    // RTSPS carries the media interleaved in the TLS stream; only a plain rtsp:// address (debug) may use UDP.
    @Test fun rtspsMediaGoesOverTcp() {
        ProtocolPolicy.entries.forEach { requested ->
            assertEquals(ProtocolPolicy.TCP, mediaTransport(tlsEnabled = true, requested), "$requested")
            assertEquals(requested, mediaTransport(tlsEnabled = false, requested), "$requested")
        }
        assertTrue(publishesOverTls(RTSPS))
        assertFalse(publishesOverTls(PLAIN))
        assertFalse(publishesOverTls(RtspSettings.Default.SERVER_ADDRESS))
    }

    // The service and the client both ask for the transport of the address, so neither offers UDP under RTSPS.
    @Test fun theClientAndTheServiceTakeTheTransportFromTheAddress() {
        val client = moduleFile(CLIENT).readText()
        assertTrue("private val protocolPolicy = mediaTransport(rtspUrl.tlsEnabled, requestedProtocol)" in client, "RtspClient")
        assertEquals(2, client.split("requestedProtocol").size - 1, "requestedProtocol: declared, and read only there")
        val service = moduleFile(SERVICE).readText()
        assertTrue("effectiveProtocol = mediaTransport(rtspUrl.tlsEnabled, rtspSettings.data.value.clientProtocol)" in service, "service")
    }

    // Stream tab, background start, the module's start and the service's start handler: the same check, before any consent.
    @Test fun everyStartPathUsesTheOneCheck() {
        val module = moduleFile(MODULE).readText()
        assertTrue("fun hasPublishAddress(): Boolean = isPublishAddress(rtspSettings.data.value.serverAddress)" in module, "module")
        listOf("override fun canStartStreamFromBackground(): Boolean {", "override fun startStream(reason: String) {").forEach { declaration ->
            val code = body(module, declaration)
            val check = code.indexOf("if (hasPublishAddress().not())")
            assertTrue(check >= 0, "$declaration: $code")
            assertTrue(Regex("""return true|sendEvent\(""").find(code)!!.range.first > check, "$declaration checks first: $code")
        }
        val handler = moduleFile(SERVICE).readText().substringAfter("is InternalEvent.StartStream -> {").substringBefore("projectionState.pendingStartAttemptId = Uuid")
        val check = handler.indexOf("isPublishAddress(rtspSettings.data.value.serverAddress).not()")
        assertTrue(check >= 0 && check < handler.indexOf("joinStream("), "StartStream handler: $handler")

        val ui = moduleFile(UI).walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { it.name to it.readText() }
        assertEquals(emptyList(), ui.filterValues { "RtspUrl.parse(" in it }.keys.sorted(), "the UI parses no address itself")
        assertTrue("isPublishAddress(settings.serverAddress)" in ui.getValue("RtspMainScreenUI.kt"), "Start button")
        assertTrue("isPublishAddress(settings.serverAddress)" in ui.getValue("ClientSettingsCard.kt"), "address field")
    }
}
