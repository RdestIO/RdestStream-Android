package info.dvkr.screenstream.webrtc.settings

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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * The WHIP password is kept sealed with [secrets] under [SEALED_PASSWORD]; releases up to 1.14.1 kept it in clear text under
 * [WebRtcSettings.Key.PASSWORD], which the first read of the file moves. While the key cannot be used, the password reads as empty and
 * [updateData] writes nothing and returns false.
 */
internal class WebRtcSettingsImpl(
    secrets: SettingsSecrets,
    private val coroutineScope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    produceFile: () -> File
) : WebRtcSettings {

    constructor(context: Context, secrets: SettingsSecrets) :
            this(secrets, produceFile = { context.preferencesDataStoreFile(FILE_NAME) }) // Sync name with backup config

    private val password = SealedSetting(WebRtcSettings.Key.PASSWORD, SEALED_PASSWORD, secrets)

    private val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler { ex -> XLog.e(ex); emptyPreferences() },
        migrations = listOf(password.migration { XLog.w(getLog("migrate", "WHIP password stays in clear text until the key can be used"), it) }),
        scope = coroutineScope,
        produceFile = produceFile
    )

    override val data: StateFlow<WebRtcSettings.Data> = dataStore.data
        .map { preferences ->
            try {
                preferences.toWebRtcSettings()
            } catch (cause: SecretsUnavailableException) {
                XLog.e(this@WebRtcSettingsImpl.getLog("read", "WHIP password not readable now"), cause)
                preferences.toWebRtcSettings(readPassword = { WebRtcSettings.Default.PASSWORD })
            }
        }
        .catch { cause ->
            XLog.e(this@WebRtcSettingsImpl.getLog("getCatching"), cause)
            if (cause is IOException) emit(WebRtcSettings.Data()) else throw cause
        }
        .stateIn(
            coroutineScope,
            SharingStarted.WhileSubscribed(stopTimeoutMillis = 5000),
            WebRtcSettings.Data()
        )

    override suspend fun updateData(transform: WebRtcSettings.Data.() -> WebRtcSettings.Data): Boolean = withContext(NonCancellable + Dispatchers.IO) {
        try {
            edit(transform)
            true
        } catch (cause: SecretsUnavailableException) {
            XLog.e(this@WebRtcSettingsImpl.getLog("updateData", "Not written: the key cannot be used now"), cause)
            false
        }
    }

    private suspend fun edit(transform: WebRtcSettings.Data.() -> WebRtcSettings.Data) {
        dataStore.edit { preferences ->
            val newSettings = transform.invoke(preferences.toWebRtcSettings())

            preferences.apply {
                clear()

                if (newSettings.whipUrl != WebRtcSettings.Default.WHIP_URL)
                    set(WebRtcSettings.Key.WHIP_URL, newSettings.whipUrl)

                if (newSettings.username != WebRtcSettings.Default.USERNAME)
                    set(WebRtcSettings.Key.USERNAME, newSettings.username)

                password.write(this, newSettings.password)

                if (newSettings.enableMic != WebRtcSettings.Default.ENABLE_MIC)
                    set(WebRtcSettings.Key.ENABLE_MIC, newSettings.enableMic)

                if (newSettings.muteMic != WebRtcSettings.Default.MUTE_MIC)
                    set(WebRtcSettings.Key.MUTE_MIC, newSettings.muteMic)

                if (newSettings.videoResizeFactor != WebRtcSettings.Default.VIDEO_RESIZE_FACTOR)
                    set(WebRtcSettings.Key.VIDEO_RESIZE_FACTOR, newSettings.videoResizeFactor)

                if (newSettings.videoFps != WebRtcSettings.Default.VIDEO_FPS)
                    set(WebRtcSettings.Key.VIDEO_FPS, newSettings.videoFps)

                if (newSettings.videoBitrateBits != WebRtcSettings.Default.VIDEO_BITRATE)
                    set(WebRtcSettings.Key.VIDEO_BITRATE, newSettings.videoBitrateBits)

                if (newSettings.keepAwake != WebRtcSettings.Default.KEEP_AWAKE)
                    set(WebRtcSettings.Key.KEEP_AWAKE, newSettings.keepAwake)

                if (newSettings.stopOnSleep != WebRtcSettings.Default.STOP_ON_SLEEP)
                    set(WebRtcSettings.Key.STOP_ON_SLEEP, newSettings.stopOnSleep)
            }
        }
    }

    private fun Preferences.toWebRtcSettings(readPassword: (Preferences) -> String = password::read): WebRtcSettings.Data = WebRtcSettings.Data(
        whipUrl = this[WebRtcSettings.Key.WHIP_URL] ?: WebRtcSettings.Default.WHIP_URL,
        username = this[WebRtcSettings.Key.USERNAME] ?: WebRtcSettings.Default.USERNAME,
        password = readPassword(this),
        enableMic = this[WebRtcSettings.Key.ENABLE_MIC] ?: WebRtcSettings.Default.ENABLE_MIC,
        muteMic = this[WebRtcSettings.Key.MUTE_MIC] ?: WebRtcSettings.Default.MUTE_MIC,
        videoResizeFactor = this[WebRtcSettings.Key.VIDEO_RESIZE_FACTOR] ?: WebRtcSettings.Default.VIDEO_RESIZE_FACTOR,
        videoFps = this[WebRtcSettings.Key.VIDEO_FPS] ?: WebRtcSettings.Default.VIDEO_FPS,
        videoBitrateBits = this[WebRtcSettings.Key.VIDEO_BITRATE] ?: WebRtcSettings.Default.VIDEO_BITRATE,
        keepAwake = this[WebRtcSettings.Key.KEEP_AWAKE] ?: WebRtcSettings.Default.KEEP_AWAKE,
        stopOnSleep = this[WebRtcSettings.Key.STOP_ON_SLEEP] ?: WebRtcSettings.Default.STOP_ON_SLEEP,
    )

    internal companion object {
        internal const val FILE_NAME: String = "WebRTC_settings"
        internal val SEALED_PASSWORD: Preferences.Key<String> = stringPreferencesKey("PASSWORD_SEALED")
    }
}
