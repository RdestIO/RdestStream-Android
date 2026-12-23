package info.dvkr.screenstream.auth

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.io.encoding.Base64

@Serializable
internal data class Session(
    val serverBaseUrl: String,
    val clientId: String,
    val endpoints: OidcEndpoints,
    val accessToken: String,
    val accessExpiresAtMs: Long,
    val accessLifetimeMs: Long,
    val refreshToken: String?,
    val displayName: String?
) {
    override fun toString(): String =
        "Session(serverBaseUrl=$serverBaseUrl, clientId=$clientId, issuer=${endpoints.issuer}, accessExpiresAtMs=$accessExpiresAtMs, " +
                "accessLifetimeMs=$accessLifetimeMs, hasRefreshToken=${refreshToken != null})"
}

@Serializable
internal data class PendingLogin(
    val serverBaseUrl: String,
    val clientId: String,
    val endpoints: OidcEndpoints,
    val state: String,
    val codeVerifier: String,
    val createdAtMs: Long
) {
    override fun toString(): String = "PendingLogin(serverBaseUrl=$serverBaseUrl, clientId=$clientId, issuer=${endpoints.issuer}, createdAtMs=$createdAtMs)"
}

@Serializable
internal data class StoredAuth(val session: Session? = null, val pending: PendingLogin? = null)

/** One [StoredAuth] in [dataStore] under [KEY]: base64 of the [box]-sealed JSON. */
internal class AuthStore(private val dataStore: DataStore<Preferences>, private val box: SecretBox) {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * An empty [StoredAuth] when there is no record or the file cannot be read; a record that does not open or parse is removed.
     * Throws [KeyUnavailableException] when the key cannot be used now; the record is kept.
     */
    suspend fun read(): StoredAuth {
        val encoded = try {
            dataStore.data.first()[KEY]
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            XLog.w(getLog("read", "Session file not readable: ${cause.javaClass.simpleName}"))
            return StoredAuth()
        }
        if (encoded == null) return StoredAuth()
        decode(encoded)?.let { return it }

        val removed = try {
            dataStore.edit { if (it[KEY] == encoded) it.remove(KEY) }
            true
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            false
        }
        XLog.w(getLog("read", if (removed) "Unreadable session record removed" else "Unreadable session record not removed"))
        return StoredAuth()
    }

    /** Throws when the record cannot be sealed or written. */
    suspend fun write(value: StoredAuth) {
        if (value == StoredAuth()) {
            dataStore.edit { it.remove(KEY) }
            return
        }
        val plain = json.encodeToString(StoredAuth.serializer(), value).encodeToByteArray()
        val encoded = Base64.Default.encode(withContext(Dispatchers.IO) { box.seal(plain) })
        dataStore.edit { it[KEY] = encoded }
    }

    // A parsing exception may quote the decrypted JSON, so it is dropped.
    private suspend fun decode(encoded: String): StoredAuth? = try {
        val plain = withContext(Dispatchers.IO) { box.open(Base64.Default.decode(encoded)) }
        plain?.let { json.decodeFromString(StoredAuth.serializer(), it.decodeToString()) }
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: KeyUnavailableException) {
        XLog.w(getLog("read", "Session record kept: ${cause.message}"))
        throw cause
    } catch (cause: Exception) {
        null
    }

    companion object {
        val KEY: Preferences.Key<String> = stringPreferencesKey("AUTH")

        /** `auth_session` is outside the backup rules. Neither the file nor the Keystore is touched before the first [read] or [write]. */
        fun create(context: Context): AuthStore =
            AuthStore(dataStore(CoroutineScope(SupervisorJob() + Dispatchers.IO)) { context.preferencesDataStoreFile("auth_session") }, keystoreSecretBox())

        fun dataStore(scope: CoroutineScope, produceFile: () -> File): DataStore<Preferences> =
            PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { XLog.w(getLog("dataStore", "Damaged session file replaced")); emptyPreferences() },
                scope = scope,
                produceFile = produceFile
            )
    }
}
