package info.dvkr.screenstream.overlay

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The record bubble's "no sound" mark is painted by the service, which no JVM test can run. Pinned in the source text: the
 * window created mid-recording and the state collector both paint it through updateRecOverlayView, from the same state.
 */
class RecordBubbleMarkContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    private val service = file("java/info/dvkr/screenstream/overlay/OverlayService.kt").readText()

    /** A member function's block body, from the brace after its declaration to the matching one. */
    private fun function(name: String): String {
        val start = service.indexOf("fun $name(")
        assertTrue(start >= 0, "Missing: fun $name(")
        val open = service.indexOf('{', start)
        var depth = 0
        for (i in open until service.length) {
            when (service[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return service.substring(open + 1, i)
            }
        }
        error("No end of fun $name")
    }

    @Test
    fun theMarkIsPaintedFromTheRecordingStateInOnePlace() {
        val update = function("updateRecOverlayView")
        assertTrue("RecordBubbleSound.silent(currentRecordingState)" in update, "updateRecOverlayView does not read the recording state")
        assertTrue("setNoSoundMark(" in update, "updateRecOverlayView does not paint the mark")
        assertEquals(1, Regex(Regex.escape("setNoSoundMark(")).findAll(service).count(), "setNoSoundMark is called outside updateRecOverlayView")
    }

    @Test
    fun theBubbleCreatedMidRecordingIsPaintedAfterItIsAdded() {
        val apply = function("applyButtonSettings")
        val added = apply.indexOf("addRecView()")
        val painted = apply.indexOf("updateRecOverlayView()")
        assertTrue(added >= 0 && painted > added, "applyButtonSettings must paint the record bubble after adding it")
    }
}
