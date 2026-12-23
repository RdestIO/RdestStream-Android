package info.dvkr.screenstream.overlay

import info.dvkr.screenstream.common.ui.FloatingWindowBounds
import info.dvkr.screenstream.common.ui.FloatingWindowControls
import info.dvkr.screenstream.common.ui.FloatingWindowGeometry
import info.dvkr.screenstream.common.ui.FloatingWindowGesture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A click on a control that keeps the window open: [controlClicked], the frame's click step, ends the press the control's DOWN began
 * (the control keeps the touch, so the frame never sees its UP), and the controls hide again; a click that lands during a corner-handle
 * resize leaves the resize alone. The frame then ends the gesture as for any other, with [FloatingWindowControls.gestureEnded].
 */
class FloatingWindowControlClickTest {

    private val geometry = FloatingWindowGeometry(1080, 2200, 200)
    private val bounds = FloatingWindowBounds(100, 100, 640, 360)

    @Test
    fun aClickEndsThePressItsDownBegan() {
        val gesture = FloatingWindowGesture(touchSlop = 10F)
        gesture.down(150F, 400F, bounds)

        assertEquals(FloatingWindowGesture.End.None, controlClicked(gesture, bounds))
        assertEquals(FloatingWindowGesture.Kind.NONE, gesture.kind)
    }

    // DOWN on the control removed the timed hide; the click's gesture end asks for it again, and it hides the controls.
    @Test
    fun afterTheClickTheControlsHideAgain() {
        val gesture = FloatingWindowGesture(touchSlop = 10F)
        val controls = FloatingWindowControls()
        controls.setPicture(true)
        gesture.down(150F, 400F, bounds)

        val hideAgain = controlClicked(gesture, bounds)?.let { controls.gestureEnded() } ?: false
        assertTrue(hideAgain)
        controls.hideNow(gestureActive = gesture.kind != FloatingWindowGesture.Kind.NONE)
        assertFalse(controls.visible)
    }

    // A second finger on a control while the first drags the corner handle fires the control; the resize goes on under the first.
    @Test
    fun aClickEndsAPressButNotACornerResize() {
        val resizing = FloatingWindowGesture(touchSlop = 10F)
        resizing.resizeDown(740F, 460F, bounds)
        resizing.secondPointerDown()
        assertNull(controlClicked(resizing, bounds))
        assertEquals(FloatingWindowGesture.Kind.RESIZE, resizing.kind)
        assertTrue(resizing.move(840F, 520F, bounds, geometry, 16F / 9F).width > bounds.width)

        val pressed = FloatingWindowGesture(touchSlop = 10F)
        pressed.down(150F, 400F, bounds)
        assertEquals(FloatingWindowGesture.End.None, controlClicked(pressed, bounds))
        assertEquals(FloatingWindowGesture.Kind.NONE, pressed.kind)
    }
}
