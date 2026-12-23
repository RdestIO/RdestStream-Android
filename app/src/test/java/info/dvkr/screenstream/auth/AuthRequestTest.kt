package info.dvkr.screenstream.auth

import java.net.URI
import java.net.URLDecoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AuthRequestTest {

    private val uris = AuthRedirectUris("pl.rdest.screenstream.dev")
    private val callback = "pl.rdest.screenstream.dev:/auth/callback/stream.example.com"
    private fun query(url: String) = URI(url).rawQuery.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
    private fun parse(uri: String?) = AuthRedirect.parse(uri, uris)

    @Test fun theAuthorizationUrlCarriesPkceAndTheScopes() {
        val url = authorizationUrl("https://auth.example.com/oauth/v2/authorize", "123@ss", uris.login("https://stream.example.com"), "st4te", "ch4l")
        assertTrue(url.startsWith("https://auth.example.com/oauth/v2/authorize?"))
        assertEquals(mapOf("response_type" to "code", "client_id" to "123@ss", "redirect_uri" to callback,
            "scope" to "openid profile email offline_access", "state" to "st4te", "code_challenge" to "ch4l", "code_challenge_method" to "S256"), query(url))
    }

    @Test fun aSpaceIsEncodedAsPercent20AndAnEndpointQueryIsKept() {
        val url = authorizationUrl("https://auth.example/authorize?tenant=x", "app", callback, "a b+c", "ch")
        assertTrue(url.startsWith("https://auth.example/authorize?tenant=x&"), url)
        assertTrue("&state=a%20b%2Bc&" in url, url)
    }

    @Test fun aCodeRedirectIsParsedWithTheRedirectUriItCameBackOn() =
        assertEquals(AuthRedirect.Code("c%d", "st4te", callback), parse("$callback?code=c%25d&state=st4te"))

    @Test fun aDeniedLoginIsParsed() =
        assertEquals(AuthRedirect.Denied("access_denied", "st4te", callback), parse("$callback?error=access_denied&state=st4te"))

    @Test fun aDeniedLoginWinsOverACodeAndMayLackTheState() {
        assertEquals(AuthRedirect.Denied("access_denied", "s", callback), parse("$callback?code=a&error=access_denied&state=s"))
        assertEquals(AuthRedirect.Denied("server_error", null, callback), parse("$callback?error=server_error"))
    }

    // Any one segment is parsed as it came; the session compares the whole redirect URI with its pending login's.
    @Test fun theRedirectUriIsTheSchemeAndRawPathAsReturned() = listOf("Other.Example", "127%2E0.0.1", "localhost.").forEach {
        assertEquals("pl.rdest.screenstream.dev:/auth/callback/$it", assertIs<AuthRedirect.Code>(parse("pl.rdest.screenstream.dev:/auth/callback/$it?code=a&state=b")).redirectUri)
    }

    @Test fun theLogoutReturnIsRecognised() = assertEquals(AuthRedirect.Logout, parse("pl.rdest.screenstream.dev:/auth/logout?state=x"))

    @Test fun anythingElseIsNotOurs() = listOf(
        null, "", "pl.rdest.screenstream:/auth/callback/stream.example.com?code=a&state=b", "https://evil.example/auth/callback/stream.example.com?code=a&state=b",
        "pl.rdest.screenstream.dev:/other?code=a&state=b", "$callback?code=a", "$callback?state=b", "pl.rdest.screenstream.dev:/auth?code=a&state=b",
        "pl.rdest.screenstream.dev:/auth/callback?code=a&state=b", "pl.rdest.screenstream.dev:/auth/callback/?code=a&state=b", "$callback/?code=a&state=b",
        "$callback/x?code=a&state=b", "pl.rdest.screenstream.dev:/x/auth/callback/stream.example.com?code=a&state=b"
    ).forEach { assertEquals(AuthRedirect.NotOurs, parse(it), "$it") }

    @Test fun aRedirectWithoutAUsableStateOrCodeIsNotOurs() = listOf(
        "$callback?code=a&state=", "$callback?code=&state=b", "$callback?error=&state=b", "$callback?code=a&state=b&state=c", "$callback?code=a&code=b&state=c",
        "$callback?code=%zz&state=b", callback, "pl.rdest.screenstream.dev://evil.example/auth/callback/stream.example.com?code=a&state=b",
        "pl.rdest.screenstream.dev:auth/callback/stream.example.com?code=a&state=b", "$callback?code=a b&state=c"
    ).forEach { assertEquals(AuthRedirect.NotOurs, parse(it), it) }

    @Test fun theEndSessionUrlReturnsToTheAppAndCarriesNoIdToken() {
        val q = query(endSessionUrl("https://auth.example.com/oidc/v1/end_session", "123@ss", uris.logout, "STATE-1"))
        assertEquals(mapOf("client_id" to "123@ss", "post_logout_redirect_uri" to "pl.rdest.screenstream.dev:/auth/logout", "state" to "STATE-1"), q)
    }

    @Test fun aRedirectPrintsNeitherTheCodeNorTheState() {
        val printed = AuthRedirect.Code("CODE-1", "STATE-1", callback).toString() + AuthRedirect.Denied("access_denied", "STATE-1", callback)
        assertFalse("CODE-1" in printed, printed); assertFalse("STATE-1" in printed, printed)
    }
}
