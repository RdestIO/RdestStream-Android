package info.dvkr.screenstream.viewer

import info.dvkr.screenstream.common.net.LogSafe
import info.dvkr.screenstream.common.net.ChainValidator
import info.dvkr.screenstream.common.net.PlatformChainValidator
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.identity.AppHeaders
import info.dvkr.screenstream.network.boundedBytes
import info.dvkr.screenstream.network.boundedText
import info.dvkr.screenstream.network.ServerHttpClients
import info.dvkr.screenstream.pairing.toApiV1
import info.dvkr.screenstream.viewer.views.SharedViewSummary
import info.dvkr.screenstream.viewer.views.ViewDetail
import info.dvkr.screenstream.viewer.views.ViewList
import info.dvkr.screenstream.viewer.views.ViewSharing
import info.dvkr.screenstream.viewer.views.ViewSummary
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.URLBuilder
import io.ktor.http.appendPathSegments
import io.ktor.http.content.TextContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.EOFException

@Serializable
internal data class ServerConfig(
    @SerialName("issuer") val issuer: String = "",
    @SerialName("client_id") val clientId: String = "",
    @SerialName("app_client_id") val appClientId: String = ""
)

@Serializable
internal data class TeamRef(val id: String, val name: String)

@Serializable
internal data class ViewerStream(
    val id: String,
    val name: String,
    val path: String,
    val kind: String = "device",
    val online: Boolean = false,
    @SerialName("stop_reason") val stopReason: String? = null,
    val team: TeamRef? = null
)

/** HTTP Basic credentials for the WHEP request to [whepUrl], valid until [expiresAt] (RFC 3339). */
internal class Playback(val whepUrl: String, val username: String, val password: String, val expiresAt: String) {
    override fun toString(): String = "Playback(whepUrl=${LogSafe.url(whepUrl)}, username=$username, expiresAt=$expiresAt)"
}

/** Messages and causes never carry a token or a playback password. */
internal sealed class ViewerApiError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class Unauthorized : ViewerApiError("invalid_token")
    class AccountBlocked : ViewerApiError("account_blocked")
    class NoAccess : ViewerApiError("not_team_member")
    class StreamNotFound : ViewerApiError("stream_not_found")
    class Network(cause: Throwable) : ViewerApiError("network: ${cause.javaClass.simpleName}", cause)

    /**
     * [code] is the answer's `error`; "" when it is missing or not a plain error code, and for a 2xx answer that does not parse. A 401
     * without the server's JSON `error` (a proxy, a captive portal) is `Unexpected(401, "")`, not [Unauthorized].
     */
    class Unexpected(val status: Int, val code: String) : ViewerApiError("unexpected: HTTP $status [$code]")

    companion object {
        /** The error code first, then the status. */
        fun from(status: Int, code: String): ViewerApiError = when (code) {
            "invalid_token" -> Unauthorized()
            "account_blocked" -> AccountBlocked()
            "not_team_member" -> NoAccess()
            "stream_not_found" -> StreamNotFound()
            else -> when (status) {
                401 -> Unauthorized()
                403 -> NoAccess()
                404 -> StreamNotFound()
                else -> Unexpected(status, code)
            }
        }
    }
}

/**
 * The viewer endpoints of the app's server. Redirects are not followed: the bearer token goes to [baseUrl] only. An answer longer than
 * [MAX_BODY_BYTES] is not read.
 */
internal class ViewerApi(
    private val appHeaders: AppHeaders,
    internal val serverUrlPolicy: ServerUrlPolicy = ServerUrlPolicy(),
    chainValidator: ChainValidator = PlatformChainValidator
) {

    private val json = Json { ignoreUnknownKeys = true }

    private val clients = ServerHttpClients(serverUrlPolicy, chainValidator) {
        appHeaders.install(this)
        expectSuccess = false
        followRedirects = false
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            requestTimeoutMillis = 10_000
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 10_000
        }
    }

    suspend fun config(baseUrl: String): ServerConfig =
        read(ServerConfig.serializer(), network { clients.forUrl(baseUrl.toApiV1()).prepareGet("${baseUrl.toApiV1()}/config").execute { it.answer() } })

    suspend fun streams(baseUrl: String, accessToken: String): List<ViewerStream> =
        read(StreamList.serializer(), network {
            clients.forUrl(baseUrl.toApiV1()).prepareGet("${baseUrl.toApiV1()}/streams") { header(HttpHeaders.Authorization, "Bearer $accessToken") }.execute { it.answer() }
        }).streams

    suspend fun playback(baseUrl: String, accessToken: String, streamId: String): Playback {
        val url = URLBuilder(baseUrl.toApiV1()).appendPathSegments("streams", streamId, "playback", encodeSlash = true).buildString()
        val body = read(PlaybackBody.serializer(), network {
            clients.forUrl(url).preparePost(url) { header(HttpHeaders.Authorization, "Bearer $accessToken") }.execute { it.answer() }
        })
        return Playback(body.whepUrl, body.username, body.password, body.expiresAt)
    }

    suspend fun views(baseUrl: String, accessToken: String): ViewList {
        val body = read(ViewListBody.serializer(), request(HttpMethod.Get, viewsUrl(baseUrl), accessToken), ::viewError)
        return ViewList(body.views, body.shared)
    }

    suspend fun view(baseUrl: String, accessToken: String, viewId: String): ViewDetail =
        read(ViewDetail.serializer(), request(HttpMethod.Get, viewsUrl(baseUrl, viewId), accessToken), ::viewError)

    suspend fun createView(baseUrl: String, accessToken: String, name: String, streamIds: List<String>): ViewSummary {
        val body = buildJsonObject {
            put("name", name)
            putJsonArray("stream_ids") { streamIds.forEach { add(it) } }
        }
        return read(ViewSummary.serializer(), request(HttpMethod.Post, viewsUrl(baseUrl), accessToken, body), ::viewError)
    }

    /** A null [name] or [streamIds] keeps it as it is; [streamIds] replaces the whole list, in its order, and is never empty. */
    suspend fun updateView(baseUrl: String, accessToken: String, viewId: String, name: String?, streamIds: List<String>?): ViewSummary {
        require(streamIds == null || streamIds.isNotEmpty()) { "a view keeps at least one stream" }
        val body = buildJsonObject {
            if (name != null) put("name", name)
            if (streamIds != null) putJsonArray("stream_ids") { streamIds.forEach { add(it) } }
        }
        return read(ViewSummary.serializer(), request(HttpMethod.Put, viewsUrl(baseUrl, viewId), accessToken, body), ::viewError)
    }

    suspend fun deleteView(baseUrl: String, accessToken: String, viewId: String) {
        val answer = request(HttpMethod.Delete, viewsUrl(baseUrl, viewId), accessToken)
        if (answer.status !in 200..299) throw refusal(answer, ::viewError)
    }

    /** Only the owner reads it: for anyone else the view is `view_not_found`. */
    suspend fun viewSharing(baseUrl: String, accessToken: String, viewId: String): ViewSharing {
        val shares = read(SharesBody.serializer(), request(HttpMethod.Get, viewsUrl(baseUrl, viewId, "shares"), accessToken), ::viewError)
        val link = read(PublicBody.serializer(), request(HttpMethod.Get, viewsUrl(baseUrl, viewId, "public"), accessToken), ::viewError)
        return ViewSharing(shares.teams.map { it.name }, link.published)
    }

    /**
     * A JPEG frame of the live stream, at most [MAX_BODY_BYTES]; null when the server has none (`thumbnail_unavailable`: the stream is not
     * live or the frame could not be taken). Other errors map as for [playback]. A frame without the JPEG end marker (`FF D9`) was cut
     * short: [ViewerApiError.Network].
     */
    suspend fun thumbnail(baseUrl: String, accessToken: String, streamId: String): ByteArray? {
        val url = URLBuilder(baseUrl.toApiV1()).appendPathSegments("streams", streamId, "thumbnail", encodeSlash = true).buildString()
        val (status, bytes) = network {
            clients.forUrl(url).prepareGet(url) { header(HttpHeaders.Authorization, "Bearer $accessToken") }
                .execute { it.status.value to it.boundedBytes(MAX_BODY_BYTES) }
        }
        if (status in 200..299) {
            val picture = bytes ?: throw ViewerApiError.Unexpected(status, "")
            // The engine closes a chunked body cut between two chunks as a whole one; only the picture's end shows the cut.
            if (!picture.endsLikeAJpeg()) throw ViewerApiError.Network(EOFException("the picture has no JPEG end marker"))
            return picture
        }
        val answer = Answer(status, bytes?.decodeToString())
        if (status == 404 && errorCode(answer.body) == "thumbnail_unavailable") return null
        throw refusal(answer, ViewerApiError::from)
    }

    private fun ByteArray.endsLikeAJpeg(): Boolean = size >= 2 && this[size - 2] == 0xFF.toByte() && this[size - 1] == 0xD9.toByte()

    private fun viewsUrl(baseUrl: String, vararg segments: String): String =
        URLBuilder(baseUrl.toApiV1()).appendPathSegments(listOf("views") + segments, encodeSlash = true).buildString()

    private suspend fun request(method: HttpMethod, url: String, accessToken: String, body: JsonObject? = null): Answer = network {
        clients.forUrl(url).prepareRequest(url) {
            this.method = method
            header(HttpHeaders.Authorization, "Bearer $accessToken")
            if (body != null) setBody(TextContent(json.encodeToString(JsonObject.serializer(), body), ContentType.Application.Json))
        }.execute { it.answer() }
    }

    /** The session's codes and `not_team_member` map as for the other calls; any other answer keeps its status and code. */
    private fun viewError(status: Int, code: String): ViewerApiError =
        if (code in SHARED_CODES) ViewerApiError.from(status, code) else ViewerApiError.Unexpected(status, code)

    /** [body]: null when it is longer than [MAX_BODY_BYTES]. */
    private class Answer(val status: Int, val body: String?)

    private suspend fun HttpResponse.answer(): Answer = Answer(status.value, boundedText(MAX_BODY_BYTES))

    // A decoding exception may quote the body, which can hold the playback password: it is dropped, not attached as a cause.
    private fun <T> read(serializer: KSerializer<T>, answer: Answer, errors: (Int, String) -> ViewerApiError = ViewerApiError::from): T {
        val status = answer.status
        val text = answer.body
        if (status !in 200..299) throw refusal(answer, errors)
        return try {
            json.decodeFromString(serializer, text ?: throw ViewerApiError.Unexpected(status, ""))
        } catch (cause: Exception) {
            throw ViewerApiError.Unexpected(status, "")
        }
    }

    /** For an answer outside 2xx. A 401 without the server's JSON `error` (a proxy, a captive portal) is `Unexpected(401, "")`. */
    private fun refusal(answer: Answer, errors: (Int, String) -> ViewerApiError): ViewerApiError {
        val code = errorCode(answer.body)
        return if (answer.status == 401 && code == null) ViewerApiError.Unexpected(401, "") else errors(answer.status, code.orEmpty())
    }

    /** Null when the answer has no JSON `error` string; "" when it is not a plain error code. */
    private fun errorCode(text: String?): String? {
        val error = try {
            text?.let { (json.parseToJsonElement(it) as? JsonObject)?.get("error") as? JsonPrimitive }
        } catch (cause: Exception) {
            null
        }
        return error?.takeIf { it.isString }?.content?.let { if (ERROR_CODE.matches(it)) it else "" }
    }

    private inline fun <T> network(block: () -> T): T = try {
        block()
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Exception) {
        throw ViewerApiError.Network(cause)
    }

    private companion object {
        /** Room for a list of a few thousand streams. */
        const val MAX_BODY_BYTES = 1024 * 1024

        val ERROR_CODE = Regex("[a-z_]{1,64}")

        val SHARED_CODES = setOf("invalid_token", "account_blocked", "not_team_member")
    }
}

@Serializable
private class StreamList(@SerialName("streams") val streams: List<ViewerStream>)

@Serializable
private class ViewListBody(@SerialName("views") val views: List<ViewSummary>, @SerialName("shared") val shared: List<SharedViewSummary>)

@Serializable
private class SharesBody(@SerialName("teams") val teams: List<TeamRef>)

@Serializable
private class PublicBody(@SerialName("published") val published: Boolean)

@Serializable
private class PlaybackBody(
    @SerialName("whep_url") val whepUrl: String,
    @SerialName("username") val username: String,
    @SerialName("password") val password: String,
    @SerialName("expires_at") val expiresAt: String
)
