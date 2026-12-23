package info.dvkr.screenstream

import com.elvishew.xlog.LogItem
import com.elvishew.xlog.LogLevel
import com.elvishew.xlog.LogConfiguration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The XLog setup of BaseApp, debug and release: every line that is printed passes the address redaction first. */
class LoggerSetupTest {

    private val line = "connect rtsps://s-7f3a2b:PUBLISH-SECRET@stream.example.com:8322/s-7f3a2b failed"

    private fun LogConfiguration.intercepted(): String? =
        interceptors.fold<_, LogItem?>(LogItem(LogLevel.WARN, "SSApp", line)) { item, interceptor -> item?.let(interceptor::intercept) }?.msg

    @Test fun aDebugBuildPrintsEveryLineRedacted() {
        val setup = LoggerSetup.of(debuggable = true)
        assertEquals(1, setup.printers.size)
        assertEquals(LogLevel.ALL, setup.configuration.logLevel)
        assertEquals("connect rtsps://stream.example.com:8322/s-7f3a2b failed", setup.configuration.intercepted())
    }

    // m5: a release attaches no printer, so a line is neither formatted nor redacted for nobody.
    @Test fun aReleaseWithoutAPrinterFormatsNoLine() {
        val setup = LoggerSetup.of(debuggable = false)
        assertTrue(setup.printers.isEmpty())
        assertEquals(LogLevel.NONE, setup.configuration.logLevel)
    }

    @Test fun aReleaseHookThatRaisesTheLevelStillGetsRedactedLines() {
        val setup = LoggerSetup.of(debuggable = false) { it.logLevel(LogLevel.INFO) }
        assertEquals(LogLevel.INFO, setup.configuration.logLevel)
        assertFalse(setup.configuration.intercepted().orEmpty().contains("PUBLISH-SECRET"))
    }
}
