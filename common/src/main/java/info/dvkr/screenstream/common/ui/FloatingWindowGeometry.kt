package info.dvkr.screenstream.common.ui

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Pure code, no Android types, so it runs in plain JVM unit tests (`:app` has no test source set).

/** A floating window's place in the area it may use, in pixels: its top-left corner and its size. */
public data class FloatingWindowBounds(public val x: Int, public val y: Int, public val width: Int, public val height: Int)

/** Where a floating window opens the first time. */
public enum class FloatingWindowCorner { TOP_START, TOP_END, BOTTOM_START }

/**
 * Where a floating window that shows a picture may be in an [areaWidth] x [areaHeight] area (the screen minus the
 * system bars), in pixels: it keeps the picture's aspect ratio (width / height), its shorter side is at least
 * [minShortSide], and the whole window stays inside the area. On an area too small for the minimum, the area wins.
 *
 * Every function settles the size first and the position after it, so a window that grows near an edge is pushed
 * back inside rather than cut off.
 */
public class FloatingWindowGeometry(areaWidth: Int, areaHeight: Int, minShortSide: Int) {

    public val areaWidth: Int = areaWidth.coerceAtLeast(1)
    public val areaHeight: Int = areaHeight.coerceAtLeast(1)
    private val minShortSide: Int = minShortSide.coerceAtLeast(1)

    /** [wantedWidth] wide where that fits, with its top-left corner at [x], [y] where that fits. */
    public fun place(x: Int, y: Int, wantedWidth: Float, aspectRatio: Float): FloatingWindowBounds {
        val size = size(wantedWidth, aspectRatio)
        return FloatingWindowBounds(clampX(x, size.width), clampY(y, size.height), size.width, size.height)
    }

    /**
     * Where a window opens the first time: [INITIAL_FRACTION] of the area's shorter side wide, [margin] off [corner]. In
     * [FloatingWindowCorner.BOTTOM_START] also at most [BOTTOM_START_MAX_WIDTH_FRACTION] of the area wide and
     * [BOTTOM_START_MAX_HEIGHT_FRACTION] of it high.
     */
    public fun initial(aspectRatio: Float, margin: Int, corner: FloatingWindowCorner = FloatingWindowCorner.TOP_END): FloatingWindowBounds {
        val wantedWidth = min(areaWidth, areaHeight) * INITIAL_FRACTION
        val size = when (corner) {
            FloatingWindowCorner.TOP_START, FloatingWindowCorner.TOP_END -> size(wantedWidth, aspectRatio)
            FloatingWindowCorner.BOTTOM_START -> size(
                minOf(wantedWidth, areaWidth * BOTTOM_START_MAX_WIDTH_FRACTION, areaHeight * BOTTOM_START_MAX_HEIGHT_FRACTION * ratio(aspectRatio)),
                aspectRatio
            )
        }
        val x = when (corner) {
            FloatingWindowCorner.TOP_START, FloatingWindowCorner.BOTTOM_START -> margin
            FloatingWindowCorner.TOP_END -> areaWidth - size.width - margin
        }
        val y = when (corner) {
            FloatingWindowCorner.TOP_START, FloatingWindowCorner.TOP_END -> margin
            FloatingWindowCorner.BOTTOM_START -> areaHeight - size.height - margin
        }
        return FloatingWindowBounds(clampX(x, size.width), clampY(y, size.height), size.width, size.height)
    }

    /** [bounds] dragged to [x], [y], kept inside the area. */
    public fun moveTo(bounds: FloatingWindowBounds, x: Int, y: Int): FloatingWindowBounds =
        bounds.copy(x = clampX(x, bounds.width), y = clampY(y, bounds.height))

    /**
     * [start] resized by its bottom-end corner, dragged [dx], [dy] since the drag began. The drag is projected onto
     * the window's diagonal, so a drag along either axis alone resizes it too, and the shape never changes. The
     * top-start corner stays put unless the larger window no longer fits there.
     */
    public fun resizeFromCorner(start: FloatingWindowBounds, dx: Float, dy: Float, aspectRatio: Float): FloatingWindowBounds {
        val width = start.width.toFloat()
        val height = start.height.toFloat()
        val diagonal = width * width + height * height
        val growth = if (diagonal > 0F) (dx * width + dy * height) / diagonal else 0F
        return place(start.x, start.y, width * (1F + growth), aspectRatio)
    }

    /** [start] scaled by [factor] (a pinch) around its centre. */
    public fun scale(start: FloatingWindowBounds, factor: Float, aspectRatio: Float): FloatingWindowBounds {
        val size = size(start.width * factor, aspectRatio)
        return centeredAt(start.x + start.width / 2F, start.y + start.height / 2F, size)
    }

    /**
     * [bounds], placed in [previous]'s area, in this one - the screen turned: its width kept where it fits, and its
     * position at the same share of the room left around it, so a window against an edge stays against that edge
     * and one in the middle stays in the middle.
     */
    public fun fromArea(previous: FloatingWindowGeometry, bounds: FloatingWindowBounds, aspectRatio: Float): FloatingWindowBounds {
        val size = size(bounds.width.toFloat(), aspectRatio)
        val x = share(bounds.x, previous.areaWidth - bounds.width) * (areaWidth - size.width)
        val y = share(bounds.y, previous.areaHeight - bounds.height) * (areaHeight - size.height)
        return FloatingWindowBounds(clampX(x.roundToInt(), size.width), clampY(y.roundToInt(), size.height), size.width, size.height)
    }

    /**
     * The window left at [left], a place with its area, in this area: at that place and width in the area it was left in, in another as
     * [fromArea] turns it.
     */
    public fun at(left: FloatingWindowPlace, aspectRatio: Float): FloatingWindowBounds {
        if (left.areaWidth == areaWidth && left.areaHeight == areaHeight) return place(left.x, left.y, left.width.toFloat(), aspectRatio)
        val leftIn = FloatingWindowGeometry(left.areaWidth, left.areaHeight, minShortSide)
        return fromArea(leftIn, leftIn.place(left.x, left.y, left.width.toFloat(), aspectRatio), aspectRatio)
    }

    private class Size(val width: Int, val height: Int)

    private fun ratio(aspectRatio: Float): Float = aspectRatio.takeIf { it.isFinite() && it > 0F } ?: DEFAULT_ASPECT_RATIO

    private fun size(wantedWidth: Float, aspectRatio: Float): Size {
        val ratio = ratio(aspectRatio)
        // The shorter side is the height of a wide picture and the width of a tall one.
        val minWidth = minShortSide * max(ratio, 1F)
        val maxWidth = min(areaWidth.toFloat(), areaHeight * ratio)
        val width = (if (wantedWidth.isNaN()) maxWidth else wantedWidth).coerceIn(min(minWidth, maxWidth), maxWidth)
        val widthPx = width.roundToInt().coerceIn(1, areaWidth)
        return Size(widthPx, (widthPx / ratio).roundToInt().coerceIn(1, areaHeight))
    }

    private fun centeredAt(centerX: Float, centerY: Float, size: Size): FloatingWindowBounds = FloatingWindowBounds(
        clampX((centerX - size.width / 2F).roundToInt(), size.width),
        clampY((centerY - size.height / 2F).roundToInt(), size.height),
        size.width,
        size.height
    )

    // Where [position] sits in a [room] wide range, 0..1; a window with no room around it counts as centred.
    private fun share(position: Int, room: Int): Float = if (room > 0) (position.toFloat() / room).coerceIn(0F, 1F) else 0.5F

    private fun clampX(x: Int, width: Int): Int = x.coerceIn(0, (areaWidth - width).coerceAtLeast(0))

    private fun clampY(y: Int, height: Int): Int = y.coerceIn(0, (areaHeight - height).coerceAtLeast(0))

    public companion object {
        /** The usual shape of a grabber's picture, for as long as the picture itself is not known. */
        public const val DEFAULT_ASPECT_RATIO: Float = 4F / 3F

        /** A first window's width, as a part of the area's shorter side. */
        public const val INITIAL_FRACTION: Float = 0.6F

        /** A first window's largest width in [FloatingWindowCorner.BOTTOM_START], as a part of the area's width. */
        public const val BOTTOM_START_MAX_WIDTH_FRACTION: Float = 0.25F

        /** A first window's largest height in [FloatingWindowCorner.BOTTOM_START], as a part of the area's height. */
        public const val BOTTOM_START_MAX_HEIGHT_FRACTION: Float = 0.5F
    }
}
