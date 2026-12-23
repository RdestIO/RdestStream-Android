package info.dvkr.screenstream.rtsp.internal

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fence (no JVM seam for the service, see [RtspTeardownContractTest]): in record-only, notification 300 is
 * the only recording notification (the app's ongoing one is shown only next to a stream), so every place that can
 * switch it to the record-only one passes the session's "no sound" state, as WebRTC's notification 200 does.
 */
class RecordOnlyNotificationContractTest {

    private companion object {
        private const val SERVICE = "src/main/java/info/dvkr/screenstream/rtsp/internal/RtspStreamingService.kt"
        private const val MODULE_SERVICE = "src/main/java/info/dvkr/screenstream/rtsp/RtspModuleService.kt"
        private val EMIT = Regex("""setCaptureOnly\(([^)]*\)?)\)""")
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

    @Test
    fun everyRecordOnlySwitchCarriesTheNoSoundState() {
        val calls = EMIT.findAll(readModuleSource(SERVICE)).map { it.groupValues[1] }.toList()
        val recordOnly = calls.filterNot { it.trim() == "false" }
        assertEquals(2, recordOnly.size, "record-only switches: $recordOnly (all calls: $calls)")
        recordOnly.forEach { args ->
            assertTrue("noSound = recordingWithoutSound()" in args, "missing the no-sound state: setCaptureOnly($args)")
        }
    }

    @Test
    fun theRecordOnlyNotificationHasTheRecordingTexts() {
        val source = readModuleSource(MODULE_SERVICE)
        assertTrue("R.string.rtsp_notification_recording_title" in source)
        assertTrue("R.string.rtsp_notification_recording_content_no_sound" in source)
        assertTrue("captureOnlyNotification(noSound)" in source)
    }
}
