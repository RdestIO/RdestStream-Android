package info.dvkr.screenstream.auth

import info.dvkr.screenstream.common.net.ServerIdentity
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.common.net.ServerUrlRefusedException
import java.net.IDN
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom

/**
 * Where the browser returns, on the application ID as scheme. A login returns to `<applicationId>:/auth/callback/<key>`, keyed on the
 * server the app logs in to ([RedirectKey]); each server's identity provider registers its own, so it refuses a login that a server
 * sends it with another server's key, and the app takes a code only on the key of its pending login. A logout returns to
 * `<applicationId>:/auth/logout`.
 */
internal class AuthRedirectUris(private val applicationId: String) {
    val logout: String = "$applicationId:/auth/logout"

    /** Throws [Ipv6ServerException] for a server given by an IPv6 literal, [ServerUrlRefusedException] for one without a usable host. */
    fun login(serverBaseUrl: String): String = "$applicationId:$CALLBACK_PATH${RedirectKey.of(serverBaseUrl)}"
}

private const val CALLBACK_PATH = "/auth/callback/"

/**
 * The last segment of a login redirect URI, computed from the address the app logs in to, never from a server's answer: the host as an
 * ASCII A-label in lower case, without one trailing dot and without the port, which certificates do not bind; an IPv4 address as four
 * decimal octets without leading zeros. The server registers the same string for its own address.
 */
internal object RedirectKey {

    fun of(serverBaseUrl: String): String {
        val host = try {
            URI(serverBaseUrl.trim()).host
        } catch (cause: URISyntaxException) {
            null
        }
        return ofHost(host ?: throw ServerUrlRefusedException(ServerUrlPolicy.Verdict.INVALID, serverBaseUrl))
    }

    /** Brackets are not allowed in a URI path: an IPv6 literal throws [Ipv6ServerException]. */
    fun ofHost(host: String): String {
        if (host.startsWith('[') || ':' in host) throw Ipv6ServerException()
        val ascii = try {
            if (host.all { it.code < 0x80 }) host else IDN.toASCII(host)
        } catch (cause: IllegalArgumentException) {
            null
        }
        return when (val identity = ascii?.let(ServerIdentity::of)) {
            is ServerIdentity.Dns -> identity.name
            is ServerIdentity.Ip -> identity.host
            null -> throw ServerUrlRefusedException(ServerUrlPolicy.Verdict.INVALID, host)
        }
    }
}

/** No login to a server given by an IPv6 literal: its key would need brackets, which a URI path cannot carry. */
internal class Ipv6ServerException : Exception("no login to a server given by an IPv6 address")

internal const val AUTH_SCOPE: String = "openid profile email offline_access"

internal fun authorizationUrl(endpoint: String, clientId: String, redirectUri: String, state: String, codeChallenge: String): String =
    withQuery(
        endpoint,
        listOf(
            "response_type" to "code", "client_id" to clientId, "redirect_uri" to redirectUri, "scope" to AUTH_SCOPE,
            "state" to state, "code_challenge" to codeChallenge, "code_challenge_method" to "S256"
        )
    )

/** Without `id_token_hint`: the server accepts an ID token as a bearer token, so none goes into a browser address. */
internal fun endSessionUrl(endpoint: String, clientId: String, postLogoutRedirectUri: String, state: String): String =
    withQuery(endpoint, listOf("client_id" to clientId, "post_logout_redirect_uri" to postLogoutRedirectUri, "state" to state))

/** As long as a PKCE verifier: 32 bytes of [random]. */
internal fun randomState(random: SecureRandom = SecureRandom()): String = Pkce.verifier(random)

internal sealed interface AuthRedirect {

    /** [redirectUri]: the scheme and path it came back on, for comparison with the pending login's. */
    data class Code(val code: String, val state: String, val redirectUri: String) : AuthRedirect {
        override fun toString(): String = "Code"
    }

    data class Denied(val error: String, val state: String?, val redirectUri: String) : AuthRedirect {
        override fun toString(): String = "Denied(error=$error)"
    }

    data object Logout : AuthRedirect

    data object NotOurs : AuthRedirect

    companion object {
        /**
         * The scheme must be that of [uris], with no authority. The logout path gives [Logout]; `/auth/callback/<one segment>` gives
         * [Code] or [Denied], which count only when their redirect URI equals the pending login's. [Code] needs a non-empty `code` and
         * `state`, [Denied] a non-empty `error` and wins over a code; a repeated or undecodable parameter or any other path makes the
         * redirect [NotOurs].
         */
        fun parse(uri: String?, uris: AuthRedirectUris): AuthRedirect {
            if (uri.isNullOrEmpty()) return NotOurs
            val parsed = try {
                URI(uri)
            } catch (cause: URISyntaxException) {
                return NotOurs
            }
            val logout = URI(uris.logout)
            if (parsed.scheme != logout.scheme || parsed.rawAuthority != null) return NotOurs
            val path = parsed.rawPath ?: return NotOurs
            val key = path.removePrefix(CALLBACK_PATH)
            return when {
                path == logout.rawPath -> Logout
                key != path && key.isNotEmpty() && '/' !in key -> fromQuery(parsed.rawQuery, "${parsed.scheme}:$path")
                else -> NotOurs
            }
        }

        private fun fromQuery(rawQuery: String?, redirectUri: String): AuthRedirect {
            val parameters = rawQuery?.let { decodeQuery(it) } ?: return NotOurs
            val error = parameters["error"]?.ifEmpty { null }
            val code = parameters["code"]?.ifEmpty { null }
            val state = parameters["state"]?.ifEmpty { null }
            return when {
                error != null -> Denied(error, state, redirectUri)
                code != null && state != null -> Code(code, state, redirectUri)
                else -> NotOurs
            }
        }

        private fun decodeQuery(rawQuery: String): Map<String, String>? {
            val parameters = HashMap<String, String>()
            rawQuery.split('&').filter { it.isNotEmpty() }.forEach { pair ->
                val name = decode(pair.substringBefore('=')) ?: return null
                val value = decode(pair.substringAfter('=', "")) ?: return null
                if (parameters.put(name, value) != null) return null
            }
            return parameters
        }

        private fun decode(value: String): String? = try {
            URLDecoder.decode(value, "UTF-8")
        } catch (cause: IllegalArgumentException) {
            null
        }
    }
}

private fun withQuery(endpoint: String, parameters: List<Pair<String, String>>): String =
    endpoint + (if ('?' in endpoint) '&' else '?') + parameters.joinToString("&") { (name, value) -> "${encode(name)}=${encode(value)}" }

// The Charset overload of URLEncoder needs API 33.
private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
