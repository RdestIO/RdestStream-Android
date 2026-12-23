package info.dvkr.screenstream.rtsp.settings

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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.uuid.Uuid

/**
 * The server address carries the publish credentials, so it is kept sealed with [secrets] under [SEALED_SERVER_ADDRESS]; releases up to
 * 1.14.1 kept it in clear text under [RtspSettings.Key.SERVER_ADDRESS], which the first read of the file moves. While the key cannot be
 * used, the address reads as the default with [RtspSettings.Data.serverAddressReadable] false, and [updateData] writes nothing and returns false.
 */
internal class RtspSettingsImpl(
    secrets: SettingsSecrets,
    private val coroutineScope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    produceFile: () -> File
) : RtspSettings {

    constructor(context: Context, secrets: SettingsSecrets) :
            this(secrets, produceFile = { context.preferencesDataStoreFile(FILE_NAME) }) // Sync name with backup config

    private val serverAddress = SealedSetting(RtspSettings.Key.SERVER_ADDRESS, SEALED_SERVER_ADDRESS, secrets)

    private val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler { ex -> XLog.e(ex); emptyPreferences() },
        migrations = listOf(serverAddress.migration { XLog.w(getLog("migrate", "Server address stays in clear text until the key can be used"), it) }),
        scope = coroutineScope,
        produceFile = produceFile
    )

    // Published through the holder, as in AppSettingsImpl: `loaded` separates "not read yet" from the stored values.
    private val holder: SettingsStateHolder<RtspSettings.Data> = SettingsStateHolder(RtspSettings.Data())

    override val data: StateFlow<RtspSettings.Data> = holder.data

    override val loaded: StateFlow<Boolean> = holder.loaded

    init {
        dataStore.data
            .map { preferences ->
                try {
                    preferences.toRtspSettings()
                } catch (cause: SecretsUnavailableException) {
                    XLog.e(this@RtspSettingsImpl.getLog("read", "Server address not readable now"), cause)
                    preferences.toRtspSettings(address = { RtspSettings.Default.SERVER_ADDRESS }).copy(serverAddressReadable = false)
                }
            }
            .catch { cause ->
                XLog.e(this@RtspSettingsImpl.getLog("getCatching"), cause)
                if (cause is IOException) emit(RtspSettings.Data()) else throw cause
            }
            .onEach { data -> holder.publish(data) }
            .launchIn(coroutineScope)

        coroutineScope.launch {
            dataStore.edit { preferences ->
                if (preferences[RtspSettings.Key.ONVIF_DEVICE_ID].isNullOrBlank()) {
                    preferences[RtspSettings.Key.ONVIF_DEVICE_ID] = Uuid.random().toString()
                }
            }
        }
    }

    override suspend fun updateData(transform: RtspSettings.Data.() -> RtspSettings.Data): Boolean = withContext(NonCancellable + Dispatchers.IO) {
        try {
            edit(transform)
            true
        } catch (cause: SecretsUnavailableException) {
            XLog.e(this@RtspSettingsImpl.getLog("updateData", "Not written: the key cannot be used now"), cause)
            false
        }
    }

    private suspend fun edit(transform: RtspSettings.Data.() -> RtspSettings.Data) {
        dataStore.edit { preferences ->
            val newSettings = transform.invoke(preferences.toRtspSettings())

            preferences.apply {
                clear()

                if (newSettings.keepAwake != RtspSettings.Default.KEEP_AWAKE)
                    set(RtspSettings.Key.KEEP_AWAKE, newSettings.keepAwake)

                if (newSettings.stopOnSleep != RtspSettings.Default.STOP_ON_SLEEP)
                    set(RtspSettings.Key.STOP_ON_SLEEP, newSettings.stopOnSleep)

                if (newSettings.stopOnConfigurationChange != RtspSettings.Default.STOP_ON_CONFIGURATION_CHANGE)
                    set(RtspSettings.Key.STOP_ON_CONFIGURATION_CHANGE, newSettings.stopOnConfigurationChange)


                serverAddress.write(this, newSettings.serverAddress)

                if (newSettings.clientProtocol != RtspSettings.Default.CLIENT_PROTOCOL)
                    set(RtspSettings.Key.CLIENT_PROTOCOL, newSettings.clientProtocol.name)

                if (newSettings.serverProtocol != RtspSettings.Default.SERVER_PROTOCOL)
                    set(RtspSettings.Key.SERVER_PROTOCOL, newSettings.serverProtocol.name)

                // MODE is not written: the app offers no RTSP server mode (see toRtspSettings).

                if (newSettings.videoCodecAutoSelect != RtspSettings.Default.VIDEO_CODEC_AUTO_SELECT)
                    set(RtspSettings.Key.VIDEO_CODEC_AUTO_SELECT, newSettings.videoCodecAutoSelect)

                if (newSettings.videoCodec != RtspSettings.Default.VIDEO_CODEC)
                    set(RtspSettings.Key.VIDEO_CODEC, newSettings.videoCodec)

                if (newSettings.videoResizeFactor != RtspSettings.Default.VIDEO_RESIZE_FACTOR) {
                    set(RtspSettings.Key.VIDEO_RESIZE_FACTOR, newSettings.videoResizeFactor)
                }

                if (newSettings.videoFps != RtspSettings.Default.VIDEO_FPS)
                    set(RtspSettings.Key.VIDEO_FPS, newSettings.videoFps)

                if (newSettings.videoBitrateBits != RtspSettings.Default.VIDEO_BITRATE)
                    set(RtspSettings.Key.VIDEO_BITRATE, newSettings.videoBitrateBits)


                if (newSettings.audioCodecAutoSelect != RtspSettings.Default.AUDIO_CODEC_AUTO_SELECT)
                    set(RtspSettings.Key.AUDIO_CODEC_AUTO_SELECT, newSettings.audioCodecAutoSelect)

                if (newSettings.audioCodec != RtspSettings.Default.AUDIO_CODEC)
                    set(RtspSettings.Key.AUDIO_CODEC, newSettings.audioCodec)

                if (newSettings.audioBitrateBits != RtspSettings.Default.AUDIO_BITRATE)
                    set(RtspSettings.Key.AUDIO_BITRATE, newSettings.audioBitrateBits)

                if (newSettings.enableMic != RtspSettings.Default.ENABLE_MIC)
                    set(RtspSettings.Key.ENABLE_MIC, newSettings.enableMic)

                if (newSettings.muteMic != RtspSettings.Default.MUTE_MIC)
                    set(RtspSettings.Key.MUTE_MIC, newSettings.muteMic)

                if (newSettings.volumeMic != RtspSettings.Default.VOLUME_MIC)
                    set(RtspSettings.Key.VOLUME_MIC, newSettings.volumeMic)

                if (newSettings.enableDeviceAudio != RtspSettings.Default.ENABLE_DEVICE_AUDIO)
                    set(RtspSettings.Key.ENABLE_DEVICE_AUDIO, newSettings.enableDeviceAudio)

                if (newSettings.muteDeviceAudio != RtspSettings.Default.MUTE_DEVICE_AUDIO)
                    set(RtspSettings.Key.MUTE_DEVICE_AUDIO, newSettings.muteDeviceAudio)

                if (newSettings.volumeDeviceAudio != RtspSettings.Default.VOLUME_DEVICE_AUDIO)
                    set(RtspSettings.Key.VOLUME_DEVICE_AUDIO, newSettings.volumeDeviceAudio)

                if (newSettings.stereoAudio != RtspSettings.Default.STEREO_AUDIO)
                    set(RtspSettings.Key.STEREO_AUDIO, newSettings.stereoAudio)

                if (newSettings.audioEchoCanceller != RtspSettings.Default.AUDIO_ECHO_CANCELLER)
                    set(RtspSettings.Key.AUDIO_ECHO_CANCELLER, newSettings.audioEchoCanceller)

                if (newSettings.audioNoiseSuppressor != RtspSettings.Default.AUDIO_NOISE_SUPPRESSOR)
                    set(RtspSettings.Key.AUDIO_NOISE_SUPPRESSOR, newSettings.audioNoiseSuppressor)

                if (newSettings.interfaceFilter != RtspSettings.Default.INTERFACE_FILTER)
                    set(RtspSettings.Key.INTERFACE_FILTER, newSettings.interfaceFilter)

                if (newSettings.addressFilter != RtspSettings.Default.ADDRESS_FILTER)
                    set(RtspSettings.Key.ADDRESS_FILTER, newSettings.addressFilter)

                if (newSettings.enableIPv4 != RtspSettings.Default.ENABLE_IPV4)
                    set(RtspSettings.Key.ENABLE_IPV4, newSettings.enableIPv4)

                if (newSettings.enableIPv6 != RtspSettings.Default.ENABLE_IPV6)
                    set(RtspSettings.Key.ENABLE_IPV6, newSettings.enableIPv6)

                if (newSettings.serverPort != RtspSettings.Default.SERVER_PORT)
                    set(RtspSettings.Key.SERVER_PORT, newSettings.serverPort)

                if (newSettings.serverPath != RtspSettings.Default.SERVER_PATH)
                    set(RtspSettings.Key.SERVER_PATH, newSettings.serverPath)

                if (newSettings.onvifDiscoveryEnabled != RtspSettings.Default.ONVIF_DISCOVERY_ENABLED)
                    set(RtspSettings.Key.ONVIF_DISCOVERY_ENABLED, newSettings.onvifDiscoveryEnabled)

                if (newSettings.onvifDeviceId != RtspSettings.Default.ONVIF_DEVICE_ID)
                    set(RtspSettings.Key.ONVIF_DEVICE_ID, newSettings.onvifDeviceId)
            }
        }
    }

    private fun Preferences.toRtspSettings(address: (Preferences) -> String = serverAddress::read): RtspSettings.Data = RtspSettings.Data(
        keepAwake = this[RtspSettings.Key.KEEP_AWAKE] ?: RtspSettings.Default.KEEP_AWAKE,
        stopOnSleep = this[RtspSettings.Key.STOP_ON_SLEEP] ?: RtspSettings.Default.STOP_ON_SLEEP,
        stopOnConfigurationChange = this[RtspSettings.Key.STOP_ON_CONFIGURATION_CHANGE] ?: RtspSettings.Default.STOP_ON_CONFIGURATION_CHANGE,

        serverAddress = address(this),
        clientProtocol = runCatching {
            this[RtspSettings.Key.CLIENT_PROTOCOL]?.uppercase()?.let { RtspSettings.Values.ProtocolPolicy.valueOf(it) }
        }.getOrNull() ?: RtspSettings.Default.CLIENT_PROTOCOL,
        serverProtocol = runCatching {
            this[RtspSettings.Key.SERVER_PROTOCOL]?.uppercase()?.let { RtspSettings.Values.ProtocolPolicy.valueOf(it) }
        }.getOrNull() ?: RtspSettings.Default.SERVER_PROTOCOL,
        // Always CLIENT: the app publishes to its server only. A SERVER stored by an older release is ignored and dropped by the next write;
        // the server internals stay for now.
        mode = RtspSettings.Values.Mode.CLIENT,

        videoCodecAutoSelect = this[RtspSettings.Key.VIDEO_CODEC_AUTO_SELECT] ?: RtspSettings.Default.VIDEO_CODEC_AUTO_SELECT,
        videoCodec = this[RtspSettings.Key.VIDEO_CODEC] ?: RtspSettings.Default.VIDEO_CODEC,
        videoResizeFactor = this[RtspSettings.Key.VIDEO_RESIZE_FACTOR] ?: RtspSettings.Default.VIDEO_RESIZE_FACTOR,
        videoFps = this[RtspSettings.Key.VIDEO_FPS] ?: RtspSettings.Default.VIDEO_FPS,
        videoBitrateBits = this[RtspSettings.Key.VIDEO_BITRATE] ?: RtspSettings.Default.VIDEO_BITRATE,

        audioCodecAutoSelect = this[RtspSettings.Key.AUDIO_CODEC_AUTO_SELECT] ?: RtspSettings.Default.AUDIO_CODEC_AUTO_SELECT,
        audioCodec = this[RtspSettings.Key.AUDIO_CODEC] ?: RtspSettings.Default.AUDIO_CODEC,
        audioBitrateBits = this[RtspSettings.Key.AUDIO_BITRATE] ?: RtspSettings.Default.AUDIO_BITRATE,
        enableMic = this[RtspSettings.Key.ENABLE_MIC] ?: RtspSettings.Default.ENABLE_MIC,
        muteMic = this[RtspSettings.Key.MUTE_MIC] ?: RtspSettings.Default.MUTE_MIC,
        volumeMic = this[RtspSettings.Key.VOLUME_MIC] ?: RtspSettings.Default.VOLUME_MIC,
        enableDeviceAudio = this[RtspSettings.Key.ENABLE_DEVICE_AUDIO] ?: RtspSettings.Default.ENABLE_DEVICE_AUDIO,
        muteDeviceAudio = this[RtspSettings.Key.MUTE_DEVICE_AUDIO] ?: RtspSettings.Default.MUTE_DEVICE_AUDIO,
        volumeDeviceAudio = this[RtspSettings.Key.VOLUME_DEVICE_AUDIO] ?: RtspSettings.Default.VOLUME_DEVICE_AUDIO,
        stereoAudio = this[RtspSettings.Key.STEREO_AUDIO] ?: RtspSettings.Default.STEREO_AUDIO,
        audioEchoCanceller = this[RtspSettings.Key.AUDIO_ECHO_CANCELLER] ?: RtspSettings.Default.AUDIO_ECHO_CANCELLER,
        audioNoiseSuppressor = this[RtspSettings.Key.AUDIO_NOISE_SUPPRESSOR] ?: RtspSettings.Default.AUDIO_NOISE_SUPPRESSOR,

        interfaceFilter = this[RtspSettings.Key.INTERFACE_FILTER] ?: RtspSettings.Default.INTERFACE_FILTER,
        addressFilter = this[RtspSettings.Key.ADDRESS_FILTER] ?: RtspSettings.Default.ADDRESS_FILTER,
        enableIPv4 = this[RtspSettings.Key.ENABLE_IPV4] ?: RtspSettings.Default.ENABLE_IPV4,
        enableIPv6 = this[RtspSettings.Key.ENABLE_IPV6] ?: RtspSettings.Default.ENABLE_IPV6,
        serverPort = this[RtspSettings.Key.SERVER_PORT] ?: RtspSettings.Default.SERVER_PORT,
        serverPath = this[RtspSettings.Key.SERVER_PATH] ?: RtspSettings.Default.SERVER_PATH,
        onvifDiscoveryEnabled = this[RtspSettings.Key.ONVIF_DISCOVERY_ENABLED] ?: RtspSettings.Default.ONVIF_DISCOVERY_ENABLED,
        onvifDeviceId = this[RtspSettings.Key.ONVIF_DEVICE_ID] ?: RtspSettings.Default.ONVIF_DEVICE_ID,
    )

    internal companion object {
        internal const val FILE_NAME: String = "RTSP_settings"
        internal val SEALED_SERVER_ADDRESS: Preferences.Key<String> = stringPreferencesKey("SERVER_ADDRESS_SEALED")
    }
}
