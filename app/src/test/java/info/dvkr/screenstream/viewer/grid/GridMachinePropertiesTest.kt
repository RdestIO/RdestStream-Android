package info.dvkr.screenstream.viewer.grid

import info.dvkr.screenstream.viewer.CloseMessage
import info.dvkr.screenstream.viewer.PreviewEffect
import info.dvkr.screenstream.viewer.PreviewEffect.RequestPlayback
import info.dvkr.screenstream.viewer.PreviewEffect.StartWhep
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
import info.dvkr.screenstream.viewer.PreviewMachine
import info.dvkr.screenstream.viewer.PreviewPhase
import info.dvkr.screenstream.viewer.PreviewState
import info.dvkr.screenstream.viewer.StopReasonText
import info.dvkr.screenstream.viewer.ViewerApiError
import info.dvkr.screenstream.viewer.ViewerStream
import info.dvkr.screenstream.viewer.grid.GridEffect.End
import info.dvkr.screenstream.viewer.grid.GridEffect.OpenSingle
import info.dvkr.screenstream.viewer.grid.GridEffect.ReleasePlayer
import info.dvkr.screenstream.viewer.grid.GridEffect.ResetLoad
import info.dvkr.screenstream.viewer.grid.GridEffect.Sound
import info.dvkr.screenstream.viewer.grid.GridEffect.StartTimer
import info.dvkr.screenstream.viewer.grid.GridEffect.Thumbnail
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
import info.dvkr.screenstream.viewer.grid.GridInput.Rate
import info.dvkr.screenstream.viewer.grid.GridInput.Read
import info.dvkr.screenstream.viewer.grid.GridInput.ReadFailed
import info.dvkr.screenstream.viewer.grid.GridInput.Single
import info.dvkr.screenstream.viewer.grid.GridInput.SoundTap
import info.dvkr.screenstream.viewer.grid.GridInput.StartTimedOut
import info.dvkr.screenstream.viewer.grid.GridInput.Tap
import info.dvkr.screenstream.viewer.views.ViewStreamEntry
import java.io.File
import java.io.IOException
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail


class GridMachinePropertiesTest {

    @Test fun theMachineHasNoClockNoThreadAndNoAndroid() {
        val candidates = listOf(File(MACHINE_SOURCE), File("app/$MACHINE_SOURCE"))
        val source = candidates.firstOrNull { it.exists() }?.readText() ?: fail("cannot locate $MACHINE_SOURCE from ${File("").absolutePath}")
        listOf("import android", "kotlinx.coroutines", "System.", "Thread", "java.time", "Clock", "delay(", "Handler", "XLog", "Random").forEach {
            assertTrue(it !in source, "GridMachine.kt mentions $it")
        }
    }

    // The promises, each over a table

    /** Grids in the states that matter, from an empty one to an ended one. */
    private fun scenes(): Map<String, GridStep> {
        val rejected = opened(*live("1", "2", "3")).feed("1") { PlaybackIssued(it.pending) }.feed("1") { WhepRejected(it.attempt, 404, false) }
        val playing = opened(*live("1", "2", "3")).playing("1").playing("2").heard("1")
        return linkedMapOf(
            "empty" to step(GridMachine.open("v1", "Akcja Odra", 4, after = null), Foreground(true)),
            "starting" to opened(*live("1", "2", "3"), entry("4", online = false), entry("5", accessible = false)),
            "playing with sound" to playing,
            "stopped with a poll due" to rejected,
            "checking access" to opened(entry("1")).playing("1").feed("1", atMs = 10_000) { ConnectedFor10s(it.pending) },
            "at the limit" to opened(*live("1", "2", "3")).playing("1").playing("2").playing("3").on(Overloaded(0)),
            "enlarged" to playing.on(Tap(playing.key("2"))),
            "handed over" to playing.handOver("2"),
            "covered" to playing.on(Covered(true)),
            "on page 1" to opened(*live("1", "2", "3", "4", "5", "6")).on(Page(1)).playing("5"),
            "in the window" to playing.on(Single(SinglePreview("2", true))),
            "unsupported and failed" to opened(*live("1", "2")).feed("1") { PlaybackIssued(it.pending) }.feed("1") { WhepRejected(it.attempt, 400, true) }
                .feed("2") { PlaybackUnusable(it.pending) },
            "ended" to playing.on(Gone)
        )
    }

    private fun GridState.withoutTimes() = copy(tiles = tiles.map { it.copy(poll = it.poll?.copy(atMs = 0), check = it.check?.copy(atMs = 0)) })

    // Determinism: the same state, input and time give the same step; the time only places the polls and checks it schedules.
    @Test fun theSameStateInputAndTimeGiveTheSameStep() {
        scenes().forEach { (name, s) ->
            inputsFor(s).forEach { input ->
                val steps = listOf(0L, 7_000L, 400_000L).map { at -> at to s.on(input, at) }
                steps.forEach { (at, a) ->
                    val b = s.on(input, at)
                    assertEquals(a.state, b.state, "$name × $input @$at"); assertEquals(a.effects, b.effects, "$name × $input @$at")
                }
                steps.zipWithNext().forEach { (x, y) ->
                    assertEquals(x.second.effects, y.second.effects, "$name × $input"); assertEquals(x.second.state.withoutTimes(), y.second.state.withoutTimes(), "$name × $input")
                }
            }
        }
    }

    // One cause, one effect: no step repeats an effect, and the same input again (a second tap on the sound, a second Back excepted) adds
    // none.
    @Test fun noCauseGivesItsEffectTwice() {
        scenes().forEach { (name, s) ->
            inputsFor(s).forEach { input ->
                val first = s.on(input, 400_000)
                assertEquals(first.effects.distinct(), first.effects, "$name × $input")
                if (input is SoundTap || input == GridInput.Back) return@forEach
                assertEquals(emptyList(), first.on(input, 400_000).effects, "$name × $input twice")
            }
        }
    }

    // Each row: tiles playing, which tile has the sound, the decisions taken in turn, the limit after each.
    @Test fun theLimitIsNeverBelowOne() {
        fun tilesPlaying(n: Int): GridStep = (1..n).fold(opened(*(1..n).map { entry("$it") }.toTypedArray())) { s, i -> s.playing("$i") }
        fun fuse(s: GridStep, times: Int) = (0 until times).scan(s) { r, _ -> r.on(Overloaded(r.state.window)) }.drop(1)
        fun noDecoders(s: GridStep, ids: List<String>) =
            ids.scan(s) { r, id -> r.on(NoDecoder(r.key(id), r.tile(id).machine?.attempt ?: 0, dropped = true)) }.drop(1)
        val rows: List<Pair<String, List<GridStep>>> = listOf(
            "fuse, 1 playing" to fuse(tilesPlaying(1), 3),
            "fuse, 2 playing" to fuse(tilesPlaying(2), 3),
            "fuse, 4 playing" to fuse(tilesPlaying(4), 5),
            "fuse, 4 playing, sound on the first" to fuse(tilesPlaying(4).heard("1"), 5),
            "fuse, 2 playing, sound on the second" to fuse(tilesPlaying(2).heard("2"), 3),
            "no decoder, 1 playing" to noDecoders(tilesPlaying(1), listOf("1")),
            "no decoder, 4 playing, last to first" to noDecoders(tilesPlaying(4), listOf("4", "3", "2", "1")),
            "no decoder, 3 playing, first to last" to noDecoders(tilesPlaying(3), listOf("1", "2", "3"))
        )
        val expected: Map<String, List<Int?>> = mapOf(
            "fuse, 1 playing" to listOf(null, null, null),
            "fuse, 2 playing" to listOf(1, 1, 1),
            "fuse, 4 playing" to listOf(3, 2, 1, 1, 1),
            "fuse, 4 playing, sound on the first" to listOf(3, 2, 1, 1, 1),
            "fuse, 2 playing, sound on the second" to listOf(1, 1, 1),
            "no decoder, 1 playing" to listOf(1),
            "no decoder, 4 playing, last to first" to listOf(3, 2, 1, 1),
            "no decoder, 3 playing, first to last" to listOf(2, 1, 1)
        )
        rows.forEach { (name, steps) -> assertEquals(expected[name], steps.map { it.state.limit }, name) }
        rows.filter { it.first.startsWith("fuse") && it.first != "fuse, 1 playing" }.forEach { (name, steps) ->
            assertEquals(1, steps.last().state.tiles.count { it.machine != null }, name)
        }
        assertEquals(playingPhase, rows.single { it.first == "fuse, 4 playing, sound on the first" }.second.last().status("1"))
    }

    // On an active grid that stays on its page, only a tap starts a paused tile again, also when a place frees up.
    @Test fun aPausedTileNeverRestartsByItself() {
        val base = opened(*live("1", "2", "3")).playing("1").playing("2").playing("3").on(Overloaded(0))
        val (k1, k3) = base.key("1") to base.key("3")
        val a1 = base.machine("1").attempt
        assertEquals(TileStatus.Paused, base.status("3")); assertEquals(2, base.state.limit)
        val rows: Map<String, List<GridInput>> = linkedMapOf(
            "first frames" to listOf(FrameDrawn(k1, a1, 1920, 1080), FrameDrawn(k3, a1, 1920, 1080), FrameDrawn(k3, 0, 1920, 1080)),
            "start timeouts" to listOf(StartTimedOut(k3, 3), StartTimedOut(k3, 4)),
            "live reads" to listOf(Read(0, "Akcja Odra", live("1", "2", "3").toList()), Read(20_000, "Akcja Odra", live("3", "2", "1").toList())),
            "failed reads" to listOf(ReadFailed(0, sharedNetwork), ReadFailed(0, sharedUnauthorized)),
            "another fuse decision" to listOf(Overloaded(1), Overloaded(2)),
            "no decoder on another tile" to listOf(NoDecoder(k1, a1, dropped = true)),
            "another tile reconnects" to listOf(Machine(k1, Lost(a1))),
            "another tile closes" to listOf(Machine(k1, Unavailable(a1))),
            "another tile closes, then this stream stops and comes back" to listOf(
                Machine(k1, Unavailable(a1)), Read(0, "Akcja Odra", listOf(entry("1"), entry("2"), entry("3", online = false, stop = "device_stop"))),
                Read(10_000, "Akcja Odra", live("1", "2", "3").toList())
            ),
            "another tile leaves the view" to listOf(Read(0, "Akcja Odra", live("2", "3").toList())),
            "another tile loses access" to listOf(Read(0, "Akcja Odra", listOf(entry("1", accessible = false), entry("2"), entry("3")))),
            "another tile goes to the window" to listOf(Single(SinglePreview("1", true))),
            "the same page" to listOf(Page(0), PerPage(4), Foreground(true), Covered(false)),
            "sound" to listOf(AudioReceived(k3, 0), SoundTap(k3))
        )
        // Paused, or showing why its stream cannot play (ruling I2), and never asked to connect; paused again at the end of every row
        fun stillPaused(s: GridStep, where: String) {
            assertTrue(s.status("3").let { it == TileStatus.Paused || it is TileStatus.Offline || it == TileStatus.NoAccess }, "$where: ${s.status("3")}")
            assertFalse(k3 in s.requested(), where)
        }
        rows.forEach { (name, inputs) ->
            val end = inputs.fold(base) { s, input -> s.on(input).also { stillPaused(it, "$name: $input") } }
            assertEquals(TileStatus.Paused, end.status("3"), name)
        }
        val all = rows.values.flatten().fold(base) { s, input -> s.on(input).also { stillPaused(it, "all: $input") } }
        assertEquals(TileStatus.Paused, all.status("3")); assertEquals(listOf(k3), all.on(Tap(k3)).requested())
    }

    // Each row: the taps and audio in turn on three playing tiles, the sound changes they give, the tile heard at the end.
    @Test fun soundIsOnAtMostOneTile() {
        val base = opened(*live("1", "2", "3")).playing("1").playing("2").playing("3")
        val k = listOf("1", "2", "3").associateWith { base.key(it) }
        fun act(s: GridStep, action: String): GridStep {
            val (verb, id) = action.split(" ")
            return when (verb) {
                "audio" -> s.audible(id)
                "tap" -> s.on(SoundTap(k.getValue(id)))
                "lost" -> s.feed(id) { Lost(it.attempt) }
                "unavailable" -> s.feed(id) { Unavailable(it.attempt) }
                else -> fail(action)
            }
        }
        val rows: List<Triple<List<String>, List<Long?>, Long?>> = listOf(
            Triple(listOf("tap 1"), emptyList(), null),
            Triple(listOf("audio 1", "tap 1"), listOf(k["1"]), k["1"]),
            Triple(listOf("audio 1", "audio 2", "tap 1", "tap 2"), listOf(k["1"], k["2"]), k["2"]),
            Triple(listOf("audio 1", "audio 2", "tap 1", "tap 2", "tap 2"), listOf(k["1"], k["2"], null), null),
            Triple(listOf("audio 1", "tap 1", "tap 1", "tap 1"), listOf(k["1"], null, k["1"]), k["1"]),
            Triple(listOf("audio 1", "audio 2", "audio 3", "tap 1", "tap 2", "tap 3", "tap 1"), listOf(k["1"], k["2"], k["3"], k["1"]), k["1"]),
            Triple(listOf("audio 1", "tap 1", "lost 1", "tap 2"), listOf(k["1"]), k["1"]),
            Triple(listOf("audio 1", "tap 1", "lost 1", "tap 1"), listOf(k["1"], null), null),
            Triple(listOf("audio 1", "tap 1", "unavailable 1"), listOf(k["1"], null), null),
            Triple(listOf("audio 1", "lost 1", "tap 1"), emptyList(), null)
        )
        rows.forEach { (actions, sounds, heard) ->
            var s = base
            val seen = mutableListOf<Long?>()
            actions.forEach { action ->
                s = act(s, action)
                val changes = s.effects.filterIsInstance<Sound>()
                assertTrue(changes.size <= 1, "$actions: $action"); changes.forEach { assertEquals(s.state.sound, it.key, "$actions: $action") }
                seen += changes.map { it.key }
            }
            assertEquals(sounds, seen, "$actions"); assertEquals(heard, s.state.sound, "$actions")
        }
    }

    // Each row: a stream that is not live, taken through every input that could start a tile; no playback until a read shows it live.
    @Test fun aStreamThatIsNotLiveIsNeverRequestedBeforeItsFirstStart() {
        val rows = linkedMapOf(
            "stopped" to entry("x", online = false),
            "stopped on the device" to entry("x", online = false, stop = "device_stop"),
            "stopped from the panel" to entry("x", online = false, stop = "panel_stop"),
            "no signal" to entry("x", online = false, stop = "no_signal"),
            "no access" to entry("x", accessible = false),
            "no access, stopped" to entry("x", online = false, accessible = false, stop = "device_stop")
        )
        rows.forEach { (name, x) ->
            val view = listOf(x, entry("2"), entry("3", online = false), entry("4", online = false), entry("5", online = false))
            var s = opened(*view.toTypedArray())
            val kx = s.key("x")
            val k2 = s.key("2")
            val inputs: List<(GridStep) -> GridInput> = listOf(
                { Read(0, "Akcja Odra", view) }, { StartTimedOut(k2, it.state.seq) }, { Read(10_000, "Akcja Odra", view.reversed()) },
                { Read(20_000, "Akcja Odra", view) }, { ReadFailed(30_000, sharedNetwork) }, { Foreground(false) }, { Foreground(true) }, { Covered(true) },
                { Covered(false) }, { Page(1) }, { Page(0) }, { PerPage(9) }, { PerPage(4) }, { Single(SinglePreview("x", true)) },
                { Single(SinglePreview(null, false)) }, { Tap(kx) }, { SoundTap(kx) }, { Overloaded(it.state.window) }, { FrameDrawn(kx, 0, 1920, 1080) },
                { StartTimedOut(kx, it.state.seq) }, { StartTimedOut(k2, it.state.seq) }, { NoDecoder(kx, 0, dropped = true) }, { Tap(k2) },
                { Covered(true) }, { Covered(false) }
            )
            assertFalse(kx in s.requested(), name)
            inputs.forEach { make ->
                val input = make(s)
                if (input is Tap && input.key == k2) s.tile("2").takeIf { it.machine != null }?.let { s = s.playing("2") }
                s = s.on(input)
                assertFalse(kx in s.requested(), "$name: $input"); assertNull(s.tile("x").machine, "$name: $input")
            }
            val shown = s.on(Read(40_000, "Akcja Odra", listOf(entry("x")) + view.drop(1)))
            val started = if (kx in shown.requested()) shown else {
                val turn = shown.state.starting ?: fail("$name: nothing has the turn and x did not start")
                shown.on(StartTimedOut(turn, shown.state.seq)).also { assertEquals(listOf(kx), it.requested(), name) }
            }
            assertNotNull(started.tile("x").machine, name)
        }
    }

    // Each row: one input that lets a page go; every connection of the page closes exactly once, with the sound, and once is all.
    @Test fun everyTileIsReleasedOnceOnPageChangeInactiveAndClose() {
        val five = opened(*live("1", "2", "3", "4", "5")).playing("1").playing("2").heard("1")
        val reconnecting = five.feed("2") { Lost(it.attempt) }
        val stopped = reconnecting.feed("3") { PlaybackIssued(it.pending) }.feed("3") { WhepRejected(it.attempt, 404, false) }
        val s = stopped.on(StartTimedOut(stopped.key("3"), 3))
        val keys = listOf("1", "2", "3", "4").map { s.key(it) }
        assertEquals(
            listOf(PreviewPhase.Playing(0), PreviewPhase.Reconnecting(1, 1_000), PreviewPhase.Stopped(null, 0), PreviewPhase.Connecting(0)),
            listOf("1", "2", "3", "4").map { s.machine(it).phase }
        )
        val rows: Map<GridInput, Pair<Int, GridEffect?>> = linkedMapOf(
            Page(1) to (0 to null),
            Foreground(false) to (1 to null),
            Covered(true) to (1 to null),
            GridInput.Window(s.key("1")) to (1 to OpenSingle(entry("1").toViewerStream())),
            Gone to (1 to End(GridEnd.VIEW_GONE)),
            GridInput.Close to (1 to End(GridEnd.CLOSED))
        )
        rows.forEach { (input, expected) ->
            val (releases, last) = expected
            // "Window" is on the enlarged tile only.
            val let = (if (input is GridInput.Window) s.on(Tap(input.key)) else s).on(input)
            assertEquals(keys, let.stopped(), "$input"); assertEquals(1, let.effects.count { it == Sound(null) }, "$input")
            assertEquals(releases, let.effects.count { it == ReleasePlayer }, "$input")
            last?.let { assertEquals(it, let.effects.last(), "$input") }
            assertTrue(listOf("1", "2", "3", "4").all { let.tile(it).machine == null }, "$input")
            assertEquals(emptyList(), let.on(input).effects, "$input twice")
        }
        val nine = (1..6).fold(opened(*small(*(1..9).map { "$it" }.toTypedArray()), perPage = 9)) { r, i -> r.playing("$i") }
        val four = nine.on(PerPage(4))
        assertEquals(listOf("5", "6", "7").map { nine.key(it) }, four.stopped()); assertTrue(four.effects.none { it == ReleasePlayer || it is End })
        assertTrue(listOf("5", "6", "7").all { four.tile(it).machine == null }); assertEquals(emptyList(), four.on(PerPage(4)).effects)
    }

    // Each row: an input for tile 1, with the ids its machine awaited, after the view dropped it and after the stream came back as a new tile.
    @Test fun inputsForATileThatIsGoneChangeNothing() {
        val s = opened(*live("1", "2")).playing("1").heard("1")
        val (k1, m) = s.key("1") to s.machine("1")
        val watched = s.feed("1", atMs = 10_000) { ConnectedFor10s(it.pending) }
        val check = watched.machine("1").check
        val gone = watched.read(entry("2"), at = 10_000)
        val back = gone.read(entry("2"), entry("1"), at = 10_000)
        assertNotEquals(k1, back.key("1")); assertEquals(TileStatus.Queued, back.status("1"))
        val rows = listOf(
            Machine(k1, PlaybackIssued(m.pending)), Machine(k1, ConnectedFor10s(m.pending)), Machine(k1, Lost(m.attempt)), Machine(k1, WhepRejected(m.attempt, 404, false)),
            Machine(k1, CannotDecode(m.attempt, null, false)), Machine(k1, CannotDecode(m.attempt, "H.264", true)), Machine(k1, Unavailable(m.attempt)),
            Machine(k1, PreviewInput.AccessChecked(check, entry("1").toViewerStream())), Machine(k1, PreviewInput.Close), GridInput.Playing(k1, m.attempt, 640, 480),
            FrameDrawn(k1, m.attempt, 640, 480), StartTimedOut(k1, 1), AudioReceived(k1, m.attempt), NoDecoder(k1, m.attempt, dropped = true), Tap(k1),
            SoundTap(k1), GridInput.Window(k1)
        )
        listOf(gone, back).forEach { r -> rows.forEach { r.unchanged(it); r.unchanged(it, atMs = 400_000) } }
    }

    // Each row: a read that tile 3 and later ones may not survive; the playing tiles 1 and 2 stay on the page and keep their connections.
    @Test fun aReadThatChangesTheViewKeepsTheTilesThatStayOnThePagePlaying() {
        val s = opened(*live("1", "2", "3", "4")).playing("1").playing("2")
        val kept = listOf("1", "2").map { s.tile(it) }
        val rows = linkedMapOf(
            "the last removed" to live("1", "2", "3"),
            "the connecting one removed" to live("1", "2", "4"),
            "one added at the end" to live("1", "2", "3", "4", "5"),
            "one added in front" to live("5", "1", "2", "3", "4"),
            "reordered" to live("2", "1", "4", "3"),
            "reversed" to live("4", "3", "2", "1"),
            "replaced" to live("1", "9", "2"),
            "renamed" to arrayOf(entry("1").copy(name = "Dron A"), entry("2"), entry("3"), entry("4"))
        )
        rows.forEach { (name, view) ->
            val r = s.read(*view)
            kept.forEach { before ->
                val after = r.tile(before.entry.id)
                assertEquals(before.key, after.key, name); assertEquals(before.machine, after.machine, name); assertEquals(playingPhase, after.status, name)
                assertFalse(before.key in r.stopped() || before.key in r.requested(), name)
            }
            assertEquals(view.map { it.id }, r.state.tiles.map { it.entry.id }, name)
        }
        val pushedOff = s.read(*live("5", "6", "7", "8", "1", "2"))
        assertEquals(listOf(s.key("3")) + kept.map { it.key }, pushedOff.stopped())
    }

    // Every input a grid can get, at random, over views of up to 20 streams, against every promise at once; each promise is a named check
    // of [StepCheck].
    @Test fun aRandomRunKeepsEveryPromise() {
        val run = RandomRun(Random(20_261_210L))
        repeat(60_000) { run.next(it) }
        RANDOM_RUN_FLOORS.forEach { (what, least) -> assertTrue(run.count(what) >= least, "only ${run.count(what)} × $what in ${run.counts}") }
    }

    /** The random run: a view that changes now and then, a clock, and inputs weighted towards the ones that move a grid on. */
    private class RandomRun(private val random: Random) {
        private val pool = (1..20).map { "$it" }
        // A live stream with the video the server may declare: nothing, 1080p30, 720p30, 1080p60, 4K30, a phone screen at 15, a size alone
        private val videos = listOf(Triple(null, null, null), Triple(1920, 1080, 30.0), Triple(1280, 720, 29.97), Triple(1920, 1080, 60.0),
            Triple(3840, 2160, 30.0), Triple(756, 378, 15.0), Triple(1920, 1080, null))
        private fun video(id: String): ViewStreamEntry = videos[random.nextInt(videos.size)].let { (w, h, fps) -> entry(id, w, h, fps) }
        private val sizes = listOf(1920 to 1080, 1280 to 720, 3840 to 2160, 756 to 378, 640 to 360)
        private val rates = listOf(25, 29, 31, 35, 36, 45, 60, 120)

        private val errors = listOf(network(), ViewerApiError.Unexpected(500, ""), ViewerApiError.Unauthorized(), ViewerApiError.NoAccess(), ViewerApiError.StreamNotFound())
        private val reasons = listOf(null, "device_stop", "panel_stop", "no_signal")
        private var view = pool.take(10).map { video(it) }
        private var s = opened(*view.toTypedArray())
        private var spec = Spec.of(s.state, view)
        // The grid's player (plan task 6): created by the first WHEP attempt, gone with ReleasePlayer; [playerWindow]: the ResetLoads it got
        private var player = false
        private var playerWindow = 0L
        private var now = 0L
        private val requests = HashSet<Long>()
        private val attempts = HashSet<Long>()
        val counts = HashMap<String, Int>()

        // The controller's timers, each answered at its time: a turn's StartTimer, a machine's Wait and WatchConnection
        private class Timer(val atMs: Long, val order: Long, val input: GridInput)
        private val timers = java.util.PriorityQueue<Timer>(compareBy<Timer>({ it.atMs }, { it.order }))
        private var timerOrder = 0L

        // Each tile in the line for the turn: since when (on the page of an active grid) and in which step it joined (anywhere in the view)
        private class InLine(val sinceMs: Long, var pageTiles: Int)
        private val waitingOnPage = HashMap<Long, InLine>()
        private val joinedAt = HashMap<Long, Pair<Int, Boolean>>()

        init {
            schedule(s)
        }

        fun count(what: String): Int = counts[what] ?: 0
        private fun counted(what: String, times: Int = 1) {
            if (times > 0) counts[what] = count(what) + times
        }

        fun next(n: Int) {
            val advance = random.nextInt(3_000)
            val due = timers.peek()?.takeIf { it.atMs <= now + advance }
            val input = if (due != null) {
                timers.poll()
                now = maxOf(now, due.atMs)
                due.input
            } else {
                now += advance
                if (random.nextInt(15) == 0) view = mutate(view)
                if (random.nextInt(300) == 0) view = pool.shuffled(random).take(14 + random.nextInt(7)).map { video(it) }
                if (random.nextInt(30) == 0) view = blink(view)
                pick(s.state)
            }
            val before = s
            val after = s.on(input, now)
            val specAfter = spec.next(input, after.state)
            val check = StepCheck(s, input, now, after, "step $n: $input\n  before ${s.state}\n  after ${after.state}\n  effects ${after.effects}", spec, specAfter)
            check.all()
            uniqueIds(input, after, check.where)
            firstComeFirstServed(n, input, before.state, after, check.where)
            liveness(before.state, input, after.state, check.where)
            playerWindow(after, check.where)
            check.counted().forEach { counted(it) }
            schedule(after)
            s = after
            spec = specAfter
            if (after.state.ended != null) reopen(before.state, after.state)
        }

        // Ruling (4), spec 8.5: a new load window only while the player exists, so the window the machine names is the one the player counts,
        // and 0 with no player
        private fun playerWindow(step: GridStep, where: String) {
            if (ReleasePlayer in step.effects) { player = false; playerWindow = 0 }
            if (ResetLoad in step.effects) { assertTrue(player, "a new window with no player: $where"); playerWindow++ }
            if (step.effects.any { it is Tile && it.effect is StartWhep }) player = true
            assertEquals(playerWindow, step.state.window, where)
        }

        // An ended grid ignores everything; the next grid opened after it ignores every input of its tiles, with the ids they awaited
        private fun reopen(last: GridState, ended: GridState) {
            repeat(3) { s.unchanged(pick(ended), now) }
            s = step(step(GridMachine.open("v1", "Akcja Odra", 4, after = ended), Foreground(true)).state, Read(now, "Akcja Odra", view), now)
            requests.clear(); attempts.clear(); waitingOnPage.clear(); joinedAt.clear()
            spec = Spec.of(s.state, view)
            assertFalse(player, "the ended grid released its player")
            uniqueIds(Read(0, "", view), s, "reopened")
            schedule(s)
            last.tiles.flatMap { t ->
                val p = t.machine?.pending ?: PreviewMachine.NONE
                val a = t.machine?.attempt ?: PreviewMachine.NONE
                listOf(
                    Machine(t.key, PlaybackIssued(p)), Machine(t.key, TimerFired(p)), Machine(t.key, Lost(a)), Machine(t.key, ConnectedFor10s(p)),
                    GridInput.Playing(t.key, a, 1280, 720), FrameDrawn(t.key, a, 1280, 720), StartTimedOut(t.key, last.seq), AudioReceived(t.key, a),
                    NoDecoder(t.key, a, dropped = true), Tap(t.key), SoundTap(t.key), GridInput.Window(t.key)
                )
            }.forEach { s.unchanged(it, now) }
            counted("old grid ignored")
        }

        private fun schedule(step: GridStep) = step.effects.forEach { effect ->
            val input = when (effect) {
                is StartTimer -> now + effect.delayMs to StartTimedOut(effect.key, effect.seq)
                is Tile -> when (val e = effect.effect) {
                    is PreviewEffect.Wait -> now + e.delayMs to Machine(effect.key, TimerFired(e.id))
                    is PreviewEffect.WatchConnection -> now + e.delayMs to Machine(effect.key, ConnectedFor10s(e.id))
                    else -> null
                }
                else -> null
            }
            input?.let { (atMs, i) -> timers += Timer(atMs, timerOrder++, i) }
        }

        // Ruling N1 (b), first come first served: a tile served by the line (not a tap) joined it no later than any page tile still in it. A
        // restart and a first start are two different places in the line; a page shown anew re-queues its queued tiles in page order.
        private fun firstComeFirstServed(n: Int, input: GridInput, before: GridState, after: GridStep, where: String) {
            val a = after.state
            val inLine = a.tiles.filter { it.status == TileStatus.Queued || it.waiting }.associate { it.key to it.waiting }
            val shownAnew = a.page != before.page || a.perPage != before.perPage || (!before.active && a.active)
            val served = after.effects.filterIsInstance<Tile>().singleOrNull { it.effect is RequestPlayback }?.key
            if (served != null && input != Tap(served) && !shownAnew) {
                val servedJoined = joinedAt[served]?.first ?: n
                val page = GridPages.indices(a.page, a.tiles.size, a.perPage)
                val still = page.map { a.tiles[it] }.filter { it.key in inLine }
                still.forEach { other ->
                    val joined = joinedAt[other.key]?.takeIf { it.second == inLine[other.key] }?.first ?: n
                    assertTrue(joined >= servedJoined, "first come: ${other.key} before $served: $where")
                }
                if (still.isNotEmpty()) counted("served before others")
            }
            joinedAt.keys.retainAll { k -> inLine[k] == joinedAt[k]?.second }
            if (shownAnew) GridPages.indices(a.page, a.tiles.size, a.perPage).map { a.tiles[it] }.filter { it.status == TileStatus.Queued }
                .forEach { joinedAt[it.key] = n to false }
            inLine.forEach { (k, waiting) -> joinedAt.putIfAbsent(k, n to waiting) }
        }

        // Ruling N1, liveness: a tile in the line on the page of an active grid gets the turn within (tiles on the page - 1) × 3 s, whatever
        // fails meanwhile; a tap (which takes the turn out of line), a page shown anew or another set of tiles on it, or the grid leaving the
        // screen starts the count again
        private fun liveness(b: GridState, input: GridInput, a: GridState, where: String) {
            val page = GridPages.indices(a.page, a.tiles.size, a.perPage)
            val samePage = page.map { a.tiles[it].key }.toSet() == GridPages.indices(b.page, b.tiles.size, b.perPage).map { b.tiles[it].key }.toSet()
            if (input is Tap || input is Page || input is PerPage || !samePage || !b.active || !a.active) waitingOnPage.clear()
            // Final review A.M5: the line is served from the read that ends the wait; the count starts there
            if (a.awaitingRead) return waitingOnPage.clear()
            val inLine = page.map { a.tiles[it] }.filter { it.status == TileStatus.Queued || it.waiting }.map { it.key }.toSet()
            waitingOnPage.keys.retainAll(inLine)
            inLine.forEach { k -> waitingOnPage.getOrPut(k) { InLine(now, page.count()) }.let { it.pageTiles = maxOf(it.pageTiles, page.count()) } }
            waitingOnPage.forEach { (k, w) ->
                val waited = now - w.sinceMs
                assertTrue(waited <= (w.pageTiles - 1) * GridMachine.START_TIMEOUT_MS, "liveness: tile $k in line for $waited ms on a page of ${w.pageTiles}: $where")
                if (waited > GridMachine.START_TIMEOUT_MS) counted("waited over one turn")
            }
        }

        // Ids within one grid: every playback request and WHEP attempt new; a WHEP attempt only for an issued playback.
        private fun uniqueIds(input: GridInput, step: GridStep, where: String) = step.effects.filterIsInstance<Tile>().forEach { e ->
            when (val effect = e.effect) {
                is RequestPlayback -> assertTrue(requests.add(effect.id), where)
                is StartWhep -> {
                    assertTrue(input is Machine && input.input is PlaybackIssued, where); assertTrue(attempts.add(effect.attempt), where)
                }
                else -> Unit
            }
        }

        // The stream of a paused, held or failed tile stops, loses access, or comes back
        private fun blink(v: List<ViewStreamEntry>): List<ViewStreamEntry> {
            val ids = s.state.tiles.filter { it.status == TileStatus.Paused || it.status is TileStatus.Failed || it.held != null }.map { it.entry.id }
            if (ids.isEmpty()) return v
            val id = ids[random.nextInt(ids.size)]
            val changed = when (random.nextInt(3)) {
                0 -> video(id)
                1 -> entry(id, online = false, stop = reasons[random.nextInt(reasons.size)])
                else -> entry(id, accessible = false)
            }
            return v.map { if (it.id == id) changed else it }
        }

        private fun mutate(v: List<ViewStreamEntry>): List<ViewStreamEntry> {
            val list = v.toMutableList()
            when (random.nextInt(5)) {
                0 -> if (list.isNotEmpty()) list.removeAt(random.nextInt(list.size))
                1 -> pool.filter { id -> list.none { it.id == id } }.takeIf { it.isNotEmpty() }?.let { free ->
                    list.add(random.nextInt(list.size + 1), video(free[random.nextInt(free.size)]))
                }
                2 -> if (list.size > 1) {
                    val i = random.nextInt(list.size)
                    val j = random.nextInt(list.size)
                    list[i] = list[j].also { list[j] = list[i] }
                }
                3 -> if (list.isNotEmpty()) {
                    val i = random.nextInt(list.size)
                    val online = random.nextInt(3) != 0
                    list[i] = if (online) video(list[i].id) else entry(list[i].id, online = false, stop = reasons[random.nextInt(reasons.size)])
                }
                else -> if (list.isNotEmpty()) {
                    val i = random.nextInt(list.size)
                    list[i] = entry(list[i].id, accessible = random.nextInt(4) != 0)
                }
            }
            return list
        }

        private fun pick(b: GridState): GridInput {
            val keys = b.tiles.map { it.key }
            fun anyKey(): Long = if (keys.isEmpty() || random.nextInt(10) == 0) random.nextInt(40).toLong() + 1 else keys[random.nextInt(keys.size)]
            fun <T> List<T>.pickOne(): T? = if (isEmpty()) null else this[random.nextInt(size)]
            val withMachine = b.tiles.filter { it.machine != null }
            val t = if (random.nextInt(8) != 0) withMachine.pickOne() else null
            val k = t?.key ?: anyKey()
            val stale = random.nextInt(6) == 0
            val p = if (t == null || stale) random.nextInt(9_000_000).toLong() else t.machine!!.pending
            val a = if (t == null || stale) random.nextInt(9_000_000).toLong() else t.machine!!.attempt
            val holder = b.tiles.firstOrNull { it.key == b.starting }
            // The single preview's full screen covers the grid (final review A.M3) and is left after a few steps; held until the next random
            // Single, it cut the run's active steps from 33 372 to 26 710 of 60 000 (32 293 with this exit).
            if (b.single.fullScreen && random.nextInt(6) == 0) return Single(SinglePreview(b.single.streamId, false))
            // A playing tile is enlarged now and then (spec 10.4); an enlarged one goes to the window (half the time), shrinks or is tapped
            // back within a few inputs: while it is up, no other tile takes a tap and the page stays.
            b.enlarged?.let { k ->
                if (random.nextInt(3) == 0) return when (random.nextInt(6)) {
                    0, 1, 2 -> GridInput.Window(k)
                    3 -> GridInput.Back
                    4 -> GridInput.Shrink
                    else -> Tap(k)
                }
            }
            if (b.enlarged == null && random.nextInt(20) == 0) {
                b.tiles.filter { (it.status as? TileStatus.Live)?.phase is PreviewPhase.Playing }.pickOne()?.let { return Tap(it.key) }
            }
            val r = random.nextInt(100)
            return when {
                r < 28 -> when (random.nextInt(14)) {
                    0, 1, 2, 3 -> Machine(k, PlaybackIssued(p))
                    4, 5, 6 -> sizes[random.nextInt(sizes.size)].let { (w, h) -> GridInput.Playing(k, a, w, h) }
                    7 -> Machine(k, Lost(a))
                    8 -> Machine(k, WhepRejected(a, listOf(null, 400, 404, 404, 500)[random.nextInt(5)], random.nextInt(6) == 0))
                    9 -> Machine(k, TimerFired(p))
                    10 -> Machine(k, ConnectedFor10s(p))
                    11 -> Machine(k, PlaybackFailed(p, errors[random.nextInt(errors.size)]))
                    12 -> Machine(k, CannotDecode(a, if (random.nextBoolean()) null else "H.265", random.nextBoolean()))
                    else -> if (random.nextInt(3) == 0) Machine(k, Unavailable(a)) else Machine(k, PlaybackUnusable(p))
                }
                r < 31 -> b.tiles.filter { it.machine?.phase is PreviewPhase.Reconnecting }.pickOne()?.let { Machine(it.key, TimerFired(it.machine!!.pending)) }
                    ?: Machine(k, Lost(a))
                r < 42 -> sizes[random.nextInt(sizes.size)].let { (w, h) ->
                    holder?.takeIf { random.nextInt(5) != 0 }
                        ?.let { FrameDrawn(it.key, if (stale) random.nextInt(9_000_000).toLong() else it.machine?.attempt ?: PreviewMachine.NONE, w, h) }
                        ?: FrameDrawn(k, a, w, h)
                }
                r < 46 -> holder?.takeIf { random.nextInt(4) != 0 }?.let { StartTimedOut(it.key, if (stale) b.seq - 1 else b.seq) }
                    ?: StartTimedOut(anyKey(), random.nextInt(20).toLong())
                r < 60 -> Read((now - random.nextInt(2_000)).coerceAtLeast(0), "Akcja Odra", view)
                r < 62 -> ReadFailed((now - random.nextInt(2_000)).coerceAtLeast(0), errors[random.nextInt(errors.size)])
                r < 66 -> b.tiles.filter { (it.machine?.attempt ?: PreviewMachine.NONE) != PreviewMachine.NONE }.takeIf { random.nextInt(4) != 0 }?.pickOne()
                    ?.let { AudioReceived(it.key, it.machine!!.attempt) } ?: AudioReceived(k, a)
                r < 70 -> SoundTap(
                    b.tiles.filter { it.audio && (it.status as? TileStatus.Live)?.phase is PreviewPhase.Playing }.takeIf { random.nextInt(3) != 0 }?.pickOne()?.key
                        ?: if (random.nextBoolean()) k else anyKey()
                )
                r < 73 -> if (random.nextInt(3) == 0 || !player) Rate(k, a, rates[random.nextInt(rates.size)])
                else Overloaded(if (random.nextInt(4) != 0) b.window else b.window - 1)
                r < 75 -> NoDecoder(k, a, dropped = random.nextBoolean())
                r < 80 -> Tap(
                    when (random.nextInt(3)) {
                        0 -> b.tiles.filter { (it.status as? TileStatus.Live)?.phase is PreviewPhase.Playing }
                        1 -> b.tiles.filter { it.status == TileStatus.Paused || it.status is TileStatus.Failed || it.held != null }
                        else -> emptyList()
                    }.pickOne()?.key ?: anyKey()
                )
                r < 83 -> Page(random.nextInt(6) - 1)
                r < 84 -> PerPage(if (random.nextBoolean()) 4 else 9)
                r < 88 -> Foreground(random.nextInt(4) != 0)
                r < 92 -> Covered(random.nextInt(3) == 0)
                r < 96 -> Single(
                    when (random.nextInt(4)) {
                        0 -> SinglePreview(null, false)
                        1 -> SinglePreview(pool[random.nextInt(pool.size)], false)
                        2 -> SinglePreview(pool[random.nextInt(pool.size)], false, fullScreen = true)
                        else -> if (random.nextBoolean()) SinglePreview(pool[random.nextInt(pool.size)], true)
                        else sizes[random.nextInt(sizes.size)].let { (w, h) -> SinglePreview(pool[random.nextInt(pool.size)], true, w, h) }
                    }
                )
                random.nextInt(10) == 0 -> if (random.nextBoolean()) Gone else GridInput.Close
                else -> Read(now, "Akcja Odra", view)
            }
        }
    }

    /**
     * The decode budget by spec 8.2/8.3 and rulings (2), M2 and M4, written apart from the machine and fed from the raw reads: [declared] keeps
     * each tile's last non-null width, height and rate; [windowRate], the rate last declared for the single preview's stream.
     */
    private class Spec(private val declared: Map<Long, Declared>, private val windowRate: Pair<String, Int>?) {
        data class Declared(val width: Int?, val height: Int?, val fps: Double?)

        fun next(input: GridInput, a: GridState): Spec {
            val raw = (input as? Read)?.entries?.distinctBy { it.id }?.associateBy { it.id }
            val kept = a.tiles.associate { t ->
                val old = declared[t.key]
                val e = raw?.get(t.entry.id)
                t.key to when {
                    e != null -> Declared(e.width ?: old?.width, e.height ?: old?.height, e.fps ?: old?.fps)
                    else -> old ?: fail("tile ${t.key} came without a read")
                }
            }
            val id = a.single.streamId
            val known = a.tiles.firstOrNull { it.entry.id == id }?.let { rate(kept.getValue(it.key).fps) }
            val window = if ((input is Read || input is Single) && id != null && known != null) id to known else windowRate
            return Spec(kept, window)
        }

        fun cost(t: GridTile): Long {
            val d = declared.getValue(t.key)
            val declaredFps = rate(d.fps) ?: 30
            val measured = minOf(t.measuredFps, 240)
            return pixels(t.videoWidth, t.videoHeight, d) * if (measured * 5 >= declaredFps * 6) measured else declaredFps
        }

        fun windowCost(state: GridState): Long {
            val id = state.single.streamId ?: return 0
            if (!state.single.inWindow) return 0
            val d = state.tiles.firstOrNull { it.entry.id == id }?.let { declared.getValue(it.key) }
            return pixels(state.single.width, state.single.height, d) * (rate(d?.fps) ?: windowRate?.takeIf { it.first == id }?.second ?: 30)
        }

        fun used(state: GridState): Long = used(state.tiles.filter { runs(it.machine?.phase) }, state)

        fun used(tiles: List<GridTile>, state: GridState): Long = tiles.sumOf(::cost) + windowCost(state)

        companion object {
            fun of(state: GridState, view: List<ViewStreamEntry>): Spec =
                Spec(state.tiles.associate { t -> view.first { it.id == t.entry.id }.let { t.key to Declared(it.width, it.height, it.fps) } }, null)

            fun runs(phase: PreviewPhase?) = phase is PreviewPhase.Connecting || phase is PreviewPhase.Playing || phase is PreviewPhase.Reconnecting

            // Final review A.M2: within 1 % of a whole number counts as that number, else rounded up.
            private fun rate(fps: Double?): Int? = fps?.takeIf { it > 0 }?.let {
                val whole = kotlin.math.round(it)
                minOf(if (whole >= 1 && kotlin.math.abs(it - whole) * 100 <= whole) whole else kotlin.math.ceil(it), 240.0).toInt()
            }

            // Final review A.M2: 1088 lines are the coded size of 1080.
            private fun lines(d: Int): Int = if (d == 1088) 1080 else d

            private fun pixels(width: Int, height: Int, d: Declared?): Long {
                val (w, h) = when {
                    width > 0 && height > 0 -> width to height
                    (d?.width ?: 0) > 0 && (d?.height ?: 0) > 0 -> d!!.width!! to d.height!!
                    else -> 1920 to 1080
                }
                return minOf(lines(w), 16_384).toLong() * minOf(lines(h), 16_384)
            }
        }
    }

    /** One step of the random run, [from] → [to] on [input] at [atMs], and every promise it must keep; [specB] and [specA] price [from] and [to]. */
    private class StepCheck(
        private val from: GridStep, private val input: GridInput, private val atMs: Long, private val to: GridStep, val where: String,
        private val specB: Spec, private val specA: Spec
    ) {
        private val b = from.state
        private val a = to.state
        private val fx = to.effects
        private val page = GridPages.indices(a.page, a.tiles.size, a.perPage)
        private val requests = fx.filterIsInstance<Tile>().filter { it.effect is RequestPlayback }
        private val stops = fx.filterIsInstance<Tile>().filter { it.effect == StopWhep }.map { it.key }
        private val decided = input == Overloaded(b.window) && b.active
        private val budget = GridMachine.BUDGET_PIXELS_PER_SECOND

        private fun before(key: Long?) = b.tiles.firstOrNull { it.key == key }
        private fun after(key: Long?) = a.tiles.firstOrNull { it.key == key }
        private fun running(t: GridTile) = Spec.runs(t.machine?.phase)
        private fun connectsOrPlays(t: GridTile) = t.machine?.phase.let { it is PreviewPhase.Connecting || it is PreviewPhase.Playing }
        private fun playing(t: GridTile) = (t.status as? TileStatus.Live)?.phase is PreviewPhase.Playing

        // Who paused each running tile that the step paused: the fuse's victim is the one its rule names (spec 5.5; rulings M3, N2), a tap pauses
        // for itself, a missing decoder pauses its own tile; every other pause of a running tile is the budget's (spec 8.2), before the fill or in
        // the re-check of a restart
        private val pausedRunning = a.tiles.filter { it.status == TileStatus.Paused && before(it.key)?.let(::running) == true }
        private val fuseVictim: GridTile? = if (!decided) null else b.tiles.filter(::running).let { running ->
            val twoPlay = running.count(::playing) >= 2
            if (running.size < 2) null else running.filter { it.key != b.sound && playing(it) == twoPlay }.maxByOrNull { it.startedSeq }
        }
        private val budgetPaused: List<GridTile> = when (input) {
            is Tap -> emptyList()
            is NoDecoder -> pausedRunning.filter { it.key != input.key }
            else -> pausedRunning.filter { it.key != fuseVictim?.key }
        }
        private val restarted = requests.map { it.key }.filter { before(it)?.machine?.phase is PreviewPhase.Reconnecting }.toSet()

        fun all() {
            deterministic(); wellFormed(); limit(); tiles(); heldAndPaused(); turn(); sound(); releases(); starts(); pauses(); budget(); admission()
            window(); handOverAndEnd(); enlarged(); read()
        }

        /** What the step did, for the run's coverage floors. */
        fun counted(): List<String> = buildList {
            val started = a.tiles.filter { it.machine != null && before(it.key)?.machine == null }
            if (started.isNotEmpty()) add("start")
            if (requests.any { before(it.key)?.machine?.phase is PreviewPhase.Reconnecting }) add("reconnect")
            if (requests.any { before(it.key)?.machine?.phase is PreviewPhase.Stopped }) add("revive")
            if (a.tiles.any { it.waiting && before(it.key)?.waiting != true }) add("waiting")
            if (decided && pausedWhileRunning().any { before(it)?.let(::running) == true }) add("fuse pause")
            if (input is Tap && pausedWhileRunning().isNotEmpty()) add("tap pause")
            if (input is NoDecoder && after(input.key)?.status == TileStatus.Paused && before(input.key)?.machine != null) add("decoder pause")
            if (a.tiles.any { it.held != null && before(it.key)?.held == null }) add("held")
            if (a.tiles.any { it.held == null && before(it.key)?.held != null && (it.status == TileStatus.Paused || it.status is TileStatus.Failed) }) add("held back")
            if (fx.any { it is OpenSingle }) add("hand-over")
            if (a.enlarged != null && b.enlarged == null) add("enlarge")
            a.enlarged?.takeIf { it == b.enlarged }?.let { k ->
                if (before(k)?.let(::playing) == true && after(k)?.let(::playing) != true) add("enlarged stops playing")
            }
            if (a.ended != null) add("end")
            if (input is Read && input.entries.map { it.id }.distinct().size > GridMachine.MAX_TILES) add("cap")
            if (a.page >= 2) add("page 2+")
            if (a.sound != null && a.sound != b.sound) add("sound")
            if (ReleasePlayer in fx && b.window > 0) add("window reset")
            if (a.tiles.any { it.status == TileStatus.Paused && before(it.key)?.status == TileStatus.Queued } && a.tiles.count(::running) < (a.limit ?: a.perPage)) {
                add("paused in turn by the budget")
            }
            if (budgetPaused.isNotEmpty()) add("budget pause")
            if (budgetPaused.isNotEmpty() && !changesACost()) add("restart re-check pause")
            if (budgetPaused.isNotEmpty() && input is FrameDrawn) add("first frame pause")
            if ((budgetPaused.isNotEmpty() || (input is Tap && pausedRunning.isNotEmpty())) && ResetLoad !in fx) add("pause with no new window")
            if (input is Tap && pausedWhileRunning().size >= 2) add("tap pauses several")
            if (input is Rate && after(input.key)?.let(specA::cost) != before(input.key)?.let(specB::cost)) add("rate raised the cost")
            if (GridMachine.windowCost(a) > 0 && a.tiles.any(::running)) add("window shares the budget")
            if (started.any { input != Tap(it.key) } && specA.used(a) > budget) add("start over the budget")
            if (specA.used(a) > budget && a.tiles.count(::running) >= 2) add("over the budget, none qualifies")
        }

        private fun changesACost() = input is Read || input is GridInput.Playing || input is FrameDrawn || input is Rate || input is Single

        private fun deterministic() {
            from.on(input, atMs).let { again -> assertEquals(a, again.state, where); assertEquals(fx, again.effects, where) }
            assertNull(b.ended, where)
        }

        // Effects: none twice, tile effects of the named kinds only, and nothing at all for a key no tile has
        private fun wellFormed() {
            assertEquals(fx.distinct(), fx, where)
            assertTrue(fx.filterIsInstance<Tile>().all {
                it.effect is RequestPlayback || it.effect is StartWhep || it.effect == StopWhep || it.effect is PreviewEffect.Wait || it.effect is PreviewEffect.WatchConnection
            }, where)
            val key = when (input) {
                is Machine -> input.key
                is GridInput.Playing -> input.key
                is FrameDrawn -> input.key
                is StartTimedOut -> input.key
                is AudioReceived -> input.key
                is NoDecoder -> input.key
                is Tap -> input.key
                is SoundTap -> input.key
                is Rate -> input.key
                is GridInput.Window -> input.key
                else -> null
            }
            if (key != null && before(key) == null) { assertEquals(b, a, where); assertTrue(fx.isEmpty(), where) }
        }

        // The limit: never below 1, never raised, never exceeded
        private fun limit() {
            a.limit?.let { assertTrue(it >= 1, where) }
            b.limit?.let { assertTrue((a.limit ?: 0) in 1..it, where) }
            // Final review A.M1: a stream no decoder takes leaves the limit as it was.
            if (input is NoDecoder && !input.dropped) assertEquals(b.limit, a.limit, where)
            assertTrue(a.tiles.count(::running) <= (a.limit ?: a.perPage), where)
        }

        // Tiles: at most 16, keys unique, a machine exactly while live, only on the page of an active grid, never for the stream in the window
        private fun tiles() {
            assertTrue(a.tiles.size <= GridMachine.MAX_TILES, where)
            assertEquals(a.tiles.size, a.tiles.map { it.key }.toSet().size, where); assertTrue(a.tiles.all { it.key < a.nextKey }, where)
            a.tiles.forEachIndexed { i, t ->
                val m = t.machine
                if (m == null) {
                    assertFalse(t.status is TileStatus.Live, where); assertNull(t.poll, where); assertNull(t.check, where); assertFalse(t.audio, where)
                    assertFalse(t.waiting, where)
                } else {
                    assertEquals(TileStatus.Live(m.phase), t.status, where); assertTrue(a.active && i in page, where); assertNull(t.held, where)
                    t.poll?.let { assertEquals(m.pending, it.id, where); assertTrue(m.phase is PreviewPhase.Stopped, where) }
                    t.check?.let { assertEquals(m.check, it.id, where) }
                    if (t.waiting) {
                        assertTrue(m.phase is PreviewPhase.Reconnecting || m.phase is PreviewPhase.Stopped, where)
                        assertTrue((a.starting != null && a.starting != t.key) || a.awaitingRead, where)
                    }
                }
                if (a.single.inWindow && a.single.streamId == t.entry.id) assertNull(m, where)
            }
            if (a.active && !a.awaitingRead && a.starting == null) {
                assertTrue(page.none { a.tiles[it].status == TileStatus.Queued || a.tiles[it].waiting }, where)
            }
            // Final review A.M5: a grid that became active starts nothing before the read that follows; that read clears the wait.
            if (!b.active && a.active) assertTrue(a.awaitingRead || (input is Read || input is ReadFailed), where)
            if (input is Read || input is ReadFailed) assertFalse(a.awaitingRead, where)
            a.starting?.let { k -> assertNotNull(after(k)?.machine, where) }
        }

        // Held and paused (rulings I2, M5, and (3) of task 5b): a held tile shows why its stream cannot play; paused and failed tiles start
        // again only on a tap; a paused tile is queued again only when it leaves the screen (its page left or resized away, the grid no longer
        // active), so it takes a turn only on its page shown anew
        private fun heldAndPaused() {
            a.tiles.forEach { t ->
                t.held?.let { held ->
                    assertTrue(t.status is TileStatus.Offline || t.status == TileStatus.NoAccess || t.status == TileStatus.InWindow, where)
                    assertTrue(held == TileStatus.Paused || held is TileStatus.Failed, where)
                    if (t.status != TileStatus.InWindow) {
                        if (held == TileStatus.Paused) assertFalse(t.entry.accessible && t.entry.online, where) else assertFalse(t.entry.accessible, where)
                    }
                }
                if (t.status == TileStatus.Paused) {
                    assertTrue(t.entry.accessible, where)
                    if ((input is Read && before(t.key)?.let(::running) != true) || t.startedSeq == 0L) assertTrue(t.entry.online, where)
                }
            }
            b.tiles.forEach { o ->
                val t = after(o.key) ?: return@forEach
                if (o.status == TileStatus.Paused || o.held == TileStatus.Paused) {
                    if (t.status is TileStatus.Live) assertEquals(Tap(o.key), input, where)
                    if (t.status == TileStatus.Queued) {
                        assertTrue((b.active && !a.active) || ((input is Page || input is PerPage) && a.tiles.indexOf(t) !in page), where)
                    }
                }
                if (o.status is TileStatus.Failed || o.held is TileStatus.Failed) {
                    if (t.status is TileStatus.Live) assertEquals(Tap(o.key), input, where)
                    assertNotEquals(TileStatus.Queued, t.status, where)
                }
                // A grid the single preview's full screen covers lets go like any covered grid (final review A.M3)
                val letGo = b.active && !a.active
                if ((input is Read || input is Single) && !letGo && o.held != null && t.held == null && t.status != TileStatus.InWindow) {
                    assertEquals(o.held, t.status, where)
                    if (t.status == TileStatus.Paused) assertTrue(Thumbnail(t.key) in fx, where)
                }
                if ((o.status == TileStatus.Paused || o.status is TileStatus.Failed) && t.status == TileStatus.InWindow) assertEquals(o.status, t.held, where)
            }
        }

        // The turn (rulings M2, N1): one playback request per step with its own timer and turn; a request only when the turn is free or a tap's;
        // a turn ends only by its first frame, its timer, its tile's close, reconnect or stop, a page change or the grid letting go
        private fun turn() {
            val timers = fx.filterIsInstance<StartTimer>()
            assertTrue(requests.size <= 1, where); assertEquals(requests.size, timers.size, where)
            val request = requests.singleOrNull()
            if (request == null) assertEquals(b.seq, a.seq, where) else {
                assertEquals(StartTimer(request.key, b.seq + 1, GridMachine.START_TIMEOUT_MS), timers.single(), where)
                assertEquals(b.seq + 1, a.seq, where); assertEquals(request.key, a.starting, where)
                assertEquals(RequestPlayback(after(request.key)?.machine?.pending ?: PreviewMachine.NONE), request.effect, where)
                assertTrue(turnEnded() || input == Tap(request.key), where)
            }
            if (b.starting != null && a.starting != b.starting && request == null) assertTrue(turnEnded(), where)
            a.starting?.let { k -> assertFalse(after(k)?.machine?.phase.let { it is PreviewPhase.Reconnecting || it is PreviewPhase.Stopped }, where) }
            a.tiles.filter { it.waiting && before(it.key)?.waiting != true }.forEach { t ->
                assertTrue(a.starting != null && a.starting != t.key, where)
            }
        }

        private fun turnEnded(): Boolean {
            val holder = b.starting ?: return true
            val attempt = before(holder)?.machine?.attempt
            return (input is FrameDrawn && input.key == holder && input.attempt != PreviewMachine.NONE && input.attempt == attempt) ||
                (input is StartTimedOut && input.key == holder && input.seq == b.seq) || input is Page ||
                after(holder)?.machine?.phase.let { it == null || it is PreviewPhase.Reconnecting || it is PreviewPhase.Stopped } ||
                (b.active && !a.active)
        }

        // Sound: on one tile with a machine; every change told once
        private fun sound() {
            a.sound?.let { k -> assertNotNull(after(k)?.machine, where) }
            assertEquals(if (a.sound != b.sound) listOf(Sound(a.sound)) else emptyList(), fx.filterIsInstance<Sound>(), where)
        }

        // Releases: one StopWhep for every machine that goes, none for a tile without one; the player released exactly when the grid lets go
        private fun releases() {
            stops.forEach { k -> assertNotNull(before(k)?.machine, where) }
            b.tiles.filter { it.machine != null }.forEach { t -> if (after(t.key)?.machine == null) assertEquals(1, stops.count { it == t.key }, where) }
            assertEquals(if ((b.active && !a.active) || a.ended != null) 1 else 0, fx.count { it == ReleasePlayer }, where)
        }

        // Starts: at most one new machine; a first start only for a stream the view shows live; a paused tile only on a tap; a restart keeps
        // the tile's start order
        private fun starts() {
            val started = a.tiles.filter { t -> t.machine != null && before(t.key)?.machine == null }
            assertTrue(started.size <= 1, where)
            started.forEach { t ->
                val old = before(t.key)
                assertEquals(a.seq, t.startedSeq, where)
                if (old == null || old.startedSeq == 0L) assertTrue(t.entry.online && t.entry.accessible, where)
                if (input == Tap(t.key)) assertTrue(old?.status == TileStatus.Paused || old?.status is TileStatus.Failed, where)
                else { assertNotEquals(TileStatus.Paused, old?.status, where); assertNull(old?.held, where) }
            }
            requests.filter { before(it.key)?.machine != null }.forEach { r ->
                val old = before(r.key)!!
                assertTrue(old.machine!!.phase is PreviewPhase.Reconnecting || old.machine.phase is PreviewPhase.Stopped, where)
                assertEquals(old.startedSeq, after(r.key)?.startedSeq, where)
                if (old.machine.phase is PreviewPhase.Stopped) assertTrue(after(r.key)!!.entry.let { it.online && it.accessible }, where)
            }
        }

        // Pauses: a thumbnail for each tile that becomes paused, and only for it; the fuse and the tap pause the tile their rules name
        // (ruling M3; spec 5.5 and ruling M4), and the fill may then pause a waiting revival at the lowered limit, or running tiles in a
        // restart's re-check of the budget
        private fun pauses() {
            val newlyPaused = a.tiles.filter { it.status == TileStatus.Paused && before(it.key)?.status != TileStatus.Paused }.map { it.key }
            assertEquals(newlyPaused.toSet(), fx.filterIsInstance<Thumbnail>().map { it.key }.toSet(), where)
            if (decided) fusePausedTheTileTheSpecNames()
            if (input is Tap) tapPausedTheTileTheSpecNames(input.key)
        }

        private fun pausedWhileRunning() = a.tiles.filter { it.status == TileStatus.Paused && before(it.key)?.machine != null }.map { it.key }

        // The fuse (spec 5.5; rulings M3, N2): with two or more running tiles, the most recently started one without sound that played while two
        // or more played, and did not play otherwise (the only playing tile stays); with no such tile, none. Beside it, the fill may pause
        // waiting revivals at the lowered limit, and [budget] judges the running tiles a restart's re-check pauses.
        private fun fusePausedTheTileTheSpecNames() {
            fuseVictim?.let { assertEquals(TileStatus.Paused, after(it.key)?.status, where) }
            (pausedWhileRunning() - setOfNotNull(fuseVictim?.key)).forEach { k ->
                val old = before(k)!!
                assertTrue(running(old) || (old.waiting && old.machine?.phase is PreviewPhase.Stopped), where)
            }
        }

        // A tap on a paused or failed tile of the page (spec 5.5, 8.2; ruling M4), as conditions on the tiles it paused: while the page is at
        // its limit or the tapped tile does not fit the budget, the earliest started other running tiles without sound go, the sound tile only
        // after all of them; no more than needed: with one fewer the tapped tile would still not fit, or the page would still be at its limit.
        private fun tapPausedTheTileTheSpecNames(key: Long) {
            val tile = before(key)
            val onPage = b.tiles.indexOf(tile) in GridPages.indices(b.page, b.tiles.size, b.perPage)
            val taps = tile != null && (tile.status == TileStatus.Paused || tile.status is TileStatus.Failed) && b.active && onPage &&
                b.enlarged == null
            val paused = pausedWhileRunning().map { before(it)!! }
            if (!taps) return assertEquals(emptyList(), paused, where)
            val running = b.tiles.filter(::running)
            val others = running.filter { it.key != key }
            val silent = others.filter { it.key != b.sound }
            fun stillBlocked(gone: List<GridTile>): Boolean {
                val left = running.size - gone.size
                val fits = left == 0 || specB.used(b) - gone.sumOf(specB::cost) + specB.cost(tile!!) <= budget
                return left >= (b.limit ?: b.perPage) || !fits
            }
            assertTrue(paused.all { it in others }, where)
            val pausedSilent = paused.filter { it in silent }
            assertTrue(silent.filter { it !in paused }.none { s -> pausedSilent.any { it.startedSeq > s.startedSeq } }, where)
            if (paused.any { it.key == b.sound }) assertTrue(silent.all { it in paused }, where)
            assertFalse(stillBlocked(paused), where)
            if (paused.isNotEmpty()) {
                val lastGone = paused.firstOrNull { it.key == b.sound } ?: pausedSilent.maxBy { it.startedSeq }
                assertTrue(stillBlocked(paused - lastGone), where)
            }
        }

        // The budget (spec 8.2; ruling (1) of task 5b): the machine's sums are the spec's; within the budget unless at most one tile connects or
        // plays; a measured rate never goes down. Every budget pause, before the fill or in a restart's re-check, keeps to the growth rule: never
        // the sound tile; never the last running tile; never the last tile that connects or plays (a restarting tile counts as connecting); the
        // most recently started first, so a tile that stayed though it started later was the last one that connected or played; with a single
        // pass, no more than needed.
        private fun budget() {
            assertEquals(specA.used(a), GridMachine.used(a), where); assertEquals(specA.windowCost(a), GridMachine.windowCost(a), where)
            a.tiles.forEach { t -> assertEquals(specA.cost(t), GridMachine.cost(t), where) }
            assertTrue(specA.used(a) <= budget || a.tiles.count(::connectsOrPlays) <= 1, where)
            b.tiles.forEach { o -> after(o.key)?.let { assertTrue(it.measuredFps >= o.measuredFps, where) } }
            if (budgetPaused.isEmpty()) return
            assertTrue(budgetPaused.none { it.key == b.sound }, where); assertTrue(a.tiles.any(::running), where)
            val stayed = a.tiles.filter { running(it) && before(it.key)?.let(::running) == true }
            val stayedConnecting = stayed.filter(::connectsOrPlays)
            val connected = budgetPaused.filter { g -> before(g.key)?.let(::connectsOrPlays) == true && !(input is Machine && input.key == g.key) }
            if (connected.isNotEmpty()) assertTrue(stayedConnecting.isNotEmpty(), where)
            stayed.filter { s -> s.key != b.sound && budgetPaused.any { it.startedSeq < s.startedSeq } }.forEach { s ->
                assertTrue(s in stayedConnecting && stayedConnecting.none { it.key != s.key && it.key !in restarted }, where)
            }
            if (restarted.isEmpty() && budgetPaused.none { before(it.key)?.waiting == true }) {
                assertTrue(specA.used(a) + specA.cost(budgetPaused.minBy { it.startedSeq }) > budget, where)
            }
        }

        // Admission (spec 8.2; review 5b, M5), judged against the tiles that may have run at each turn the step served: only tiles that ran
        // before the step, and surely those that still run after it. A tile paused before it ever ran had no place or did not fit; a tile
        // started or revived in line had a place, and fitted or no tile connected or played.
        private fun admission() {
            val bound = a.limit ?: a.perPage
            val mayHaveRun = b.tiles.filter(::running).mapNotNull { after(it.key) }
            val surelyRan = mayHaveRun.filter(::running)
            val mayConnect = mayHaveRun.count { connectsOrPlays(it) || before(it.key)?.let(::connectsOrPlays) == true }
            val surelyConnected = surelyRan.count { connectsOrPlays(it) && before(it.key)?.let(::connectsOrPlays) == true && it.key !in restarted }
            a.tiles.filter { t ->
                val old = before(t.key)
                t.status == TileStatus.Paused && old?.status != TileStatus.Paused && old?.held == null && old?.let(::running) != true && input !is Tap
            }.forEach { t ->
                val noFit = mayConnect > 0 && specA.used(mayHaveRun, a) + specA.cost(t) > budget
                assertTrue(mayHaveRun.size >= bound || noFit, "paused at its turn though it fitted: ${t.key}: $where")
            }
            a.tiles.filter { t -> running(t) && before(t.key)?.let(::running) != true && input != Tap(t.key) }.forEach { t ->
                val fits = surelyConnected == 0 || specA.used(surelyRan, a) + specA.cost(t) <= budget
                assertTrue(surelyRan.size < bound && fits, "started though it did not fit: ${t.key}: $where")
            }
        }

        // The fuse's windows (ruling I1 of task 5, ruling (4) of task 5b, spec 8.5): a new window, once per step, after a decision in the
        // current window of an active grid, or after a playing tile is paused for the budget or by a tap on an active grid; a released player's
        // successor counts from 0. The tile of a Machine or Playing input may have changed its phase before its pause, so either count holds.
        private fun window() {
            val inputKey = (input as? Machine)?.key ?: (input as? GridInput.Playing)?.key
            val paused = budgetPaused + if (input is Tap) pausedRunning else emptyList()
            val low = decided || (a.active && paused.any { it.key != inputKey && before(it.key)?.let(::playing) == true })
            val high = low || (a.active && paused.any { it.key == inputKey })
            val count = fx.count { it == ResetLoad }
            assertTrue(count == (if (low) 1 else 0) || (high && count == 1), where)
            assertEquals(if (ReleasePlayer in fx) 0L else b.window + count, a.window, where)
        }

        // "Window" (spec 10.4): on the enlarged tile of an active grid whose stream can play; Back with no tile enlarged closes the grid
        private fun handOverAndEnd() {
            val opens = fx.filterIsInstance<OpenSingle>()
            val canPlay = before((input as? GridInput.Window)?.key)?.status
                .let { it is TileStatus.Live || it == TileStatus.Queued || it == TileStatus.Paused }
            val handed = input is GridInput.Window && input.key == b.enlarged && b.active && canPlay
            assertEquals(if (handed) 1 else 0, opens.size, where)
            if (handed) { assertEquals(opens.single(), fx.last(), where); assertTrue(a.handedOver, where) }
            if (input == Gone || input == GridInput.Close || (input == GridInput.Back && b.enlarged == null)) {
                assertEquals(End(if (input == Gone) GridEnd.VIEW_GONE else GridEnd.CLOSED), fx.last(), where); assertNotNull(a.ended, where)
            } else {
                assertNull(a.ended, where); assertTrue(fx.none { it is End }, where)
            }
        }

        // Spec 10.4: a tile is enlarged only by a tap on it while it plays (always on the page of an active grid), with no tile enlarged, and
        // that tap does nothing else; it stays enlarged whatever it shows since, and goes with a tap on it, Back, Shrink, a cover, its leaving
        // the page shown, or its stream in the window while the app is away (review M1). While one is enlarged, a tap on another tile and a
        // page change do nothing.
        private fun enlarged() {
            a.enlarged?.let { k -> assertTrue(a.tiles.indexOfFirst { it.key == k } in page, where) }
            a.enlarged?.let { k -> assertFalse(!a.foreground && after(k)?.status == TileStatus.InWindow, where) }
            if (b.enlarged != null && (input is Page || (input is Tap && input.key != b.enlarged))) {
                assertEquals(b, a, where); assertTrue(fx.isEmpty(), where)
            }
            if (a.enlarged == b.enlarged) return
            val k = b.enlarged
            if (k == null) {
                assertEquals(Tap(a.enlarged!!), input, where); assertTrue(before(a.enlarged)?.let(::playing) == true, where)
                assertEquals(b.copy(enlarged = a.enlarged), a, where); assertTrue(fx.isEmpty(), where)
            } else {
                assertNull(a.enlarged, where)
                val left = a.tiles.indexOfFirst { it.key == k } !in page
                val handedAway = !a.foreground && after(k)?.status == TileStatus.InWindow
                val asked = input == Tap(k) || input == GridInput.Back || input == GridInput.Shrink || input == Covered(true)
                assertTrue(asked || left || handedAway, where)
            }
        }

        // A read: the view's first 16 streams in order, the same keys, playing tiles that stay on the page keep playing (unless the budget
        // pauses them, spec 8.2)
        private fun read() {
            if (input !is Read) return
            assertEquals(input.entries.map { it.id }.distinct().take(GridMachine.MAX_TILES), a.tiles.map { it.entry.id }, where)
            b.tiles.forEach { o -> after(o.key)?.let { assertEquals(o.entry.id, it.entry.id, where) } }
            b.tiles.forEach { o -> a.tiles.firstOrNull { it.entry.id == o.entry.id }?.let { assertEquals(o.key, it.key, where) } }
            b.tiles.filter { it.machine?.phase is PreviewPhase.Playing }.forEach { o ->
                val i = a.tiles.indexOfFirst { it.key == o.key }
                if (i in page && a.tiles[i].entry.accessible && a.tiles[i].status != TileStatus.Paused) assertTrue(a.tiles[i].machine?.phase is PreviewPhase.Playing, where)
            }
        }
    }

    private companion object {
        const val MACHINE_SOURCE = "src/main/java/info/dvkr/screenstream/viewer/grid/GridMachine.kt"
        // About a third of what the seed gives: a change that starves one path of the run fails here
        val RANDOM_RUN_FLOORS = mapOf(
            "start" to 1_000, "reconnect" to 120, "revive" to 4, "waiting" to 10, "served before others" to 300, "waited over one turn" to 700,
            "fuse pause" to 45, "tap pause" to 100, "tap pauses several" to 9, "decoder pause" to 25, "budget pause" to 18,
            "paused in turn by the budget" to 140, "rate raised the cost" to 8, "window shares the budget" to 2_800, "held" to 160, "held back" to 50,
            "hand-over" to 12, "enlarge" to 27, "enlarged stops playing" to 13, "end" to 70, "old grid ignored" to 70, "cap" to 1_700,
            "page 2+" to 5_700, "sound" to 4, "window reset" to 120,
            "first frame pause" to 7, "pause with no new window" to 120, "start over the budget" to 50, "over the budget, none qualifies" to 3,
            "restart re-check pause" to 1
        )
    }
}
