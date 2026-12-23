package info.dvkr.screenstream.auth

import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.net.ChainValidator
import info.dvkr.screenstream.common.net.PlatformChainValidator
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.network.ServerHttpClients
import info.dvkr.screenstream.network.boundedText
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.cio.CIOEngineConfig
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.forms.prepareForm
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.http.parameters
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.net.URISyntaxException

@Serializable
internal data class OidcEndpoints(
    val issuer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val endSessionEndpoint: String? = null,
    val revocationEndpoint: String? = null,
    val userinfoEndpoint: String? = null
)

internal class TokenSet(val accessToken: String, val expiresInSec: Long, val refreshToken: String?, val idToken: String?) {
    override fun toString(): String =
        "TokenSet(expiresInSec=$expiresInSec, hasRefreshToken=${refreshToken != null}, hasIdToken=${idToken != null})"
}

/** Messages and causes never carry a token, a code or a verifier. */
internal sealed class OidcError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** 400 or 401 from the token endpoint; [code] is its `error`, or "" when missing or not a plain error code. */
    class Rejected(val code: String) : OidcError("rejected: $code")

    /** Network failure, 429 or 5xx. */
    class Unavailable(cause: Throwable?, status: Int? = null) : OidcError(if (status == null) "unavailable" else "unavailable: HTTP $status", cause)

    class Protocol(message: String) : OidcError(message)
}

/**
 * Discovery, the token and userinfo endpoints of the identity provider. Every request goes to the issuer's origin, which [policy] must
 * allow (https; plain http only in a debug build). No address may carry user info or a fragment. An answer longer than [MAX_BODY_BYTES]
 * is not read.
 */
internal class OidcClient(
    internal val policy: ServerUrlPolicy = ServerUrlPolicy(),
    chainValidator: ChainValidator = PlatformChainValidator,
    configure: HttpClientConfig<CIOEngineConfig>.() -> Unit = {}
) {

    private val clients = ServerHttpClients(policy, chainValidator) {
        expectSuccess = false
        followRedirects = false
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        install(HttpTimeout) {
            requestTimeoutMillis = 10_000
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 10_000
        }
        configure()
    }

    private val json = Json { ignoreUnknownKeys = true }

    suspend fun discover(issuer: String): OidcEndpoints {
        val requested = issuer.trimEnd('/')
        if (origin(requested) == null) throw OidcError.Protocol("issuer $requested is not an allowed address")
        val answer = network { clients.forUrl(requested).prepareGet("$requested/.well-known/openid-configuration") { expectSuccess = false }.execute { it.answer() } }
        answer.requireSuccess("discovery")
        val document = decode(DiscoveryDocument.serializer(), answer.body) ?: throw OidcError.Protocol("unreadable discovery document")
        if (document.issuer.trimEnd('/') != requested) throw OidcError.Protocol("discovery names issuer ${document.issuer}, not $requested")
        return OidcEndpoints(
            issuer = document.issuer,
            authorizationEndpoint = document.authorizationEndpoint,
            tokenEndpoint = document.tokenEndpoint,
            endSessionEndpoint = document.endSessionEndpoint?.ifBlank { null },
            revocationEndpoint = document.revocationEndpoint?.ifBlank { null },
            userinfoEndpoint = document.userinfoEndpoint?.ifBlank { null }
        ).also { it.requireOnIssuerOrigin() }
    }

    suspend fun exchangeCode(endpoints: OidcEndpoints, clientId: String, code: String, codeVerifier: String, redirectUri: String): TokenSet =
        requestTokens(endpoints, parameters {
            append("grant_type", "authorization_code")
            append("code", code)
            append("redirect_uri", redirectUri)
            append("client_id", clientId)
            append("code_verifier", codeVerifier)
        })

    suspend fun refresh(endpoints: OidcEndpoints, clientId: String, refreshToken: String): TokenSet =
        requestTokens(endpoints, parameters {
            append("grant_type", "refresh_token")
            append("refresh_token", refreshToken)
            append("client_id", clientId)
        })

    /** RFC 7009. Failures are logged without details and swallowed; only cancellation propagates. */
    suspend fun revoke(endpoints: OidcEndpoints, clientId: String, refreshToken: String) {
        val endpoint = endpoints.revocationEndpoint ?: return
        try {
            endpoints.requireOnIssuerOrigin()
            val status = clients.forUrl(endpoint).prepareForm(endpoint, parameters {
                append("token", refreshToken)
                append("token_type_hint", "refresh_token")
                append("client_id", clientId)
            }) { expectSuccess = false }.execute { it.status.value }
            if (status !in 200..299) XLog.w(getLog("revoke", "Not revoked: HTTP $status"))
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            XLog.w(getLog("revoke", "Not revoked: ${cause.javaClass.simpleName}"))
        }
    }

    /**
     * [IdTokenClaims.displayName] of the userinfo answer, asked with [accessToken]. Null without a userinfo endpoint, a name or an answer;
     * failures are logged without details. Only cancellation propagates.
     */
    suspend fun userName(endpoints: OidcEndpoints, accessToken: String): String? {
        val endpoint = endpoints.userinfoEndpoint ?: return null
        return try {
            endpoints.requireOnIssuerOrigin()
            val answer = clients.forUrl(endpoint).prepareGet(endpoint) {
                expectSuccess = false
                header(HttpHeaders.Authorization, "Bearer $accessToken")
            }.execute { it.answer() }
            if (answer.status in 200..299) {
                answer.body?.let { (json.parseToJsonElement(it) as? JsonObject)?.let(IdTokenClaims::displayName) }
            } else {
                XLog.w(getLog("userName", "No user info: HTTP ${answer.status}"))
                null
            }
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            XLog.w(getLog("userName", "No user info: ${cause.javaClass.simpleName}"))
            null
        }
    }

    private suspend fun requestTokens(endpoints: OidcEndpoints, form: Parameters): TokenSet {
        endpoints.requireOnIssuerOrigin()
        val answer = network { clients.forUrl(endpoints.tokenEndpoint).prepareForm(endpoints.tokenEndpoint, form) { expectSuccess = false }.execute { it.answer() } }
        if (answer.status == 400 || answer.status == 401) throw OidcError.Rejected(errorCode(answer.body))
        answer.requireSuccess("token endpoint")
        val tokens = decode(TokenResponse.serializer(), answer.body) ?: throw OidcError.Protocol("unreadable token response")
        if (tokens.accessToken.isBlank()) throw OidcError.Protocol("token response without access_token")
        if (tokens.expiresIn <= 0) throw OidcError.Protocol("token response without a positive expires_in")
        return TokenSet(tokens.accessToken, tokens.expiresIn, tokens.refreshToken?.ifBlank { null }, tokens.idToken?.ifBlank { null })
    }

    /** [body]: null when it is longer than [MAX_BODY_BYTES]. */
    private class Answer(val status: Int, val body: String?)

    private suspend fun HttpResponse.answer(): Answer = Answer(status.value, boundedText(MAX_BODY_BYTES))

    private fun Answer.requireSuccess(what: String) {
        if (status in 200..299) return
        if (status == 429 || status >= 500) throw OidcError.Unavailable(null, status)
        throw OidcError.Protocol("$what answered HTTP $status")
    }

    // A decoding exception may quote the body, which can hold tokens: it is dropped, not attached as a cause.
    private fun <T> decode(serializer: KSerializer<T>, text: String?): T? = try {
        text?.let { json.decodeFromString(serializer, it) }
    } catch (cause: Exception) {
        null
    }

    private fun errorCode(text: String?): String {
        val error = try {
            text?.let { (json.parseToJsonElement(it) as? JsonObject)?.get("error") as? JsonPrimitive }
        } catch (cause: Exception) {
            null
        }
        return error?.takeIf { it.isString }?.content?.takeIf { ERROR_CODE.matches(it) } ?: ""
    }

    private fun OidcEndpoints.requireOnIssuerOrigin() {
        val origin = origin(issuer) ?: throw OidcError.Protocol("issuer $issuer is not an allowed address")
        listOfNotNull(authorizationEndpoint, tokenEndpoint, endSessionEndpoint, revocationEndpoint, userinfoEndpoint).forEach { endpoint ->
            if (origin(endpoint) != origin) throw OidcError.Protocol("endpoint $endpoint is not on the origin of $issuer")
        }
    }

    private data class Origin(val scheme: String, val host: String, val port: Int)

    /** Null unless [policy] allows [url] and it has no fragment. */
    private fun origin(url: String): Origin? {
        if (!policy.allows(url)) return null
        val uri = try {
            URI(url.trim())
        } catch (cause: URISyntaxException) {
            return null
        }
        if (uri.rawFragment != null) return null
        val scheme = uri.scheme.lowercase()
        return Origin(scheme, uri.host.lowercase(), if (uri.port != -1) uri.port else if (scheme == "https") 443 else 80)
    }

    private inline fun <T> network(block: () -> T): T = try {
        block()
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Exception) {
        throw OidcError.Unavailable(cause)
    }

    companion object {
        /** Far above a discovery document, a token answer or a userinfo answer. */
        const val MAX_BODY_BYTES: Int = 64 * 1024

        private val ERROR_CODE = Regex("[a-z_]{1,64}")
    }
}

@Serializable
private class DiscoveryDocument(
    @SerialName("issuer") val issuer: String = "",
    @SerialName("authorization_endpoint") val authorizationEndpoint: String = "",
    @SerialName("token_endpoint") val tokenEndpoint: String = "",
    @SerialName("end_session_endpoint") val endSessionEndpoint: String? = null,
    @SerialName("revocation_endpoint") val revocationEndpoint: String? = null,
    @SerialName("userinfo_endpoint") val userinfoEndpoint: String? = null
)

@Serializable
private class TokenResponse(
    @SerialName("access_token") val accessToken: String = "",
    @SerialName("expires_in") val expiresIn: Long = 0,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("id_token") val idToken: String? = null
)
