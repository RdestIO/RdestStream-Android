package info.dvkr.screenstream.common.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The grabber window's controls as PreviewWindowView showed and hid them before the rules moved into a class of their own. */
class FloatingWindowControlsTest {

    @Test
    fun theControlsShowBeforeAnyPicture() {
        val c = FloatingWindowControls()
        assertTrue(c.visible)
        assertFalse(c.hasPicture)
    }

    @Test
    fun withAPictureTheControlsShowThenHide() {
        val c = FloatingWindowControls()
        assertTrue(c.setPicture(true))
        assertTrue(c.visible)
        c.hideNow(false)
        assertFalse(c.visible)
    }

    @Test
    fun withoutAPictureTheControlsStay() {
        val c = FloatingWindowControls()
        assertFalse(c.setPicture(false))
        c.hideNow(false)
        assertTrue(c.visible)
    }

    @Test
    fun aTapTogglesThemWhileThereIsAPicture() {
        val c = FloatingWindowControls()
        c.setPicture(true)
        c.hideNow(false)
        assertTrue(c.tap())
        assertTrue(c.visible)
        assertFalse(c.tap())
        assertFalse(c.visible)
    }

    @Test
    fun aTapWithoutAPictureChangesNothing() {
        val c = FloatingWindowControls()
        c.setPicture(false)
        assertFalse(c.tap())
        assertTrue(c.visible)
    }

    @Test
    fun aHideDuringAGestureWaitsForItsEnd() {
        val c = FloatingWindowControls()
        c.setPicture(true)
        c.hideNow(true)
        assertTrue(c.visible)
        assertTrue(c.gestureEnded())
    }

    @Test
    fun hiddenControlsStayHiddenAfterAGesture() {
        val c = FloatingWindowControls()
        c.setPicture(true)
        c.hideNow(false)
        assertFalse(c.gestureEnded())
        assertFalse(c.visible)
    }

    @Test
    fun everyPictureStateShowsTheControlsAgain() {
        val c = FloatingWindowControls()
        c.setPicture(true)
        c.hideNow(false)
        assertTrue(c.setPicture(true))
        assertTrue(c.visible)
        c.hideNow(false)
        assertFalse(c.setPicture(false))
        assertTrue(c.visible)
        c.hideNow(false)
        assertTrue(c.visible)
    }

    @Test
    fun theTimeoutIsThreeSeconds() = assertEquals(3_000L, FloatingWindowControls.TIMEOUT_MS)
}
