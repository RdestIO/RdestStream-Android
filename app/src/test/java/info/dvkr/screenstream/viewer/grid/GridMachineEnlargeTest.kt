package info.dvkr.screenstream.viewer.grid

import info.dvkr.screenstream.viewer.PreviewEffect.StopWhep
import info.dvkr.screenstream.viewer.PreviewInput.Lost
import info.dvkr.screenstream.viewer.PreviewInput.PlaybackIssued
import info.dvkr.screenstream.viewer.PreviewInput.TimerFired
import info.dvkr.screenstream.viewer.PreviewInput.WhepRejected
import info.dvkr.screenstream.viewer.PreviewPhase
import info.dvkr.screenstream.viewer.StopReasonText
import info.dvkr.screenstream.viewer.grid.GridEffect.End
import info.dvkr.screenstream.viewer.grid.GridEffect.OpenSingle
import info.dvkr.screenstream.viewer.grid.GridEffect.ReleasePlayer
import info.dvkr.screenstream.viewer.grid.GridEffect.Tile
import info.dvkr.screenstream.viewer.grid.GridInput.Back
import info.dvkr.screenstream.viewer.grid.GridInput.Covered
import info.dvkr.screenstream.viewer.grid.GridInput.Foreground
import info.dvkr.screenstream.viewer.grid.GridInput.Overloaded
import info.dvkr.screenstream.viewer.grid.GridInput.Page
import info.dvkr.screenstream.viewer.grid.GridInput.Shrink
import info.dvkr.screenstream.viewer.grid.GridInput.Single
import info.dvkr.screenstream.viewer.grid.GridInput.Tap
import info.dvkr.screenstream.viewer.grid.GridInput.Window
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Spec 10.4: a tap on a playing tile enlarges it inside the grid, on the same connection; "Window" hands it over to the window. */
class GridMachineEnlargeTest {

    private fun GridStep.enlarged(id: String): GridStep = on(Tap(key(id))).also { assertEquals(key(id), it.state.enlarged) }

    @Test fun aTapOnAPlayingTileEnlargesItAndEveryTileKeepsPlaying() {
        val s = fourPlaying()
        val t = s.on(Tap(s.key("2")))
        assertEquals(s.key("2"), t.state.enlarged)
        assertEquals(emptyList(), t.effects)
        assertEquals(s.state.copy(enlarged = s.key("2")), t.state)
        assertTrue(t.state.active); assertFalse(t.state.handedOver)
    }

    @Test fun anyTapOnTheEnlargedTileGoesBackToTheGridAndStartsNothing() {
        val s = fourPlaying().enlarged("1")
        val back = s.on(Tap(s.key("1")))
        assertNull(back.state.enlarged); assertEquals(emptyList(), back.effects)
        assertEquals(s.state.copy(enlarged = null), back.state)

        // Paused by the fuse while enlarged: it stays enlarged and shows its state; a tap goes back without playing it.
        val two = opened(*live("1", "2")).playing("1").playing("2").enlarged("2")
        val paused = two.on(Overloaded(two.state.window))
        assertEquals(TileStatus.Paused, paused.status("2")); assertEquals(two.key("2"), paused.state.enlarged)
        val tapped = paused.on(Tap(paused.key("2")))
        assertNull(tapped.state.enlarged); assertEquals(emptyList(), tapped.requested()); assertEquals(TileStatus.Paused, tapped.status("2"))
        // Its stream stops while it is paused and enlarged: it shows why, still enlarged.
        val stopped = paused.read(entry("1"), entry("2", online = false, stop = "device_stop"))
        assertEquals(TileStatus.Offline(StopReasonText.DEVICE_STOP), stopped.status("2")); assertEquals(two.key("2"), stopped.state.enlarged)
    }

    // The connection lost, then the stream gone at the restart: the tile reconnects, then waits for its stream, enlarged throughout.
    @Test fun anEnlargedTileThatStopsPlayingStaysEnlargedShowingItsState() {
        val s = opened(*live("1", "2")).playing("1").playing("2").enlarged("1")
        val k1 = s.key("1")
        val lost = s.feed("1") { Lost(it.attempt) }
        assertTrue(lost.status("1").let { it is TileStatus.Live && it.phase is PreviewPhase.Reconnecting }); assertEquals(k1, lost.state.enlarged)
        val restarted = lost.feed("1") { TimerFired(it.pending) }
        assertEquals(listOf(k1), restarted.requested())
        val stopped = restarted.feed("1") { PlaybackIssued(it.pending) }.feed("1") { WhepRejected(it.attempt, 404, false) }
        assertTrue(stopped.status("1").let { it is TileStatus.Live && it.phase is PreviewPhase.Stopped }); assertEquals(k1, stopped.state.enlarged)
        assertNull(stopped.on(Tap(k1)).state.enlarged)
    }

    @Test fun otherTilesTakeNoTapWhileOneIsEnlarged() {
        val two = opened(*live("1", "2", "3")).playing("1").playing("2").on(Overloaded(0)).playing("3")
        val s = two.enlarged("1")
        listOf("2", "3").forEach { s.unchanged(Tap(s.key(it))) }
        assertEquals(TileStatus.Paused, s.status("2"))
    }

    // Spec 9 and 10.4: a paused tile starts on a tap as before, without being enlarged.
    @Test fun aTapOnAPausedTileStartsItWithoutEnlargingIt() {
        val s = opened(*live("1", "2", "3")).playing("1").playing("2").on(Overloaded(0))
        val tapped = s.on(Tap(s.key("2")))
        assertEquals(listOf(s.key("2")), tapped.requested()); assertNull(tapped.state.enlarged)
    }

    @Test fun pagingIsOffWhileATileIsEnlarged() {
        val s = opened(*live("1", "2", "3", "4", "5", "6")).playing("1").enlarged("1")
        s.unchanged(Page(1))
        assertEquals(1, s.on(Back).on(Page(1)).state.page)
    }

    @Test fun backShrinksAnEnlargedTileAndOtherwiseClosesTheGrid() {
        val s = fourPlaying().enlarged("3")
        val back = s.on(Back)
        assertEquals(s.state.copy(enlarged = null), back.state); assertEquals(emptyList(), back.effects)
        val closed = back.on(Back)
        assertEquals(GridEnd.CLOSED, closed.state.ended); assertEquals(End(GridEnd.CLOSED), closed.effects.last())
    }

    // Another full screen (the single preview's, the grabber's) takes the enlarged tile's place.
    @Test fun aShrinkGoesBackToTheGridAndNothingElse() {
        val s = fourPlaying().enlarged("1")
        val shrunk = s.on(Shrink)
        assertEquals(s.state.copy(enlarged = null), shrunk.state); assertEquals(emptyList(), shrunk.effects)
        shrunk.unchanged(Shrink)
    }

    @Test fun theEnlargedTileGoesWhenItLeavesThePageOrACoverComes() {
        val s = opened(*live("1", "2", "3", "4", "5")).playing("1").playing("2").enlarged("2")
        assertNull(s.read(*live("1", "3", "4", "5")).state.enlarged, "removed from the view")
        assertNull(s.read(*live("3", "4", "5", "1", "2")).state.enlarged, "moved to the next page")
        assertEquals(s.key("2"), s.read(*live("2", "1", "3", "4", "5")).state.enlarged, "moved on its page")
        assertNull(s.on(Covered(true)).state.enlarged, "covered")
        // The app away and back, the activity recreated: still enlarged.
        assertEquals(s.key("2"), s.on(Foreground(false)).on(Foreground(true)).state.enlarged)
    }

    @Test fun windowButtonHandsTheEnlargedTileOverToTheSinglePreview() {
        val s = opened(*live("1", "2", "3")).playing("1").playing("2").enlarged("1")
        val (k1, k2, k3) = listOf("1", "2", "3").map { s.key(it) }
        val t = s.on(Window(k1))
        assertEquals(
            listOf(Tile(k1, StopWhep), Tile(k2, StopWhep), Tile(k3, StopWhep), ReleasePlayer, OpenSingle(entry("1").toViewerStream())),
            t.effects
        )
        assertTrue(t.state.handedOver); assertFalse(t.state.active)
        // Enlarged until the screen has left for the window.
        assertEquals(k1, t.state.enlarged)
        t.unchanged(Window(k1))
        fourPlaying().let { grid -> grid.unchanged(Window(grid.key("1"))) }
        s.unchanged(Window(k2))
    }

    // Reconnecting, waiting for its turn after the app was away, paused by the fuse: the single preview can play it. Without access, or
    // paused with its stream stopped: nothing to hand over.
    @Test fun windowButtonOnlyForAStreamThatCanPlay() {
        val s = opened(*live("1", "2")).playing("1").playing("2").enlarged("2")
        val k2 = s.key("2")
        val paused = s.on(Overloaded(s.state.window))
        val back = s.on(Foreground(false)).on(Foreground(true))
        listOf(s.feed("2") { Lost(it.attempt) }, back, paused).forEach { r ->
            assertEquals(k2, r.state.enlarged); assertTrue(r.state.active)
            assertEquals(OpenSingle(entry("2").toViewerStream()), r.on(Window(k2)).effects.last(), "${r.status("2")}")
        }
        assertEquals(TileStatus.Queued, back.status("2")); assertEquals(TileStatus.Paused, paused.status("2"))
        val offline = paused.read(entry("1"), entry("2", online = false))
        assertTrue(offline.status("2") is TileStatus.Offline); assertEquals(k2, offline.state.enlarged); offline.unchanged(Window(k2))
        val noAccess = s.read(entry("1"), entry("2", accessible = false))
        assertEquals(TileStatus.NoAccess, noAccess.status("2")); assertEquals(k2, noAccess.state.enlarged); noAccess.unchanged(Window(k2))
    }

    // Review M1: Home while "Window" waits for the release. Whether the window opens before or after the app goes away, the app comes back to
    // the grid with the tile in it ("In the window"), not to an enlarged "In the window" tile; in front, the screen leaves first and then shrinks it.
    @Test fun aTileHandedToTheWindowWhileTheAppIsAwayIsNoLongerEnlarged() {
        val s = opened(*live("1", "2")).playing("1").playing("2").enlarged("1")
        val k1 = s.key("1")
        val handed = s.on(Window(k1))
        val windowFirst = handed.on(Single(SinglePreview("1", true)))
        assertEquals(TileStatus.InWindow, windowFirst.status("1")); assertEquals(k1, windowFirst.state.enlarged)
        assertNull(windowFirst.on(Foreground(false)).state.enlarged)
        val awayFirst = handed.on(Foreground(false))
        assertEquals(k1, awayFirst.state.enlarged)
        val shown = awayFirst.on(Single(SinglePreview("1", true)))
        assertNull(shown.state.enlarged); assertEquals(TileStatus.InWindow, shown.status("1"))
        // Away without the window: still enlarged, as the app left it.
        assertEquals(k1, s.on(Foreground(false)).state.enlarged)
    }

    // Final review N2: back in the app on a page the budget cannot hold, the enlarged tile takes the first turn; the budget then leaves
    // another tile paused, not the one the user is watching.
    @Test fun backInTheAppTheEnlargedTileStartsFirst() {
        val two = opened(*fullHd("1", "2", "3", fps = 60.0)).playing("1").playing("2")
        val (k1, k2, k3) = listOf("1", "2", "3").map { two.key(it) }
        assertEquals(TileStatus.Paused, two.status("3"))
        val s = two.on(Tap(k3)).playing("3").enlarged("3")
        assertEquals(TileStatus.Paused, s.status("1"))

        val back = s.on(Foreground(false)).on(Foreground(true)).read(*fullHd("1", "2", "3", fps = 60.0))
        assertEquals(listOf(k3), back.requested()); assertEquals(k3, back.state.enlarged)
        val next = back.firstFrame("3")
        assertEquals(listOf(k1), next.requested())
        val full = next.firstFrame("1")
        assertEquals(TileStatus.Paused, full.status("2")); assertTrue(full.status("3") is TileStatus.Live)
        assertEquals(k3, full.state.enlarged)
        // Without an enlarged tile the page fills in its order, as before.
        val plain = s.on(Tap(k3)).on(Foreground(false)).on(Foreground(true)).read(*fullHd("1", "2", "3", fps = 60.0))
        assertEquals(listOf(k1), plain.requested())
    }

    // A window of another stream open beside the grid: the single preview the hand-over opens takes it over, and may reach the grid in
    // the window at once, without its full screen in between. The hand-over ends with it.
    @Test fun theHandOverEndsWhenItsStreamShowsInTheWindowAlsoWithoutItsFullScreen() {
        val windowed = opened(*live("1", "2", "3")).playing("1").on(Single(SinglePreview("2", true, 1920, 1080)))
        val handed = windowed.enlarged("1").on(Window(windowed.key("1")))
        assertTrue(handed.state.handedOver)
        assertTrue(handed.on(Single(SinglePreview("2", true, 1280, 720))).state.handedOver)
        val shown = handed.on(Single(SinglePreview("1", true)))
        assertFalse(shown.state.handedOver); assertEquals(TileStatus.InWindow, shown.status("1"))
    }
}
