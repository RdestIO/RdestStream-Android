package info.dvkr.screenstream.webrtc.internal

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fence (no JVM seam for the service, see [CaptureLifetimeContractTest]): in record-only, notification 200
 * is the only recording notification (the app's ongoing one is shown only next to a stream), so every place that can
 * re-emit it as the recording notification passes the session's "no sound" state.
 */
class RecordOnlyNotificationContractTest {

    private companion object {
        private const val SERVICE = "src/main/java/info/dvkr/screenstream/webrtc/internal/WebRtcStreamingService.kt"
        private const val MODULE_SERVICE = "src/main/java/info/dvkr/screenstream/webrtc/WebRtcModuleService.kt"
        private val EMIT = Regex("""showForegroundNotification\(([^)]*)\)""")
    }

    private fun readModuleSource(relativePath: String): String {
        val candidates = listOf(
            File(relativePath),
            File("webrtc/$relativePath"),
            File("../webrtc/$relativePath"),
            File("../../webrtc/$relativePath")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: fail("cannot locate $relativePath from ${File("").absolutePath}; tried ${candidates.map { it.path }}")
        return file.readText()
    }

    @Test
    fun everyRecordOnlyEmissionCarriesTheNoSoundState() {
        val calls = EMIT.findAll(readModuleSource(SERVICE)).map { it.groupValues[1] }.toList()
        val recordOnly = calls.filterNot { it.trim() == "recordingOnly = false" }
        assertEquals(2, recordOnly.size, "record-only emissions: $recordOnly (all calls: $calls)")
        recordOnly.forEach { args ->
            assertTrue("noSound = recordingWithoutSound(" in args, "missing the no-sound state: showForegroundNotification($args)")
        }
    }

    @Test
    fun theRecordingNotificationHasANoSoundText() {
        val source = readModuleSource(MODULE_SERVICE)
        assertTrue("R.string.webrtc_notification_recording_content_no_sound" in source)
        assertTrue("recordingNotification(noSound)" in source)
    }
}
