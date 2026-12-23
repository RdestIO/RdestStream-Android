package info.dvkr.screenstream.overlay

import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayViewClampTest {

    @Test
    fun aPositionSavedOnAWiderScreenStartsTheDragAtTheEdge() {
        // Cat S62 Pro: x=1144 saved in landscape, portrait is 1080 wide, the bubble 147.
        assertEquals(933, OverlayView.clampToScreen(1144, 1080, 147))
    }

    @Test
    fun aPositionOnTheScreenIsKept() {
        assertEquals(0, OverlayView.clampToScreen(0, 1080, 147))
        assertEquals(500, OverlayView.clampToScreen(500, 1080, 147))
        assertEquals(933, OverlayView.clampToScreen(933, 1080, 147))
    }

    @Test
    fun aNegativePositionAndAScreenSmallerThanTheBubbleGiveZero() {
        assertEquals(0, OverlayView.clampToScreen(-20, 1080, 147))
        assertEquals(0, OverlayView.clampToScreen(50, 100, 147))
    }
}
