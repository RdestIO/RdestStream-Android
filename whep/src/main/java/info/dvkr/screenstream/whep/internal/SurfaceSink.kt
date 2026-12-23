package info.dvkr.screenstream.whep.internal

import android.view.Surface
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.EglThread
import org.webrtc.GlRectDrawer
import org.webrtc.VideoFrame
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * One renderer per [Surface] on its own render thread, sharing [eglContext]. The window surface is created on that
 * thread after this constructor returns ([EglRenderer.createEglSurface] only queues it), and the library rethrows any
 * exception there, which would end the process. That thread alone gets an uncaught-exception handler that hands the
 * failure to [onRenderThreadFailure] instead; the thread ends and the renderer draws nothing more.
 *
 * [onFirstFrame]: on the render thread, once, after the renderer has drawn its first frame to [surface].
 */
internal class SurfaceSink(
    name: String,
    eglContext: EglBase.Context,
    surface: Surface,
    onRenderThreadFailure: (Throwable) -> Unit,
    onFirstFrame: () -> Unit
) {
    val renderer: SizeRecordingRenderer = SizeRecordingRenderer(name)

    init {
        // Blocks until the thread has its EGL context; a failure here is thrown to the caller.
        val renderThread = EglThread.create(null, eglContext, EglBase.CONFIG_PLAIN)
        try {
            renderThread.handler.looper.thread.setUncaughtExceptionHandler { _, cause -> onRenderThreadFailure(cause) }
            renderer.init(renderThread, GlRectDrawer(), false)
            renderer.createEglSurface(surface)
            // Scale 0: no pixels read back. applyFpsReduction: only for a frame the renderer drew.
            renderer.addFrameListener({ _ -> runCatching { onFirstFrame() } }, 0F, null, true)
        } catch (cause: Throwable) {
            runCatching { renderer.release() }
            runCatching { renderThread.release() }
            throw cause
        }
    }

    /** Any thread. True once the render thread no longer touches the surface, false after [timeoutMs]. */
    fun releaseSurface(timeoutMs: Long): Boolean {
        val released = CountDownLatch(1)
        renderer.releaseEglSurface { released.countDown() }
        return released.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /** Any thread, without waiting: [done] runs once the render thread no longer touches the surface. */
    fun releaseSurfaceAsync(done: () -> Unit) {
        renderer.releaseEglSurface { done() }
    }

    /**
     * Any thread: [onFrame] runs on the render thread, once, after the next frame drawn to the surface, with the decoded
     * size of the latest frame the renderer was given.
     */
    fun expectFrame(onFrame: (width: Int, height: Int) -> Unit) {
        renderer.addFrameListener({ _ -> runCatching { val (width, height) = renderer.lastFrameSize(); onFrame(width, height) } }, 0F, null, true)
    }

    /** After [releaseSurface]; blocks until the renderer's GL resources and thread are gone. */
    fun release() {
        renderer.release()
    }
}

/** An [EglRenderer] that keeps the decoded size of the latest frame it is handed: before rotation, as the stats report it. */
internal class SizeRecordingRenderer(name: String) : EglRenderer(name) {

    // Width in the high half.
    private val size = AtomicLong()

    override fun onFrame(frame: VideoFrame) {
        size.set(frame.buffer.width.toLong() shl 32 or (frame.buffer.height.toLong() and 0xFFFF_FFFFL))
        super.onFrame(frame)
    }

    /** Width to height; 0 to 0 before the first frame. */
    fun lastFrameSize(): Pair<Int, Int> = size.get().let { (it ushr 32).toInt() to it.toInt() }
}
