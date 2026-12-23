package info.dvkr.screenstream.webrtc.internal

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fence for the end-of-session notification (`StreamStopListener`): `WebRtcStreamingService`
 * has no JVM seam (see [WebRtcTeardownContractTest]), so this pins spelling, not behaviour.
 *
 * `stopStream` must tell the listener first thing after reading `streaming`, before any teardown, wrapped
 * in `runCatching` so a failing listener can neither skip nor delay the transport teardown. The call is a
 * plain statement on WEBRTC-HT, never a coroutine the teardown could cancel. Twin:
 * `rtsp/src/test/java/info/dvkr/screenstream/rtsp/internal/StopListenerContractTest.kt`.
 */
class StopListenerContractTest {

    private companion object {
        private const val SERVICE = "src/main/java/info/dvkr/screenstream/webrtc/internal/WebRtcStreamingService.kt"
        private const val KOIN = "src/main/java/info/dvkr/screenstream/webrtc/WebRtcKoinModule.kt"
        private const val NOTIFY = "runCatching { stopListener.onSessionEnded("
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

    private fun slice(source: String, from: String, to: String): String {
        val after = source.substringAfter(from, missingDelimiterValue = "")
        assertTrue(after.isNotBlank(), "\"$from\" not found in the sliced source")
        val body = after.substringBefore(to, missingDelimiterValue = "")
        assertTrue(body.isNotBlank(), "\"$to\" not found after \"$from\" in the sliced source")
        return body
    }

    /** Drops `//` comment tails; the stopStream body has no `//` inside a string literal. */
    private fun codeOnly(body: String): String = body.lineSequence().joinToString("\n") { it.substringBefore("//") }

    private fun stopStreamBody(): String = codeOnly(slice(readModuleSource(SERVICE), "private fun stopStream(", "\n    }\n"))

    @Test
    fun stopStreamNotifiesTheListenerBeforeAnyTeardown() {
        val body = stopStreamBody()
        val notify = body.indexOf(NOTIFY)
        assertTrue(notify >= 0, "stopStream must call `$NOTIFY...) }`. Body was:\n$body")
        assertEquals(1, Regex("stopListener\\.onSessionEnded\\(").findAll(body).count(), "notify exactly once. Body was:\n$body")

        val wasStreaming = body.indexOf("val wasStreaming = streaming")
        assertTrue(wasStreaming in 0 until notify, "the listener is told after `val wasStreaming = streaming`. Body was:\n$body")
        assertTrue(
            body.substring(wasStreaming, notify).lines().drop(1).all { it.isBlank() },
            "the listener call must be the first statement after `val wasStreaming = streaming`. Body was:\n$body"
        )
        listOf(
            "service.setReconnecting(",
            "reconnect.reduce(ReconnectInput.Stop)",
            "publisher?.stop()",
            "webRtcProjection.stop()",
            "projectionCoordinator.stop()",
            "streaming = false"
        ).forEach { step ->
            val at = body.indexOf(step)
            assertTrue(at >= 0, "stopStream is expected to contain `$step`; update this fence if it moved. Body was:\n$body")
            assertTrue(notify < at, "the listener must be told before `$step`. Body was:\n$body")
        }
    }

    @Test
    fun theListenerGetsTheRawReasonAndWhetherTheSessionWasLive() {
        val body = stopStreamBody()
        val args = body.substringAfter(NOTIFY).substringBefore(")").split(",").map { it.trim() }
        assertEquals(listOf("reason", "wasStreaming"), args, "onSessionEnded(reason, wasLive = streaming at entry). Body was:\n$body")
    }

    @Test
    fun aFailingListenerIsLoggedAndNeverInterruptsTheTeardown() {
        val body = stopStreamBody()
        val notify = body.indexOf(NOTIFY)
        assertTrue(notify >= 0, "stopStream must call `$NOTIFY...) }`. Body was:\n$body")
        val failure = body.indexOf(".onFailure { XLog.w(getLog(\"stopStream\"", notify)
        assertTrue(
            failure in notify until body.indexOf("service.setReconnecting("),
            "a listener failure must be logged at warn level right at the call. Body was:\n$body"
        )
        val before = body.substring(0, notify)
        assertTrue(
            !before.contains("launch") && !before.contains("coroutineScope") && !before.contains("handler.post"),
            "the listener call must be a plain statement on WEBRTC-HT, not inside a coroutine or a posted block. Body was:\n$body"
        )
    }

    @Test
    fun theDestroyPathGoesThroughStopStream() {
        assertTrue(
            readModuleSource(SERVICE).contains("is InternalEvent.Destroy -> stopStream(\"Destroy\")"),
            "stopModule() -> destroyService() must end the session through stopStream(\"Destroy\") so the listener is told"
        )
    }

    @Test
    fun theListenerIsInjected() {
        assertTrue(
            readModuleSource(SERVICE).contains("private val stopListener: StreamStopListener"),
            "WebRtcStreamingService must take a `stopListener: StreamStopListener` constructor parameter"
        )
        assertTrue(
            readModuleSource(KOIN).contains("stopListener = get()"),
            "WebRtcKoinModule must inject the StreamStopListener with `stopListener = get()`"
        )
    }
}
