package info.dvkr.screenstream.common.settings

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Preview tab's segment choice is written to the file and kept when another setting is saved. [AppSettingsImpl] on a real DataStore file. */
class PreviewSegmentSettingsTest {

    private val dir: File = Files.createTempDirectory("app-settings").toFile()

    // The two calls DataStore makes to find its file; nothing else of a Context is used.
    private val context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
    }

    private val settings = AppSettingsImpl(context)

    @AfterTest fun tearDown() {
        dir.deleteRecursively()
    }

    private fun storedFile(): String = dir.walkTopDown().filter { it.isFile }.joinToString { String(it.readBytes(), Charsets.ISO_8859_1) }

    @Test
    fun theViewsChoiceIsStoredAndOutlivesTheSaveOfAnotherSetting() = runBlocking {
        withTimeout(10_000) {
            settings.loaded.first { it }
            assertFalse(settings.data.value.previewViewsSelected)
            settings.updateData { copy(previewViewsSelected = true) }
            assertTrue(settings.data.first { it.previewViewsSelected }.previewViewsSelected)
            assertTrue("PREVIEW_VIEWS_SELECTED" in storedFile())

            settings.updateData { copy(streamPreviewWindowWidth = 640) }
            val afterOther = settings.data.first { it.streamPreviewWindowWidth == 640 }
            assertTrue(afterOther.previewViewsSelected)
            assertTrue("PREVIEW_VIEWS_SELECTED" in storedFile())

            settings.updateData { copy(previewViewsSelected = false) }
            assertFalse(settings.data.first { !it.previewViewsSelected }.previewViewsSelected)
            assertFalse("PREVIEW_VIEWS_SELECTED" in storedFile())
        }
    }
}
