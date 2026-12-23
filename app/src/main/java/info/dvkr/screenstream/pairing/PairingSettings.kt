package info.dvkr.screenstream.pairing

import androidx.compose.runtime.Immutable
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import info.dvkr.screenstream.common.settings.LoadableSettings
import kotlinx.coroutines.flow.StateFlow

public interface PairingSettings : LoadableSettings {

    public object Key {
        public val SERVER_BASE_URL: Preferences.Key<String> = stringPreferencesKey("SERVER_BASE_URL")
        public val DEVICE_TOKEN: Preferences.Key<String> = stringPreferencesKey("DEVICE_TOKEN")
        public val STREAM_NAME: Preferences.Key<String> = stringPreferencesKey("STREAM_NAME")
        public val STREAM_PATH: Preferences.Key<String> = stringPreferencesKey("STREAM_PATH")
        public val PAIRED_AT: Preferences.Key<Long> = longPreferencesKey("PAIRED_AT")
        public val STREAM_ID: Preferences.Key<String> = stringPreferencesKey("STREAM_ID")
    }

    public object Default {
        // No server is built in: the address comes from the pairing screen or a pairing QR code.
        public const val SERVER_BASE_URL: String = ""
        public const val DEVICE_TOKEN: String = ""
        public const val STREAM_NAME: String = ""
        public const val STREAM_PATH: String = ""
        public const val PAIRED_AT: Long = 0L
        public const val STREAM_ID: String = ""
    }

    @Immutable
    public data class Data(
        public val serverBaseUrl: String = Default.SERVER_BASE_URL,
        public val deviceToken: String = Default.DEVICE_TOKEN,
        public val streamName: String = Default.STREAM_NAME,
        public val streamPath: String = Default.STREAM_PATH,
        public val pairedAt: Long = Default.PAIRED_AT,
        public val streamId: String = Default.STREAM_ID,
    )

    public val data: StateFlow<Data>

    /**
     * `false` until DataStore has read `pairing_settings` from disk, so [data] still says "not paired"
     * ([Default.DEVICE_TOKEN] is blank) no matter what is stored. Anything that runs at process start
     * (see the BOOT_COMPLETED receiver) MUST wait for this before deciding the device is unpaired.
     */
    override val loaded: StateFlow<Boolean>

    /** `false` when nothing was written because the store's key cannot be used now; the stored values stay as they were. */
    public suspend fun updateData(transform: Data.() -> Data): Boolean
}

/**
 * The server this device is paired with, or null while it is unpaired. [PairingSettings.Data.serverBaseUrl] alone is not that: unpairing
 * keeps the address of the last server that accepted a PIN.
 */
internal fun PairingSettings.Data.pairedServer(): String? = serverBaseUrl.takeIf { deviceToken.isNotBlank() && it.isNotBlank() }
