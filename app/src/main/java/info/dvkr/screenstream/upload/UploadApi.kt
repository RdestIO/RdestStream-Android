package info.dvkr.screenstream.upload

import info.dvkr.screenstream.common.net.ChainValidator
import info.dvkr.screenstream.common.net.PlatformChainValidator
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.identity.AppHeaders
import info.dvkr.screenstream.network.ServerHttpClients
import info.dvkr.screenstream.pairing.toApiV1
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.onUpload
import io.ktor.client.plugins.timeout
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal data class UploadCreated(val id: String, val complete: Boolean, val receivedBytes: Long, val chunkMaxBytes: Long)

internal data class UploadEntry(val id: String, val complete: Boolean, val receivedBytes: Long, val sizeBytes: Long)

/** The device upload endpoints. Throws [UploadApiError] only (and [CancellationException]). */
internal interface UploadService {
    suspend fun create(clientId: String, fileName: String, sizeBytes: Long, start: String, durationMs: Long): UploadCreated
    suspend fun status(uploadId: String): UploadEntry

    /** Sends [bytes] at [offset]; [onSent] gets the bytes of this chunk written so far. Returns the server's `received_bytes`. */
    suspend fun putChunk(uploadId: String, offset: Long, bytes: ByteArray, onSent: (Long) -> Unit): Long
    suspend fun complete(uploadId: String, sha256: String)
    suspend fun delete(uploadId: String)
}

@Serializable
internal data class CreateUploadRequest(
    @SerialName("client_id") val clientId: String,
    @SerialName("filename") val filename: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    @SerialName("start") val start: String,
    @SerialName("duration_ms") val durationMs: Long
)

@Serializable
internal data class CreateUploadResponse(
    @SerialName("id") val id: String,
    @SerialName("status") val status: String,
    @SerialName("received_bytes") val receivedBytes: Long,
    @SerialName("chunk_max_bytes") val chunkMaxBytes: Long
)

@Serializable
internal data class UploadStatusResponse(
    @SerialName("id") val id: String,
    @SerialName("status") val status: String,
    @SerialName("received_bytes") val receivedBytes: Long,
    @SerialName("size_bytes") val sizeBytes: Long
)

@Serializable
internal data class ChunkResponse(
    @SerialName("received_bytes") val receivedBytes: Long
)

@Serializable
internal data class CompleteUploadRequest(
    @SerialName("sha256") val sha256: String
)

@Serializable
internal data class UploadErrorBody(
    @SerialName("error") val error: String = "",
    @SerialName("message") val message: String = "",
    @SerialName("received_bytes") val receivedBytes: Long? = null
)

internal class UploadApi(
    private val appHeaders: AppHeaders,
    internal val serverUrlPolicy: ServerUrlPolicy = ServerUrlPolicy(),
    private val chainValidator: ChainValidator = PlatformChainValidator
) {

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val SOCKET_TIMEOUT_MS = 60_000L
        const val REQUEST_TIMEOUT_MS = 30L * 60L * 1000L

        // The server hashes the whole file synchronously inside `complete`; the contract asks for >= 120 s.
        const val COMPLETE_TIMEOUT_MS = 180_000L

        // A DELETE waits for the upload's lock, which an abandoned chunk holds for up to 60 s after its last byte.
        const val DELETE_TIMEOUT_MS = 90_000L
    }

    private val json = Json { ignoreUnknownKeys = true }

    // A client is created on the first upload: a process that never uploads does not pay for a CIO engine.
    private val clients = ServerHttpClients(serverUrlPolicy, chainValidator) {
        appHeaders.install(this)
        expectSuccess = false
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            connectTimeoutMillis = CONNECT_TIMEOUT_MS
            socketTimeoutMillis = SOCKET_TIMEOUT_MS
            requestTimeoutMillis = REQUEST_TIMEOUT_MS
        }
    }

    fun service(baseUrl: String, token: String): UploadService = Service("${baseUrl.toApiV1()}/devices/me/uploads", token)

    private inner class Service(private val uploadsUrl: String, private val token: String) : UploadService {

        private val client: HttpClient
            get() = clients.forUrl(uploadsUrl)

        override suspend fun create(clientId: String, fileName: String, sizeBytes: Long, start: String, durationMs: Long): UploadCreated {
            val response = send(creating = true) {
                client.post(uploadsUrl) {
                    auth()
                    contentType(ContentType.Application.Json)
                    setBody(CreateUploadRequest(clientId, fileName, sizeBytes, start, durationMs))
                }
            }
            val body = response.decode<CreateUploadResponse>()
            return UploadCreated(body.id, body.status == "complete", body.receivedBytes, body.chunkMaxBytes)
        }

        override suspend fun status(uploadId: String): UploadEntry {
            val body = send { client.get("$uploadsUrl/$uploadId") { auth() } }.decode<UploadStatusResponse>()
            return UploadEntry(body.id, body.status == "complete", body.receivedBytes, body.sizeBytes)
        }

        override suspend fun putChunk(uploadId: String, offset: Long, bytes: ByteArray, onSent: (Long) -> Unit): Long {
            val response = send {
                client.put("$uploadsUrl/$uploadId/chunk?offset=$offset") {
                    auth()
                    contentType(ContentType.Application.OctetStream)
                    setBody(bytes)
                    onUpload { sent, _ -> onSent(sent) }
                }
            }
            return response.decode<ChunkResponse>().receivedBytes
        }

        override suspend fun complete(uploadId: String, sha256: String) {
            send {
                client.post("$uploadsUrl/$uploadId/complete") {
                    auth()
                    timeout {
                        requestTimeoutMillis = COMPLETE_TIMEOUT_MS
                        socketTimeoutMillis = COMPLETE_TIMEOUT_MS
                    }
                    contentType(ContentType.Application.Json)
                    setBody(CompleteUploadRequest(sha256))
                }
            }
        }

        override suspend fun delete(uploadId: String) {
            send {
                client.delete("$uploadsUrl/$uploadId") {
                    auth()
                    timeout {
                        requestTimeoutMillis = DELETE_TIMEOUT_MS
                        socketTimeoutMillis = DELETE_TIMEOUT_MS
                    }
                }
            }
        }

        private fun HttpRequestBuilder.auth() = header(HttpHeaders.Authorization, "Bearer $token")

        /** Runs [request], maps a network failure to [UploadApiError.Transient] and a non-2xx answer to its [UploadApiError]. */
        private suspend fun send(creating: Boolean = false, request: suspend () -> HttpResponse): HttpResponse {
            val response = try {
                request()
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                throw UploadApiError.Transient("network: ${cause.javaClass.simpleName}", cause = cause)
            }
            if (response.status.isSuccess()) return response

            val errorBody = runCatching { json.decodeFromString<UploadErrorBody>(response.bodyAsText()) }
                .getOrDefault(UploadErrorBody())
            val retryAfter = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
            throw UploadApiError.from(response.status.value, errorBody.error, errorBody.receivedBytes, creating, retryAfter)
        }

        private suspend inline fun <reified T> HttpResponse.decode(): T = try {
            body<T>()
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            // A proxy or a captive portal answering in the server's place.
            throw UploadApiError.Transient("malformed response", cause = cause)
        }
    }
}
