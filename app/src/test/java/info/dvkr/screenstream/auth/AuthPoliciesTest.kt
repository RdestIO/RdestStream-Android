package info.dvkr.screenstream.auth

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.pairing.PairingSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthPoliciesTest {

    private val endpoints = OidcEndpoints("https://auth.example.com", "https://auth.example.com/a", "https://auth.example.com/t")
    private fun session(expiresAt: Long, lifetime: Long = 3_600_000) =
        Session("https://stream.example.com", "app", endpoints, "ACCESS-1", expiresAt, lifetime, "R1", null)

    @Test fun aFreshTokenIsUsedAndOneInItsLastMinuteIsRefreshed() {
        assertFalse(RefreshPolicy.mustRefresh(session(expiresAt = 1_000_000 + 3_600_000), 1_000_000))
        assertTrue(RefreshPolicy.mustRefresh(session(expiresAt = 1_000_000 + 60_000), 1_000_000)); assertTrue(RefreshPolicy.mustRefresh(session(expiresAt = 999_000), 1_000_000))
    }

    // Shorter than twice the minute of slack, a token is refreshed from the middle of its life on.
    @Test fun aShortTokenIsUsedForTheFirstHalfOfItsLife() = listOf(30_000L, 60_000L, 119_000L).forEach { lifetime ->
        val issuedAt = 1_000_000L
        val token = session(expiresAt = issuedAt + lifetime, lifetime = lifetime)
        assertFalse(RefreshPolicy.mustRefresh(token, issuedAt), "$lifetime")
        assertFalse(RefreshPolicy.mustRefresh(token, issuedAt + lifetime / 2 - 1), "$lifetime")
        assertTrue(RefreshPolicy.mustRefresh(token, issuedAt + lifetime / 2), "$lifetime")
    }

    @Test fun anExpiryFurtherAheadThanItsLifetimeCountsAsExpired() =
        assertTrue(RefreshPolicy.mustRefresh(session(expiresAt = 1_000_000 + 3_600_000 + 61_000, lifetime = 3_600_000), 1_000_000))

    @Test fun onlyARejectedGrantEndsTheSession() {
        listOf(OidcError.Rejected("invalid_grant"), OidcError.Rejected("invalid_request")).forEach { assertTrue(RefreshPolicy.endsTheSession(it), it.message) }
        listOf(OidcError.Rejected(""), OidcError.Rejected("invalid_client"), OidcError.Unavailable(null, 503), OidcError.Protocol("token endpoint answered HTTP 404"))
            .forEach { assertFalse(RefreshPolicy.endsTheSession(it), it.message) }
    }

    @Test fun theSameServerWrittenDifferentlyIsTheSame() = listOf("stream.example.com", "https://stream.example.com/", "HTTPS://Stream.Example.COM:443", " https://stream.example.com// ")
        .forEach { assertTrue(ServerAddress.same("https://stream.example.com", it), it) }

    @Test fun anotherSchemeHostOrPortIsAnotherServer() = listOf("http://stream.example.com", "https://dev.example.com", "https://stream.example.com:8443")
        .forEach { assertFalse(ServerAddress.same("https://stream.example.com", it), it) }

    @Test fun theDefaultPortOfPlainHttpIsDroppedAndAnotherIsKept() {
        assertEquals("http://192.0.2.14", ServerAddress.normalize("HTTP://192.0.2.14:80/")); assertEquals("http://127.0.0.1:8080", ServerAddress.normalize("http://127.0.0.1:8080"))
    }

    @Test fun anAddressWithUserInfoIsNotTheSameServer() = assertFalse(ServerAddress.same("https://stream.example.com", "https://evil@stream.example.com"))

    @Test fun aReleaseBuildLogsInOverHttpsOnly() {
        val release = ServerUrlPolicy()
        listOf("https://stream.example.com", "stream.example.com", "HTTPS://Stream.Example.COM:8443/").forEach { assertTrue(ServerAddress.isSecure(it, release), it) }
        listOf("http://127.0.0.1:8080", "http://[::1]:8080", "http://192.0.2.14:8080", "http://stream.example.com", "ftp://stream.example.com", "https://user@stream.example.com")
            .forEach { assertFalse(ServerAddress.isSecure(it, release), it) }
    }

    // m2: the login follows the pairing's rule, so a debug build logs in over plain http wherever it pairs.
    @Test fun aDebugBuildLogsInOverPlainHttpWhereverItPairs() {
        val debug = ServerUrlPolicy(allowHttp = true)
        listOf("http://192.0.2.14:8080", "http://stream.example.com", "http://localhost:8080", "https://stream.example.com").forEach {
            assertTrue(ServerAddress.isSecure(it, debug), it)
            assertTrue(debug.allows(ServerAddress.normalize(it)), it)
        }
        listOf("ftp://stream.example.com", "http://user@stream.example.com").forEach { assertFalse(ServerAddress.isSecure(it, debug), it) }
    }

    @Test fun theHostIsShownWithoutScheme() = assertEquals("stream.example.com", ServerAddress.host("https://stream.example.com/"))

    @Test fun beforeThePairingIsLoadedThereIsNoLoginServer() =
        assertNull(LoginServer.of(false, PairingSettings.Data(serverBaseUrl = "https://dev.example", deviceToken = "t")))

    @Test fun aPairedAppLogsInWhereItIsPaired() =
        assertEquals("https://dev.example", LoginServer.of(true, PairingSettings.Data(serverBaseUrl = "https://dev.example", deviceToken = "t")))

    // No server is built in: an unpaired app has none to log in to, whatever the pairing screen last tried.
    @Test fun anUnpairedAppHasNoLoginServerWhateverWasTypedLast() =
        assertNull(LoginServer.of(true, PairingSettings.Data(serverBaseUrl = "https://typo.example", deviceToken = "")))

    @Test fun anEnteredLoginServerWinsOverThePairedOne() {
        val paired = PairingSettings.Data(serverBaseUrl = "https://dev.example", deviceToken = "t")
        assertEquals("https://view.example.org", LoginServer.of("https://view.example.org", true, paired))
        assertEquals("https://dev.example", LoginServer.of(null, true, paired))
        assertEquals("https://view.example.org", LoginServer.of("https://view.example.org", true, PairingSettings.Data()))
        assertNull(LoginServer.of(null, true, PairingSettings.Data()))
    }

    // Normalized like the pairing address; whether it may be used is decided by isSecure: https without user info, as ServerUrlPolicy.
    @Test fun anEnteredAddressIsNormalizedLikeThePairingAddress() {
        assertEquals("https://view.example.org", LoginServer.entered(" view.example.org "))
        assertEquals("https://view.example.org:8443", LoginServer.entered("HTTPS://View.Example.org:8443/"))
        assertEquals("https://view.example.org", LoginServer.entered("https://view.example.org:443"))
        assertNull(LoginServer.entered("   "))
        listOf("http://192.0.2.14:8080", "ftp://view.example.org", "https://user@view.example.org", "https://user:pw@view.example.org/").forEach { input ->
            assertFalse(ServerAddress.isSecure(LoginServer.entered(input)!!, ServerUrlPolicy()), input)
        }
        assertTrue(ServerAddress.isSecure(LoginServer.entered("view.example.org")!!, ServerUrlPolicy()))
    }
}
