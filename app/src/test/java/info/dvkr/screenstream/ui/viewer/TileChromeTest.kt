package info.dvkr.screenstream.ui.viewer

import info.dvkr.screenstream.viewer.grid.GridPages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A tile's overlays fit its cell on the screens the grid runs on: the name row and the sound button side by side, the progress and the
 * state's lines below them. Areas are the grid's, under its bar and inside the system bars, in dp. The name itself never wraps (one line,
 * ellipsized: `GridTileView`); here, that it keeps a usable width.
 */
class TileChromeTest {

    private data class Screen(val name: String, val width: Float, val height: Float, val smallestWidth: Int)

    private val screens = listOf(
        Screen("phone portrait", 360F, 672F, 360),
        Screen("phone landscape", 752F, 280F, 360),
        Screen("small phone portrait", 320F, 440F, 320),
        Screen("small phone landscape", 520F, 240F, 320),
        Screen("DJI RC landscape", 731F, 331F, 411),
        Screen("tablet portrait", 600F, 832F, 600),
        Screen("tablet landscape", 912F, 520F, 600)
    )

    // The name row and the state block are one column, so they cannot overlap; here, that the state keeps at least one line below the name
    // at every font scale, and the name keeps a usable width beside the sound control's box.
    @Test fun everyTileOfEveryPageHoldsItsNameSoundAndStateAtEveryFontScale() {
        var cells = 0
        listOf(1F, 1.3F, 2F).forEach { scale ->
            screens.forEach { screen ->
                val perPage = GridPages.tilesPerPage(screen.smallestWidth)
                (1..perPage).forEach { count ->
                    val (width, height) = TileChrome.cell(screen.width, screen.height, count)
                    val chrome = TileChrome.of(width, height, scale)
                    val lines = chrome.textLines(height, scale)
                    val needed = chrome.neededHeightDp(height, scale)
                    assertTrue(lines >= 1 && needed <= height, "${screen.name}, $count tiles, ×$scale: $chrome, $lines lines need $needed dp of $height")
                    val name = width - 2 * chrome.edgeDp - TileTaps.SOUND_BOX_DP
                    assertTrue(name >= 96, "${screen.name}, $count tiles: $name dp for the name")
                    cells++
                }
            }
        }
        assertEquals(3 * (4 * 5 + 9 * 2), cells)
    }

    @Test fun aLargerFontGetsTheCompactOverlaysAndFewerLines() {
        assertEquals(TileChrome.REGULAR, TileChrome.of(365.5F, 165.5F, 1F))
        assertEquals(TileChrome.COMPACT, TileChrome.of(365.5F, 165.5F, 2F))
        assertEquals(3, TileChrome.REGULAR.textLines(336F, 1F))
        assertEquals(1, TileChrome.COMPACT.textLines(120F, 2F))
        assertTrue(TileChrome.REGULAR.pillHeightDp(2F) > TileChrome.REGULAR.pillHeightDp(1F))
    }

    @Test fun smallCellsGetTheCompactOverlays() {
        assertEquals(TileChrome.COMPACT, TileChrome.of(260F, 120F, 1F))
        assertEquals(TileChrome.COMPACT, TileChrome.of(160F, 220F, 1F))
        assertEquals(TileChrome.COMPACT, TileChrome.of(376F, 140F, 1F))
        assertEquals(TileChrome.REGULAR, TileChrome.of(304F, 173F, 1F))
        assertEquals(TileChrome.COMPACT, TileChrome.of(168F, 159F, 1F))
        assertEquals(TileChrome.REGULAR, TileChrome.of(168F, 160F, 1F))
    }

    @Test fun aCellIsItsShareOfThePageLaidOutLikeThePanel() {
        assertEquals(380F to 165.5F, TileChrome.cell(760F, 331F, 4))
        // Portrait: two streams one under the other.
        assertEquals(360F to 336F, TileChrome.cell(360F, 672F, 2))
        assertEquals(304F to 520F / 3, TileChrome.cell(912F, 520F, 7))
    }
}
