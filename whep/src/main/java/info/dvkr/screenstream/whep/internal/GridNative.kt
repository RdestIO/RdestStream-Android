package info.dvkr.screenstream.whep.internal

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import info.dvkr.screenstream.whep.WhepEvent
import info.dvkr.screenstream.whep.WhepSignaling
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.android.asCoroutineDispatcher
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule

/** The library objects [GridEngine] makes, every call on WHEP-GRID. */
internal interface GridNative {
    /** Before anything else of the library. */
    fun ensureLibrary()
    fun isValid(surface: Surface): Boolean
    fun createEgl(): Egl
    fun createAudioModule(): AudioModule
    fun createFactory(egl: Egl, audioModule: AudioModule): Factory
    fun createSink(name: String, egl: Egl, surface: Surface, onRenderThreadFailure: (Throwable) -> Unit): Sink

    interface Egl {
        fun release()
    }

    interface AudioModule {
        fun setSpeakerMute(mute: Boolean)
        fun release()
    }

    interface Factory {
        fun connect(
            tile: Long, attempt: Long, signaling: WhepSignaling, scope: CoroutineScope, audioEnabled: Boolean, debug: Boolean,
            emit: (WhepEvent) -> Unit, onSample: (ReceiveSample) -> Unit
        ): Connection

        fun dispose()
    }

    /** As [WhepConnection]. */
    interface Connection {
        fun start(sinks: Collection<Sink>)
        fun addSink(sink: Sink)
        fun removeSink(sink: Sink)
        fun setAudioEnabled(enabled: Boolean)
        fun close()
    }

    /** As [SurfaceSink]. */
    interface Sink {
        fun expectFrame(onFrame: (width: Int, height: Int) -> Unit)
        fun releaseSurfaceAsync(done: () -> Unit)
        fun release()
    }
}

/** WHEP-GRID. */
internal interface GridThread {
    val handler: GridHandler
    val dispatcher: CoroutineDispatcher

    /** The clock of the stats samples: elapsed realtime, ms. */
    fun now(): Long

    /** Runs what is already due, then ends; [GridHandler] refuses posts from then on. */
    fun quitSafely()
}

internal interface GridHandler {
    /** False once the thread has quit. */
    fun post(block: () -> Unit): Boolean
    fun postDelayed(delayMs: Long, block: () -> Unit): Boolean
}

internal class HandlerGridThread(name: String) : GridThread {
    private val looperThread = HandlerThread(name).apply { start() }
    private val looperHandler = Handler(looperThread.looper)

    override val handler: GridHandler = object : GridHandler {
        override fun post(block: () -> Unit): Boolean = looperHandler.post { block() }
        override fun postDelayed(delayMs: Long, block: () -> Unit): Boolean = looperHandler.postDelayed({ block() }, delayMs)
    }
    override val dispatcher: CoroutineDispatcher = looperHandler.asCoroutineDispatcher(name)
    override fun now(): Long = SystemClock.elapsedRealtime()
    override fun quitSafely() {
        looperThread.quitSafely()
    }
}

/**
 * The receiver's library init and audio module (shared with `WhepEngine`); a [WhepConnection] per tile that leaves
 * decoding to the page's load measure and hands `Playing` over without waiting for a surface.
 */
internal class WebRtcGridNative(private val appContext: Context) : GridNative {

    private class Egl(val base: EglBase) : GridNative.Egl {
        override fun release() = base.release()
    }

    private class Audio(val module: JavaAudioDeviceModule) : GridNative.AudioModule {
        override fun setSpeakerMute(mute: Boolean) = module.setSpeakerMute(mute)
        override fun release() = module.release()
    }

    private class Sink(val sink: SurfaceSink) : GridNative.Sink {
        override fun expectFrame(onFrame: (width: Int, height: Int) -> Unit) = sink.expectFrame(onFrame)
        override fun releaseSurfaceAsync(done: () -> Unit) = sink.releaseSurfaceAsync(done)
        override fun release() = sink.release()
    }

    private class Connection(val connection: WhepConnection) : GridNative.Connection {
        override fun start(sinks: Collection<GridNative.Sink>) = connection.start(sinks.map { (it as Sink).sink })
        override fun addSink(sink: GridNative.Sink) = connection.addSink((sink as Sink).sink)
        override fun removeSink(sink: GridNative.Sink) = connection.removeSink((sink as Sink).sink)
        override fun setAudioEnabled(enabled: Boolean) = connection.setAudioEnabled(enabled)
        override fun close() = connection.close()
    }

    private class Factory(val factory: PeerConnectionFactory) : GridNative.Factory {
        override fun connect(
            tile: Long, attempt: Long, signaling: WhepSignaling, scope: CoroutineScope, audioEnabled: Boolean, debug: Boolean,
            emit: (WhepEvent) -> Unit, onSample: (ReceiveSample) -> Unit
        ): GridNative.Connection = Connection(
            WhepConnection(
                attempt, factory, signaling, scope, audioEnabled, debug, emit,
                judgesDecoding = false, onSample = onSample, waitsForSurface = false, statsLabel = "tile=$tile "
            )
        )

        override fun dispose() = factory.dispose()
    }

    override fun ensureLibrary() = ensureWebRtcLibrary(appContext)

    override fun isValid(surface: Surface): Boolean = surface.isValid

    override fun createEgl(): GridNative.Egl = Egl(EglBase.create())

    override fun createAudioModule(): GridNative.AudioModule = Audio(receiverAudioModule(appContext))

    override fun createFactory(egl: GridNative.Egl, audioModule: GridNative.AudioModule): GridNative.Factory = Factory(
        PeerConnectionFactory.builder()
            .setVideoDecoderFactory(DefaultVideoDecoderFactory((egl as Egl).base.eglBaseContext))
            .setAudioDeviceModule((audioModule as Audio).module)
            .createPeerConnectionFactory()
    )

    // The sink's own first-frame listener carries no size: GridEngine arms expectFrame instead.
    override fun createSink(name: String, egl: GridNative.Egl, surface: Surface, onRenderThreadFailure: (Throwable) -> Unit): GridNative.Sink =
        Sink(SurfaceSink(name, (egl as Egl).base.eglBaseContext, surface, onRenderThreadFailure, onFirstFrame = {}))
}
