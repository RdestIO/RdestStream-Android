package info.dvkr.screenstream.usbgrabber

import kotlin.test.Test
import kotlin.test.assertEquals

class UsbGrabberPreviewScaleTest {

    private fun size(frameWidth: Int, frameHeight: Int, pictureWidth: Int, pictureHeight: Int, scale: UsbGrabberPreviewScale) =
        usbGrabberPreviewSize(frameWidth.toFloat(), frameHeight.toFloat(), pictureWidth, pictureHeight, scale)

    @Test
    fun aFourByThreePictureFitsALandscapePhoneWithBarsLeftAndRight() {
        assertEquals(UsbGrabberPreviewSize(1440F, 1080F), size(2400, 1080, 800, 600, UsbGrabberPreviewScale.FIT))
    }

    @Test
    fun aFourByThreePictureFillsALandscapePhoneCutTopAndBottom() {
        assertEquals(UsbGrabberPreviewSize(2400F, 1800F), size(2400, 1080, 800, 600, UsbGrabberPreviewScale.FILL))
    }

    @Test
    fun aWidePictureFitsATallFrameWithBarsTopAndBottom() {
        assertEquals(UsbGrabberPreviewSize(1080F, 720F), size(1080, 2400, 720, 480, UsbGrabberPreviewScale.FIT))
        assertEquals(UsbGrabberPreviewSize(3600F, 2400F), size(1080, 2400, 720, 480, UsbGrabberPreviewScale.FILL))
    }

    @Test
    fun aPictureOfTheFramesShapeCoversItExactlyEitherWay() {
        assertEquals(UsbGrabberPreviewSize(1600F, 1200F), size(1600, 1200, 800, 600, UsbGrabberPreviewScale.FIT))
        assertEquals(UsbGrabberPreviewSize(1600F, 1200F), size(1600, 1200, 800, 600, UsbGrabberPreviewScale.FILL))
    }

    @Test
    fun theFittedSideMatchesTheFrameExactly() {
        // 1000 / 720 is not exact in floating point; the side it came from must still be the frame's own.
        val fit = size(1000, 1000, 720, 576, UsbGrabberPreviewScale.FIT)
        assertEquals(1000F, fit.width)
        assertEquals(800F, fit.height, 0.01F)
        val fill = size(1000, 1000, 720, 576, UsbGrabberPreviewScale.FILL)
        assertEquals(1000F, fill.height)
        assertEquals(1250F, fill.width, 0.01F)
    }

    @Test
    fun aPictureWithoutAUsableSizeFillsTheFrame() {
        assertEquals(UsbGrabberPreviewSize(2400F, 1080F), size(2400, 1080, 0, 600, UsbGrabberPreviewScale.FIT))
        assertEquals(UsbGrabberPreviewSize(2400F, 1080F), size(2400, 1080, 800, -1, UsbGrabberPreviewScale.FILL))
    }

    @Test
    fun anEmptyFrameGivesAnEmptySize() {
        assertEquals(UsbGrabberPreviewSize(0F, 1080F), size(0, 1080, 800, 600, UsbGrabberPreviewScale.FIT))
        assertEquals(UsbGrabberPreviewSize(0F, 0F), size(-5, 0, 800, 600, UsbGrabberPreviewScale.FILL))
    }
}
