package info.dvkr.screenstream.auth

import info.dvkr.screenstream.common.settings.SecretsUnavailableException
import info.dvkr.screenstream.common.settings.SettingsSecrets
import info.dvkr.screenstream.common.settings.SettingsSecretsFactory
import java.security.GeneralSecurityException
import java.security.ProviderException
import kotlin.io.encoding.Base64

/** [SettingsSecrets] over a [SecretBox]: the record in Base64. */
internal class BoxSettingsSecrets(private val box: SecretBox) : SettingsSecrets {

    override fun seal(plain: String): String = try {
        Base64.Default.encode(box.seal(plain.encodeToByteArray()))
    } catch (cause: KeyUnavailableException) {
        throw SecretsUnavailableException(cause)
    } catch (cause: GeneralSecurityException) {
        throw SecretsUnavailableException(cause)
    } catch (cause: ProviderException) {
        throw SecretsUnavailableException(cause)
    }

    override fun open(sealed: String): String? {
        val record = try {
            Base64.Default.decode(sealed)
        } catch (cause: IllegalArgumentException) {
            return null
        }
        return try {
            box.open(record)?.decodeToString()
        } catch (cause: KeyUnavailableException) {
            throw SecretsUnavailableException(cause)
        }
    }
}

/** One Android Keystore key per settings store, separate from the login session's key. */
internal fun keystoreSettingsSecrets(): SettingsSecretsFactory =
    SettingsSecretsFactory { store -> BoxSettingsSecrets(keystoreSecretBox(alias = "rdest_settings_${store.lowercase()}_v1")) }
