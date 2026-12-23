package info.dvkr.screenstream.auth

import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.pairing.pairedServer
import java.net.URI
import java.net.URISyntaxException

internal object RefreshPolicy {
    const val SKEW_MS: Long = 60_000L

    /**
     * True in the token's last [SKEW_MS], or its second half when it lives less than twice that; after it; and when its expiry is
     * further ahead than its lifetime (the clock went back).
     */
    fun mustRefresh(session: Session, nowMs: Long): Boolean {
        val skewMs = minOf(SKEW_MS, session.accessLifetimeMs / 2)
        val leftMs = session.accessExpiresAtMs - nowMs
        return leftMs <= skewMs || leftMs > session.accessLifetimeMs + skewMs
    }

    /**
     * True only for a refresh the token endpoint answered with the JSON `error` `invalid_grant` or `invalid_request` (how Zitadel
     * answers a spent or revoked refresh token). Any other failure keeps the session.
     */
    fun endsTheSession(failure: OidcError): Boolean = failure is OidcError.Rejected && failure.code in REJECTED_GRANT

    /** The token endpoint's `expires_in`, kept between 30 s and 24 h, in milliseconds. */
    fun lifetimeMs(expiresInSec: Long): Long = expiresInSec.coerceIn(MIN_LIFETIME_SEC, MAX_LIFETIME_SEC) * 1000

    private val REJECTED_GRANT = setOf("invalid_grant", "invalid_request")
    private const val MIN_LIFETIME_SEC = 30L
    private const val MAX_LIFETIME_SEC = 24 * 60 * 60L
}

internal object ServerAddress {

    /**
     * Trimmed, `https://` when there is no scheme, scheme and host in lower case, without the default port (443, 80) and trailing `/`.
     * An address with user info, a query or a fragment is only trimmed and given a scheme.
     */
    fun normalize(url: String): String {
        val trimmed = url.trim().trimEnd('/')
        val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
        val uri = try {
            URI(withScheme)
        } catch (cause: URISyntaxException) {
            return withScheme
        }
        val scheme = uri.scheme?.lowercase() ?: return withScheme
        val host = uri.host?.lowercase() ?: return withScheme
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return withScheme
        val port = when (uri.port) {
            -1 -> ""
            DEFAULT_PORTS[scheme] -> ""
            else -> ":${uri.port}"
        }
        return "$scheme://$host$port${uri.rawPath.orEmpty()}"
    }

    fun same(a: String, b: String): Boolean = normalize(a) == normalize(b)

    /** Whether the app may log in at [url] ([normalize]d): the rule of every server client, [ServerUrlPolicy]. */
    fun isSecure(url: String, policy: ServerUrlPolicy): Boolean = policy.allows(normalize(url))

    /** [normalize] without the scheme. */
    fun host(url: String): String = normalize(url).substringAfter("://")

    private val DEFAULT_PORTS = mapOf("https" to 443, "http" to 80)
}

/**
 * The server the app logs in to, for viewing only: the address the user entered on the login card, else the paired server. The pairing,
 * the device endpoints, uploads, updates and the app's identification headers stay with the paired server whatever this is.
 */
internal object LoginServer {

    /** The paired server; null until the pairing is loaded and while the app is not paired (no server is built in). */
    fun of(loaded: Boolean, pairing: PairingSettings.Data): String? = if (loaded) pairing.pairedServer() else null

    /** [entered] when there is one, else the paired server ([of]). */
    fun of(entered: String?, loaded: Boolean, pairing: PairingSettings.Data): String? = entered ?: of(loaded, pairing)

    /** [input] normalized like the pairing address (a bare host gets https); null when blank. Whether it may be used: [ServerAddress.isSecure]. */
    fun entered(input: String): String? = input.trim().ifEmpty { null }?.let(ServerAddress::normalize)
}
