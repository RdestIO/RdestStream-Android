package info.dvkr.screenstream.common.ui

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * One touch gesture on a floating window, from the first finger down to the last one up, in raw screen coordinates:
 * the window moves under the finger, so coordinates of its own would move with it.
 *
 * A press becomes a drag once the finger moves more than [touchSlop] on either axis, and a second finger makes it a
 * pinch - except on the corner handle, which keeps resizing. The window's bounds stay with the caller, who passes the
 * current ones in and applies the ones returned.
 */
public class FloatingWindowGesture(private val touchSlop: Float) {

    public enum class Kind { NONE, PRESSED, DRAG, PINCH, RESIZE }

    public sealed interface End {
        public data object Tap : End

        /** The window was moved or resized, and is somewhere else than where the gesture began. */
        public data class Placed(public val bounds: FloatingWindowBounds) : End

        public data object None : End
    }

    public var kind: Kind = Kind.NONE
        private set

    /** A drag or a pinch takes the touch over from a control under the finger. */
    public val interceptsTouch: Boolean
        get() = kind == Kind.DRAG || kind == Kind.PINCH

    private var downRawX = 0F
    private var downRawY = 0F
    private var start = FloatingWindowBounds(0, 0, 0, 0)
    private var pinchFactor = 1F

    public fun down(rawX: Float, rawY: Float, bounds: FloatingWindowBounds) {
        kind = Kind.PRESSED
        downRawX = rawX
        downRawY = rawY
        start = bounds
    }

    public fun secondPointerDown() {
        if (kind != Kind.RESIZE) kind = Kind.PINCH
    }

    /** The first finger down on the corner handle. */
    public fun resizeDown(rawX: Float, rawY: Float, bounds: FloatingWindowBounds) {
        down(rawX, rawY, bounds)
        kind = Kind.RESIZE
    }

    /** The bounds for a finger at [rawX], [rawY]: [current] unless the gesture is a drag or a resize. */
    public fun move(rawX: Float, rawY: Float, current: FloatingWindowBounds, geometry: FloatingWindowGeometry, aspectRatio: Float): FloatingWindowBounds {
        if (kind == Kind.PRESSED && pastTouchSlop(rawX, rawY)) kind = Kind.DRAG
        return when (kind) {
            Kind.DRAG -> geometry.moveTo(current, start.x + (rawX - downRawX).roundToInt(), start.y + (rawY - downRawY).roundToInt())
            Kind.RESIZE -> geometry.resizeFromCorner(start, rawX - downRawX, rawY - downRawY, aspectRatio)
            Kind.NONE, Kind.PRESSED, Kind.PINCH -> current
        }
    }

    /** A pinch begins, from [current]; `false` when the gesture is not a pinch. */
    public fun pinchBegin(current: FloatingWindowBounds): Boolean {
        start = current
        pinchFactor = 1F
        return kind == Kind.PINCH
    }

    /** The bounds after a pinch step of [scaleFactor]: [current] unless the gesture is a pinch. */
    public fun pinch(scaleFactor: Float, current: FloatingWindowBounds, geometry: FloatingWindowGeometry, aspectRatio: Float): FloatingWindowBounds {
        if (kind != Kind.PINCH) return current
        pinchFactor *= scaleFactor
        val bounds = geometry.scale(start, pinchFactor, aspectRatio)
        // From where the window really is: past a limit, a pinch back acts at once.
        pinchFactor = bounds.width / start.width.toFloat()
        return bounds
    }

    public fun up(current: FloatingWindowBounds): End {
        if (kind != Kind.PRESSED) return cancel(current)
        kind = Kind.NONE
        return End.Tap
    }

    public fun cancel(current: FloatingWindowBounds): End {
        val placed = (kind == Kind.DRAG || kind == Kind.PINCH || kind == Kind.RESIZE) && current != start
        kind = Kind.NONE
        return if (placed) End.Placed(current) else End.None
    }

    private fun pastTouchSlop(rawX: Float, rawY: Float): Boolean = abs(rawX - downRawX) > touchSlop || abs(rawY - downRawY) > touchSlop
}
