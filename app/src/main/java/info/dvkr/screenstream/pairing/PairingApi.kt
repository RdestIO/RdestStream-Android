package info.dvkr.screenstream.pairing

import android.os.SystemClock
import info.dvkr.screenstream.common.net.ChainValidator
import info.dvkr.screenstream.common.net.PlatformChainValidator
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.common.net.ServerUrlRefusedException
import info.dvkr.screenstream.identity.AppHeaders
import info.dvkr.screenstream.network.ServerHttpClients
import info.dvkr.screenstream.remote.PublishReport
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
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

@Serializable
internal data class PairRequest(
    @SerialName("pin") val pin: String,
    @SerialName("device_name") val deviceName: String
)

@Serializable
internal data class PairedStream(
    @SerialName("id") val id: String,
    @SerialName("name") val name: String,
    @SerialName("path") val path: String,
    // Not read: the app publishes to rtsps_url only.
    @SerialName("rtsp_url") val rtspUrl: String = "",
    // Empty when the instance offers no RTSPS.
    @SerialName("rtsps_url") val rtspsUrl: String = "",
    @SerialName("whip_url") val whipUrl: String = "",
    @SerialName("publish_username") val publishUsername: String,
    @SerialName("publish_password") val publishPassword: String
)

@Serializable
internal data class PairResponse(
    @SerialName("device_token") val deviceToken: String,
    @SerialName("stream") val stream: PairedStream
)

@Serializable
internal data class DeviceConfigResponse(
    @SerialName("stream") val stream: PairedStream
)

@Serializable
internal data class DeviceStateResponse(
    // RFC3339Nano timestamp of the pending remote-stop command, or null when none.
    @SerialName("stop_requested_at") val stopRequestedAt: String? = null,
    // Absent on a server without per-device recording control.
    @SerialName("record_enabled") val recordEnabled: Boolean? = null
)

@Serializable
internal data class ServerRecordingRequest(
    @SerialName("enabled") val enabled: Boolean
)

@Serializable
internal data class ServerRecordingResponse(
    @SerialName("record_enabled") val recordEnabled: Boolean
)

internal sealed interface ServerRecordingResult {
    data class Applied(val enabled: Boolean) : ServerRecordingResult
    data object NotSupported : ServerRecordingResult
}

@Serializable
internal data class StopReportRequest(
    @SerialName("reason") val reason: String,
    @SerialName("elapsed_ms") val elapsedMs: Long
)

@Serializable
internal data class ApiErrorBody(
    @SerialName("error") val error: String = "",
    @SerialName("message") val message: String = ""
)

internal sealed class PairingApiError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    internal class InvalidPinFormat : PairingApiError("invalid_pin_format")
    internal class PinNotFound : PairingApiError("pin_not_found")
    internal class PinExpired : PairingApiError("pin_expired")
    internal class RateLimited : PairingApiError("rate_limited")
    internal class InvalidToken : PairingApiError("invalid_token")
    internal class Network(cause: Throwable) : PairingApiError("network_error: ${cause.message}", cause)

    /** An address the [ServerUrlPolicy] refuses: plain http in a release, or one with user info; nothing was sent. */
    internal class InsecureServer(cause: Throwable) : PairingApiError("insecure_server", cause)

    /** The server paired the device, but a settings store could not write the result: the device stays unpaired. */
    internal class NotStored : PairingApiError("not_stored")
    internal class Unexpected(internal val statusCode: Int, internal val errorCode: String) :
        PairingApiError("unexpected: HTTP $statusCode [$errorCode]")
}

internal class PairingApi(
    private val appHeaders: AppHeaders,
    internal val serverUrlPolicy: ServerUrlPolicy = ServerUrlPolicy(),
    chainValidator: ChainValidator = PlatformChainValidator
) {

    private val json = Json { ignoreUnknownKeys = true }

    private val clients = ServerHttpClients(serverUrlPolicy, chainValidator) {
        appHeaders.install(this)
        expectSuccess = false
        install(ContentNegotiation) { json(json) }
        install(HttpTimeout) {
            requestTimeoutMillis = 10_000
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 10_000
        }
    }

    suspend fun pair(baseUrl: String, pin: String, deviceName: String): PairResponse {
        val response = runCatchingNetwork {
            clients.forUrl(baseUrl.toApiV1()).post("${baseUrl.toApiV1()}/devices/pair") {
                contentType(ContentType.Application.Json)
                setBody(PairRequest(pin = pin, deviceName = deviceName))
            }
        }
        return response.bodyOrThrow()
    }

    /** [SystemClock.elapsedRealtime] of the last [getConfig] call in this process, failed ones included. */
    @Volatile
    var lastConfigAtMs: Long? = null
        private set

    suspend fun getConfig(baseUrl: String, token: String): PairedStream {
        lastConfigAtMs = SystemClock.elapsedRealtime()
        val response = runCatchingNetwork {
            clients.forUrl(baseUrl.toApiV1()).get("${baseUrl.toApiV1()}/devices/me/config") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }
        return response.bodyOrThrow<DeviceConfigResponse>().stream
    }

    /** Single reads (`ServerRecordingController`), without query parameters. 401 throws [PairingApiError.InvalidToken]. */
    suspend fun getState(baseUrl: String, token: String): DeviceStateResponse = readState(baseUrl, token, emptyList())

    /** Only the publication loop of `RemoteStopController`: the read carries [report] (spec 5.5). Errors as in [getState]. */
    suspend fun pollState(baseUrl: String, token: String, report: PublishReport): DeviceStateResponse =
        readState(baseUrl, token, report.queryParameters())

    private suspend fun readState(baseUrl: String, token: String, query: List<Pair<String, String>>): DeviceStateResponse {
        val response = runCatchingNetwork {
            clients.forUrl(baseUrl.toApiV1()).get("${baseUrl.toApiV1()}/devices/me/state") {
                url { query.forEach { (name, value) -> parameters.append(name, value) } }
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }
        return response.bodyOrThrow()
    }

    // An older server, or one that is not ours, answers 404 or 405. Any other failure throws PairingApiError.
    suspend fun setServerRecording(baseUrl: String, token: String, enabled: Boolean): ServerRecordingResult {
        val response = runCatchingNetwork {
            clients.forUrl(baseUrl.toApiV1()).put("${baseUrl.toApiV1()}/devices/me/recording") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(ServerRecordingRequest(enabled = enabled))
            }
        }
        if (response.status.value == 404 || response.status.value == 405) return ServerRecordingResult.NotSupported
        return ServerRecordingResult.Applied(response.bodyOrThrow<ServerRecordingResponse>().recordEnabled)
    }

    // Sent by StopReporter when a live session ends. 400 (invalid_reason/invalid_elapsed) throws
    // InvalidPinFormat, 401 InvalidToken, and 404 (a server without the endpoint) PinNotFound.
    // A shorter timeout than the client's: a hung attempt only delays the next retry.
    suspend fun reportStopped(baseUrl: String, token: String, reason: String, elapsedMs: Long) {
        val response = runCatchingNetwork {
            clients.forUrl(baseUrl.toApiV1()).post("${baseUrl.toApiV1()}/devices/me/stopped") {
                timeout { requestTimeoutMillis = 5_000 }
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(StopReportRequest(reason = reason, elapsedMs = elapsedMs))
            }
        }
        // The server answers 204, which has no body for bodyOrThrow to decode: any 2xx returns before it.
        if (response.status.isSuccess()) return
        response.bodyOrThrow<Unit>()
    }

    private inline fun <T> runCatchingNetwork(block: () -> T): T = try {
        block()
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: PairingApiError) {
        throw cause
    } catch (cause: ServerUrlRefusedException) {
        throw PairingApiError.InsecureServer(cause)
    } catch (cause: Throwable) {
        throw PairingApiError.Network(cause)
    }

    private suspend inline fun <reified T> HttpResponse.bodyOrThrow(): T {
        if (status.isSuccess()) return runCatchingNetwork { body<T>() }

        val errorBody = runCatching { json.decodeFromString<ApiErrorBody>(bodyAsText()) }.getOrDefault(ApiErrorBody())
        throw when (errorBody.error) {
            "invalid_pin_format" -> PairingApiError.InvalidPinFormat()
            "pin_not_found" -> PairingApiError.PinNotFound()
            "pin_expired" -> PairingApiError.PinExpired()
            "rate_limited" -> PairingApiError.RateLimited()
            "invalid_token" -> PairingApiError.InvalidToken()
            else -> when (status.value) {
                400 -> PairingApiError.InvalidPinFormat()
                401 -> PairingApiError.InvalidToken()
                404 -> PairingApiError.PinNotFound()
                410 -> PairingApiError.PinExpired()
                429 -> PairingApiError.RateLimited()
                else -> PairingApiError.Unexpected(status.value, errorBody.error)
            }
        }
    }
}

// A bare host defaults to https. An explicit http:// reaches the network only where the client's ServerUrlPolicy allows it (debug builds).
internal fun String.toApiV1(): String {
    val trimmed = trim().trimEnd('/')
    val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
    return "$withScheme/api/v1"
}
