package info.dvkr.screenstream.overlay

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** The record bubble's tap is handled by the service, which no JVM test can run. Pinned in the source text. */
class RecordBubbleTapContractTest {

    private fun file(path: String): File = listOf("src/main/$path", "app/src/main/$path").map(::File).firstOrNull { it.exists() }
        ?: error("$path not found from ${File("").absolutePath}")

    private val service = file("java/info/dvkr/screenstream/overlay/OverlayService.kt").readText()

    // The folder setting the app opens on shows the folder error, not the folder's own label.
    @Test
    fun aFolderTapKeepsTheBlockerBeforeTheAppOpens() {
        val tap = service.substringAfter("private fun onRecBubbleTap()").substringBefore("\n    }\n")
        val branch = tap.substringAfter("RecordBubbleTap.OPEN_FOLDER_SETTING ->").substringBefore("RecordBubbleTap.START_IN_BACKGROUND ->")
        val kept = branch.indexOf("recordingController.keepStartBlocker()")
        val opened = branch.indexOf("startSingleActivity(SingleActivity.EXTRA_OPEN_RECORDING_FOLDER)")
        assertTrue(kept >= 0 && opened > kept, branch)
    }
}
