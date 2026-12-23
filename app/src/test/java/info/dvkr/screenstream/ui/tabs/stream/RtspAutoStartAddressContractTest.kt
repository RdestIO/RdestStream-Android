package info.dvkr.screenstream.ui.tabs.stream

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** The overlay's auto-start runs in the activity, not in a JVM test, so its RTSP branch is pinned in the source text. */
class RtspAutoStartAddressContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    // Without an address the start would fail after the consent; the Stream tab shows why instead.
    @Test fun theOverlayAutoStartSkipsAnRtspModuleWithoutAnAddress() {
        val source = file("java/info/dvkr/screenstream/ui/tabs/stream/StreamTabContent.kt").readText()
        val branch = source.substringAfter("is RtspStreamingModule -> {", "").substringBefore("\n                        }\n")
        val check = branch.indexOf("module.hasPublishAddress()")
        assertTrue(check >= 0, branch)
        // Before the store is read every device has the default address.
        assertTrue(branch.indexOf("module.awaitSettingsLoaded()") in 0 until check, branch)
        assertTrue(check < branch.indexOf("module.startStream(\"OverlayAutoStart\")"), branch)
    }
}
