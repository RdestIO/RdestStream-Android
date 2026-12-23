package info.dvkr.screenstream.ui.tabs.settings.app

import info.dvkr.screenstream.localrecording.CaptureLock
import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The rule is run here; the row is a composable no JVM test runs, so its use of the rule and its texts are pinned in the source. */
class DebugOptionsTest {

    private fun source(path: String): String = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }?.readText()
        ?: error("$path not found from ${File("").absolutePath}")

    private val row = source("java/info/dvkr/screenstream/ui/tabs/settings/app/DebugOptions.kt")

    private val recording = RecordingState.Recording(startedAtElapsedRealtimeMs = 0L, segmentIndex = 0, audio = RecordingAudio.ON)

    @Test
    fun theSwitchIsFreeOnlyWhileNothingHoldsTheCapture() {
        assertTrue(debugOptionsSwitchable(CaptureLock.of(streaming = false, capturing = false, recording = RecordingState.Idle())))
        mapOf(
            "stream" to CaptureLock.of(streaming = true, capturing = true, recording = RecordingState.Idle()),
            "recording starting" to CaptureLock.of(streaming = false, capturing = false, recording = RecordingState.Starting),
            "recording" to CaptureLock.of(streaming = false, capturing = true, recording = recording),
            "recording stopping" to CaptureLock.of(streaming = false, capturing = true, recording = RecordingState.Stopping),
            "stream and recording" to CaptureLock.of(streaming = true, capturing = true, recording = recording),
        ).forEach { (case, lock) -> assertFalse(debugOptionsSwitchable(lock), case) }
    }

    @Test
    fun theRowTakesTheAppWideCaptureLock() {
        assertTrue("appUpdateController.captureLock.collectAsStateWithLifecycle()" in row)
        assertTrue("val switchable = debugOptionsSwitchable(captureLock.value)" in row)
        assertTrue("enabled = switchable" in row)
    }

    @Test
    fun theSwitchableStateIsLoggedOnChangeOnly() {
        assertTrue("LaunchedEffect(switchable) { XLog.i(getLog(\"DebugOptions\", \"switchable=\$switchable\")) }" in row)
        assertEquals(1, row.split("XLog.").size - 1)
    }

    @Test
    fun theSwitchWritesOnlyItsOwnValue() {
        assertEquals(1, row.split("updateData").size - 1)
        assertTrue("updateData { copy(debugOptionsEnabled = enabled) }" in row)
    }

    // The server address field of the pairing screen shows with the options off as well (no server is built in).
    @Test
    fun theSummaryNamesWhatItReveals() {
        assertTrue(
            "<string name=\"app_pref_debug_options_summary\">Streaming type and video settings</string>" in
                    source("res/values/strings.xml")
        )
        assertTrue(
            "<string name=\"app_pref_debug_options_summary\">Typ strumieniowania i ustawienia wideo</string>" in
                    source("res/values-pl/strings.xml")
        )
    }
}
