package info.dvkr.screenstream.rtsp.internal.rtsp

import info.dvkr.screenstream.common.net.LogSafe
import java.net.URI
import java.net.URISyntaxException

internal class RtspUrl(
    val tlsEnabled: Boolean,
    val host: String,
    val port: Int,
    val fullPath: String,
    val user: String?,
    val password: String?
) {

    internal fun hasAuth(): Boolean = !user.isNullOrEmpty()

    internal companion object {
        /** The [URISyntaxException] carries [endpoint] without its credentials ([LogSafe.url]): callers log it. */
        @Throws(URISyntaxException::class)
        internal fun parse(endpoint: String): RtspUrl {
            val uri = try {
                URI(endpoint)
            } catch (cause: URISyntaxException) {
                throw URISyntaxException(LogSafe.url(endpoint), cause.reason)
            }

            // Case-insensitive, as URI schemes are (RFC 3986).
            val scheme = uri.scheme?.lowercase() ?: throw URISyntaxException(LogSafe.url(endpoint), "Scheme is missing")
            if (scheme != "rtsp" && scheme != "rtsps") {
                throw URISyntaxException(LogSafe.url(endpoint), "Invalid protocol: $scheme")
            }
            val tlsEnabled = scheme.endsWith('s')

            val host = uri.host ?: throw URISyntaxException(LogSafe.url(endpoint), "Invalid/missing host")

            val port = when {
                uri.port >= 0 -> uri.port
                tlsEnabled -> 322
                else -> 554
            }

            val rawPath = uri.path.orEmpty().trim().removePrefix("/")
            val fullPath = when {
                rawPath.isEmpty() && !uri.query.isNullOrEmpty() -> "/?${uri.query}"
                rawPath.isEmpty() -> "/"
                !uri.query.isNullOrEmpty() -> "/$rawPath?${uri.query}"
                else -> "/$rawPath"
            }

            val (user, password) = if (uri.userInfo.isNullOrEmpty()) {
                null to null
            } else {
                val parts = uri.userInfo.split(":", limit = 2)
                val u = parts.getOrNull(0)
                val p = parts.getOrNull(1) ?: ""
                u to p
            }

            return RtspUrl(tlsEnabled, host, port, fullPath, user, password)
        }
    }
}
