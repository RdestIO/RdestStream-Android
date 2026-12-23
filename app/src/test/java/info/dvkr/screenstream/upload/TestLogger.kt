package info.dvkr.screenstream.upload

import com.elvishew.xlog.LogConfiguration
import com.elvishew.xlog.LogLevel
import com.elvishew.xlog.XLog
import com.elvishew.xlog.printer.Printer
import java.util.concurrent.CopyOnWriteArrayList

/** The code under test logs, and XLog throws until it is initialized; log lines are kept only inside [capture]. */
internal object TestLogger {

    private var initialized = false

    @Volatile
    private var sink: MutableList<String>? = null

    @Synchronized
    fun ensureInitialized() {
        if (initialized) return
        initialized = true
        // A second init (another test class in the same JVM) only warns, so failures here are ignorable.
        runCatching { XLog.init(LogConfiguration.Builder().logLevel(LogLevel.ALL).build(), Printer { _, _, msg -> sink?.add(msg) }) }
    }

    /** The messages, stack traces included, logged from any thread while [block] runs. */
    fun capture(block: () -> Unit): List<String> {
        ensureInitialized()
        val lines = CopyOnWriteArrayList<String>()
        sink = lines
        try {
            block()
        } finally {
            sink = null
        }
        return lines.toList()
    }
}
