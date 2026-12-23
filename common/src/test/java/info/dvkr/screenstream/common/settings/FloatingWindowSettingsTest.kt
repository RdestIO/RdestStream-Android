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
import kotlin.test.assertEquals

/**
 * The grabber's floating window and the stream's each keep their place under keys of their own: a save of one, which rewrites the
 * whole file, keeps the other's. Runs [AppSettingsImpl] on a real DataStore file in a temporary directory.
 */
class FloatingWindowSettingsTest {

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

    private fun AppSettings.Data.grabberWindow() =
        listOf(usbGrabberWindowX, usbGrabberWindowY, usbGrabberWindowWidth, usbGrabberWindowAreaWidth, usbGrabberWindowAreaHeight)
    private fun AppSettings.Data.streamWindow() =
        listOf(streamPreviewWindowX, streamPreviewWindowY, streamPreviewWindowWidth, streamPreviewWindowAreaWidth, streamPreviewWindowAreaHeight)

    @Test
    fun eachWindowKeepsItsPlaceWhenTheOtherSavesItsOwn() = runBlocking {
        withTimeout(10_000) {
            settings.loaded.first { it }
            settings.updateData {
                copy(
                    streamPreviewWindowX = 40, streamPreviewWindowY = 60, streamPreviewWindowWidth = 640,
                    streamPreviewWindowAreaWidth = 1080, streamPreviewWindowAreaHeight = 1971
                )
            }
            settings.updateData {
                copy(
                    usbGrabberWindowX = 500, usbGrabberWindowY = 900, usbGrabberWindowWidth = 480,
                    usbGrabberWindowAreaWidth = 1080, usbGrabberWindowAreaHeight = 2154
                )
            }
            val afterGrabber = settings.data.first { it.usbGrabberWindowWidth == 480 }
            assertEquals(listOf(40, 60, 640, 1080, 1971), afterGrabber.streamWindow())
            assertEquals(listOf(500, 900, 480, 1080, 2154), afterGrabber.grabberWindow())

            settings.updateData {
                copy(
                    streamPreviewWindowX = 41, streamPreviewWindowY = 61, streamPreviewWindowWidth = 641,
                    streamPreviewWindowAreaWidth = 2034, streamPreviewWindowAreaHeight = 1017
                )
            }
            val afterStream = settings.data.first { it.streamPreviewWindowWidth == 641 }
            assertEquals(listOf(500, 900, 480, 1080, 2154), afterStream.grabberWindow())
            assertEquals(listOf(41, 61, 641, 2034, 1017), afterStream.streamWindow())
        }
    }
}
