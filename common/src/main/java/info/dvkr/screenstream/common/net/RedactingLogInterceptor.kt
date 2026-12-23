package info.dvkr.screenstream.common.net

import com.elvishew.xlog.LogItem
import com.elvishew.xlog.interceptor.Interceptor

/**
 * Applies [LogSafe.text] to every log line. XLog formats a logged throwable into the message before the interceptors run, so the stack
 * trace and the messages of its causes (Ktor puts the request address in its timeout messages) are covered too.
 */
public class RedactingLogInterceptor : Interceptor {
    override fun intercept(log: LogItem): LogItem = log.apply { msg = LogSafe.text(msg) }
}
