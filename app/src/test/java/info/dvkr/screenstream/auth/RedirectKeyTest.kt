package info.dvkr.screenstream.auth

import info.dvkr.screenstream.common.net.ServerUrlRefusedException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** N1 (c): the login redirect URI is `<applicationId>:/auth/callback/<key>`, keyed on the host of the address the app logs in to. */
class RedirectKeyTest {

    private val uris = AuthRedirectUris("pl.rdest.screenstream.dev")

    @Test fun theKeyIsTheLowerCaseHostWithoutOneTrailingDotThePortOrThePath() = mapOf(
        "https://stream.example.com" to "stream.example.com",
        "https://Stream.Example.COM" to "stream.example.com",
        "https://stream.example.com." to "stream.example.com",
        "https://stream.example.com:8443/base/" to "stream.example.com",
        "http://localhost:8080" to "localhost",
        "https://XN--BCHER-KVA.example" to "xn--bcher-kva.example"
    ).forEach { (server, key) -> assertEquals("pl.rdest.screenstream.dev:/auth/callback/$key", uris.login(server), server) }

    @Test fun anIpv4AddressIsItsOwnKeyAndTheSchemeIsTheApplicationId() {
        assertEquals("pl.rdest.screenstream.dev:/auth/callback/192.0.2.10", uris.login("http://192.0.2.10:8080"))
        assertEquals("pl.rdest.screenstream:/auth/callback/127.0.0.1", AuthRedirectUris("pl.rdest.screenstream").login("https://127.0.0.1"))
    }

    // java.net.URI reads no host in an address with a Unicode name, so such an address is refused before a key is needed; a Unicode host
    // given on its own maps to its A-label.
    @Test fun aUnicodeHostIsKeyedOnItsALabel() {
        assertEquals("xn--bcher-kva.example", RedirectKey.ofHost("Bücher.Example."))
        assertEquals("xn--mnchen-3ya.de", RedirectKey.ofHost("münchen.de"))
    }

    // Brackets are not allowed in a URI path; an IPv4-mapped IPv6 literal counts as IPv6.
    @Test fun anIpv6ServerGetsNoRedirectUri() {
        listOf("https://[2001:db8::1]", "https://[::1]:8443/base", "http://[::ffff:192.0.2.7]").forEach { assertFailsWith<Ipv6ServerException>(it) { uris.login(it) } }
        listOf("2001:db8::1", "[::1]").forEach { assertFailsWith<Ipv6ServerException>(it) { RedirectKey.ofHost(it) } }
    }

    @Test fun anAddressWithoutAHostTheNameCheckAcceptsGetsNoRedirectUri() {
        listOf("https://010.0.0.1", "https://0x7f000001", "https://bücher.example", "https://", "not an address").forEach {
            assertFailsWith<ServerUrlRefusedException>(it) { uris.login(it) }
        }
        listOf("", ".", "example.com..", "a_b..c").forEach { assertFailsWith<ServerUrlRefusedException>(it) { RedirectKey.ofHost(it) } }
    }

    @Test fun theLogoutReturnIsNotKeyed() = assertEquals("pl.rdest.screenstream.dev:/auth/logout", uris.logout)
}
