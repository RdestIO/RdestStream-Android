package info.dvkr.screenstream.ui.viewer

import kotlin.test.Test
import kotlin.test.assertEquals

/** Spec 10.3: the grid of a phone in landscape over the whole screen; who hides the system bars and who gives them back. */
class GridFullScreenTest {

    @Test fun onlyAPhoneInLandscapeShowsTheGridFullScreen() {
        val rows = listOf(
            Triple(360, true, true), Triple(360, false, false), Triple(599, true, true),
            Triple(600, true, false), Triple(600, false, false), Triple(800, true, false)
        )
        rows.forEach { (smallestWidthDp, landscape, expected) ->
            assertEquals(expected, GridFullScreen.of(smallestWidthDp, landscape, multiWindow = false), "sw=$smallestWidthDp landscape=$landscape")
        }
    }

    // Review M2: in split screen or a free-form window the orientation is the window's shape; the grid keeps its bar and the system bars.
    @Test fun aGridInAWindowOfSeveralIsNeverFullScreen() {
        listOf(360 to true, 360 to false, 599 to true, 800 to true).forEach { (smallestWidthDp, landscape) ->
            assertEquals(false, GridFullScreen.of(smallestWidthDp, landscape, multiWindow = true), "sw=$smallestWidthDp landscape=$landscape")
        }
    }

    @Test fun theGridHidesTheBarsOnlyWhileFullScreenAndUncovered() {
        assertEquals(true, GridFullScreen.hidesBars(fullScreen = true, covered = false, enlarged = false))
        assertEquals(false, GridFullScreen.hidesBars(fullScreen = true, covered = true, enlarged = false))
        assertEquals(false, GridFullScreen.hidesBars(fullScreen = false, covered = false, enlarged = false))
        assertEquals(false, GridFullScreen.hidesBars(fullScreen = false, covered = true, enlarged = false))
    }

    // Spec 10.4: the enlarged tile's full screen hides them itself, on phones and tablets, in either orientation.
    @Test fun anEnlargedTileLeavesTheBarsToItsFullScreen() {
        listOf(true, false).forEach { fullScreen ->
            listOf(true, false).forEach { covered -> assertEquals(false, GridFullScreen.hidesBars(fullScreen, covered, enlarged = true)) }
        }
    }

}
