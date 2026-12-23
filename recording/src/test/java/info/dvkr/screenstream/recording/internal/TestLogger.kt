package info.dvkr.screenstream.recording.internal

import com.elvishew.xlog.LogLevel
import com.elvishew.xlog.XLog

/** The code under test logs, and XLog throws until it is initialized; [LogLevel.NONE] keeps printers out. */
internal object TestLogger {

    private var initialized = false

    @Synchronized
    fun ensureInitialized() {
        if (initialized) return
        initialized = true
        // A second init (another test class in the same JVM) only warns, so failures here are ignorable.
        runCatching { XLog.init(LogLevel.NONE) }
    }
}
