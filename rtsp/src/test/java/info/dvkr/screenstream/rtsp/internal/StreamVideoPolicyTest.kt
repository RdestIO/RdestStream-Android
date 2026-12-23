package info.dvkr.screenstream.rtsp.internal

import kotlin.test.Test
import kotlin.test.assertEquals

class StreamVideoPolicyTest {

    private val anyFps = 1..240
    private val anyBitrate = 1..240_000_000

    private fun autoSize(w: Int, h: Int, grabber: Boolean = false): Pair<Int, Int> =
        StreamVideoPolicy.scaledSize(w, h, StreamVideoPolicy.resizeFactor(auto = true, grabber, w, h, resizePercent = 50F))

    private fun autoBitrate(w: Int, h: Int, fps: Int): Int =
        StreamVideoPolicy.bitrate(auto = true, w, h, fps, storedBitrate = 4_500_000, encoderRange = anyBitrate)

    @Test
    fun screensAreScaledDownToALongSideOf1280() {
        assertEquals(576 to 1280, autoSize(1080, 2400)); assertEquals(720 to 1280, autoSize(1080, 1920))
        assertEquals(720 to 1280, autoSize(720, 1280)); assertEquals(1280 to 800, autoSize(1920, 1200))
    }

    @Test
    fun aGrabberKeepsItsOwnSize() {
        assertEquals(800 to 600, autoSize(800, 600, grabber = true)); assertEquals(1920 to 1080, autoSize(1920, 1080, grabber = true))
    }

    @Test
    fun theRateIs15AndAGrabberNeverRunsFaster() {
        assertEquals(15, StreamVideoPolicy.fps(grabber = false, fps = StreamVideoPolicy.AUTO_FPS, sourceFps = null, encoderRange = anyFps))
        assertEquals(15, StreamVideoPolicy.fps(grabber = true, fps = StreamVideoPolicy.AUTO_FPS, sourceFps = 30, encoderRange = anyFps))
    }

    @Test
    fun theBitrateIs012BitPerPixelPerFrame() {
        assertEquals(1_327_104, autoBitrate(576, 1280, 15)); assertEquals(1_658_880, autoBitrate(720, 1280, 15))
        assertEquals(1_843_200, autoBitrate(1280, 800, 15)); assertEquals(864_000, autoBitrate(800, 600, 15))
        assertEquals(3_732_480, autoBitrate(1920, 1080, 15))
    }

    @Test
    fun theLongSideLandsOnTheLimitAndSmallerScreensStay() {
        for (long in 1281..4000) assertEquals(1280, autoSize(long * 9 / 20, long).second, "long=$long")
        assertEquals(591 to 1280, autoSize(1080, 2340))
        assertEquals(480 to 800, autoSize(480, 800)); assertEquals(1280 to 720, autoSize(1280, 720))
    }

    @Test
    fun aTurnedPictureKeepsItsSizeAndBitrate() {
        assertEquals(1280 to 576, autoSize(2400, 1080))
        assertEquals(autoBitrate(576, 1280, 15), autoBitrate(1280, 576, 15))
    }

    @Test
    fun aSlowGrabberKeepsItsRateAndTheBitrateFollows() {
        assertEquals(10, StreamVideoPolicy.fps(grabber = true, fps = 15, sourceFps = 10, encoderRange = anyFps))
        assertEquals(576_000, autoBitrate(800, 600, 10))
        assertEquals(15, StreamVideoPolicy.fps(grabber = true, fps = 15, sourceFps = null, encoderRange = anyFps))
        assertEquals(15, StreamVideoPolicy.fps(grabber = true, fps = 15, sourceFps = 0, encoderRange = anyFps))
    }

    @Test
    fun theEncoderRangeHasTheLastWord() {
        assertEquals(2_000_000, StreamVideoPolicy.bitrate(true, 1920, 1080, 15, 4_500_000, 64_000..2_000_000))
        assertEquals(20, StreamVideoPolicy.fps(grabber = false, fps = 15, sourceFps = null, encoderRange = 20..60))
    }

    @Test
    fun withDebugOptionsOnTheStoredValuesDecideAsBefore() {
        assertEquals(0.5F, StreamVideoPolicy.resizeFactor(auto = false, grabber = false, 1080, 2400, resizePercent = 50F))
        assertEquals(1F, StreamVideoPolicy.resizeFactor(auto = false, grabber = true, 1920, 1080, resizePercent = 50F))
        assertEquals(25, StreamVideoPolicy.fps(grabber = true, fps = 30, sourceFps = 25, encoderRange = anyFps))
        assertEquals(4_500_000, StreamVideoPolicy.bitrate(false, 640, 1280, 15, 4_500_000, anyBitrate))
        assertEquals(3_000_000, StreamVideoPolicy.bitrate(false, 640, 1280, 15, 4_500_000, 64_000..3_000_000))
    }
}
