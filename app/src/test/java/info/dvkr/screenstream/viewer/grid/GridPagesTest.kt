package info.dvkr.screenstream.viewer.grid

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GridPagesTest {

    @Test fun theShortestSideDecidesTheTilesPerPage() = assertEquals(listOf(4, 4, 9, 9), listOf(360, 599, 600, 800).map(GridPages::tilesPerPage))

    @Test fun aPartPageIsLaidOutLikeThePanel() = assertEquals(
        listOf(GridShape(1, 1), GridShape(2, 1), GridShape(2, 2), GridShape(2, 2), GridShape(3, 2), GridShape(3, 2), GridShape(3, 3), GridShape(3, 3), GridShape(3, 3)),
        (1..9).map { GridPages.shape(it, portrait = false) })

    @Test fun inPortraitTwoStreamsAreOneAboveTheOther() {
        assertEquals(GridShape(1, 2), GridPages.shape(2, portrait = true)); assertEquals(GridShape(2, 3), GridPages.shape(5, portrait = true))
        assertEquals(GridShape(2, 2), GridPages.shape(4, portrait = true)); assertEquals(GridShape(3, 3), GridPages.shape(9, portrait = true))
    }

    @Test fun pagesSplitTheViewInOrder() {
        assertEquals(listOf(1, 1, 2, 4), listOf(0, 4, 5, 16).map { GridPages.pageCount(it, 4) }); assertEquals(2, GridPages.pageCount(16, 9))
        assertEquals(4..5, GridPages.indices(1, 6, 4)); assertEquals(1, GridPages.clamp(3, 5, 4)); assertEquals(0, GridPages.clamp(-1, 5, 4))
    }

    @Test fun theTabletSizeStartsAt600dp() =
        assertEquals(listOf(4, 4, 4, 9, 9, 9), listOf(0, 320, 599, 600, 601, 1280).map(GridPages::tilesPerPage))

    @Test fun everyViewSplitsIntoPagesOfFour() = assertPages(
        4,
        1 to listOf(0..0), 2 to listOf(0..1), 3 to listOf(0..2), 4 to listOf(0..3),
        5 to listOf(0..3, 4..4), 6 to listOf(0..3, 4..5), 7 to listOf(0..3, 4..6), 8 to listOf(0..3, 4..7),
        9 to listOf(0..3, 4..7, 8..8), 10 to listOf(0..3, 4..7, 8..9), 11 to listOf(0..3, 4..7, 8..10), 12 to listOf(0..3, 4..7, 8..11),
        13 to listOf(0..3, 4..7, 8..11, 12..12), 14 to listOf(0..3, 4..7, 8..11, 12..13), 15 to listOf(0..3, 4..7, 8..11, 12..14),
        16 to listOf(0..3, 4..7, 8..11, 12..15)
    )

    @Test fun everyViewSplitsIntoPagesOfNine() = assertPages(
        9,
        1 to listOf(0..0), 2 to listOf(0..1), 3 to listOf(0..2), 4 to listOf(0..3), 5 to listOf(0..4), 6 to listOf(0..5), 7 to listOf(0..6),
        8 to listOf(0..7), 9 to listOf(0..8),
        10 to listOf(0..8, 9..9), 11 to listOf(0..8, 9..10), 12 to listOf(0..8, 9..11), 13 to listOf(0..8, 9..12), 14 to listOf(0..8, 9..13),
        15 to listOf(0..8, 9..14), 16 to listOf(0..8, 9..15)
    )

    @Test fun everyCountHasItsShapeInBothOrientations() {
        listOf(
            1 to (GridShape(1, 1) to GridShape(1, 1)), 2 to (GridShape(2, 1) to GridShape(1, 2)), 3 to (GridShape(2, 2) to GridShape(2, 2)),
            4 to (GridShape(2, 2) to GridShape(2, 2)), 5 to (GridShape(3, 2) to GridShape(2, 3)), 6 to (GridShape(3, 2) to GridShape(2, 3)),
            7 to (GridShape(3, 3) to GridShape(3, 3)), 8 to (GridShape(3, 3) to GridShape(3, 3)), 9 to (GridShape(3, 3) to GridShape(3, 3))
        ).forEach { (count, shapes) ->
            assertEquals(shapes.first, GridPages.shape(count, portrait = false), "$count landscape")
            assertEquals(shapes.second, GridPages.shape(count, portrait = true), "$count portrait")
        }
    }

    // For each view size: the last page's shape on a phone (landscape, portrait), then on a tablet (landscape, portrait).
    @Test fun theLastPageIsLaidOutByWhatIsLeftOnIt() {
        val one = GridShape(1, 1); val wide = GridShape(2, 1); val tall = GridShape(1, 2); val square = GridShape(2, 2)
        val threeWide = GridShape(3, 2); val threeTall = GridShape(2, 3); val full = GridShape(3, 3)
        listOf(
            1 to listOf(one, one, one, one), 2 to listOf(wide, tall, wide, tall), 3 to listOf(square, square, square, square),
            4 to listOf(square, square, square, square), 5 to listOf(one, one, threeWide, threeTall), 6 to listOf(wide, tall, threeWide, threeTall),
            7 to listOf(square, square, full, full), 8 to listOf(square, square, full, full), 9 to listOf(one, one, full, full),
            10 to listOf(wide, tall, one, one), 11 to listOf(square, square, wide, tall), 12 to listOf(square, square, square, square),
            13 to listOf(one, one, square, square), 14 to listOf(wide, tall, threeWide, threeTall), 15 to listOf(square, square, threeWide, threeTall),
            16 to listOf(square, square, full, full)
        ).forEach { (tiles, shapes) ->
            val shown = listOf(4, 9).flatMap { perPage ->
                val left = GridPages.indices(GridPages.pageCount(tiles, perPage) - 1, tiles, perPage).count()
                listOf(GridPages.shape(left, portrait = false), GridPages.shape(left, portrait = true))
            }
            assertEquals(shapes, shown, "$tiles")
        }
    }

    @Test fun aPageOutsideTheViewHasNoTiles() {
        assertEquals(IntRange.EMPTY, GridPages.indices(0, 0, 4)); assertEquals(IntRange.EMPTY, GridPages.indices(-1, 6, 4))
        assertEquals(IntRange.EMPTY, GridPages.indices(2, 6, 4)); assertEquals(IntRange.EMPTY, GridPages.indices(1, 9, 9))
    }

    @Test fun aPageIsKeptWithinTheView() {
        assertEquals(listOf(0, 0, 0), listOf(-5, 0, 3).map { GridPages.clamp(it, 0, 4) })
        assertEquals(listOf(0, 0, 1, 3, 3), listOf(-1, 0, 1, 3, 9).map { GridPages.clamp(it, 16, 4) })
        assertEquals(listOf(0, 1, 1), listOf(-1, 1, 2).map { GridPages.clamp(it, 16, 9) })
    }

    @Test fun noTilesIsOneEmptyPageOfOneCell() {
        assertEquals(1, GridPages.pageCount(0, 9)); assertEquals(GridShape(1, 1), GridPages.shape(0, portrait = false))
        assertEquals(GridShape(1, 1), GridPages.shape(-1, portrait = true))
    }

    @Test fun aViewOverSixteenTilesStillSplits() {
        assertPages(4, 17 to listOf(0..3, 4..7, 8..11, 12..15, 16..16), 20 to listOf(0..3, 4..7, 8..11, 12..15, 16..19))
        assertPages(9, 17 to listOf(0..8, 9..16), 19 to listOf(0..8, 9..17, 18..18), 27 to listOf(0..8, 9..17, 18..26))
        assertEquals(listOf(GridShape(4, 3), GridShape(4, 4), GridShape(5, 4)), listOf(10, 16, 17).map { GridPages.shape(it, portrait = false) })
        assertEquals(GridShape(4, 5), GridPages.shape(17, portrait = true))
    }

    @Test fun aPageHoldsAtLeastOneTile() {
        assertFailsWith<IllegalArgumentException> { GridPages.pageCount(4, 0) }
        assertFailsWith<IllegalArgumentException> { GridPages.indices(0, 4, 0) }
        assertFailsWith<IllegalArgumentException> { GridPages.clamp(0, 4, -1) }
    }

    @Test fun theLargestViewsAndPagesDoNotWrapAround() {
        assertEquals(536_870_912, GridPages.pageCount(Int.MAX_VALUE, 4)); assertEquals(238_609_295, GridPages.pageCount(Int.MAX_VALUE, 9))
        assertEquals(1, GridPages.pageCount(Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(2_147_483_644..2_147_483_646, GridPages.indices(536_870_911, Int.MAX_VALUE, 4))
        assertEquals(0..2_147_483_646, GridPages.indices(0, Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(IntRange.EMPTY, GridPages.indices(1, Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(IntRange.EMPTY, GridPages.indices(536_870_912, Int.MAX_VALUE, 4)); assertEquals(IntRange.EMPTY, GridPages.indices(536_870_912, 16, 4))
        assertEquals(IntRange.EMPTY, GridPages.indices(Int.MAX_VALUE, 16, 9))
        assertEquals(0, GridPages.clamp(Int.MIN_VALUE, 16, 4)); assertEquals(3, GridPages.clamp(Int.MAX_VALUE, 16, 4))
        assertEquals(536_870_911, GridPages.clamp(Int.MAX_VALUE, Int.MAX_VALUE, 4))
    }

    @Test(timeout = 10_000) fun theLargestCountIsLaidOutWithoutWrappingAround() {
        assertEquals(GridShape(46_341, 46_341), GridPages.shape(Int.MAX_VALUE, portrait = false))
        assertEquals(GridShape(46_340, 46_340), GridPages.shape(46_340 * 46_340, portrait = false))
        assertEquals(GridShape(46_340, 46_341), GridPages.shape(46_340 * 46_340 + 1, portrait = true))
        assertEquals(GridShape(1, 1), GridPages.shape(Int.MIN_VALUE, portrait = false))
    }

    private fun assertPages(perPage: Int, vararg views: Pair<Int, List<IntRange>>) = views.forEach { (tiles, pages) ->
        assertEquals(pages.size, GridPages.pageCount(tiles, perPage), "$tiles tiles")
        assertEquals(pages, pages.indices.map { GridPages.indices(it, tiles, perPage) }, "$tiles tiles")
        assertEquals(IntRange.EMPTY, GridPages.indices(pages.size, tiles, perPage), "$tiles tiles")
    }
}
