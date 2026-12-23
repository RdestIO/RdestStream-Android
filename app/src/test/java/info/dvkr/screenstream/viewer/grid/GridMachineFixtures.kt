package info.dvkr.screenstream.viewer.grid

import info.dvkr.screenstream.viewer.PreviewEffect
import info.dvkr.screenstream.viewer.PreviewEffect.RequestPlayback
import info.dvkr.screenstream.viewer.PreviewEffect.StopWhep
import info.dvkr.screenstream.viewer.PreviewInput
import info.dvkr.screenstream.viewer.PreviewInput.CannotDecode
import info.dvkr.screenstream.viewer.PreviewInput.ConnectedFor10s
import info.dvkr.screenstream.viewer.PreviewInput.Lost
import info.dvkr.screenstream.viewer.PreviewInput.PlaybackFailed
import info.dvkr.screenstream.viewer.PreviewInput.PlaybackIssued
import info.dvkr.screenstream.viewer.PreviewInput.PlaybackUnusable
import info.dvkr.screenstream.viewer.PreviewInput.TimerFired
import info.dvkr.screenstream.viewer.PreviewInput.Unavailable
import info.dvkr.screenstream.viewer.PreviewInput.WhepRejected
import info.dvkr.screenstream.viewer.PreviewPhase
import info.dvkr.screenstream.viewer.PreviewState
import info.dvkr.screenstream.viewer.ViewerApiError
import info.dvkr.screenstream.viewer.grid.GridEffect.Tile
import info.dvkr.screenstream.viewer.grid.GridInput.AudioReceived
import info.dvkr.screenstream.viewer.grid.GridInput.Covered
import info.dvkr.screenstream.viewer.grid.GridInput.Foreground
import info.dvkr.screenstream.viewer.grid.GridInput.FrameDrawn
import info.dvkr.screenstream.viewer.grid.GridInput.Gone
import info.dvkr.screenstream.viewer.grid.GridInput.Machine
import info.dvkr.screenstream.viewer.grid.GridInput.NoDecoder
import info.dvkr.screenstream.viewer.grid.GridInput.Overloaded
import info.dvkr.screenstream.viewer.grid.GridInput.Page
import info.dvkr.screenstream.viewer.grid.GridInput.PerPage
import info.dvkr.screenstream.viewer.grid.GridInput.Read
import info.dvkr.screenstream.viewer.grid.GridInput.ReadFailed
import info.dvkr.screenstream.viewer.grid.GridInput.Single
import info.dvkr.screenstream.viewer.grid.GridInput.SoundTap
import info.dvkr.screenstream.viewer.grid.GridInput.StartTimedOut
import info.dvkr.screenstream.viewer.grid.GridInput.Tap
import info.dvkr.screenstream.viewer.views.ViewStreamEntry
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

// Shared by GridMachineTest and GridMachinePropertiesTest.

internal fun entry(id: String, online: Boolean = true, accessible: Boolean = true, stop: String? = null) =
    ViewStreamEntry(id, "Dron $id", "device", if (accessible) "p-$id" else null, online && accessible, stop, accessible)

/** A live stream the caller can reach, with the video the server declares for it. */
internal fun entry(id: String, width: Int?, height: Int?, fps: Double?, online: Boolean = true) =
    ViewStreamEntry(id, "Dron $id", "device", "p-$id", online, null, true, width, height, fps)

internal fun fullHd(vararg ids: String, fps: Double = 30.0): Array<ViewStreamEntry> = ids.map { entry(it, 1920, 1080, fps) }.toTypedArray()

/** Phone screens at 15 frames: about 1/14 of a 1080p30 stream, so the decode budget never limits a page of them. */
internal fun small(vararg ids: String): Array<ViewStreamEntry> = ids.map { entry(it, 756, 378, 15.0) }.toTypedArray()

internal fun tile(entry: ViewStreamEntry, videoWidth: Int = 0, videoHeight: Int = 0, measuredFps: Int = 0) =
    GridTile(1, entry, TileStatus.Queued, videoWidth = videoWidth, videoHeight = videoHeight, measuredFps = measuredFps)

internal fun step(s: GridState, input: GridInput, atMs: Long = 0) = GridMachine.next(s, input, atMs)

internal fun opened(vararg entries: ViewStreamEntry, perPage: Int = 4): GridStep =
    step(step(GridMachine.open("v1", "Akcja Odra", perPage, after = null), Foreground(true)).state, Read(0, "Akcja Odra", entries.toList()))

internal fun GridStep.tile(id: String) = state.tiles.single { it.entry.id == id }
internal fun GridStep.requested() = effects.filterIsInstance<Tile>().filter { it.effect is RequestPlayback }.map { it.key }

internal fun GridStep.on(input: GridInput, atMs: Long = 0): GridStep = step(state, input, atMs)
internal fun GridStep.key(id: String): Long = tile(id).key
internal fun GridStep.status(id: String): TileStatus = tile(id).status
internal fun GridStep.machine(id: String): PreviewState = tile(id).machine ?: fail("tile $id has no machine")
internal fun GridStep.feed(id: String, atMs: Long = 0, input: (PreviewState) -> PreviewInput): GridStep = on(Machine(key(id), input(machine(id))), atMs)
internal fun GridStep.read(vararg entries: ViewStreamEntry, at: Long = 0): GridStep = on(Read(at, "Akcja Odra", entries.toList()), at)
internal fun GridStep.stopped(): List<Long> = effects.filterIsInstance<Tile>().filter { it.effect == StopWhep }.map { it.key }

/** The tile's picture: the size the view declares, else 1920×1080. */
internal fun GridStep.picture(id: String): Pair<Int, Int> {
    val e = tile(id).entry
    return if ((e.width ?: 0) > 0 && (e.height ?: 0) > 0) e.width!! to e.height!! else 1920 to 1080
}

/** The first frame of the tile's running attempt, of its [picture]. */
internal fun GridStep.drawn(id: String): GridStep = picture(id).let { (w, h) -> on(FrameDrawn(key(id), machine(id).attempt, w, h)) }

/** From a tile that awaits its playback: PlaybackIssued → FrameDrawn, which ends the turn; the step of the first frame. */
internal fun GridStep.firstFrame(id: String): GridStep = feed(id) { PlaybackIssued(it.pending) }.drawn(id)

/** [firstFrame], then Playing with the same size, in the engine's order. */
internal fun GridStep.playing(id: String): GridStep =
    firstFrame(id).let { drawn -> picture(id).let { (w, h) -> drawn.on(GridInput.Playing(key(id), drawn.machine(id).attempt, w, h)) } }

internal fun GridStep.audible(id: String): GridStep = on(AudioReceived(key(id), machine(id).attempt))
internal fun GridStep.heard(id: String): GridStep = audible(id).on(SoundTap(key(id)))

internal fun GridStep.unchanged(input: GridInput, atMs: Long = 0) {
    val next = on(input, atMs)
    assertEquals(state, next.state, "$input"); assertTrue(next.effects.isEmpty(), "$input: ${next.effects}")
}

internal fun live(vararg ids: String): Array<ViewStreamEntry> = ids.map { entry(it) }.toTypedArray()
internal fun network() = ViewerApiError.Network(IOException())
internal val playingPhase = TileStatus.Live(PreviewPhase.Playing(0))

internal fun fourPlaying() = opened(*live("1", "2", "3", "4")).playing("1").playing("2").playing("3").playing("4")

/** Limit 2 from two fuse decisions on page 0, then page 1: tiles 5 and 6 start in turn, 7 and 8 are paused before their first start. */
internal fun limitTwoOnPageOne(): Pair<GridStep, GridStep> {
    val two = opened(*live("1", "2", "3", "4", "5", "6", "7", "8")).playing("1").playing("2").playing("3").playing("4")
        .on(Overloaded(0)).on(Overloaded(1))
    return two to two.on(Page(1)).playing("5").playing("6")
}

internal val sharedNetwork = network()
internal val sharedUnauthorized = ViewerApiError.Unauthorized()

/** Every kind of input, for [s]'s tiles and for a key no tile has, with the ids their machines await. */
internal fun inputsFor(s: GridStep): List<GridInput> {
    val view = s.state.tiles.map { it.entry }
    val keys = s.state.tiles.map { it.key } + 99L
    return listOf(
        Read(0, "Akcja Odra", view), Read(400_000, "Nowa nazwa", view.reversed()), Read(0, "Akcja Odra", view.drop(1)),
        Read(0, "Akcja Odra", view.map { it.copy(online = false) }), Read(0, "Akcja Odra", view.map { it.copy(accessible = false, online = false, path = null) }),
        ReadFailed(0, sharedNetwork), ReadFailed(400_000, sharedUnauthorized), Gone, GridInput.Close, GridInput.Back, GridInput.Shrink, PerPage(4),
        PerPage(9), Page(0), Page(1), Page(-1),
        Foreground(true), Foreground(false), Covered(true), Covered(false), Single(SinglePreview(null, false)), Single(SinglePreview("1", false)),
        Single(SinglePreview("1", true)), Single(SinglePreview("2", true)), Single(SinglePreview("x", true, 3840, 2160)), Overloaded(s.state.window),
        Overloaded(s.state.window - 1)
    ) + keys.flatMap { k ->
        val tile = s.state.tiles.firstOrNull { it.key == k }
        val p = tile?.machine?.pending ?: 5L
        val a = tile?.machine?.attempt ?: 6L
        listOf(
            Machine(k, PlaybackIssued(p)), Machine(k, PlaybackFailed(p, sharedNetwork)), Machine(k, PlaybackUnusable(p)), Machine(k, Lost(a)),
            Machine(k, WhepRejected(a, 404, false)), Machine(k, CannotDecode(a, "H.264", true)), Machine(k, CannotDecode(a, null, false)),
            Machine(k, Unavailable(a)), Machine(k, TimerFired(p)), Machine(k, ConnectedFor10s(p)), GridInput.Playing(k, a, 1280, 720), FrameDrawn(k, a, 1280, 720),
            StartTimedOut(k, s.state.seq), AudioReceived(k, a), NoDecoder(k, a, dropped = true), Tap(k), SoundTap(k), GridInput.Rate(k, a, 60),
            GridInput.Window(k)
        )
    }
}

/** A tap enlarges the playing tile [id], and "Window" on it hands the grid over to the single preview. */
internal fun GridStep.handOver(id: String): GridStep = on(Tap(key(id))).on(GridInput.Window(key(id)))

/**
 * A grid driven as its controller drives it: every [GridEffect.StartTimer], [PreviewEffect.Wait] and [PreviewEffect.WatchConnection] comes
 * back at its time, and [answer] gives each tile's answers to its effects, with their times. [requestedAt]: the times of each tile's
 * playback requests. [log]: every effect, with its time.
 */
internal class Driven(start: GridStep, private val answer: (key: Long, effect: PreviewEffect, atMs: Long) -> List<Pair<Long, GridInput>>) {
    private class Event(val atMs: Long, val order: Long, val input: GridInput)

    var step: GridStep = start
        private set
    var now: Long = 0L
        private set
    val requestedAt: MutableMap<Long, MutableList<Long>> = linkedMapOf()
    val log: MutableList<Pair<Long, GridEffect>> = mutableListOf()
    private val events = java.util.PriorityQueue<Event>(compareBy<Event>({ it.atMs }, { it.order }))
    private var order = 0L

    init {
        take(start)
    }

    fun at(atMs: Long, input: GridInput) {
        events += Event(atMs, order++, input)
    }

    fun runUntil(atMs: Long) {
        while (events.isNotEmpty() && events.peek().atMs <= atMs) {
            val event = events.poll()
            now = event.atMs
            step = step.on(event.input, now)
            take(step)
        }
        now = atMs
    }

    private fun take(s: GridStep) = s.effects.forEach { effect ->
        log += now to effect
        when (effect) {
            is GridEffect.StartTimer -> at(now + effect.delayMs, GridInput.StartTimedOut(effect.key, effect.seq))
            is Tile -> {
                when (val e = effect.effect) {
                    is PreviewEffect.Wait -> at(now + e.delayMs, Machine(effect.key, TimerFired(e.id)))
                    is PreviewEffect.WatchConnection -> at(now + e.delayMs, Machine(effect.key, ConnectedFor10s(e.id)))
                    is RequestPlayback -> requestedAt.getOrPut(effect.key) { mutableListOf() } += now
                    else -> Unit
                }
                answer(effect.key, effect.effect, now).forEach { (atMs, input) -> at(atMs, input) }
            }
            else -> Unit
        }
    }
}

/**
 * A tile whose playback is issued after 100 ms and whose first frame ([width] × [height]) is drawn 700 ms after its WHEP attempt starts, if
 * [frames]; the engine's Playing with the same size follows [playingAfterMs] later (its stats sample).
 */
internal fun healthy(
    key: Long, effect: PreviewEffect, atMs: Long, frames: Boolean = true, width: Int = 1920, height: Int = 1080, playingAfterMs: Long = 0
): List<Pair<Long, GridInput>> = when (effect) {
    is RequestPlayback -> listOf(atMs + 100 to Machine(key, PlaybackIssued(effect.id)))
    is PreviewEffect.StartWhep -> listOfNotNull(
        if (frames) atMs + 700 to FrameDrawn(key, effect.attempt, width, height) else null,
        atMs + 700 + playingAfterMs to GridInput.Playing(key, effect.attempt, width, height)
    )
    else -> emptyList()
}

/** A tile whose every playback request fails 200 ms later with a network error, so it reconnects again and again. */
internal fun failing(key: Long, effect: PreviewEffect, atMs: Long): List<Pair<Long, GridInput>> =
    if (effect is RequestPlayback) listOf(atMs + 200 to Machine(key, PlaybackFailed(effect.id, sharedNetwork))) else emptyList()
