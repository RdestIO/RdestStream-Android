package info.dvkr.screenstream.common.stop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Source-level fence: every literal stop reason handed to a module must have an explicit [StopCause], so a
 * new `stopStream("…")` call cannot silently fall through to [StopCauses.classify]'s default.
 *
 * Pins source spelling, not behaviour (same limitation as `WebRtcTeardownContractTest`): a reason built at
 * run time or passed through a variable is not seen. The RTSP reasons chosen by an expression
 * (`RtspClientDisconnect`/`RtspClientError`, and `RecoverError`/`Destroy`/`InternalError` in the event
 * `when`) are pinned by name in [StopCauseTest] instead.
 */
class StopReasonCoverageTest {

    private companion object {
        private val STOP_CALL = Regex("""(?:StopStream|stopStream)\([^)"]*"([^"]*)"""")
        private const val RTSP_SERVICE = "rtsp/src/main/java/info/dvkr/screenstream/rtsp/internal/RtspStreamingService.kt"
    }

    private fun locate(relativePath: String): File {
        // Gradle runs unit tests with the module directory as the working directory; the fallbacks
        // cover a run from the repository root or from a nested build directory.
        val candidates = listOf(File("../$relativePath"), File(relativePath), File("../../$relativePath"))
        return candidates.firstOrNull { it.exists() }
            ?: fail("cannot locate $relativePath from ${File("").absolutePath}; tried ${candidates.map { it.path }}")
    }

    private fun stopReasonLiterals(root: String): List<String> {
        val dir = locate(root)
        assertTrue(dir.isDirectory, "$root is not a directory")
        return dir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> STOP_CALL.findAll(file.readText()).map { it.groupValues[1].substringBefore('$') } }
            .toList()
    }

    @Test
    fun everyLiteralStopReasonHasAnExplicitCause() {
        val sentinels = mapOf(
            "app/src/main" to "remote",
            "rtsp/src/main" to "RtspServerError", // named-argument call: proves the broadened regex is in effect
            "webrtc/src/main" to "CaptureFatal"
        )
        val unclassified = mutableListOf<String>()
        sentinels.forEach { (root, sentinel) ->
            val literals = stopReasonLiterals(root)
            assertTrue(sentinel in literals, "$root: expected stop reason \"$sentinel\" among $literals")
            literals.filter { StopCauses.explicit(it) == null }.forEach { unclassified += "$root: \"$it\"" }
        }
        assertTrue(unclassified.isEmpty(), "stop reasons with no explicit StopCause:\n${unclassified.joinToString("\n")}")
    }

    @Test
    fun rtspGrabberLossEndsTheSessionAsUsbGrabberLost() {
        val source = locate(RTSP_SERVICE).readText()

        val lostArm = source.substringAfter("is InternalEvent.UsbGrabberLost ->", missingDelimiterValue = "")
            .substringBefore("\n            is InternalEvent.", missingDelimiterValue = "")
        assertTrue(lostArm.isNotBlank(), "UsbGrabberLost arm not found in $RTSP_SERVICE")
        assertTrue(
            Regex("""stopReason\s*=\s*"UsbGrabberLost"""").containsMatchIn(lostArm),
            "the UsbGrabberLost arm must end the session with stopReason = \"UsbGrabberLost\". Arm was:\n$lostArm"
        )

        // Grabber open/foreground/pipeline failures keep "InternalError"; only the loss is reported as such.
        assertEquals(1, Regex("""stopReason\s*=\s*"UsbGrabberLost"""").findAll(source).count())

        // The reason must survive the InternalEvent.Error hop instead of being replaced by "InternalError".
        assertTrue(
            source.contains("is InternalEvent.Error -> event.stopReason"),
            "the stop-reason `when` must take InternalEvent.Error's own stopReason"
        )
    }
}
