package info.dvkr.screenstream.common.ui

/**
 * Where the user left a floating window: its top-left corner and its width, in pixels, in the [areaWidth] x [areaHeight] area it was in.
 * An area of 0 or less is not known: the place was saved by a version that did not keep it.
 */
public data class FloatingWindowPlace(
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val areaWidth: Int,
    public val areaHeight: Int
) {
    public val hasArea: Boolean get() = areaWidth > 0 && areaHeight > 0
}

/**
 * A floating window that keeps the place the user left it at: each of its bounds comes from that place ([FloatingWindowGeometry.at]),
 * never from the bounds it had in the area before. An area the window only passes through - the landscape of the full screen it was
 * opened from - then leaves no trace when the screen turns back. Never placed, it sits where [FloatingWindowGeometry.initial] opens it,
 * in whatever area it is in.
 *
 * A place without its area gets one here, once the window is in a portrait area. One wider than that area (x + width beyond it) was
 * left in landscape: it gets the last landscape area seen, or the next one. Any other is taken as left in that portrait area. Until
 * then, the window sits at the place's coordinates in the area it is in, as the versions that saved it put it.
 */
public class FloatingWindowPlacement(place: FloatingWindowPlace?) {

    /** The place the window opened with, or the one the user left it at since; null for a window never placed. [bounds] may give it its area. */
    public var place: FloatingWindowPlace? = place
        private set

    private var lastLandscape: FloatingWindowGeometry? = null
    private var leftInLandscape = false

    /**
     * The window in [geometry]'s area, for a picture of [aspectRatio]; [margin] and [corner] place a window never placed. For a place without
     * its area, this is also where [place] gets one.
     */
    public fun bounds(geometry: FloatingWindowGeometry, aspectRatio: Float, margin: Int, corner: FloatingWindowCorner): FloatingWindowBounds {
        val left = place ?: return geometry.initial(aspectRatio, margin, corner)
        if (left.hasArea) return geometry.at(left, aspectRatio)
        val portrait = geometry.areaHeight > geometry.areaWidth
        if (portrait.not()) lastLandscape = geometry
        if (portrait && left.x + left.width > geometry.areaWidth) leftInLandscape = true
        val leftIn = when {
            leftInLandscape -> lastLandscape
            portrait -> geometry
            else -> null
        } ?: return geometry.place(left.x, left.y, left.width.toFloat(), aspectRatio)
        return geometry.at(left.copy(areaWidth = leftIn.areaWidth, areaHeight = leftIn.areaHeight).also { place = it }, aspectRatio)
    }

    /** The user left the window at [bounds] in [geometry]'s area: the place from now on. */
    public fun placed(geometry: FloatingWindowGeometry, bounds: FloatingWindowBounds): FloatingWindowPlace =
        FloatingWindowPlace(bounds.x, bounds.y, bounds.width, geometry.areaWidth, geometry.areaHeight).also { place = it }
}
