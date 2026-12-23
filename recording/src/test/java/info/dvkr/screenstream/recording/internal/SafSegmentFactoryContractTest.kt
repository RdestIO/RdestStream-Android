package info.dvkr.screenstream.recording.internal

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The factory runs on the SAF provider, which no JVM test has. Pinned in the source text: each of its four ways to fail creating a file
 * goes through [FolderFailure.fileNotCreated].
 */
class SafSegmentFactoryContractTest {

    private val path = "java/info/dvkr/screenstream/recording/internal/SafSegmentFiles.kt"

    private val factory = listOf("src/main/$path", "recording/src/main/$path").map(::File).firstOrNull { it.exists() }?.readText()
        ?.substringAfter("internal class SafSegmentFactory(")?.substringBefore("internal class SafSegmentTarget(")
        ?: error("$path not found from ${File("").absolutePath}")

    @Test
    fun everyFailureToCreateAFileIsClassified() {
        assertEquals(4, Regex("""throw notCreated\(""").findAll(factory).count())
        assertTrue("FolderFailure.fileNotCreated(step, cause) { RecordingFolder.access(context, treeUri) }" in factory)
        assertFalse("RecordingError.FOLDER_UNAVAILABLE" in factory)
    }
}
