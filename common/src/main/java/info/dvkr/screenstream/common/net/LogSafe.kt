package info.dvkr.screenstream.common.net

import java.net.URI
import java.net.URISyntaxException

/** Addresses for log lines and exception messages. */
public object LogSafe {

    /**
     * Scheme, host, port and path of [url]; never its user info (RTSP publish credentials), query or fragment. An address that does not
     * parse with a server-based authority is not echoed at all.
     */
    public fun url(url: String?): String {
        if (url.isNullOrBlank()) return "<no address>"
        val uri = try {
            URI(url.trim())
        } catch (cause: URISyntaxException) {
            return UNPARSEABLE
        }
        val scheme = uri.scheme ?: return UNPARSEABLE
        val host = uri.host ?: return UNPARSEABLE
        val port = if (uri.port >= 0) ":${uri.port}" else ""
        return "$scheme://$host$port${uri.rawPath.orEmpty()}"
    }

    /**
     * [text] with every http(s), rtsp(s) and ws(s) address in it reduced by [url]: for exception messages and stack traces. An address runs
     * to white space, a quote, an angle bracket or the next address; punctuation at its end (`,.;:!?)]}`) stays in the text after it. An
     * address that does not parse is dropped up to where it ends, so no part of its credentials stays.
     */
    public fun text(text: String): String = ADDRESS.replace(text) { match ->
        val token = match.value
        val address = addressOf(token)
        val reduced = url(address)
        if (reduced == UNPARSEABLE) UNPARSEABLE else reduced + token.substring(address.length)
    }

    // [token] without the punctuation at its end; a closing bracket or parenthesis that closes one inside it stays (`rtsp://[::1]`).
    private fun addressOf(token: String): String {
        var end = token.length
        while (end > 0 && token[end - 1] in TRAILING) {
            val head = token.substring(0, end - 1)
            when (token[end - 1]) {
                ']' -> if (head.count { it == '[' } > head.count { it == ']' }) break
                ')' -> if (head.count { it == '(' } > head.count { it == ')' }) break
                '}' -> if (head.count { it == '{' } > head.count { it == '}' }) break
            }
            end--
        }
        return token.substring(0, end)
    }

    private const val UNPARSEABLE = "<unparseable address>"
    private const val TRAILING = ",.;:!?)]}"

    private val ADDRESS = Regex("""(?i)\b(?:https?|rtsps?|wss?)://(?:(?!(?:https?|rtsps?|wss?)://)[^\s"'<>])*""")
}
