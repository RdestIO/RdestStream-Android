package info.dvkr.screenstream.common.net

import java.io.IOException
import java.net.URI
import java.net.URISyntaxException

/**
 * The server addresses the app sends requests to: https, and plain http only with [allowHttp]. :app creates it from
 * `BuildConfig.DEBUG`, so release builds talk to servers over TLS only: Ktor's CIO engine and the RTSP client open their own sockets
 * and never consult Android's cleartext policy. The default refuses http, so a component that is not wired fails closed.
 */
public class ServerUrlPolicy(public val allowHttp: Boolean = false) {

    public enum class Verdict { ALLOWED, CLEARTEXT, INVALID }

    /**
     * [url] must be absolute, with a host that [ServerIdentity.of] accepts and without user info; https always passes, http only with
     * [allowHttp].
     */
    public fun check(url: String): Verdict {
        val uri = try {
            URI(url.trim())
        } catch (cause: URISyntaxException) {
            return Verdict.INVALID
        }
        val host = uri.host
        if (host.isNullOrEmpty() || ServerIdentity.of(host) == null || uri.rawUserInfo != null) return Verdict.INVALID
        return when (uri.scheme?.lowercase()) {
            "https" -> Verdict.ALLOWED
            "http" -> if (allowHttp) Verdict.ALLOWED else Verdict.CLEARTEXT
            else -> Verdict.INVALID
        }
    }

    public fun allows(url: String): Boolean = check(url) == Verdict.ALLOWED

    /** [url] when [check] allows it, else [ServerUrlRefusedException]. */
    public fun require(url: String): String {
        val verdict = check(url)
        if (verdict != Verdict.ALLOWED) throw ServerUrlRefusedException(verdict, url)
        return url
    }

    override fun toString(): String = "ServerUrlPolicy(allowHttp=$allowHttp)"
}

/** Thrown before any byte is sent; the message carries the address without user info or query. */
public class ServerUrlRefusedException(public val verdict: ServerUrlPolicy.Verdict, url: String) :
    IOException("server address refused ($verdict): ${LogSafe.url(url)}")
