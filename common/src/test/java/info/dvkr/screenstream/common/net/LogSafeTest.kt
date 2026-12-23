package info.dvkr.screenstream.common.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class LogSafeTest {

    @Test fun anRtspAddressLosesItsCredentials() =
        assertEquals("rtsps://stream.example.com:8322/s-7f3a2b", LogSafe.url("rtsps://s-7f3a2b:PUBLISH-SECRET@stream.example.com:8322/s-7f3a2b"))

    @Test fun anHttpsAddressLosesItsQueryAndFragment() =
        assertEquals("https://rtc.example.com/s-7f3a2b/whep", LogSafe.url("https://rtc.example.com/s-7f3a2b/whep?token=QUERY-SECRET#FRAGMENT-SECRET"))

    @Test fun hostPortAndPathStay() {
        assertEquals("http://192.0.2.14:8080/api/v1/devices/me/config", LogSafe.url("http://192.0.2.14:8080/api/v1/devices/me/config"))
        assertEquals("https://stream.example.com", LogSafe.url(" https://stream.example.com "))
    }

    @Test fun anAddressThatDoesNotParseIsNotEchoed() {
        listOf(
            "rtsp://user:PASS SECRET@stream.example.com/s-1",
            "rtsp://user:p@SECRET@stream.example.com/s-1",
            "PLAIN-SECRET",
            "rtsp://user:%zzSECRET@stream.example.com"
        ).forEach { url ->
            val logged = LogSafe.url(url)
            assertFalse(logged.contains("SECRET"), "$url -> $logged")
        }
    }

    @Test fun noAddressSaysSo() {
        assertEquals("<no address>", LogSafe.url(null))
        assertEquals("<no address>", LogSafe.url(""))
    }

    // Exception texts carry request addresses, e.g. Ktor's "[url=..., request_timeout=...]".
    @Test fun everyAddressInAFreeTextIsReducedToHostAndPath() {
        val text = "Request timeout has expired [url=https://stream.example.com/api/v1/devices/me/state?source=QUERY-SECRET, request_timeout=10000 ms]\n" +
                "\tCaused by: java.io.IOException: rtsp://s-1:PUBLISH-SECRET@[2001:db8::1]:8554/s-1 and (rtsps://u:p%40SECRET@stream.example.com:8322/s-1)"
        val logged = LogSafe.text(text)
        assertFalse(logged.contains("SECRET"), logged)
        assertEquals(
            "Request timeout has expired [url=https://stream.example.com/api/v1/devices/me/state, request_timeout=10000 ms]",
            logged.lines().first()
        )
        assertEquals("rtsps://stream.example.com:8322/s-1)", logged.substringAfter("(").substringBefore("\n"))
    }

    @Test fun aTextWithoutAddressesStaysAsItIs() {
        val text = "java.net.SocketTimeoutException: Read timed out\n\tat java.base/java.net.Socket.read(Socket.java:1)"
        assertEquals(text, LogSafe.text(text))
    }

    // m4: a comma, a parenthesis or a bracket inside the credentials does not cut the address short.
    @Test fun anAddressIsReducedWholeWhateverItsPasswordContains() {
        val logged = LogSafe.text("connect rtsp://u:pa,ss@stream.example.com/p failed; rtsp://u:12)ss@stream.example.com/q, done [https://u:a]b@rtc.example.com/w]")
        assertEquals("connect rtsp://stream.example.com/p failed; rtsp://stream.example.com/q, done [<unparseable address>", logged)
    }

    @Test fun anUnparseableAddressIsDroppedUpToTheNextWhiteSpace() {
        assertEquals("connect <unparseable address> failed", LogSafe.text("connect rtsp://u:%zzSE,CRET@stream.example.com/p failed"))
    }

    @Test fun twoAddressesWithoutWhiteSpaceAreReducedEachOnItsOwn() {
        assertEquals("https://a.example/x,https://b.example/y", LogSafe.text("https://a.example/x,https://u:SECRET@b.example/y"))
    }

    @Test fun aBracketedIpv6HostAtTheEndKeepsItsBracket() {
        assertEquals("see (rtsp://[::1]) and [https://[2001:db8::2]]", LogSafe.text("see (rtsp://u:SECRET@[::1]) and [https://[2001:db8::2]]"))
    }
}
