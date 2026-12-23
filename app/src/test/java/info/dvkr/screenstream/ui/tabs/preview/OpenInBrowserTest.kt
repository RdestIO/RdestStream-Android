package info.dvkr.screenstream.ui.tabs.preview

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import info.dvkr.screenstream.upload.TestLogger
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenInBrowserTest {

    private val url = "https://auth.example.com/oauth/v2/authorize?client_id=app"

    private class Device(private val refusal: RuntimeException? = null) : ContextWrapper(null) {
        var starts = 0

        override fun startActivity(intent: Intent?) = startActivity(intent, null)

        override fun startActivity(intent: Intent?, options: Bundle?) {
            starts++
            refusal?.let { throw it }
        }
    }

    @BeforeTest fun setUp() = TestLogger.ensureInitialized()

    @Test fun theAddressIsHandedToTheBrowser() {
        val device = Device()
        assertTrue(openInBrowser(device, url)); assertEquals(1, device.starts)
    }

    @Test fun aDeviceWithoutABrowserIsReportedNotThrown() {
        val device = Device(ActivityNotFoundException())
        assertFalse(openInBrowser(device, url)); assertEquals(1, device.starts)
    }

    // m3: thrown from a LaunchedEffect it would end the process, a running broadcast with it.
    @Test fun aBrowserThatRefusesTheStartIsReportedNotThrown() {
        listOf(SecurityException("Permission Denial"), IllegalStateException(), IllegalArgumentException()).forEach { refusal ->
            val device = Device(refusal)
            assertFalse(openInBrowser(device, url), "$refusal"); assertEquals(1, device.starts)
        }
    }

    @Test fun theAppHasNoWebView() {
        val main = listOf("src/main", "app/src/main").map(::File).firstOrNull { it.isDirectory } ?: error("src/main not found from ${File("").absolutePath}")
        val withWebView = main.walk().filter { it.isFile && it.extension in setOf("kt", "xml") && "WebView" in it.readText() }.map { it.name }.toList()
        assertEquals(emptyList(), withWebView)
    }
}
