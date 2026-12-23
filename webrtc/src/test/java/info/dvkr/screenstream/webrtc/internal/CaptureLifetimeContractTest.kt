package info.dvkr.screenstream.webrtc.internal

import info.dvkr.screenstream.webrtc.internal.CaptureLifetime.Event
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fences for how `WebRtcStreamingService` feeds [CaptureLifetime] (no JVM seam, see
 * [WebRtcTeardownContractTest]; this pins spelling, not behaviour).
 *
 * 1. Every literal reason the service passes to `stopStream(` is listed here with the lifetime event it stands for, so
 *    a new stop site has to be classified on purpose: a stream stop must never end a recording, a capture loss must.
 * 2. External stop requests (`Intentable.StopStream`: button, tile, overlay, notification, remote, unpair) are stream
 *    stops whatever their reason says, and a lost projection is NOT one of them: it has its own event.
 * 3. `stopStream` ends the recording before it tears down the publisher or the capture, and leaves the capture alone
 *    unless the lifetime releases it.
 */
class CaptureLifetimeContractTest {

    private companion object {
        private const val SERVICE = "src/main/java/info/dvkr/screenstream/webrtc/internal/WebRtcStreamingService.kt"
        private val STOP_CALL = Regex("""stopStream\("([^"$]*)""")

        private val EXPECTED: Map<String, Event> = mapOf(
            "HandleMessageException" to Event.CAPTURE_LOST,
            "ProjectionCoordinator.onStop[g=" to Event.CAPTURE_LOST,
            "CaptureFatal" to Event.CAPTURE_LOST,
            "UsbGrabberOpenFailed" to Event.CAPTURE_LOST,
            "UsbGrabberLost" to Event.CAPTURE_LOST,
            "InternalError" to Event.STOP_STREAM,
            "RecoverError" to Event.STOP_STREAM,
            "Destroy" to Event.CAPTURE_LOST,
            "StartProjectionInterrupted" to Event.CAPTURE_LOST,
            "ProjectionAcquireRejected" to Event.CAPTURE_LOST,
            "AudioStartBlocked" to Event.CAPTURE_LOST,
            "StartProjectionFailed" to Event.CAPTURE_LOST,
            "UsbGrabberForegroundFailed" to Event.CAPTURE_LOST,
            "UsbGrabberWhipConfigMissing" to Event.STOP_STREAM,
            "UsbGrabberCaptureFailed" to Event.CAPTURE_LOST,
            "UsbGrabberPublisherFailed" to Event.STOP_STREAM,
            "PublisherPermanent" to Event.STOP_STREAM
        )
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

    private fun codeOnly(body: String): String = body.lineSequence().joinToString("\n") { it.substringBefore("//") }

    @Test
    fun everyLiteralStopReasonIsClassifiedOnPurpose() {
        val literals = STOP_CALL.findAll(readModuleSource(SERVICE)).map { it.groupValues[1] }.toSet()
        assertTrue("CaptureFatal" in literals, "sentinel not found among $literals")
        val unlisted = literals - EXPECTED.keys
        assertTrue(unlisted.isEmpty(), "stop reasons without an expected lifetime event (add them to EXPECTED): $unlisted")
        EXPECTED.forEach { (reason, event) ->
            if (reason in literals) assertEquals(event, CaptureLifetime.stopEventFor(reason), "stopEventFor(\"$reason\")")
        }
    }

    @Test
    fun externalStopRequestsAreStreamStopsAndAProjectionLossIsNotOne() {
        val source = readModuleSource(SERVICE)
        assertTrue(
            source.contains("is WebRtcEvent.Intentable.StopStream -> stopStream(event.reason, CaptureLifetime.Event.STOP_STREAM)"),
            "Intentable.StopStream must stop the stream only, whatever reason the caller passed"
        )
        val onStop = codeOnly(slice(source, "onProjectionStopped = { generation ->", "\n            }"))
        assertTrue(
            !onStop.contains("StopStream(") && onStop.contains("sendEvent(InternalEvent.ProjectionStopped("),
            "a lost projection must reach the service as its own event, not as a stop request. Lambda was:\n$onStop"
        )
        val arm = codeOnly(slice(source, "is InternalEvent.ProjectionStopped ->", "\n\n"))
        assertTrue(arm.contains("CaptureLifetime.Event.CAPTURE_LOST"), "ProjectionStopped must end the capture. Arm was:\n$arm")
    }

    @Test
    fun stopStreamEndsTheRecordingFirstAndKeepsACaptureTheRecordingStillWants() {
        val body = codeOnly(slice(readModuleSource(SERVICE), "private fun stopStream(", "\n    private fun Throwable.toWebRtcError()"))
        val endRecording = body.indexOf("endRecording(")
        val keep = body.indexOf("if (Effect.RELEASE_CAPTURE !in effects)")
        assertTrue(endRecording >= 0 && keep >= 0, "stopStream must call endRecording( and gate the capture teardown. Body was:\n$body")
        listOf("reconnect.reduce(ReconnectInput.Stop)", "publisher?.stop()", "webRtcProjection.stop()", "projectionCoordinator.stop()")
            .forEach { step -> assertTrue(endRecording < body.indexOf(step), "the recording must end before `$step`. Body was:\n$body") }
        assertTrue(keep > body.indexOf("streaming = false"), "the stream part must be torn down before the gate. Body was:\n$body")
        listOf("webRtcProjection.stop()", "projectionCoordinator.stop()", "service.stopForeground()", "sessionLocks.release(")
            .forEach { step -> assertTrue(keep < body.indexOf(step), "`$step` belongs behind the capture gate. Body was:\n$body") }
    }
}
