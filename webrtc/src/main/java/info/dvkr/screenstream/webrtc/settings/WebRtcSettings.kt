package info.dvkr.screenstream.webrtc.settings

import androidx.compose.runtime.Immutable
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.StateFlow

public interface WebRtcSettings {

    public object Key {
        public val WHIP_URL: Preferences.Key<String> = stringPreferencesKey("WHIP_URL")
        public val USERNAME: Preferences.Key<String> = stringPreferencesKey("USERNAME")
        public val PASSWORD: Preferences.Key<String> = stringPreferencesKey("PASSWORD")

        public val ENABLE_MIC: Preferences.Key<Boolean> = booleanPreferencesKey("ENABLE_MIC")
        public val MUTE_MIC: Preferences.Key<Boolean> = booleanPreferencesKey("MUTE_MIC")

        public val VIDEO_RESIZE_FACTOR: Preferences.Key<Float> = floatPreferencesKey("VIDEO_RESIZE_FACTOR")
        public val VIDEO_FPS: Preferences.Key<Int> = intPreferencesKey("VIDEO_FPS")
        public val VIDEO_BITRATE: Preferences.Key<Int> = intPreferencesKey("VIDEO_BITRATE")

        public val KEEP_AWAKE: Preferences.Key<Boolean> = booleanPreferencesKey("KEEP_AWAKE")
        public val STOP_ON_SLEEP: Preferences.Key<Boolean> = booleanPreferencesKey("STOP_ON_SLEEP")
    }

    public object Default {
        public const val WHIP_URL: String = ""
        public const val USERNAME: String = ""
        public const val PASSWORD: String = ""

        public const val ENABLE_MIC: Boolean = false
        public const val MUTE_MIC: Boolean = false

        // Screen capture is at the device resolution (e.g. 1080x2160); encoding that full-res at 30fps/6Mbps
        // overloads the phone encoder and any real uplink → stutter + growing delay. Halve the resolution and
        // cap bitrate to sane values; WebRTC's congestion control adapts down from here as needed.
        public const val VIDEO_RESIZE_FACTOR: Float = 50F
        public const val VIDEO_FPS: Int = 30
        public const val VIDEO_BITRATE: Int = 3000 * 1000

        public const val KEEP_AWAKE: Boolean = true
        public const val STOP_ON_SLEEP: Boolean = false
    }

    @Immutable
    public data class Data(
        public val whipUrl: String = Default.WHIP_URL,
        public val username: String = Default.USERNAME,
        public val password: String = Default.PASSWORD,

        public val enableMic: Boolean = Default.ENABLE_MIC,
        public val muteMic: Boolean = Default.MUTE_MIC,

        public val videoResizeFactor: Float = Default.VIDEO_RESIZE_FACTOR,
        public val videoFps: Int = Default.VIDEO_FPS,
        public val videoBitrateBits: Int = Default.VIDEO_BITRATE,

        public val keepAwake: Boolean = Default.KEEP_AWAKE,
        public val stopOnSleep: Boolean = Default.STOP_ON_SLEEP,
    )

    public val data: StateFlow<Data>

    /** `false` when nothing was written because the store's key cannot be used now; the stored values stay as they were. */
    public suspend fun updateData(transform: Data.() -> Data): Boolean
}
