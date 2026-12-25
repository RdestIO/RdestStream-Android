package info.dvkr.screenstream.webrtc.internal

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Build
import android.view.Surface
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.ThreadUtils

/**
 * Screen capturer that drives a [MediaProjection] created and owned externally (by the common
 * ProjectionCoordinator / foreground service). Unlike org.webrtc.ScreenCapturerAndroid it does NOT
 * create or stop the MediaProjection itself, so it is safe to use alongside ProjectionCoordinator's
 * projection lifecycle. Ported from the reference ScreenStream WebRTC module, which follows org.webrtc.ScreenCapturerAndroid:
 * Copyright 2016 The WebRTC project authors, BSD 3-Clause License (licenses/webrtc/webrtc/LICENSE).
 */
internal class ScreenCapturerAndroid(
    private val surfaceTextureHelper: SurfaceTextureHelper,
    private val mediaProjectionCallback: MediaProjection.Callback,
    private val onCaptureFatal: (Throwable) -> Unit
) : LocalVideoCapturer {

    private var mediaProjection: MediaProjection? = null
    private lateinit var capturerObserver: CapturerObserver
    private var virtualDisplay: VirtualDisplay? = null
    private var isDisposed: Boolean = false
    private var width: Int = 0
    private var height: Int = 0
    private var captureSurface: Surface? = null

    @Synchronized
    internal fun startCapture(
        mediaProjection: MediaProjection,
        width: Int,
        height: Int,
        capturerObserver: CapturerObserver,
        isStartupStillValid: () -> Boolean
    ): Boolean {
        checkNotDisposed()
        if (!isStartupStillValid()) {
            XLog.i(getLog("startCapture", "Startup already invalidated. Ignoring capture start."))
            return false
        }
        this.mediaProjection = mediaProjection
        this.capturerObserver = capturerObserver
        this.width = width
        this.height = height

        mediaProjection.registerCallback(mediaProjectionCallback, surfaceTextureHelper.handler)
        surfaceTextureHelper.setTextureSize(width, height)
        captureSurface?.release()
        captureSurface = Surface(surfaceTextureHelper.surfaceTexture)
        virtualDisplay = createVirtualDisplay()
        if (virtualDisplay == null || !isStartupStillValid()) {
            val reason = if (virtualDisplay == null) "virtualDisplay is null" else "startup invalidated"
            XLog.i(getLog("startCapture", "$reason. Capture start failed."))
            virtualDisplay?.release()
            virtualDisplay = null
            mediaProjection.unregisterCallback(mediaProjectionCallback)
            this.mediaProjection = null
            captureSurface?.release()
            captureSurface = null
            surfaceTextureHelper.dispose()
            return false
        }
        capturerObserver.onCapturerStarted(true)
        surfaceTextureHelper.startListening { frame -> capturerObserver.onFrameCaptured(frame) }
        return true
    }

    @Synchronized
    override fun stopCapture() {
        checkNotDisposed()
        ThreadUtils.invokeAtFrontUninterruptibly(surfaceTextureHelper.handler) {
            surfaceTextureHelper.stopListening()
            surfaceTextureHelper.dispose()
            capturerObserver.onCapturerStopped()

            virtualDisplay?.release()
            virtualDisplay = null
            mediaProjection?.unregisterCallback(mediaProjectionCallback)
            mediaProjection = null
            captureSurface?.release()
            captureSurface = null
        }
    }

    /**
     * Returns whether the capture now runs at [width] x [height].
     *
     * Below API 34 the VirtualDisplay is released and recreated: on API 30 that is the only path that gave a correct
     * picture after growing (spike B, B4: 9 of 9; `surface = null` + `resize` left the picture in a quarter of the
     * frame after 5 of 9 grows). API 34+ allows one VirtualDisplay per projection, so it is resized in place there;
     * that branch has not been run on a device. Before the recording, only API 34+ ever reached this function
     * (from onCapturedContentResize), so the threshold moved from S without changing a stream that does not record.
     */
    @Synchronized
    internal fun changeCaptureFormat(width: Int, height: Int): Boolean {
        checkNotDisposed()
        if (width <= 0 || height <= 0) {
            XLog.e(
                getLog("changeCaptureFormat", "Invalid size: $width x $height. Ignoring."),
                IllegalArgumentException("Invalid capture size: $width x $height")
            )
            return false
        }
        val sizeChanged = this.width != width || this.height != height
        if (!sizeChanged) {
            XLog.v(getLog("changeCaptureFormat", "Same size. Ignoring reconfigure"))
            return virtualDisplay != null
        }
        this.width = width
        this.height = height
        if (virtualDisplay != null) {
            ThreadUtils.invokeAtFrontUninterruptibly(surfaceTextureHelper.handler) {
                surfaceTextureHelper.setTextureSize(width, height)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    virtualDisplay!!.resize(width, height, 400)
                    val newSurface = Surface(surfaceTextureHelper.surfaceTexture)
                    virtualDisplay!!.surface = newSurface
                    captureSurface?.release()
                    captureSurface = newSurface
                } else {
                    virtualDisplay!!.release()
                    virtualDisplay = createVirtualDisplay()
                    if (virtualDisplay == null) {
                        val cause = IllegalStateException("changeCaptureFormat: virtualDisplay recreation failed")
                        XLog.e(getLog("changeCaptureFormat", cause.message), cause)
                        onCaptureFatal(cause)
                        return@invokeAtFrontUninterruptibly
                    }
                }
            }
        }
        return virtualDisplay != null
    }

    @Synchronized
    override fun dispose() {
        isDisposed = true
    }

    private fun checkNotDisposed() {
        if (isDisposed) throw RuntimeException("Capturer is disposed.")
    }

    private fun createVirtualDisplay(): VirtualDisplay? = mediaProjection?.createVirtualDisplay(
        "WebRTC_ScreenCapture", width, height, 400,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
        captureSurface ?: Surface(surfaceTextureHelper.surfaceTexture).also { captureSurface = it }, null, null
    )
}
