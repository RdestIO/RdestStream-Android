package info.dvkr.screenstream.viewer.grid

import info.dvkr.screenstream.viewer.PreviewEffect.RequestPlayback
import info.dvkr.screenstream.viewer.PreviewEffect.StartWhep
import info.dvkr.screenstream.viewer.PreviewEffect.StopWhep
import info.dvkr.screenstream.viewer.PreviewInput.CannotDecode
import info.dvkr.screenstream.viewer.PreviewInput.Lost
import info.dvkr.screenstream.viewer.PreviewInput.PlaybackIssued
import info.dvkr.screenstream.viewer.PreviewInput.TimerFired
import info.dvkr.screenstream.viewer.PreviewInput.WhepRejected
import info.dvkr.screenstream.viewer.PreviewPhase
import info.dvkr.screenstream.viewer.ViewerApiError
import info.dvkr.screenstream.viewer.grid.GridEffect.ResetLoad
import info.dvkr.screenstream.viewer.grid.GridEffect.Sound
import info.dvkr.screenstream.viewer.grid.GridEffect.StartTimer
import info.dvkr.screenstream.viewer.grid.GridEffect.Thumbnail
import info.dvkr.screenstream.viewer.grid.GridEffect.Tile
import info.dvkr.screenstream.viewer.grid.GridInput.Foreground
import info.dvkr.screenstream.viewer.grid.GridInput.FrameDrawn
import info.dvkr.screenstream.viewer.grid.GridInput.Machine
import info.dvkr.screenstream.viewer.grid.GridInput.Overloaded
import info.dvkr.screenstream.viewer.grid.GridInput.PerPage
import info.dvkr.screenstream.viewer.grid.GridInput.Rate
import info.dvkr.screenstream.viewer.grid.GridInput.Read
import info.dvkr.screenstream.viewer.grid.GridInput.ReadFailed
import info.dvkr.screenstream.viewer.grid.GridInput.Single
import info.dvkr.screenstream.viewer.grid.GridInput.StartTimedOut
import info.dvkr.screenstream.viewer.grid.GridInput.Tap
import info.dvkr.screenstream.viewer.views.ViewStreamEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The decode budget (spec 8.2, 8.3, 8.5), and R2-M1. */
class GridMachineBudgetTest {

    private val p1080p30 = GridMachine.DEFAULT_WIDTH.toLong() * GridMachine.DEFAULT_HEIGHT * 30

    private fun GridStep.playingAll(vararg ids: String): GridStep = ids.fold(this) { s, id -> s.playing(id) }
    private fun GridStep.paused(): List<Long> = state.tiles.filter { it.status == TileStatus.Paused }.map { it.key }
    private fun GridStep.started(): List<Long> = state.tiles.filter { it.machine != null }.map { it.key }

    @Test fun theBudgetIsFourFullHdStreamsAtThirtyFrames() = assertEquals(4 * p1080p30, GridMachine.BUDGET_PIXELS_PER_SECOND)

    @Test fun theDeclaredCostComesFromTheViewAndTheMeasuredOneWins() {
        assertEquals(p1080p30, GridMachine.cost(tile(entry("1"))))
        assertEquals(1280L * 720 * 60, GridMachine.cost(tile(entry("1", 1280, 720, 59.94))))
        assertEquals(1920L * 1080 * 60, GridMachine.cost(tile(entry("1", 1280, 720, 30.0), videoWidth = 1920, videoHeight = 1080, measuredFps = 60)))
        assertEquals(p1080p30, GridMachine.cost(tile(entry("1"), measuredFps = 35)))
        assertEquals(756L * 378 * 30, GridMachine.cost(tile(entry("1", 756, 378, null))))
    }

    // Each row: what the view declares, the first frame's size, the highest measured rate → the cost
    @Test fun everyPartOfTheCostHasItsSource() {
        val rows: List<Pair<GridTile, Long>> = listOf(
            tile(entry("1", 1920, 1080, null), measuredFps = 36) to 1920L * 1080 * 36,
            tile(entry("1", 1920, 1080, 60.0), measuredFps = 70) to 1920L * 1080 * 60,
            tile(entry("1", 1920, 1080, 60.0), measuredFps = 72) to 1920L * 1080 * 72,
            tile(entry("1", 1920, null, 30.0)) to p1080p30,
            tile(entry("1", 0, 0, 0.0)) to p1080p30,
            tile(entry("1", 1280, 720, 30.0), videoWidth = 3840, videoHeight = 0) to 1280L * 720 * 30,
            tile(entry("1", 1280, 720, 30.0), videoWidth = 640, videoHeight = 360) to 640L * 360 * 30,
            tile(entry("1", 1280, 720, 14.2)) to 1280L * 720 * 15
        )
        rows.forEachIndexed { i, (t, cost) -> assertEquals(cost, GridMachine.cost(t), "row $i") }
    }

    // Final review A.M2: a declared rate within 1 % of a whole number counts as that number, others round up; a frame of 1088 lines (a
    // decoder that reports the coded size of 1080) counts as 1080, either way round.
    @Test fun aRateWithinOnePercentOfAWholeNumberAndA1088LineFrameCountAsTheStreamIs() {
        val rows: List<Pair<GridTile, Long>> = listOf(
            tile(entry("1", 1920, 1080, 30.02)) to p1080p30,
            tile(entry("1", 1920, 1080, 29.97)) to p1080p30,
            tile(entry("1", 1920, 1080, 30.25)) to p1080p30,
            tile(entry("1", 1920, 1080, 30.35)) to 1920L * 1080 * 31,
            tile(entry("1", 1920, 1080, 59.94)) to 1920L * 1080 * 60,
            tile(entry("1", 1920, 1080, 60.7)) to 1920L * 1080 * 61,
            tile(entry("1", 1920, 1080, 23.976)) to 1920L * 1080 * 24,
            tile(entry("1", 1920, 1080, 0.4)) to 1920L * 1080,
            tile(entry("1", 1920, 1080, 30.0), videoWidth = 1920, videoHeight = 1088) to p1080p30,
            tile(entry("1", 1920, 1088, 30.0)) to p1080p30,
            tile(entry("1", 1088, 1920, 30.0)) to p1080p30,
            tile(entry("1", 1920, 1080, 30.0), videoWidth = 1920, videoHeight = 1096) to 1920L * 1096 * 30
        )
        rows.forEachIndexed { i, (t, cost) -> assertEquals(cost, GridMachine.cost(t), "row $i") }
    }

    // Final review A.M2: a phone page of four 1080p30 streams plays all four, with the server's 30.02 fps and with 1920 × 1088 frames.
    @Test fun fourFullHdStreamsFillAPhonePageAt30Point02FpsAndWith1088LineFrames() {
        val ids = listOf("1", "2", "3", "4")
        val declared = ids.fold(opened(*fullHd("1", "2", "3", "4", fps = 30.02))) { s, id -> s.firstFrame(id) }
        ids.forEach { assertTrue(declared.status(it) is TileStatus.Live, "30.02 fps, tile $it") }
        val coded = ids.fold(opened(*live("1", "2", "3", "4"))) { s, id ->
            s.feed(id) { PlaybackIssued(it.pending) }.let { it.on(FrameDrawn(it.key(id), it.machine(id).attempt, 1920, 1088)) }
        }
        ids.forEach { assertTrue(coded.status(it) is TileStatus.Live, "1088 lines, tile $it") }
        assertEquals(GridMachine.BUDGET_PIXELS_PER_SECOND, GridMachine.used(coded.state))
    }

    @Test fun theWindowCostsWhatItsStreamDoes() {
        val view = opened(entry("1", 1280, 720, 60.0), entry("2"))
        fun windowCost(preview: SinglePreview) = GridMachine.windowCost(view.on(Single(preview)).state)
        assertEquals(0L, GridMachine.windowCost(view.state))
        assertEquals(0L, windowCost(SinglePreview("1", false, 1920, 1080)))
        assertEquals(0L, windowCost(SinglePreview(null, true, 1920, 1080)))
        assertEquals(1920L * 1080 * 60, windowCost(SinglePreview("1", true, 1920, 1080)))
        assertEquals(1280L * 720 * 60, windowCost(SinglePreview("1", true)))
        assertEquals(p1080p30, windowCost(SinglePreview("2", true)))
        assertEquals(3840L * 2160 * 30, windowCost(SinglePreview("x", true, 3840, 2160)))
        assertEquals(GridMachine.cost(view.tile("1")) + windowCost(SinglePreview("x", true)), GridMachine.used(view.on(Single(SinglePreview("x", true))).state))
    }

    @Test fun fourTilesOfUnknownCostFillAPhonePage() {
        val s = opened(*live("1", "2", "3", "4")).playingAll("1", "2", "3", "4")
        assertEquals(listOf("1", "2", "3", "4").map { s.key(it) }, s.started()); assertEquals(emptyList(), s.paused())
        assertEquals(GridMachine.BUDGET_PIXELS_PER_SECOND, GridMachine.used(s.state))
    }

    @Test fun aThreeByThreePageFillsOnlyUpToTheBudget() {
        val ids = (1..9).map { "$it" }
        val four = opened(*fullHd(*ids.toTypedArray()), perPage = 9).playingAll("1", "2", "3")
        val last = four.firstFrame("4")
        val rest = (5..9).map { four.key("$it") }
        assertEquals(rest.map { Thumbnail(it) }, last.effects); assertEquals(rest, last.paused()); assertEquals(emptyList(), last.requested())
        assertEquals((1..4).map { four.key("$it") }, last.started())
    }

    @Test fun smallStreamsFillAWholeTabletPage() {
        val ids = (1..9).map { "$it" }
        val s = opened(*small(*ids.toTypedArray()), perPage = 9).playingAll(*ids.toTypedArray())
        assertEquals(ids.map { s.key(it) }, s.started()); assertEquals(emptyList(), s.paused())
    }

    @Test fun aSixtyFrameStreamCountsDouble() {
        val s = opened(*fullHd("1", "2", "3", fps = 60.0)).playingAll("1", "2")
        assertEquals(listOf(s.key("1"), s.key("2")), s.started()); assertEquals(listOf(s.key("3")), s.paused())
    }

    @Test fun aTileThatDoesNotFitIsPausedAndTheNextOneThatFitsStarts() {
        val three = opened(*fullHd("1", "2", "3"), entry("4", 3840, 2160, 30.0), *fullHd("5"), perPage = 9).playingAll("1", "2")
        val next = three.firstFrame("3")
        val (k4, k5) = three.key("4") to three.key("5")
        assertEquals(listOf(Thumbnail(k4), Tile(k5, RequestPlayback(next.machine("5").pending)), StartTimer(k5, 4, 3_000)), next.effects)
        assertEquals(TileStatus.Paused, next.status("4"))
        next.playing("5").let { assertEquals(TileStatus.Paused, it.status("4")); assertEquals(GridMachine.BUDGET_PIXELS_PER_SECOND, GridMachine.used(it.state)) }
    }

    @Test fun theFirstTileStartsWhateverItCosts() {
        val s = opened(entry("1", 3840, 2160, 60.0))
        assertEquals(listOf(s.key("1")), s.requested())
        assertTrue(GridMachine.cost(s.tile("1")) > GridMachine.BUDGET_PIXELS_PER_SECOND)
    }

    @Test fun aTapWhenTheBudgetIsFullPausesTheEarliestStartedTilesUntilItFits() {
        val s = opened(*fullHd("1", "2", "3", "4"), entry("5", 1920, 1080, 60.0), perPage = 9).playingAll("1", "2", "3", "4").heard("2")
        val (k1, k3, k5) = listOf("1", "3", "5").map { s.key(it) }
        assertEquals(TileStatus.Paused, s.status("5")); assertNull(s.state.limit)
        val t = s.on(Tap(k5))
        assertEquals(
            listOf(Tile(k1, StopWhep), Thumbnail(k1), Tile(k3, StopWhep), Thumbnail(k3), Tile(k5, RequestPlayback(t.machine("5").pending)), StartTimer(k5, 5, 3_000), ResetLoad),
            t.effects
        )
        assertEquals(listOf(k1, k3), t.paused()); assertEquals(s.key("2"), t.state.sound); assertNull(t.state.limit)
    }

    @Test fun aTapThatCannotFitWithoutTheSoundTilePausesItToo() {
        val s = opened(*fullHd("1", "2"), entry("3", 3840, 2160, 30.0)).playingAll("1", "2").heard("1")
        val (k1, k2, k3) = listOf("1", "2", "3").map { s.key(it) }
        assertEquals(TileStatus.Paused, s.status("3"))
        val t = s.on(Tap(k3))
        assertEquals(
            listOf(
                Tile(k2, StopWhep), Thumbnail(k2), Tile(k1, StopWhep), Sound(null), Thumbnail(k1), Tile(k3, RequestPlayback(t.machine("3").pending)),
                StartTimer(k3, 3, 3_000), ResetLoad
            ),
            t.effects
        )
        assertNull(t.state.sound)
    }

    @Test fun aPictureThatGrowsPausesTheMostRecentTileUntilTheSumFits() {
        val s = opened(*fullHd("1", "2", "3", "4")).playingAll("1", "2", "3", "4")
        val (k1, k2, k3, k4) = listOf("1", "2", "3", "4").map { s.key(it) }
        val grown = s.on(GridInput.Playing(k1, s.machine("1").attempt, 3840, 2160))
        assertEquals(listOf(Tile(k4, StopWhep), Thumbnail(k4), Tile(k3, StopWhep), Thumbnail(k3), Tile(k2, StopWhep), Thumbnail(k2), ResetLoad), grown.effects)
        assertEquals(playingPhase, grown.status("1"))
        val heard = s.heard("4")
        val grownHeard = heard.on(GridInput.Playing(k1, heard.machine("1").attempt, 3840, 2160))
        assertEquals(listOf(k3, k2, k1), grownHeard.effects.filterIsInstance<Thumbnail>().map { it.key })
        assertEquals(playingPhase, grownHeard.status("4")); assertEquals(k4, grownHeard.state.sound)
    }

    @Test fun aRateAboveTheDeclaredOnePausesTheMostRecentTileUntilTheSumFits() {
        val s = opened(*live("1", "2", "3", "4")).playingAll("1", "2", "3", "4")
        val (k1, k4) = s.key("1") to s.key("4")
        val a1 = s.machine("1").attempt
        s.unchanged(Rate(k1, a1 + 7, 60))
        val faster = s.on(Rate(k1, a1, 60))
        assertEquals(listOf(Tile(k4, StopWhep), Thumbnail(k4), ResetLoad), faster.effects); assertEquals(60, faster.tile("1").measuredFps)
        assertEquals(GridMachine.BUDGET_PIXELS_PER_SECOND, GridMachine.used(faster.state))
    }

    @Test fun fourFullHdTilesWithRatesAroundThirtyKeepPlaying() {
        val s = opened(*live("1", "2", "3", "4")).playingAll("1", "2", "3", "4")
        val rated = listOf("1" to 29, "2" to 31, "3" to 33, "4" to 35).fold(s) { r, (id, fps) ->
            r.on(Rate(r.key(id), r.machine(id).attempt, fps)).also { assertTrue(it.effects.isEmpty(), id) }
        }
        assertEquals(emptyList(), rated.paused()); assertEquals(GridMachine.BUDGET_PIXELS_PER_SECOND, GridMachine.used(rated.state))
    }

    @Test fun aBudgetPauseStartsANewFuseWindow() {
        val s = opened(*live("1", "2", "3", "4")).playingAll("1", "2", "3", "4")
        val faster = s.on(Rate(s.key("1"), s.machine("1").attempt, 60))
        assertEquals(1, faster.effects.count { it == ResetLoad }); assertEquals(s.state.window + 1, faster.state.window)
        faster.unchanged(Overloaded(s.state.window))
        val tapped = faster.on(Tap(faster.key("4")))
        assertEquals(1, tapped.effects.count { it == ResetLoad }); assertEquals(faster.state.window + 1, tapped.state.window)
        val queued = opened(*fullHd("1", "2", "3"), entry("4", 3840, 2160, 30.0), perPage = 9).playingAll("1", "2")
        val pausedInTurn = queued.firstFrame("3")
        assertEquals(listOf(Thumbnail(queued.key("4"))), pausedInTurn.effects); assertEquals(queued.state.window, pausedInTurn.state.window)
    }

    @Test fun aLowerRateNeverLowersTheCost() {
        val s = opened(entry("1")).playing("1")
        val k1 = s.key("1")
        val rated = s.on(Rate(k1, s.machine("1").attempt, 60)).let { it.on(Rate(k1, it.machine("1").attempt, 30)) }
        assertEquals(60, rated.tile("1").measuredFps); assertEquals(1920L * 1080 * 60, GridMachine.cost(rated.tile("1")))
        val restarted = rated.feed("1") { Lost(it.attempt) }.feed("1") { TimerFired(it.pending) }
        assertEquals(PreviewPhase.Connecting(1), restarted.machine("1").phase); assertEquals(60, restarted.tile("1").measuredFps)
    }

    @Test fun theOnlyRunningTileIsNeverPausedForTheBudget() {
        val s = opened(entry("1")).playing("1")
        val huge = s.on(GridInput.Playing(s.key("1"), s.machine("1").attempt, 7680, 4320))
        assertTrue(huge.effects.isEmpty()); assertEquals(playingPhase, huge.status("1"))
        assertTrue(GridMachine.used(huge.state) > GridMachine.BUDGET_PIXELS_PER_SECOND)
    }

    @Test fun theWindowPreviewTakesItsShare() {
        val front = step(step(GridMachine.open("v1", "Akcja Odra", 4, after = null), Foreground(true)).state, Single(SinglePreview("x", true, 1920, 1080)))
        val s = front.on(Read(0, "Akcja Odra", fullHd("1", "2", "3", "4").toList())).playingAll("1", "2", "3")
        assertEquals(listOf("1", "2", "3").map { s.key(it) }, s.started()); assertEquals(listOf(s.key("4")), s.paused())
        val closed = s.on(Single(SinglePreview(null, false)))
        assertEquals(TileStatus.Paused, closed.status("4")); assertEquals(emptyList(), closed.requested())
    }

    @Test fun aWindowThatGrowsPausesGridTilesNotTheWindow() {
        val s = opened(*fullHd("1", "2", "3")).on(Single(SinglePreview("x", true, 1920, 1080))).playingAll("1", "2", "3")
        assertEquals(GridMachine.BUDGET_PIXELS_PER_SECOND, GridMachine.used(s.state))
        val grown = s.on(Single(SinglePreview("x", true, 3840, 2160)))
        assertEquals(listOf(s.key("3"), s.key("2")), grown.effects.filterIsInstance<Thumbnail>().map { it.key })
        assertEquals(playingPhase, grown.status("1")); assertEquals(SinglePreview("x", true, 3840, 2160), grown.state.single)
    }

    @Test fun aReconnectingTileKeepsItsShare() {
        val s = opened(*fullHd("1", "2", "3", "4"), perPage = 9).playingAll("1", "2", "3", "4")
        val lost = s.feed("1") { Lost(it.attempt) }
        val added = lost.read(*fullHd("1", "2", "3", "4", "5"))
        assertEquals(listOf(Thumbnail(added.key("5"))), added.effects); assertEquals(TileStatus.Paused, added.status("5"))
        assertEquals(listOf(s.key("1")), added.feed("1") { TimerFired(it.pending) }.requested())
    }

    @Test fun aRevivedStreamThatDoesNotFitIsPaused() {
        val stopped = opened(*fullHd("1", "2", "3", "4", "5"), perPage = 9).feed("1") { PlaybackIssued(it.pending) }.feed("1") { WhepRejected(it.attempt, 404, false) }
        val four = stopped.playingAll("2", "3", "4", "5")
        val k1 = four.key("1")
        val read = four.read(*fullHd("1", "2", "3", "4", "5"), at = 10_000)
        assertEquals(listOf(Tile(k1, StopWhep), Thumbnail(k1)), read.effects); assertEquals(TileStatus.Paused, read.status("1"))
        assertEquals(emptyList(), read.requested())
    }

    private class GrowthRow(val name: String, val heard: Boolean, val atGrowth: (GridStep) -> List<GridEffect>, val atRestart: ((GridStep) -> List<GridEffect>)?)

    // Review 5b, I1 (ruling 1): tiles 1 and 2 play 1080p30, 1 loses its connection (reconnects in 1 s), and before its timer 2's picture grows
    // to 4K. Each row: whether tile 1 has the sound → the growth's effects, then those of tile 1's restart (none: it has no machine left).
    @Test fun aGrowingPictureNeverPausesTheLastTileThatPlaysOrConnects() {
        val rows = listOf(
            GrowthRow("without sound: the reconnecting tile goes, and no fuse window opens", heard = false,
                atGrowth = { listOf(Tile(it.key("1"), StopWhep), Thumbnail(it.key("1"))) }, atRestart = null),
            GrowthRow("sound on the reconnecting tile: none qualifies until it restarts, then the playing tile goes", heard = true,
                atGrowth = { emptyList() },
                atRestart = {
                    listOf(
                        Tile(it.key("2"), StopWhep), Thumbnail(it.key("2")), Tile(it.key("1"), RequestPlayback(it.machine("1").pending)),
                        StartTimer(it.key("1"), it.state.seq, 3_000), ResetLoad
                    )
                })
        )
        rows.forEach { row ->
            val both = opened(*live("1", "2")).playingAll("1", "2")
            val lost = (if (row.heard) both.heard("1") else both).feed("1") { Lost(it.attempt) }
            val grown = lost.on(GridInput.Playing(lost.key("2"), lost.machine("2").attempt, 3840, 2160))
            assertEquals(row.atGrowth(grown), grown.effects, row.name)
            assertEquals(playingPhase, grown.status("2"), row.name); assertEquals(lost.state.window, grown.state.window, row.name)
            val atRestart = row.atRestart ?: return@forEach assertNull(grown.tile("1").machine, row.name)
            assertTrue(GridMachine.used(grown.state) > GridMachine.BUDGET_PIXELS_PER_SECOND, row.name)
            val restarted = grown.feed("1") { TimerFired(it.pending) }
            assertEquals(atRestart(restarted), restarted.effects, row.name); assertEquals(lost.key("1"), restarted.state.sound, row.name)
        }
    }

    // Ruling (1), the first start: a tile starts over the budget while no tile plays or connects, also beside reconnecting tiles. What follows:
    // its first frame re-checks the sum, and the reconnecting tiles go, the most recently started first, until it fits; with no frame, the
    // restart served when its turn runs out re-checks it, and the most recently started tile without sound goes, here the new one.
    @Test fun aTileStartsOverTheBudgetWhileNoTilePlaysOrConnects() {
        val four = opened(*live("1", "2", "3", "4"), perPage = 9).playingAll("1", "2", "3", "4")
        val lost = listOf("1", "2", "3", "4").fold(four) { s, id -> s.feed(id) { Lost(it.attempt) } }
        val added = lost.read(*live("1", "2", "3", "4", "5"))
        val (k1, k4, k5) = listOf("1", "4", "5").map { added.key(it) }
        assertEquals(listOf(k5), added.requested())
        val waiting = added.feed("1") { TimerFired(it.pending) }
        assertTrue(waiting.tile("1").waiting); assertEquals(k5, waiting.state.starting)
        val drawn = waiting.firstFrame("5")
        assertEquals(listOf(Tile(k4, StopWhep), Thumbnail(k4), Tile(k1, RequestPlayback(drawn.machine("1").pending)), StartTimer(k1, drawn.state.seq, 3_000)), drawn.effects)
        assertEquals(GridMachine.BUDGET_PIXELS_PER_SECOND, GridMachine.used(drawn.state))
        val timedOut = waiting.feed("5") { PlaybackIssued(it.pending) }.on(StartTimedOut(k5, waiting.state.seq))
        assertEquals(
            listOf(Tile(k5, StopWhep), Thumbnail(k5), Tile(k1, RequestPlayback(timedOut.machine("1").pending)), StartTimer(k1, timedOut.state.seq, 3_000)),
            timedOut.effects
        )
        assertEquals(GridMachine.BUDGET_PIXELS_PER_SECOND, GridMachine.used(timedOut.state))
    }

    // Review 5b, I2 (ruling I2): nine phone screens with no declared video; each first frame is drawn 700 ms after its WHEP attempt starts, and
    // the engine's Playing follows 2 s later. The first frame's size prices the tile before the next one is admitted, so the page fills.
    @Test fun aPageOfSmallStreamsWithoutDeclaredVideoFillsEntirely() {
        val ids = (1..9).map { "$it" }.toTypedArray()
        val run = Driven(opened(*live(*ids), perPage = 9)) { key, effect, atMs -> healthy(key, effect, atMs, width = 756, height = 378, playingAfterMs = 2_000) }
        run.runUntil(30_000)
        assertEquals(List(9) { playingPhase }, run.step.state.tiles.map { it.status })
    }

    private class FrameRow(val name: String, val view: List<ViewStreamEntry>, val frame: Pair<Int, Int>, val requested: List<String>, val paused: List<String>)

    // Review 5b, I2 (ruling I2): tile 1's first frame prices it before the next tile is admitted, in the same step. Each row: the view, the
    // frame's size → the tiles asked to connect and the tiles paused in that step.
    @Test fun theFirstFramesSizePricesItsTileBeforeTheNextTurn() {
        val rows = listOf(
            FrameRow("undeclared streams, a 4K frame: the rest no longer fit", live("1", "2", "3", "4", "5").toList(), 3840 to 2160,
                requested = emptyList(), paused = listOf("2", "3", "4", "5")),
            FrameRow("a declared 4K stream that draws 720p: a 1080p30 stream fits beside it", listOf(entry("1", 3840, 2160, 30.0), *fullHd("2")),
                1280 to 720, requested = listOf("2"), paused = emptyList())
        )
        rows.forEach { row ->
            val issued = opened(*row.view.toTypedArray(), perPage = 9).feed("1") { PlaybackIssued(it.pending) }
            val drawn = issued.on(FrameDrawn(issued.key("1"), issued.machine("1").attempt, row.frame.first, row.frame.second))
            assertEquals(row.requested.map { drawn.key(it) }, drawn.requested(), row.name)
            assertEquals(row.paused.map { drawn.key(it) }, drawn.paused(), row.name)
            assertEquals(row.frame, drawn.tile("1").videoWidth to drawn.tile("1").videoHeight, row.name)
        }
    }

    // Never the last running tile: a lone tile over the budget keeps reconnecting through a cost change, and reconnecting tiles beside a
    // window that alone exceeds the budget go down to one, not to none
    @Test fun theLastRunningTileIsNeverPausedForTheBudget() {
        val lone = opened(entry("1", 3840, 2160, 60.0)).playing("1").feed("1") { Lost(it.attempt) }
        val reconnecting = TileStatus.Live(PreviewPhase.Reconnecting(1, 1_000))
        listOf(lone.read(entry("1", 3840, 2160, 60.0)), lone.on(Single(SinglePreview("x", true, 1920, 1080)))).forEach { s ->
            assertEquals(emptyList(), s.effects.filterIsInstance<Tile>()); assertEquals(reconnecting, s.status("1"))
        }
        val two = opened(*fullHd("1", "2")).playingAll("1", "2").feed("1") { Lost(it.attempt) }.feed("2") { Lost(it.attempt) }
        val window = two.on(Single(SinglePreview("x", true, 3840, 2160)))
        assertEquals(listOf(Tile(two.key("2"), StopWhep), Thumbnail(two.key("2"))), window.effects); assertEquals(reconnecting, window.status("1"))
    }

    private class PauseRow(
        val name: String, val view: Array<ViewStreamEntry>, val input: (GridStep) -> GridInput, val effects: (GridStep) -> List<GridEffect>, val issued: String
    )

    // Review 5b, I3 (ruling 4): a pause opens a new fuse window only when the paused tile played, as only then a player exists. Nine streams
    // whose playback requests get no answer: tiles 1-4 connect without a player (each turn runs out) and 5-9 are paused in turn. Each row: the
    // input → its effects; then one tile's playback is issued, which creates the player, and the fuse acts on that player's first window (0).
    @Test fun aPauseOfATileThatNeverPlayedOpensNoFuseWindow() {
        val rows = listOf(
            PauseRow("a tap pauses the earliest started tile", live(*(1..9).map { "$it" }.toTypedArray()), { Tap(it.key("5")) }, {
                listOf(Tile(it.key("1"), StopWhep), Thumbnail(it.key("1")), Tile(it.key("5"), RequestPlayback(it.machine("5").pending)), StartTimer(it.key("5"), it.state.seq, 3_000))
            }, issued = "5"),
            PauseRow("a read raises a rate, and the most recently started tile goes", fullHd(*(1..9).map { "$it" }.toTypedArray()), {
                Read(0, "Akcja Odra", it.state.tiles.map { t -> if (t.entry.id == "2") entry("2", 1920, 1080, 60.0) else t.entry })
            }, { listOf(Tile(it.key("4"), StopWhep), Thumbnail(it.key("4"))) }, issued = "1")
        )
        rows.forEach { row ->
            val connecting = (1..4).fold(opened(*row.view, perPage = 9)) { s, _ -> s.on(StartTimedOut(s.state.starting!!, s.state.seq)) }
            assertEquals((5..9).map { connecting.key("$it") }, connecting.paused(), row.name)
            val after = connecting.on(row.input(connecting))
            assertEquals(row.effects(after), after.effects, row.name); assertEquals(0L, after.state.window, row.name)
            val fused = after.feed(row.issued) { PlaybackIssued(it.pending) }.on(Overloaded(0))
            assertTrue(ResetLoad in fused.effects, row.name); assertEquals(1L, fused.state.window, row.name)
        }
    }

    // Review 5b, I3, the review's sequence: the network is down for 20 s (every playback request fails 200 ms later), a tap on tile 5 at 1 s,
    // then the network is back. The window the machine names is the one the grid's player counts (the ResetLoads since its first WHEP
    // attempt), so the page's Overloaded acts.
    @Test fun theFuseWindowIsThePlayersAfterAnOutage() {
        val start = opened(*live(*(1..9).map { "$it" }.toTypedArray()), perPage = 9)
        val run = Driven(start) { key, effect, atMs -> if (atMs < 20_000) failing(key, effect, atMs) else healthy(key, effect, atMs) }
        run.at(1_000, Tap(start.key("5")))
        run.runUntil(60_000)
        val created = run.log.indexOfFirst { (_, e) -> e is Tile && e.effect is StartWhep }
        assertTrue(created >= 0)
        assertEquals(run.log.drop(created).count { it.second == ResetLoad }.toLong(), run.step.state.window)
        assertTrue(ResetLoad in run.step.on(Overloaded(run.step.state.window)).effects)
    }

    // Ruling (2): the declared video sticks per tile; a read without it keeps the last known values, and new values replace them
    @Test fun theDeclaredVideoSticksThroughAReadWithoutIt() {
        val sixty = opened(entry("1", 1920, 1080, 60.0), entry("2", 756, 378, 15.0)).playing("1")
        val unknown = sixty.read(entry("1", null, null, null), entry("2", null, null, null))
        assertEquals(1920L * 1080 * 60, GridMachine.cost(unknown.tile("1"))); assertEquals(756L * 378 * 15, GridMachine.cost(unknown.tile("2")))
        val republished = unknown.read(entry("1", null, null, 30.0), entry("2", 1280, 720, null))
        assertEquals(p1080p30, GridMachine.cost(republished.tile("1"))); assertEquals(1280L * 720 * 15, GridMachine.cost(republished.tile("2")))
    }

    // M2: the window keeps its stream's last known rate when the stream leaves the view; another stream starts from 30
    @Test fun theWindowKeepsItsStreamsLastKnownRate() {
        val window = opened(entry("1", 1280, 720, 60.0), entry("2")).on(Single(SinglePreview("1", true, 1280, 720)))
        assertEquals(1280L * 720 * 60, GridMachine.windowCost(window.state))
        val left = window.read(entry("2"))
        assertEquals(1280L * 720 * 60, GridMachine.windowCost(left.state))
        assertEquals(1280L * 720 * 60, GridMachine.windowCost(left.read(entry("2"), entry("1", null, null, null)).state))
        assertEquals(1280L * 720 * 30, GridMachine.windowCost(left.on(Single(SinglePreview("x", true, 1280, 720))).state))
    }

    // M4: each dimension counts at most 16 384 pixels and the rate at most 240 frames; an unknown rate (0, negative, NaN) is 30
    @Test fun theCostIsBounded() {
        val most = 16_384L * 16_384 * 240
        val huge = Int.MAX_VALUE
        val rows: List<Pair<GridTile, Long>> = listOf(
            tile(entry("1", huge, huge, Double.MAX_VALUE)) to most,
            tile(entry("1", huge, huge, Double.POSITIVE_INFINITY), videoWidth = huge, videoHeight = huge, measuredFps = huge) to most,
            tile(entry("1", 1920, 1080, 30.0), measuredFps = huge) to 1920L * 1080 * 240,
            tile(entry("1", 1920, 1080, 0.4)) to 1920L * 1080,
            tile(entry("1", 1920, 1080, 0.0)) to p1080p30,
            tile(entry("1", 1920, 1080, -60.0)) to p1080p30,
            tile(entry("1", 1920, 1080, Double.NaN)) to p1080p30
        )
        rows.forEachIndexed { i, (t, cost) -> assertEquals(cost, GridMachine.cost(t), "row $i") }
        val view = opened(entry("1", huge, huge, Double.MAX_VALUE)).on(Single(SinglePreview("x", true, huge, huge)))
        assertEquals(16_384L * 16_384 * 30, GridMachine.windowCost(view.state)); assertTrue(GridMachine.used(view.state) > 0)
    }

    // Ruling (3): while its page stays on screen, a tile paused for the budget waits for a tap, also when the budget frees; a page shown anew
    // (back on screen, another page or page size) starts admission over, and it then takes its turn like any queued tile, starting if it fits
    @Test fun aTilePausedForTheBudgetGetsATurnAgainOnlyOnAPageShownAnew() {
        val full = opened(*fullHd("1", "2", "3", "4", "5"), perPage = 9).playingAll("1", "2", "3", "4")
        val k5 = full.key("5")
        assertEquals(listOf(k5), full.paused())
        val freed = full.feed("4") { CannotDecode(it.attempt, "H.264", false) }
        assertEquals(listOf(k5), freed.paused()); assertEquals(emptyList(), freed.requested())
        assertTrue(GridMachine.used(freed.state) + GridMachine.cost(freed.tile("5")) <= GridMachine.BUDGET_PIXELS_PER_SECOND)
        val back = freed.on(Foreground(false)).on(Foreground(true)).read(*fullHd("1", "2", "3", "4", "5"))
        assertEquals(TileStatus.Queued, back.status("5"))
        assertEquals(listOf(k5), back.firstFrame("1").firstFrame("2").firstFrame("3").requested(), "back on screen")
        assertEquals(listOf(k5), freed.on(PerPage(4)).on(PerPage(9)).requested(), "another page size")
    }

    // R2-M1, the re-review's case: a revival waiting behind other tiles keeps its place through a failed read
    @Test fun aFailedReadKeepsAWaitingRevivalInTheLine() {
        val stopped = opened(*small("1", "2", "3", "4", "5"), perPage = 9).feed("1") { PlaybackIssued(it.pending) }.feed("1") { WhepRejected(it.attempt, 404, false) }
        assertEquals(stopped.key("2"), stopped.state.starting)
        val waits = stopped.read(*small("1", "2", "3", "4", "5"), at = 10_000)
        val inLine = waits.tile("1")
        assertTrue(inLine.waiting)
        val failed = waits.on(ReadFailed(20_000, network()), 20_000)
        assertEquals(inLine, failed.tile("1")); assertTrue(failed.effects.isEmpty())
        val loggedOut = waits.on(ReadFailed(20_000, ViewerApiError.Unauthorized()), 20_000)
        assertNull(loggedOut.tile("1").machine); assertFalse(loggedOut.tile("1").waiting)
    }

    // Each row: the streams a 3×3 page declares → how many start by themselves
    @Test fun theBudgetDecidesHowManyTilesStartByThemselves() {
        val rows: List<Triple<String, Array<ViewStreamEntry>, Int>> = listOf(
            Triple("9 × 1080p30", fullHd(*(1..9).map { "$it" }.toTypedArray()), 4),
            Triple("9 × 1080p60", fullHd(*(1..9).map { "$it" }.toTypedArray(), fps = 60.0), 2),
            Triple("9 × 720p30", (1..9).map { entry("$it", 1280, 720, 30.0) }.toTypedArray(), 9),
            Triple("9 × unknown", live(*(1..9).map { "$it" }.toTypedArray()), 4),
            Triple("4K first, then 1080p30", arrayOf(entry("1", 3840, 2160, 30.0), *fullHd(*(2..9).map { "$it" }.toTypedArray())), 1)
        )
        rows.forEach { (name, view, expected) ->
            var s = opened(*view, perPage = 9)
            while (s.state.starting != null) s = s.playing(s.state.tiles.single { it.key == s.state.starting }.entry.id)
            assertEquals(expected, s.started().size, name); assertEquals(9 - expected, s.paused().size, name)
            assertTrue(GridMachine.used(s.state) <= GridMachine.BUDGET_PIXELS_PER_SECOND || s.started().size == 1, name)
        }
    }
}
