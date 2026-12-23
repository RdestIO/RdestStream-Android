package info.dvkr.screenstream.common.net

import com.elvishew.xlog.LogItem
import com.elvishew.xlog.LogLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RedactingLogInterceptorTest {

    @Test fun theLineLosesTheUserInfoAndQueryOfEveryAddressAndKeepsItsLevelAndTag() {
        val item = LogItem(LogLevel.WARN, "SSApp", "Failed\nio.ktor.client.plugins.HttpRequestTimeoutException: Request timeout has expired " +
                "[url=https://stream.example.com/api/v1/devices/me/state?source=QUERY-SECRET, request_timeout=10000 ms]\n" +
                "Caused by: java.io.IOException: rtsp://s-1:PUBLISH-SECRET@stream.example.com:8554/s-1")
        val logged = RedactingLogInterceptor().intercept(item)
        assertFalse(logged.msg.contains("SECRET"), logged.msg)
        assertEquals(LogLevel.WARN, logged.level)
        assertEquals("SSApp", logged.tag)
        assertEquals("Caused by: java.io.IOException: rtsp://stream.example.com:8554/s-1", logged.msg.lines().last())
    }
}
