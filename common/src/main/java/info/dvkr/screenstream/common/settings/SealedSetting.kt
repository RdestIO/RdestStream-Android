package info.dvkr.screenstream.common.settings

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences

/**
 * Seals the secrets a settings store writes to its file: the device token and the publish credentials. :app implements it with a key in
 * the Android Keystore, one per store; the stores of :rtsp and :webrtc get theirs through Koin ([SettingsSecretsFactory]).
 */
public interface SettingsSecrets {
    /** [plain], sealed, as text. Throws [SecretsUnavailableException] when the key cannot be used now. */
    public fun seal(plain: String): String

    /** Null when [sealed] is not a record of this key. Throws [SecretsUnavailableException] when the key cannot be used now. */
    public fun open(sealed: String): String?
}

/** [SettingsSecrets] of the store named [store]; each store has its own key, so a key replaced for one store leaves the others readable. */
public fun interface SettingsSecretsFactory {
    public fun forStore(store: String): SettingsSecrets
}

/** The key could not be loaded or used, so whether a record is good is unknown: the stored record stays as it is. */
public class SecretsUnavailableException(cause: Throwable) : Exception("settings key unavailable: ${cause.javaClass.simpleName}", cause)

/**
 * One secret of a Preferences file, kept under [sealedKey] sealed with [secrets]. [plainKey] is where releases up to 1.14.1 kept it in
 * clear text: [migration] moves it on the first read of the file, and [read] still finds it while the key cannot be used for the move.
 */
public class SealedSetting(
    private val plainKey: Preferences.Key<String>,
    private val sealedKey: Preferences.Key<String>,
    private val secrets: SettingsSecrets
) {

    /** "" when nothing is stored, and when the sealed record is not one of this key. Throws [SecretsUnavailableException]. */
    public fun read(preferences: Preferences): String {
        val sealed = preferences[sealedKey]
        return if (sealed != null) secrets.open(sealed).orEmpty() else preferences[plainKey].orEmpty()
    }

    /** Stores [value] sealed and drops the clear-text key; "" removes both. Throws [SecretsUnavailableException]. */
    public fun write(preferences: MutablePreferences, value: String) {
        preferences.remove(plainKey)
        if (value.isEmpty()) preferences.remove(sealedKey) else preferences[sealedKey] = secrets.seal(value)
    }

    /**
     * For the store's DataStore. A sealed value already stored wins over a clear-text one. While the key cannot be used, the clear-text
     * value stays for the next start and [onUnavailable] is told.
     */
    public fun migration(onUnavailable: (SecretsUnavailableException) -> Unit = {}): DataMigration<Preferences> =
        object : DataMigration<Preferences> {
            override suspend fun shouldMigrate(currentData: Preferences): Boolean = currentData.contains(plainKey)

            override suspend fun migrate(currentData: Preferences): Preferences {
                val plain = currentData[plainKey].orEmpty()
                val sealed = if (plain.isEmpty() || currentData.contains(sealedKey)) null else try {
                    secrets.seal(plain)
                } catch (cause: SecretsUnavailableException) {
                    onUnavailable(cause)
                    return currentData
                }
                return currentData.toMutablePreferences().apply {
                    remove(plainKey)
                    if (sealed != null) set(sealedKey, sealed)
                }.toPreferences()
            }

            override suspend fun cleanUp(): Unit = Unit
        }
}
