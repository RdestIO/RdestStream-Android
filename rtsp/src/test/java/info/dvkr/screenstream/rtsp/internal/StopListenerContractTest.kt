package info.dvkr.screenstream.rtsp.internal

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fence for the end-of-session notification (`StreamStopListener`): `RtspStreamingService`
 * has no JVM seam (see [RtspTeardownContractTest]), so this pins spelling, not behaviour.
 *
 * `stopStream` must tell the listener right after reading its entry state, before any teardown, wrapped in
 * `runCatching` so a failing listener can neither skip nor delay the transport teardown. `wasLive` comes
 * from the session tracker (set once capture started), never from `projectionState.active`, which is
 * already non-null for a start that fails before capture. Twin:
 * `webrtc/src/test/java/info/dvkr/screenstream/webrtc/internal/StopListenerContractTest.kt`.
 */
class StopListenerContractTest {

    private companion object {
        private const val SERVICE = "src/main/java/info/dvkr/screenstream/rtsp/internal/RtspStreamingService.kt"
        private const val KOIN = "src/main/java/info/dvkr/screenstream/rtsp/RtspKoinModule.kt"
        private const val NOTIFY = "runCatching { stopListener.onSessionEnded("
        private const val SESSION_FLAG = "sessionAnalyticsTracker.isSessionActive"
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

    private fun slice(source: String, from: String, to: String): String {
        val after = source.substringAfter(from, missingDelimiterValue = "")
        assertTrue(after.isNotBlank(), "\"$from\" not found in the sliced source")
        val body = after.substringBefore(to, missingDelimiterValue = "")
        assertTrue(body.isNotBlank(), "\"$to\" not found after \"$from\" in the sliced source")
        return body
    }

    /** Drops `//` comment tails; the stopStream body has no `//` inside a string literal. */
    private fun codeOnly(body: String): String = body.lineSequence().joinToString("\n") { it.substringBefore("//") }

    private fun stopStreamBody(): String =
        codeOnly(slice(readModuleSource(SERVICE), "private suspend fun stopStream(", "\n    }\n"))

    @Test
    fun stopStreamNotifiesTheListenerBeforeAnyTeardown() {
        val body = stopStreamBody()
        val notify = body.indexOf(NOTIFY)
        assertTrue(notify >= 0, "stopStream must call `$NOTIFY...) }`. Body was:\n$body")
        assertEquals(1, Regex("stopListener\\.onSessionEnded\\(").findAll(body).count(), "notify exactly once. Body was:\n$body")

        val consumers = body.indexOf("val activeConsumersAtStop")
        assertTrue(consumers in 0 until notify, "the listener is told after `val activeConsumersAtStop`. Body was:\n$body")
        listOf(
            "service.setReconnecting(",
            "resizeActor?.close()",
            "clientController?.stop()",
            "serverController?.stop(",
            "projectionState.active?.stop(",
            "sessionAnalyticsTracker.onEnded("
        ).forEach { step ->
            val at = body.indexOf(step)
            assertTrue(at >= 0, "stopStream is expected to contain `$step`; update this fence if it moved. Body was:\n$body")
            assertTrue(notify < at, "the listener must be told before `$step`. Body was:\n$body")
        }
    }

    @Test
    fun wasLiveIsTheTrackersSessionFlagNotTheActiveCapture() {
        val body = stopStreamBody()
        val notify = body.indexOf(NOTIFY)
        assertTrue(notify >= 0, "stopStream must call `$NOTIFY...) }`. Body was:\n$body")
        val args = body.substringAfter(NOTIFY).substringBefore(")").split(",").map { it.trim() }
        assertEquals(2, args.size, "onSessionEnded takes (reason, wasLive). Body was:\n$body")
        assertEquals("stopReason", args[0], "the listener gets the raw stopReason. Body was:\n$body")

        val wasLive = args[1]
        assertTrue(
            !wasLive.contains("projectionState") && wasLive != "wasStreaming",
            "wasLive must not be projectionState.active (or wasStreaming, its alias): it is non-null for a start " +
                    "that fails before capture. Body was:\n$body"
        )
        val local = Regex("val ${Regex.escape(wasLive)} = (.+)").find(body.substring(0, notify))?.groupValues?.get(1)?.trim()
        assertTrue(
            wasLive == SESSION_FLAG || local == SESSION_FLAG,
            "wasLive must be `$SESSION_FLAG` (directly or through a local defined from it). Body was:\n$body"
        )
        if (local != null) {
            val definition = body.indexOf("val $wasLive = $SESSION_FLAG")
            assertTrue(
                body.substring(definition, notify).lines().drop(1).all { it.isBlank() },
                "the listener call must be the first statement after computing wasLive. Body was:\n$body"
            )
        }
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
            "the listener call must be a plain statement on RTSP-HT, not inside a coroutine or a posted block. Body was:\n$body"
        )
    }

    @Test
    fun theDestroyPathGoesThroughStopStream() {
        val source = readModuleSource(SERVICE)
        assertTrue(
            source.contains("is InternalEvent.Destroy -> \"Destroy\"") &&
                    source.contains("stopStream(stopServer = true, stopReason = stopReason)"),
            "stopModule() -> destroyService() must end the session through stopStream(stopReason = \"Destroy\") " +
                    "so the listener is told"
        )
    }

    @Test
    fun theListenerIsInjected() {
        assertTrue(
            readModuleSource(SERVICE).contains("private val stopListener: StreamStopListener"),
            "RtspStreamingService must take a `stopListener: StreamStopListener` constructor parameter"
        )
        assertTrue(
            readModuleSource(KOIN).contains("stopListener = get()"),
            "RtspKoinModule must inject the StreamStopListener with `stopListener = get()`"
        )
    }
}
