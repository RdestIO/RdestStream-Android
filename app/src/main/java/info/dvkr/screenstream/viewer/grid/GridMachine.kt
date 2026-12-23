package info.dvkr.screenstream.viewer.grid

import info.dvkr.screenstream.viewer.CloseMessage
import info.dvkr.screenstream.viewer.PreviewEffect
import info.dvkr.screenstream.viewer.PreviewInput
import info.dvkr.screenstream.viewer.PreviewMachine
import info.dvkr.screenstream.viewer.PreviewPhase
import info.dvkr.screenstream.viewer.PreviewState
import info.dvkr.screenstream.viewer.StopReasonText
import info.dvkr.screenstream.viewer.StreamPreviewController
import info.dvkr.screenstream.viewer.ViewerApiError
import info.dvkr.screenstream.viewer.ViewerStream
import info.dvkr.screenstream.viewer.views.ViewDraft
import info.dvkr.screenstream.viewer.views.ViewStreamEntry
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.round

/**
 * [Queued]: waits for its turn to connect. [Live]: has a machine, in [Live.phase]. [Paused]: by the page's limit, the decode budget, the
 * fuse or a missing decoder; only a tap starts it again.
 */
internal sealed interface TileStatus {
    data object Queued : TileStatus
    data class Live(val phase: PreviewPhase) : TileStatus
    data class Offline(val reason: StopReasonText?) : TileStatus
    data object NoAccess : TileStatus
    data class Unsupported(val message: CloseMessage) : TileStatus
    data class Failed(val message: CloseMessage) : TileStatus
    data object Paused : TileStatus
    data object InWindow : TileStatus
}

/** A poll or access check of a tile's machine, answered by the first view read that starts at [atMs] or later. */
internal data class Due(val id: Long, val atMs: Long)

/**
 * [key]: never reused within a grid. [machine]: present exactly while [status] is [TileStatus.Live]. [startedSeq]: [GridState.seq] at the
 * tile's last start, 0 before its first; a restart keeps it. [audio]: audio reached the running attempt. [sawOffline]: an
 * [TileStatus.Unsupported] tile's stream has been read offline since. [held]: while [status] is [TileStatus.Offline],
 * [TileStatus.NoAccess] or [TileStatus.InWindow], the status the tile returns to once its stream allows it again: [TileStatus.Paused] when
 * accessible and live, [TileStatus.Failed] when accessible; never [TileStatus.Queued]. [waiting]: the machine's restart (a reconnect, or a
 * stopped stream a read found live) waits for the turn. [turnOrder]: the tile's place in the one first-come line for the turn, taken when it
 * becomes [TileStatus.Queued] or starts [waiting]. [measuredFps]: the highest frame rate measured for the tile's stream in this grid; it
 * never goes down. [entry]: the view's latest entry, except that its width, height and fps keep their last non-null values through reads
 * that have none. [videoWidth] × [videoHeight]: the picture's size from the latest first frame or Playing of the tile's attempts, 0 before.
 * [audioAbsent]: a rate of the running attempt came before any of its audio: its stream has no audio track.
 */
internal data class GridTile(
    val key: Long, val entry: ViewStreamEntry, val status: TileStatus, val machine: PreviewState? = null, val startedSeq: Long = 0,
    val poll: Due? = null, val check: Due? = null, val audio: Boolean = false, val sawOffline: Boolean = false,
    val videoWidth: Int = 0, val videoHeight: Int = 0, val held: TileStatus? = null, val waiting: Boolean = false, val turnOrder: Long = 0,
    val measuredFps: Int = 0, val audioAbsent: Boolean = false
)

/**
 * The single preview: its stream while it is open, whether it plays in the floating window, and its first frame's size (0 before).
 * [fullScreen]: its full screen is up, also while it shows its close message; it covers the grid.
 */
internal data class SinglePreview(
    val streamId: String?, val inWindow: Boolean, val width: Int = 0, val height: Int = 0, val fullScreen: Boolean = false
)

/** The declared frame rate, as the cost counts it, last known for a stream. */
internal data class StreamRate(val streamId: String, val fps: Int)

internal enum class GridEnd { CLOSED, VIEW_GONE }

/**
 * [tiles]: the view's first [GridMachine.MAX_TILES] streams, in its order. [limit]: the tiles allowed to run at once, set by the fuse and
 * a missing decoder, never below 1; null until then. [window]: the load window the next [GridInput.Overloaded] must name; 0 again once the
 * player is released, as a new player counts from 0. [sound]: the tile heard. [starting]: the tile that has the turn; the turn ends with
 * the first frame of its attempt, after [GridMachine.START_TIMEOUT_MS], or when its tile closes, reconnects or stops. [usedId]: the highest id
 * a tile machine has used. [seq]: the turns so far (starts and restarts). [handedTo]: "Window" gave the grid's place to the single preview
 * of this stream, until that preview is on full screen, goes to the window or shows this stream there, or is gone, or a cover comes.
 * [windowRate]: the frame rate last declared for the single preview's stream, kept after the stream leaves the view. [awaitingRead]: the
 * grid became active and starts nothing before the view read that follows, so its first start uses fresh entries. [enlarged]: the tile a
 * tap enlarged over the whole grid, on its own connection, whatever it shows since; until a tap on it, Back, [GridInput.Shrink], a cover,
 * its tile leaving the page shown, or its stream in the window while the app is away.
 */
internal data class GridState(
    val viewId: String, val name: String, val loaded: Boolean, val readFailed: Boolean, val tiles: List<GridTile>, val perPage: Int, val page: Int,
    val foreground: Boolean, val covered: Boolean, val handedTo: String?, val limit: Int?, val window: Long, val sound: Long?,
    val starting: Long?, val usedId: Long, val nextKey: Long, val seq: Long, val single: SinglePreview, val ended: GridEnd?,
    val windowRate: StreamRate? = null,
    val awaitingRead: Boolean = false,
    val enlarged: Long? = null
) {
    /** The grid's place is the single preview's ([handedTo]). */
    val handedOver: Boolean get() = handedTo != null
    val active: Boolean get() = foreground && !covered && !single.fullScreen && !handedOver && ended == null
}

/**
 * The view reads, the screen's state and taps, and the grid engine's events (`GridEvent` of `:whep`):
 * `Tile(k, Playing)` → [Playing], `Tile(k, AudioReceived)` → [AudioReceived], `Tile(k, FrameDrawn)` → [FrameDrawn],
 * `Tile(k, Lost | Rejected | CannotDecode | Unavailable)` → [Machine] as the single preview maps them, `NoDecoder` → [NoDecoder],
 * `Overloaded` → [Overloaded].
 */
internal sealed interface GridInput {
    /** [startedAtMs]: when the read was sent. */
    data class Read(val startedAtMs: Long, val name: String, val entries: List<ViewStreamEntry>) : GridInput
    data class ReadFailed(val startedAtMs: Long, val error: ViewerApiError) : GridInput

    /** The read answered `404 view_not_found`. */
    data object Gone : GridInput
    data object Close : GridInput
    data class PerPage(val tiles: Int) : GridInput
    data class Page(val index: Int) : GridInput
    data class Foreground(val value: Boolean) : GridInput

    /** A full screen of the app (the single preview's, a grabber's, the recordings) is over the grid. */
    data class Covered(val value: Boolean) : GridInput
    data class Single(val preview: SinglePreview) : GridInput

    /** An answer to a [GridEffect.Tile], or a player event, for the tile's machine. */
    data class Machine(val key: Long, val input: PreviewInput) : GridInput
    data class Playing(val key: Long, val attempt: Long, val width: Int, val height: Int) : GridInput

    /** The first frame of [attempt] on one of the tile's surfaces, [width] × [height] (0 when unknown). */
    data class FrameDrawn(val key: Long, val attempt: Long, val width: Int, val height: Int) : GridInput

    /** [seq]: the turn of the [GridEffect.StartTimer] that ran out. */
    data class StartTimedOut(val key: Long, val seq: Long) : GridInput
    data class AudioReceived(val key: Long, val attempt: Long) : GridInput

    /**
     * The attempt decoded nothing for the engine's no-decode time. [dropped]: its frames were dropped beside a decoding tile, so the page
     * has no room for its decoder and its limit comes down; otherwise they were received whole, a stream no decoder of the phone takes,
     * and only the tile pauses.
     */
    data class NoDecoder(val key: Long, val attempt: Long, val dropped: Boolean) : GridInput

    /** The page's load measure found load window [window] overloaded. */
    data class Overloaded(val window: Long) : GridInput

    /** The frame rate arriving for the attempt: the grid engine's measure, the lower of two 2 s intervals. */
    data class Rate(val key: Long, val attempt: Long, val fps: Int) : GridInput
    data class Tap(val key: Long) : GridInput
    data class SoundTap(val key: Long) : GridInput

    /** "Window" on the enlarged tile [key]. */
    data class Window(val key: Long) : GridInput

    /** The enlarged tile goes back into the grid: another full screen takes its place, or the app has left for "Window"'s window. */
    data object Shrink : GridInput

    /** The system Back. */
    data object Back : GridInput
}

/**
 * Carried out in the step's order; one step may start work for several tiles. [Tile] answers come back as [GridInput.Machine]; a
 * machine's polls and access checks are answered from the view reads instead. [StartTimer] comes back as [GridInput.StartTimedOut] after
 * its delay. [Sound]: the tile heard, none for null. [ReleasePlayer]: release the grid's player, if there is one. [Thumbnail]: the
 * stream's thumbnail for the paused tile. [OpenSingle]: the stream's single preview, in its floating window.
 */
internal sealed interface GridEffect {
    /**
     * [effect]: [PreviewEffect.RequestPlayback], [PreviewEffect.StartWhep], [PreviewEffect.StopWhep], [PreviewEffect.Wait] or
     * [PreviewEffect.WatchConnection].
     */
    data class Tile(val key: Long, val effect: PreviewEffect) : GridEffect
    data class StartTimer(val key: Long, val seq: Long, val delayMs: Long) : GridEffect
    data class Sound(val key: Long?) : GridEffect
    data object ResetLoad : GridEffect
    data object ReleasePlayer : GridEffect
    data class Thumbnail(val key: Long) : GridEffect
    data class OpenSingle(val stream: ViewerStream) : GridEffect
    data class End(val end: GridEnd) : GridEffect
}

internal class GridStep(val state: GridState, val effects: List<GridEffect>)

/**
 * The grid of one view, as a function of (state, input, time); the time only dates the polls and checks the tiles' machines ask for.
 * Each tile runs its own [PreviewMachine]. Tiles connect only on the current page of an active grid, one start or restart at a time (the
 * turn), first come first served, never more at once than the limit (`limit ?: perPage`), and within the decode budget: a tile starts only
 * if its [cost], added to what the running tiles and the floating window [used], stays within [BUDGET_PIXELS_PER_SECOND], unless no tile
 * connects or plays. A paused tile starts again only on a tap while it stays on screen; one that leaves it (its page left, a page size that
 * moves it off its page, the grid sent to the background or covered) is queued again, so on its page shown anew it takes its turn like any
 * other tile. Any input once the grid has ended, and any input for a key no tile has, changes nothing.
 */
internal object GridMachine {
    const val READ_INTERVAL_MS: Long = 10_000L
    const val START_TIMEOUT_MS: Long = 3_000L
    /** The server's limit of a view. */
    const val MAX_TILES: Int = ViewDraft.MAX_STREAMS

    /** Spec 8.2: what the phone decoded without a freeze, 4 × 1920 × 1080 × 30. */
    const val BUDGET_PIXELS_PER_SECOND: Long = 248_832_000L
    const val DEFAULT_WIDTH: Int = 1920
    const val DEFAULT_HEIGHT: Int = 1080
    const val DEFAULT_FPS: Int = 30

    /** A measured frame rate replaces the declared one only this far above it. */
    const val MEASURED_MARGIN_PERCENT: Int = 20

    /** The most a width or a height counts for in a cost. */
    const val MAX_DIMENSION: Int = 16_384

    /** The most a frame rate counts for in a cost. */
    const val MAX_FPS: Int = 240

    /** How close to a whole number a declared rate counts as that number. */
    const val DECLARED_FPS_TOLERANCE_PERCENT: Int = 1

    private const val CODED_1080 = 1088

    /**
     * Width × height × frames per second of the tile's stream: the size of its first frame, else the view's, else 1920 × 1080; the view's
     * frame rate rounded up, else 30, or the highest measured one when it is at least [MEASURED_MARGIN_PERCENT] % above that. Each dimension
     * counts at most [MAX_DIMENSION] and the rate at most [MAX_FPS].
     */
    fun cost(tile: GridTile): Long {
        val declared = knownFps(tile.entry.fps) ?: DEFAULT_FPS
        val measured = tile.measuredFps.coerceIn(0, MAX_FPS)
        val fps = if (measured.toLong() * 100 >= declared.toLong() * (100 + MEASURED_MARGIN_PERCENT)) measured else declared
        return pixels(tile.videoWidth, tile.videoHeight, tile.entry) * fps
    }

    /**
     * The floating window's share: the size of its first frame, else its stream's in the view, else 1920 × 1080; the frame rate its stream
     * has in the view, else the one last known for it ([GridState.windowRate]), else 30.
     */
    fun windowCost(state: GridState): Long {
        val id = state.single.streamId
        if (!state.single.inWindow || id == null) return 0L
        val entry = state.tiles.firstOrNull { it.entry.id == id }?.entry
        val fps = knownFps(entry?.fps) ?: state.windowRate?.takeIf { it.streamId == id }?.fps ?: DEFAULT_FPS
        return pixels(state.single.width, state.single.height, entry) * fps
    }

    /** What the running tiles (connecting, playing, reconnecting) and the floating window cost. */
    fun used(state: GridState): Long = state.tiles.filter { isRunning(it) }.sumOf { cost(it) } + windowCost(state)

    /** Connecting, playing or reconnecting: what the budget counts. */
    fun isRunning(tile: GridTile): Boolean = tile.machine?.phase.let {
        it is PreviewPhase.Connecting || it is PreviewPhase.Playing || it is PreviewPhase.Reconnecting
    }

    /** A stream the single preview can play from the tile: it connects, plays, reconnects or waits for its stream, its turn or a tap. */
    fun windowable(tile: GridTile): Boolean = tile.status is TileStatus.Live || tile.status == TileStatus.Queued || tile.status == TileStatus.Paused

    private fun connectsOrPlays(tile: GridTile): Boolean = tile.machine?.phase.let { it is PreviewPhase.Connecting || it is PreviewPhase.Playing }

    private fun pixels(width: Int, height: Int, entry: ViewStreamEntry?): Long {
        val declaredWidth = entry?.width ?: 0
        val declaredHeight = entry?.height ?: 0
        return when {
            width > 0 && height > 0 -> lines(width).coerceAtMost(MAX_DIMENSION).toLong() * lines(height).coerceAtMost(MAX_DIMENSION)
            declaredWidth > 0 && declaredHeight > 0 ->
                lines(declaredWidth).coerceAtMost(MAX_DIMENSION).toLong() * lines(declaredHeight).coerceAtMost(MAX_DIMENSION)
            else -> DEFAULT_WIDTH.toLong() * DEFAULT_HEIGHT
        }
    }

    // A decoder that reports the coded size gives 1080 lines as 1088; both are 68 rows of 16 to decode.
    private fun lines(size: Int): Int = if (size == CODED_1080) DEFAULT_HEIGHT else size

    /**
     * A declared rate within [DECLARED_FPS_TOLERANCE_PERCENT] % of a whole number counts as that number (a server's 30.02 is 30), any other
     * is rounded up; at most [MAX_FPS]; null when unknown (absent, 0, negative or NaN).
     */
    private fun knownFps(fps: Double?): Int? = fps?.takeIf { it > 0 }?.let {
        val whole = round(it)
        val counted = if (whole >= 1 && abs(it - whole) * 100 <= whole * DECLARED_FPS_TOLERANCE_PERCENT) whole else ceil(it)
        counted.coerceAtMost(MAX_FPS.toDouble()).toInt()
    }

    /**
     * [after]: the grid open before this one, null for the first; keys, turns and machine ids go on after its own, so none of its late keyed
     * inputs matches. [GridInput.Read], [GridInput.ReadFailed], [GridInput.Gone] and [GridInput.Overloaded] carry no key: the controller
     * drops those of a grid it has ended.
     */
    fun open(viewId: String, name: String, perPage: Int, after: GridState?): GridState = GridState(
        viewId, name, loaded = false, readFailed = false, tiles = emptyList(), perPage = perPage.coerceAtLeast(1), page = 0, foreground = false,
        covered = false, handedTo = null, limit = null, window = 0, sound = null, starting = null, usedId = after?.usedId ?: 0,
        nextKey = after?.nextKey ?: 1, seq = after?.seq ?: 0, single = SinglePreview(null, false), ended = null
    )

    fun next(state: GridState, input: GridInput, atMs: Long): GridStep {
        if (state.ended != null) return GridStep(state, emptyList())
        val run = Run(state, atMs)
        when (input) {
            is GridInput.Read -> run.read(input)
            is GridInput.ReadFailed -> run.readFailed(input)
            GridInput.Gone -> run.end(GridEnd.VIEW_GONE)
            GridInput.Close -> run.end(GridEnd.CLOSED)
            is GridInput.PerPage -> run.perPage(input.tiles)
            is GridInput.Page -> if (state.enlarged == null) run.page(input.index)
            is GridInput.Foreground -> run.activity { it.copy(foreground = input.value) }
            is GridInput.Covered -> run.activity {
                it.copy(covered = input.value, handedTo = it.handedTo.takeIf { !input.value }, enlarged = it.enlarged.takeIf { !input.value })
            }
            is GridInput.Single -> run.single(input.preview)
            is GridInput.Machine -> if (!(input.input is PreviewInput.CannotDecode && input.input.overloaded)) run.machine(input.key, input.input)
            is GridInput.Playing -> run.playing(input)
            is GridInput.FrameDrawn -> run.frameDrawn(input)
            is GridInput.StartTimedOut -> if (state.starting == input.key && state.seq == input.seq) run.turnTaken()
            is GridInput.AudioReceived -> run.audioReceived(input.key, input.attempt)
            is GridInput.NoDecoder -> run.noDecoder(input.key, input.attempt, input.dropped)
            is GridInput.Overloaded -> run.overloaded(input.window)
            is GridInput.Tap -> run.tap(input.key)
            is GridInput.SoundTap -> run.soundTap(input.key)
            is GridInput.Rate -> run.rate(input)
            is GridInput.Window -> run.window(input.key)
            GridInput.Shrink -> run.shrink()
            GridInput.Back -> if (state.enlarged != null) run.shrink() else run.end(GridEnd.CLOSED)
        }
        run.keepEnlarged()
        run.newWindowAfterPauses()
        return GridStep(run.state, run.effects.toList())
    }

    /** One step: [state] moves on while [effects] collect. */
    private class Run(var state: GridState, private val atMs: Long) {
        val effects = mutableListOf<GridEffect>()

        // A playing tile paused in this step for the budget or by a tap (spec 8.5); only a playing tile implies a player
        private var pausedPlaying = false

        // A fuse decision opened a new window in this step
        private var windowOpened = false

        private val bound: Int get() = state.limit ?: state.perPage

        fun tile(key: Long): GridTile? = state.tiles.firstOrNull { it.key == key }

        // A tile that leaves the page closes before the due polls are answered, so it is never asked to connect on its way out.
        fun read(input: GridInput.Read) {
            val shown = state.page
            val entries = input.entries.distinctBy { it.id }.take(GridMachine.MAX_TILES)
            val ids = entries.mapTo(HashSet()) { it.id }
            state = state.copy(name = input.name, loaded = true, readFailed = false, awaitingRead = false)
            state.tiles.filter { it.entry.id !in ids && it.machine != null }.forEach { close(it.key, statusOf(it.entry)) }
            val kept = state.tiles.associateBy { it.entry.id }
            var nextKey = state.nextKey
            var order = lastInLine()
            state = state.copy(tiles = entries.map { e ->
                kept[e.id]?.let { it.copy(entry = e.keepingVideoOf(it.entry)) }
                    ?: GridTile(nextKey++, e, statusOf(e)).let { if (it.status == TileStatus.Queued) it.copy(turnOrder = ++order) else it }
            }, nextKey = nextKey)
            entries.forEach { e -> kept[e.id]?.let { refresh(it.key) } }
            state = state.copy(page = GridPages.clamp(state.page, state.tiles.size, state.perPage))
            val page = onPage()
            closeAway(state.tiles.filterIndexed { i, _ -> i !in page }, resetPaused = false)
            if (state.page != shown) queueInPageOrder()
            for (key in state.tiles.map { it.key }) {
                val tile = tile(key) ?: continue
                val stream = tile.entry.toViewerStream()
                tile.poll?.takeIf { it.atMs <= input.startedAtMs }?.let { poll ->
                    if (tile.entry.online && runningCount() >= bound) close(key, TileStatus.Paused)
                    else feedOrWait(key, PreviewInput.Polled(poll.id, stream))
                }
                tile(key)?.check?.takeIf { it.atMs <= input.startedAtMs }?.let { feed(key, PreviewInput.AccessChecked(it.id, stream)) }
            }
            overBudget()
            fill()
            rememberWindowRate()
        }

        // A null is not a smaller picture (spec 8.2): the declared video keeps its last known values until new ones replace them
        private fun ViewStreamEntry.keepingVideoOf(old: ViewStreamEntry): ViewStreamEntry =
            copy(width = width ?: old.width, height = height ?: old.height, fps = fps ?: old.fps)

        private fun rememberWindowRate() {
            val id = state.single.streamId ?: return
            val fps = GridMachine.knownFps(state.tiles.firstOrNull { it.entry.id == id }?.entry?.fps) ?: return
            if (state.windowRate != StreamRate(id, fps)) state = state.copy(windowRate = StreamRate(id, fps))
        }

        // A kept tile's status from its new entry. A paused or failed tile is held: it shows why its stream cannot play and comes back as it
        // was, so it never asks for the playback of a stream that is not live and never starts without a tap.
        private fun refresh(key: Long) {
            val tile = tile(key) ?: return
            val entry = tile.entry
            val status = tile.status
            val held = tile.held
            when {
                held != null && status == TileStatus.InWindow && entry.accessible -> Unit
                held != null -> comeBack(key)
                (status == TileStatus.Paused || status is TileStatus.Failed) && !entry.accessible -> hold(key, TileStatus.NoAccess, status)
                status == TileStatus.Paused && !entry.online -> hold(key, offline(entry), status)
                !entry.accessible -> if (status != TileStatus.NoAccess) close(key, TileStatus.NoAccess)
                status == TileStatus.NoAccess || status == TileStatus.Queued || status is TileStatus.Offline -> setStatus(key, statusOf(entry))
                status is TileStatus.Unsupported && !entry.online -> update(key) { it.copy(sawOffline = true) }
                status is TileStatus.Unsupported && tile.sawOffline -> update(key) { it.copy(status = TileStatus.Queued, sawOffline = false) }
            }
        }

        // A revival waiting for its turn keeps its place: a failed read answers its poll only when the session has ended (R2-M1)
        fun readFailed(input: GridInput.ReadFailed) {
            state = state.copy(readFailed = !state.loaded, awaitingRead = false)
            val sessionEnded = input.error is ViewerApiError.Unauthorized || input.error is ViewerApiError.AccountBlocked
            for (key in state.tiles.map { it.key }) {
                tile(key)?.takeIf { !it.waiting || sessionEnded }?.poll?.takeIf { it.atMs <= input.startedAtMs }
                    ?.let { feed(key, PreviewInput.PollFailed(it.id, input.error)) }
                tile(key)?.check?.takeIf { it.atMs <= input.startedAtMs }?.let { feed(key, PreviewInput.AccessCheckFailed(it.id, input.error)) }
            }
            fill()
        }

        fun end(end: GridEnd) {
            letGo(resetPaused = false)
            state = state.copy(ended = end)
            effects += GridEffect.End(end)
        }

        fun perPage(tiles: Int) {
            if (tiles < 1 || tiles == state.perPage) return
            state = state.copy(page = GridPages.clamp(state.page * state.perPage / tiles, state.tiles.size, tiles), perPage = tiles)
            val page = onPage()
            closeAway(state.tiles.filterIndexed { i, _ -> i !in page }, resetPaused = true)
            queueInPageOrder()
            fill()
        }

        fun page(index: Int) {
            val target = GridPages.clamp(index, state.tiles.size, state.perPage)
            if (target == state.page) return
            val left = onPage().map { state.tiles[it] }
            state = state.copy(page = target)
            closeAway(left, resetPaused = true)
            state = state.copy(starting = null)
            queueInPageOrder()
            fill()
        }

        fun activity(change: (GridState) -> GridState) {
            val was = state.active
            state = change(state)
            if (was && !state.active) letGo(resetPaused = true)
            if (!was && state.active) wake()
        }

        // Back on screen: the page's queued tiles take the line in page order, an enlarged tile first, so a page the budget cannot hold
        // leaves another tile paused, not the one on the whole screen; the first start waits for the read the controller sends now, so it
        // never asks for the playback of a stream that stopped meanwhile.
        private fun wake() {
            queueInPageOrder()
            state.enlarged?.let { key -> if (tile(key)?.status == TileStatus.Queued) update(key) { it.copy(turnOrder = firstInLine() - 1) } }
            state = state.copy(awaitingRead = true)
        }

        // The single preview takes the hand-over once it is on full screen, goes to the window or is gone; its full screen covers the grid.
        // A window open before "Window" and emitted again (its first frame, a new size) is not the handed stream going there; the handed
        // stream in that window is, also when its full screen did not reach the grid in between.
        fun single(preview: SinglePreview) {
            val left = state.single.streamId != null && preview.streamId == null
            val toWindow = preview.inWindow && !state.single.inWindow
            val handedShown = preview.inWindow && preview.streamId == state.handedTo
            val was = state.active
            state = state.copy(single = preview, handedTo = state.handedTo.takeIf { !left && !preview.fullScreen && !toWindow && !handedShown })
            if (was && !state.active) letGo(resetPaused = true)
            state.tiles.forEach { tile ->
                val inWindow = preview.inWindow && tile.entry.id == preview.streamId
                if (inWindow && tile.status != TileStatus.InWindow) {
                    val held = tile.held ?: tile.status.takeIf { it == TileStatus.Paused || it is TileStatus.Failed }
                    close(tile.key, TileStatus.InWindow)
                    if (held != null) update(tile.key) { it.copy(held = held) }
                }
                if (!inWindow && tile.status == TileStatus.InWindow) {
                    if (tile.held != null) comeBack(tile.key) else setStatus(tile.key, statusOf(tile.entry))
                }
            }
            overBudget()
            if (!was && state.active) wake()
            fill()
            rememberWindowRate()
        }

        fun machine(key: Long, input: PreviewInput) {
            feedOrWait(key, input)
            fill()
        }

        fun playing(input: GridInput.Playing) {
            val machine = tile(input.key)?.machine ?: return
            if (input.attempt != PreviewMachine.NONE && input.attempt == machine.attempt) {
                update(input.key) { it.copy(videoWidth = input.width, videoHeight = input.height) }
            }
            feedOrWait(input.key, PreviewInput.Connected(input.attempt))
            overBudget()
            fill()
        }

        // A lower rate never lowers the cost (spec 8.2): a drop may be a freeze or a still screen. A rate comes after two 2 s stats
        // intervals of the attempt; while the tile plays, they carry the audio of a stream that has it. One while it connects (a slow
        // link's first rate, 0) says nothing about its audio.
        fun rate(input: GridInput.Rate) {
            if (!runs(input.key, input.attempt)) return
            update(input.key) {
                it.copy(measuredFps = maxOf(it.measuredFps, input.fps), audioAbsent = if (isPlaying(it)) !it.audio else it.audioAbsent)
            }
            overBudget()
            fill()
        }

        // The size is recorded before the turn ends, so the next tile is admitted beside this one's real cost (spec 8.3)
        fun frameDrawn(input: GridInput.FrameDrawn) {
            if (!runs(input.key, input.attempt)) return
            if (input.width > 0 && input.height > 0) update(input.key) { it.copy(videoWidth = input.width, videoHeight = input.height) }
            overBudget()
            if (state.starting == input.key) state = state.copy(starting = null)
            fill()
        }

        fun newWindowAfterPauses() {
            if (!pausedPlaying || windowOpened || !state.active) return
            state = state.copy(window = state.window + 1)
            effects += GridEffect.ResetLoad
        }

        fun turnTaken() {
            state = state.copy(starting = null)
            fill()
        }

        fun audioReceived(key: Long, attempt: Long) {
            if (runs(key, attempt)) update(key) { it.copy(audio = true, audioAbsent = false) }
        }

        fun noDecoder(key: Long, attempt: Long, dropped: Boolean) {
            if (!runs(key, attempt)) return
            val before = bound
            close(key, TileStatus.Paused)
            if (dropped) state = state.copy(limit = maxOf(1, minOf(before, runningCount())))
            fill()
        }

        // One decision per window of the current player; none while there is no player. The fill also pauses the page's queued tiles at
        // once when the decision leaves no place for them.
        fun overloaded(window: Long) {
            if (!state.active || window != state.window) return
            val running = state.tiles.filter { isRunning(it) }
            val victim = fuseVictim(running)
            if (running.size >= 2 && victim != null) {
                close(victim.key, TileStatus.Paused)
                state = state.copy(limit = maxOf(1, runningCount()))
            }
            state = state.copy(window = state.window + 1)
            effects += GridEffect.ResetLoad
            windowOpened = true
            fill()
        }

        // Spec 10.4: a playing tile of the page shown is enlarged on its connection; the enlarged tile, whatever it shows, goes back into the
        // grid; while one is enlarged the others take no tap. A paused or failed tile starts, as before.
        fun tap(key: Long) {
            val tile = tile(key) ?: return
            val enlarged = state.enlarged
            val shown = state.active && state.tiles.indexOfFirst { it.key == key } in onPage()
            when {
                enlarged != null -> if (key == enlarged) state = state.copy(enlarged = null)

                isPlaying(tile) && shown -> state = state.copy(enlarged = key)

                (tile.status == TileStatus.Paused || tile.status is TileStatus.Failed) && shown -> {
                    while (runningCount() >= bound || !fitsBesideRunning(tile)) pauseRunning(tapVictim(key) ?: break)
                    start(key)
                }
            }
        }

        // "Window": the grid lets go of its connections, and the single preview of the enlarged tile's stream opens in its floating window.
        // The tile stays enlarged until the screen has left for the window.
        fun window(key: Long) {
            val tile = tile(key) ?: return
            if (key != state.enlarged || !state.active || !GridMachine.windowable(tile)) return
            state = state.copy(handedTo = tile.entry.id)
            letGo(resetPaused = false)
            effects += GridEffect.OpenSingle(tile.entry.toViewerStream())
        }

        fun shrink() {
            state = state.copy(enlarged = null)
        }

        // The view dropped the enlarged tile or moved it off the page shown; or its stream is in the window while the app is away ("Window"
        // with Home pressed before or after the window opened): the app comes back to the grid. In front, the screen leaves first, then
        // shrinks it.
        fun keepEnlarged() {
            val key = state.enlarged ?: return
            val index = state.tiles.indexOfFirst { it.key == key }
            val inWindowAway = !state.foreground && state.tiles.getOrNull(index)?.status == TileStatus.InWindow
            if (index !in onPage() || inWindowAway) state = state.copy(enlarged = null)
        }

        fun soundTap(key: Long) {
            if (state.sound == key) {
                state = state.copy(sound = null)
                effects += GridEffect.Sound(null)
                return
            }
            val tile = tile(key) ?: return
            if (isPlaying(tile) && tile.audio) {
                state = state.copy(sound = key)
                effects += GridEffect.Sound(key)
            }
        }

        private fun update(key: Long, change: (GridTile) -> GridTile) {
            state = state.copy(tiles = state.tiles.map { if (it.key == key) inLine(it, change(it)) else it })
        }

        // A tile that becomes queued, or whose restart starts waiting, goes to the end of the line for the turn.
        private fun inLine(before: GridTile, after: GridTile): GridTile {
            val joins = (after.status == TileStatus.Queued && before.status != TileStatus.Queued) || (after.waiting && !before.waiting)
            return if (joins) after.copy(turnOrder = lastInLine() + 1) else after
        }

        private fun lastInLine(): Long = state.tiles.maxOfOrNull { it.turnOrder } ?: 0L

        private fun firstInLine(): Long = state.tiles.minOfOrNull { it.turnOrder } ?: 0L

        // A page shown anew (another page or page size, a read that moves the grid to another page, the grid back on screen) fills from its
        // first tile: its queued tiles take the line again in page order, behind any restart already waiting.
        private fun queueInPageOrder() = onPage().map { state.tiles[it] }.filter { it.status == TileStatus.Queued }.forEach { tile ->
            val order = lastInLine() + 1
            update(tile.key) { it.copy(turnOrder = order) }
        }

        private fun setStatus(key: Long, status: TileStatus) = update(key) { it.copy(status = status, held = null) }

        private fun onPage(): IntRange = state.shownIndices()

        private fun isRunning(tile: GridTile): Boolean = GridMachine.isRunning(tile)

        /** Spec 8.2, at a tile's turn: its cost fits beside what runs, or no tile connects or plays. */
        private fun fits(tile: GridTile): Boolean = state.tiles.none { GridMachine.connectsOrPlays(it) } || fitsBesideRunning(tile)

        /** Spec 8.2, for a tap: the tile's cost fits beside every running tile, reconnecting ones too, or nothing runs. */
        private fun fitsBesideRunning(tile: GridTile): Boolean =
            runningCount() == 0 || GridMachine.used(state) + GridMachine.cost(tile) <= GridMachine.BUDGET_PIXELS_PER_SECOND

        // Spec 8.2: while the running tiles and the window cost more than the budget, the most recently started running tile without sound
        // pauses; never the sound tile, never the last running tile, never the last tile that connects or plays ([restarting] counts as
        // connecting). With no such tile nothing pauses, and the sum stays above the budget until a tile qualifies: at the next cost change
        // or restart.
        private fun overBudget(restarting: Long? = null) {
            while (GridMachine.used(state) > GridMachine.BUDGET_PIXELS_PER_SECOND) {
                val running = state.tiles.filter { isRunning(it) }
                if (running.size < 2) return
                val last = running.filter { it.key == restarting || GridMachine.connectsOrPlays(it) }.singleOrNull()?.key
                pauseRunning(running.filter { it.key != state.sound && it.key != last }.maxByOrNull { it.startedSeq } ?: return)
            }
        }

        private fun pauseRunning(tile: GridTile) {
            if (isPlaying(tile)) pausedPlaying = true
            close(tile.key, TileStatus.Paused)
        }

        private fun isPlaying(tile: GridTile): Boolean = (tile.status as? TileStatus.Live)?.phase is PreviewPhase.Playing

        // The most recently started tile without sound: a playing one while at least two play, else one that connects or reconnects; never the
        // only playing tile.
        private fun fuseVictim(running: List<GridTile>): GridTile? {
            val twoPlay = running.count { isPlaying(it) } >= 2
            return running.filter { it.key != state.sound && isPlaying(it) == twoPlay }.maxByOrNull { it.startedSeq }
        }

        // The tap wins: the earliest started other running tile without sound, else the sound tile.
        private fun tapVictim(tapped: Long): GridTile? {
            val others = state.tiles.filter { isRunning(it) && it.key != tapped }
            return others.filter { it.key != state.sound }.minByOrNull { it.startedSeq } ?: others.minByOrNull { it.startedSeq }
        }

        private fun runningCount(): Int = state.tiles.count { isRunning(it) }

        private fun closedStatus(message: CloseMessage): TileStatus = when (message) {
            CloseMessage.NoAccess -> TileStatus.NoAccess
            CloseMessage.StreamGone -> TileStatus.Offline(null)
            is CloseMessage.NoDecoder -> TileStatus.Unsupported(message)
            is CloseMessage.Overloaded -> TileStatus.Paused
            CloseMessage.PlayerUnavailable, CloseMessage.UnsupportedAddress -> TileStatus.Failed(message)
        }

        fun runs(key: Long, attempt: Long): Boolean = attempt != PreviewMachine.NONE && tile(key)?.machine?.attempt == attempt

        private fun statusOf(entry: ViewStreamEntry): TileStatus = when {
            !entry.accessible -> TileStatus.NoAccess
            state.single.inWindow && state.single.streamId == entry.id -> TileStatus.InWindow
            !entry.online -> offline(entry)
            else -> TileStatus.Queued
        }

        private fun offline(entry: ViewStreamEntry): TileStatus = TileStatus.Offline(StopReasonText.of(entry.stopReason, entry.kind))

        private fun hold(key: Long, shown: TileStatus, held: TileStatus) = update(key) { it.copy(status = shown, held = held) }

        // A held tile whose stream may allow its held status again: in the window it stays there; without access, or a paused tile whose
        // stream is not live, it shows why; otherwise it is back as it was.
        private fun comeBack(key: Long) {
            val tile = tile(key) ?: return
            val held = tile.held ?: return
            val entry = tile.entry
            when {
                !entry.accessible -> hold(key, TileStatus.NoAccess, held)
                state.single.inWindow && state.single.streamId == entry.id -> hold(key, TileStatus.InWindow, held)
                held == TileStatus.Paused && !entry.online -> hold(key, offline(entry), held)
                else -> settle(key, held)
            }
        }

        /** Steps the tile's machine; false when there is none or the input is not one it awaits. */
        private fun feed(key: Long, input: PreviewInput): Boolean {
            val tile = tile(key) ?: return false
            val machine = tile.machine ?: return false
            val step = PreviewMachine.next(machine, input)
            if (step.state == machine) return false
            state = state.copy(usedId = maxOf(state.usedId, step.state.seq))
            var poll = tile.poll?.takeIf { it.id == step.state.pending }
            var check = tile.check?.takeIf { it.id == step.state.check }
            step.effects.forEach { effect ->
                when (effect) {
                    is PreviewEffect.Poll -> poll = Due(effect.id, atMs + effect.delayMs)
                    is PreviewEffect.CheckAccess -> check = Due(effect.id, atMs + effect.delayMs)
                    PreviewEffect.RefreshList -> Unit
                    else -> effects += GridEffect.Tile(key, effect)
                }
            }
            when (val phase = step.state.phase) {
                is PreviewPhase.Closed -> settle(key, phase.message?.let(::closedStatus) ?: TileStatus.Offline(null))
                else -> {
                    update(key) {
                        val sameAttempt = step.state.attempt == machine.attempt
                        it.copy(
                            status = TileStatus.Live(phase), machine = step.state, poll = poll, check = check, audio = it.audio && sameAttempt,
                            audioAbsent = it.audioAbsent && sameAttempt, waiting = false
                        )
                    }
                    // A tile that reconnects or stops gives the turn up: it will not connect now (spec 5.5)
                    if (state.starting == key && (phase is PreviewPhase.Reconnecting || phase is PreviewPhase.Stopped)) state = state.copy(starting = null)
                }
            }
            return true
        }

        private fun requests(machine: PreviewState, input: PreviewInput): Boolean =
            PreviewMachine.next(machine, input).effects.any { it is PreviewEffect.RequestPlayback }

        /** As [feed], except a step that would ask for a playback: the tile then waits in the line for the turn, and [fill] feeds it. */
        private fun feedOrWait(key: Long, input: PreviewInput) {
            val machine = tile(key)?.machine ?: return
            if (requests(machine, input)) update(key) { it.copy(waiting = true) } else feed(key, input)
        }

        /** Feeds a waiting tile its restart, which takes the turn if it asks for a playback. */
        private fun restart(key: Long, input: PreviewInput) {
            val machine = tile(key)?.machine ?: return
            update(key) { it.copy(waiting = false) }
            val asks = requests(machine, input)
            if (feed(key, input) && asks) takeTurn(key)
        }

        private fun takeTurn(key: Long) {
            val seq = state.seq + 1
            state = state.copy(seq = seq, starting = key)
            effects += GridEffect.StartTimer(key, seq, GridMachine.START_TIMEOUT_MS)
        }

        private fun start(key: Long) {
            val begun = PreviewMachine.start(StreamPreviewController.baseAfter(state.usedId))
            val seq = state.seq + 1
            state = state.copy(usedId = maxOf(state.usedId, begun.state.seq))
            update(key) {
                it.copy(
                    status = TileStatus.Live(begun.state.phase), machine = begun.state, startedSeq = seq, poll = null, check = null, audio = false,
                    audioAbsent = false
                )
            }
            begun.effects.forEach { effects += GridEffect.Tile(key, it) }
            takeTurn(key)
        }

        /** Closes the tile's machine, if any, and leaves the tile in [status]. */
        private fun close(key: Long, status: TileStatus) {
            tile(key)?.machine?.let { machine ->
                val step = PreviewMachine.next(machine, PreviewInput.Close)
                state = state.copy(usedId = maxOf(state.usedId, step.state.seq))
                step.effects.forEach { effects += GridEffect.Tile(key, it) }
            }
            settle(key, status)
        }

        private fun settle(key: Long, status: TileStatus) {
            update(key) {
                val sawOffline = it.sawOffline && status !is TileStatus.Unsupported
                it.copy(
                    status = status, machine = null, poll = null, check = null, audio = false, audioAbsent = false, sawOffline = sawOffline,
                    held = null, waiting = false
                )
            }
            if (state.sound == key) {
                state = state.copy(sound = null)
                effects += GridEffect.Sound(null)
            }
            if (state.starting == key) state = state.copy(starting = null)
            if (status == TileStatus.Paused) effects += GridEffect.Thumbnail(key)
        }

        /** [tiles] leave the page: their machines close to the status of their entries, and with [resetPaused] paused ones too, held or not. */
        private fun closeAway(tiles: List<GridTile>, resetPaused: Boolean) = tiles.forEach { tile ->
            val paused = tile.status == TileStatus.Paused || tile.held == TileStatus.Paused
            if (tile.machine != null) close(tile.key, statusOf(tile.entry)) else if (resetPaused && paused) setStatus(tile.key, statusOf(tile.entry))
        }

        private fun letGo(resetPaused: Boolean) {
            closeAway(state.tiles, resetPaused)
            state = state.copy(starting = null, window = 0)
            effects += GridEffect.ReleasePlayer
        }

        /**
         * While no tile has the turn, the page's first tile in the line takes it: a waiting restart (a reconnect re-checks the budget first,
         * counting its tile as connecting; a revived stream rechecks the limit and the budget and pauses at them), or a queued tile, which
         * starts if there is a place for it and it fits the budget; one that does not fit pauses and the next one tries; with no place, the
         * page's queued tiles pause.
         */
        private fun fill() {
            while (state.active && !state.awaitingRead && state.starting == null) {
                val page = onPage().map { state.tiles[it] }
                val next = page.filter { it.status == TileStatus.Queued || it.waiting }.minByOrNull { it.turnOrder } ?: return
                val machine = next.machine
                when {
                    machine == null && runningCount() < bound && fits(next) -> start(next.key)
                    machine == null && runningCount() < bound -> close(next.key, TileStatus.Paused)
                    machine == null -> page.filter { it.status == TileStatus.Queued }.forEach { close(it.key, TileStatus.Paused) }
                    machine.phase is PreviewPhase.Reconnecting -> {
                        overBudget(restarting = next.key)
                        if (tile(next.key)?.machine != null) restart(next.key, PreviewInput.TimerFired(machine.pending))
                    }
                    machine.phase is PreviewPhase.Stopped && next.entry.online && (runningCount() >= bound || !fits(next)) ->
                        close(next.key, TileStatus.Paused)
                    machine.phase is PreviewPhase.Stopped -> restart(next.key, PreviewInput.Polled(machine.pending, next.entry.toViewerStream()))
                    else -> update(next.key) { it.copy(waiting = false) }
                }
            }
        }
    }
}

/** The positions of the tiles on the page shown. */
internal fun GridState.shownIndices(): IntRange = GridPages.indices(GridPages.clamp(page, tiles.size, perPage), tiles.size, perPage)

/**
 * The tiles of the page shown that can show a picture, now or once started: queued, live or paused. They get a surface; offline, no-access,
 * unsupported, failed tiles and the one in the window get none until they can start again.
 */
internal fun GridState.pictureKeys(): Set<Long> =
    shownIndices().map { tiles[it] }.filter { it.status == TileStatus.Queued || it.status is TileStatus.Live || it.status == TileStatus.Paused }
        .mapTo(HashSet()) { it.key }
