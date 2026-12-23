package info.dvkr.screenstream.webrtc.internal

import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.net.ChainValidator
import info.dvkr.screenstream.common.net.HostVerifyingTrustManager
import info.dvkr.screenstream.common.net.LogSafe
import info.dvkr.screenstream.common.net.PlatformChainValidator
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import kotlin.io.encoding.Base64

/**
 * Minimal WHIP (WebRTC-HTTP Ingestion Protocol, draft-ietf-wish-whip) client.
 *
 * Non-trickle flow:
 *  - POST {whipUrl} with the fully-gathered local SDP offer (Content-Type: application/sdp,
 *    optional Basic auth). Expect 201 Created with the SDP answer in the body and a Location header
 *    pointing at the created resource.
 *  - DELETE {location} to tear the session down.
 *
 * Nothing is sent to a [whipUrl] that [serverUrlPolicy] does not allow, and the DELETE, which carries the credentials too, goes only to a
 * Location on the origin of [whipUrl].
 */
internal class WhipClient(
    private val whipUrl: String,
    private val username: String,
    private val password: String,
    private val timeouts: Timeouts = Timeouts.INITIAL,
    private val serverUrlPolicy: ServerUrlPolicy = ServerUrlPolicy(),
    private val chainValidator: ChainValidator = PlatformChainValidator
) {

    /** [status] is the HTTP status of a non-2xx WHIP response; null when the request never completed. */
    internal class WhipException(message: String, cause: Throwable? = null, val status: Int? = null) : Exception(message, cause)

    /**
     * Per-attempt HTTP budget. The reconnect loop is retried forever, so a retried attempt must fail
     * fast instead of burning the initial 10/15 s budget on a dead interface.
     */
    internal data class Timeouts(val connectMs: Long, val requestMs: Long) {
        internal companion object {
            internal val INITIAL: Timeouts = Timeouts(connectMs = 10_000, requestMs = 15_000)
            internal val RECONNECT: Timeouts = Timeouts(connectMs = 6_000, requestMs = 10_000)
        }
    }

    // Built on the first request, which sendOffer makes only to an address serverUrlPolicy allows. Over TLS it accepts only a certificate
    // that names the host of whipUrl (HostVerifyingTrustManager); Ktor's own check passes one without a name of the host's type.
    private val lazyClient = lazy {
        HttpClient(CIO) {
            engine { https { trustManager = HostVerifyingTrustManager.forUrl(whipUrl, chainValidator) } }
            expectSuccess = false
            install(HttpTimeout) {
                requestTimeoutMillis = timeouts.requestMs
                connectTimeoutMillis = timeouts.connectMs
                socketTimeoutMillis = timeouts.requestMs
            }
        }
    }
    private val client: HttpClient by lazyClient


    // Absolute URL of the created WHIP resource, resolved from the 201 Location header. Used by DELETE.
    internal var resourceUrl: String? = null
        private set

    private val authHeader: String?
        get() = if (username.isNotEmpty() || password.isNotEmpty()) {
            "Basic " + Base64.Default.encode("$username:$password".toByteArray())
        } else null

    /** Sends the offer, returns the SDP answer. Throws [WhipException] on failure. */
    internal suspend fun sendOffer(sdpOffer: String): String {
        XLog.d(getLog("sendOffer", "POST ${LogSafe.url(whipUrl)} (${sdpOffer.length} bytes)"))
        if (!serverUrlPolicy.allows(whipUrl)) throw WhipException("WHIP address refused (${serverUrlPolicy.check(whipUrl)}): ${LogSafe.url(whipUrl)}")

        val response = try {
            client.post(whipUrl) {
                header(HttpHeaders.ContentType, "application/sdp")
                authHeader?.let { header(HttpHeaders.Authorization, it) }
                setBody(sdpOffer)
            }
        } catch (cause: Throwable) {
            throw WhipException("WHIP POST failed: ${cause.javaClass.simpleName}", cause)
        }

        if (!response.status.isSuccess()) {
            val body = runCatching { response.bodyAsText() }.getOrDefault("")
            throw WhipException(
                "WHIP POST returned ${response.status.value}: ${body.take(200)}",
                status = response.status.value
            )
        }

        val location = response.headers[HttpHeaders.Location]
        resourceUrl = location?.let { resourceOf(whipUrl, it) }
        when {
            location == null -> XLog.w(getLog("sendOffer", "No Location header in WHIP answer; DELETE will be skipped"))
            resourceUrl == null -> XLog.w(getLog("sendOffer", "Location is not on the WHIP origin; DELETE will be skipped"))
            else -> XLog.d(getLog("sendOffer", "Resource: ${LogSafe.url(resourceUrl)}"))
        }

        val answer = response.bodyAsText()
        if (answer.isBlank()) throw WhipException("WHIP answer body is empty")
        return answer
    }

    /**
     * Best-effort, time-boxed teardown of the WHIP resource. Never throws.
     * 404 means the session is already gone on the server, i.e. exactly the desired end state.
     * The inner runCatching also swallows the TimeoutCancellationException of the withTimeoutOrNull
     * child scope; the caller's own job is untouched, so close() after this call still runs.
     */
    internal suspend fun delete(timeoutMs: Long = 2_000) {
        val url = resourceUrl ?: return
        XLog.d(getLog("delete", "DELETE ${LogSafe.url(url)} (bounded ${timeoutMs}ms)"))
        withTimeoutOrNull(timeoutMs) {
            runCatching { client.delete(url) { authHeader?.let { header(HttpHeaders.Authorization, it) } } }
                .onSuccess { XLog.i(getLog("delete", "WHIP DELETE status=${it.status.value}")) }
                .onFailure { XLog.w(getLog("delete", "WHIP DELETE failed: ${it.javaClass.simpleName}")) }
        }
        resourceUrl = null
    }

    internal fun close() {
        if (lazyClient.isInitialized()) runCatching { client.close() }
    }

    internal companion object {
        /** [location] resolved against [whipUrl]; null unless it has the same scheme, host and port and no user info. */
        internal fun resourceOf(whipUrl: String, location: String): String? {
            val base = runCatching { URI(whipUrl.trim()) }.getOrNull() ?: return null
            val resolved = runCatching { base.resolve(location.trim()) }.getOrNull() ?: return null
            val sameOrigin = resolved.scheme.equals(base.scheme, ignoreCase = true) && resolved.host != null &&
                resolved.host.equals(base.host, ignoreCase = true) && port(resolved) == port(base) && resolved.rawUserInfo == null
            return resolved.toString().takeIf { sameOrigin }
        }

        private fun port(uri: URI): Int = when {
            uri.port != -1 -> uri.port
            uri.scheme.equals("https", ignoreCase = true) -> 443
            else -> 80
        }
    }
}
