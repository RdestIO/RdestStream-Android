package info.dvkr.screenstream.update

import info.dvkr.screenstream.common.net.ChainValidator
import info.dvkr.screenstream.common.net.PlatformChainValidator
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.common.update.AppUpdateInfo
import info.dvkr.screenstream.common.update.ChangelogEntry
import info.dvkr.screenstream.identity.AppHeaders
import info.dvkr.screenstream.network.ServerHttpClients
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Wire shape of `GET /api/v1/app`. Defaults cover the `{"available": false}` answer. */
@Serializable
internal data class AppUpdateResponse(
    @SerialName("available") val available: Boolean = false,
    @SerialName("version") val version: String = "",
    @SerialName("version_code") val versionCode: Int = 0,
    @SerialName("size_bytes") val sizeBytes: Long = 0L,
    @SerialName("sha256") val sha256: String = ""
)

/** Wire shape of `GET /api/v1/app/changelog`. A server without published notes answers 404. */
@Serializable
internal data class ChangelogResponse(
    @SerialName("entries") val entries: List<ChangelogEntryResponse> = emptyList()
)

@Serializable
internal data class ChangelogEntryResponse(
    @SerialName("version") val version: String = "",
    @SerialName("version_code") val versionCode: Int = 0,
    @SerialName("date") val date: String = "",
    @SerialName("notes") val notes: Map<String, List<String>> = emptyMap()
)

@Serializable
internal data class AppUpdateErrorBody(
    @SerialName("error") val error: String = "",
    @SerialName("message") val message: String = ""
)

/**
 * The two public (unauthenticated) update endpoints of the Rdest server:
 * `GET /api/v1/app` (metadata) and `GET /api/v1/app/download` (the APK bytes).
 *
 * Deliberately built like [info.dvkr.screenstream.pairing.PairingApi] — Ktor CIO, `expectSuccess =
 * false`, every failure mapped to a sealed error — with two differences that matter:
 * - NO Authorization header: both endpoints are public. AppUpdateController calls them only on the
 *   server the device is paired with; no server is built in.
 * - a SECOND client for the download. The metadata client's 10 s request timeout is right for a small
 *   GET and fatal for a 38 MB APK, so the download gets its own generous timeouts. Clients are created on
 *   first use ([ServerHttpClients]), so an install that never downloads never creates a CIO engine.
 *
 * Both clients carry the `X-Rdest-*` headers ([AppHeaders]) to the paired server.
 */
internal class AppUpdateApi(
    private val appHeaders: AppHeaders,
    internal val serverUrlPolicy: ServerUrlPolicy = ServerUrlPolicy(),
    private val chainValidator: ChainValidator = PlatformChainValidator
) {

    private companion object {
        const val SHORT_TIMEOUT_MS = 10_000L
        const val DOWNLOAD_REQUEST_TIMEOUT_MS = 30L * 60L * 1000L
        const val DOWNLOAD_SOCKET_TIMEOUT_MS = 60_000L
        const val DOWNLOAD_CHUNK_BYTES = 64L * 1024L

        // Progress is pushed into a StateFlow the UI collects; 1% steps keep a 38 MB download from
        // emitting thousands of recompositions.
        const val PROGRESS_STEP = 0.01f
    }

    private val json = Json { ignoreUnknownKeys = true }

    private val clients = ServerHttpClients(serverUrlPolicy, chainValidator) {
        appHeaders.install(this)
        expectSuccess = false
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            requestTimeoutMillis = SHORT_TIMEOUT_MS
            connectTimeoutMillis = SHORT_TIMEOUT_MS
            socketTimeoutMillis = SHORT_TIMEOUT_MS
        }
    }

    private val downloadClients = ServerHttpClients(serverUrlPolicy, chainValidator) {
        appHeaders.install(this)
        expectSuccess = false
        install(HttpTimeout) {
            requestTimeoutMillis = DOWNLOAD_REQUEST_TIMEOUT_MS
            connectTimeoutMillis = SHORT_TIMEOUT_MS
            socketTimeoutMillis = DOWNLOAD_SOCKET_TIMEOUT_MS
        }
    }

    /** Throws [AppUpdateError] only. An `available: false` answer is returned, not thrown. */
    suspend fun getAppUpdate(baseUrl: String): AppUpdateInfo {
        val response = runCatchingNetwork { clients.forUrl(baseUrl.toApiV1()).get("${baseUrl.toApiV1()}/app") }
        val body = response.bodyOrThrow<AppUpdateResponse>()
        return AppUpdateInfo(
            available = body.available,
            version = body.version,
            versionCode = body.versionCode,
            sizeBytes = body.sizeBytes,
            sha256 = body.sha256
        )
    }

    /**
     * The release notes the server publishes, newest first and unfiltered - deciding what is "since my
     * version" is [info.dvkr.screenstream.common.update.ChangelogSelector]'s job, not the wire's.
     *
     * Throws [AppUpdateError] only. A server that publishes none, and every server older than this
     * endpoint, answers 404, which maps to [AppUpdateError.NotAvailable] - the UI shows "no notes",
     * not an error.
     */
    suspend fun getChangelog(baseUrl: String): List<ChangelogEntry> {
        val response = runCatchingNetwork { clients.forUrl(baseUrl.toApiV1()).get("${baseUrl.toApiV1()}/app/changelog") }
        val body = response.bodyOrThrow<ChangelogResponse>()
        return body.entries.map { entry ->
            ChangelogEntry(
                version = entry.version,
                versionCode = entry.versionCode,
                date = entry.date,
                notes = entry.notes
            )
        }
    }

    /**
     * Streams the APK into [destination], overwriting it, and returns the lowercase hex SHA-256 of the
     * bytes actually written. The digest is computed while streaming, so verification costs no second
     * pass over 38 MB and the caller can compare it against [AppUpdateInfo.sha256] before installing.
     *
     * [onProgress] receives 0f..1f and is called from a background thread; it is only meaningful when
     * [expectedSizeBytes] > 0 (otherwise the download is indeterminate and only the final 1f arrives).
     *
     * When [expectedSizeBytes] is known the transfer is bounded by it: a response that runs past the
     * advertised length is aborted the moment it does, with [AppUpdateError.SizeMismatch], instead of
     * writing an unbounded stream into the cache and only noticing at the checksum. A response that
     * ends short of it fails the same way.
     *
     * Throws [AppUpdateError] only — a failure to WRITE is [AppUpdateError.Storage] (a full disk is not
     * a network problem, and the user is told to free space rather than to check their connection),
     * everything else is [AppUpdateError.Network]. The caller deletes [destination] on any failure.
     */
    suspend fun downloadApk(
        baseUrl: String,
        destination: File,
        expectedSizeBytes: Long,
        onProgress: (Float) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        var received = 0L
        var lastReported = 0f

        try {
            downloadClients.forUrl(baseUrl.toApiV1()).prepareGet("${baseUrl.toApiV1()}/app/download").execute { response ->
                if (response.status.isSuccess().not()) throw response.toError()

                val output = writing { destination.outputStream() }
                try {
                    val channel = response.bodyAsChannel()
                    while (channel.isClosedForRead.not()) {
                        val packet = channel.readRemaining(DOWNLOAD_CHUNK_BYTES)
                        while (packet.exhausted().not()) {
                            val bytes = packet.readByteArray()
                            received += bytes.size
                            // Overlong body: stop here. Writing tens of unexpected megabytes into the
                            // cache first and then rejecting them at the checksum costs the user storage
                            // and time for a file that is already known to be wrong.
                            if (expectedSizeBytes > 0L && received > expectedSizeBytes) {
                                throw AppUpdateError.SizeMismatch(expectedSizeBytes, received)
                            }
                            writing { output.write(bytes) }
                            digest.update(bytes)

                            if (expectedSizeBytes > 0L) {
                                val progress = (received.toFloat() / expectedSizeBytes).coerceIn(0f, 1f)
                                if (progress - lastReported >= PROGRESS_STEP) {
                                    lastReported = progress
                                    onProgress(progress)
                                }
                            }
                        }
                    }
                    writing { output.flush() }
                } finally {
                    runCatching { output.close() }
                }
            }
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: AppUpdateError) {
            throw cause
        } catch (cause: Throwable) {
            throw AppUpdateError.Network(cause)
        }

        // Short body: the connection ended cleanly but the file is truncated.
        if (expectedSizeBytes > 0L && received != expectedSizeBytes) {
            throw AppUpdateError.SizeMismatch(expectedSizeBytes, received)
        }

        onProgress(1f)
        digest.digest().joinToString(separator = "") { byte -> (byte.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    /**
     * Maps a LOCAL write failure to [AppUpdateError.Storage]. Kept deliberately narrow — only the
     * `outputStream()`/`write`/`flush` calls go through it, because the socket reads in the same loop
     * throw [java.io.IOException] too and those really are network failures.
     */
    private inline fun <T> writing(block: () -> T): T = try {
        block()
    } catch (cause: IOException) {
        throw AppUpdateError.Storage(cause)
    }

    private inline fun <T> runCatchingNetwork(block: () -> T): T = try {
        block()
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: AppUpdateError) {
        throw cause
    } catch (cause: Throwable) {
        throw AppUpdateError.Network(cause)
    }

    private suspend inline fun <reified T> HttpResponse.bodyOrThrow(): T {
        if (status.isSuccess()) return runCatchingNetwork { body<T>() }
        throw toError()
    }

    private suspend fun HttpResponse.toError(): AppUpdateError {
        val errorBody = runCatching { json.decodeFromString<AppUpdateErrorBody>(bodyAsText()) }
            .getOrDefault(AppUpdateErrorBody())
        return when {
            errorBody.error == "apk_unavailable" -> AppUpdateError.NotAvailable()
            status.value == 404 -> AppUpdateError.NotAvailable()
            else -> AppUpdateError.Unexpected(status.value, errorBody.error)
        }
    }

    // Mirrors PairingApi.toApiV1: a bare host defaults to https; an explicit http:// passes only the debug ServerUrlPolicy.
    private fun String.toApiV1(): String {
        val trimmed = trim().trimEnd('/')
        val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
        return "$withScheme/api/v1"
    }
}
