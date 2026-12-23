package info.dvkr.screenstream.viewer

import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.net.ChainValidator
import info.dvkr.screenstream.common.net.PlatformChainValidator
import info.dvkr.screenstream.common.net.ServerIdentity
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.network.boundedText
import info.dvkr.screenstream.network.ServerHttpClients
import info.dvkr.screenstream.whep.WhepSignaling
import info.dvkr.screenstream.whep.WhepSignalingException
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.encoding.Base64

/**
 * WHEP over HTTP for one attempt. [playback]'s credentials go as HTTP Basic, and only to the origin of
 * [Playback.whepUrl]: an address that is not http(s) or carries user info gets nothing, and the session is kept only
 * from a 201 whose `Location` is on that origin. An answer longer than [MAX_ANSWER_BYTES] is not read. Failures are logged with a status or
 * a class name only.
 */
internal class WhepHttpSignaling(
    internal val playback: Playback,
    private val client: HttpClient,
    private val closeTimeoutMs: Long = CLOSE_TIMEOUT_MS
) : WhepSignaling {

    private val session = AtomicReference<String?>(null)

    private fun authorization(): String = "Basic " + Base64.Default.encode("${playback.username}:${playback.password}".encodeToByteArray())

    override suspend fun exchange(offerSdp: String): String {
        val whep = origin(playback.whepUrl) ?: run {
            XLog.w(getLog("exchange", "Not sent: the WHEP address is not http(s) without user info"))
            throw WhepSignalingException(null, false, "not a WHEP address")
        }
        val (status, body) = network {
            client.preparePost(whep.toString()) {
                header(HttpHeaders.Authorization, authorization())
                setBody(TextContent(offerSdp, SDP))
            }.execute { response ->
                val status = response.status.value
                if (status == 201) keepSession(whep, response.headers[HttpHeaders.Location])
                status to if (status == 201 || status == 400) response.boundedText(MAX_ANSWER_BYTES) else ""
            }
        }
        if (status == 201 && !body.isNullOrBlank()) return body
        val reason = when {
            status != 201 -> "HTTP $status"
            body == null -> "HTTP 201 with an answer over $MAX_ANSWER_BYTES bytes"
            else -> "HTTP 201 without an answer"
        }
        XLog.w(getLog("exchange", "Refused: $reason"))
        throw WhepSignalingException(status, status == 400 && body != null && CODECS_NOT_SUPPORTED in body, reason)
    }

    override suspend fun close() {
        val url = session.getAndSet(null) ?: return
        try {
            val status = withTimeoutOrNull(closeTimeoutMs) { client.delete(url) { header(HttpHeaders.Authorization, authorization()) }.status.value }
            when {
                status == null -> XLog.w(getLog("close", "Session not deleted within $closeTimeoutMs ms"))
                status !in 200..299 -> XLog.w(getLog("close", "Session not deleted: HTTP $status"))
            }
        } catch (cause: CancellationException) {
            currentCoroutineContext().ensureActive()
            XLog.w(getLog("close", "Session not deleted: ${cause.javaClass.simpleName}"))
        } catch (cause: Exception) {
            XLog.w(getLog("close", "Session not deleted: ${cause.javaClass.simpleName}"))
        }
    }

    private fun keepSession(whep: URI, location: String?) {
        val resolved = location?.let {
            try {
                whep.resolve(it.trim())
            } catch (cause: IllegalArgumentException) {
                null
            }
        }
        if (resolved != null && sameOrigin(whep, resolved)) session.set(resolved.toString())
        else XLog.w(getLog("exchange", "Session not kept: no location on the WHEP origin"))
    }

    // The cause is not attached: the player reads only the status and the codec flag.
    private suspend inline fun <T> network(block: () -> T): T = try {
        block()
    } catch (cause: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw failure(cause)
    } catch (cause: Exception) {
        throw failure(cause)
    }

    private fun failure(cause: Exception): WhepSignalingException {
        XLog.w(getLog("exchange", "Failed: ${cause.javaClass.simpleName}"))
        return WhepSignalingException(null, false, "network: ${cause.javaClass.simpleName}")
    }

    companion object {
        const val CONNECT_TIMEOUT_MS: Long = 6_000L
        const val REQUEST_TIMEOUT_MS: Long = 10_000L
        const val CLOSE_TIMEOUT_MS: Long = 2_000L

        /** An SDP answer is a few KiB. */
        const val MAX_ANSWER_BYTES: Int = 64 * 1024

        /** MediaMTX's 400 answer to an offer without a codec of the stream (task 0, D7). */
        private const val CODECS_NOT_SUPPORTED = "codecs not supported by client"
        private val SDP = ContentType("application", "sdp")

        /**
         * The clients for WHEP hosts, one per host ([ServerHttpClients.forUrl] of the WHEP address): without the app's identification
         * headers, following no redirect, sending only to what [serverUrlPolicy] allows.
         */
        fun newClients(
            connectTimeoutMs: Long = CONNECT_TIMEOUT_MS,
            requestTimeoutMs: Long = REQUEST_TIMEOUT_MS,
            serverUrlPolicy: ServerUrlPolicy = ServerUrlPolicy(),
            chainValidator: ChainValidator = PlatformChainValidator
        ): ServerHttpClients = ServerHttpClients(serverUrlPolicy, chainValidator) {
            expectSuccess = false
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = connectTimeoutMs
                requestTimeoutMillis = requestTimeoutMs
            }
        }

        /**
         * Whether [whepUrl] has the form of an address this signaling sends to, by the rule of every server client ([ServerUrlPolicy]):
         * absolute http(s) with a host that is a DNS name or an IP literal ([ServerIdentity]), without user info. Whether plain http may be
         * used is the client's [ServerUrlPolicy].
         */
        fun accepts(whepUrl: String): Boolean = origin(whepUrl) != null && ServerIdentity.ofUrl(whepUrl) != null

        private val FORM = ServerUrlPolicy(allowHttp = true)

        private fun origin(url: String): URI? = if (FORM.allows(url)) URI(url.trim()) else null

        /** Same scheme, host and port, and [b] without user info. */
        internal fun sameOrigin(a: URI, b: URI): Boolean =
            a.scheme.equals(b.scheme, ignoreCase = true) && a.host.equals(b.host, ignoreCase = true) && port(a) == port(b) && b.rawUserInfo == null

        private fun port(uri: URI): Int = when {
            uri.port != -1 -> uri.port
            uri.scheme.equals("https", ignoreCase = true) -> 443
            else -> 80
        }
    }
}
