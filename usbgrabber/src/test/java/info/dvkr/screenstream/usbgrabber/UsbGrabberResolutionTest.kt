package info.dvkr.screenstream.usbgrabber

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UsbGrabberResolutionTest {

    // parse / format

    @Test
    fun formatGivesWidthXHeight() {
        assertEquals("800x600", UsbGrabberResolution(800, 600).format())
        assertEquals("640x480", UsbGrabberResolution(640, 480).toString())
    }

    @Test
    fun parseReadsWhatFormatWrites() {
        listOf(UsbGrabberResolution(800, 600), UsbGrabberResolution(352, 288), UsbGrabberResolution(1920, 1080)).forEach {
            assertEquals(it, UsbGrabberResolution.parse(it.format()))
        }
    }

    @Test
    fun parseToleratesCaseAndSpaces() {
        assertEquals(UsbGrabberResolution(640, 480), UsbGrabberResolution.parse(" 640X480 "))
        assertEquals(UsbGrabberResolution(640, 480), UsbGrabberResolution.parse("640 x 480"))
    }

    @Test
    fun emptyMeansAutomatic() {
        assertNull(UsbGrabberResolution.parse(""))
        assertNull(UsbGrabberResolution.parse("   "))
        assertNull(UsbGrabberResolution.parse(null))
    }

    @Test
    fun malformedOrNonPositiveValuesReadAsAutomatic() {
        listOf("auto", "640", "640x", "x480", "640x480x3", "640*480", "-640x480", "0x480", "640x0", "640.5x480", "123456x480")
            .forEach { assertNull(UsbGrabberResolution.parse(it), "\"$it\"") }
    }

    // UsbGrabberResolutions.effective

    private val offered = UsbGrabberResolutions(
        available = listOf(UsbGrabberResolution(800, 600), UsbGrabberResolution(640, 480)),
        automatic = UsbGrabberResolution(800, 600)
    )

    @Test
    fun effectiveIsThePreferredSizeWhenOffered() {
        assertEquals(UsbGrabberResolution(640, 480), offered.effective(UsbGrabberResolution(640, 480)))
    }

    @Test
    fun effectiveIsAutomaticWithoutAPreferenceOrForASizeNotOffered() {
        assertEquals(UsbGrabberResolution(800, 600), offered.effective(null))
        assertEquals(UsbGrabberResolution(800, 600), offered.effective(UsbGrabberResolution(1280, 720)))
        assertNull(UsbGrabberResolutions(emptyList(), null).effective(UsbGrabberResolution(640, 480)))
    }
}
