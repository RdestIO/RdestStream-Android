package info.dvkr.screenstream

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The diagnostic counters of the other modules run only on a device. Pinned in their source text. */
class DiagnosticStatsContractTest {

    private fun source(path: String): String = listOf("../$path", path).map(::File).firstOrNull { it.exists() }?.readText()
        ?: error("$path not found from ${File("").absolutePath}")

    private val captureStats = source("webrtc/src/main/java/info/dvkr/screenstream/webrtc/internal/CaptureStats.kt")
    private val projectionManager = source("webrtc/src/main/java/info/dvkr/screenstream/webrtc/internal/WebRtcProjectionManager.kt")
    private val encoder = source("recording/src/main/java/info/dvkr/screenstream/recording/internal/RecordingVideoEncoder.kt")
    private val whepEngine = source("whep/src/main/java/info/dvkr/screenstream/whep/internal/WhepEngine.kt")
    private val captureTap = source("webrtc/src/main/java/info/dvkr/screenstream/webrtc/internal/CaptureTap.kt")

    /** The block body of the first [declaration], without its braces. */
    private fun body(source: String, declaration: String): String {
        val start = source.indexOf(declaration)
        assertTrue(start >= 0, "Missing: $declaration")
        val open = source.indexOf('{', start)
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return source.substring(open + 1, i)
            }
        }
        error("No end of $declaration")
    }

    @Test
    fun noProducerReadsTheDebuggableFlag() =
        listOf(captureStats, projectionManager, encoder, whepEngine).forEach { assertFalse("FLAG_DEBUGGABLE" in it) }

    @Test
    fun everyProducerAsksTheOneSwitch() {
        assertTrue("CaptureStats.enabled = DiagnosticStats.enabled()" in projectionManager)
        assertTrue("DiagnosticStats.enabled()" in encoder)
        assertTrue("DiagnosticStats.enabled()" in whepEngine)
    }

    @Test
    fun everyFrameHookIsGatedOnTheFlag() {
        for (hook in listOf("onTap", "onOffered", "onCapSkipped", "onCapInput", "onPostedBusy", "onDrawn")) {
            assertTrue("enabled" in body(captureStats, "fun $hook("), hook)
        }
        assertTrue("if (enabled)" in body(captureStats, "override fun onNewBuffer("))
    }

    // The clock read for the frame's presentation time stays; the ones for the queue and draw times and the in-flight count go with the switch.
    @Test
    fun theRecorderDrawerReadsTheSwitchOnceAndCountsOnlyWithItOn() {
        val onFrame = body(captureTap, "internal fun onFrame(")
        val draw = body(captureTap, "private fun draw(")
        assertEquals(1, Regex(Regex.escape("CaptureStats.enabled")).findAll(captureTap).count())
        assertTrue("val stats = CaptureStats.enabled" in onFrame)
        val counted = (onFrame.lines() + draw.lines())
            .filter { ("inFlight." in it || "System.nanoTime()" in it) && "RecordingClock.toElapsedRealtimeNs(" !in it }
        assertEquals(6, counted.size, counted.joinToString("\n"))
        counted.forEach { assertTrue(Regex("""\bstats\b""") in it, it.trim()) }
    }

    @Test
    fun theEncoderCounterIsGated() = assertTrue(body(encoder, "private fun countFrame()").trimStart().startsWith("if (!statsOn) return"))
}
