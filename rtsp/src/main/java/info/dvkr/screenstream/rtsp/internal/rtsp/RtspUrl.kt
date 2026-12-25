/*
 * Based on common/src/main/java/com/pedro/common/UrlParser.kt
 * of RootEncoder 2.5.9 (https://github.com/pedroSG94/RootEncoder), changed for this app.
 * That file carries no notice of its own; the notice below is the one of RootEncoder's other files.
 *
 * Copyright (C) 2024 pedroSG94.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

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
