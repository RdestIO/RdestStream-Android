package info.dvkr.screenstream.whep.internal

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.DiagnosticStats
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.WebRtcLibraryInit
import info.dvkr.screenstream.whep.WhepEvent
import info.dvkr.screenstream.whep.WhepSignaling
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The player's own factory (decoders only), EGL context and audio module, created on WHEP-HT; every native call and
 * every dispose runs there. A surface gets its renderer on the caller's thread ([SurfaceSink]), against the same EGL
 * context, so that `surfaceDestroyed` can take it back before returning.
 */
internal class WhepEngine(private val appContext: Context) {

    private companion object {
        private const val SURFACE_RELEASE_WAIT_MS = 1_000L
    }

    private val thread = HandlerThread("WHEP-HT").apply { start() }
    private val handler = Handler(thread.looper)
    private val scope = CoroutineScope(
        SupervisorJob() + handler.asCoroutineDispatcher("WHEP-HT") + CoroutineExceptionHandler { _, cause ->
            XLog.e(getLog("WHEP-HT", "${cause.javaClass.simpleName}: ${cause.message}"), cause)
        }
    )
    private val queue = EventQueue()
    private val released = AtomicBoolean(false)

    val events: Flow<WhepEvent> = queue.events

    @Volatile
    private var lastAttempt = -1L

    // Set once, by the first failure to create the factory or the EGL context; every later play ends with it.
    @Volatile
    private var unavailable: String? = null

    // WHEP-HT only.
    private var factory: PeerConnectionFactory? = null
    private var audioModule: JavaAudioDeviceModule? = null
    private var connection: WhepConnection? = null
    private var audioEnabled = false

    // Guarded by surfaceLock: attach and detach run on the caller's thread.
    private val surfaceLock = Any()
    private val sinks = HashMap<Surface, SurfaceSink>()
    private var egl: EglBase? = null
    private var sinkCount = 0

    init {
        onThread { factoryOrNull() }
    }

    fun play(attempt: Long, signaling: WhepSignaling) {
        lastAttempt = attempt
        onThread {
            try {
                closeConnection()
                val peerConnectionFactory = factoryOrNull()
                    ?: return@onThread emit(WhepEvent.Unavailable(attempt, unavailable ?: "receiver released"))
                val surfaces = synchronized(surfaceLock) { sinks.values.toList() }
                connection = WhepConnection(attempt, peerConnectionFactory, signaling, scope, audioEnabled, debug = DiagnosticStats.enabled(), ::emit)
                    .also { it.start(surfaces) }
            } catch (cause: Throwable) {
                XLog.w(getLog("play", "attempt=$attempt ${cause.javaClass.simpleName}: ${cause.message}"), cause)
                emit(WhepEvent.Lost(attempt, "receiver error: ${cause.javaClass.simpleName}"))
            }
        }
    }

    fun stopPlayback() = onThread { closeConnection() }

    fun setAudioEnabled(enabled: Boolean) = onThread {
        audioEnabled = enabled
        audioModule?.setSpeakerMute(!enabled)
        connection?.setAudioEnabled(enabled)
    }

    fun attachSurface(surface: Surface) = guard("attachSurface") {
        if (released.get()) return@guard
        if (!surface.isValid) return@guard emit(WhepEvent.SurfaceFailed(lastAttempt, surface, "surface not valid"))
        val sink = synchronized(surfaceLock) {
            if (released.get() || sinks.containsKey(surface)) return@guard
            val eglContext = try {
                eglLocked()?.eglBaseContext ?: return@guard
            } catch (cause: Throwable) {
                return@guard becomeUnavailable("EGL", cause)
            }
            val self = AtomicReference<SurfaceSink>()
            try {
                SurfaceSink(
                    "whep-${++sinkCount}", eglContext, surface,
                    onRenderThreadFailure = { cause -> renderThreadFailed(surface, self, cause) },
                    onFirstFrame = { emit(WhepEvent.FrameDrawn(lastAttempt, surface)) }
                ).also { self.set(it); sinks[surface] = it }
            } catch (cause: Throwable) {
                XLog.w(getLog("attachSurface", "${cause.javaClass.simpleName}: ${cause.message}"), cause)
                return@guard emit(WhepEvent.SurfaceFailed(lastAttempt, surface, "renderer not created: ${cause.javaClass.simpleName}"))
            }
        }
        onThread { connection?.addSink(sink) }
    }

    fun detachSurface(surface: Surface) = guard("detachSurface") {
        val sink = synchronized(surfaceLock) { sinks.remove(surface) } ?: return@guard
        if (!sink.releaseSurface(SURFACE_RELEASE_WAIT_MS)) XLog.w(getLog("detachSurface", "EGL surface not released in time"))
        val posted = handler.post {
            guard("detachSurface") { connection?.removeSink(sink) }
            guard("detachSurface") { sink.release() }
        }
        if (!posted) sink.release()
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        guard("release") {
            val left = synchronized(surfaceLock) { sinks.values.toList().also { sinks.clear() } }
            left.forEach { if (!it.releaseSurface(SURFACE_RELEASE_WAIT_MS)) XLog.w(getLog("release", "EGL surface not released in time")) }
            if (!handler.post { teardown(left) }) XLog.w(getLog("release", "WHEP-HT is gone"))
        }
    }

    // WHEP-HT. The connection first (its PeerConnection feeds the renderers and decodes through the factory), then the
    // renderers, the factory, the EGL context its decoders and the renderers share, the audio module, the thread.
    private fun teardown(left: List<SurfaceSink>) {
        guard("teardown") { closeConnection() }
        left.forEach { sink -> guard("teardown") { sink.release() } }
        guard("teardown") { factory?.dispose() }
        factory = null
        guard("teardown") { synchronized(surfaceLock) { egl?.release(); egl = null } }
        guard("teardown") { audioModule?.release() }
        audioModule = null
        scope.cancel()
        thread.quitSafely()
    }

    // The dying render thread of [self]. Its renderer draws nothing more; the surface leaves the map and the track.
    private fun renderThreadFailed(surface: Surface, self: AtomicReference<SurfaceSink>, cause: Throwable) = guard("renderThreadFailed") {
        XLog.w(getLog("renderThreadFailed", "${cause.javaClass.simpleName}: ${cause.message}"), cause)
        handler.post {
            val failed = synchronized(surfaceLock) { self.get()?.takeIf { sinks[surface] === it }?.also { sinks.remove(surface) } }
            if (failed != null) {
                guard("renderThreadFailed") { connection?.removeSink(failed) }
                guard("renderThreadFailed") { failed.release() }
                emit(WhepEvent.SurfaceFailed(lastAttempt, surface, "render thread failed: ${cause.javaClass.simpleName}"))
            }
        }
    }

    private fun becomeUnavailable(what: String, cause: Throwable) {
        XLog.e(getLog("becomeUnavailable", "$what: ${cause.javaClass.simpleName}: ${cause.message}"), cause)
        if (unavailable == null) unavailable = "$what not created: ${cause.javaClass.simpleName}"
        emit(WhepEvent.Unavailable(lastAttempt, unavailable ?: what))
    }

    private fun closeConnection() {
        connection?.close()
        connection = null
    }

    private fun emit(event: WhepEvent) {
        if (!queue.offer(event)) XLog.w(getLog("emit", "dropped $event"))
    }

    private fun onThread(block: () -> Unit) {
        if (released.get()) return
        guard("onThread") { scope.launch { if (!released.get()) block() } }
    }

    private inline fun guard(what: String, block: () -> Unit) {
        try {
            block()
        } catch (cause: Throwable) {
            XLog.w(getLog(what, "${cause.javaClass.simpleName}: ${cause.message}"), cause)
        }
    }

    // Under surfaceLock. Created by whichever needs it first: the factory on WHEP-HT or a surface on the caller's thread.
    private fun eglLocked(): EglBase? {
        if (released.get()) return null
        return egl ?: EglBase.create().also { egl = it }
    }

    // WHEP-HT. A failure is permanent for this player.
    private fun factoryOrNull(): PeerConnectionFactory? {
        factory?.let { return it }
        if (released.get() || unavailable != null) return null
        return try {
            ensureWebRtcLibrary(appContext)
            val eglContext = synchronized(surfaceLock) { eglLocked() }?.eglBaseContext ?: return null
            val audio = audioModule ?: receiverAudioModule(appContext).also { audioModule = it }
            audio.setSpeakerMute(!audioEnabled)
            PeerConnectionFactory.builder()
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglContext))
                .setAudioDeviceModule(audio)
                .createPeerConnectionFactory()
                .also { factory = it }
        } catch (cause: Throwable) {
            XLog.e(getLog("factoryOrNull", "${cause.javaClass.simpleName}: ${cause.message}"), cause)
            if (unavailable == null) unavailable = "factory not created: ${cause.javaClass.simpleName}"
            null
        }
    }
}

internal fun ensureWebRtcLibrary(appContext: Context) {
    WebRtcLibraryInit.process.ensure {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(appContext).createInitializationOptions())
    }
}

// Playback only: no microphone (no audio source is ever created), no AudioManager mode, no audio focus.
// ALLOW_CAPTURE_BY_NONE: the RTSP publisher captures USAGE_MEDIA playback, and the preview must stay out of it.
internal fun receiverAudioModule(appContext: Context): JavaAudioDeviceModule {
    val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
        .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE) }
        .build()
    return JavaAudioDeviceModule.builder(appContext)
        .setAudioAttributes(attributes)
        .setUseHardwareAcousticEchoCanceler(false)
        .setUseHardwareNoiseSuppressor(false)
        .createAudioDeviceModule()
}
