package info.dvkr.screenstream.rtsp.internal.rtsp

import java.net.URISyntaxException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RtspUrlTest {

    @Test fun anRtspsAddressKeepsItsParts() {
        val url = RtspUrl.parse("rtsps://s-7f3a2b:PUBLISH-SECRET@rtc.example.com:8322/s-7f3a2b")
        assertTrue(url.tlsEnabled)
        assertEquals("rtc.example.com", url.host); assertEquals(8322, url.port); assertEquals("/s-7f3a2b", url.fullPath)
        assertEquals("s-7f3a2b", url.user); assertEquals("PUBLISH-SECRET", url.password)
    }

    // URI schemes are case-insensitive (RFC 3986): pairing accepts RTSPS:// from rtsps_url, so the client must too.
    @Test fun theSchemeIsReadInAnyCase() {
        assertTrue(RtspUrl.parse("RTSPS://s-7f3a2b:PUBLISH-SECRET@rtc.example.com:8322/s-7f3a2b").tlsEnabled)
        assertFalse(RtspUrl.parse("Rtsp://rtc.example.com:8554/s-7f3a2b").tlsEnabled)
    }

    // The service logs the exception of a bad address; URI puts the whole input into it.
    @Test fun aBadAddressFailsWithoutItsCredentialsInTheException() {
        listOf(
            "rtsp://s-7f3a2b:PUBLISH SECRET@rtc.example.com:8554/s-7f3a2b",
            "ftp://s-7f3a2b:PUBLISH-SECRET@rtc.example.com/s-7f3a2b",
            "rtsp://s-7f3a2b:PUBLISH-SECRET@/s-7f3a2b",
            "s-7f3a2b:PUBLISH-SECRET"
        ).forEach { address ->
            val failure = assertFailsWith<URISyntaxException>(address) { RtspUrl.parse(address) }
            assertFalse(failure.message.orEmpty().contains("SECRET"), failure.message)
            assertFalse(failure.input.orEmpty().contains("SECRET"), failure.input)
        }
    }
}
