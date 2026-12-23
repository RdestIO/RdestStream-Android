package info.dvkr.screenstream.common.settings

import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.Immutable
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import info.dvkr.screenstream.common.module.StreamingModule
import kotlinx.coroutines.flow.StateFlow

public interface AppSettings : LoadableSettings {

    public object Key {
        public val STREAMING_MODULE: Preferences.Key<String> = stringPreferencesKey("STREAMING_MODULE")
        public val NIGHT_MODE: Preferences.Key<Int> = intPreferencesKey("NIGHT_MODE")
        public val DYNAMIC_THEME: Preferences.Key<Boolean> = booleanPreferencesKey("DYNAMIC_THEME")
        public val SCREEN_CAPTURE_EDUCATION_COMPLETED: Preferences.Key<Boolean> = booleanPreferencesKey("SCREEN_CAPTURE_EDUCATION_COMPLETED")
        public val FLOATING_BUTTON_ENABLED: Preferences.Key<Boolean> = booleanPreferencesKey("FLOATING_BUTTON_ENABLED")
        public val FLOATING_BUTTON_X: Preferences.Key<Int> = intPreferencesKey("FLOATING_BUTTON_X")
        public val FLOATING_BUTTON_Y: Preferences.Key<Int> = intPreferencesKey("FLOATING_BUTTON_Y")
        public val FLOATING_MIC_BUTTON_X: Preferences.Key<Int> = intPreferencesKey("FLOATING_MIC_BUTTON_X")
        public val FLOATING_MIC_BUTTON_Y: Preferences.Key<Int> = intPreferencesKey("FLOATING_MIC_BUTTON_Y")
        public val FLOATING_MIC_BUTTON_ENABLED: Preferences.Key<Boolean> = booleanPreferencesKey("FLOATING_MIC_BUTTON_ENABLED")
        public val DEBUG_OPTIONS_ENABLED: Preferences.Key<Boolean> = booleanPreferencesKey("DEBUG_OPTIONS_ENABLED")
        public val LOW_LATENCY_MODE: Preferences.Key<Boolean> = booleanPreferencesKey("LOW_LATENCY_MODE")
        public val LAST_UPDATE_CHECK_AT: Preferences.Key<Long> = longPreferencesKey("LAST_UPDATE_CHECK_AT")
        public val VIDEO_SOURCE: Preferences.Key<String> = stringPreferencesKey("VIDEO_SOURCE")
        public val USB_GRABBER_RESOLUTION: Preferences.Key<String> = stringPreferencesKey("USB_GRABBER_RESOLUTION")
        public val USB_GRABBER_WINDOW_X: Preferences.Key<Int> = intPreferencesKey("USB_GRABBER_WINDOW_X")
        public val USB_GRABBER_WINDOW_Y: Preferences.Key<Int> = intPreferencesKey("USB_GRABBER_WINDOW_Y")
        public val USB_GRABBER_WINDOW_WIDTH: Preferences.Key<Int> = intPreferencesKey("USB_GRABBER_WINDOW_WIDTH")
        public val USB_GRABBER_WINDOW_AREA_WIDTH: Preferences.Key<Int> = intPreferencesKey("USB_GRABBER_WINDOW_AREA_WIDTH")
        public val USB_GRABBER_WINDOW_AREA_HEIGHT: Preferences.Key<Int> = intPreferencesKey("USB_GRABBER_WINDOW_AREA_HEIGHT")
        public val RECORDING_FOLDER_URI: Preferences.Key<String> = stringPreferencesKey("RECORDING_FOLDER_URI")
        public val FLOATING_REC_BUTTON_ENABLED: Preferences.Key<Boolean> = booleanPreferencesKey("FLOATING_REC_BUTTON_ENABLED")
        public val FLOATING_REC_BUTTON_X: Preferences.Key<Int> = intPreferencesKey("FLOATING_REC_BUTTON_X")
        public val FLOATING_REC_BUTTON_Y: Preferences.Key<Int> = intPreferencesKey("FLOATING_REC_BUTTON_Y")
        public val RECORDING_UPLOAD_MODE: Preferences.Key<String> = stringPreferencesKey("RECORDING_UPLOAD_MODE")
        public val STREAM_PREVIEW_WINDOW_X: Preferences.Key<Int> = intPreferencesKey("STREAM_PREVIEW_WINDOW_X")
        public val STREAM_PREVIEW_WINDOW_Y: Preferences.Key<Int> = intPreferencesKey("STREAM_PREVIEW_WINDOW_Y")
        public val STREAM_PREVIEW_WINDOW_WIDTH: Preferences.Key<Int> = intPreferencesKey("STREAM_PREVIEW_WINDOW_WIDTH")
        public val STREAM_PREVIEW_WINDOW_AREA_WIDTH: Preferences.Key<Int> = intPreferencesKey("STREAM_PREVIEW_WINDOW_AREA_WIDTH")
        public val STREAM_PREVIEW_WINDOW_AREA_HEIGHT: Preferences.Key<Int> = intPreferencesKey("STREAM_PREVIEW_WINDOW_AREA_HEIGHT")
        public val PREVIEW_VIEWS_SELECTED: Preferences.Key<Boolean> = booleanPreferencesKey("PREVIEW_VIEWS_SELECTED")
    }

    public object Default {
        public val STREAMING_MODULE: StreamingModule.Id = StreamingModule.Id("_NONE_")
        public const val NIGHT_MODE: Int = AppCompatDelegate.MODE_NIGHT_UNSPECIFIED
        public const val DYNAMIC_THEME: Boolean = false
        public const val SCREEN_CAPTURE_EDUCATION_COMPLETED: Boolean = false
        public const val FLOATING_BUTTON_ENABLED: Boolean = false
        public const val FLOATING_BUTTON_X: Int = -1
        public const val FLOATING_BUTTON_Y: Int = -1
        public const val FLOATING_MIC_BUTTON_X: Int = -1
        public const val FLOATING_MIC_BUTTON_Y: Int = -1
        public const val FLOATING_MIC_BUTTON_ENABLED: Boolean = true
        public const val DEBUG_OPTIONS_ENABLED: Boolean = false
        // Default ON: the primary use case is streaming over weak GSM/cellular where latency matters most.
        public const val LOW_LATENCY_MODE: Boolean = true

        // System.currentTimeMillis() of the last COMPLETED automatic/manual update check (success or
        // failure alike - the interval means "at most one check per 24 h", not "one success"). 0 = never
        // checked, which UpdatePolicy.isCheckDue reads as due.
        public const val LAST_UPDATE_CHECK_AT: Long = 0L

        public val VIDEO_SOURCE: VideoSourceType = VideoSourceType.SCREEN

        // The USB grabber's capture size: empty = automatic, otherwise "WIDTHxHEIGHT" (UsbGrabberResolution in
        // :usbgrabber parses and formats it). Read when a stream starts; a size the grabber does not offer means automatic.
        public const val USB_GRABBER_RESOLUTION: String = ""

        // Where the floating window with the grabber's picture was last left, in pixels, as the bubble's position is.
        // -1 = never placed. Only the width is kept: the height follows the picture's shape. The area is the one it was left
        // in (the screen without the system bars), which its place counts in; -1 for a place saved before 1.12.0.
        public const val USB_GRABBER_WINDOW_X: Int = -1
        public const val USB_GRABBER_WINDOW_Y: Int = -1
        public const val USB_GRABBER_WINDOW_WIDTH: Int = -1
        public const val USB_GRABBER_WINDOW_AREA_WIDTH: Int = -1
        public const val USB_GRABBER_WINDOW_AREA_HEIGHT: Int = -1

        // The SAF tree (ACTION_OPEN_DOCUMENT_TREE) local recordings are written to; empty = none chosen, and recording
        // does not start. The URI is only usable while its persisted permission exists (app_settings is backed up,
        // the permission is not).
        public const val RECORDING_FOLDER_URI: String = ""
        public const val FLOATING_REC_BUTTON_ENABLED: Boolean = false
        public const val FLOATING_REC_BUTTON_X: Int = -1
        public const val FLOATING_REC_BUTTON_Y: Int = -1

        // When finished recordings are uploaded; manual until the user opts in to automatic uploads.
        public val RECORDING_UPLOAD_MODE: UploadMode = UploadMode.MANUAL

        // The stream preview's floating window, kept apart from the grabber's: -1 = never placed; the height follows the picture.
        // The area is the one it was left in (the screen without the system bars), which its place counts in.
        public const val STREAM_PREVIEW_WINDOW_X: Int = -1
        public const val STREAM_PREVIEW_WINDOW_Y: Int = -1
        public const val STREAM_PREVIEW_WINDOW_WIDTH: Int = -1
        public const val STREAM_PREVIEW_WINDOW_AREA_WIDTH: Int = -1
        public const val STREAM_PREVIEW_WINDOW_AREA_HEIGHT: Int = -1

        public const val PREVIEW_VIEWS_SELECTED: Boolean = false
    }

    @Immutable
    public data class Data(
        public val streamingModule: StreamingModule.Id = Default.STREAMING_MODULE,
        public val nightMode: Int = Default.NIGHT_MODE,
        public val dynamicTheme: Boolean = Default.DYNAMIC_THEME,
        public val screenCaptureEducationCompleted: Boolean = Default.SCREEN_CAPTURE_EDUCATION_COMPLETED,
        public val floatingButtonEnabled: Boolean = Default.FLOATING_BUTTON_ENABLED,
        public val floatingButtonX: Int = Default.FLOATING_BUTTON_X,
        public val floatingButtonY: Int = Default.FLOATING_BUTTON_Y,
        public val floatingMicButtonX: Int = Default.FLOATING_MIC_BUTTON_X,
        public val floatingMicButtonY: Int = Default.FLOATING_MIC_BUTTON_Y,
        public val floatingMicButtonEnabled: Boolean = Default.FLOATING_MIC_BUTTON_ENABLED,
        public val debugOptionsEnabled: Boolean = Default.DEBUG_OPTIONS_ENABLED,
        public val lowLatencyMode: Boolean = Default.LOW_LATENCY_MODE,
        public val lastUpdateCheckAt: Long = Default.LAST_UPDATE_CHECK_AT,
        public val videoSource: VideoSourceType = Default.VIDEO_SOURCE,
        public val usbGrabberResolution: String = Default.USB_GRABBER_RESOLUTION,
        public val usbGrabberWindowX: Int = Default.USB_GRABBER_WINDOW_X,
        public val usbGrabberWindowY: Int = Default.USB_GRABBER_WINDOW_Y,
        public val usbGrabberWindowWidth: Int = Default.USB_GRABBER_WINDOW_WIDTH,
        public val usbGrabberWindowAreaWidth: Int = Default.USB_GRABBER_WINDOW_AREA_WIDTH,
        public val usbGrabberWindowAreaHeight: Int = Default.USB_GRABBER_WINDOW_AREA_HEIGHT,
        public val recordingFolderUri: String = Default.RECORDING_FOLDER_URI,
        public val floatingRecButtonEnabled: Boolean = Default.FLOATING_REC_BUTTON_ENABLED,
        public val floatingRecButtonX: Int = Default.FLOATING_REC_BUTTON_X,
        public val floatingRecButtonY: Int = Default.FLOATING_REC_BUTTON_Y,
        public val recordingUploadMode: UploadMode = Default.RECORDING_UPLOAD_MODE,
        public val streamPreviewWindowX: Int = Default.STREAM_PREVIEW_WINDOW_X,
        public val streamPreviewWindowY: Int = Default.STREAM_PREVIEW_WINDOW_Y,
        public val streamPreviewWindowWidth: Int = Default.STREAM_PREVIEW_WINDOW_WIDTH,
        public val streamPreviewWindowAreaWidth: Int = Default.STREAM_PREVIEW_WINDOW_AREA_WIDTH,
        public val streamPreviewWindowAreaHeight: Int = Default.STREAM_PREVIEW_WINDOW_AREA_HEIGHT,
        public val previewViewsSelected: Boolean = Default.PREVIEW_VIEWS_SELECTED,
    ) {
        /**
         * The stream button (with its mic button) and the record button are switched separately; the overlay
         * service runs while at least one of them is on.
         */
        public val anyFloatingButtonEnabled: Boolean
            get() = floatingButtonEnabled || floatingRecButtonEnabled
    }

    public val data: StateFlow<Data>

    /**
     * `false` until DataStore has read `app_settings` from disk, so [data] is still [Default].
     * A component that runs at process start (see the BOOT_COMPLETED receiver) MUST wait for this
     * before it decides anything from [data]; see [LoadableSettings].
     */
    override val loaded: StateFlow<Boolean>

    public suspend fun updateData(transform: Data.() -> Data)
}
