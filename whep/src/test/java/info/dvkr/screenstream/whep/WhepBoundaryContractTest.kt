package info.dvkr.screenstream.whep

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fences for what keeps the receiver from touching the app's own streaming: it has no JVM seam (every
 * path runs into libwebrtc's native code). Like `WebRtcTeardownContractTest` in `:webrtc`, these pin source spelling,
 * not behaviour.
 */
class WhepBoundaryContractTest {

    private companion object {
        private const val PACKAGE_DIR = "src/main/java/info/dvkr/screenstream/whep"
        private const val ENGINE = "internal/WhepEngine.kt"
        private const val CONNECTION = "internal/WhepConnection.kt"
        private const val SINK = "internal/SurfaceSink.kt"
        private const val INITIALIZE = "PeerConnectionFactory.initialize("
    }

    private fun moduleFile(relativePath: String): File {
        val candidates = listOf(File(relativePath), File("whep/$relativePath"), File("../whep/$relativePath"))
        return candidates.firstOrNull { it.exists() }
            ?: fail("cannot locate $relativePath from ${File("").absolutePath}; tried ${candidates.map { it.path }}")
    }

    private val packageDir: File by lazy { moduleFile(PACKAGE_DIR) }

    private fun source(relativeToPackage: String): String = File(packageDir, relativeToPackage).readText()

    private fun allSources(): Map<String, String> =
        packageDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { it.relativeTo(packageDir).invariantSeparatorsPath to it.readText() }

    private fun slice(source: String, from: String, to: String): String {
        val after = source.substringAfter(from, missingDelimiterValue = "")
        assertTrue(after.isNotBlank(), "\"$from\" not found")
        val body = after.substringBefore(to, missingDelimiterValue = "")
        assertTrue(body.isNotBlank(), "\"$to\" not found after \"$from\"")
        return body
    }

    private fun codeOnly(body: String): String = body.lineSequence().joinToString("\n") { it.substringBefore("//") }

    private fun assertInOrder(body: String, vararg calls: String) {
        val positions = calls.map { body.indexOf(it) }
        assertTrue(positions.all { it >= 0 }, "all of ${calls.toList()} must be there. Body was:\n$body")
        assertTrue(positions.zipWithNext().all { (a, b) -> a < b }, "${calls.toList()} must come in this order. Body was:\n$body")
    }

    @Test
    fun thePublicApiShowsNoLibraryType() {
        val public = packageDir.listFiles { file -> file.isFile && file.extension == "kt" }.orEmpty()
        assertEquals(
            setOf("StreamPlayer.kt", "WhepPlayer.kt", "WhepSignaling.kt", "WhepEvent.kt"),
            public.map { it.name }.toSet(),
            "the public package holds exactly the player API"
        )
        public.forEach { assertTrue("import org.webrtc" !in it.readText(), "${it.name} must not import org.webrtc") }
    }

    @Test
    fun theLibraryIsInitializedOnlyThroughTheProcessGuard() {
        val calls = allSources().flatMap { (path, text) ->
            val lines = text.lines()
            lines.indices.filter { INITIALIZE in lines[it] }.map { Triple(path, it, lines) }
        }
        assertEquals(listOf(ENGINE), calls.map { it.first }, "$INITIALIZE must occur exactly once in the module, in $ENGINE")
        val (_, at, lines) = calls.single()
        val window = (lines.subList(maxOf(0, at - 3), at) + lines[at].substringBefore(INITIALIZE)).joinToString("\n")
        assertTrue(window.contains("WebRtcLibraryInit.process.ensure"), "$INITIALIZE must run inside WebRtcLibraryInit.process.ensure. Lines were:\n$window")
    }

    @Test
    fun theReceiverLeavesTheAudioSessionAndTheMicrophoneAlone() {
        val engine = source(ENGINE)
        listOf("setMode(", "requestAudioFocus", "createAudioSource(").forEach { call ->
            assertTrue(call !in engine, "$ENGINE must not call $call")
            allSources().forEach { (path, text) -> assertTrue(call !in text, "$path must not call $call") }
        }
        assertTrue("ALLOW_CAPTURE_BY_NONE" in engine && "USAGE_MEDIA" in engine, "$ENGINE must play as media that other apps cannot capture")
    }

    @Test
    fun theReceiverDependsOnNothingOfThePublisher() {
        allSources().forEach { (path, text) -> assertTrue("info.dvkr.screenstream.webrtc" !in text, "$path must not use the :webrtc module") }
        assertTrue("projects.webrtc" !in moduleFile("build.gradle.kts").readText(), ":whep must not depend on :webrtc")
    }

    @Test
    fun releaseFreesEveryNativeObjectInOrderOnTheReceiverThread() {
        val engine = source(ENGINE)
        val release = codeOnly(slice(engine, "    fun release() {", "\n    // WHEP-HT."))
        assertInOrder(release, "released.compareAndSet(false, true)", "releaseSurface(", "handler.post { teardown(")
        val teardown = codeOnly(slice(engine, "private fun teardown(", "\n    private fun closeConnection()"))
        assertInOrder(
            teardown,
            "closeConnection()", "sink.release()", "factory?.dispose()", "egl?.release()", "audioModule?.release()", "scope.cancel()", "thread.quitSafely()"
        )
    }

    @Test
    fun aConnectionTakesItsSinksOffBeforeDisposingThePeerConnection() {
        val teardown = codeOnly(slice(source(CONNECTION), "private fun teardown()", "\n    private fun logStats("))
        assertTrue("if (tornDown) return" in teardown, "the teardown must run once. Body was:\n$teardown")
        assertInOrder(teardown, "job.cancel()", "session.close()", "removeSink(", "peerConnection = null", "pc?.dispose()")
    }

    @Test
    fun aRenderThreadFailureStaysOnThatThread() {
        allSources().forEach { (path, text) ->
            assertTrue("setDefaultUncaughtExceptionHandler" !in text, "$path must not touch the process-wide handler")
            if (path != SINK) assertTrue("setUncaughtExceptionHandler" !in text, "only $SINK sets a handler, on its own render thread: $path")
        }
        val sink = codeOnly(source(SINK))
        assertInOrder(sink, "EglThread.create(", "setUncaughtExceptionHandler", "renderer.init(renderThread", "renderer.createEglSurface(")
    }

    // The library notifies a frame listener on the render thread, once, after drawing a frame to the surface (applyFpsReduction: only a
    // frame it drew); scale 0 reads no pixels back. The listener must not throw there.
    @Test
    fun aSurfaceReportsTheFirstFrameDrawnToIt() {
        val sink = codeOnly(source(SINK))
        assertInOrder(sink, "renderer.createEglSurface(", "renderer.addFrameListener(", "0F, null, true)")
        assertTrue(Regex("""addFrameListener\(\{ _ -> runCatching \{ onFirstFrame\(\) \} \}, 0F, null, true\)""") in sink, sink)
        assertTrue("onFirstFrame = { emit(WhepEvent.FrameDrawn(lastAttempt, surface)) }" in source(ENGINE))
    }

    @Test
    fun h265IsNeitherOfferedNorApplied() {
        val connection = source(CONNECTION)
        assertTrue(
            connection.lines().any { "setCodecPreferences(" in it && "CodecPolicy.offerable" in it },
            "the video transceiver's codec preferences must drop what CodecPolicy does not offer"
        )
        val negotiate = codeOnly(slice(connection, "private fun negotiate()", "\n    private suspend fun exchange("))
        assertInOrder(negotiate, "Negotiation.offerToSend(offer)", "return fail(WhepEvent.CannotDecode", "exchange(sent)")
        val exchange = codeOnly(slice(connection, "private suspend fun exchange(", "\n    private fun onAnswerApplied()"))
        assertInOrder(
            exchange, "session.exchange(offer)", "Negotiation.refusal(attempt, answer)", "return fail(it)", "setRemoteDescription("
        )
    }

    @Test
    fun everyLibraryCallbackOnlyHopsToTheReceiverThread() {
        val lines = source(CONNECTION).lines()
        val callbacks = lines.filter { "override fun on" in it }
        assertTrue(callbacks.size >= 10, "expected the PeerConnection.Observer and SdpObserver overrides, found $callbacks")
        callbacks.forEach { line ->
            assertTrue(line.trimEnd().endsWith("{}") || "= fromLibrary {" in line, "a library callback must be empty or only call fromLibrary: $line")
        }
        val stats = lines.filter { "getStats" in it }
        assertTrue(stats.isNotEmpty() && stats.all { "fromLibrary {" in it }, "the stats callback must only call fromLibrary: $stats")
    }
}
