package info.dvkr.screenstream.rtsp.internal.video

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToLong
import kotlin.system.measureTimeMillis

/**
 * The capture's GL stage: one input texture (what the VirtualDisplay or the USB grabber renders into) drawn into any
 * number of encoder inputs ([Output]), each with its own size and frame rate. One thread, one EGL context.
 *
 * Ticks at the highest output fps, with the same arithmetic the single-output renderer had; an output is drawn on the
 * ticks [OutputCadence] gives it, so with one output it is drawn on every tick, exactly as before. The ticks run on
 * [System.nanoTime] from this renderer's own start, never reset: a stream start resetting MasterClock cannot move them.
 *
 * Errors are split: [onError] is for the input side (the latch, the GL objects) and ends the capture; a failing output
 * reports through its own [Output.onError] and is no longer drawn, while the others go on.
 */
internal class EglRenderer(
    inputWidth: Int,
    inputHeight: Int,
    // USB grabber: take every frame off the input queue the moment it arrives and keep only the newest, instead of
    // the oldest queued one on each render tick. The grabber's renderer draws into this queue and into the on-screen
    // preview from one thread, in sync mode: a queue drained only at the encoder's fps holds that thread at every
    // full queue, which slows the preview down to the stream's rate and makes the stream encode stale frames. The
    // screen capture keeps the tick-driven latch.
    private val latchEveryFrame: Boolean = false,
    private val onError: (Throwable) -> Unit,
) {

    /**
     * One encoder input surface. [primary]: the stream's; it is the surface made current for the latch while it
     * exists, as when it was the renderer's only surface. [presentationTime]: each frame gets
     * SystemClock.elapsedRealtimeNanos as its presentation time (the stream's encoder stamps its own output instead).
     */
    internal class Output(
        val name: String,
        val width: Int,
        val height: Int,
        val fps: Int,
        internal val surface: Surface,
        internal val primary: Boolean,
        internal val presentationTime: Boolean,
        internal val onError: (Throwable) -> Unit,
    ) {
        // GL thread only.
        internal var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        internal var failed: Boolean = false
        internal var credit: Double = 0.0

        override fun toString(): String = "$name ${width}x$height@$fps"
    }

    private companion object {
        private const val RECORDABLE_ANDROID = 0x3142

        private val MVP_MATRIX = FloatArray(16).apply {
            Matrix.setIdentityM(this, 0)
            // Flip on Y
            Matrix.scaleM(this, 0, 1f, -1f, 1f)
        }

        private val FULL_RECT_VERTICES = floatArrayOf(-1.0f, -1.0f, 1.0f, -1.0f, -1.0f, 1.0f, 1.0f, 1.0f)
        private val FULL_RECT_VERTICES_BUFFER: FloatBuffer =
            ByteBuffer.allocateDirect(FULL_RECT_VERTICES.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(FULL_RECT_VERTICES)
                    position(0)
                }

        private val FULL_RECT_TEX = floatArrayOf(0.0f, 1.0f, 1.0f, 1.0f, 0.0f, 0.0f, 1.0f, 0.0f)
        private val FULL_RECT_TEX_BUFFER: FloatBuffer =
            ByteBuffer.allocateDirect(FULL_RECT_TEX.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(FULL_RECT_TEX)
                    position(0)
                }

        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            uniform mat4 uMVPMatrix;
            uniform mat4 uSTMatrix;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = uMVPMatrix * aPosition;
                vTextureCoord = (uSTMatrix * aTextureCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTextureCoord);
            }
        """
    }

    // True while at least one output is attached and no input error stopped the ticks.
    private val isRendering = AtomicBoolean(false)

    private val handlerThread: HandlerThread = HandlerThread("EglRendererThread", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler: Handler = Handler(handlerThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null

    // Current whenever no output is: GL objects are created and the input latched with it. A 1x1 pbuffer, or, where
    // the encoder-compatible config has none, a window surface on a SurfaceTexture nothing ever reads.
    private var idleSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var idleSurfaceTexture: SurfaceTexture? = null
    private var idleWindow: Surface? = null

    @Volatile
    private var surfaceTexture: SurfaceTexture? = null
    private var textureId = -1
    private var programId = 0

    private var uMVPMatrixLoc = -1
    private var uSTMatrixLoc = -1
    private var aPositionHandle = -1
    private var aTextureCoordHandle = -1

    private val stMatrix = FloatArray(16)

    // GL thread only.
    private val outputs = ArrayList<Output>()
    private var tickFps = 0

    private val renderFrameTask = Runnable { renderFrame() }
    private var frameIntervalMs = 0.0
    private var nextRenderTimeMs = 0.0
    private val clockStartNs = System.nanoTime()

    private val errorOccurred = AtomicBoolean(false)

    // Set first thing in stop(), from any thread; read on this renderer's thread before any EGL call of the latch
    // and before any failure is reported. The producer (the grabber) lets go of the input surface asynchronously, so
    // frames keep arriving for a moment after a stop, and the frame-available callbacks they queued run AFTER the
    // release: the SurfaceTexture posts them through a Handler of its own, which removeCallbacksAndMessages cannot
    // reach, and quitSafely() still delivers whatever is already due. Such a callback, or anything else the teardown
    // makes fail, is no error of the capture - it must end here, not in onError.
    private val stopped = AtomicBoolean(false)

    internal val inputSurfaceTexture: SurfaceTexture
        get() = surfaceTexture ?: throw IllegalStateException("SurfaceTexture is not initialized.")

    init {
        XLog.v(getLog("init", "input=${inputWidth}x$inputHeight latchEveryFrame=$latchEveryFrame"))
        val latch = CountDownLatch(1)
        handler.post {
            runSafely {
                eglSetup()
                createGLObjects(inputWidth, inputHeight)
            }
            latch.countDown()
        }
        latch.await()
        XLog.v(getLog("init", "Done"))
    }

    /**
     * Starts drawing into [surface] (an encoder input) at [width] x [height], [fps] times a second. Blocks until the
     * EGL surface exists. Throws when it cannot be created; nothing is attached then.
     */
    internal fun addOutput(
        name: String, surface: Surface, width: Int, height: Int, fps: Int, primary: Boolean, presentationTime: Boolean,
        onError: (Throwable) -> Unit
    ): Output {
        val output = Output(name, width, height, fps.coerceAtLeast(1), surface, primary, presentationTime, onError)
        onGlThread { attachOutput(output) }
        return output
    }

    /** Stops drawing into [output] and destroys its EGL surface. Blocks. The Surface itself stays with its owner. */
    internal fun removeOutput(output: Output) {
        runCatching { onGlThread { detachOutput(output) } }
            .onFailure { XLog.w(getLog("removeOutput", "$output: ${it.message}"), it) }
    }

    /**
     * A new input texture and SurfaceTexture of [width] x [height]; the old ones are released. The caller has already
     * taken the producer off the old one and hands it the new [inputSurfaceTexture].
     */
    internal fun replaceInput(width: Int, height: Int) {
        onGlThread {
            val oldSurfaceTexture = surfaceTexture
            val oldTextureId = textureId
            oldSurfaceTexture?.setOnFrameAvailableListener(null)
            surfaceTexture = null
            makeAnySurfaceCurrent()
            createInputTexture(width, height)
            oldSurfaceTexture?.release()
            if (oldTextureId != -1) GLES20.glDeleteTextures(1, intArrayOf(oldTextureId), 0)
            XLog.i(getLog("replaceInput", "input=${width}x$height"))
        }
    }

    /** New buffer size for the current input SurfaceTexture; the producer is handed a new surface or display next. */
    internal fun resizeInput(width: Int, height: Int) {
        onGlThread {
            inputSurfaceTexture.setDefaultBufferSize(width, height)
            XLog.i(getLog("resizeInput", "input=${width}x$height"))
        }
    }

    fun stop() {
        XLog.v(getLog("stop"))

        // Before anything is released: from here on a queued latch does nothing and a failure is not reported.
        stopped.set(true)
        val wasRendering = isRendering.getAndSet(false)
        if (!wasRendering) {
            XLog.d(getLog("stop", "Renderer is not running."))
        }

        val isHandlerThread = Thread.currentThread() == handlerThread.looper?.thread
        if (isHandlerThread) {
            stopOnHandlerThread()
        } else {
            val latch = CountDownLatch(1)
            val posted = handler.post {
                runCatching { stopOnHandlerThread() }.onFailure { XLog.e(getLog("stop", "Failed to stop on handler thread."), it) }
                latch.countDown()
            }
            if (posted) {
                latch.await()
            }
        }

        XLog.v(getLog("stop", "Done"))
    }

    private fun stopOnHandlerThread() {
        // The listener first: no callback is queued from now on. The ones already queued find [stopped] set.
        val surfaceTextureToRelease = surfaceTexture
        surfaceTextureToRelease?.setOnFrameAvailableListener(null)
        surfaceTexture = null

        handler.removeCallbacksAndMessages(null)

        runCatching { releaseGL(surfaceTextureToRelease) }.onFailure { XLog.e(getLog("stop", "Failed to release GL resources."), it) }

        handlerThread.quitSafely()
    }

    /** Runs [block] on this renderer's thread and waits for it; rethrows what it threw. Throws when the renderer is stopped. */
    private fun onGlThread(block: () -> Unit) {
        if (stopped.get()) throw IllegalStateException("Renderer is stopped")
        if (Thread.currentThread() == handlerThread.looper?.thread) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        var ran = false
        var failure: Throwable? = null
        val posted = handler.post {
            if (!stopped.get()) {
                failure = runCatching(block).exceptionOrNull()
                ran = true
            }
            latch.countDown()
        }
        if (posted) latch.await()
        failure?.let { throw it }
        if (!ran) throw IllegalStateException("Renderer is stopped")
    }

    private fun attachOutput(output: Output) {
        check(Thread.currentThread() == handlerThread.looper?.thread) { "All GL calls must be on EglRenderer HandlerThread!" }
        check(eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT) { "EGL is not initialized" }
        val eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, output.surface, intArrayOf(EGL14.EGL_NONE), 0)
        checkEglError("eglCreateWindowSurface")
        if (eglSurface == EGL14.EGL_NO_SURFACE) throw RuntimeException("eglCreateWindowSurface returned EGL_NO_SURFACE.")
        output.eglSurface = eglSurface
        outputs.add(output)
        updateTickFps()
        output.credit = OutputCadence.initialCredit(output.fps, tickFps)
        XLog.i(getLog("addOutput", "$output primary=${output.primary} pts=${output.presentationTime} tickFps=$tickFps outputs=${outputs.size}"))
        // A fresh schedule, as a newly created renderer had; an output joining running ticks keeps theirs.
        if (!errorOccurred.get() && isRendering.compareAndSet(false, true)) {
            nextRenderTimeMs = 0.0
            handler.post(renderFrameTask)
        }
    }

    private fun detachOutput(output: Output) {
        if (!outputs.remove(output)) return
        if (output.eglSurface != EGL14.EGL_NO_SURFACE) {
            // Not current any more before it is destroyed, so its buffers go back to the encoder now.
            if (EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW) == output.eglSurface) {
                runCatching { makeAnySurfaceCurrent() }.onFailure { XLog.w(getLog("removeOutput", it.message)) }
            }
            runCatching { EGL14.eglDestroySurface(eglDisplay, output.eglSurface) }
                .onFailure { XLog.w(getLog("removeOutput", "Failed to destroy EGL surface of $output"), it) }
            output.eglSurface = EGL14.EGL_NO_SURFACE
        }
        updateTickFps()
        XLog.i(getLog("removeOutput", "$output tickFps=$tickFps outputs=${outputs.size}"))
        if (tickFps <= 0 && isRendering.compareAndSet(true, false)) {
            handler.removeCallbacks(renderFrameTask)
        }
    }

    private fun updateTickFps() {
        tickFps = OutputCadence.tickFps(outputs.filter { it.failed.not() }.map { it.fps })
        frameIntervalMs = if (tickFps <= 0) 0.0 else 1000.0 / tickFps
    }

    private inline fun runSafely(block: () -> Unit) {
        if (errorOccurred.get()) return
        runCatching {
            block()
        }.onFailure { cause ->
            if (stopped.get()) {
                // A stop in progress, or done: whatever failed raced the release. Not the capture's error.
                XLog.d(getLog("runSafely", "Ignored after stop: ${cause.message}"))
            } else if (errorOccurred.compareAndSet(false, true)) {
                XLog.w(getLog("runSafely", cause.message), cause)
                isRendering.set(false)
                // Only the ticks: a block another thread waits for (onGlThread) must still run.
                handler.removeCallbacks(renderFrameTask)
                onError(cause)
            }
        }
    }

    private fun failOutput(output: Output, cause: Throwable) {
        if (stopped.get()) {
            XLog.d(getLog("failOutput", "Ignored after stop: $output ${cause.message}"))
            return
        }
        if (output.failed) return
        output.failed = true
        updateTickFps()
        XLog.w(getLog("failOutput", "$output: ${cause.message}"), cause)
        output.onError(cause)
    }

    // latchEveryFrame only: the newest frame becomes the texture right away and the producer gets its buffer back.
    private fun latchFrame() {
        // A callback queued before stop() cleared the listener: EGL may be gone already. The release runs on this
        // thread too, so whatever passes this check finds EGL still in place until it returns.
        if (stopped.get() || surfaceTexture == null) return
        runSafely {
            if (eglMakeCurrentForLatch()) {
                surfaceTexture?.apply {
                    updateTexImage()
                    getTransformMatrix(stMatrix)
                }
            }
        }
    }

    // The stream's surface while it exists, as when it was the only one; otherwise the idle surface. False when
    // nothing could be made current (no idle surface and every output failed): the latch waits for the next tick.
    private fun eglMakeCurrentForLatch(): Boolean {
        outputs.firstOrNull { it.primary && it.failed.not() }?.let { primary ->
            if (EGL14.eglMakeCurrent(eglDisplay, primary.eglSurface, primary.eglSurface, eglContext)) return true
            failOutput(primary, RuntimeException("eglMakeCurrent failed: error 0x${Integer.toHexString(EGL14.eglGetError())}"))
        }
        if (idleSurface != EGL14.EGL_NO_SURFACE) {
            if (!EGL14.eglMakeCurrent(eglDisplay, idleSurface, idleSurface, eglContext)) {
                throw RuntimeException("eglMakeCurrent failed: error 0x${Integer.toHexString(EGL14.eglGetError())}")
            }
            return true
        }
        for (output in outputs) {
            if (output.failed) continue
            if (EGL14.eglMakeCurrent(eglDisplay, output.eglSurface, output.eglSurface, eglContext)) return true
            failOutput(output, RuntimeException("eglMakeCurrent failed: error 0x${Integer.toHexString(EGL14.eglGetError())}"))
        }
        return false
    }

    private fun makeAnySurfaceCurrent() {
        if (!eglMakeCurrentForLatch()) throw RuntimeException("No EGL surface to make current")
    }

    private fun renderFrame() {
        if (!latchEveryFrame) {
            runSafely {
                if (eglMakeCurrentForLatch()) {
                    surfaceTexture?.apply {
                        updateTexImage()
                        getTransformMatrix(stMatrix)
                    }
                }
            }
        }

        if (!isRendering.get()) return
        if (frameIntervalMs <= 0.0) {
            // Every output failed: nothing to draw until one is added.
            isRendering.set(false)
            return
        }

        val nowMs = ((System.nanoTime() - clockStartNs) / 1_000_000L).toDouble()
        if (nextRenderTimeMs == 0.0) nextRenderTimeMs = nowMs
        nextRenderTimeMs += frameIntervalMs

        val renderTime = measureTimeMillis { drawOutputs() }.toDouble()

        if (!isRendering.get()) return

        handler.removeCallbacks(renderFrameTask)
        handler.postDelayed(renderFrameTask, (nextRenderTimeMs - nowMs + renderTime).coerceAtLeast(0.0).roundToLong())
    }

    private fun drawOutputs() {
        if (!isRendering.get() || errorOccurred.get()) return
        for (output in outputs.toList()) {
            if (output.failed) continue
            val (due, credit) = OutputCadence.advance(output.credit, output.fps, tickFps)
            output.credit = credit
            if (!due) continue
            runCatching { drawFrame(output) }.onFailure { failOutput(output, it) }
        }
    }

    @Throws(RuntimeException::class)
    private fun drawFrame(output: Output) {
        check(Thread.currentThread() == handlerThread.looper?.thread) { "All GL calls must be on EglRenderer HandlerThread!" }

        if (!EGL14.eglMakeCurrent(eglDisplay, output.eglSurface, output.eglSurface, eglContext)) {
            throw RuntimeException("eglMakeCurrent failed: error 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
        GLES20.glViewport(0, 0, output.width, output.height)

        GLES20.glUseProgram(programId)
        checkGlError("glUseProgram")

        GLES20.glUniformMatrix4fv(uMVPMatrixLoc, 1, false, MVP_MATRIX, 0)
        GLES20.glUniformMatrix4fv(uSTMatrixLoc, 1, false, stMatrix, 0)

        GLES20.glEnableVertexAttribArray(aPositionHandle)
        GLES20.glVertexAttribPointer(aPositionHandle, 2, GLES20.GL_FLOAT, false, 0, FULL_RECT_VERTICES_BUFFER)

        GLES20.glEnableVertexAttribArray(aTextureCoordHandle)
        GLES20.glVertexAttribPointer(aTextureCoordHandle, 2, GLES20.GL_FLOAT, false, 0, FULL_RECT_TEX_BUFFER)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        checkGlError("glDrawArrays")

        GLES20.glDisableVertexAttribArray(aPositionHandle)
        GLES20.glDisableVertexAttribArray(aTextureCoordHandle)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES20.glUseProgram(0)

        if (output.presentationTime) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, output.eglSurface, SystemClock.elapsedRealtimeNanos())
        }

        if (!EGL14.eglSwapBuffers(eglDisplay, output.eglSurface)) {
            throw RuntimeException("eglSwapBuffers failed: error 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
    }

    @Throws(RuntimeException::class)
    private fun eglSetup() {
        check(Thread.currentThread() == handlerThread.looper?.thread) { "All GL calls must be on EglRenderer HandlerThread!" }

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            throw RuntimeException("Unable to get EGL14 display")
        }

        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw RuntimeException("Unable to initialize EGL14")
        }

        // The attributes the single-output renderer used, so an encoder surface gets the same config as before.
        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)
        checkEglError("eglChooseConfig")

        if (numConfigs[0] <= 0) {
            throw RuntimeException("No EGL configs found")
        }
        eglConfig = configs[0]

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        checkEglError("eglCreateContext")

        createIdleSurface()

        if (!EGL14.eglMakeCurrent(eglDisplay, idleSurface, idleSurface, eglContext)) {
            throw RuntimeException("eglMakeCurrent failed: error 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
    }

    private fun createIdleSurface() {
        val pbuffer = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        if (pbuffer != EGL14.EGL_NO_SURFACE) {
            idleSurface = pbuffer
            XLog.i(getLog("eglSetup", "Idle surface: pbuffer"))
            return
        }
        XLog.i(getLog("eglSetup", "No pbuffer for this config (0x${Integer.toHexString(EGL14.eglGetError())}): idle window surface"))
        val texture = SurfaceTexture(0).apply { setDefaultBufferSize(1, 1) }
        val window = Surface(texture)
        val surface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, window, intArrayOf(EGL14.EGL_NONE), 0)
        if (surface == EGL14.EGL_NO_SURFACE) {
            window.release()
            texture.release()
            throw RuntimeException("Idle surface: eglCreateWindowSurface failed: error 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
        idleSurface = surface
        idleSurfaceTexture = texture
        idleWindow = window
    }

    @Throws(RuntimeException::class)
    private fun createGLObjects(inputWidth: Int, inputHeight: Int) {
        check(Thread.currentThread() == handlerThread.looper?.thread) { "All GL calls must be on EglRenderer HandlerThread!" }

        createInputTexture(inputWidth, inputHeight)

        Matrix.setIdentityM(stMatrix, 0)

        programId = createGlProgram(VERTEX_SHADER, FRAGMENT_SHADER)

        aPositionHandle = GLES20.glGetAttribLocation(programId, "aPosition")
        aTextureCoordHandle = GLES20.glGetAttribLocation(programId, "aTextureCoord")
        uMVPMatrixLoc = GLES20.glGetUniformLocation(programId, "uMVPMatrix")
        uSTMatrixLoc = GLES20.glGetUniformLocation(programId, "uSTMatrix")
    }

    private fun createInputTexture(width: Int, height: Int) {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat())
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        surfaceTexture = SurfaceTexture(textureId).apply {
            setDefaultBufferSize(width, height)
            // Delivered on this renderer's thread, so the latch never races the draw.
            if (latchEveryFrame) setOnFrameAvailableListener({ latchFrame() }, handler)
        }
    }

    private fun releaseGL(surfaceTextureToRelease: SurfaceTexture?) {
        XLog.v(getLog("releaseGL"))

        check(Thread.currentThread() == handlerThread.looper?.thread) { "All GL calls must be on EglRenderer HandlerThread!" }

        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            XLog.w(getLog("releaseGL", "EGL already released or not initialized."))
            return
        }

        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT) {
            if (!EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)) {
                XLog.w(getLog("releaseGL", "Failed to make EGL context current during release"))
            }

            if (programId != 0) {
                GLES20.glDeleteProgram(programId)
                programId = 0
            }
            if (textureId != -1) {
                GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                textureId = -1
            }
        }

        outputs.forEach { output ->
            if (output.eglSurface != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, output.eglSurface) }
                    .onFailure { XLog.w(getLog("releaseGL", "Failed to destroy EGL surface of $output."), it) }
                output.eglSurface = EGL14.EGL_NO_SURFACE
            }
        }
        outputs.clear()
        if (idleSurface != EGL14.EGL_NO_SURFACE) {
            runCatching { EGL14.eglDestroySurface(eglDisplay, idleSurface) }
                .onFailure { XLog.w(getLog("releaseGL", "Failed to destroy the idle EGL surface."), it) }
            idleSurface = EGL14.EGL_NO_SURFACE
        }
        if (eglContext != EGL14.EGL_NO_CONTEXT) {
            runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                .onFailure { XLog.w(getLog("releaseGL", "Failed to destroy EGL context."), it) }
            eglContext = EGL14.EGL_NO_CONTEXT
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(eglDisplay)
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY

        surfaceTextureToRelease?.release()
        surfaceTexture = null
        idleWindow?.release()
        idleWindow = null
        idleSurfaceTexture?.release()
        idleSurfaceTexture = null

        XLog.v(getLog("releaseGL", "Done"))
    }

    @Throws(RuntimeException::class)
    private fun checkEglError(msg: String) {
        val error = EGL14.eglGetError()
        if (error != EGL14.EGL_SUCCESS) {
            throw RuntimeException("$msg. EGL error: 0x${Integer.toHexString(error)}")
        }
    }

    @Throws(RuntimeException::class)
    private fun checkGlError(op: String) {
        val error = GLES20.glGetError()
        if (error != GLES20.GL_NO_ERROR) {
            throw RuntimeException("$op: glError $error")
        }
    }

    @Throws(RuntimeException::class)
    private fun createGlProgram(vsSource: String, fsSource: String): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vsSource)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSource)

        val program = GLES20.glCreateProgram()
        checkGlError("glCreateProgram")

        GLES20.glAttachShader(program, vertexShader)
        checkGlError("glAttachShader(vertex)")

        GLES20.glAttachShader(program, fragmentShader)
        checkGlError("glAttachShader(fragment)")

        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] != GLES20.GL_TRUE) {
            val infoLog = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            throw RuntimeException("Could not link program: $infoLog")
        }

        GLES20.glDetachShader(program, vertexShader)
        GLES20.glDetachShader(program, fragmentShader)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)

        return program
    }

    @Throws(RuntimeException::class)
    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        checkGlError("glCreateShader type=$type")

        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)

        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val infoLog = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw RuntimeException("Could not compile shader $type: $infoLog")
        }
        return shader
    }
}
