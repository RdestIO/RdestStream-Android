package info.dvkr.screenstream.whep.internal

import android.graphics.SurfaceTexture
import android.view.Surface
import com.elvishew.xlog.LogConfiguration
import com.elvishew.xlog.LogLevel
import com.elvishew.xlog.XLog
import com.elvishew.xlog.printer.Printer
import info.dvkr.screenstream.whep.WhepEvent
import info.dvkr.screenstream.whep.WhepSignaling
import info.dvkr.screenstream.whep.grid.GridEvent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Collections
import kotlin.coroutines.CoroutineContext

/** Every XLog line of the module's tests; XLog throws until it is initialized, and only the first init counts. */
internal object GridTestLog {
    val lines: MutableList<String> = Collections.synchronizedList(mutableListOf())

    init {
        runCatching {
            XLog.init(LogConfiguration.Builder().logLevel(LogLevel.ALL).tag("test").build(), Printer { _, _, msg -> lines += msg })
        }
    }

    fun ensure() = Unit
}

/** WHEP-GRID run by hand: posted blocks wait for [runAll], delayed ones for [advance]. */
internal class ManualThread : GridThread {
    private val tasks = ArrayDeque<() -> Unit>()
    private val delayed = mutableListOf<Pair<Long, () -> Unit>>()
    var nowMs = 0L
    var quitCount = 0
        private set
    private val quit get() = quitCount > 0

    override val handler: GridHandler = object : GridHandler {
        override fun post(block: () -> Unit): Boolean = if (quit) false else tasks.add(block)
        override fun postDelayed(delayMs: Long, block: () -> Unit): Boolean = if (quit) false else delayed.add(nowMs + delayMs to block)
    }

    override val dispatcher: CoroutineDispatcher = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.add { block.run() }
        }
    }

    override fun now(): Long = nowMs

    // As Looper.quitSafely: what is queued still runs, delayed blocks not yet due are dropped, later posts are refused.
    override fun quitSafely() {
        quitCount++
        delayed.clear()
    }

    val pending: Int get() = tasks.size
    val delayedCount: Int get() = delayed.size

    fun runAll() {
        while (tasks.isNotEmpty()) tasks.removeFirst()()
    }

    fun advance(ms: Long) {
        val end = nowMs + ms
        runAll()
        while (true) {
            val next = delayed.filter { it.first <= end }.minByOrNull { it.first } ?: break
            delayed.remove(next)
            nowMs = next.first
            next.second()
            runAll()
        }
        nowMs = end
    }
}

/** The library side as counted fakes; [log] keeps the native calls in order. */
internal class FakeNative : GridNative {
    val log = mutableListOf<String>()
    val egls = mutableListOf<FakeEgl>()
    val audioModules = mutableListOf<FakeAudio>()
    val factories = mutableListOf<FakeFactory>()
    val connections = mutableListOf<FakeConnection>()
    val sinks = mutableListOf<FakeSink>()
    var factoryFailure: Throwable? = null
    var connectFailure: Throwable? = null
    var sinkFailure: Throwable? = null
    val invalid = mutableSetOf<Surface>()

    inner class FakeEgl : GridNative.Egl {
        var released = 0
        override fun release() {
            released++
            log += "egl.release"
        }
    }

    inner class FakeAudio : GridNative.AudioModule {
        val mutes = mutableListOf<Boolean>()
        var released = 0
        override fun setSpeakerMute(mute: Boolean) {
            mutes += mute
            log += "audio.mute=$mute"
        }

        override fun release() {
            released++
            log += "audio.release"
        }
    }

    inner class FakeFactory : GridNative.Factory {
        var disposed = 0
        override fun connect(
            tile: Long, attempt: Long, signaling: WhepSignaling, scope: CoroutineScope, audioEnabled: Boolean, debug: Boolean,
            emit: (WhepEvent) -> Unit, onSample: (ReceiveSample) -> Unit
        ): GridNative.Connection {
            connectFailure?.let { throw it }
            return FakeConnection(tile, attempt, signaling, audioEnabled, emit, onSample).also { connections += it; log += "connect a=$attempt" }
        }

        override fun dispose() {
            disposed++
            log += "factory.dispose"
        }
    }

    inner class FakeConnection(
        val tile: Long, val attempt: Long, val signaling: WhepSignaling, var audio: Boolean, val emit: (WhepEvent) -> Unit, val onSample: (ReceiveSample) -> Unit
    ) : GridNative.Connection {
        val sinks = mutableListOf<GridNative.Sink>()
        val audioChanges = mutableListOf<Boolean>()
        var started = 0
        var closed = 0
        override fun start(sinks: Collection<GridNative.Sink>) {
            started++
            this.sinks += sinks
            log += "start a=$attempt sinks=${sinks.map { (it as FakeSink).name }}"
        }

        override fun addSink(sink: GridNative.Sink) {
            sinks += sink
            log += "addSink a=$attempt ${(sink as FakeSink).name}"
        }

        override fun removeSink(sink: GridNative.Sink) {
            sinks -= sink
            log += "removeSink a=$attempt ${(sink as FakeSink).name}"
        }

        override fun setAudioEnabled(enabled: Boolean) {
            audio = enabled
            audioChanges += enabled
            log += "audio a=$attempt $enabled"
        }

        override fun close() {
            closed++
            log += "close a=$attempt"
        }

        fun sample(atMs: Long, rx: Long, dec: Long, drop: Long = 0, lost: Long = 0) =
            onSample(ReceiveSample(atMs, "H264", null, null, 1920, 1080, rx, dec, drop, 0, 0, lost))
    }

    inner class FakeSink(val name: String, val surface: Surface, val onRenderThreadFailure: (Throwable) -> Unit) : GridNative.Sink {
        val listeners = mutableListOf<(Int, Int) -> Unit>()
        var surfaceCallback: (() -> Unit)? = null
        var surfaceReleases = 0
        var released = 0
        override fun expectFrame(onFrame: (width: Int, height: Int) -> Unit) {
            listeners += onFrame
        }

        override fun releaseSurfaceAsync(done: () -> Unit) {
            surfaceReleases++
            surfaceCallback = done
            log += "releaseSurface $name"
        }

        override fun release() {
            released++
            log += "sink.release $name"
        }

        /** The render thread draws a frame: every waiting listener fires once, as `EglRenderer` frame listeners do. */
        fun draw(width: Int, height: Int) {
            val waiting = listeners.toList()
            listeners.clear()
            waiting.forEach { it(width, height) }
        }

        /** The render thread lets go of the surface. */
        fun letGo() {
            surfaceCallback?.invoke()
            surfaceCallback = null
        }
    }

    var libraryCalls = 0

    override fun ensureLibrary() {
        libraryCalls++
        log += "library"
    }

    override fun isValid(surface: Surface): Boolean = surface !in invalid

    override fun createEgl(): GridNative.Egl = FakeEgl().also { egls += it; log += "egl.create" }

    override fun createAudioModule(): GridNative.AudioModule = FakeAudio().also { audioModules += it; log += "audio.create" }

    override fun createFactory(egl: GridNative.Egl, audioModule: GridNative.AudioModule): GridNative.Factory {
        factoryFailure?.let { throw it }
        return FakeFactory().also { factories += it; log += "factory.create" }
    }

    override fun createSink(name: String, egl: GridNative.Egl, surface: Surface, onRenderThreadFailure: (Throwable) -> Unit): GridNative.Sink {
        sinkFailure?.let { throw it }
        return FakeSink(name, surface, onRenderThreadFailure).also { sinks += it; log += "sink.create $name" }
    }

    fun sinkOf(surface: Surface): FakeSink = sinks.last { it.surface === surface }
}

internal class FakeSignaling(val secret: String) : WhepSignaling {
    override suspend fun exchange(offerSdp: String): String = error("not used")
    override suspend fun close() = Unit
    override fun toString(): String = "FakeSignaling($secret)"
}

/** The engine with fakes and a collector that sees every event the moment it is emitted. */
internal class GridRig {
    val native = FakeNative()
    val thread = ManualThread()
    val engine: GridEngine
    val events = Collections.synchronizedList(mutableListOf<GridEvent>())
    private val collector = CoroutineScope(Dispatchers.Unconfined + Job())

    init {
        GridTestLog.ensure()
        engine = GridEngine(native, thread)
        collector.launch(start = CoroutineStart.UNDISPATCHED) { engine.events.collect { events += it } }
    }

    fun surface(): Surface = Surface(SurfaceTexture(0))

    fun close() = collector.cancel()

    /** Events emitted since the last call. */
    fun take(): List<GridEvent> = synchronized(events) { events.toList().also { events.clear() } }

    inline fun <reified T : WhepEvent> tileEvents(): List<Pair<Long, T>> =
        take().filterIsInstance<GridEvent.Tile>().mapNotNull { e -> (e.event as? T)?.let { e.tile to it } }
}
