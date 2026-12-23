package info.dvkr.screenstream.auth

import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.io.encoding.Base64

/** RFC 7636 with the `S256` method. */
internal object Pkce {

    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    /** 32 bytes of [random] in base64url without padding: 43 characters. */
    fun verifier(random: SecureRandom = SecureRandom()): String = base64Url.encode(ByteArray(32).also { random.nextBytes(it) })

    fun challenge(verifier: String): String =
        base64Url.encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
}
