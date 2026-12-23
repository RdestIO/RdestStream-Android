package info.dvkr.screenstream.ui.viewer

import info.dvkr.screenstream.viewer.grid.GridInput
import info.dvkr.screenstream.viewer.grid.GridMachine
import info.dvkr.screenstream.viewer.grid.GridState
import info.dvkr.screenstream.viewer.grid.GridStep
import info.dvkr.screenstream.viewer.grid.fourPlaying
import info.dvkr.screenstream.viewer.grid.key
import info.dvkr.screenstream.viewer.grid.live
import info.dvkr.screenstream.viewer.views.ViewStreamEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the grid screen sends the controller, event by event. The fake applies each command to the grid through [GridMachine], as the
 * controller does in place on the main thread, so the screen's decisions meet the machine's real state.
 */
class GridScreenLinkTest {

    private class FakeGrid : GridCommands {
        var grid: GridState? = null
        val calls = mutableListOf<String>()
        /** Whether the grid was active after each command. */
        val active = mutableListOf<Boolean?>()
        override val state: GridState? get() = grid

        override fun setForeground(foreground: Boolean) = command("foreground $foreground", GridInput.Foreground(foreground))
        override fun setCovered(covered: Boolean) = command("covered $covered", GridInput.Covered(covered))
        override fun setPerPage(perPage: Int) = command("perPage $perPage", GridInput.PerPage(perPage))
        override fun showPage(index: Int) = command("page $index", GridInput.Page(index))

        fun on(input: GridInput) {
            grid = grid?.let { GridMachine.next(it, input, 0).state }?.takeIf { it.ended == null }
        }

        private fun command(call: String, input: GridInput) {
            calls += call
            on(input)
            active += grid?.active
        }

        /** The list's tap: `open`, then the first read; no screen value reaches a new grid by itself. */
        fun open(perPage: Int = 4, vararg entries: ViewStreamEntry = live("1", "2", "3", "4", "5", "6")) {
            grid = GridMachine.open("v1", "Akcja Odra", perPage, after = grid)
            on(GridInput.Read(0, "Akcja Odra", entries.toList()))
        }
    }

    private val grid = FakeGrid()

    /**
     * The screen's first composition, in the order of its first apply: the started lifecycle with the cover and the page size, then the
     * effects that send them again, the pager at rest on its first page.
     */
    private fun GridScreenLink.composed(covered: Boolean = false, perPage: Int = 4, page: Int = 0) {
        started(covered, perPage)
        perPage(perPage)
        covered(covered)
        assertNull(pager(settled = page, scrolling = false))
    }

    private fun onScreen(): GridScreenLink = GridScreenLink(grid).also {
        grid.open()
        it.composed()
        grid.calls.clear()
    }

    @Test fun aGridOpenedFromTheListComesOnScreenAndConnects() {
        grid.open()
        assertFalse(grid.grid!!.active)
        GridScreenLink(grid).composed()
        assertEquals(listOf("foreground true"), grid.calls)
        assertTrue(grid.grid!!.active)
    }

    // Once the screen knows all three: the cover and the page size first, so a covered grid never connects, nor one at the old size.
    @Test fun aScreenWithAnotherPageSizeOrCoveredSaysSoAtOnce() {
        grid.open(perPage = 4)
        GridScreenLink(grid).composed(covered = true, perPage = 9)
        assertEquals(listOf("covered true", "perPage 9", "foreground true"), grid.calls)
        assertEquals(listOf<Boolean?>(false, false, false), grid.active)
        assertEquals(9, grid.grid!!.perPage)
    }

    @Test fun nothingIsSentBeforeTheScreenKnowsWhatItIs() {
        grid.open()
        grid.on(GridInput.Foreground(true))
        val link = GridScreenLink(grid)
        link.sync()
        assertNull(link.pager(settled = 0, scrolling = false))
        assertEquals(emptyList(), grid.calls)
    }

    @Test fun aSwipeSendsEachSettledPageOnceAndNoScrollFrame() {
        val link = onScreen()
        listOf(0 to true, 1 to true, 0 to true, 1 to true).forEach { (page, scrolling) -> assertNull(link.pager(page, scrolling)) }
        assertEquals(emptyList(), grid.calls)
        assertNull(link.pager(settled = 1, scrolling = false))
        assertNull(link.pager(settled = 1, scrolling = false))
        assertNull(link.pager(settled = 1, scrolling = true))
        assertNull(link.pager(settled = 1, scrolling = false))
        assertEquals(listOf("page 1"), grid.calls)
        assertEquals(1, grid.grid!!.page)
    }

    @Test fun aFastSwipeOnIsNotPulledBack() {
        grid.open(entries = live(*(1..12).map { "$it" }.toTypedArray()))
        val link = GridScreenLink(grid).apply { composed() }
        grid.calls.clear()
        assertNull(link.pager(settled = 1, scrolling = false))
        assertNull(link.pager(settled = 1, scrolling = true))
        assertNull(link.pager(settled = 2, scrolling = true))
        assertNull(link.pager(settled = 2, scrolling = false))
        assertEquals(listOf("page 1", "page 2"), grid.calls)
    }

    @Test fun theGridMovingItsPageMovesThePagerAndSendsNothingBack() {
        val link = onScreen()
        link.pager(settled = 1, scrolling = false)
        grid.calls.clear()
        // The view shrinks to one page while the pager rests on the second.
        grid.on(GridInput.Read(0, "Akcja Odra", live("1", "2").toList()))
        assertEquals(0, grid.grid!!.page)
        assertNull(link.pager(settled = 1, scrolling = true))
        assertEquals(0, link.pager(settled = 1, scrolling = false))
        assertNull(link.pager(settled = 0, scrolling = false))
        assertEquals(emptyList(), grid.calls)
    }

    @Test fun aPageTheGridCannotShowIsCorrectedOnThePager() {
        val link = onScreen()
        assertEquals(1, link.pager(settled = 5, scrolling = false))
        assertEquals(listOf("page 5"), grid.calls)
        assertNull(link.pager(settled = 1, scrolling = false))
        assertEquals(listOf("page 5"), grid.calls)
    }

    // The old screen stops with a configuration change and goes; the new one composes: no background/foreground toggle, so the grid
    // keeps its connections, and nothing is sent at all.
    @Test fun aRotationSendsNothing() {
        val link = onScreen()
        link.pager(settled = 1, scrolling = false)
        grid.calls.clear()
        link.stopped(changingConfigurations = true)
        GridScreenLink(grid).composed(page = 1)
        assertEquals(emptyList(), grid.calls)
        assertTrue(grid.grid!!.active)
        assertEquals(1, grid.grid!!.page)
    }

    // A rotation while the grid hands its place to the single preview must not take the place back (Covered(false) would).
    @Test fun aRotationDuringTheHandOverKeepsIt() {
        val playing: GridStep = fourPlaying()
        grid.grid = playing.state
        GridScreenLink(grid).composed()
        grid.calls.clear()
        grid.on(GridInput.Tap(playing.key("1")))
        grid.on(GridInput.Window(playing.key("1")))
        assertTrue(grid.grid!!.handedOver)
        GridScreenLink(grid).composed()
        assertEquals(emptyList(), grid.calls)
        assertTrue(grid.grid!!.handedOver)
        assertFalse(grid.grid!!.active)
        assertEquals(playing.key("1"), grid.grid!!.enlarged)
    }

    // Spec 10.4: the enlarged tile lives in the grid's state, so the activity the full screen's landscape relaunches shows it again.
    @Test fun aRotationKeepsTheEnlargedTileAndSendsNothing() {
        val playing: GridStep = fourPlaying()
        grid.grid = playing.state
        val link = GridScreenLink(grid).apply { composed() }
        grid.on(GridInput.Tap(playing.key("2")))
        grid.calls.clear()
        link.stopped(changingConfigurations = true)
        GridScreenLink(grid).composed()
        assertEquals(emptyList(), grid.calls)
        assertEquals(playing.key("2"), grid.grid!!.enlarged)
        assertTrue(grid.grid!!.active)
    }

    // Final review N3: "Window" after the overlay permission screen, the activity recreated meanwhile. In the new activity's first apply the
    // lifecycle replays ON_START to the link and then ON_RESUME to the permission request, which asks for the window, before any
    // LaunchedEffect runs: the grid is in front by then.
    @Test fun aRelaunchedActivityPutsTheGridInFrontBeforeItsFirstResume() {
        val playing: GridStep = fourPlaying()
        grid.grid = playing.state
        val k1 = playing.key("1")
        val old = GridScreenLink(grid).apply { composed() }
        grid.on(GridInput.Tap(k1))
        old.stopped(changingConfigurations = false)
        assertFalse(grid.grid!!.active)

        GridScreenLink(grid).started(covered = false, perPage = 4)
        assertTrue(grid.grid!!.active)
        grid.on(GridInput.Window(k1))
        assertTrue(grid.grid!!.handedOver)
    }

    @Test fun theAppGoingToTheBackgroundAndBack() {
        val link = onScreen()
        link.stopped(changingConfigurations = false)
        assertFalse(grid.grid!!.active)
        link.started(covered = false, perPage = 4)
        assertEquals(listOf("foreground false", "foreground true"), grid.calls)
        assertTrue(grid.grid!!.active)
    }

    // Final review A.M3: a full screen opened while the app was away (from a notification): back, the screen has not composed it yet, so
    // it takes the current value; the grid is covered before it is in the foreground and never wakes for a frame.
    @Test fun aFullScreenOpenedWhileTheAppWasAwayCoversTheGridBeforeItComesBack() {
        val link = onScreen()
        link.stopped(changingConfigurations = false)
        grid.calls.clear()
        grid.active.clear()
        link.started(covered = true, perPage = 4)
        assertEquals(listOf("covered true", "foreground true"), grid.calls)
        assertTrue(grid.active.none { it == true }, "${grid.active}")
        link.covered(true)
        assertEquals(2, grid.calls.size)
    }

    @Test fun theSinglePreviewOnFullScreenCoversTheGridUntilItGoes() {
        val link = onScreen()
        link.covered(true)
        link.covered(true)
        assertFalse(grid.grid!!.active)
        link.covered(false)
        assertEquals(listOf("covered true", "covered false"), grid.calls)
        assertTrue(grid.grid!!.active)
    }

    // A grid opened over another arrives without a frame of no grid between them: it starts in the background, and the screen puts it on
    // screen with its values when the state changes.
    @Test fun aGridOpenedOverAnotherGetsTheScreensValues() {
        val link = onScreen()
        link.covered(true)
        grid.calls.clear()
        grid.open(perPage = 9)
        assertFalse(grid.grid!!.foreground)
        link.sync()
        assertEquals(listOf("covered true", "perPage 4", "foreground true"), grid.calls)
        assertEquals(listOf<Boolean?>(false, false, false), grid.active.takeLast(3))
        assertTrue(grid.grid!!.foreground)
        assertEquals(4, grid.grid!!.perPage)
    }

    // The view deleted elsewhere, a logout, a back press: the controller ends the grid, and the screen sends nothing to a grid that is gone.
    @Test fun aGridThatEndedGetsNothing() {
        listOf(GridInput.Gone, GridInput.Close).forEach { end ->
            val link = onScreen()
            grid.on(end)
            assertNull(grid.grid)
            link.sync()
            link.started(covered = false, perPage = 4)
            link.covered(true)
            link.stopped(changingConfigurations = false)
            assertNull(link.pager(settled = 1, scrolling = false))
            assertEquals(emptyList(), grid.calls, "$end")
        }
    }
}
