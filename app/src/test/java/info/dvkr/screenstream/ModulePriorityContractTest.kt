package info.dvkr.screenstream

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** With debug options off the highest-priority module runs (StreamingModuleManager), which must be RTSP. Pinned in the source text. */
class ModulePriorityContractTest {

    private fun source(path: String): String = listOf(path, "../$path").map(::File).firstOrNull { it.exists() }?.readText()
        ?: error("$path not found from ${File("").absolutePath}")

    private fun priorityOf(path: String): Int =
        Regex("""override val priority: Int = (\d+)""").find(source(path))?.groupValues?.get(1)?.toInt() ?: error("no priority in $path")

    @Test
    fun rtspHasTheHighestPriorityOfTheRegisteredModules() {
        val registered = Regex("""(\w+)KoinModule""")
            .findAll(source("app/src/main/java/info/dvkr/screenstream/ScreenStreamApp.kt").substringAfter("val streamingModules").substringBefore("\n"))
            .map { it.groupValues[1] }.toList()
        assertEquals(listOf("Common", "Recording", "WebRtc", "Rtsp", "App"), registered, "a new streaming module needs its priority checked here")
        val rtsp = priorityOf("rtsp/src/main/java/info/dvkr/screenstream/rtsp/RtspStreamingModule.kt")
        val webRtc = priorityOf("webrtc/src/main/java/info/dvkr/screenstream/webrtc/WebRtcStreamingModule.kt")
        assertTrue(rtsp > webRtc, "RTSP ($rtsp) must outrank WebRTC ($webRtc)")
    }
}
