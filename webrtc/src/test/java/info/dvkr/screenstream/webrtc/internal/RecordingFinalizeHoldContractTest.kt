package info.dvkr.screenstream.webrtc.internal

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fence (no JVM seam for the service): while a local recording runs or finalizes its last file (RecordingState.holdsForeground),
 * the module's service stays in the foreground and is not stopped. The waiting itself is StreamingModuleService's (ForegroundReleaseTest);
 * this checks that the service feeds it the recording state and that every way out of the foreground goes through it.
 */
class RecordingFinalizeHoldContractTest {

    private companion object {
        private const val SERVICE = "src/main/java/info/dvkr/screenstream/webrtc/internal/WebRtcStreamingService.kt"
        private const val MODULE_SERVICE = "src/main/java/info/dvkr/screenstream/webrtc/WebRtcModuleService.kt"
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

    private fun codeOnly(body: String): String = body.lineSequence().joinToString("\n") { it.substringBefore("//") }

    @Test
    fun theServiceIsHeldWhileARecordingHoldsTheForegroundAndReleasedOnAnyOtherState() {
        val source = codeOnly(readModuleSource(MODULE_SERVICE))
        assertTrue(
            "override fun isForegroundHeld(): Boolean = recordingController.state.value.holdsForeground" in source,
            "the hold must be the recording state's holdsForeground"
        )
        assertTrue(
            "recordingController.state.onEach { if (it.holdsForeground.not()) onForegroundHoldReleased() }" in source,
            "every state that does not hold the foreground must release what waited for the hold"
        )
    }

    @Test
    fun everyForegroundStartGoesThroughTheBaseThatCancelsAWaitingStop() {
        assertFalse("ServiceCompat.startForeground(" in codeOnly(readModuleSource(MODULE_SERVICE)))
    }

    @Test
    fun anIntentForTheActiveModuleKeepsTheServiceAndAnyOtherStopWaitsForTheHold() {
        val source = codeOnly(readModuleSource(MODULE_SERVICE))
        assertTrue(
            Regex("""override fun onStartCommand\(intent: Intent\?, flags: Int, startId: Int\): Int \{\s*onStartReceived\(startId\)""")
                .containsMatchIn(source),
            "every start must be seen before anything else: a released stopSelf ends only the starts seen before it"
        )
        val active = source.substringAfter("if (streamingModuleManager.isActive(", missingDelimiterValue = "")
            .substringBefore("} else {", missingDelimiterValue = "")
        assertTrue("onModuleIntent()" in active, "an intent the active module takes must cancel a waiting stopSelf:\n$active")
        val inactive = source.substringAfter("XLog.w(getLog(\"onStartCommand\", \"Not active module.", missingDelimiterValue = "")
            .substringBefore("return START_NOT_STICKY", missingDelimiterValue = "")
        assertTrue("stopSelfWhenReleased(startId)" in inactive, "a stop for an inactive module must wait for the hold:\n$inactive")
        assertFalse(Regex("""\bstopSelf\(startId\)""").containsMatchIn(inactive))
    }

    @Test
    fun destroyServiceStopsTheServiceOnlyThroughTheHold() {
        val body = codeOnly(
            readModuleSource(SERVICE).substringAfter("suspend fun destroyService()", missingDelimiterValue = "")
                .substringBefore("\n    private ", missingDelimiterValue = "")
        )
        assertTrue(body.isNotBlank(), "destroyService() not found")
        assertTrue("service.stopSelfWhenReleased()" in body, "destroyService must stop the service through the hold:\n$body")
        val stopForeground = body.indexOf("service.stopForeground()")
        assertTrue(
            stopForeground in 0 until body.indexOf("service.stopSelfWhenReleased()"),
            "a dropped Destroy must leave the foreground too (through the hold) before the stopSelf, or a switch back keeps the old notification:\n$body"
        )
        assertFalse(Regex("""service\.stopSelf\(\)""").containsMatchIn(body), "a direct stopSelf ends a recording's wait:\n$body")
    }
}
