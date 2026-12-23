package info.dvkr.screenstream.common.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStoreFile
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.StreamingModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import java.io.IOException

internal class AppSettingsImpl(context: Context) : AppSettings {

    private val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler { ex -> XLog.e(ex); emptyPreferences() },
        produceFile = { context.preferencesDataStoreFile("app_settings") } // Sync name with backup config
    )

    // Eagerly collected below, exactly as the previous stateIn(SharingStarted.Eagerly) was, but the
    // collector publishes through the holder so `loaded` can tell "still the defaults" apart from
    // "this is what is on disk". Plain stateIn cannot: its initial value is indistinguishable from a
    // first real emission that happens to equal the defaults.
    private val holder: SettingsStateHolder<AppSettings.Data> = SettingsStateHolder(AppSettings.Data())

    override val data: StateFlow<AppSettings.Data> = holder.data

    override val loaded: StateFlow<Boolean> = holder.loaded

    init {
        dataStore.data
            .map { preferences -> preferences.toAppSettings() }
            .catch { cause ->
                XLog.e(this@AppSettingsImpl.getLog("getCatching"), cause)
                // An unreadable file is still a definitive answer ("nothing usable is stored"), so the
                // defaults it emits count as loaded - otherwise every waiter would hang until its timeout.
                if (cause is IOException) emit(AppSettings.Data()) else throw cause
            }
            .onEach { data -> holder.publish(data) }
            .launchIn(CoroutineScope(Dispatchers.IO))
    }

    override suspend fun updateData(transform: AppSettings.Data.() -> AppSettings.Data) = withContext(NonCancellable + Dispatchers.IO) {
        dataStore.edit { preferences ->
            val newSettings = transform.invoke(preferences.toAppSettings())

            preferences.apply {
                clear()

                if (newSettings.streamingModule.value != AppSettings.Default.STREAMING_MODULE.value)
                    set(AppSettings.Key.STREAMING_MODULE, newSettings.streamingModule.value)

                if (newSettings.nightMode != AppSettings.Default.NIGHT_MODE)
                    set(AppSettings.Key.NIGHT_MODE, newSettings.nightMode)

                if (newSettings.dynamicTheme != AppSettings.Default.DYNAMIC_THEME)
                    set(AppSettings.Key.DYNAMIC_THEME, newSettings.dynamicTheme)

                if (newSettings.screenCaptureEducationCompleted != AppSettings.Default.SCREEN_CAPTURE_EDUCATION_COMPLETED)
                    set(AppSettings.Key.SCREEN_CAPTURE_EDUCATION_COMPLETED, newSettings.screenCaptureEducationCompleted)

                if (newSettings.floatingButtonEnabled != AppSettings.Default.FLOATING_BUTTON_ENABLED)
                    set(AppSettings.Key.FLOATING_BUTTON_ENABLED, newSettings.floatingButtonEnabled)

                if (newSettings.floatingButtonX != AppSettings.Default.FLOATING_BUTTON_X)
                    set(AppSettings.Key.FLOATING_BUTTON_X, newSettings.floatingButtonX)

                if (newSettings.floatingButtonY != AppSettings.Default.FLOATING_BUTTON_Y)
                    set(AppSettings.Key.FLOATING_BUTTON_Y, newSettings.floatingButtonY)

                if (newSettings.floatingMicButtonX != AppSettings.Default.FLOATING_MIC_BUTTON_X)
                    set(AppSettings.Key.FLOATING_MIC_BUTTON_X, newSettings.floatingMicButtonX)

                if (newSettings.floatingMicButtonY != AppSettings.Default.FLOATING_MIC_BUTTON_Y)
                    set(AppSettings.Key.FLOATING_MIC_BUTTON_Y, newSettings.floatingMicButtonY)

                if (newSettings.floatingMicButtonEnabled != AppSettings.Default.FLOATING_MIC_BUTTON_ENABLED)
                    set(AppSettings.Key.FLOATING_MIC_BUTTON_ENABLED, newSettings.floatingMicButtonEnabled)

                if (newSettings.debugOptionsEnabled != AppSettings.Default.DEBUG_OPTIONS_ENABLED)
                    set(AppSettings.Key.DEBUG_OPTIONS_ENABLED, newSettings.debugOptionsEnabled)

                if (newSettings.lowLatencyMode != AppSettings.Default.LOW_LATENCY_MODE)
                    set(AppSettings.Key.LOW_LATENCY_MODE, newSettings.lowLatencyMode)

                if (newSettings.lastUpdateCheckAt != AppSettings.Default.LAST_UPDATE_CHECK_AT)
                    set(AppSettings.Key.LAST_UPDATE_CHECK_AT, newSettings.lastUpdateCheckAt)

                if (newSettings.videoSource != AppSettings.Default.VIDEO_SOURCE)
                    set(AppSettings.Key.VIDEO_SOURCE, newSettings.videoSource.name)

                if (newSettings.usbGrabberResolution != AppSettings.Default.USB_GRABBER_RESOLUTION)
                    set(AppSettings.Key.USB_GRABBER_RESOLUTION, newSettings.usbGrabberResolution)

                if (newSettings.usbGrabberWindowX != AppSettings.Default.USB_GRABBER_WINDOW_X)
                    set(AppSettings.Key.USB_GRABBER_WINDOW_X, newSettings.usbGrabberWindowX)

                if (newSettings.usbGrabberWindowY != AppSettings.Default.USB_GRABBER_WINDOW_Y)
                    set(AppSettings.Key.USB_GRABBER_WINDOW_Y, newSettings.usbGrabberWindowY)

                if (newSettings.usbGrabberWindowWidth != AppSettings.Default.USB_GRABBER_WINDOW_WIDTH)
                    set(AppSettings.Key.USB_GRABBER_WINDOW_WIDTH, newSettings.usbGrabberWindowWidth)

                if (newSettings.usbGrabberWindowAreaWidth != AppSettings.Default.USB_GRABBER_WINDOW_AREA_WIDTH)
                    set(AppSettings.Key.USB_GRABBER_WINDOW_AREA_WIDTH, newSettings.usbGrabberWindowAreaWidth)

                if (newSettings.usbGrabberWindowAreaHeight != AppSettings.Default.USB_GRABBER_WINDOW_AREA_HEIGHT)
                    set(AppSettings.Key.USB_GRABBER_WINDOW_AREA_HEIGHT, newSettings.usbGrabberWindowAreaHeight)

                if (newSettings.recordingFolderUri != AppSettings.Default.RECORDING_FOLDER_URI)
                    set(AppSettings.Key.RECORDING_FOLDER_URI, newSettings.recordingFolderUri)

                if (newSettings.floatingRecButtonEnabled != AppSettings.Default.FLOATING_REC_BUTTON_ENABLED)
                    set(AppSettings.Key.FLOATING_REC_BUTTON_ENABLED, newSettings.floatingRecButtonEnabled)

                if (newSettings.floatingRecButtonX != AppSettings.Default.FLOATING_REC_BUTTON_X)
                    set(AppSettings.Key.FLOATING_REC_BUTTON_X, newSettings.floatingRecButtonX)

                if (newSettings.floatingRecButtonY != AppSettings.Default.FLOATING_REC_BUTTON_Y)
                    set(AppSettings.Key.FLOATING_REC_BUTTON_Y, newSettings.floatingRecButtonY)

                if (newSettings.recordingUploadMode != AppSettings.Default.RECORDING_UPLOAD_MODE)
                    set(AppSettings.Key.RECORDING_UPLOAD_MODE, newSettings.recordingUploadMode.name)

                if (newSettings.streamPreviewWindowX != AppSettings.Default.STREAM_PREVIEW_WINDOW_X)
                    set(AppSettings.Key.STREAM_PREVIEW_WINDOW_X, newSettings.streamPreviewWindowX)

                if (newSettings.streamPreviewWindowY != AppSettings.Default.STREAM_PREVIEW_WINDOW_Y)
                    set(AppSettings.Key.STREAM_PREVIEW_WINDOW_Y, newSettings.streamPreviewWindowY)

                if (newSettings.streamPreviewWindowWidth != AppSettings.Default.STREAM_PREVIEW_WINDOW_WIDTH)
                    set(AppSettings.Key.STREAM_PREVIEW_WINDOW_WIDTH, newSettings.streamPreviewWindowWidth)

                if (newSettings.streamPreviewWindowAreaWidth != AppSettings.Default.STREAM_PREVIEW_WINDOW_AREA_WIDTH)
                    set(AppSettings.Key.STREAM_PREVIEW_WINDOW_AREA_WIDTH, newSettings.streamPreviewWindowAreaWidth)

                if (newSettings.streamPreviewWindowAreaHeight != AppSettings.Default.STREAM_PREVIEW_WINDOW_AREA_HEIGHT)
                    set(AppSettings.Key.STREAM_PREVIEW_WINDOW_AREA_HEIGHT, newSettings.streamPreviewWindowAreaHeight)

                if (newSettings.previewViewsSelected != AppSettings.Default.PREVIEW_VIEWS_SELECTED)
                    set(AppSettings.Key.PREVIEW_VIEWS_SELECTED, newSettings.previewViewsSelected)
            }
        }
        Unit
    }

    private fun Preferences.toAppSettings(): AppSettings.Data = AppSettings.Data(
        streamingModule = StreamingModule.Id(this[AppSettings.Key.STREAMING_MODULE] ?: AppSettings.Default.STREAMING_MODULE.value),
        nightMode = this[AppSettings.Key.NIGHT_MODE] ?: AppSettings.Default.NIGHT_MODE,
        dynamicTheme = this[AppSettings.Key.DYNAMIC_THEME] ?: AppSettings.Default.DYNAMIC_THEME,
        screenCaptureEducationCompleted = this[AppSettings.Key.SCREEN_CAPTURE_EDUCATION_COMPLETED] ?: AppSettings.Default.SCREEN_CAPTURE_EDUCATION_COMPLETED,
        floatingButtonEnabled = this[AppSettings.Key.FLOATING_BUTTON_ENABLED] ?: AppSettings.Default.FLOATING_BUTTON_ENABLED,
        floatingButtonX = this[AppSettings.Key.FLOATING_BUTTON_X] ?: AppSettings.Default.FLOATING_BUTTON_X,
        floatingButtonY = this[AppSettings.Key.FLOATING_BUTTON_Y] ?: AppSettings.Default.FLOATING_BUTTON_Y,
        floatingMicButtonX = this[AppSettings.Key.FLOATING_MIC_BUTTON_X] ?: AppSettings.Default.FLOATING_MIC_BUTTON_X,
        floatingMicButtonY = this[AppSettings.Key.FLOATING_MIC_BUTTON_Y] ?: AppSettings.Default.FLOATING_MIC_BUTTON_Y,
        floatingMicButtonEnabled = this[AppSettings.Key.FLOATING_MIC_BUTTON_ENABLED] ?: AppSettings.Default.FLOATING_MIC_BUTTON_ENABLED,
        debugOptionsEnabled = this[AppSettings.Key.DEBUG_OPTIONS_ENABLED] ?: AppSettings.Default.DEBUG_OPTIONS_ENABLED,
        lowLatencyMode = this[AppSettings.Key.LOW_LATENCY_MODE] ?: AppSettings.Default.LOW_LATENCY_MODE,
        lastUpdateCheckAt = this[AppSettings.Key.LAST_UPDATE_CHECK_AT] ?: AppSettings.Default.LAST_UPDATE_CHECK_AT,
        // An unknown name (a source a later version added, then a downgrade) falls back instead of failing the read.
        videoSource = this[AppSettings.Key.VIDEO_SOURCE]
            ?.let { name -> VideoSourceType.entries.firstOrNull { it.name == name } }
            ?: AppSettings.Default.VIDEO_SOURCE,
        // Stored as written; a malformed value reads as automatic where it is parsed (UsbGrabberResolution.parse).
        usbGrabberResolution = this[AppSettings.Key.USB_GRABBER_RESOLUTION] ?: AppSettings.Default.USB_GRABBER_RESOLUTION,
        usbGrabberWindowX = this[AppSettings.Key.USB_GRABBER_WINDOW_X] ?: AppSettings.Default.USB_GRABBER_WINDOW_X,
        usbGrabberWindowY = this[AppSettings.Key.USB_GRABBER_WINDOW_Y] ?: AppSettings.Default.USB_GRABBER_WINDOW_Y,
        usbGrabberWindowWidth = this[AppSettings.Key.USB_GRABBER_WINDOW_WIDTH] ?: AppSettings.Default.USB_GRABBER_WINDOW_WIDTH,
        usbGrabberWindowAreaWidth = this[AppSettings.Key.USB_GRABBER_WINDOW_AREA_WIDTH] ?: AppSettings.Default.USB_GRABBER_WINDOW_AREA_WIDTH,
        usbGrabberWindowAreaHeight = this[AppSettings.Key.USB_GRABBER_WINDOW_AREA_HEIGHT] ?: AppSettings.Default.USB_GRABBER_WINDOW_AREA_HEIGHT,
        recordingFolderUri = this[AppSettings.Key.RECORDING_FOLDER_URI] ?: AppSettings.Default.RECORDING_FOLDER_URI,
        floatingRecButtonEnabled = this[AppSettings.Key.FLOATING_REC_BUTTON_ENABLED] ?: AppSettings.Default.FLOATING_REC_BUTTON_ENABLED,
        floatingRecButtonX = this[AppSettings.Key.FLOATING_REC_BUTTON_X] ?: AppSettings.Default.FLOATING_REC_BUTTON_X,
        floatingRecButtonY = this[AppSettings.Key.FLOATING_REC_BUTTON_Y] ?: AppSettings.Default.FLOATING_REC_BUTTON_Y,
        recordingUploadMode = UploadMode.fromStored(this[AppSettings.Key.RECORDING_UPLOAD_MODE]),
        streamPreviewWindowX = this[AppSettings.Key.STREAM_PREVIEW_WINDOW_X] ?: AppSettings.Default.STREAM_PREVIEW_WINDOW_X,
        streamPreviewWindowY = this[AppSettings.Key.STREAM_PREVIEW_WINDOW_Y] ?: AppSettings.Default.STREAM_PREVIEW_WINDOW_Y,
        streamPreviewWindowWidth = this[AppSettings.Key.STREAM_PREVIEW_WINDOW_WIDTH] ?: AppSettings.Default.STREAM_PREVIEW_WINDOW_WIDTH,
        streamPreviewWindowAreaWidth = this[AppSettings.Key.STREAM_PREVIEW_WINDOW_AREA_WIDTH] ?: AppSettings.Default.STREAM_PREVIEW_WINDOW_AREA_WIDTH,
        streamPreviewWindowAreaHeight = this[AppSettings.Key.STREAM_PREVIEW_WINDOW_AREA_HEIGHT] ?: AppSettings.Default.STREAM_PREVIEW_WINDOW_AREA_HEIGHT,
        previewViewsSelected = this[AppSettings.Key.PREVIEW_VIEWS_SELECTED] ?: AppSettings.Default.PREVIEW_VIEWS_SELECTED,
    )
}
