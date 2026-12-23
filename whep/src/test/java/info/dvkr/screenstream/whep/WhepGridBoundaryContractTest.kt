package info.dvkr.screenstream.whep

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fences for the grid engine, as `WhepBoundaryContractTest` for the single player: the native side has no JVM
 * seam, so these pin spelling, not behaviour. `GridEngineTest` covers the behaviour with fakes.
 */
class WhepGridBoundaryContractTest {

    private companion object {
        private const val PACKAGE_DIR = "src/main/java/info/dvkr/screenstream/whep"
        private const val ENGINE = "internal/GridEngine.kt"
        private const val NATIVE = "internal/GridNative.kt"
        private const val CONNECTION = "internal/WhepConnection.kt"
        private const val SINK = "internal/SurfaceSink.kt"
    }

    private fun moduleFile(relativePath: String): File {
        val candidates = listOf(File(relativePath), File("whep/$relativePath"), File("../whep/$relativePath"))
        return candidates.firstOrNull { it.exists() }
            ?: fail("cannot locate $relativePath from ${File("").absolutePath}; tried ${candidates.map { it.path }}")
    }

    private val packageDir: File by lazy { moduleFile(PACKAGE_DIR) }

    private fun source(relativeToPackage: String): String = File(packageDir, relativeToPackage).readText()

    private fun codeOnly(body: String): String = body.lineSequence().joinToString("\n") { it.substringBefore("//") }

    private fun slice(source: String, from: String, to: String): String {
        val after = source.substringAfter(from, missingDelimiterValue = "")
        assertTrue(after.isNotBlank(), "\"$from\" not found")
        val body = after.substringBefore(to, missingDelimiterValue = "")
        assertTrue(body.isNotBlank(), "\"$to\" not found after \"$from\"")
        return body
    }

    private fun assertInOrder(body: String, vararg calls: String) {
        val positions = calls.map { body.indexOf(it) }
        assertTrue(positions.all { it >= 0 }, "all of ${calls.toList()} must be there. Body was:\n$body")
        assertTrue(positions.zipWithNext().all { (a, b) -> a < b }, "${calls.toList()} must come in this order. Body was:\n$body")
    }

    private val engine: String by lazy { codeOnly(source(ENGINE)) }
    private val native: String by lazy { codeOnly(source(NATIVE)) }
    private val bothFiles: String by lazy { engine + "\n" + native }

    @Test
    fun theGridApiShowsNoLibraryType() {
        val grid = File(packageDir, "grid").listFiles { file -> file.isFile }.orEmpty()
        assertEquals(setOf("GridPlayer.kt", "GridEvent.kt", "WhepGridPlayer.kt"), grid.map { it.name }.toSet())
        grid.forEach { assertTrue("import org.webrtc" !in it.readText(), "${it.name} must not import org.webrtc") }
    }

    // Final review B.M2: the single player's connection keeps every default the grid added, so its behaviour is 1.12's.
    @Test
    fun theSinglePlayersConnectionKeepsTheDefaultsTheGridAdded() {
        val call = slice(codeOnly(source("internal/WhepEngine.kt")), "WhepConnection(", "\n")
        listOf("judgesDecoding", "onSample", "waitsForSurface", "statsLabel").forEach {
            assertTrue(it !in call, "WhepEngine must not pass $it: $call")
        }
        val connection = codeOnly(source(CONNECTION))
        listOf(
            "judgesDecoding: Boolean = true", "onSample: (ReceiveSample) -> Unit = {}", "waitsForSurface: Boolean = true", "statsLabel: String = \"\""
        )
            .forEach { assertTrue(it in connection, "WhepConnection must keep the default $it") }
        assertTrue("ReceiveMonitor(attempt, judgesDecoding = judgesDecoding)" in connection || "judgesDecoding = judgesDecoding" in connection)
    }

    @Test
    fun theGridUsesTheReceiversLibraryInitAndAudioModule() {
        assertTrue("ensureWebRtcLibrary(appContext)" in native && "receiverAudioModule(appContext)" in native)
        listOf("JavaAudioDeviceModule.builder(", "PeerConnectionFactory.initialize(").forEach { assertTrue(it !in bothFiles, "the grid must not call $it") }
    }

    @Test
    fun everyGridConnectionIsAWhepConnection() {
        assertTrue("WhepConnection(" in native && "judgesDecoding = false" in native)
        listOf("createPeerConnection(", "addTransceiver(", "setLocalDescription(", "setRemoteDescription(").forEach {
            assertTrue(it !in bothFiles, "the grid must not call $it")
        }
    }

    // Sizes drive the decode budget: a tile's Playing goes out with or without a surface.
    @Test
    fun theGridDoesNotHoldPlayingBackForASurface() {
        assertTrue("waitsForSurface = false" in native)
        val onStats = codeOnly(slice(source(CONNECTION), "private fun onStats(", "\n    /** WHEP-HT. */"))
        assertTrue("event is WhepEvent.Playing && waitsForSurface" in onStats, onStats)
    }

    @Test
    fun theEngineJudgesLoadOnlyThroughPageLoad() {
        assertTrue("pageLoad.tick(" in engine)
        assertTrue("DecodeHealth(" !in bothFiles)
    }

    // One stats request per connection every 2 s, the connection's own loop on WHEP-GRID; the engine asks for none.
    @Test
    fun theEngineAsksForNoStatsOfItsOwnAndSeesEverySampleBeforeTheMonitor() {
        assertTrue("getStats" !in bothFiles)
        val onStats = codeOnly(slice(source(CONNECTION), "private fun onStats(", "\n    /** WHEP-HT. */"))
        assertInOrder(onStats, "onSample(sample)", "monitor.next(sample)")
        assertTrue("ReceiveMonitor(attempt, judgesDecoding = judgesDecoding)" in source(CONNECTION))
    }

    @Test
    fun everyAttemptReportsItsFirstFrame() {
        val play = slice(engine, "fun play(tile: Long", "\n    fun ")
        assertTrue("expectFrame(" in play, play)
        assertTrue("GridEvent.FrameDrawn(" in engine && "WhepEvent.FrameDrawn(" !in engine)
        val sink = codeOnly(source(SINK))
        assertTrue("fun expectFrame(onFrame: (width: Int, height: Int) -> Unit)" in sink)
        assertTrue(Regex("""addFrameListener\(\{ _ -> runCatching \{ .*onFrame\(.*\) \} \}, 0F, null, true\)""") in sink, sink)
    }

    @Test
    fun nothingTheHostCallsWaits() {
        listOf("CountDownLatch", ".await(", "releaseSurface(", "runBlocking", "Thread.sleep", ".join(").forEach {
            assertTrue(it !in bothFiles, "the grid must not contain $it")
        }
        assertTrue("fun releaseSurfaceAsync(done: () -> Unit)" in source(SINK))
    }

    @Test
    fun releaseFreesEveryNativeObjectOnceInOrder() {
        val release = slice(engine, "fun release(done: () -> Unit) {", "\n    }")
        assertInOrder(release, "released.compareAndSet(false, true)", "handler.post")
        val teardown = slice(engine, "private fun teardown(", "\n    private fun detach(")
        assertInOrder(
            teardown, ".close()", ".release()", "factory?.dispose()", "egl?.release()", "audioModule?.release()", "scope.cancel()", "thread.quitSafely()"
        )
    }

    // Review M6: attempt numbers repeat across tiles, so the grid's PREVIEWSTAT lines name the tile; the single player's are unchanged.
    @Test
    fun theGridsPreviewStatLinesNameTheirTile() {
        assertTrue("statsLabel = \"tile=\$tile \"" in native, native)
        val connection = codeOnly(source(CONNECTION))
        assertTrue("private val statsLabel: String = \"\"" in connection)
        assertTrue("\"PREVIEWSTAT %sattempt=%d" in connection && "statsLabel, attempt," in connection, connection)
    }

    @Test
    fun onlyTheSinkSetsAThreadHandler() {
        assertTrue("setUncaughtExceptionHandler" !in bothFiles)
    }

    @Test
    fun theGridThreadIsOneHandlerThread() {
        assertTrue("HandlerThread(name)" in native && "HandlerGridThread(\"WHEP-GRID\")" in engine)
    }
}
