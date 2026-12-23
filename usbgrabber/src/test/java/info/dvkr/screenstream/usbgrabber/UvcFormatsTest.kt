package info.dvkr.screenstream.usbgrabber

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UvcFormatsTest {

    private fun mjpeg(width: Int, height: Int, vararg fps: Int) = UvcFrameSize(FRAME_TYPE_MJPEG, width, height, fps.toList())
    private fun yuyv(width: Int, height: Int, vararg fps: Int) = UvcFrameSize(FRAME_TYPE_UNCOMPRESSED, width, height, fps.toList())

    // chooseFormat

    @Test
    fun ms2106GetsFullSizeMjpegAt25() {
        // MacroSilicon MS2106 as dumped on linux-media (2023): MJPEG 720x480, 640x480, 480x320 at 25 fps or
        // less, YUYV only at 480x320.
        val sizes = listOf(
            mjpeg(720, 480, 25, 20, 15, 10, 5),
            mjpeg(640, 480, 25, 20, 15, 10, 5),
            mjpeg(480, 320, 25, 15),
            yuyv(480, 320, 25, 15),
        )
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 720, 480, 25), chooseFormat(sizes))
    }

    @Test
    fun mjpegWinsOverALargerUncompressedSize() {
        val sizes = listOf(yuyv(720, 576, 25), mjpeg(640, 480, 30))
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 640, 480, 30), chooseFormat(sizes))
    }

    @Test
    fun areaIsCappedAt800x600() {
        val sizes = listOf(mjpeg(1920, 1080, 30), mjpeg(1280, 720, 30), mjpeg(720, 576, 25), mjpeg(720, 480, 30))
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 720, 576, 25), chooseFormat(sizes))
    }

    @Test
    fun nativeModeOfAn800x600GrabberIsChosen() {
        // A 18ec:9186 CVBS grabber as seen on a device: its smaller modes are a crop of the 800x600 picture.
        val sizes = listOf(mjpeg(800, 600, 60), mjpeg(352, 288, 60), mjpeg(320, 240, 60), mjpeg(640, 480, 60, 30))
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 800, 600, 60), chooseFormat(sizes))
    }

    @Test
    fun widthAndHeightAreCappedEachOnItsOwn() {
        // 960x450 has less area than 800x600 but is wider than 800.
        val sizes = listOf(mjpeg(960, 450, 30), mjpeg(640, 360, 30))
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 640, 360, 30), chooseFormat(sizes))
    }

    @Test
    fun frameRateIsTheHighestUpTo60() {
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 640, 480, 60), chooseFormat(listOf(mjpeg(640, 480, 120, 60, 30, 15))))
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 640, 480, 50), chooseFormat(listOf(mjpeg(640, 480, 50, 25))))
    }

    @Test
    fun aSizeOfferedOnlyAbove60GetsItsSlowestRate() {
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 640, 480, 90), chooseFormat(listOf(mjpeg(640, 480, 120, 90))))
    }

    @Test
    fun withNothingWithinTheCapTheSmallestLargerMjpegIsUsed() {
        val sizes = listOf(mjpeg(1920, 1080, 30), mjpeg(1280, 720, 60, 30), yuyv(1280, 720, 10))
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 1280, 720, 60), chooseFormat(sizes))
    }

    @Test
    fun withoutMjpegTheLargestFittingUncompressedSizeIsUsed() {
        val sizes = listOf(yuyv(320, 240, 30), yuyv(640, 480, 30, 15), yuyv(1280, 720, 10))
        assertEquals(UvcMode(FRAME_TYPE_UNCOMPRESSED, 640, 480, 30), chooseFormat(sizes))
    }

    @Test
    fun nothingUsableGivesNull() {
        assertNull(chooseFormat(emptyList()))
        assertNull(chooseFormat(listOf(mjpeg(720, 480))))
        assertNull(chooseFormat(listOf(mjpeg(720, 480, 0))))
        assertNull(chooseFormat(listOf(mjpeg(0, 480, 25))))
        assertNull(chooseFormat(listOf(UvcFrameSize(0x11, 720, 480, listOf(25))))) // frame-based: the library cannot decode it
    }

    // chooseFormat with a preferred size

    // The 18ec:9186 grabber's mode list, as seen on the user's device.
    private val grabber18ec9186 = listOf(mjpeg(800, 600, 60), mjpeg(352, 288, 60), mjpeg(320, 240, 60), mjpeg(640, 480, 60, 30))

    @Test
    fun anOfferedPreferredSizeWins() {
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 640, 480, 60), chooseFormat(grabber18ec9186, UsbGrabberResolution(640, 480)))
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 320, 240, 60), chooseFormat(grabber18ec9186, UsbGrabberResolution(320, 240)))
    }

    @Test
    fun aPreferredSizeNotOfferedFallsBackToTheAutomaticChoice() {
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 800, 600, 60), chooseFormat(grabber18ec9186, UsbGrabberResolution(1280, 720)))
        // Same area as an offered size, other shape: still not offered.
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 800, 600, 60), chooseFormat(grabber18ec9186, UsbGrabberResolution(480, 640)))
    }

    @Test
    fun withoutAPreferenceTheAutomaticChoiceStands() {
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 800, 600, 60), chooseFormat(grabber18ec9186, null))
        assertEquals(chooseFormat(grabber18ec9186), chooseFormat(grabber18ec9186, null))
    }

    @Test
    fun aPreferredSizeAboveTheCapWinsWhenOffered() {
        val sizes = listOf(mjpeg(1920, 1080, 30), mjpeg(1280, 720, 60, 30), mjpeg(720, 576, 25))
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 1280, 720, 60), chooseFormat(sizes, UsbGrabberResolution(1280, 720)))
    }

    @Test
    fun aPreferredSizeIsTakenAsMjpegFirstThenUncompressed() {
        val sizes = listOf(yuyv(640, 480, 30), mjpeg(640, 480, 25), mjpeg(720, 480, 25), yuyv(320, 240, 30))
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 640, 480, 25), chooseFormat(sizes, UsbGrabberResolution(640, 480)))
        // Offered only uncompressed: that wins over the automatic MJPEG choice.
        assertEquals(UvcMode(FRAME_TYPE_UNCOMPRESSED, 320, 240, 30), chooseFormat(sizes, UsbGrabberResolution(320, 240)))
    }

    @Test
    fun aPreferredSizeWithoutAUsableRateCountsAsNotOffered() {
        val sizes = listOf(mjpeg(800, 600, 25), mjpeg(640, 480, 0), UvcFrameSize(0x11, 352, 288, listOf(25)))
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 800, 600, 25), chooseFormat(sizes, UsbGrabberResolution(640, 480)))
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 800, 600, 25), chooseFormat(sizes, UsbGrabberResolution(352, 288)))
        assertNull(chooseFormat(emptyList(), UsbGrabberResolution(640, 480)))
    }

    // resolutionsOf

    @Test
    fun resolutionsOfThe18ec9186GrabberAreListedLargestFirst() {
        assertEquals(
            UsbGrabberResolutions(
                available = listOf(
                    UsbGrabberResolution(800, 600), UsbGrabberResolution(640, 480),
                    UsbGrabberResolution(352, 288), UsbGrabberResolution(320, 240)
                ),
                automatic = UsbGrabberResolution(800, 600)
            ),
            resolutionsOf(grabber18ec9186)
        )
    }

    @Test
    fun resolutionsAreDistinctAndOnlyMjpegOrUncompressedWithAUsableRate() {
        val sizes = listOf(
            yuyv(720, 576, 25), mjpeg(640, 480, 30), yuyv(640, 480, 15), mjpeg(640, 360, 30),
            mjpeg(1280, 720, 0), UvcFrameSize(0x11, 1920, 1080, listOf(30))
        )
        val resolutions = resolutionsOf(sizes)
        assertEquals(
            listOf(UsbGrabberResolution(720, 576), UsbGrabberResolution(640, 480), UsbGrabberResolution(640, 360)),
            resolutions.available
        )
        // MJPEG first, so automatic is not simply the largest listed size.
        assertEquals(UsbGrabberResolution(640, 480), resolutions.automatic)
    }

    @Test
    fun equalAreasAreOrderedWiderFirst() {
        val resolutions = resolutionsOf(listOf(mjpeg(480, 640, 30), mjpeg(640, 480, 30)))
        assertEquals(listOf(UsbGrabberResolution(640, 480), UsbGrabberResolution(480, 640)), resolutions.available)
    }

    @Test
    fun noUsableSizeGivesAnEmptyListAndNoAutomaticChoice() {
        assertEquals(UsbGrabberResolutions(emptyList(), null), resolutionsOf(emptyList()))
        assertEquals(UsbGrabberResolutions(emptyList(), null), resolutionsOf(listOf(mjpeg(720, 480, 0))))
    }

    // parseUvcFrameSizes

    @Test
    fun descriptorsGiveTheVideoStreamingFrameSizesOnly() {
        val sizes = parseUvcFrameSizes(grabberDescriptors())
        assertEquals(
            listOf(
                mjpeg(720, 480, 25, 20, 15),
                mjpeg(640, 480, 30),
                yuyv(480, 320, 30, 5), // continuous range: its fastest and slowest rate
            ),
            sizes
        )
        assertEquals(UvcMode(FRAME_TYPE_MJPEG, 720, 480, 25), chooseFormat(sizes))
    }

    @Test
    fun truncatedDescriptorsKeepWhatWasReadBeforeTheCut() {
        val full = grabberDescriptors()
        val cut = full.copyOf(indexOfSecondMjpegFrame(full) + 10)
        assertEquals(listOf(mjpeg(720, 480, 25, 20, 15)), parseUvcFrameSizes(cut))
    }

    @Test
    fun aZeroLengthDescriptorEndsTheWalk() {
        val full = grabberDescriptors()
        val broken = full.copyOf().also { it[indexOfSecondMjpegFrame(full)] = 0 }
        assertEquals(listOf(mjpeg(720, 480, 25, 20, 15)), parseUvcFrameSizes(broken))
        assertEquals(emptyList<UvcFrameSize>(), parseUvcFrameSizes(ByteArray(0)))
    }

    // A descriptor set shaped like an MS2106 one: VideoControl, VideoStreaming with an MJPEG and an
    // uncompressed format, and an audio function. Class-specific descriptors with frame-like subtypes are
    // planted under VideoControl (5 = Processing Unit) and Audio, padded to frame length, to prove that
    // only VideoStreaming ones count.
    private fun grabberDescriptors(): ByteArray = descriptorBlob(
        listOf(0x01, 0x00, 0x02, 0xEF, 0x02, 0x01, 0x40, 0x4D, 0x53, 0x21, 0x00, 0x00, 0x01, 0x01, 0x02, 0x03, 0x01), // device
        listOf(0x02, 0x00, 0x00, 0x04, 0x01, 0x00, 0x80, 0xFA), // configuration (wTotalLength not checked)
        listOf(0x0B, 0x00, 0x02, 0x0E, 0x03, 0x00, 0x00), // interface association
        listOf(0x04, 0x00, 0x00, 0x01, 0x0E, 0x01, 0x00, 0x00), // VideoControl interface
        listOf(0x24, 0x01, 0x00, 0x01, 0x33, 0x00, 0x00, 0x6C, 0xDC, 0x02, 0x01, 0x01), // VC header
        listOf(0x24, 0x05) + List(23) { 0x02 }, // VC "Processing Unit", padded to 26 bytes
        listOf(0x05, 0x81, 0x03, 0x10, 0x00, 0x06), // interrupt endpoint
        listOf(0x04, 0x01, 0x00, 0x00, 0x0E, 0x02, 0x00, 0x00), // VideoStreaming interface, alt 0
        listOf(0x24, 0x01, 0x02, 0x00, 0x00, 0x82, 0x00, 0x02, 0x00, 0x00, 0x00, 0x01, 0x00), // VS input header
        listOf(0x24, 0x06, 0x01, 0x02, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00), // MJPEG format
        frame(FRAME_TYPE_MJPEG, 1, 720, 480, default = 400_000, intervals = listOf(400_000, 500_000, 666_666)),
        frame(FRAME_TYPE_MJPEG, 2, 640, 480, default = 333_333, intervals = listOf(333_333)),
        listOf(0x24, 0x04, 0x02, 0x01) + List(22) { 0x00 }, // uncompressed format (GUID etc. zeroed)
        frame(FRAME_TYPE_UNCOMPRESSED, 1, 480, 320, default = 333_333, intervals = listOf(333_333, 2_000_000, 333_333), continuous = true),
        listOf(0x24, 0x0D, 0x01, 0x01, 0x04), // color matching
        listOf(0x04, 0x01, 0x01, 0x01, 0x0E, 0x02, 0x00, 0x00), // VideoStreaming interface, alt 1
        listOf(0x05, 0x82, 0x05, 0x00, 0x0C, 0x01), // isochronous endpoint
        listOf(0x04, 0x02, 0x00, 0x00, 0x01, 0x01, 0x00, 0x00), // AudioControl interface
        listOf(0x04, 0x03, 0x00, 0x00, 0x01, 0x02, 0x00, 0x00), // AudioStreaming interface
        listOf(0x24, FRAME_TYPE_MJPEG) + List(23) { 0x03 }, // audio class-specific, padded to 26 bytes
    )

    private fun indexOfSecondMjpegFrame(blob: ByteArray): Int {
        var offset = 0
        var mjpegFrames = 0
        while (offset < blob.size) {
            if (blob[offset + 1].toInt() == 0x24 && blob[offset + 2].toInt() == FRAME_TYPE_MJPEG && blob[offset].toInt() >= 26) {
                if (++mjpegFrames == 2) return offset
            }
            offset += blob[offset].toInt() and 0xFF
        }
        error("No second MJPEG frame")
    }

    // Each entry is one descriptor without its bLength byte, which is prepended here.
    private fun descriptorBlob(vararg descriptors: List<Int>): ByteArray =
        descriptors.flatMap { listOf(it.size + 1) + it }.map { it.toByte() }.toByteArray()

    private fun frame(
        subtype: Int, index: Int, width: Int, height: Int, default: Long, intervals: List<Long>, continuous: Boolean = false
    ): List<Int> =
        listOf(0x24, subtype, index, 0x00) +
                le16(width) + le16(height) +
                le32(1_000_000) + le32(20_000_000) + le32(width.toLong() * height * 2) +
                le32(default) +
                listOf(if (continuous) 0 else intervals.size) +
                intervals.flatMap { le32(it) }

    private fun le16(value: Int): List<Int> = listOf(value and 0xFF, (value shr 8) and 0xFF)

    private fun le32(value: Long): List<Int> = (0 until 4).map { ((value shr (8 * it)) and 0xFF).toInt() }
}
