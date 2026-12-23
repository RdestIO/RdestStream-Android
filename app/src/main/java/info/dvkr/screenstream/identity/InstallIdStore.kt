package info.dvkr.screenstream.identity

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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

/** The random installation id, created once in its own DataStore file. */
internal class InstallIdStore(private val dataStore: DataStore<Preferences>, private val scope: CoroutineScope) {

    @Volatile
    private var cached: String? = null
    private val mutex = Mutex()

    /** A canonical lower-case UUID; throws [java.io.IOException] when the file can be neither read nor written. A failure is not cached. */
    suspend fun get(): String = cached ?: mutex.withLock {
        cached ?: dataStore.edit { preferences ->
            if (!isCanonicalUuid(preferences[KEY])) preferences[KEY] = UUID.randomUUID().toString()
        }[KEY]!!.also { cached = it }
    }

    fun prefetch() {
        scope.launch {
            runCatching { get() }.onFailure { cause ->
                if (cause !is CancellationException) XLog.w(this@InstallIdStore.getLog("prefetch", "No install id"), cause)
            }
        }
    }

    companion object {
        val KEY: Preferences.Key<String> = stringPreferencesKey("INSTALL_ID")

        /** `install_id` is outside the backup rules, so it does not leave the phone. */
        fun create(context: Context): InstallIdStore {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            return InstallIdStore(dataStore(scope) { context.preferencesDataStoreFile("install_id") }, scope)
        }

        fun dataStore(scope: CoroutineScope, produceFile: () -> File): DataStore<Preferences> =
            PreferenceDataStoreFactory.create(
                corruptionHandler = ReplaceFileCorruptionHandler { XLog.e(it); emptyPreferences() },
                scope = scope,
                produceFile = produceFile
            )

        fun isCanonicalUuid(value: String?): Boolean =
            value != null && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
    }
}
