package info.dvkr.screenstream.rtsp.internal

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fence for the automatic video values (debug options off): `RtspStreamingService` has no JVM seam (see
 * [RtspTeardownContractTest]), so this pins spelling, not behaviour. The values are tested in [StreamVideoPolicyTest],
 * `EffectiveRtspSettingsTest` and [AbrControllerTest].
 */
class AutoVideoWiringContractTest {

    private companion object {
        private const val SERVICE = "src/main/java/info/dvkr/screenstream/rtsp/internal/RtspStreamingService.kt"
        private const val SERVICE_METHOD_END = "\n    }\n"
        private const val CONTROLLER_METHOD_END = "\n        }\n"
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

    private val source: String by lazy { readModuleSource(SERVICE) }

    private fun slice(source: String, from: String, to: String): String {
        val after = source.substringAfter(from, missingDelimiterValue = "")
        assertTrue(after.isNotBlank(), "\"$from\" not found in the sliced source")
        val body = after.substringBefore(to, missingDelimiterValue = "")
        assertTrue(body.isNotBlank(), "\"$to\" not found after \"$from\" in the sliced source")
        return body
    }

    /** Drops `//` comment tails; the sliced bodies have no `//` inside a string literal. */
    private fun codeOnly(body: String): String = body.lineSequence().joinToString("\n") { it.substringBefore("//") }

    private fun serviceMethod(signature: String): String = codeOnly(slice(source, signature, SERVICE_METHOD_END))

    private fun controllerMethod(signature: String): String = codeOnly(slice(source, signature, CONTROLLER_METHOD_END))

    private fun assertInOrder(body: String, vararg steps: String) {
        var from = 0
        steps.forEach { step ->
            val at = body.indexOf(step, from)
            assertTrue(at >= 0, "`$step` is expected after ${steps.takeWhile { it != step }.lastOrNull()?.let { "`$it`" } ?: "the start"}. Body was:\n$body")
            from = at + step.length
        }
    }

    /** The first statement of a `when` branch. */
    private fun firstStatementOf(branch: String): String {
        assertTrue(source.contains(branch), "`$branch` not found")
        return source.substringAfter(branch).lineSequence().drop(1).first { it.isNotBlank() }.trim()
    }

    @Test
    fun everySnapshotOfTheSettingsIsTheEffectiveOne() {
        assertFalse(source.contains("val settings = rtspSettings.data.value"), "a settings snapshot must be `effectiveSettings()`")
        assertFalse(source.contains("rtspSettings.data.value.video"), "a video value must be read from `effectiveSettings()`")
        assertTrue(
            source.contains("rtspSettings.data.value.effective(appSettings.data.value.debugOptionsEnabled)"),
            "effectiveSettings() must apply the debug options to the stored values"
        )
        assertTrue(source.contains("private val autoVideo: Boolean get() ="), "autoVideo must be a getter, read at each use")
    }

    @Test
    fun theStreamGeometryComesFromThePolicy() {
        val body = serviceMethod("private fun streamGeometry(grabber: Boolean")
        assertInOrder(
            body,
            "StreamVideoPolicy.resizeFactor(autoVideo, grabber, ",
            "adjustResizeFactor(",
            "StreamVideoPolicy.fps(grabber, settings.videoFps, ",
            "StreamVideoPolicy.bitrate(autoVideo, width, height, fps, "
        )
        assertFalse(body.contains("settings.videoBitrateBits.coerceIn"), "the bitrate goes through the policy. Body was:\n$body")
    }

    @Test
    fun theAbrCeilingIsTheStreamsOwnBitrate() {
        val body = controllerMethod("private fun startAbrEvaluator()")
        assertTrue(body.contains("projectionState.active?.stream?.bitRate"), "the ceiling is the stream's bitrate. Body was:\n$body")
        assertTrue(body.contains("AbrController.limitsFor("), "the limits come from AbrController.limitsFor. Body was:\n$body")
        assertFalse(body.contains("videoBitrateBits"), "the ceiling must not read the stored bitrate. Body was:\n$body")
        val attach = serviceMethod("private fun attachStream(")
        assertTrue(attach.contains("bitRate = geometry.bitRate"), "the stream keeps the bitrate it was prepared with. Body was:\n$attach")
    }

    @Test
    fun theCeilingFollowsAResizedStream() {
        assertInOrder(
            serviceMethod("private fun onSourceResized("),
            "stream.videoEncoder.prepare(streamTarget.width",
            "stream.bitRate = streamTarget.bitRate",
            "clientController?.onVideoEncoderPrepared()"
        )
        val prepared = controllerMethod("fun onVideoEncoderPrepared()")
        assertTrue(prepared.contains("if (abrJob != null) startAbrEvaluator()"), "a running evaluator restarts. Body was:\n$prepared")
    }

    /** A reconnect holds the floor and re-primes only while `abrCeilingBitrate > 0`: a stale ceiling halves a fixed-bitrate stream. */
    @Test
    fun anEvaluatorThatDoesNotRunLeavesNoCeiling() {
        val start = controllerMethod("private fun startAbrEvaluator()")
        val firstReturn = start.indexOf("return")
        assertTrue(firstReturn >= 0, "startAbrEvaluator is expected to return early when ABR is off. Body was:\n$start")
        val stop = controllerMethod("suspend fun stop() {")
        listOf("abrCeilingBitrate = 0", "abrCurrentTarget = 0").forEach { reset ->
            assertTrue(start.indexOf(reset) in 0 until firstReturn, "`$reset` must come before any early return. Body was:\n$start")
            assertTrue(stop.contains(reset), "stop() must clear `$reset`. Body was:\n$stop")
        }
    }

    /** "Auto" with a remembered name and "Auto" with none ask for the same encoder: no event for a pair that only differs there. */
    @Test
    fun theEncoderListenersCompareTheRequestedEncoder() {
        val start = serviceMethod("override fun start()")
        assertTrue(start.contains("effectiveEncoders.map { it.requestedVideoEncoder() }"), "Body was:\n$start")
        assertTrue(start.contains("effectiveEncoders.map { it.requestedAudioEncoder() }"), "Body was:\n$start")
        val send = serviceMethod("private fun sendCodecChanges(")
        assertTrue(send.contains("OnVideoCodecChange(settings.requestedVideoEncoder())"), "Body was:\n$send")
        assertTrue(send.contains("OnAudioCodecChange(settings.requestedAudioEncoder())"), "Body was:\n$send")
    }

    @Test
    fun theEncoderListenersReadTheEffectiveValues() {
        assertFalse(source.contains("rtspSettings.data.map { it.videoCodecAutoSelect"), "the video encoder listener reads the stored value")
        assertFalse(source.contains("rtspSettings.data.map { it.audioCodecAutoSelect"), "the audio encoder listener reads the stored value")
        val start = serviceMethod("override fun start()")
        assertTrue(start.contains("rtsp.effective(app.debugOptionsEnabled)"), "start() must listen to the effective encoders. Body was:\n$start")
    }

    @Test
    fun aCodecChangeWhileStreamingWaitsForTheStreamToEnd() {
        assertFalse(source.contains("Cannot change codec while streaming"), "a codec change while streaming must not end the stream")
        assertFalse(source.contains("rejectCodecChangeForRecording"), "the deferral replaces rejectCodecChangeForRecording")
        assertEquals(
            "if (deferCodecChangeWhileStreaming(\"OnVideoCodecChange\")) return",
            firstStatementOf("is InternalEvent.OnVideoCodecChange -> {")
        )
        assertEquals(
            "if (deferCodecChangeWhileStreaming(\"OnAudioCodecChange\")) return",
            firstStatementOf("is InternalEvent.OnAudioCodecChange -> {")
        )
        val stop = serviceMethod("private suspend fun stopStream(")
        assertInOrder(stop, "capture.stream = null", "codecChangeDeferred", "sendCodecChanges(effectiveSettings())")
    }
}
