package info.dvkr.screenstream.webrtc.internal

import android.view.Surface
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.usbgrabber.UsbGrabberSource
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper

/**
 * USB grabber capturer: the opened [UsbGrabberSource] renders its frames into a Surface over this
 * capturer's SurfaceTextureHelper texture, and the helper hands the texture frames to the VideoSource -
 * the same texture path [ScreenCapturerAndroid] uses, with the grabber in place of the VirtualDisplay.
 * Nothing is registered on the helper thread, so no path here ever waits for WebRtcProjectionManager's
 * lock. Owns [source] from [startCapture] on: [stopCapture] (or a failed start) closes it.
 */
internal class UsbGrabberCapturer(
    private val surfaceTextureHelper: SurfaceTextureHelper,
    private val source: UsbGrabberSource
) : LocalVideoCapturer {

    private var capturerObserver: CapturerObserver? = null
    private var captureSurface: Surface? = null
    private var isDisposed: Boolean = false
    private var isReleased: Boolean = false

    /** false == not started; everything this capturer owns, [source] included, is already released. */
    @Synchronized
    internal fun startCapture(width: Int, height: Int, capturerObserver: CapturerObserver): Boolean {
        checkNotDisposed()
        return try {
            // The helper drops every frame until it knows the size, and it also sizes the producer's buffers.
            surfaceTextureHelper.setTextureSize(width, height)
            val surface = Surface(surfaceTextureHelper.surfaceTexture)
            captureSurface = surface
            this.capturerObserver = capturerObserver
            capturerObserver.onCapturerStarted(true)
            surfaceTextureHelper.startListening { frame -> capturerObserver.onFrameCaptured(frame) }
            source.attachSurface(surface)
            true
        } catch (cause: Throwable) {
            XLog.w(getLog("startCapture", "Failed: ${cause.message}"), cause)
            release()
            false
        }
    }

    @Synchronized
    override fun stopCapture() {
        checkNotDisposed()
        release()
    }

    @Synchronized
    override fun dispose() {
        isDisposed = true
    }

    /**
     * Release order: stop listening, detach the Surface, close the source, release the Surface, dispose
     * the helper. Listening goes first so no frame reaches the VideoSource after onCapturerStopped; the
     * grabber lets go of the Surface before it is released; the helper and its SurfaceTexture go last,
     * once nothing can render into them.
     *
     * Unlike ScreenCapturerAndroid.stopCapture this runs on the CALLER's thread, not inside an
     * invokeAtFrontUninterruptibly block: nothing here needs the helper thread - stopListening() and
     * dispose() hop to it themselves - and detachSurface()/close() never block, they only post to the main
     * thread and return. So this ORDERS the requests, it does not wait for them: the library applies the
     * detach and the release later, on its own threads, usually after the Surface and the SurfaceTexture
     * below are gone. UVCAndroid 1.0.13 tolerates that: its renderer's EGL calls on an abandoned surface
     * (makeCurrent, swap, destroy) return error codes and log, and a failed draw or add is caught. A
     * concurrent onLost is harmless: it only posts to the service queue, and detach/close on a device that
     * is already gone must not take the teardown down with it.
     */
    private fun release() {
        if (isReleased) return
        isReleased = true

        surfaceTextureHelper.stopListening()
        capturerObserver?.onCapturerStopped()
        capturerObserver = null

        captureSurface?.let { surface ->
            runCatching { source.detachSurface(surface) }
                .onFailure { XLog.w(getLog("release", "detachSurface failed: ${it.message}"), it) }
        }
        source.close()
        captureSurface?.release()
        captureSurface = null

        surfaceTextureHelper.dispose()
    }

    private fun checkNotDisposed() {
        if (isDisposed) throw RuntimeException("Capturer is disposed.")
    }
}
