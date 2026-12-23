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
import info.dvkr.screenstream.viewer.grid.GridInput.Read
import info.dvkr.screenstream.viewer.grid.GridInput.ReadFailed
import info.dvkr.screenstream.viewer.grid.GridInput.Single
import info.dvkr.screenstream.viewer.grid.GridInput.SoundTap
import info.dvkr.screenstream.viewer.grid.GridInput.StartTimedOut
import info.dvkr.screenstream.viewer.grid.GridInput.Tap
import info.dvkr.screenstream.viewer.grid.GridInput.Window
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

class GridMachineTest {

    // The brief's cases

    @Test fun openingShowsNothingUntilTheFirstRead() {
        val open = GridMachine.open("v1", "Akcja Odra", 4, after = null)
        assertFalse(open.loaded); assertFalse(open.foreground); assertEquals(emptyList(), open.tiles); assertEquals(0, open.page); assertEquals(0L, open.window)
        assertEquals(1L, open.nextKey); assertNull(open.limit); assertNull(open.ended)
        val front = step(open, Foreground(true))
        assertTrue(front.effects.isEmpty()); assertFalse(front.state.loaded); assertTrue(front.state.active)
        val read = front.on(Read(0, "Akcja Odra", listOf(entry("1"))))
        assertTrue(read.state.loaded); assertEquals(listOf("1"), read.state.tiles.map { it.entry.id })
    }

    @Test fun anOfflineTileAsksForNoPlaybackUntilAReadShowsItLive() {
        val s = opened(entry("1", online = false, stop = "device_stop"))
        assertEquals(TileStatus.Offline(StopReasonText.DEVICE_STOP), s.status("1")); assertEquals(emptyList(), s.requested())
        val again = s.read(entry("1", online = false, stop = "device_stop"), at = 10_000)
        assertEquals(emptyList(), again.requested()); assertTrue(again.effects.isEmpty())
        assertEquals(listOf(s.key("1")), again.read(entry("1"), at = 20_000).requested())
    }

    @Test fun tilesStartOneAfterAnotherOnTheFirstFrameOrAfterThreeSeconds() {
        val s = opened(*live("1", "2", "3"))
        val (k1, k2, k3) = listOf("1", "2", "3").map { s.key(it) }
        assertEquals(listOf(Tile(k1, RequestPlayback(1_000_001)), StartTimer(k1, 1, 3_000)), s.effects); assertEquals(k1, s.state.starting)
        val second = s.feed("1") { PlaybackIssued(it.pending) }.drawn("1")
        assertEquals(listOf(Tile(k2, RequestPlayback(2_000_001)), StartTimer(k2, 2, 3_000)), second.effects)
        val third = second.on(StartTimedOut(k2, 2))
        assertEquals(listOf(Tile(k3, RequestPlayback(3_000_001)), StartTimer(k3, 3, 3_000)), third.effects)
        third.unchanged(StartTimedOut(k2, 2))
    }

    @Test fun tilesThatWillNotConnectTakeNoTurn() {
        val s = opened(entry("1", online = false), entry("2", accessible = false), entry("3"))
        assertEquals(listOf(s.key("3")), s.requested())
        assertEquals(listOf(TileStatus.Offline(null), TileStatus.NoAccess), listOf("1", "2").map { s.status(it) })
    }

    @Test fun aStoppedTilesPollIsAnsweredByTheNextReadNotBefore() {
        val s = opened(entry("1"))
        val k = s.key("1")
        val rejected = s.feed("1") { PlaybackIssued(it.pending) }.feed("1", atMs = 30_000) { WhepRejected(it.attempt, 404, false) }
        val stopped = rejected.machine("1")
        assertEquals(Due(stopped.pending, 30_000), rejected.tile("1").poll); assertEquals(listOf(Tile(k, StopWhep)), rejected.effects)
        val early = rejected.read(entry("1", online = false, stop = "device_stop"), at = 29_000)
        assertEquals(stopped, early.machine("1")); assertTrue(early.effects.isEmpty())
        val answered = early.read(entry("1", online = false, stop = "device_stop"), at = 30_000)
        assertEquals(TileStatus.Live(PreviewPhase.Stopped(StopReasonText.DEVICE_STOP, 0)), answered.status("1"))
        assertEquals(Due(answered.machine("1").pending, 40_000), answered.tile("1").poll); assertTrue(answered.effects.isEmpty())
        val back = answered.read(entry("1"), at = 40_000)
        assertEquals(listOf(Tile(k, RequestPlayback(back.machine("1").pending)), StartTimer(k, 2, 3_000)), back.effects); assertNull(back.tile("1").poll)
        val again = back.feed("1") { PlaybackIssued(it.pending) }.feed("1", atMs = 50_000) { WhepRejected(it.attempt, 404, false) }
        assertEquals(TileStatus.Live(PreviewPhase.Stopped(null, 1)), again.status("1"))
        assertEquals(Due(again.machine("1").pending, 51_000), again.tile("1").poll)
    }

    @Test fun theAccessCheckIsAnsweredFromTheView() {
        val playing = opened(entry("1")).playing("1")
        val watched = playing.feed("1", atMs = 10_000) { ConnectedFor10s(it.pending) }
        assertEquals(310_000L, watched.tile("1").check?.atMs); assertTrue(watched.effects.isEmpty())
        assertEquals(watched.machine("1"), watched.read(entry("1"), at = 309_999).machine("1"))
        val checked = watched.read(entry("1"), at = 310_000)
        assertEquals(PreviewPhase.Playing(0), checked.machine("1").phase); assertEquals(Due(checked.machine("1").check, 610_000), checked.tile("1").check)
        assertTrue(checked.effects.isEmpty())
        val removed = watched.read(at = 310_000)
        assertEquals(emptyList(), removed.state.tiles); assertEquals(listOf(Tile(playing.key("1"), StopWhep)), removed.effects)
    }

    @Test fun aTileThatLosesAccessClosesAndComesBackWithIt() {
        val playing = opened(entry("1")).playing("1")
        val k = playing.key("1")
        val lost = playing.read(entry("1", accessible = false))
        assertEquals(listOf(Tile(k, StopWhep)), lost.effects); assertEquals(TileStatus.NoAccess, lost.status("1")); assertNull(lost.tile("1").machine)
        lost.unchanged(Read(0, "Akcja Odra", listOf(entry("1", accessible = false))))
        assertEquals(listOf(k), lost.read(entry("1")).requested())
    }

    @Test fun anUnsupportedCodecWaitsForTheStreamToStopAndStartAgain() {
        val s = opened(entry("1")).feed("1") { PlaybackIssued(it.pending) }.feed("1") { WhepRejected(it.attempt, 400, true) }
        val unsupported = TileStatus.Unsupported(CloseMessage.NoDecoder(null))
        assertEquals(unsupported, s.status("1")); assertEquals(listOf(Tile(s.key("1"), StopWhep)), s.effects)
        val stillLive = s.read(entry("1"))
        assertEquals(emptyList(), stillLive.requested()); assertEquals(unsupported, stillLive.status("1"))
        val off = stillLive.read(entry("1", online = false))
        assertEquals(emptyList(), off.requested()); assertEquals(unsupported, off.status("1"))
        assertEquals(listOf(s.key("1")), off.read(entry("1")).requested())
    }

    @Test fun aFailedTileRetriesOnTapOnly() {
        var s = opened(entry("1")).feed("1") { PlaybackUnusable(it.pending) }
        val failed = TileStatus.Failed(CloseMessage.UnsupportedAddress)
        assertEquals(failed, s.status("1"))
        listOf(entry("1"), entry("1", online = false), entry("1")).forEach {
            s = s.read(it); assertEquals(emptyList(), s.requested()); assertEquals(failed, s.status("1"))
        }
        assertEquals(listOf(s.key("1")), s.on(Tap(s.key("1"))).requested())
    }

    // Staggered starts: the third tile is already connecting when the first two play, so three connections close.
    @Test fun changingThePageClosesThePreviousPagesConnections() {
        val s = opened(*live("1", "2", "3", "4", "5", "6")).playing("1").playing("2")
        assertEquals(TileStatus.Live(PreviewPhase.Connecting(0)), s.status("3"))
        val next = s.on(Page(1))
        assertEquals(listOf("1", "2", "3").map { s.key(it) }, next.stopped())
        assertEquals(listOf(s.key("5")), next.requested()); assertEquals(1, next.state.page)
        assertEquals(List(4) { TileStatus.Queued }, listOf("1", "2", "3", "4").map { next.status(it) })
    }

    @Test fun aShrunkViewMovesToItsLastPage() {
        val s = opened(*live("1", "2", "3", "4", "5", "6")).playing("1").on(Page(1))
        val shrunk = s.read(*live("1", "2", "3"))
        assertEquals(0, shrunk.state.page); assertEquals(listOf(s.key("5")), shrunk.stopped()); assertEquals(listOf(s.key("1")), shrunk.requested())
    }

    @Test fun aRemovedStreamClosesItsTileAndItsSound() {
        val s = opened(*live("1", "2")).playing("1").heard("1")
        assertEquals(s.key("1"), s.state.sound)
        val removed = s.read(entry("2"))
        assertEquals(listOf(Tile(s.key("1"), StopWhep), Sound(null)), removed.effects); assertNull(removed.state.sound)
        assertEquals(listOf("2"), removed.state.tiles.map { it.entry.id })
    }

    @Test fun aNewStreamInTheViewJoinsTheQueue() {
        val s = opened(entry("1"))
        val added = s.read(entry("1"), entry("2"))
        assertEquals(TileStatus.Queued, added.status("2")); assertTrue(added.effects.isEmpty())
        assertEquals(listOf(added.key("2")), added.feed("1") { PlaybackIssued(it.pending) }.drawn("1").requested())
    }

    @Test fun overloadPausesTheMostRecentlyStartedTileWithoutSound() {
        val s = fourPlaying().heard("2")
        assertEquals(listOf(1L, 2L, 3L, 4L), s.state.tiles.map { it.startedSeq })
        val o = s.on(Overloaded(0))
        val k4 = s.key("4")
        assertEquals(listOf(Tile(k4, StopWhep), Thumbnail(k4), ResetLoad), o.effects)
        assertEquals(TileStatus.Paused, o.status("4")); assertEquals(3, o.state.limit); assertEquals(1L, o.state.window); assertEquals(s.key("2"), o.state.sound)
    }

    @Test fun oneDecisionPerWindow() {
        val o = fourPlaying().heard("2").on(Overloaded(0))
        o.unchanged(Overloaded(0))
        val second = o.on(Overloaded(1))
        assertEquals(listOf(Tile(o.key("3"), StopWhep), Thumbnail(o.key("3")), ResetLoad), second.effects)
        assertEquals(2, second.state.limit); assertEquals(2L, second.state.window)
    }

    @Test fun theSoundTileIsNeverTheOneTheFusePauses() {
        val o = fourPlaying().heard("4").on(Overloaded(0))
        assertEquals(TileStatus.Paused, o.status("3")); assertEquals(playingPhase, o.status("4")); assertEquals(o.key("4"), o.state.sound)
    }

    @Test fun theLastPlayingTileIsNeverPaused() {
        val one = opened(entry("1")).playing("1").on(Overloaded(0))
        assertEquals(listOf(ResetLoad), one.effects); assertNull(one.state.limit); assertEquals(1L, one.state.window)
        val heard = opened(*live("1", "2")).playing("1").playing("2").heard("1").on(Overloaded(0))
        assertEquals(TileStatus.Paused, heard.status("2")); assertEquals(1, heard.state.limit)
        val alone = heard.on(Overloaded(1))
        assertEquals(listOf(ResetLoad), alone.effects); assertEquals(1, alone.state.limit); assertEquals(heard.tile("1"), alone.tile("1"))
    }

    @Test fun aTileWithoutADecoderIsPausedAndCapsThePage() {
        val s = opened(*live("1", "2", "3", "4")).playing("1").playing("2").playing("3")
        val k4 = s.key("4")
        val issued = s.feed("4") { PlaybackIssued(it.pending) }
        val first = issued.machine("4").attempt
        val retried = issued.feed("4") { Lost(it.attempt) }.feed("4") { TimerFired(it.pending) }.feed("4") { PlaybackIssued(it.pending) }
        retried.unchanged(NoDecoder(k4, first, dropped = true))
        val current = retried.machine("4").attempt
        val paused = retried.on(NoDecoder(k4, current, dropped = true))
        assertEquals(listOf(Tile(k4, StopWhep), Thumbnail(k4)), paused.effects); assertEquals(TileStatus.Paused, paused.status("4")); assertEquals(3, paused.state.limit)
        paused.unchanged(NoDecoder(k4, current, dropped = true))
    }

    @Test fun theLimitHoldsOnEveryPageUntilTheGridCloses() {
        val two = opened(*live("1", "2", "3", "4", "5", "6", "7", "8")).playing("1").playing("2").playing("3").playing("4")
            .on(Overloaded(0)).on(Overloaded(1))
        assertEquals(2, two.state.limit)
        val p1 = two.on(Page(1))
        assertEquals(listOf(two.key("5")), p1.requested())
        val p2 = p1.firstFrame("5")
        assertEquals(listOf(two.key("6")), p2.requested())
        val p3 = p2.firstFrame("6")
        assertEquals(listOf(Thumbnail(two.key("7")), Thumbnail(two.key("8"))), p3.effects)
        assertEquals(listOf(TileStatus.Paused, TileStatus.Paused), listOf("7", "8").map { p3.status(it) }); assertEquals(2, p3.state.limit)
        assertEquals(2, p3.on(Page(0)).on(Page(1)).state.limit)
        assertNull(GridMachine.open("v1", "Akcja Odra", 4, after = null).limit)
    }

    @Test fun tappingAPausedTileAtTheLimitPausesTheEarliestStartedOne() {
        val s = opened(*live("1", "2", "3")).playing("1").playing("2").playing("3").on(Overloaded(0))
        assertEquals(2, s.state.limit); assertEquals(TileStatus.Paused, s.status("3"))
        val (k1, k3) = s.key("1") to s.key("3")
        val t = s.on(Tap(k3))
        assertEquals(listOf(Tile(k1, StopWhep), Thumbnail(k1), Tile(k3, RequestPlayback(t.machine("3").pending)), StartTimer(k3, 4, 3_000), ResetLoad), t.effects)
        assertEquals(TileStatus.Paused, t.status("1")); assertEquals(k3, t.state.starting); assertEquals(4L, t.tile("3").startedSeq)
    }

    @Test fun aStoppedTileComingBackAtTheLimitIsPausedNotConnected() {
        val s = opened(*live("1", "2", "3", "4")).playing("1").playing("2").playing("3")
            .feed("4") { PlaybackIssued(it.pending) }.feed("4") { WhepRejected(it.attempt, 404, false) }.on(Overloaded(0))
        assertEquals(2, s.state.limit); assertEquals(TileStatus.Paused, s.status("3")); assertNotNull(s.tile("4").poll)
        val back = s.read(*live("1", "2", "3", "4"))
        val k4 = s.key("4")
        assertEquals(listOf(Tile(k4, StopWhep), Thumbnail(k4)), back.effects); assertEquals(TileStatus.Paused, back.status("4"))
        assertEquals(emptyList(), back.requested())
    }

    // Spec 10.4: "Window" on the enlarged tile hands the grid over, as the tap did before.
    @Test fun windowButtonOnTheEnlargedTileHandsOverToTheSinglePreview() {
        val s = opened(*live("1", "2", "3")).playing("1").playing("2")
        val (k1, k2, k3) = listOf("1", "2", "3").map { s.key(it) }
        val t = s.on(Tap(k1)).on(Window(k1))
        assertEquals(
            listOf(Tile(k1, StopWhep), Tile(k2, StopWhep), Tile(k3, StopWhep), ReleasePlayer, OpenSingle(ViewerStream("1", "Dron 1", "p-1", "device", true, null, null))),
            t.effects
        )
        assertFalse(t.state.active); assertTrue(t.state.handedOver)
        assertEquals(emptyList(), t.on(FrameDrawn(k3, s.machine("3").attempt, 1920, 1080)).requested()); assertEquals(emptyList(), t.read(*live("1", "2", "3")).requested())
        val back = t.on(Covered(true)).on(Covered(false))
        assertTrue(back.state.active); assertEquals(emptyList(), back.requested())
        assertEquals(listOf(k1), back.read(*live("1", "2", "3")).requested())
        val heard = opened(*live("1", "2")).playing("1").playing("2").heard("2")
        assertEquals(
            listOf(Tile(k1, StopWhep), Tile(k2, StopWhep), Sound(null), ReleasePlayer, OpenSingle(entry("1").toViewerStream())),
            heard.on(Tap(k1)).on(Window(k1)).effects
        )
    }

    @Test fun aStreamInTheWindowShowsInWindowAndDoesNotConnect() {
        val s = opened(entry("1")).playing("1")
        val k = s.key("1")
        var w = s.on(Single(SinglePreview("1", true)))
        assertEquals(listOf(Tile(k, StopWhep)), w.effects); assertEquals(TileStatus.InWindow, w.status("1"))
        listOf(entry("1"), entry("1", online = false), entry("1")).forEach {
            w = w.read(it); assertEquals(emptyList(), w.requested()); assertEquals(TileStatus.InWindow, w.status("1"))
        }
        assertEquals(listOf(k), w.on(Single(SinglePreview(null, false))).requested())
    }

    @Test fun soundComesFromOneTileOnlyAndOnlyOnceAudioArrives() {
        val s = opened(*live("1", "2")).playing("1").playing("2")
        val (k1, k2) = s.key("1") to s.key("2")
        s.unchanged(SoundTap(k1))
        val one = s.audible("1").on(SoundTap(k1))
        assertEquals(listOf(Sound(k1)), one.effects); assertEquals(k1, one.state.sound)
        val two = one.audible("2").on(SoundTap(k2))
        assertEquals(listOf(Sound(k2)), two.effects); assertEquals(k2, two.state.sound)
        val none = two.on(SoundTap(k2))
        assertEquals(listOf(Sound(null)), none.effects); assertNull(none.state.sound)
    }

    // Device run (task 11, defect 5). An attempt's first rate comes after two 2 s stats intervals; the audio of a stream that has it has
    // arrived by then. A rate without it: the stream has no audio track, until audio arrives after all or another attempt starts.
    @Test fun aTileWhoseRateCameWithoutAudioKnowsItsStreamHasNone() {
        val s = opened(*live("1", "2")).playing("1").playing("2").audible("2")
        val (k1, k2) = s.key("1") to s.key("2")
        assertFalse(s.tile("1").audioAbsent)
        val rated = s.on(GridInput.Rate(k1, s.machine("1").attempt, 30)).on(GridInput.Rate(k2, s.machine("2").attempt, 30))
        assertTrue(rated.tile("1").audioAbsent); assertFalse(rated.tile("2").audioAbsent)
        assertEquals(emptyList(), rated.on(SoundTap(k1)).effects)
        assertFalse(s.on(GridInput.Rate(k1, s.machine("1").attempt + 1, 30)).tile("1").audioAbsent)

        val late = rated.audible("1")
        assertTrue(late.tile("1").audio); assertFalse(late.tile("1").audioAbsent)
        assertFalse(rated.feed("1") { Lost(it.attempt) }.tile("1").audioAbsent)
        assertFalse(rated.on(Foreground(false)).tile("1").audioAbsent)
    }

    // Post-device review M2: on a slow link the first rate (0) comes while the tile still connects, before any media. Only a rate while
    // the tile plays says the stream has no audio.
    @Test fun aRateWhileTheTileStillConnectsSaysNothingAboutItsAudio() {
        val connecting = opened(*live("1")).feed("1") { PlaybackIssued(it.pending) }
        val k = connecting.key("1")
        val attempt = connecting.machine("1").attempt
        assertTrue((connecting.status("1") as TileStatus.Live).phase is PreviewPhase.Connecting)
        val early = connecting.on(GridInput.Rate(k, attempt, 0))
        assertFalse(early.tile("1").audioAbsent)
        val playing = early.drawn("1").on(GridInput.Playing(k, attempt, 1920, 1080))
        assertFalse(playing.tile("1").audioAbsent)
        assertTrue(playing.on(GridInput.Rate(k, attempt, 30)).tile("1").audioAbsent)
    }

    @Test fun theSoundGoesWhenItsTileStopsPlaying() {
        val s = opened(entry("1")).playing("1").heard("1")
        val k = s.key("1")
        val lost = s.feed("1") { Lost(it.attempt) }
        assertEquals(k, lost.state.sound); assertTrue(lost.effects.none { it is Sound }); assertFalse(lost.tile("1").audio)
        val closed = lost.read(entry("1", accessible = false))
        assertEquals(listOf(Tile(k, StopWhep), Sound(null)), closed.effects); assertNull(closed.state.sound)
    }

    @Test fun backgroundOrCoverClosesEveryConnectionAndReturnStartsAgain() {
        listOf(Foreground(false) to Foreground(true), Covered(true) to Covered(false)).forEach { (leave, back) ->
            val s = opened(entry("1"), entry("2"), entry("3", online = false)).playing("1")
            val (k1, k2) = s.key("1") to s.key("2")
            val away = s.on(leave)
            assertEquals(listOf(Tile(k1, StopWhep), Tile(k2, StopWhep), ReleasePlayer), away.effects, "$leave")
            assertEquals(listOf(TileStatus.Queued, TileStatus.Queued, TileStatus.Offline(null)), listOf("1", "2", "3").map { away.status(it) }, "$leave")
            away.unchanged(leave)
            val returned = away.on(back)
            assertEquals(emptyList(), returned.requested(), "$back")
            assertEquals(listOf(k1), returned.read(entry("1"), entry("2"), entry("3", online = false)).requested(), "$back")
        }
    }

    @Test fun aStoppedTileStaysStoppedAcrossBackgroundAndPageChanges() {
        val entries = arrayOf(entry("1"), entry("2"), entry("3", online = false), entry("4", online = false), entry("5", online = false))
        val offline = arrayOf(entry("1", online = false, stop = "device_stop"), *entries.drop(1).toTypedArray())
        val rejected = opened(*entries).feed("1") { PlaybackIssued(it.pending) }.feed("1") { WhepRejected(it.attempt, 404, false) }
        val s = rejected.on(StartTimedOut(rejected.key("1"), 1)).playing("2").read(*offline)
        val (k1, k2) = s.key("1") to s.key("2")
        assertEquals(TileStatus.Live(PreviewPhase.Stopped(StopReasonText.DEVICE_STOP, 0)), s.status("1"))
        mapOf(
            "background" to listOf(Foreground(false), Foreground(true)),
            "page" to listOf(Page(1), Page(0)),
            "hand-over" to listOf(Tap(k2), Window(k2), Covered(true), Covered(false))
        ).forEach { (name, inputs) ->
            var r = s
            inputs.forEach { r = r.on(it); assertFalse(k1 in r.requested(), "$name: $it") }
            if (r.state.awaitingRead) r = r.read(*offline)
            assertEquals(TileStatus.Offline(StopReasonText.DEVICE_STOP), r.status("1"), name)
            assertEquals(listOf(k2), r.requested(), name)
            assertEquals(listOf(k1), r.read(*entries).feed("2") { PlaybackIssued(it.pending) }.drawn("2").requested(), name)
        }
    }

    @Test fun aRepeatedEmptySinglePreviewDoesNotUndoTheHandOver() {
        val s = opened(*live("1", "2")).playing("1")
        val t = s.handOver("1")
        assertNull(t.state.single.streamId)
        t.unchanged(Single(SinglePreview(null, false)))
        val shown = t.on(Single(SinglePreview("1", false)))
        assertTrue(shown.state.handedOver); assertTrue(shown.effects.isEmpty())
        val gone = shown.on(Single(SinglePreview(null, false)))
        assertFalse(gone.state.handedOver); assertEquals(emptyList(), gone.requested())
        assertEquals(listOf(s.key("1")), gone.read(*live("1", "2")).requested())
    }

    @Test fun overloadOrNoDecoderNeverReachesATilesMachine() {
        val s = opened(*live("1", "2")).playing("1").playing("2")
        s.unchanged(Machine(s.key("1"), CannotDecode(s.machine("1").attempt, "H.264", overloaded = true)))
        assertEquals(TileStatus.Paused, s.on(NoDecoder(s.key("2"), s.machine("2").attempt, dropped = true)).status("2"))
        assertEquals(TileStatus.Unsupported(CloseMessage.NoDecoder("H.265")), s.feed("2") { CannotDecode(it.attempt, "H.265", overloaded = false) }.status("2"))
    }

    @Test fun failedReadsAnswerDuePollsAsFailedAndKeepTheGrid() {
        val rejected = opened(*live("1", "2")).feed("1") { PlaybackIssued(it.pending) }.feed("1") { WhepRejected(it.attempt, 404, false) }
        var s = rejected.on(StartTimedOut(rejected.key("1"), 1)).playing("2")
        val playing2 = s.tile("2")
        repeat(5) { cycle ->
            val t0 = cycle * 10_500L
            val before = s.machine("1").pending
            s = s.on(ReadFailed(t0, network()), atMs = t0 + 500)
            assertEquals(TileStatus.Live(PreviewPhase.Stopped(null, 0)), s.status("1"))
            assertNotEquals(before, s.machine("1").pending); assertEquals(Due(s.machine("1").pending, t0 + 10_500), s.tile("1").poll)
            assertEquals(playing2, s.tile("2")); assertTrue(s.effects.isEmpty()); assertNull(s.state.ended); assertFalse(s.state.readFailed)
        }
        val first = step(step(GridMachine.open("v1", "Akcja Odra", 4, after = null), Foreground(true)).state, ReadFailed(0, network()))
        assertTrue(first.state.readFailed); assertTrue(first.effects.isEmpty())
        assertFalse(first.on(Read(10_000, "Akcja Odra", listOf(entry("1"))), 10_000).state.readFailed)
    }

    @Test fun aGoneViewEndsTheGrid() {
        val s = opened(*live("1", "2")).playing("1")
        val gone = s.on(Gone)
        assertEquals(listOf(Tile(s.key("1"), StopWhep), Tile(s.key("2"), StopWhep), ReleasePlayer, End(GridEnd.VIEW_GONE)), gone.effects)
        assertEquals(GridEnd.VIEW_GONE, gone.state.ended); assertFalse(gone.state.active)
    }

    @Test fun closingIsFinal() {
        val s = opened(*live("1", "2")).playing("1").heard("1")
        val closed = s.on(GridInput.Close)
        assertEquals(listOf(Tile(s.key("1"), StopWhep), Sound(null), Tile(s.key("2"), StopWhep), ReleasePlayer, End(GridEnd.CLOSED)), closed.effects)
        assertEquals(GridEnd.CLOSED, closed.state.ended)
        inputsFor(s).forEach { closed.unchanged(it); closed.unchanged(it, atMs = 400_000) }
    }

    @Test fun idsOfDifferentTilesNeverCollide() {
        var s = opened(*live("1", "2", "3", "4"))
        val ids = mutableListOf<Long>()
        listOf("1", "2", "3", "4").forEach { id ->
            ids += s.machine(id).pending
            s = s.feed(id) { PlaybackIssued(it.pending) }
            ids += s.machine(id).attempt
            s = s.on(GridInput.Playing(s.key(id), s.machine(id).attempt, 1920, 1080)).drawn(id)
        }
        assertEquals(8, ids.toSet().size); assertTrue(ids.zipWithNext().all { (a, b) -> a < b }, "$ids")
    }

    @Test fun aPerPageChangeKeepsTheFirstVisibleTile() {
        val twelve = opened(*(1..12).map { entry("$it") }.toTypedArray())
        val nine = twelve.on(Page(2)).on(PerPage(9))
        assertEquals(0, nine.state.page); assertEquals(9, nine.state.perPage)
        val four = twelve.on(PerPage(9)).on(Page(1)).on(PerPage(4))
        assertEquals(2, four.state.page); assertEquals(4, four.state.perPage)
    }

    // Decisions the brief left open, pinned

    @Test fun aStreamAddedOrAllowedWhileInTheWindowDoesNotConnect() {
        val s = opened(entry("1")).on(Single(SinglePreview("2", true)))
        val k1 = s.key("1")
        val added = s.read(entry("1"), entry("2"))
        assertEquals(TileStatus.InWindow, added.status("2")); assertEquals(emptyList(), added.on(StartTimedOut(k1, added.state.seq)).requested())
        val denied = added.read(entry("1"), entry("2", accessible = false))
        assertEquals(TileStatus.NoAccess, denied.status("2"))
        val allowed = denied.read(entry("1"), entry("2"))
        assertEquals(TileStatus.InWindow, allowed.status("2")); assertEquals(emptyList(), allowed.on(StartTimedOut(k1, allowed.state.seq)).requested())
    }

    @Test fun aPausedTileWhoseStreamStopsShowsWhyAndATapDoesNotConnectIt() {
        val (two, page1) = limitTwoOnPageOne()
        val k8 = two.key("8")
        assertEquals(TileStatus.Paused, page1.status("8")); assertEquals(0L, page1.tile("8").startedSeq)
        val view = (1..7).map { entry("$it") }
        val stopped = page1.on(Read(0, "Akcja Odra", view + entry("8", online = false, stop = "panel_stop")))
        assertEquals(TileStatus.Offline(StopReasonText.PANEL_STOP), stopped.status("8")); assertTrue(stopped.effects.isEmpty())
        stopped.unchanged(Tap(k8))
        val back = stopped.on(Read(0, "Akcja Odra", view + entry("8")))
        assertEquals(listOf(Thumbnail(k8)), back.effects); assertEquals(TileStatus.Paused, back.status("8"))
        assertEquals(TileStatus.Paused, page1.read(*live("1", "2", "3", "4", "5", "6", "7", "8")).status("8"))
    }

    @Test fun aTileThatLeavesThePageIsNotAskedToConnect() {
        val rejected = opened(*live("1", "2", "3", "4", "5")).feed("1") { PlaybackIssued(it.pending) }.feed("1") { WhepRejected(it.attempt, 404, false) }
        val k1 = rejected.key("1")
        assertEquals(Due(rejected.machine("1").pending, 0), rejected.tile("1").poll)
        assertEquals(listOf(rejected.key("2")), rejected.requested())
        val moved = rejected.read(*live("2", "3", "4", "5", "1"))
        assertEquals(listOf(Tile(k1, StopWhep)), moved.effects.filter { it is Tile && it.key == k1 }); assertEquals(TileStatus.Queued, moved.status("1"))
        assertEquals(emptyList(), moved.requested())
    }

    @Test fun aTapOnATileOffThePageStartsNothing() {
        val s = opened(*live("1", "2", "3", "4", "5")).feed("1") { PlaybackUnusable(it.pending) }.on(Page(1))
        assertEquals(TileStatus.Failed(CloseMessage.UnsupportedAddress), s.status("1"))
        s.unchanged(Tap(s.key("1")))
    }

    @Test fun aStreamListedTwiceHasOneTile() {
        val s = opened(entry("1"), entry("2"), entry("1", online = false))
        assertEquals(listOf("1", "2"), s.state.tiles.map { it.entry.id }); assertEquals(listOf(s.key("1")), s.requested())
    }

    // Each row: the streams a read lists, the tiles the grid shows (the panel's 16 at most, a repeated stream once).
    @Test fun aViewShowsAtMostSixteenTiles() {
        val ids = (1..20).map { "$it" }
        val rows: List<Pair<List<String>, List<String>>> = listOf(
            ids.take(15) to ids.take(15),
            ids.take(16) to ids.take(16),
            ids.take(17) to ids.take(16),
            ids to ids.take(16),
            (listOf("1", "1", "2") + ids.drop(2)) to ids.take(16),
            ids.reversed() to ids.reversed().take(16)
        )
        rows.forEach { (listed, shown) ->
            val s = opened(*listed.map { entry(it) }.toTypedArray())
            assertEquals(shown, s.state.tiles.map { it.entry.id }, "$listed"); assertEquals(3, s.on(Page(9)).state.page, "$listed")
        }
        val sixteen = opened(*live(*ids.take(17).toTypedArray()))
        val moved = sixteen.read(*live(*ids.drop(1).take(17).toTypedArray()))
        assertEquals(ids.drop(1).take(16), moved.state.tiles.map { it.entry.id }); assertEquals(GridMachine.MAX_TILES, moved.state.tiles.size)
        assertEquals(17L, moved.key("17")); assertEquals(TileStatus.Queued, moved.status("17"))
    }

    @Test fun aPageFarOutsideTheViewIsTheNearestOne() {
        val s = opened(*(1..16).map { entry("$it") }.toTypedArray())
        listOf(Int.MAX_VALUE to 3, 4 to 3, 3 to 3, -1 to 0, Int.MIN_VALUE to 0).forEach { (asked, shown) ->
            assertEquals(shown, s.on(Page(1)).on(Page(asked)).state.page, "$asked")
        }
        val last = s.on(Page(Int.MAX_VALUE))
        assertEquals(listOf(last.key("13")), last.requested()); assertEquals(1, last.on(PerPage(9)).state.page)
        opened().unchanged(Page(Int.MAX_VALUE)); opened().unchanged(Page(Int.MIN_VALUE))
    }

    @Test fun aPageSizeBelowOneIsIgnored() {
        val s = opened(*live("1", "2"))
        s.unchanged(PerPage(0)); s.unchanged(PerPage(-4))
        assertEquals(1, GridMachine.open("v1", "Akcja Odra", 0, after = null).perPage)
    }

    // The review's findings (task-5-review.md) and the rulings on them

    // I1: the next player's load windows count from 0 again, so the fuse decides again after a release.
    @Test fun theFuseDecidesAgainAfterThePlayerIsReleased() {
        val decided = fourPlaying().on(Overloaded(0), 20_000)
        assertEquals(TileStatus.Paused, decided.status("4")); assertEquals(3, decided.state.limit)
        val k3 = decided.key("3")
        linkedMapOf(
            "background" to listOf(Foreground(false), Foreground(true)),
            "cover" to listOf(Covered(true), Covered(false)),
            "hand-over" to listOf(Tap(decided.key("1")), Window(decided.key("1")), Covered(true), Covered(false))
        ).forEach { (name, inputs) ->
            val back = inputs.fold(decided) { s, input -> s.on(input, 30_000) }.read(*live("1", "2", "3", "4"), at = 30_000)
            val connected = listOf("1", "2", "3").fold(back) { s, id -> s.playing(id) }
            assertEquals(TileStatus.Paused, connected.status("4"), name)
            val again = connected.on(Overloaded(0), 60_000)
            assertEquals(listOf(Tile(k3, StopWhep), Thumbnail(k3), ResetLoad), again.effects, name)
            assertEquals(2, again.state.limit, name); assertEquals(1L, again.state.window, name)
        }
        val released = decided.on(Foreground(false), 30_000)
        released.unchanged(Overloaded(0)); released.unchanged(Overloaded(1))
    }

    // I2, the review's sequence: tile 8, paused before its first start, sees its stream blink while tile 5's stream is stopped.
    @Test fun aTilePausedBeforeItsFirstStartComesBackPausedAfterItsStreamBlinks() {
        val (two, page1) = limitTwoOnPageOne()
        val (k5, k8) = two.key("5") to two.key("8")
        val all = (1..8).map { entry("$it") }
        fun stopped(vararg ids: String) = all.map { if (it.id in ids) entry(it.id, online = false, stop = "device_stop") else it }
        val five = page1.feed("5") { Lost(it.attempt) }.feed("5") { TimerFired(it.pending) }.feed("5") { PlaybackIssued(it.pending) }
            .feed("5") { WhepRejected(it.attempt, 404, false) }
        assertEquals(TileStatus.Live(PreviewPhase.Stopped(null, 1)), five.status("5"))
        val both = five.on(Read(10_000, "Akcja Odra", stopped("5", "8")), 10_000)
        assertEquals(TileStatus.Offline(StopReasonText.DEVICE_STOP), both.status("8"))
        val eight = both.on(Read(20_000, "Akcja Odra", stopped("5")), 20_000)
        assertEquals(TileStatus.Paused, eight.status("8")); assertEquals(listOf(Thumbnail(k8)), eight.effects)
        val fiveBack = eight.on(Read(30_000, "Akcja Odra", all), 30_000)
        assertEquals(listOf(k5), fiveBack.requested())
        assertEquals(listOf(TileStatus.Paused, TileStatus.Paused), listOf("7", "8").map { fiveBack.status(it) })
    }

    // I2 for a tile that played: no tap asks for the playback of a stream the view shows stopped.
    @Test fun aPausedTileThatPlayedShowsWhyItsStreamStoppedAndATapAsksForNothing() {
        val fused = opened(*live("1", "2", "3")).playing("1").playing("2").playing("3").on(Overloaded(0))
        val k3 = fused.key("3")
        val off = fused.read(entry("1"), entry("2"), entry("3", online = false, stop = "panel_stop"))
        assertEquals(TileStatus.Offline(StopReasonText.PANEL_STOP), off.status("3")); off.unchanged(Tap(k3))
        val on = off.read(*live("1", "2", "3"))
        assertEquals(TileStatus.Paused, on.status("3")); assertEquals(listOf(Thumbnail(k3)), on.effects)
        assertEquals(listOf(k3), on.on(Tap(k3)).requested())
    }

    // M1: a first frame of an earlier attempt of the same tile does not end its turn.
    @Test fun aFirstFrameOfAnEarlierAttemptDoesNotEndTheTurn() {
        val issued = opened(*live("1", "2", "3", "4", "5")).feed("1") { PlaybackIssued(it.pending) }
        val (k1, k2) = issued.key("1") to issued.key("2")
        val earlier = issued.machine("1").attempt
        val away = issued.on(Page(1)).on(Page(0)).feed("1") { PlaybackIssued(it.pending) }
        assertEquals(k1, away.state.starting)
        away.unchanged(FrameDrawn(k1, earlier, 1920, 1080))
        assertEquals(listOf(k2), away.drawn("1").requested())
        val alone = opened(entry("1")).feed("1") { PlaybackIssued(it.pending) }
        val reconnected = alone.feed("1") { Lost(it.attempt) }.feed("1") { TimerFired(it.pending) }.feed("1") { PlaybackIssued(it.pending) }
        assertEquals(k1, reconnected.state.starting)
        reconnected.unchanged(FrameDrawn(k1, alone.machine("1").attempt, 1920, 1080))
        assertNull(reconnected.drawn("1").state.starting)
    }

    // M2: a read that finds several stopped streams live again restarts them one at a time.
    @Test fun aReadThatRevivesSeveralStreamsRestartsThemInTurn() {
        val stopped = listOf("1", "2", "3").fold(opened(*live("1", "2", "3"))) { s, id ->
            s.feed(id) { PlaybackIssued(it.pending) }.feed(id) { WhepRejected(it.attempt, 404, false) }.let { it.on(StartTimedOut(it.key(id), it.state.seq)) }
        }
        val (k1, k2, k3) = listOf("1", "2", "3").map { stopped.key(it) }
        val read = stopped.read(*live("1", "2", "3"), at = 10_000)
        assertEquals(listOf(Tile(k1, RequestPlayback(read.machine("1").pending)), StartTimer(k1, 4, 3_000)), read.effects)
        assertTrue(listOf("2", "3").all { read.machine(it).phase is PreviewPhase.Stopped })
        val second = read.feed("1") { PlaybackIssued(it.pending) }.drawn("1")
        assertEquals(listOf(Tile(k2, RequestPlayback(second.machine("2").pending)), StartTimer(k2, 5, 3_000)), second.effects)
        val third = second.on(StartTimedOut(k2, 5))
        assertEquals(listOf(Tile(k3, RequestPlayback(third.machine("3").pending)), StartTimer(k3, 6, 3_000)), third.effects)
    }

    // M2: after a loss shared by the page, the reconnect timers fire together and the tiles reconnect one at a time.
    @Test fun reconnectsAfterASharedLossTakeTurns() {
        val four = fourPlaying()
        val keys = listOf("1", "2", "3", "4").map { four.key(it) }
        val lost = listOf("1", "2", "3", "4").fold(four) { s, id -> s.feed(id) { Lost(it.attempt) } }
        val first = lost.feed("1") { TimerFired(it.pending) }
        assertEquals(listOf(Tile(keys[0], RequestPlayback(first.machine("1").pending)), StartTimer(keys[0], 5, 3_000)), first.effects)
        val waiting = listOf("2", "3", "4").fold(first) { s, id -> s.feed(id) { TimerFired(it.pending) }.also { assertEquals(emptyList(), it.effects, id) } }
        assertEquals(List(3) { PreviewPhase.Reconnecting(1, 1_000) }, listOf("2", "3", "4").map { waiting.machine(it).phase })
        val second = waiting.feed("1") { PlaybackIssued(it.pending) }.drawn("1")
        assertEquals(listOf(Tile(keys[1], RequestPlayback(second.machine("2").pending)), StartTimer(keys[1], 6, 3_000)), second.effects)
        val third = second.on(StartTimedOut(keys[1], 6))
        assertEquals(listOf(Tile(keys[2], RequestPlayback(third.machine("3").pending)), StartTimer(keys[2], 7, 3_000)), third.effects)
    }

    // Ruling N1 (b): restarts and first starts share one first-come line (it replaces M2's "a waiting restart goes first").
    @Test fun restartsAndFirstStartsTakeTheTurnFirstComeFirstServed() {
        val s = opened(*live("1", "2", "3")).playing("1")
        val (k1, k2, k3) = listOf("1", "2", "3").map { s.key(it) }
        val waits = s.feed("1") { Lost(it.attempt) }.feed("1") { TimerFired(it.pending) }
        assertEquals(emptyList(), waits.effects); assertEquals(k2, waits.state.starting)
        val next = waits.feed("2") { PlaybackIssued(it.pending) }.drawn("2")
        assertEquals(listOf(k3), next.requested()); assertEquals(TileStatus.Live(PreviewPhase.Reconnecting(1, 1_000)), next.status("1"))
        assertEquals(listOf(k1), next.feed("3") { PlaybackIssued(it.pending) }.drawn("3").requested())
    }

    // M2: a revived stream that waits for the turn rechecks the limit at its turn; a tap took the last place meanwhile. Since ruling N1 (a) a
    // stopped tile no longer holds the turn, so here tile 5 holds it while it connects (before: while stopped).
    @Test fun aRevivedStreamThatFindsThePageFullAtItsTurnIsPaused() {
        val stopped = opened(*live("1", "2", "3", "4", "5"), perPage = 9).feed("1") { PlaybackIssued(it.pending) }.feed("1") { WhepRejected(it.attempt, 404, false) }
        val playing = stopped.playing("2").playing("3").playing("4")
        val fused = playing.on(Overloaded(0)).feed("3") { Unavailable(it.attempt) }
        val (k1, k4, k5) = listOf("1", "4", "5").map { fused.key(it) }
        assertEquals(TileStatus.Paused, fused.status("4")); assertEquals(3, fused.state.limit); assertEquals(k5, fused.state.starting)
        assertEquals(TileStatus.Live(PreviewPhase.Connecting(0)), fused.status("5"))
        val read = fused.read(*live("1", "2", "3", "4", "5"), at = 10_000)
        assertTrue(read.tile("1").waiting); assertTrue(read.effects.isEmpty())
        val tapped = read.on(Tap(k4))
        assertEquals(listOf(k4), tapped.requested()); assertEquals(k4, tapped.state.starting)
        val turn = tapped.feed("4") { PlaybackIssued(it.pending) }.drawn("4")
        assertEquals(listOf(Tile(k1, StopWhep), Thumbnail(k1)), turn.effects); assertEquals(TileStatus.Paused, turn.status("1"))
        assertFalse(turn.tile("1").waiting)
    }

    // M3: the fuse pauses a playing tile before one that connects or reconnects, but not the only playing tile.
    @Test fun theFusePausesAPlayingTileBeforeOneThatIsNotPlaying() {
        val reconnecting = fourPlaying().feed("4") { Lost(it.attempt) }.on(Overloaded(0))
        assertEquals(TileStatus.Paused, reconnecting.status("3")); assertEquals(TileStatus.Live(PreviewPhase.Reconnecting(1, 1_000)), reconnecting.status("4"))
        val connecting = opened(*live("1", "2", "3")).playing("1").playing("2").heard("1").on(Overloaded(0))
        assertEquals(TileStatus.Paused, connecting.status("2")); assertEquals(TileStatus.Live(PreviewPhase.Connecting(0)), connecting.status("3"))
        val onePlaying = opened(*live("1", "2")).playing("1").playing("2").feed("2") { Lost(it.attempt) }.on(Overloaded(0))
        assertEquals(playingPhase, onePlaying.status("1")); assertEquals(TileStatus.Paused, onePlaying.status("2"))
        // Ruling N2, the re-review's sequence: the only playing tile stays when the other running tile is the sound tile, reconnecting
        val soundReconnects = opened(*live("1", "2")).playing("1").playing("2").heard("1").feed("1") { Lost(it.attempt) }
        val decided = soundReconnects.on(Overloaded(0))
        assertEquals(listOf(ResetLoad), decided.effects); assertEquals(playingPhase, decided.status("2")); assertNull(decided.state.limit)
    }

    // M4: a tap at the limit always starts the tapped tile; the sound tile goes only when it is the one other tile running.
    @Test fun aTapAtTheLimitAlwaysStartsTheTappedTile() {
        val heard = opened(*live("1", "2")).playing("1").playing("2").heard("1").on(Overloaded(0))
        assertEquals(TileStatus.Paused, heard.status("2")); assertEquals(1, heard.state.limit)
        val (k1, k2) = heard.key("1") to heard.key("2")
        val t = heard.on(Tap(k2))
        assertEquals(
            listOf(Tile(k1, StopWhep), Sound(null), Thumbnail(k1), Tile(k2, RequestPlayback(t.machine("2").pending)), StartTimer(k2, 3, 3_000), ResetLoad), t.effects
        )
        assertNull(t.state.sound); assertEquals(TileStatus.Paused, t.status("1"))
        val three = opened(*live("1", "2", "3")).playing("1").playing("2").playing("3").heard("2").on(Overloaded(0))
        assertEquals(TileStatus.Paused, three.status("3")); assertEquals(2, three.state.limit)
        val tapped = three.on(Tap(three.key("3")))
        assertEquals(TileStatus.Paused, tapped.status("1")); assertEquals(three.key("2"), tapped.state.sound); assertEquals(listOf(three.key("3")), tapped.requested())
    }

    // Spec 5.5: two taps in a row at limit 2 each pause the earliest started tile without sound, so the two tapped tiles end up running.
    @Test fun twoTapsInARowAtTheLimitPauseTheTwoEarliestStartedTiles() {
        val two = fourPlaying().on(Overloaded(0)).on(Overloaded(1))
        val (k1, k2, k3, k4) = listOf("1", "2", "3", "4").map { two.key(it) }
        assertEquals(2, two.state.limit); assertEquals(listOf(TileStatus.Paused, TileStatus.Paused), listOf("3", "4").map { two.status(it) })
        val first = two.on(Tap(k3))
        assertEquals(listOf(Tile(k1, StopWhep), Thumbnail(k1), Tile(k3, RequestPlayback(first.machine("3").pending)), StartTimer(k3, 5, 3_000), ResetLoad), first.effects)
        val second = first.on(Tap(k4))
        assertEquals(listOf(Tile(k2, StopWhep), Thumbnail(k2), Tile(k4, RequestPlayback(second.machine("4").pending)), StartTimer(k4, 6, 3_000), ResetLoad), second.effects)
        assertEquals(listOf(TileStatus.Paused, TileStatus.Paused), listOf("1", "2").map { second.status(it) })
        assertTrue(listOf("3", "4").all { second.tile(it).machine != null }); assertEquals(2, second.state.limit)
    }

    // M5: a paused or failed tile comes back as it was after its access returns, also with a place free; one pushed off the page stays paused.
    @Test fun aPausedOrFailedTileComesBackAsItWasAfterItsAccessReturns() {
        val free = opened(*live("1", "2", "3")).playing("1").playing("2").playing("3").on(Overloaded(0)).feed("1") { Unavailable(it.attempt) }
        val k3 = free.key("3")
        val denied = free.read(entry("1"), entry("2"), entry("3", accessible = false))
        assertEquals(TileStatus.NoAccess, denied.status("3"))
        val allowed = denied.read(*live("1", "2", "3"))
        assertEquals(TileStatus.Paused, allowed.status("3")); assertEquals(listOf(Thumbnail(k3)), allowed.effects)
        val failed = opened(entry("1")).feed("1") { PlaybackUnusable(it.pending) }.read(entry("1", accessible = false)).read(entry("1"))
        assertEquals(TileStatus.Failed(CloseMessage.UnsupportedAddress), failed.status("1")); assertEquals(emptyList(), failed.requested())
        val five = opened(*live("1", "2", "3", "4", "5")).playing("1").playing("2").playing("3").playing("4").on(Overloaded(0))
        assertEquals(TileStatus.Paused, five.status("4"))
        val away = five.read(*live("1", "2", "3", "5", "4"))
        assertEquals(TileStatus.Paused, away.status("4"))
        val returned = away.read(*live("1", "2", "3", "4", "5"))
        assertEquals(TileStatus.Paused, returned.status("4")); assertEquals(emptyList(), returned.requested())
    }

    // Ruling on decision 6: a paused or failed tile whose stream went to the floating window comes back as it was, never queued.
    @Test fun aPausedOrFailedTileWhoseStreamWentToTheWindowComesBackAsItWas() {
        val free = opened(*live("1", "2", "3")).playing("1").playing("2").playing("3").on(Overloaded(0)).feed("1") { Unavailable(it.attempt) }
        val (k1, k3) = free.key("1") to free.key("3")
        val inWindow = free.on(Single(SinglePreview("3", true)))
        assertEquals(TileStatus.InWindow, inWindow.status("3"))
        val back = inWindow.on(Single(SinglePreview(null, false)))
        assertEquals(TileStatus.Paused, back.status("3")); assertEquals(listOf(Thumbnail(k3)), back.effects)
        val failedBack = free.on(Single(SinglePreview("1", true))).on(Single(SinglePreview(null, false)))
        assertEquals(TileStatus.Failed(CloseMessage.PlayerUnavailable), failedBack.status("1")); assertEquals(emptyList(), failedBack.requested())
        val stoppedMeanwhile = inWindow.read(entry("1"), entry("2"), entry("3", online = false, stop = "device_stop"))
        assertEquals(TileStatus.InWindow, stoppedMeanwhile.status("3"))
        val stoppedBack = stoppedMeanwhile.on(Single(SinglePreview(null, false)))
        assertEquals(TileStatus.Offline(StopReasonText.DEVICE_STOP), stoppedBack.status("3")); assertEquals(emptyList(), stoppedBack.requested())
        assertEquals(TileStatus.Paused, stoppedBack.read(*live("1", "2", "3")).status("3"))
        assertEquals(TileStatus.Failed(CloseMessage.PlayerUnavailable), back.status("1")); assertTrue(listOf(k1, k3).none { it in back.requested() })
    }

    // Ruling N1, the re-review's 3×3 sequence: streams 1-4 fail every playback 200 ms after the request; tiles 5-9 still get their first
    // request within (9 - 1) × 3 s.
    @Test fun fourTilesThatKeepFailingDoNotKeepTheRestOfAThreeByThreePageWaiting() {
        val page = opened(*small(*(1..9).map { "$it" }.toTypedArray()), perPage = 9)
        val failingKeys = (1..4).map { page.key("$it") }.toSet()
        val driven = Driven(page) { key, effect, atMs -> if (key in failingKeys) failing(key, effect, atMs) else healthy(key, effect, atMs, width = 756, height = 378) }
        driven.runUntil(120_000)
        (5..9).forEach { id ->
            val first = driven.requestedAt[page.key("$id")]?.first() ?: fail("tile $id never asked for its playback")
            assertTrue(first <= 8 * GridMachine.START_TIMEOUT_MS, "tile $id first asked at $first ms")
        }
        assertTrue(failingKeys.all { (driven.requestedAt[it]?.size ?: 0) > 3 }, "${driven.requestedAt}")
    }

    // Ruling N1: after a loss shared by a 3×3 page, every tile asks for its playback again within 1 s + (9 - 1) × 3 s, even when no first
    // frame ends a turn early; with first frames, sooner.
    @Test fun aSharedLossOnAThreeByThreePageReconnectsEveryTileWithinTheBound() {
        val ids = (1..9).map { "$it" }
        val nine = ids.fold(opened(*small(*ids.toTypedArray()), perPage = 9)) { s, id -> s.playing(id) }
        listOf(false to 1_000L + 8 * GridMachine.START_TIMEOUT_MS, true to 1_000L + 8 * 800L).forEach { (frames, bound) ->
            val driven = Driven(nine) { key, effect, atMs -> healthy(key, effect, atMs, frames, width = 756, height = 378) }
            ids.forEach { id -> driven.at(0, Machine(nine.key(id), Lost(nine.machine(id).attempt))) }
            driven.runUntil(60_000)
            val again = ids.map { id -> driven.requestedAt[nine.key(id)]?.firstOrNull { it > 0 } ?: fail("tile $id never asked again (frames $frames)") }
            assertTrue(again.max() <= bound, "frames $frames: $again")
            assertEquals(again.sorted(), again, "frames $frames: $again")
        }
    }

    // Final review A.M1: frames received whole and never decoded are a stream no decoder of the phone takes: the tile pauses and the page
    // keeps its limit, so the tiles still waiting start. Frames dropped beside decoding tiles lower the limit, as before.
    @Test fun aStreamNoDecoderTakesPausesItsTileAndLeavesThePagesLimit() {
        val ids = (1..9).map { "$it" }.toTypedArray()
        val six = (1..6).fold(opened(*small(*ids), perPage = 9)) { s, i -> s.firstFrame("$i") }
        val whole = six.on(NoDecoder(six.key("1"), six.machine("1").attempt, dropped = false))
        assertEquals(TileStatus.Paused, whole.status("1"))
        assertNull(whole.state.limit)
        val rest = (7..9).fold(whole) { s, i -> s.firstFrame("$i") }
        (7..9).forEach { assertTrue(rest.status("$it") is TileStatus.Live, "tile $it") }

        val dropped = six.on(NoDecoder(six.key("1"), six.machine("1").attempt, dropped = true)).firstFrame("7")
        assertEquals(6, dropped.state.limit)
        listOf("8", "9").forEach { assertEquals(TileStatus.Paused, dropped.status(it), "tile $it") }
    }

    // Final review A.M4: the single preview "Window" opened takes the hand-over when it is on full screen, in the window or gone, also while
    // the app is away and the screen sends nothing.
    @Test fun theSinglePreviewEndsTheHandOverWhereverItGoes() {
        val playing = opened(*live("1", "2")).playing("1")
        val away = playing.handOver("1").on(Foreground(false))
        assertTrue(away.state.handedOver)

        val window = away.on(Single(SinglePreview("1", false, fullScreen = true))).on(Single(SinglePreview("1", true, 1920, 1080)))
        assertFalse(window.state.handedOver)
        assertTrue(window.on(Foreground(true)).state.active)
        assertFalse(away.on(Single(SinglePreview("1", true))).state.handedOver)
        assertFalse(away.on(Single(SinglePreview("1", false, fullScreen = true))).state.handedOver)
        assertFalse(away.on(Single(SinglePreview("1", false, fullScreen = true))).on(Single(SinglePreview(null, false))).state.handedOver)
        assertTrue(away.on(Single(SinglePreview(null, false))).state.handedOver)
    }

    // Re-review R2: a window that was open before "Window" and is emitted again (its first frame, a new size) is not the handed stream going
    // to the window: the grid stays handed over, reads and starts nothing, until the handed stream's full screen takes over.
    @Test fun aWindowAlreadyOpenAndEmittedAgainKeepsTheHandOver() {
        val windowed = opened(*live("1", "2")).on(Single(SinglePreview("2", true))).playing("1")
        assertEquals(TileStatus.InWindow, windowed.status("2"))
        val tapped = windowed.handOver("1")
        assertTrue(tapped.state.handedOver)

        listOf(SinglePreview("2", true, 1920, 1080), SinglePreview("2", true, 1280, 720)).forEach { again ->
            val emitted = tapped.on(Single(again))
            assertTrue(emitted.state.handedOver, "$again")
            assertFalse(emitted.state.active, "$again")
            assertFalse(emitted.state.awaitingRead, "$again")
            assertEquals(emptyList(), emitted.effects, "$again")
        }
        val full = tapped.on(Single(SinglePreview("2", true, 1920, 1080))).on(Single(SinglePreview("1", false, fullScreen = true)))
        assertFalse(full.state.handedOver); assertFalse(full.state.active)
    }

    // Final review A.M3: the single preview going to full screen covers the grid in the same step: its stream's tile, back from "in the
    // window", does not start, and the grid lets go. When the full screen goes, the grid waits for the read that follows.
    @Test fun theSinglePreviewsFullScreenCoversTheGridInItsOwnStep() {
        val windowed = step(step(GridMachine.open("v1", "Akcja Odra", 4, after = null), Foreground(true)).state, Single(SinglePreview("1", true)))
            .let { step(it.state, Read(0, "Akcja Odra", live("1", "2").toList())) }
        assertEquals(TileStatus.InWindow, windowed.status("1"))
        assertTrue(windowed.status("2") is TileStatus.Live)

        val full = windowed.on(Single(SinglePreview("1", false, fullScreen = true)))
        assertFalse(full.state.active)
        assertTrue(full.requested().isEmpty())
        assertTrue(ReleasePlayer in full.effects)
        assertEquals(TileStatus.Queued, full.status("1"))

        val back = full.on(Single(SinglePreview(null, false)))
        assertTrue(back.state.active)
        assertTrue(back.requested().isEmpty())
        assertEquals(listOf(back.key("1")), back.read(*live("1", "2")).requested())
    }

    // Final review A.M5: a grid back on screen starts nothing before the read that follows, so a stream that stopped meanwhile is not asked
    // for; a failed read lets the line go on with what was known. The same after a cover.
    @Test fun aGridBackOnScreenStartsOnlyAfterTheFreshRead() {
        val played = opened(*live("1", "2")).playing("1").playing("2")
        val back = played.on(Foreground(false)).on(Foreground(true))
        assertTrue(back.state.active)
        assertTrue(back.requested().isEmpty())
        val read = back.read(entry("1", online = false), entry("2"))
        assertEquals(listOf(read.key("2")), read.requested())
        assertEquals(listOf(back.key("1")), back.on(ReadFailed(0, network())).requested())

        val uncovered = played.on(Covered(true)).on(Covered(false))
        assertTrue(uncovered.requested().isEmpty())
        assertEquals(listOf(uncovered.key("1")), uncovered.read(*live("1", "2")).requested())
    }
}
