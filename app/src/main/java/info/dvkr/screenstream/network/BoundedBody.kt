package info.dvkr.screenstream.network

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.charset
import io.ktor.http.contentLength
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import java.io.EOFException

/** The body as text in its charset (UTF-8 when it names none), or null when it is longer than [limit] bytes; read as [boundedBytes]. */
internal suspend fun HttpResponse.boundedText(limit: Int): String? = boundedBytes(limit)?.let { String(it, charset() ?: Charsets.UTF_8) }

/**
 * The body, or null when it is longer than [limit] bytes; at most [limit] + 1 bytes are read. A body that ends before its
 * `Content-Length` throws [EOFException]: the engine hands it over cut short without an error. Bounds the memory only inside
 * `prepare…().execute { }`, where the body is still unread: a response of a plain request has been read whole already.
 */
internal suspend fun HttpResponse.boundedBytes(limit: Int): ByteArray? {
    val bytes = bodyAsChannel().readRemaining(limit + 1L).readByteArray()
    if (bytes.size > limit) return null
    val length = contentLength()
    if (length != null && bytes.size < length) throw EOFException("the body ended ${length - bytes.size} bytes short")
    return bytes
}
