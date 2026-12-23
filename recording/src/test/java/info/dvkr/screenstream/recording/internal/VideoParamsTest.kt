package info.dvkr.screenstream.recording.internal

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VideoParamsTest {

    // bitrate

    @Test
    fun bitrateIsPointTwelveBitsPerPixelPerFrame() {
        assertEquals(8_398_080, VideoParams.bitrate(1080, 2160, 30, 1, 100_000_000))
        assertEquals(3_732_480, VideoParams.bitrate(1920, 1080, 15, 1, 100_000_000))
    }

    @Test
    fun bitrateIsClampedToTheCodecRange() {
        assertEquals(20_000_000, VideoParams.bitrate(3840, 2160, 60, 64_000, 20_000_000))
        assertEquals(64_000, VideoParams.bitrate(160, 120, 1, 64_000, 20_000_000))
    }

    @Test
    fun bitrateDoesNotOverflowForHugeInputs() {
        assertEquals(Int.MAX_VALUE, VideoParams.bitrate(30_000, 30_000, 240, 1, Int.MAX_VALUE))
    }

    // size

    private fun limits(maxWidth: Int, maxHeight: Int) = { w: Int, h: Int -> w <= maxWidth && h <= maxHeight && w % 2 == 0 && h % 2 == 0 }

    @Test
    fun supportedSizeIsKept() {
        assertEquals(VideoSize(1080, 2160), VideoParams.size(1080, 2160, 3840, 3840, limits(3840, 3840)))
    }

    @Test
    fun oddSizeIsRoundedDownToEven() {
        assertEquals(VideoSize(1080, 2160), VideoParams.size(1081, 2161, 3840, 3840, limits(3840, 3840)))
        assertEquals(VideoSize(718, 1438), VideoParams.size(719, 1439, 3840, 3840, limits(3840, 3840)))
    }

    @Test
    fun portraitSizeAboveALandscapeOnlyLimitIsReducedProportionally() {
        // A codec capped at 1920 x 1088 cannot take a 1080 x 2160 portrait capture: the height decides.
        assertEquals(VideoSize(544, 1088), VideoParams.size(1080, 2160, 1920, 1088, limits(1920, 1088)))
    }

    @Test
    fun widthLimitReducesProportionally() {
        assertEquals(VideoSize(1920, 1080), VideoParams.size(3840, 2160, 1920, 4096, limits(1920, 4096)))
    }

    @Test
    fun reductionFindsTheLargestProportionalSizeTheCodecAccepts() {
        // Limits that are not a simple width/height cap: a macroblock budget (1920 x 1088 worth of pixels).
        val budget = 1920 * 1088
        val supported = { w: Int, h: Int -> w * h <= budget && w <= 4096 && h <= 4096 && w % 2 == 0 && h % 2 == 0 }
        val size = assertNotNull(VideoParams.size(2160, 3840, 4096, 4096, supported))
        assertTrue(size.width * size.height <= budget)
        assertTrue(abs(size.width.toDouble() / size.height - 2160.0 / 3840.0) < 0.01, "aspect kept: $size")
        // The next proportional step up (long side + 2 px) would not fit.
        val nextLong = size.height + 2
        val nextWidth = VideoParams.evenDown(Math.round(2160.0 * nextLong / 3840).toInt())
        assertTrue(nextWidth * nextLong > budget, "largest: $size")
    }

    @Test
    fun reductionHonoursAlignmentRulesOfThePredicate() {
        val supported = { w: Int, h: Int -> w <= 1280 && h <= 1280 && w % 16 == 0 && h % 16 == 0 }
        val size = assertNotNull(VideoParams.size(1080, 2160, 1280, 1280, supported))
        assertEquals(0, size.width % 16)
        assertEquals(0, size.height % 16)
        assertTrue(size.height <= 1280)
    }

    @Test
    fun nothingSupportedGivesNull() {
        assertNull(VideoParams.size(1080, 2160, 1920, 1088) { _, _ -> false })
    }

    @Test
    fun nonPositiveSizeGivesNull() {
        assertNull(VideoParams.size(0, 2160, 3840, 3840, limits(3840, 3840)))
        assertNull(VideoParams.size(1080, -2, 3840, 3840, limits(3840, 3840)))
    }

    @Test
    fun repeatPreviousFrameWaitsWellPastTheFramePeriod() {
        // A real frame arriving late must never be preceded by a repeat: the delay is far above one frame period.
        assertEquals(200_000L, VideoParams.repeatPreviousFrameAfterUs(30))
        assertEquals(200_000L, VideoParams.repeatPreviousFrameAfterUs(15))
        assertEquals(200_000L, VideoParams.repeatPreviousFrameAfterUs(60))
        for (fps in 1..120) assertTrue(VideoParams.repeatPreviousFrameAfterUs(fps) >= 3 * 1_000_000L / fps, "fps=$fps")
    }

    @Test
    fun repeatPreviousFrameOfASlowSourceIsThreeFramePeriods() {
        // A grabber format below 15 fps: 200 ms would be shorter than three of its frames.
        assertEquals(333_333L, VideoParams.repeatPreviousFrameAfterUs(9))
        assertEquals(3_000_000L, VideoParams.repeatPreviousFrameAfterUs(1))
        assertEquals(3_000_000L, VideoParams.repeatPreviousFrameAfterUs(0))
    }
}
