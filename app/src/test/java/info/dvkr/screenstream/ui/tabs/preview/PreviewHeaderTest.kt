package info.dvkr.screenstream.ui.tabs.preview

import info.dvkr.screenstream.auth.AuthMessage
import info.dvkr.screenstream.auth.AuthState
import info.dvkr.screenstream.auth.InsecureServerException
import info.dvkr.screenstream.auth.Ipv6ServerException
import info.dvkr.screenstream.auth.OidcError
import info.dvkr.screenstream.viewer.ServerConfig
import info.dvkr.screenstream.viewer.ViewerApiError
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PreviewHeaderTest {

    @Test fun nothingIsShownBeforeTheSessionAndThePairingAreKnown() {
        assertEquals(PreviewHeader.Loading, PreviewHeader.of(AuthState.Loading, "https://stream.example.com", ServerSupport.SUPPORTED))
        assertEquals(PreviewHeader.Loading, PreviewHeader.of(AuthState.LoggedOut(null), null, ServerSupport.SUPPORTED))
        assertEquals(PreviewHeader.Loading, PreviewHeader.of(AuthState.LoggedOut(null), "https://stream.example.com", ServerSupport.UNKNOWN))
    }

    // Pairing is not needed to view streams: the card asks for a server address.
    @Test fun aLoggedOutUnpairedAppIsAskedForAServer() {
        assertEquals(PreviewHeader.Login(null, null), PreviewHeader.of(AuthState.LoggedOut(null), null, ServerSupport.UNKNOWN, unpaired = true))
        assertEquals(
            PreviewHeader.Login(null, AuthMessage.SESSION_EXPIRED),
            PreviewHeader.of(AuthState.LoggedOut(AuthMessage.SESSION_EXPIRED), null, ServerSupport.UNKNOWN, unpaired = true)
        )
    }

    // A session kept from an earlier pairing stays usable after unpairing.
    @Test fun aLoggedInUnpairedAppStaysLoggedIn() =
        assertEquals(PreviewHeader.LoggedIn("jan", "stream.example.com"), PreviewHeader.of(AuthState.LoggedIn("https://stream.example.com", "jan"), null, ServerSupport.UNKNOWN, unpaired = true))

    @Test fun aLoggedOutUserSeesTheServerAndWhyTheyWereLoggedOut() =
        assertEquals(PreviewHeader.Login("stream.example.com", AuthMessage.SESSION_EXPIRED), PreviewHeader.of(AuthState.LoggedOut(AuthMessage.SESSION_EXPIRED), "https://stream.example.com/", ServerSupport.SUPPORTED))

    @Test fun aServerWithoutAppLoginOrOutOfReachSaysSo() {
        assertEquals(PreviewHeader.NotSupported("stream.example.com"), PreviewHeader.of(AuthState.LoggedOut(null), "https://stream.example.com", ServerSupport.NOT_SUPPORTED))
        assertEquals(PreviewHeader.Unreachable("stream.example.com"), PreviewHeader.of(AuthState.LoggedOut(null), "https://stream.example.com", ServerSupport.UNREACHABLE))
    }

    // The session has no e-mail of its own: its name already falls back to the e-mail claim. Without a name the header says "Signed in".
    @Test fun aLoggedInUserIsNamedOrJustSignedIn() {
        assertEquals(PreviewHeader.LoggedIn("jan", "stream.example.com"), PreviewHeader.of(AuthState.LoggedIn("https://stream.example.com", "jan"), null, ServerSupport.UNKNOWN))
        assertEquals(PreviewHeader.LoggedIn(null, "stream.example.com"), PreviewHeader.of(AuthState.LoggedIn("https://stream.example.com", null), null, ServerSupport.UNKNOWN))
        assertEquals(PreviewHeader.LoggedIn(null, "stream.example.com"), PreviewHeader.of(AuthState.LoggedIn("https://stream.example.com", " "), "https://stream.example.com", ServerSupport.SUPPORTED))
    }

    // The header names the session's server, which need not be the paired one or the one the card offers now.
    @Test fun theHeaderNamesTheServerOfTheSession() {
        assertEquals(
            PreviewHeader.LoggedIn("jan", "view.example.org:8443"),
            PreviewHeader.of(AuthState.LoggedIn("https://view.example.org:8443/", "jan"), "https://stream.example.com", ServerSupport.SUPPORTED)
        )
    }

    @Test fun aLoginBeingCompletedIsShownWhateverTheServer() =
        assertEquals(PreviewHeader.CompletingLogin, PreviewHeader.of(AuthState.CompletingLogin, null, ServerSupport.UNKNOWN))

    @Test fun aServerWithoutHttpsSaysThatLoginNeedsHttps() {
        assertEquals(ServerSupport.NEEDS_HTTPS, ServerSupport.of(InsecureServerException()))
        assertEquals(
            PreviewHeader.NeedsHttps("192.0.2.14:8080"),
            PreviewHeader.of(AuthState.LoggedOut(null), "http://192.0.2.14:8080", ServerSupport.NEEDS_HTTPS)
        )
    }

    // N1: the login redirect URI is keyed on the server's host, and an IPv6 literal cannot be part of it.
    @Test fun anIpv6ServerSaysThatLoginNeedsANameOrAnIpv4Address() {
        assertEquals(ServerSupport.IPV6_ADDRESS, ServerSupport.of(Ipv6ServerException()))
        assertEquals(
            PreviewHeader.Ipv6Address("[2001:db8::1]:8443"),
            PreviewHeader.of(AuthState.LoggedOut(null), "https://[2001:db8::1]:8443", ServerSupport.IPV6_ADDRESS)
        )
    }

    @Test fun theConfigSaysWhetherTheServerOffersAppLogin() {
        assertEquals(ServerSupport.SUPPORTED, ServerSupport.of(ServerConfig("https://auth.example.com", "web", "app")))
        assertEquals(ServerSupport.NOT_SUPPORTED, ServerSupport.of(ServerConfig("https://auth.example.com", "web", "")))
        assertEquals(ServerSupport.NOT_SUPPORTED, ServerSupport.of(ViewerApiError.StreamNotFound()))
        listOf(ViewerApiError.Network(IOException()), ViewerApiError.Unexpected(502, ""), ViewerApiError.Unexpected(200, ""), ViewerApiError.Unexpected(429, ""))
            .forEach { assertEquals(ServerSupport.UNREACHABLE, ServerSupport.of(it), "$it") }
        assertNull(ServerSupport.of(OidcError.Unavailable(null)))
    }
}
