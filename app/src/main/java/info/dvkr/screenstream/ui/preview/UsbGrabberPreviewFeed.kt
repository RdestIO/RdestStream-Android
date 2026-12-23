package info.dvkr.screenstream.ui.preview

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.view.Surface
import androidx.annotation.MainThread
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.ui.preview.UsbGrabberPreviewViewModel.State
import info.dvkr.screenstream.ui.tabs.stream.usbGrabberChanges
import info.dvkr.screenstream.usbgrabber.UsbGrabberError
import info.dvkr.screenstream.usbgrabber.UsbGrabberException
import info.dvkr.screenstream.usbgrabber.UsbGrabberPermission
import info.dvkr.screenstream.usbgrabber.UsbGrabberResolution
import info.dvkr.screenstream.usbgrabber.UsbGrabberSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/**
 * What one preview shows of the USB grabber, and the [UsbGrabberSource] handle behind it: while [run] runs, it
 * holds a handle when frames can flow, puts the preview's surface on it, and starts over when the grabber is lost;
 * meanwhile [state] says why there is no picture.
 *
 * The in-app preview (UsbGrabberPreviewViewModel) has one, and the floating window (PreviewWindowService) another:
 * two handles on the one shared camera, so either comes and goes without disturbing the other or a stream. A handle
 * that joins a camera somebody else holds open gets it at once, as it is - no reopen.
 *
 * Never asks for a permission: it opens only a grabber whose CAMERA and USB permissions are already held, so a
 * service can run it too. Main thread only, apart from [state] and [retry].
 */
internal class UsbGrabberPreviewFeed(context: Context) {

    private val appContext = context.applicationContext

    private val _state = MutableStateFlow<State>(State.Idle)
    internal val state: StateFlow<State> = _state.asStateFlow()

    private val retryRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    // Main thread only.
    private var grabber: UsbGrabberSource? = null // Open, frames flowing
    private var surface: Surface? = null // The preview on screen, at most one

    /** Tries again now: after the Allow flow, or a tap on an error. */
    internal fun retry() {
        retryRequests.tryEmit(Unit)
    }

    /** The preview's SurfaceView has a surface: frames go there from now on. */
    @MainThread
    internal fun setSurface(newSurface: Surface) {
        if (surface === newSurface) return
        surface?.let { previous -> grabber?.detachSurface(previous) }
        surface = newSurface
        grabber?.attachSurface(newSurface)
    }

    /** Called from SurfaceHolder.Callback.surfaceDestroyed, so the camera lets go before the surface is gone. */
    @MainThread
    internal fun clearSurface(oldSurface: Surface) {
        if (surface !== oldSurface) return
        surface = null
        grabber?.detachSurface(oldSurface)
    }

    /**
     * Shows the grabber until cancelled: waits for a usable one, opens it, and starts over when it is lost. The
     * resolution is read at every open; it only counts when this open is the one that opens the camera. Back to
     * [State.Idle], the handle closed, once cancelled.
     */
    @MainThread
    internal suspend fun run(preferredResolution: () -> UsbGrabberResolution?) {
        try {
            _state.value = State.Opening
            // An open that failed, or a camera that was lost, is not retried on the same device until it is re-plugged
            // (which gives it a new name) or the user asks: it would only fail the same way, once a second.
            var blockedDevice: String? = null
            while (true) {
                val device = awaitUsableDevice(blockedDevice)
                _state.value = State.Opening
                val source = UsbGrabberSource(appContext)
                val lost = CompletableDeferred<UsbGrabberError>()
                try {
                    val format = source.open(preferredResolution()) { error -> lost.complete(error) }
                    grabber = source
                    surface?.let { source.attachSurface(it) }
                    _state.value = State.Showing(format)
                    val error = lost.await()
                    XLog.i(getLog("run", "Lost: $error"))
                    _state.value = State.Unavailable(error)
                    blockedDevice = device.deviceName
                } catch (cause: CancellationException) {
                    throw cause
                } catch (cause: Throwable) {
                    val error = (cause as? UsbGrabberException)?.error ?: UsbGrabberError.OPEN_FAILED
                    XLog.i(getLog("run", "Open failed: $error ${cause.message}"))
                    _state.value = State.Unavailable(error)
                    if (error == UsbGrabberError.OPEN_FAILED || error == UsbGrabberError.DISCONNECTED) blockedDevice = device.deviceName
                } finally {
                    if (grabber === source) grabber = null
                    // Takes this preview's surface off the camera; the camera itself stays open while anyone else uses it.
                    source.close()
                }
            }
        } finally {
            _state.value = State.Idle
        }
    }

    /**
     * The grabber once it can be opened: attached, CAMERA and the USB permission held, and not [blockedDevice].
     * Meanwhile the state says why not. Re-checked on plug/unplug, once a second, and on [retry].
     */
    private suspend fun awaitUsableDevice(blockedDevice: String?): UsbDevice {
        var blocked = blockedDevice
        val usbManager = appContext.getSystemService(UsbManager::class.java)
        return merge(usbGrabberChanges(appContext).map { false }, retryRequests.map { true })
            .map { isRetry ->
                if (isRetry) blocked = null
                val device = UsbGrabberSource.findDevice(appContext)
                when {
                    device == null -> {
                        blocked = null
                        _state.value = State.Unavailable(UsbGrabberError.NO_DEVICE)
                        null
                    }

                    UsbGrabberPermission.hasCameraPermission(appContext).not() -> {
                        _state.value = State.Unavailable(UsbGrabberError.CAMERA_PERMISSION_MISSING)
                        null
                    }

                    runCatching { usbManager?.hasPermission(device) }.getOrNull() != true -> {
                        _state.value = State.Unavailable(UsbGrabberError.USB_PERMISSION_DENIED)
                        null
                    }

                    // The error that blocked it stays on screen.
                    device.deviceName == blocked -> null

                    else -> device
                }
            }
            .flowOn(Dispatchers.IO)
            .filterNotNull()
            .first()
    }
}
