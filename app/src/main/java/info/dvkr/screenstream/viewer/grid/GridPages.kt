package info.dvkr.screenstream.viewer.grid

internal data class GridShape(val columns: Int, val rows: Int)

/** The grid's pages: the view's tiles in order, [PHONE_TILES] or [TABLET_TILES] on each page. */
internal object GridPages {
    const val PHONE_TILES: Int = 4
    const val TABLET_TILES: Int = 9
    const val TABLET_MIN_DP: Int = 600

    fun tilesPerPage(smallestWidthDp: Int): Int = if (smallestWidthDp >= TABLET_MIN_DP) TABLET_TILES else PHONE_TILES

    /** At least 1, also for a view without tiles. */
    fun pageCount(tiles: Int, perPage: Int): Int {
        require(perPage > 0) { "a page holds at least one tile" }
        return if (tiles <= 0) 1 else (tiles - 1) / perPage + 1
    }

    /** The positions of the tiles on [page]; empty for a page outside the view. */
    fun indices(page: Int, tiles: Int, perPage: Int): IntRange {
        require(perPage > 0) { "a page holds at least one tile" }
        if (page < 0 || tiles <= 0 || page > (tiles - 1) / perPage) return IntRange.EMPTY
        val first = page * perPage
        return first until first + minOf(perPage, tiles - first)
    }

    fun clamp(page: Int, tiles: Int, perPage: Int): Int = page.coerceIn(0, pageCount(tiles, perPage) - 1)

    /**
     * The panel's layout of [count] tiles: `columns = ceil(sqrt(count))`, `rows = ceil(count / columns)`; swapped when the grid is
     * [portrait] (taller than wide). 1×1 for no tiles.
     */
    fun shape(count: Int, portrait: Boolean): GridShape {
        if (count <= 0) return GridShape(1, 1)
        var columns = 1
        while (columns.toLong() * columns < count) columns++
        val rows = (count - 1) / columns + 1
        return if (portrait) GridShape(rows, columns) else GridShape(columns, rows)
    }
}
