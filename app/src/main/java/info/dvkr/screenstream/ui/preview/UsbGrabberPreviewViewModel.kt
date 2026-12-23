package info.dvkr.screenstream.ui.preview

import android.content.Context
import android.view.Surface
import androidx.annotation.MainThread
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.settings.awaitLoaded
import info.dvkr.screenstream.usbgrabber.UsbGrabberError
import info.dvkr.screenstream.usbgrabber.UsbGrabberFormat
import info.dvkr.screenstream.usbgrabber.UsbGrabberResolution
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

/**
 * The on-screen preview of the USB grabber: one [UsbGrabberSource][info.dvkr.screenstream.usbgrabber.UsbGrabberSource]
 * handle, held through a [UsbGrabberPreviewFeed] while a preview is on screen.
 *
 * The camera is shared with the streams and with the floating window (see UsbGrabberSource), so the preview neither
 * starts nor stops anything they use: it joins the camera one of them already has open, or opens it itself, and its
 * close only takes the preview's surface away - the camera is released when nobody else uses it either. Nor does it
 * depend on the stream's video source: it shows the grabber with the screen selected too.
 *
 * The handle is held while at least one preview is shown and the activity is started ([addUser]/[removeUser]),
 * and let go [RELEASE_GRACE] after the last one goes. The grace covers the moments a preview is replaced by
 * another: the inline one by the full-screen one, and the activity recreated to turn landscape - the view model
 * survives that, and the camera stays open through it.
 *
 * Main thread only, apart from the state flows.
 */
@Stable
internal class UsbGrabberPreviewViewModel(
    context: Context,
    private val appSettings: AppSettings,
    private val savedStateHandle: SavedStateHandle
) : ViewModel(), FullScreenOrientation {

    internal sealed interface State {
        /** Nobody looks. */
        data object Idle : State

        data object Opening : State

        @Immutable
        data class Showing(val format: UsbGrabberFormat) : State

        /** Why there is no picture. The permission errors are solved by the Allow flow; the rest by the device. */
        @Immutable
        data class Unavailable(val error: UsbGrabberError) : State {
            val needsAccess: Boolean
                get() = error == UsbGrabberError.CAMERA_PERMISSION_MISSING || error == UsbGrabberError.USB_PERMISSION_DENIED
        }
    }

    private companion object {
        private val RELEASE_GRACE = 2.seconds
        private val SETTINGS_LOAD_TIMEOUT = 5.seconds
        private const val KEY_FULL_SCREEN = "usbGrabberPreviewFullScreen"
        private const val KEY_INLINE = "usbGrabberPreviewInline"
        private const val KEY_ORIENTATION = "usbGrabberPreviewOrientation"
    }

    private val feed = UsbGrabberPreviewFeed(context)

    internal val state: StateFlow<State> = feed.state

    // In the saved state: the full screen survives the activity's recreation for landscape, and a process death.
    internal val fullScreen: StateFlow<Boolean> = savedStateHandle.getStateFlow(KEY_FULL_SCREEN, false)

    // The small preview on the Stream tab, off until asked for. Kept for as long as this activity lives (tab
    // switches, rotation), never written to the settings: a new start of the app begins without it.
    internal val inline: StateFlow<Boolean> = savedStateHandle.getStateFlow(KEY_INLINE, false)

    /** The activity's requested orientation from before the full screen, to restore on its way out. */
    override var orientationBeforeFullScreen: Int?
        get() = savedStateHandle[KEY_ORIENTATION]
        set(value) {
            savedStateHandle[KEY_ORIENTATION] = value
        }

    private val users = MutableStateFlow(0)

    init {
        viewModelScope.launch {
            // The resolution is a setting: opening on the defaults would reopen the camera once the real one loads.
            appSettings.awaitLoaded(SETTINGS_LOAD_TIMEOUT)
            combine(wantedFlow(), preferredResolutionFlow()) { wanted, preferred -> wanted to preferred }
                .collectLatest { (wanted, preferred) ->
                    // Cancelled when unwanted, which closes the handle and goes back to Idle.
                    if (wanted) feed.run { preferred }
                }
        }
    }

    internal fun openFullScreen() {
        savedStateHandle[KEY_FULL_SCREEN] = true
    }

    internal fun closeFullScreen() {
        savedStateHandle[KEY_FULL_SCREEN] = false
    }

    internal fun toggleInline() {
        savedStateHandle[KEY_INLINE] = inline.value.not()
    }

    /** A preview is on screen, in a started activity. */
    @MainThread
    internal fun addUser() = users.update { it + 1 }

    @MainThread
    internal fun removeUser() = users.update { (it - 1).coerceAtLeast(0) }

    /** Tries again now: after the Allow flow, or a tap on an error. */
    internal fun retry() = feed.retry()

    /** The preview's SurfaceView has a surface: frames go there from now on. */
    @MainThread
    internal fun setSurface(newSurface: Surface) = feed.setSurface(newSurface)

    /** Called from SurfaceHolder.Callback.surfaceDestroyed, so the camera lets go before the surface is gone. */
    @MainThread
    internal fun clearSurface(oldSurface: Surface) = feed.clearSurface(oldSurface)

    // Wanted while anyone looks; unwanted only after the grace, and not at all when someone looks again before it ends.
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun wantedFlow() = users
        .map { it > 0 }
        .distinctUntilChanged()
        .transformLatest { wanted ->
            if (wanted.not()) delay(RELEASE_GRACE)
            emit(wanted)
        }
        .distinctUntilChanged()

    // The camera follows the user's resolution when the preview is what opens it; whoever has it open already wins.
    private fun preferredResolutionFlow() = appSettings.data
        .map { UsbGrabberResolution.parse(it.usbGrabberResolution) }
        .distinctUntilChanged()
}
