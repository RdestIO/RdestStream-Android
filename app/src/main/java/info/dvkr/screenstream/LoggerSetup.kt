package info.dvkr.screenstream

import com.elvishew.xlog.LogConfiguration
import com.elvishew.xlog.LogLevel
import com.elvishew.xlog.printer.AndroidPrinter
import com.elvishew.xlog.printer.Printer
import info.dvkr.screenstream.common.net.RedactingLogInterceptor

/** The XLog configuration and printers of [BaseApp]. */
internal class LoggerSetup private constructor(val configuration: LogConfiguration, val printers: Array<Printer>) {

    companion object {
        /**
         * A debuggable build prints every line to logcat. A release attaches no printer, so its level is [LogLevel.NONE] and a line costs
         * no formatting; [configureRelease] runs after that and may raise it. Every line that is printed passes [RedactingLogInterceptor].
         */
        fun of(debuggable: Boolean, configureRelease: (LogConfiguration.Builder) -> Unit = {}): LoggerSetup {
            val configuration = LogConfiguration.Builder()
                .tag("SSApp")
                .addInterceptor(RedactingLogInterceptor())
                .apply { if (!debuggable) logLevel(LogLevel.NONE).also(configureRelease) }
                .build()
            return LoggerSetup(configuration, if (debuggable) arrayOf(AndroidPrinter()) else emptyArray())
        }
    }
}
