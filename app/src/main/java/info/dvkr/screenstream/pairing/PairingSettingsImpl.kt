package info.dvkr.screenstream.pairing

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
import info.dvkr.screenstream.common.settings.SealedSetting
import info.dvkr.screenstream.common.settings.SecretsUnavailableException
import info.dvkr.screenstream.common.settings.SettingsSecrets
import info.dvkr.screenstream.common.settings.SettingsStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * The device token is kept sealed with [secrets] under [SEALED_DEVICE_TOKEN]; releases up to 1.14.1 kept it in clear text under
 * [PairingSettings.Key.DEVICE_TOKEN], which the first read of the file moves. While the key cannot be used, nothing is published, so
 * [loaded] stays false instead of reporting an unpaired device, and [updateData] writes nothing and returns false. A read the key failed
 * is tried again after [retryDelayMs] of the attempt (1 s, doubling, at most a minute).
 */
internal class PairingSettingsImpl(
    secrets: SettingsSecrets,
    scope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    private val retryDelayMs: (attempt: Long) -> Long = { attempt -> (1_000L shl attempt.coerceAtMost(6).toInt()).coerceAtMost(60_000L) },
    produceFile: () -> File
) : PairingSettings {

    constructor(context: Context, secrets: SettingsSecrets) :
            this(secrets, produceFile = { context.preferencesDataStoreFile(FILE_NAME) }) // Sync name with backup config

    private val deviceToken = SealedSetting(PairingSettings.Key.DEVICE_TOKEN, SEALED_DEVICE_TOKEN, secrets)

    private val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler { ex -> XLog.e(ex); emptyPreferences() },
        migrations = listOf(deviceToken.migration { XLog.w(getLog("migrate", "Device token stays in clear text until the key can be used"), it) }),
        scope = scope,
        produceFile = produceFile
    )

    // Same shape as AppSettingsImpl: eagerly collected, but published through the holder so `loaded`
    // separates "DataStore has not answered yet" from "the device really is unpaired".
    private val holder: SettingsStateHolder<PairingSettings.Data> = SettingsStateHolder(PairingSettings.Data())

    override val data: StateFlow<PairingSettings.Data> = holder.data

    override val loaded: StateFlow<Boolean> = holder.loaded

    init {
        dataStore.data
            .map { preferences -> preferences.toPairingSettings() }
            .retryWhen { cause, attempt ->
                if (cause !is SecretsUnavailableException) return@retryWhen false
                XLog.e(this@PairingSettingsImpl.getLog("read", "Device token not readable now, attempt ${attempt + 1}"), cause)
                delay(retryDelayMs(attempt))
                true
            }
            .catch { cause ->
                XLog.e(this@PairingSettingsImpl.getLog("getCatching"), cause)
                if (cause is IOException) emit(PairingSettings.Data()) else throw cause
            }
            .onEach { data -> holder.publish(data) }
            .launchIn(scope)
    }

    override suspend fun updateData(transform: PairingSettings.Data.() -> PairingSettings.Data): Boolean =
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                dataStore.edit { preferences ->
                    val newSettings = transform.invoke(preferences.toPairingSettings())

                    preferences.apply {
                        clear()

                        if (newSettings.serverBaseUrl != PairingSettings.Default.SERVER_BASE_URL)
                            set(PairingSettings.Key.SERVER_BASE_URL, newSettings.serverBaseUrl)

                        deviceToken.write(this, newSettings.deviceToken)

                        if (newSettings.streamName != PairingSettings.Default.STREAM_NAME)
                            set(PairingSettings.Key.STREAM_NAME, newSettings.streamName)

                        if (newSettings.streamPath != PairingSettings.Default.STREAM_PATH)
                            set(PairingSettings.Key.STREAM_PATH, newSettings.streamPath)

                        if (newSettings.pairedAt != PairingSettings.Default.PAIRED_AT)
                            set(PairingSettings.Key.PAIRED_AT, newSettings.pairedAt)

                        if (newSettings.streamId != PairingSettings.Default.STREAM_ID)
                            set(PairingSettings.Key.STREAM_ID, newSettings.streamId)
                    }
                }
                true
            } catch (cause: SecretsUnavailableException) {
                XLog.e(this@PairingSettingsImpl.getLog("updateData", "Not written: the key cannot be used now"), cause)
                false
            }
        }

    private fun Preferences.toPairingSettings(): PairingSettings.Data = PairingSettings.Data(
        serverBaseUrl = this[PairingSettings.Key.SERVER_BASE_URL] ?: PairingSettings.Default.SERVER_BASE_URL,
        deviceToken = deviceToken.read(this),
        streamName = this[PairingSettings.Key.STREAM_NAME] ?: PairingSettings.Default.STREAM_NAME,
        streamPath = this[PairingSettings.Key.STREAM_PATH] ?: PairingSettings.Default.STREAM_PATH,
        pairedAt = this[PairingSettings.Key.PAIRED_AT] ?: PairingSettings.Default.PAIRED_AT,
        streamId = this[PairingSettings.Key.STREAM_ID] ?: PairingSettings.Default.STREAM_ID,
    )

    internal companion object {
        internal const val FILE_NAME: String = "pairing_settings"
        internal val SEALED_DEVICE_TOKEN: Preferences.Key<String> = stringPreferencesKey("DEVICE_TOKEN_SEALED")
    }
}
