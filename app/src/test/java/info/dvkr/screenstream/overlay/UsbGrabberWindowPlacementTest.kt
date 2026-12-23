package info.dvkr.screenstream.overlay

import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.ui.FloatingWindowPlace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** The grabber window's place in the settings: its three keys as before, and the area it was left in under two new ones. */
class UsbGrabberWindowPlacementTest {

    private fun AppSettings.Data.grabberWindow() =
        listOf(usbGrabberWindowX, usbGrabberWindowY, usbGrabberWindowWidth, usbGrabberWindowAreaWidth, usbGrabberWindowAreaHeight)

    @Test fun theAreaHasKeysOfItsOwn() {
        assertEquals(
            listOf("USB_GRABBER_WINDOW_AREA_WIDTH", "USB_GRABBER_WINDOW_AREA_HEIGHT"),
            listOf(AppSettings.Key.USB_GRABBER_WINDOW_AREA_WIDTH, AppSettings.Key.USB_GRABBER_WINDOW_AREA_HEIGHT).map { it.name }
        )
        assertEquals(listOf(-1, -1, -1, -1, -1), AppSettings.Data().grabberWindow())
    }

    @Test fun thePlaceIsSavedWithItsArea() {
        val place = FloatingWindowPlace(x = 400, y = 900, width = 600, areaWidth = 1080, areaHeight = 1971)
        val saved = UsbGrabberWindowPlacement.withPlace(AppSettings.Data(), place)
        assertEquals(listOf(400, 900, 600, 1080, 1971), saved.grabberWindow())
        assertEquals(place, UsbGrabberWindowPlacement.savedPlace(saved))
        assertEquals(AppSettings.Data().streamPreviewWindowWidth, saved.streamPreviewWindowWidth)
    }

    @Test fun aWindowNeverPlacedHasNoPlace() = assertNull(UsbGrabberWindowPlacement.savedPlace(AppSettings.Data()))

    // Saved before 1.12.0: kept, without its area (FloatingWindowPlacementTest, the grabber's cases).
    @Test fun aPlaceSavedWithoutItsAreaIsKept() {
        val place = UsbGrabberWindowPlacement.savedPlace(AppSettings.Data(usbGrabberWindowX = 400, usbGrabberWindowY = 900, usbGrabberWindowWidth = 600))
        assertEquals(FloatingWindowPlace(400, 900, 600, -1, -1), place)
        assertFalse(place!!.hasArea)
    }
}
