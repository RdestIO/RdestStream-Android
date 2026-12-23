package info.dvkr.screenstream.webrtc.internal

import info.dvkr.screenstream.common.module.WebRtcLibraryInit
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fence: the publisher initializes the WebRTC library only through [WebRtcLibraryInit.process], the
 * guard the stream preview's receiver shares. A second `initialize` while the other side's factory is alive replaces
 * process-wide library state under it. Pins source spelling, not behaviour (see [WebRtcTeardownContractTest]).
 */
class WebRtcLibraryInitContractTest {

    private companion object {
        private const val PROJECTION = "src/main/java/info/dvkr/screenstream/webrtc/internal/WebRtcProjectionManager.kt"
        private const val INITIALIZE = "PeerConnectionFactory.initialize("
    }

    private fun readModuleSource(relativePath: String): String {
        val candidates = listOf(File(relativePath), File("webrtc/$relativePath"), File("../webrtc/$relativePath"))
        val file = candidates.firstOrNull { it.isFile }
            ?: fail("cannot locate $relativePath from ${File("").absolutePath}; tried ${candidates.map { it.path }}")
        return file.readText()
    }

    @Test
    fun thePublisherInitializesTheLibraryThroughTheProcessGuard() {
        val lines = readModuleSource(PROJECTION).lines()
        val calls = lines.indices.filter { lines[it].contains(INITIALIZE) }
        assertEquals(1, calls.size, "$INITIALIZE must occur exactly once in $PROJECTION; found it on lines ${calls.map { it + 1 }}")
        val at = calls.single()
        val window = (lines.subList(maxOf(0, at - 3), at) + lines[at].substringBefore(INITIALIZE)).joinToString("\n")
        assertTrue(
            window.contains("WebRtcLibraryInit.process.ensure"),
            "$INITIALIZE must run inside WebRtcLibraryInit.process.ensure, opened at most three lines above it. Lines were:\n$window"
        )
    }
}
