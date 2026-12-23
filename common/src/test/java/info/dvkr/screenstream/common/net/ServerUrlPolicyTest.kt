package info.dvkr.screenstream.common.net

import info.dvkr.screenstream.common.net.ServerUrlPolicy.Verdict
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerUrlPolicyTest {

    private val release = ServerUrlPolicy(allowHttp = false)
    private val debug = ServerUrlPolicy(allowHttp = true)

    private val https = listOf("https://stream.example.com", "HTTPS://Stream.Example.COM:8443/api/v1", "https://192.0.2.14/s-7f3a2b/whip", "https://[::1]:8443")
    private val http = listOf("http://stream.example.com", "HTTP://192.0.2.14:8080/api/v1", "http://127.0.0.1:8080", "http://[::1]:8080/whep")
    private val invalid = listOf(
        "", "   ", "stream.example.com", "/api/v1", "ftp://stream.example.com", "rtsp://stream.example.com:8554/s-7f3a2b",
        "https://user:secret@stream.example.com", "http://user@192.0.2.14", "https://", "https:///path", "https://bad host"
    )

    @Test fun releaseAllowsHttpsOnly() {
        https.forEach { assertEquals(Verdict.ALLOWED, release.check(it), it) }
        http.forEach { assertEquals(Verdict.CLEARTEXT, release.check(it), it) }
    }

    @Test fun debugAllowsHttpToo() {
        (https + http).forEach { assertEquals(Verdict.ALLOWED, debug.check(it), it) }
    }

    @Test fun anAddressWithoutAHostOrWithUserInfoOrAnotherSchemeIsInvalidInBothVariants() {
        invalid.forEach { url -> listOf(release, debug).forEach { assertEquals(Verdict.INVALID, it.check(url), "$it $url") } }
    }

    // m-a: java.net.URI reads these as hosts, and resolvers may read them as other addresses; ServerIdentity refuses them, so does the policy.
    @Test fun aHostTheNameCheckRefusesIsInvalidInBothVariants() {
        listOf("https://010.0.0.1", "https://0177.0.0.1/api/v1", "http://0x7f000001:8080", "https://2130706433", "https://127.1", "http://[fe80::1%25eth0]:8080",
            "https://[::ffff:010.0.0.1]")
            .forEach { url -> listOf(release, debug).forEach { assertEquals(Verdict.INVALID, it.check(url), "$it $url") } }
    }

    @Test fun theDefaultIsTheReleasePolicy() {
        assertFalse(ServerUrlPolicy().allowHttp)
        assertFalse(ServerUrlPolicy().allows("http://127.0.0.1:8080"))
        assertTrue(ServerUrlPolicy().allows("https://stream.example.com"))
    }

    @Test fun requireThrowsWithoutTheUserInfoOrQueryInItsMessage() {
        assertEquals("https://stream.example.com", release.require("https://stream.example.com"))
        val refused = assertFailsWith<ServerUrlRefusedException> { release.require("http://stream.example.com/api/v1?token=QUERY-SECRET") }
        assertEquals(Verdict.CLEARTEXT, refused.verdict)
        assertFalse(refused.message.orEmpty().contains("QUERY-SECRET"), refused.message)
        val invalidOne = assertFailsWith<ServerUrlRefusedException> { debug.require("https://user:PASS-SECRET@stream.example.com") }
        assertEquals(Verdict.INVALID, invalidOne.verdict)
        assertFalse(invalidOne.message.orEmpty().contains("PASS-SECRET"), invalidOne.message)
    }
}
