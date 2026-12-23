package info.dvkr.screenstream.webrtc.internal

import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import org.webrtc.CapturerObserver
import org.webrtc.EglBase
import org.webrtc.GlRectDrawer
import org.webrtc.VideoFrame
import org.webrtc.VideoFrameDrawer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sits between a capturer (screen or USB grabber) and `videoSource.capturerObserver`. Hands every captured frame,
 * unscaled, to the [recorder] first, then gives the VideoSource the stream size: a frame at the full capture size is
 * scaled with `cropAndScale` (texture buffers: only the matrix and the reported size change), every other frame goes
 * through untouched (spike B: `adaptOutputFormat` cannot reach the stream sizes of 1.8.0; this is exact for every
 * resize factor). Runs on the SurfaceTextureHelper thread.
 */
internal class CaptureTap(private val downstream: CapturerObserver, sizes: StreamSizes) : CapturerObserver {

    @Volatile
    internal var recorder: RecorderDrawer? = null

    @Volatile
    private var sizes: StreamSizes = sizes

    /** Callers serialize (WebRtcProjectionManager's lock). */
    internal fun setStreamSizes(full: CaptureSize, stream: CaptureSize) {
        sizes = sizes.next(full, stream)
    }

    override fun onCapturerStarted(success: Boolean) = downstream.onCapturerStarted(success)

    override fun onCapturerStopped() = downstream.onCapturerStopped()

    override fun onFrameCaptured(frame: VideoFrame) {
        CaptureStats.onTap(frame)
        recorder?.onFrame(frame)

        val buffer = frame.buffer
        val target = sizes.streamSizeFor(buffer.width, buffer.height)
        if (target == null) {
            downstream.onFrameCaptured(frame)
            return
        }
        val scaled = VideoFrame(
            buffer.cropAndScale(0, 0, buffer.width, buffer.height, target.width, target.height), frame.rotation, frame.timestampNs
        )
        try {
            downstream.onFrameCaptured(scaled)
        } finally {
            scaled.release()
        }
    }
}

/**
 * Draws tapped frames into a recording session's input Surface on its own thread (spike B, B2 "async"): a frame is
 * retained on the SurfaceTextureHelper thread and released right after its one draw, because the helper holds one
 * texture at a time and delivers nothing while it is out. Limited by [FrameRateCap] to
 * [maxFps] on average (one frame per 1/[maxFps] - 4 ms at most); presentation times are the frame times
 * on `SystemClock.elapsedRealtimeNanos`.
 *
 * [setOutput] / [clearOutput] / [release] block (bounded) and are for WEBRTC-HT. After [clearOutput] returns nothing
 * draws into the old Surface and its EGL surface is gone, which RecordingSession requires before closeVideo/stop.
 */
internal class RecorderDrawer(
    private val sharedContext: EglBase.Context,
    private val maxFps: Int,
    private val onDrawFailed: (Throwable) -> Unit
) {
    private companion object {
        private const val DRAW_THREAD_TIMEOUT_MS = 2_000L
    }

    private class Output(val width: Int, val height: Int) {
        // Draw thread only.
        var eglBase: EglBase? = null
        var frameDrawer: VideoFrameDrawer? = null
        var rectDrawer: GlRectDrawer? = null
        var failed: Boolean = false
    }

    private val thread = HandlerThread("WebRTC-RecDraw", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val frameRateCap = FrameRateCap(maxFps)
    private val inFlight = AtomicInteger(0)

    @Volatile
    private var output: Output? = null

    /** false: EGL could not be set up on [surface]; nothing is drawn. */
    internal fun setOutput(surface: Surface, width: Int, height: Int): Boolean {
        clearOutput()
        val next = Output(width, height)
        val ready = runOnDrawThread("setOutput") {
            val eglBase = EglBase.create(sharedContext, EglBase.CONFIG_RECORDABLE)
            try {
                eglBase.createSurface(surface)
                eglBase.makeCurrent()
            } catch (cause: Throwable) {
                eglBase.release()
                throw cause
            }
            next.eglBase = eglBase
            next.frameDrawer = VideoFrameDrawer()
            next.rectDrawer = GlRectDrawer()
        }
        if (ready) output = next
        return ready
    }

    internal fun clearOutput() {
        val current = output ?: return
        output = null
        runOnDrawThread("clearOutput") { releaseOutput(current) }
    }

    internal fun release() {
        clearOutput()
        thread.quitSafely()
    }

    /** SurfaceTextureHelper thread. */
    internal fun onFrame(frame: VideoFrame) {
        val target = output ?: return
        val stats = CaptureStats.enabled
        CaptureStats.onOffered()
        val ptsNs = RecordingClock.toElapsedRealtimeNs(frame.timestampNs, System.nanoTime(), SystemClock.elapsedRealtimeNanos())
        CaptureStats.onCapInput(ptsNs, maxFps)
        if (frameRateCap.accept(ptsNs).not()) {
            CaptureStats.onCapSkipped()
            return
        }
        frame.retain()
        if (stats && inFlight.getAndIncrement() > 0) CaptureStats.onPostedBusy()
        val postedNs = if (stats) System.nanoTime() else 0L
        val posted = handler.post {
            try {
                if (output === target && target.failed.not()) draw(target, frame, ptsNs, postedNs, stats)
            } finally {
                if (stats) inFlight.decrementAndGet()
                frame.release()
            }
        }
        if (posted.not()) {
            if (stats) inFlight.decrementAndGet()
            frame.release()
        }
    }

    private fun draw(target: Output, frame: VideoFrame, ptsNs: Long, postedNs: Long, stats: Boolean) {
        try {
            val startNs = if (stats) System.nanoTime() else 0L
            target.frameDrawer!!.drawFrame(frame, target.rectDrawer!!, null, 0, 0, target.width, target.height)
            target.eglBase!!.swapBuffers(ptsNs)
            if (stats) CaptureStats.onDrawn(startNs - postedNs, System.nanoTime() - startNs)
        } catch (cause: Throwable) {
            target.failed = true
            XLog.w(getLog("draw", "Failed: ${cause.message}"), cause)
            onDrawFailed(cause)
        }
    }

    private fun releaseOutput(target: Output) {
        runCatching {
            target.rectDrawer?.release()
            target.frameDrawer?.release()
        }.onFailure { XLog.w(getLog("releaseOutput", "Drawers: ${it.message}"), it) }
        runCatching { target.eglBase?.release() }
            .onFailure { XLog.w(getLog("releaseOutput", "EGL: ${it.message}"), it) }
        target.rectDrawer = null
        target.frameDrawer = null
        target.eglBase = null
    }

    private fun runOnDrawThread(name: String, block: () -> Unit): Boolean {
        val done = CountDownLatch(1)
        var ok = false
        val posted = handler.post {
            try {
                block()
                ok = true
            } catch (cause: Throwable) {
                XLog.w(getLog(name, "Failed: ${cause.message}"), cause)
            } finally {
                done.countDown()
            }
        }
        if (posted.not()) return false
        if (done.await(DRAW_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS).not()) {
            XLog.w(getLog(name, "Draw thread did not answer within $DRAW_THREAD_TIMEOUT_MS ms"))
            return false
        }
        return ok
    }
}
