package info.dvkr.screenstream.common.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The grabber window's touch rules as PreviewWindowView applied them before they moved into a class of their own, and the one guard the
 * class added ([aScaleOutsideAPinchLeavesTheWindowAlone]).
 */
class FloatingWindowGestureTest {

    private val geometry = FloatingWindowGeometry(1080, 2200, 200)
    private val start = FloatingWindowBounds(100, 100, 600, 450)
    private val ratio = 4F / 3F
    private fun gesture() = FloatingWindowGesture(touchSlop = 10F)

    @Test
    fun aTouchWithinTheSlopIsATap() {
        val g = gesture()
        g.down(500F, 500F, start)
        assertEquals(start, g.move(505F, 507F, start, geometry, ratio))
        assertFalse(g.interceptsTouch)
        assertEquals(FloatingWindowGesture.End.Tap, g.up(start))
    }

    @Test
    fun aMoveOfExactlyTheSlopIsStillATap() {
        val g = gesture()
        g.down(500F, 500F, start)
        assertEquals(start, g.move(510F, 490F, start, geometry, ratio))
        assertEquals(FloatingWindowGesture.Kind.PRESSED, g.kind)
        assertEquals(FloatingWindowGesture.End.Tap, g.up(start))
    }

    @Test
    fun aDragMovesTheWindowWithTheFingerAndPlacesItOnce() {
        val g = gesture()
        g.down(500F, 500F, start)
        val b = g.move(560F, 540F, start, geometry, ratio)
        assertEquals(FloatingWindowBounds(160, 140, 600, 450), b)
        assertTrue(g.interceptsTouch)
        assertEquals(FloatingWindowGesture.End.Placed(b), g.up(b))
        assertEquals(FloatingWindowGesture.Kind.NONE, g.kind)
    }

    @Test
    fun aDragStaysOnScreen() {
        val g = gesture()
        g.down(500F, 500F, start)
        assertEquals(0, g.move(-2000F, 500F, start, geometry, ratio).x)
    }

    @Test
    fun aDragBackToTheStartPlacesNothing() {
        val g = gesture()
        g.down(500F, 500F, start)
        g.move(600F, 600F, start, geometry, ratio)
        assertEquals(start, g.move(500F, 500F, start, geometry, ratio))
        assertEquals(FloatingWindowGesture.End.None, g.up(start))
    }

    @Test
    fun aSecondFingerTurnsTheGestureIntoAPinch() {
        val g = gesture()
        g.down(500F, 500F, start)
        g.secondPointerDown()
        assertTrue(g.pinchBegin(start))
        val b = g.pinch(1.5F, start, geometry, ratio)
        assertEquals(geometry.scale(start, 1.5F, ratio), b)
        assertEquals(FloatingWindowGesture.End.Placed(b), g.up(b))
    }

    @Test
    fun aPinchPastTheLimitActsAtOnceWhenPinchedBack() {
        val g = gesture()
        g.down(500F, 500F, start)
        g.secondPointerDown()
        g.pinchBegin(start)
        val max = g.pinch(10F, start, geometry, ratio)
        assertEquals(geometry.scale(start, max.width / 600F * 0.5F, ratio), g.pinch(0.5F, max, geometry, ratio))
    }

    // A pinch counts from where it begins, so a drag followed by a pinch that changed nothing is not saved.
    @Test
    fun aPinchBeginningAfterADragCountsFromThere() {
        val g = gesture()
        g.down(500F, 500F, start)
        val dragged = g.move(560F, 540F, start, geometry, ratio)
        g.secondPointerDown()
        assertTrue(g.pinchBegin(dragged))
        assertEquals(FloatingWindowGesture.End.None, g.up(dragged))
    }

    @Test
    fun oneFingerLeftAfterAPinchDoesNotDragTheWindow() {
        val g = gesture()
        g.down(500F, 500F, start)
        g.secondPointerDown()
        g.pinchBegin(start)
        val pinched = g.pinch(1.5F, start, geometry, ratio)
        assertEquals(pinched, g.move(800F, 900F, pinched, geometry, ratio))
        assertEquals(FloatingWindowGesture.Kind.PINCH, g.kind)
        assertEquals(FloatingWindowGesture.End.Placed(pinched), g.up(pinched))
    }

    @Test
    fun theCornerHandleResizesWithinTheSlopToo() {
        val g = gesture()
        g.resizeDown(700F, 550F, start)
        val b = g.move(704F, 553F, start, geometry, ratio)
        assertEquals(geometry.resizeFromCorner(start, 4F, 3F, ratio), b)
        assertTrue(b != start)
    }

    @Test
    fun aResizeIsPlacedWhereItEnds() {
        val g = gesture()
        g.resizeDown(700F, 550F, start)
        val b = g.move(780F, 610F, start, geometry, ratio)
        assertEquals(FloatingWindowGesture.End.Placed(b), g.up(b))
        assertEquals(FloatingWindowGesture.Kind.NONE, g.kind)
    }

    @Test
    fun theCornerHandleResizesAlongTheDiagonalAndNoPinchTakesOver() {
        val g = gesture()
        g.resizeDown(700F, 550F, start)
        g.secondPointerDown()
        assertEquals(FloatingWindowGesture.Kind.RESIZE, g.kind)
        assertFalse(g.pinchBegin(start))
        assertEquals(geometry.resizeFromCorner(start, 80F, 60F, ratio), g.move(780F, 610F, start, geometry, ratio))
    }

    @Test
    fun aCancelledDragStillPlacesTheWindow() {
        val g = gesture()
        g.down(500F, 500F, start)
        val b = g.move(560F, 540F, start, geometry, ratio)
        assertEquals(FloatingWindowGesture.End.Placed(b), g.cancel(b))
    }

    @Test
    fun aCancelledPressIsNoTap() {
        val g = gesture()
        g.down(500F, 500F, start)
        assertEquals(FloatingWindowGesture.End.None, g.cancel(start))
        assertEquals(FloatingWindowGesture.Kind.NONE, g.kind)
    }

    // New with the class: PreviewWindowView scaled on every onScale, which only a pinch reaches.
    @Test
    fun aScaleOutsideAPinchLeavesTheWindowAlone() {
        val g = gesture()
        g.down(500F, 500F, start)
        assertEquals(start, g.pinch(2F, start, geometry, ratio))
    }
}
