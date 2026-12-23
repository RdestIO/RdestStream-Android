package info.dvkr.screenstream.auth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.encoding.Base64

internal object IdTokenClaims {

    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
    private val nameClaims = listOf("preferred_username", "name", "email")

    /** The first non-blank string of [nameClaims]. The signature is not checked: the name is only displayed. */
    fun displayName(idToken: String?): String? {
        val parts = idToken?.split('.') ?: return null
        if (parts.size != 3) return null
        val payload = try {
            Json.parseToJsonElement(base64Url.decode(parts[1]).decodeToString())
        } catch (cause: Exception) {
            return null
        }
        return (payload as? JsonObject)?.let(::displayName)
    }

    /** The first non-blank string of [nameClaims] in [claims], such as the answer of the userinfo endpoint. */
    fun displayName(claims: JsonObject): String? =
        nameClaims.firstNotNullOfOrNull { name -> (claims[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.ifBlank { null } }
}
