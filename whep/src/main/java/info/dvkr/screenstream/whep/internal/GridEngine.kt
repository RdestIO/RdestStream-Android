package info.dvkr.screenstream.whep.internal

import android.content.Context
import android.view.Surface
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.DiagnosticStats
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.whep.WhepEvent
import info.dvkr.screenstream.whep.WhepSignaling
import info.dvkr.screenstream.whep.grid.GridEvent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The grid's receiver: one factory (decoders only), EGL context, audio module and thread (WHEP-GRID) for all tiles; per
 * tile a [WhepConnection], per attached surface a [SurfaceSink] with its own render thread. Every public call only posts to
 * WHEP-GRID, where every native call and every dispose runs. [GridNative] and [GridThread] are the library and the thread:
 * [WebRtcGridNative] and [HandlerGridThread] on a phone, fakes in JVM tests.
 */
internal class GridEngine(private val native: GridNative, private val thread: GridThread) {

    constructor(appContext: Context) : this(WebRtcGridNative(appContext), HandlerGridThread("WHEP-GRID"))

    private companion object {
        private const val TICK_MS = 2_000L
    }

    private class Tile {
        var connection: GridNative.Connection? = null

        // The running attempt (null once stopped) and the latest one (−1 before the first), which SurfaceFailed carries.
        var attempt: Long? = null
        var lastAttempt = -1L
        val sinks = LinkedHashMap<Surface, GridNative.Sink>()

        // The sinks that reported the running attempt's first frame.
        val drawn = HashSet<GridNative.Sink>()

        // GRIDSTAT only: the running attempt's latest sample and the one the previous tick logged.
        var latestSample: ReceiveSample? = null
        var loggedSample: ReceiveSample? = null
    }

    private val handler = thread.handler
    private val scope = CoroutineScope(
        SupervisorJob() + thread.dispatcher + CoroutineExceptionHandler { _, cause ->
            XLog.e(getLog("WHEP-GRID", "${cause.javaClass.simpleName}: ${cause.message}"), cause)
        }
    )
    private val queue = GridEventQueue()
    private val released = AtomicBoolean(false)

    /** Nothing once [release] is called, also not what was emitted before and not yet collected. */
    val events: Flow<GridEvent> = queue.events.filter { !released.get() }

    // WHEP-GRID only.
    private var egl: GridNative.Egl? = null
    private var audioModule: GridNative.AudioModule? = null
    private var factory: GridNative.Factory? = null
    private var unavailable: String? = null
    private var soundTile: Long? = null
    private val tiles = HashMap<Long, Tile>()

    private class Detach(val surface: Surface, val done: Once) {
        // WHEP-GRID: detaches that cancelled an attach waiting for this one; they call back after it.
        val chained = mutableListOf<Once>()
    }

    // Detached sinks whose render thread is letting go of the surface, with the host's callback.
    private val detaching = LinkedHashMap<GridNative.Sink, Detach>()

    // Surfaces attached again while their earlier sink is in [detaching], with their tile: attached when it is released.
    private val waitingAttach = LinkedHashMap<Surface, Long>()
    private val pageLoad = PageLoad()
    private var ticking = false
    private var sinkCount = 0

    fun play(tile: Long, attempt: Long, signaling: WhepSignaling) = onThread("play") {
        val state = tiles.getOrPut(tile, ::Tile)
        closeConnection(state)
        state.attempt = attempt
        state.lastAttempt = attempt
        state.drawn.clear()
        state.latestSample = null
        state.loggedSample = null
        val factory = factoryOrNull()
            ?: return@onThread emit(GridEvent.Tile(tile, WhepEvent.Unavailable(attempt, unavailable ?: "receiver released")))
        try {
            state.sinks.forEach { (surface, sink) -> sink.expectFrame(firstFrame(tile, attempt, surface, sink)) }
            val connection = factory.connect(
                tile, attempt, signaling, scope, audioEnabled = tile == soundTile, debug = DiagnosticStats.enabled(),
                emit = { emit(GridEvent.Tile(tile, it)) },
                onSample = {
                    pageLoad.sample(tile, attempt, it.atMs, it.framesReceived, it.framesDecoded, it.framesDropped, it.packetsLost)
                    if (state.attempt == attempt) state.latestSample = it
                }
            )
            state.connection = connection
            connection.start(state.sinks.values.toList())
            startTicking()
        } catch (cause: Throwable) {
            XLog.w(getLog("play", "tile=$tile attempt=$attempt ${cause.javaClass.simpleName}"))
            closeConnection(state)
            emit(GridEvent.Tile(tile, WhepEvent.Lost(attempt, "receiver error: ${cause.javaClass.simpleName}")))
        }
    }

    fun stop(tile: Long) = onThread("stop") {
        val state = tiles[tile] ?: return@onThread
        closeConnection(state)
        state.attempt = null
        state.drawn.clear()
        pageLoad.forget(tile)
    }

    fun setSoundTile(tile: Long?) = onThread("setSoundTile") {
        soundTile = tile
        // Off before on: never two tiles' sound at once.
        tiles.forEach { (key, state) -> if (key != tile) state.connection?.setAudioEnabled(false) }
        tile?.let { tiles[it] }?.connection?.setAudioEnabled(true)
        audioModule?.setSpeakerMute(tile == null)
    }

    fun attachSurface(tile: Long, surface: Surface) = onThread("attachSurface") { attach(tile, surface) }

    fun detachSurface(tile: Long, surface: Surface, done: () -> Unit) {
        val once = Once(done)
        // Not skipped after release: a detach queued behind the teardown finds no sink and calls back at once.
        val posted = handler.post {
            try {
                detach(tile, surface, once)
            } catch (cause: Throwable) {
                XLog.w(getLog("detachSurface", "${cause.javaClass.simpleName}: ${cause.message}"), cause)
                once()
            }
        }
        if (!posted) once()
    }

    fun resetLoad() = onThread("resetLoad") { pageLoad.reset(thread.now()) }

    fun release(done: () -> Unit) {
        val once = Once(done)
        if (!released.compareAndSet(false, true)) return once()
        if (!handler.post { teardown(once) }) {
            XLog.w(getLog("release", "WHEP-GRID is gone"))
            once()
        }
    }

    // WHEP-GRID, once. The connections first (each PeerConnection feeds renderers and decodes through the factory), then
    // the renderers, attached or still letting go of a surface, the factory, the EGL context its decoders and the renderers
    // share, the audio module, the thread.
    private fun teardown(done: () -> Unit) {
        try {
            ticking = false
            tiles.values.forEach { state -> guard("teardown") { state.connection?.close() }; state.connection = null }
            val sinks = tiles.values.flatMap { it.sinks.values } + detaching.keys
            val callbacks = detaching.values.flatMap { listOf(it.done) + it.chained }
            tiles.clear()
            detaching.clear()
            waitingAttach.clear()
            sinks.forEach { sink -> guard("teardown") { sink.release() } }
            callbacks.forEach { it() }
            guard("teardown") { factory?.dispose() }
            factory = null
            guard("teardown") { egl?.release() }
            egl = null
            guard("teardown") { audioModule?.release() }
            audioModule = null
            scope.cancel()
            thread.quitSafely()
        } finally {
            done()
        }
    }

    // WHEP-GRID. A second EGL window surface on a window the earlier sink still holds would fail: such an attach waits.
    private fun attach(tile: Long, surface: Surface) {
        if (detaching.values.any { it.surface === surface }) {
            waitingAttach[surface] = tile
            return
        }
        val state = tiles.getOrPut(tile, ::Tile)
        if (state.sinks.containsKey(surface)) return
        if (!native.isValid(surface)) return emit(surfaceFailed(tile, state, surface, "surface not valid"))
        factoryOrNull() ?: return emit(surfaceFailed(tile, state, surface, unavailable ?: "receiver released"))
        val egl = egl ?: return
        val self = AtomicReference<GridNative.Sink>()
        val sink = try {
            native.createSink("grid-$tile-${++sinkCount}", egl, surface) { cause -> renderThreadFailed(tile, surface, self, cause) }
        } catch (cause: Throwable) {
            XLog.w(getLog("attachSurface", "tile=$tile ${cause.javaClass.simpleName}: ${cause.message}"), cause)
            return emit(surfaceFailed(tile, state, surface, "renderer not created: ${cause.javaClass.simpleName}"))
        }
        self.set(sink)
        state.sinks[surface] = sink
        state.attempt?.let { attempt -> sink.expectFrame(firstFrame(tile, attempt, surface, sink)) }
        state.connection?.addSink(sink)
    }

    // WHEP-GRID, also after release.
    private fun detach(tile: Long, surface: Surface, done: Once) {
        if (waitingAttach[surface] == tile) {
            waitingAttach.remove(surface)
            // The earlier sink's render thread may still hold the window: call back when it has let go.
            val earlier = detaching.values.firstOrNull { it.surface === surface } ?: return done()
            earlier.chained += done
            return
        }
        val state = tiles[tile]
        val sink = state?.sinks?.remove(surface) ?: return done()
        state.drawn.remove(sink)
        guard("detachSurface") { state.connection?.removeSink(sink) }
        detaching[sink] = Detach(surface, done)
        try {
            // On the render thread, or here when it is gone.
            sink.releaseSurfaceAsync {
                done()
                handler.post { surfaceReleased(sink) }
            }
        } catch (cause: Throwable) {
            XLog.w(getLog("detachSurface", "${cause.javaClass.simpleName}: ${cause.message}"), cause)
            surfaceReleased(sink)
            done()
        }
    }

    // WHEP-GRID: the render thread let go of a detached sink's surface. After the teardown the sink is gone already.
    private fun surfaceReleased(sink: GridNative.Sink) {
        val detached = detaching.remove(sink) ?: return
        guard("surfaceReleased") { sink.release() }
        detached.chained.forEach { it() }
        attachWaiting(detached.surface)
    }

    private fun attachWaiting(surface: Surface) {
        if (released.get()) return
        val tile = waitingAttach.remove(surface) ?: return
        guard("attachSurface") { attach(tile, surface) }
    }

    // The listener for [attempt]'s first frame drawn by [sink]: render thread → WHEP-GRID. Reported once per attempt and
    // attached sink; a listener left from an earlier attempt that never drew fires on a later frame and is dropped here.
    private fun firstFrame(tile: Long, attempt: Long, surface: Surface, sink: GridNative.Sink): (Int, Int) -> Unit = { width, height ->
        onThread("frameDrawn") {
            val state = tiles[tile] ?: return@onThread
            if (state.attempt != attempt || state.sinks[surface] !== sink || !state.drawn.add(sink)) return@onThread
            emit(GridEvent.FrameDrawn(tile, attempt, surface, width, height))
        }
    }

    // The dying render thread of [self]: its renderer draws nothing more, and a surface release it had queued never runs.
    private fun renderThreadFailed(tile: Long, surface: Surface, self: AtomicReference<GridNative.Sink>, cause: Throwable) {
        XLog.w(getLog("renderThreadFailed", "tile=$tile ${cause.javaClass.simpleName}: ${cause.message}"), cause)
        onThread("renderThreadFailed") {
            val failed = self.get() ?: return@onThread
            val state = tiles[tile]
            if (state != null && state.sinks[surface] === failed) {
                state.sinks.remove(surface)
                state.drawn.remove(failed)
                guard("renderThreadFailed") { state.connection?.removeSink(failed) }
                guard("renderThreadFailed") { failed.release() }
                emit(surfaceFailed(tile, state, surface, "render thread failed: ${cause.javaClass.simpleName}"))
            } else {
                val detached = detaching.remove(failed) ?: return@onThread
                guard("renderThreadFailed") { failed.release() }
                detached.done()
                detached.chained.forEach { it() }
                attachWaiting(detached.surface)
            }
        }
    }

    // WHEP-GRID: every 2 s while a tile has a connection.
    private fun startTicking() {
        if (ticking) return
        ticking = true
        handler.postDelayed(TICK_MS) { guard("tick") { tick() } }
    }

    private fun tick() {
        if (released.get() || !ticking) return
        if (tiles.values.none { it.connection != null }) {
            ticking = false
            return
        }
        val report = pageLoad.tick(thread.now())
        report.overloaded?.let { emit(GridEvent.Overloaded(it)) }
        report.noDecoder.forEach { emit(GridEvent.NoDecoder(it.tile, it.attempt, dropped = it in report.droppedBesideDecoding)) }
        report.rates.forEach { emit(GridEvent.Rate(it.tile, it.attempt, it.fps)) }
        if (DiagnosticStats.enabled()) logStats()
        handler.postDelayed(TICK_MS) { guard("tick") { tick() } }
    }

    // GRIDSTAT: the page and every tile over the samples since the previous tick.
    private fun logStats() {
        var connections = 0
        var decoded = 0.0
        var dropped = 0.0
        var lost = 0L
        val lines = mutableListOf<String>()
        tiles.forEach { (tile, state) ->
            if (state.connection == null) return@forEach
            connections++
            val latest = state.latestSample ?: return@forEach
            val logged = state.loggedSample
            state.loggedSample = latest
            if (logged == null || latest.atMs <= logged.atMs) return@forEach
            val seconds = (latest.atMs - logged.atMs) / 1_000.0
            val dec = (latest.framesDecoded - logged.framesDecoded) / seconds
            val drop = (latest.framesDropped - logged.framesDropped) / seconds
            decoded += dec
            dropped += drop
            lost += (latest.packetsLost - logged.packetsLost).coerceAtLeast(0)
            lines += String.format(
                Locale.ROOT, "GRIDSTAT tile=%d attempt=%d rx=%.1f dec=%.1f drop=%.1f",
                tile, state.attempt ?: -1, (latest.framesReceived - logged.framesReceived) / seconds, dec, drop
            )
        }
        XLog.d(
            getLog(
                "stats", String.format(
                    Locale.ROOT, "GRIDSTAT page window=%d tiles=%d dec=%.1f drop=%.1f lost=%d", pageLoad.window, connections, decoded, dropped, lost
                )
            )
        )
        lines.forEach { XLog.d(getLog("stats", it)) }
    }

    private fun surfaceFailed(tile: Long, state: Tile, surface: Surface, cause: String): GridEvent =
        GridEvent.Tile(tile, WhepEvent.SurfaceFailed(state.lastAttempt, surface, cause))

    private fun closeConnection(state: Tile) {
        state.connection?.close()
        state.connection = null
    }

    private fun emit(event: GridEvent) {
        if (released.get()) return
        if (!queue.offer(event)) XLog.w(getLog("emit", "dropped $event"))
    }

    private fun onThread(what: String, block: () -> Unit) {
        if (released.get()) return
        guard(what) {
            if (!handler.post { if (!released.get()) guard(what, block) }) XLog.w(getLog(what, "WHEP-GRID is gone"))
        }
    }

    private inline fun guard(what: String, block: () -> Unit) {
        try {
            block()
        } catch (cause: Throwable) {
            XLog.w(getLog(what, "${cause.javaClass.simpleName}: ${cause.message}"), cause)
        }
    }

    // WHEP-GRID. Made by the first play or attachSurface; a failure is permanent for this engine.
    private fun factoryOrNull(): GridNative.Factory? {
        factory?.let { return it }
        if (released.get() || unavailable != null) return null
        return try {
            native.ensureLibrary()
            val egl = egl ?: native.createEgl().also { egl = it }
            val audio = audioModule ?: native.createAudioModule().also { audioModule = it }
            audio.setSpeakerMute(soundTile == null)
            native.createFactory(egl, audio).also { factory = it }
        } catch (cause: Throwable) {
            XLog.e(getLog("factoryOrNull", "${cause.javaClass.simpleName}: ${cause.message}"), cause)
            unavailable = "factory not created: ${cause.javaClass.simpleName}"
            null
        }
    }
}

/** Runs its block at most once, from any thread; what the block throws is logged. */
private class Once(private val block: () -> Unit) : () -> Unit {
    private val done = AtomicBoolean(false)

    override fun invoke() {
        if (!done.compareAndSet(false, true)) return
        try {
            block()
        } catch (cause: Throwable) {
            XLog.w(getLog("Once", "${cause.javaClass.simpleName}: ${cause.message}"), cause)
        }
    }
}
