package info.dvkr.screenstream.viewer.grid

import android.os.SystemClock
import android.view.Surface
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.network.ServerHttpClients
import info.dvkr.screenstream.ui.preview.FullScreenOrientation
import info.dvkr.screenstream.viewer.Playback
import info.dvkr.screenstream.viewer.PreviewEffect
import info.dvkr.screenstream.viewer.PreviewInput
import info.dvkr.screenstream.viewer.ViewerApiError
import info.dvkr.screenstream.viewer.ViewerStream
import info.dvkr.screenstream.viewer.WhepHttpSignaling
import info.dvkr.screenstream.viewer.views.ViewDetail
import info.dvkr.screenstream.whep.WhepEvent
import info.dvkr.screenstream.whep.WhepSignaling
import info.dvkr.screenstream.whep.grid.GridEvent
import info.dvkr.screenstream.whep.grid.GridPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeoutException

/**
 * Runs the grid of one view at a time. [GridMachine] takes every decision; this carries out its effects against the view reads, the
 * playback requests, the grid player, the timers and the thumbnails, and feeds their answers back. Nothing runs before the first [open].
 *
 * Every call and every answer is carried out on [dispatcher], one at a time, in the order it came: the next input reaches the machine only
 * once the effects of the step before have run. A grid's work runs under a scope of its own that ends with the grid; a failure ends the
 * grid, never more. A new grid player, and the single preview "Window" opens, wait until the player before has been released, at most
 * [RELEASE_WAIT_MS]; its connections and surfaces count against [MAX_CONNECTIONS] until it calls back. The player gets the surfaces of the
 * page shown only. The single preview's sound and the grid's are never on together ([singleSound], [muteSingle]). [openSingle] opens the
 * stream's single preview in its floating window; false when the window could not be asked for.
 *
 * It holds the orientation an enlarged tile's full screen goes back to ([FullScreenOrientation]): the grid's state outlives the activity.
 */
internal class ViewGridController(
    private val readView: suspend (viewId: String) -> ViewDetail,
    private val playback: suspend (streamId: String) -> Playback,
    private val thumbnail: suspend (streamId: String) -> ByteArray?,
    private val loggedIn: Flow<Boolean>,
    private val singlePreview: Flow<SinglePreview>,
    private val openSingle: (ViewerStream) -> Boolean,
    private val singleSound: Flow<Boolean>,
    private val muteSingle: () -> Unit,
    private val newPlayer: () -> GridPlayer,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val delay: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    private val whepClients: Lazy<ServerHttpClients> = lazy { WhepHttpSignaling.newClients() },
    private val clientDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val next: (GridState, GridInput, Long) -> GridStep = GridMachine::next
) : FullScreenOrientation {

    override var orientationBeforeFullScreen: Int? = null

    private val mutableState = MutableStateFlow<GridState?>(null)

    /** The open grid; null while none is. */
    val state: StateFlow<GridState?> = mutableState.asStateFlow()

    private val mutableViewGone = MutableStateFlow(false)

    /** The last grid ended because its view is gone, until [consumeViewGone]. */
    val viewGone: StateFlow<Boolean> = mutableViewGone.asStateFlow()

    private val mutableDrawn = MutableStateFlow<Set<Surface>>(emptySet())

    /** Attached surfaces the grid player has drawn a frame to since they were attached, or since that player was made. */
    val drawnSurfaces: StateFlow<Set<Surface>> = mutableDrawn.asStateFlow()

    private val mutableFailed = MutableStateFlow<Set<Surface>>(emptySet())

    /** Attached surfaces the grid player could not draw to; a surface leaves the set when it is detached or attached again. */
    val failedSurfaces: StateFlow<Set<Surface>> = mutableFailed.asStateFlow()

    private val mutableThumbnails = MutableStateFlow<Map<Long, ByteArray>>(emptyMap())

    /** The latest thumbnail (JPEG) of each tile paused since its last start, by key. */
    val thumbnails: StateFlow<Map<Long, ByteArray>> = mutableThumbnails.asStateFlow()

    private val mutableWindowAsked = MutableStateFlow(false)

    /**
     * The open grid, in the foreground, handed over to a single preview whose window was asked for: the screen leaves for it, until
     * [consumeWindowAsked]. Forgotten when the grid goes to the background or ends: the app is not sent away again on its return.
     */
    val windowAsked: StateFlow<Boolean> = mutableWindowAsked.asStateFlow()

    // Built on first use, so creating the controller touches no dispatcher. A grid's work has a handler of its own.
    private val scope: CoroutineScope by lazy {
        CoroutineScope(SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, cause ->
            XLog.e(getLog("scope", "Unhandled ${cause.javaClass.simpleName}"))
        })
    }

    /** One open grid; [scope] holds all its work, ends with it, and a failure in it closes this grid only. */
    private inner class Grid(var state: GridState) {
        val scope = CoroutineScope(
            this@ViewGridController.scope.coroutineContext + SupervisorJob(this@ViewGridController.scope.coroutineContext.job) +
                CoroutineExceptionHandler { _, cause -> failed(this, cause) }
        )
        val tileJobs = HashMap<Long, Job>() // The request, wait or watch each tile's machine awaits
        var turnTimer: Job? = null
        val playbacks = HashMap<Long, HashMap<Long, Playback>>() // By tile, then by request id
        val waitingPlays = LinkedHashMap<Long, Pair<Long, WhepSignaling>>() // Attempts to play once the player before is released
        var reading = false
        var readToken = 0L
        var readJob: Job? = null
        var readWait: Job? = null
        val framesLogged = HashMap<Long, Long>() // The attempt whose first frame each tile logged last
    }

    /**
     * A player being released and the connections it may still hold. It holds the gate (the next player, the single preview) until its
     * callback or [RELEASE_WAIT_MS], whichever comes first, and counts against [MAX_CONNECTIONS] until its callback.
     */
    private class Release(val player: GridPlayer, val startedAtMs: Long, val connections: Int) {
        var holdsGate = true
        var deadline: Job? = null
    }

    /**
     * A surface the screen attached for tile [key], [attached] until the screen detaches it. [holder]: the player that has it, the current
     * one or one being released, until that player's detach callback or release callback; [lettingGo]: a detach of it is under way.
     * [released]: the screen's callback, run once the screen has detached it and no player has it. [failed]: the player could not draw to
     * it; not given again until the screen attaches it again.
     */
    private class SurfaceUse(var key: Long) {
        var attached = true
        var holder: GridPlayer? = null
        var lettingGo = false
        var released: (() -> Unit)? = null
        var failed = false
    }

    // The dispatcher's thread only.
    private val commands = ArrayDeque<() -> Unit>()
    private var draining = false
    private var stepping = false
    private var grid: Grid? = null
    private var ended: GridState? = null // The last grid's final state, which the next one's keys and ids go on after
    private var player: GridPlayer? = null
    private var playerEvents: Job? = null
    private val connected = LinkedHashSet<Long>() // Tiles with a connection on [player]
    private val stopping = LinkedHashSet<Long>() // Tiles [player] was asked to stop since its last play, which may still be connected
    private val uses = LinkedHashMap<Surface, SurfaceUse>()
    private val releases = ArrayList<Release>() // Until their callbacks
    private val afterRelease = ArrayList<Pair<Grid, () -> Unit>>()

    /** Closes the open grid, if any, and opens [viewId]'s with [perPage] tiles a page. */
    fun open(viewId: String, name: String, perPage: Int): Unit = post {
        grid?.let { step(it, GridInput.Close) }
        val opened = Grid(GridMachine.open(viewId, name, perPage, after = ended))
        grid = opened
        mutableState.value = opened.state
        XLog.i(getLog("open", "GRID open perPage=${opened.state.perPage}"))
        opened.scope.launchNow { loggedIn.collect { if (!it) input(opened, GridInput.Close) } }
        opened.scope.launchNow { singlePreview.distinctUntilChanged().collect { input(opened, GridInput.Single(it)) } }
        opened.scope.launchNow {
            singleSound.distinctUntilChanged().collect { on ->
                if (on) command { if (grid === opened) opened.state.sound?.let { step(opened, GridInput.SoundTap(it)) } }
            }
        }
    }

    /** Ends the open grid without a message. */
    fun close(): Unit = post { grid?.let { step(it, GridInput.Close) } }

    fun consumeViewGone(): Unit = post { mutableViewGone.value = false }

    fun setForeground(foreground: Boolean): Unit = toOpenGrid(GridInput.Foreground(foreground))

    /** A full screen of the app is over the grid, the single preview's included while it shows its close message. */
    fun setCovered(covered: Boolean): Unit = toOpenGrid(GridInput.Covered(covered))

    fun setPerPage(perPage: Int): Unit = toOpenGrid(GridInput.PerPage(perPage))

    fun showPage(index: Int): Unit = toOpenGrid(GridInput.Page(index))

    fun tap(key: Long): Unit = toOpenGrid(GridInput.Tap(key))

    fun soundTap(key: Long): Unit = toOpenGrid(GridInput.SoundTap(key))

    /** "Window" on the enlarged tile; the screen asks for the "display over other apps" permission first. */
    fun window(key: Long): Unit = toOpenGrid(GridInput.Window(key))

    /** The enlarged tile goes back into the grid: another full screen takes its place, or the app has left for "Window"'s window. */
    fun shrink(): Unit = toOpenGrid(GridInput.Shrink)

    /** The system Back: an enlarged tile goes back into the grid, else the grid closes. */
    fun back(): Unit = toOpenGrid(GridInput.Back)

    fun consumeWindowAsked(): Unit = post { mutableWindowAsked.value = false }

    /** Reads the view at once, unless a read is under way. */
    fun retry(): Unit = post { grid?.takeIf { it.state.active }?.let(::readNow) }

    /**
     * The tile's surface, kept until [detachSurface]. The grid player gets it while the tile is on the page shown, as soon as the player
     * has room: it lets go of the page left first and never has more surfaces than a page holds. Until then the surface gets no frame.
     */
    fun attachSurface(key: Long, surface: Surface): Unit = post { attach(key, surface) }

    /** [released] runs on [dispatcher] once no player touches [surface]: at once if none has it. */
    fun detachSurface(key: Long, surface: Surface, released: () -> Unit): Unit = post { detach(surface, released) }

    private fun toOpenGrid(input: GridInput) = post { grid?.let { step(it, input) } }

    // A coroutine of [g] failed: [g] closes, if it is still the open grid.
    private fun failed(g: Grid, cause: Throwable) {
        XLog.e(getLog("grid", "Unhandled ${cause.javaClass.simpleName}"))
        post { if (grid === g) step(g, GridInput.Close) }
    }

    private fun post(block: () -> Unit) {
        scope.launch { command(block) }
    }

    // Started in place, up to its first suspension: an effect's work begins in the step that asks for it, whatever the dispatcher.
    private fun CoroutineScope.launchNow(block: suspend CoroutineScope.() -> Unit): Job = launch(start = CoroutineStart.UNDISPATCHED, block = block)

    private fun input(g: Grid, input: GridInput) = command { if (grid === g) step(g, input) }

    // One at a time: a command issued while one runs, a step's effects included, waits until it is done.
    private fun command(block: () -> Unit) {
        commands.addLast(block)
        if (draining) return
        draining = true
        try {
            while (true) {
                val next = commands.removeFirstOrNull() ?: break
                try {
                    next()
                } catch (cause: Exception) {
                    XLog.e(getLog("command", "Failed: ${cause.javaClass.simpleName}. Closing the grid."), cause)
                    grid?.let { end(it, GridEnd.CLOSED) }
                }
            }
        } finally {
            draining = false
        }
    }

    // Effects never step the machine themselves: what they bring back waits in the queue until this step is done.
    private fun step(g: Grid, input: GridInput) {
        check(!stepping) { "a step inside a step" }
        stepping = true
        try {
            val before = g.state
            val result = next(before, input, clock())
            g.state = result.state
            mutableState.value = result.state
            if (!result.state.foreground) mutableWindowAsked.value = false
            dropStaleWork(g, before, result.state)
            logStep(g, before, input, result)
            for (effect in result.effects) {
                if (grid !== g) return
                carryOut(g, effect, input)
            }
            if (grid !== g) return
            pruneThumbnails(g)
            reconcile()
            val active = g.state.active
            when {
                active && !before.active -> readNow(g)
                !active && before.active -> stopReads(g)
                active && (input is GridInput.Read || input is GridInput.ReadFailed) -> readLater(g)
            }
        } finally {
            stepping = false
        }
    }

    // A tile's pending job ends when its machine no longer awaits it; the turn's timer is not a tile's job: a restart changes the pending
    // id in the very step that arms it.
    private fun dropStaleWork(g: Grid, before: GridState, after: GridState) {
        val now = after.tiles.associateBy { it.key }
        for (tile in before.tiles) {
            val machine = now[tile.key]?.machine
            if (machine == null || machine.pending != tile.machine?.pending) g.tileJobs.remove(tile.key)?.cancel()
            if (machine == null) g.playbacks.remove(tile.key)
        }
    }

    private fun carryOut(g: Grid, effect: GridEffect, input: GridInput) {
        when (effect) {
            is GridEffect.Tile -> tileEffect(g, effect.key, effect.effect, input)
            is GridEffect.StartTimer -> {
                g.turnTimer?.cancel()
                g.turnTimer = g.scope.launchNow {
                    delay(effect.delayMs)
                    input(g, GridInput.StartTimedOut(effect.key, effect.seq))
                }
            }

            is GridEffect.Sound -> {
                player?.let { guarded("setSoundTile") { it.setSoundTile(effect.key) } }
                if (effect.key != null) guarded("muteSingle") { muteSingle() }
            }

            GridEffect.ResetLoad -> player?.let { guarded("resetLoad") { it.resetLoad() } }
            GridEffect.ReleasePlayer -> releasePlayer(g)
            is GridEffect.Thumbnail -> fetchThumbnail(g, effect.key)
            is GridEffect.OpenSingle -> afterReleased(g) { openSingleOrClose(g, effect.stream) }
            is GridEffect.End -> end(g, effect.end)
        }
    }

    private fun tileEffect(g: Grid, key: Long, effect: PreviewEffect, input: GridInput) {
        when (effect) {
            is PreviewEffect.RequestPlayback -> requestPlayback(g, key, effect.id)
            is PreviewEffect.StartWhep -> startWhep(g, key, effect.attempt, input)
            PreviewEffect.StopWhep -> {
                g.waitingPlays.remove(key)
                if (connected.remove(key)) stopping += key
                player?.let { guarded("stop") { it.stop(key) } }
            }

            is PreviewEffect.Wait -> awaitAnswer(g, key, effect.id) {
                delay(effect.delayMs)
                input(g, GridInput.Machine(key, PreviewInput.TimerFired(effect.id)))
            }

            is PreviewEffect.WatchConnection -> awaitAnswer(g, key, effect.id) {
                delay(effect.delayMs)
                input(g, GridInput.Machine(key, PreviewInput.ConnectedFor10s(effect.id)))
            }

            // The machine answers polls and access checks from the view reads; the grid has no list to refresh.
            is PreviewEffect.Poll, is PreviewEffect.CheckAccess, PreviewEffect.RefreshList -> Unit
        }
    }

    private fun awaitAnswer(g: Grid, key: Long, id: Long, block: suspend () -> Unit) = keepPending(g, key, id, g.scope.launchNow { block() })

    // Kept as the tile's pending job only while its machine still awaits [id]: run in place, the job may be done already.
    private fun keepPending(g: Grid, key: Long, id: Long, job: Job) {
        if (job.isActive && g.state.tiles.firstOrNull { it.key == key }?.machine?.pending == id) g.tileJobs[key] = job
    }

    // The machine hears back once: the playback, a failure, or a network failure after PLAYBACK_TIMEOUT_MS, whichever comes first. The
    // playback is kept under its request's id, so only the step that takes that id in plays it.
    private fun requestPlayback(g: Grid, key: Long, id: Long) {
        val streamId = g.state.tiles.firstOrNull { it.key == key }?.entry?.id ?: return
        val request = SupervisorJob(g.scope.coroutineContext.job)
        var answered = false
        fun answer(answer: GridInput) {
            if (answered) return
            answered = true
            request.cancel()
            input(g, answer)
        }
        val context = g.scope.coroutineContext + request
        CoroutineScope(context).launchNow {
            delay(PLAYBACK_TIMEOUT_MS)
            answer(GridInput.Machine(key, PreviewInput.PlaybackFailed(id, ViewerApiError.Network(TimeoutException("playback request")))))
        }
        CoroutineScope(context).launchNow {
            val issued = try {
                playback(streamId).also {
                    currentCoroutineContext().ensureActive()
                    prepareClient(it.whepUrl)
                }
            } catch (cause: ViewerApiError) {
                return@launchNow answer(GridInput.Machine(key, PreviewInput.PlaybackFailed(id, cause)))
            } catch (cause: CancellationException) {
                // A cancellation from inside the request while the tile still waits for it is a failed request.
                currentCoroutineContext().ensureActive()
                return@launchNow answer(GridInput.Machine(key, PreviewInput.PlaybackFailed(id, ViewerApiError.Network(cause))))
            } catch (cause: Exception) {
                XLog.w(getLog("requestPlayback", "Failed: ${cause.javaClass.simpleName}"))
                return@launchNow answer(GridInput.Machine(key, PreviewInput.PlaybackFailed(id, ViewerApiError.Unexpected(0, ""))))
            }
            if (!WhepHttpSignaling.accepts(issued.whepUrl)) {
                XLog.w(getLog("requestPlayback", "A WHEP address the player cannot send to"))
                return@launchNow answer(GridInput.Machine(key, PreviewInput.PlaybackUnusable(id)))
            }
            if (!answered) g.playbacks.getOrPut(key, ::HashMap)[id] = issued
            answer(GridInput.Machine(key, PreviewInput.PlaybackIssued(id)))
        }
        request.complete()
        keepPending(g, key, id, request)
    }

    // The client for the WHEP host is built on clientDispatcher, before the first attempt needs it; an address WhepHttpSignaling refuses
    // gets none, and the caller reports it unusable.
    private suspend fun prepareClient(whepUrl: String) {
        if (WhepHttpSignaling.accepts(whepUrl)) withContext(clientDispatcher) { whepClients.value.forUrl(whepUrl) }
    }

    private fun startWhep(g: Grid, key: Long, attempt: Long, input: GridInput) {
        val id = ((input as? GridInput.Machine)?.takeIf { it.key == key }?.input as? PreviewInput.PlaybackIssued)?.id
        val issued = id?.let { g.playbacks[key]?.get(it) }
        g.playbacks.remove(key)
        if (issued == null) {
            XLog.e(getLog("startWhep", "No playback for tile=$key attempt=$attempt"))
            return input(g, GridInput.Machine(key, PreviewInput.Unavailable(attempt)))
        }
        val signaling = WhepHttpSignaling(issued, whepClients.value.forUrl(issued.whepUrl))
        if (player == null && releases.any { it.holdsGate }) {
            g.waitingPlays[key] = attempt to signaling
            afterReleased(g) { playWaiting(g) }
        } else {
            play(g, key, attempt, signaling)
        }
    }

    // Never more tiles connected on the player than its page holds, and never more than MAX_CONNECTIONS together with the connections of
    // players whose release has not called back (ruling after the device trial: the 16th connection crashed the process); the single
    // preview's player is apart. A refused play is a connection lost at its start: the tile reconnects on the machine's back-off, in turn.
    private fun play(g: Grid, key: Long, attempt: Long, signaling: WhepSignaling) {
        val releasing = releases.sumOf { it.connections }
        if (key !in connected && (connected.size >= g.state.perPage || connected.size + releasing >= MAX_CONNECTIONS)) {
            XLog.i(getLog("play", "GRID refused tile=$key connected=${connected.size} releasing=$releasing"))
            return input(g, GridInput.Machine(key, PreviewInput.Lost(attempt)))
        }
        val target = player ?: createPlayer(g) ?: return input(g, GridInput.Machine(key, PreviewInput.Unavailable(attempt)))
        if (guarded("play") { target.play(key, attempt, signaling) }) {
            // The player's thread closes the stopped connections before it makes this one.
            stopping.clear()
            connected += key
        } else {
            input(g, GridInput.Machine(key, PreviewInput.Lost(attempt)))
        }
    }

    private fun playWaiting(g: Grid) {
        if (grid !== g) return
        val plays = g.waitingPlays.toList()
        g.waitingPlays.clear()
        for ((key, waiting) in plays) {
            val (attempt, signaling) = waiting
            if (g.state.tiles.firstOrNull { it.key == key }?.machine?.attempt == attempt) play(g, key, attempt, signaling)
        }
    }

    private fun createPlayer(g: Grid): GridPlayer? {
        val created = try {
            newPlayer()
        } catch (cause: Exception) {
            XLog.e(getLog("createPlayer", "Failed: ${cause.javaClass.simpleName}"), cause)
            return null
        }
        player = created
        guarded("setSoundTile") { created.setSoundTile(g.state.sound) }
        playerEvents = g.scope.launchNow { created.events.collect { onEvent(g, created, it) } }
        XLog.i(getLog("createPlayer", "GRID player"))
        reconcile()
        return created
    }

    private fun releasePlayer(g: Grid) {
        g.tileJobs.values.forEach { it.cancel() }
        g.tileJobs.clear()
        g.turnTimer?.cancel()
        g.turnTimer = null
        g.playbacks.clear()
        g.waitingPlays.clear()
        mutableDrawn.value = emptySet()
        // Counted before they are cleared: the step's stops ran just before, so the connections asked to stop are the ones that may live on.
        val alive = connected.size + stopping.size
        connected.clear()
        stopping.clear()
        val old = player ?: return
        player = null
        playerEvents?.cancel()
        playerEvents = null
        val release = Release(old, clock(), alive)
        releases += release
        XLog.i(getLog("releasePlayer", "GRID release connections=$alive"))
        release.deadline = scope.launchNow {
            delay(RELEASE_WAIT_MS)
            command { openGate(release, late = true) }
        }
        // A second release of the same player would call back at once, before its native objects are freed: it is never asked twice.
        if (!guarded("release") { old.release { post { released(release) } } }) released(release)
    }

    // The player's callback: its connections and surfaces are gone.
    private fun released(release: Release) {
        if (!releases.remove(release)) return
        XLog.i(getLog("released", "GRID released ms=${clock() - release.startedAtMs}"))
        uses.entries.toList().forEach { (surface, use) ->
            if (use.holder !== release.player) return@forEach
            use.holder = null
            use.lettingGo = false
            if (!use.attached) free(surface, use)
        }
        openGate(release, late = false)
        reconcile()
    }

    // At the callback or after RELEASE_WAIT_MS: what waited for the release goes on. A release past the wait still counts its connections.
    private fun openGate(release: Release, late: Boolean) {
        if (!release.holdsGate) return
        release.holdsGate = false
        release.deadline?.cancel()
        if (late) XLog.w(getLog("openGate", "GRID release past $RELEASE_WAIT_MS ms; its ${release.connections} connections still count"))
        if (releases.any { it.holdsGate }) return
        val waiting = afterRelease.toList()
        afterRelease.clear()
        waiting.forEach { (g, block) -> if (grid === g) block() }
    }

    private fun afterReleased(g: Grid, block: () -> Unit) {
        if (releases.none { it.holdsGate }) block() else afterRelease += g to block
    }

    // A single preview that cannot be asked to open would leave the grid handed over for good: the grid closes instead.
    private fun openSingleOrClose(g: Grid, stream: ViewerStream) {
        var windowAsked = false
        if (!guarded("openSingle") { windowAsked = openSingle(stream) }) return input(g, GridInput.Close)
        if (windowAsked && grid === g && g.state.foreground) mutableWindowAsked.value = true
    }

    private fun end(g: Grid, end: GridEnd) {
        if (player != null) releasePlayer(g)
        grid = null
        ended = g.state
        g.scope.cancel()
        afterRelease.removeAll { it.first === g }
        // Surfaces no player has are forgotten (their detach calls back at once); one a player still has goes back through that player.
        uses.entries.removeAll { it.value.holder == null }
        mutableState.value = null
        mutableViewGone.value = end == GridEnd.VIEW_GONE
        mutableWindowAsked.value = false
        mutableThumbnails.value = emptyMap()
        mutableDrawn.value = emptySet()
        mutableFailed.value = emptySet()
        XLog.i(getLog("end", "GRID end reason=${end.name.lowercase()}"))
    }

    private fun fetchThumbnail(g: Grid, key: Long) {
        val streamId = g.state.tiles.firstOrNull { it.key == key }?.entry?.id ?: return
        g.scope.launchNow {
            val bytes = try {
                thumbnail(streamId)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                XLog.w(getLog("thumbnail", "Dropped: ${cause.javaClass.simpleName}"))
                return@launchNow
            } ?: return@launchNow
            command {
                val tile = g.state.tiles.firstOrNull { it.key == key }
                if (grid === g && tile != null && (tile.status == TileStatus.Paused || tile.held == TileStatus.Paused)) {
                    mutableThumbnails.update { it + (key to bytes) }
                }
            }
        }
    }

    // A thumbnail lives while its tile is paused, or held to come back paused.
    private fun pruneThumbnails(g: Grid) {
        val shown = mutableThumbnails.value
        if (shown.isEmpty()) return
        val paused = g.state.tiles.filter { it.status == TileStatus.Paused || it.held == TileStatus.Paused }.mapTo(HashSet()) { it.key }
        if (shown.keys.any { it !in paused }) mutableThumbnails.value = shown.filterKeys { it in paused }
    }

    private fun readNow(g: Grid) {
        if (g.reading) return
        g.readWait?.cancel()
        g.readWait = null
        val token = ++g.readToken
        g.reading = true
        val job = g.scope.launchNow { read(g, token) }
        if (job.isActive) g.readJob = job
    }

    // The next read starts READ_INTERVAL_MS after the step that took the last one in, not at a fixed rate.
    private fun readLater(g: Grid) {
        if (g.reading) return
        g.readWait?.cancel()
        val token = g.readToken
        val job = g.scope.launchNow {
            delay(GridMachine.READ_INTERVAL_MS)
            command { if (grid === g && g.readToken == token && g.state.active) readNow(g) }
        }
        g.readWait = job.takeIf { it.isActive }
    }

    private fun stopReads(g: Grid) {
        g.readToken++
        g.reading = false
        g.readJob?.cancel()
        g.readJob = null
        g.readWait?.cancel()
        g.readWait = null
    }

    private suspend fun read(g: Grid, token: Long) {
        val startedAt = clock()
        val answer = try {
            val detail = readView(g.state.viewId)
            GridInput.Read(startedAt, detail.name, detail.streams)
        } catch (cause: ViewerApiError) {
            if (cause is ViewerApiError.Unexpected && cause.status == 404 && cause.code == VIEW_NOT_FOUND) GridInput.Gone
            else GridInput.ReadFailed(startedAt, cause)
        } catch (cause: CancellationException) {
            currentCoroutineContext().ensureActive()
            GridInput.ReadFailed(startedAt, ViewerApiError.Network(cause))
        } catch (cause: Exception) {
            XLog.w(getLog("read", "Failed: ${cause.javaClass.simpleName}"))
            GridInput.ReadFailed(startedAt, ViewerApiError.Unexpected(0, ""))
        }
        command {
            if (grid !== g || g.readToken != token) return@command
            g.reading = false
            g.readJob = null
            step(g, answer)
        }
    }

    private fun attach(key: Long, surface: Surface) {
        grid ?: return
        mutableFailed.update { it - surface }
        uses[surface]?.let { if (it.attached && it.key == key && !it.failed) return }
        mutableDrawn.update { it - surface }
        val use = uses.getOrPut(surface) { SurfaceUse(key) }
        // Under another tile: the player lets go of it under the old one first; reconcile gives it again after that detach's callback.
        if (use.key != key && use.holder != null && !use.lettingGo) letGo(surface, use)
        use.key = key
        use.attached = true
        use.failed = false
        // Attached again before its detach called back: the screen still uses it, so that detach's callback must not release it.
        use.released = null
        reconcile()
    }

    // The player that has the surface lets it go, also one being released: only its callback says the surface is free.
    private fun detach(surface: Surface, released: () -> Unit) {
        mutableFailed.update { it - surface }
        mutableDrawn.update { it - surface }
        val use = uses[surface] ?: return callBack(released)
        use.attached = false
        use.released = released
        when {
            use.holder == null -> free(surface, use)
            !use.lettingGo -> letGo(surface, use)
        }
    }

    /**
     * The player has the surfaces of the page shown only; never more at once than that page holds, and never more than MAX_CONNECTIONS over
     * every player alive. It lets go of the surfaces of a page left, and those count until its callback; a surface another player still has
     * waits for that player's callback.
     */
    private fun reconcile() {
        val current = player ?: return
        val state = grid?.state ?: return
        val shown = state.pictureKeys()
        uses.entries.toList().forEach { (surface, use) ->
            if (use.holder === current && !use.lettingGo && use.key !in shown) letGo(surface, use)
        }
        val page = minOf(state.perPage, MAX_CONNECTIONS)
        var mine = uses.values.count { it.holder === current }
        var everyone = uses.values.count { it.holder != null }
        for ((surface, use) in uses.entries.toList()) {
            if (mine >= page || everyone >= MAX_CONNECTIONS) break
            if (!use.attached || use.failed || use.holder != null || use.key !in shown) continue
            if (!guarded("attachSurface") { current.attachSurface(use.key, surface) }) continue
            use.holder = current
            mine++
            everyone++
        }
    }

    private fun letGo(surface: Surface, use: SurfaceUse) {
        val holder = use.holder ?: return
        use.lettingGo = true
        mutableDrawn.update { it - surface }
        if (!guarded("detachSurface") { holder.detachSurface(use.key, surface) { post { detached(surface, holder) } } }) detached(surface, holder)
    }

    private fun detached(surface: Surface, holder: GridPlayer) {
        val use = uses[surface]?.takeIf { it.holder === holder } ?: return
        use.holder = null
        use.lettingGo = false
        if (!use.attached) free(surface, use)
        reconcile()
    }

    private fun free(surface: Surface, use: SurfaceUse) {
        uses.remove(surface)
        use.released?.let(::callBack)
    }

    private fun callBack(released: () -> Unit) {
        guarded("released") { released() }
    }

    // The player keeps no renderer for a surface it reports failed; the surface waits until the screen attaches it again.
    private fun surfaceFailed(source: GridPlayer, key: Long, surface: Surface) {
        val use = uses[surface]?.takeIf { it.holder === source && it.key == key && !it.lettingGo } ?: return
        use.holder = null
        use.failed = true
        mutableDrawn.update { it - surface }
        mutableFailed.update { it + surface }
        reconcile()
    }

    private fun isCurrent(g: Grid, source: GridPlayer): Boolean = grid === g && player === source

    // Events of a released player, or of an earlier grid, are dropped: when they arrive and again when their turn comes.
    private fun onEvent(g: Grid, source: GridPlayer, event: GridEvent) {
        if (!isCurrent(g, source)) return
        val answer: GridInput = when (event) {
            is GridEvent.Tile -> when (val e = event.event) {
                is WhepEvent.Playing -> GridInput.Playing(event.tile, e.attempt, e.width, e.height)
                is WhepEvent.AudioReceived -> GridInput.AudioReceived(event.tile, e.attempt)
                is WhepEvent.Lost -> GridInput.Machine(event.tile, PreviewInput.Lost(e.attempt))
                is WhepEvent.Rejected -> GridInput.Machine(event.tile, PreviewInput.WhepRejected(e.attempt, e.status, e.codecMismatch))
                is WhepEvent.CannotDecode -> GridInput.Machine(event.tile, PreviewInput.CannotDecode(e.attempt, e.codec, e.overloaded))

                is WhepEvent.Unavailable -> GridInput.Machine(event.tile, PreviewInput.Unavailable(e.attempt))
                is WhepEvent.SurfaceFailed -> return command { if (isCurrent(g, source)) surfaceFailed(source, event.tile, e.surface) }
                // An answer changes nothing; the grid player reports frames as GridEvent.FrameDrawn.
                else -> return
            }

            is GridEvent.FrameDrawn -> return command {
                if (!isCurrent(g, source)) return@command
                val use = uses[event.surface]
                if (use != null && use.holder === source && use.key == event.tile && !use.lettingGo) mutableDrawn.update { it + event.surface }
                step(g, GridInput.FrameDrawn(event.tile, event.attempt, event.width, event.height))
            }

            is GridEvent.NoDecoder -> GridInput.NoDecoder(event.tile, event.attempt, event.dropped)
            is GridEvent.Overloaded -> GridInput.Overloaded(event.window)
            is GridEvent.Rate -> GridInput.Rate(event.tile, event.attempt, event.fps)
        }
        command { if (isCurrent(g, source)) step(g, answer) }
    }

    // The GRID lines: keys, attempts and numbers only, never a name, an id of the view or a stream, or anything of a playback.
    private fun logStep(g: Grid, before: GridState, input: GridInput, step: GridStep) {
        val after = step.state
        if (before.active != after.active) {
            val why = "foreground=${after.foreground} covered=${after.covered} handedOver=${after.handedOver}"
            XLog.i(getLog("activity", "GRID active=${after.active} $why"))
        }
        if (before.page != after.page || before.perPage != after.perPage) {
            XLog.i(getLog("page", "GRID page=${after.page + 1}/${GridPages.pageCount(after.tiles.size, after.perPage)} perPage=${after.perPage}"))
        }
        if (before.limit != after.limit) XLog.i(getLog("limit", "GRID limit=${after.limit}"))
        if (before.enlarged != after.enlarged) XLog.i(getLog("enlarged", "GRID enlarged=${after.enlarged ?: "none"}"))
        if (input is GridInput.Overloaded && after.window != before.window) {
            val paused = step.effects.filterIsInstance<GridEffect.Thumbnail>().map { it.key }
                .filter { key -> before.tiles.any { it.key == key && running(it) } }
            XLog.i(getLog("fuse", "GRID fuse window=${input.window} paused=${paused.joinToString(",").ifEmpty { "none" }}"))
        }
        if (input is GridInput.FrameDrawn && before.tiles.any { it.key == input.key && it.machine?.attempt == input.attempt } &&
            g.framesLogged.put(input.key, input.attempt) != input.attempt
        ) {
            XLog.i(getLog("frame", "GRID frame tile=${input.key} attempt=${input.attempt} size=${input.width}x${input.height}"))
        }
        val budget by lazy {
            "used=${GridMachine.used(after)} budget=${GridMachine.BUDGET_PIXELS_PER_SECOND} window=${GridMachine.windowCost(after)}"
        }
        for (effect in step.effects) {
            if (effect is GridEffect.Tile && effect.effect is PreviewEffect.RequestPlayback) {
                val start = if (before.tiles.any { it.key == effect.key && it.machine != null }) "restart" else "start"
                XLog.i(getLog("start", "GRID $start tile=${effect.key} $budget"))
            }
            if (effect is GridEffect.Thumbnail) {
                val tile = before.tiles.firstOrNull { it.key == effect.key } ?: continue
                if (tile.status == TileStatus.Paused || tile.held == TileStatus.Paused) continue
                XLog.i(getLog("pause", "GRID pause tile=${effect.key} reason=${pauseReason(input, running(tile), after)} $budget"))
            }
        }
    }

    private fun running(tile: GridTile): Boolean = GridMachine.isRunning(tile)

    // From the input that caused it: a running tile paused by the fuse, a missing decoder, a tap or a cost that grew; one paused at its
    // turn, by the page's limit or the decode budget.
    private fun pauseReason(input: GridInput, wasRunning: Boolean, after: GridState): String = when {
        wasRunning && input is GridInput.Overloaded -> "fuse"
        wasRunning && input is GridInput.NoDecoder -> "no-decoder"
        wasRunning && input is GridInput.Tap -> "tap"
        wasRunning -> "cost"
        after.tiles.count(::running) >= (after.limit ?: after.perPage) -> "limit"
        else -> "budget"
    }

    private inline fun guarded(what: String, block: () -> Unit): Boolean = try {
        block()
        true
    } catch (cause: Exception) {
        XLog.w(getLog(what, "Failed: ${cause.javaClass.simpleName}"), cause)
        false
    }

    companion object {
        /** Task 0, E8: twice the longest release measured (9 connections, 2 421 ms). */
        const val RELEASE_WAIT_MS: Long = 4_842L
        const val PLAYBACK_TIMEOUT_MS: Long = 12_000L

        /**
         * The most connections, and the most surfaces, the grid's players hold at once, a player being released included until its
         * callback. The device trial's 16th connection ran the process out of EGL contexts; 9 held with the floating window beside them.
         */
        const val MAX_CONNECTIONS: Int = 9

        private const val VIEW_NOT_FOUND = "view_not_found"
    }
}
