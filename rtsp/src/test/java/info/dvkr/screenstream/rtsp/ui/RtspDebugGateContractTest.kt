package info.dvkr.screenstream.rtsp.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fence for the RTSP cards with debug options off: no Compose UI tests in this module, so this pins
 * spelling, not behaviour. Hidden: the video card, the client card, and the audio encoder and bitrate rows.
 */
class RtspDebugGateContractTest {

    private companion object {
        private const val MAIN = "src/main/java/info/dvkr/screenstream/rtsp/ui/RtspMainScreenUI.kt"
        private const val AUDIO = "src/main/java/info/dvkr/screenstream/rtsp/ui/main/cards/AudioCard.kt"
        private const val CLIENT = "src/main/java/info/dvkr/screenstream/rtsp/ui/main/cards/ClientSettingsCard.kt"
    }

    private fun readModuleSource(relativePath: String): String {
        val candidates = listOf(
            File(relativePath),
            File("rtsp/$relativePath"),
            File("../rtsp/$relativePath"),
            File("../../rtsp/$relativePath")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: fail("cannot locate $relativePath from ${File("").absolutePath}; tried ${candidates.map { it.path }}")
        return file.readText()
    }

    /** The line of the closest `if (` before the only call of [call]. */
    private fun gateOf(source: String, call: String): String {
        val at = source.indexOf(call)
        assertTrue(at >= 0, "`$call` not found")
        assertEquals(at, source.lastIndexOf(call), "`$call` is expected once")
        val gate = source.lastIndexOf("if (", at)
        assertTrue(gate >= 0, "no `if (` before `$call`")
        return source.substring(gate).substringBefore("\n").trim()
    }

    @Test
    fun withoutDebugOptionsTheVideoAndClientCardsAreNotComposed() {
        val main = readModuleSource(MAIN)
        assertTrue(main.contains("val debugOptionsEnabled = appSettingsState.value.debugOptionsEnabled"), "Missing: val debugOptionsEnabled = …")
        assertTrue(main.contains("showEncoder = debugOptionsEnabled"), "Missing: AudioCard(…, showEncoder = debugOptionsEnabled, …)")
        assertEquals("if (selectedMode == RtspSettings.Values.Mode.CLIENT && debugOptionsEnabled) {", gateOf(main, "ClientSettingsCard("))
        assertEquals("if (debugOptionsEnabled) {", gateOf(main, "VideoCard("))
    }

    @Test
    fun theAudioSourcesStayAndTheEncoderRowsGo() {
        val body = readModuleSource(AUDIO).substringAfter("internal fun AudioCard(", "").substringBefore("if (showRecordAudioPermission)", "")
        assertTrue(body.isNotBlank(), "the AudioCard body was not found")
        val gate = body.indexOf("if (showEncoder.not()) return@ExpandableCard")
        assertTrue(gate >= 0, "Missing: if (showEncoder.not()) return@ExpandableCard. Body was:\n$body")
        assertEquals(2, Regex("""\bAudioSource\(""").findAll(body.substring(0, gate)).count(), "both audio sources stay. Body was:\n$body")
        assertFalse(body.substring(gate).contains("AudioSource("), "no audio source after the gate. Body was:\n$body")
        listOf("AudioEncoder(", "Bitrate(").forEach { row ->
            assertTrue(body.indexOf(row) > gate, "`$row` must come after the gate. Body was:\n$body")
        }
    }

    @Test
    fun theClientCardNoLongerGatesTheAddressItself() {
        val client = readModuleSource(CLIENT)
        assertFalse(client.contains("debugOptionsEnabled"), "the card is gated by its caller")
        assertFalse(client.contains("AppSettings"), "the card is gated by its caller")
        assertTrue(client.contains("label = { Text(text = stringResource(R.string.rtsp_server_address)) }"), "the address field stays in the card")
    }
}
