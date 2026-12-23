package info.dvkr.screenstream.webrtc.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CaptureSizesTest {

    private val screen = CaptureSize(1080, 2160)

    @Test
    fun scaledCaptureSize_isTheStreamSizeOf180() {
        // Spike B's targets for 35 / 50 / 70 % of the Cat S62 Pro screen.
        assertEquals(CaptureSize(378, 756), scaledCaptureSize(1080, 2160, 35F))
        assertEquals(CaptureSize(540, 1080), scaledCaptureSize(1080, 2160, 50F))
        assertEquals(CaptureSize(756, 1512), scaledCaptureSize(1080, 2160, 70F))
        assertEquals(screen, scaledCaptureSize(1080, 2160, 100F))
        assertEquals(screen, scaledCaptureSize(1080, 2160, 0F))
        // Odd sides round down to even, never below 2.
        assertEquals(CaptureSize(334, 668), scaledCaptureSize(1080, 2160, 31F))
        assertEquals(CaptureSize(2, 2), scaledCaptureSize(3, 3, 1F))
    }

    @Test
    fun withoutRecording_streamSizeFramesGoThroughUntouched() {
        val sizes = StreamSizes(screen, CaptureSize(540, 1080))
        assertNull(sizes.streamSizeFor(540, 1080))
    }

    @Test
    fun fullSizeFrames_areScaledToTheStreamSize() {
        val sizes = StreamSizes(screen, CaptureSize(378, 756))
        assertEquals(CaptureSize(378, 756), sizes.streamSizeFor(1080, 2160))
    }

    @Test
    fun atFullResizeFactorNothingIsScaled() {
        assertNull(StreamSizes(screen, screen).streamSizeFor(1080, 2160))
    }

    @Test
    fun framesOfAnUnknownSizeGoThroughUntouched() {
        assertNull(StreamSizes(screen, CaptureSize(540, 1080)).streamSizeFor(720, 1440))
    }

    @Test
    fun aFrameCapturedBeforeARotationIsMappedByItsOwnSize() {
        val portrait = StreamSizes(screen, CaptureSize(540, 1080))
        val landscape = portrait.next(CaptureSize(2160, 1080), CaptureSize(1080, 540))
        assertEquals(CaptureSize(1080, 540), landscape.streamSizeFor(2160, 1080))
        assertEquals(CaptureSize(540, 1080), landscape.streamSizeFor(1080, 2160))
        assertNull(landscape.streamSizeFor(540, 1080))
        assertNull(landscape.streamSizeFor(1080, 540))
        // Only one step back is remembered.
        val back = landscape.next(screen, CaptureSize(540, 1080))
        assertEquals(CaptureSize(540, 1080), back.streamSizeFor(1080, 2160))
        assertEquals(CaptureSize(1080, 540), back.streamSizeFor(2160, 1080))
    }

    @Test
    fun theSameMappingAgainKeepsThePreviousOne() {
        val portrait = StreamSizes(screen, CaptureSize(540, 1080))
        val landscape = portrait.next(CaptureSize(2160, 1080), CaptureSize(1080, 540))
        val again = landscape.next(CaptureSize(2160, 1080), CaptureSize(1080, 540))
        assertTrue(again === landscape)
        assertEquals(CaptureSize(540, 1080), again.streamSizeFor(1080, 2160))
    }

    @Test
    fun grabberFramesGoThroughUntouched() {
        val grabber = CaptureSize(1920, 1080)
        assertNull(StreamSizes(grabber, grabber).streamSizeFor(1920, 1080))
    }

    @Test
    fun frameTimes_moveFromTheMonotonicToTheBootClock() {
        // Spike B: the two clocks differed by 1044.2 s on the test phone.
        val offset = 1_044_200_000_000L
        val nowMono = 893_735_138_105_730L
        assertEquals(893_735_131_534_115L + offset, RecordingClock.toElapsedRealtimeNs(893_735_131_534_115L, nowMono, nowMono + offset))
    }

    @Test
    fun aFrameTimeOnAnotherClock_isReplacedByTheArrivalTime() {
        val nowMono = 893_735_138_105_730L
        val nowBoot = nowMono + 1_044_200_000_000L
        assertEquals(nowBoot, RecordingClock.toElapsedRealtimeNs(nowBoot - 1_000L, nowMono, nowBoot))
        assertEquals(nowBoot, RecordingClock.toElapsedRealtimeNs(5_000L, nowMono, nowBoot))
    }

    @Test
    fun frameRateCap_drawsAtMost30FpsOutOf60() {
        val cap = FrameRateCap(30)
        val frameNs = 16_666_667L
        val drawn = (0 until 600).count { cap.accept(1_000_000_000L + it * frameNs) }
        assertEquals(300, drawn)
    }

    @Test
    fun frameRateCap_keeps30FpsWhenThe60FpsSourceSkipsFrames() {
        // Every 5th source frame missing (48 fps): no two neighbours missing, so every 33.3 ms slot still has a frame.
        val cap = FrameRateCap(30)
        val frameNs = 16_666_667L
        val drawn = (0 until 600).filter { it % 5 != 2 }.count { cap.accept(1_000_000_000L + it * frameNs) }
        assertEquals(300, drawn)
    }

    @Test
    fun frameRateCap_keeps30FpsWithFrameTimeJitter() {
        val cap = FrameRateCap(30)
        val frameNs = 16_666_667L
        val jitterNs = longArrayOf(0L, 3_000_000L, -2_500_000L, 1_000_000L, -3_000_000L, 2_000_000L)
        val drawn = (0 until 600).count { cap.accept(1_000_000_000L + it * frameNs + jitterNs[it % jitterNs.size]) }
        assertEquals(300, drawn)
    }

    @Test
    fun frameRateCap_drawsEveryFrameOfASlowerSource() {
        val cap = FrameRateCap(30)
        val drawn = (0 until 250).count { cap.accept(1_000_000_000L + it * 40_000_000L) }
        assertEquals(250, drawn)
    }

    @Test
    fun frameRateCap_drawsMaxFpsOutOfARegularFasterSource() {
        val cap = FrameRateCap(30)
        val frameNs = 8_333_334L
        val times = (0 until 1200).map { 1_000_000_000L + it * frameNs }.filter { cap.accept(it) }
        for (start in times) assertTrue(times.count { it >= start && it < start + 1_000_000_000L } <= 30)
        assertEquals(300, times.size)
    }

    @Test
    fun frameRateCap_staysNearMaxFpsOnAnIrregularSource() {
        // 60 fps with every 4th frame missing and +-5 ms jitter: 30 fps on average, at most 32 in any second.
        val cap = FrameRateCap(30)
        val frameNs = 16_666_667L
        val jitterNs = longArrayOf(5_000_000L, -5_000_000L, 2_000_000L, -4_000_000L, 0L, 4_500_000L, -1_000_000L)
        val source = (0 until 3600).filter { it % 4 != 1 }.map { 1_000_000_000L + it * frameNs + jitterNs[it % jitterNs.size] }
        val times = source.filter { cap.accept(it) }
        for (start in times) assertTrue(times.count { it >= start && it < start + 1_000_000_000L } <= 32)
        val fps = (times.size - 1) / ((times.last() - times.first()) / 1e9)
        assertTrue(fps in 29.5..30.01, "fps=$fps")
    }

    @Test
    fun frameRateCap_keepsTheCadenceOfAJitteryScreenSlightlyBelow60Fps() {
        // 59.8 fps, +-2 ms, no frame missing: every other frame, no 50 ms hole.
        val cap = FrameRateCap(30)
        val jitterNs = longArrayOf(2_000_000L, -2_000_000L, 1_000_000L, -1_500_000L, 0L, 1_500_000L, -500_000L)
        val times = (0 until 3588).map { 1_000_000_000L + (it * (1e9 / 59.8)).toLong() + jitterNs[it % jitterNs.size] }
            .filter { cap.accept(it) }
        val intervalsMs = times.zipWithNext { a, b -> (b - a) / 1e6 }
        assertEquals(0, intervalsMs.count { it > 42.0 })
        assertTrue(intervalsMs.count { it < 25.0 } <= 20, "short=${intervalsMs.count { it < 25.0 }}")
    }

    @Test
    fun frameRateCap_drawsEveryFrameOfASourceAtTheCapRateWithJitter() {
        // USB grabber: the cap is the source's own fps, frame times are arrival times. Only the second frame, 10 ms
        // early before any credit has built up, is skipped.
        val cap = FrameRateCap(30)
        val jitterNs = longArrayOf(5_000_000L, -5_000_000L, 3_000_000L, -4_000_000L, 0L, -5_000_000L, 5_000_000L)
        val drawn = (0 until 900).count { cap.accept(1_000_000_000L + it * 33_333_333L + jitterNs[it % jitterNs.size]) }
        assertEquals(899, drawn)
    }

    @Test
    fun frameRateCap_drawsTheFirstFrameAfterAStallAndMakesUpAtMostOneFrame() {
        val cap = FrameRateCap(30)
        assertTrue(cap.accept(1_000_000_000L))
        val frameNs = 16_666_667L
        val drawn = (0 until 60).count { cap.accept(1_300_000_000L + it * frameNs) }
        assertEquals(31, drawn)
    }

    @Test
    fun frameRateCap_neverAcceptsATimeAtOrBeforeTheLastDrawnOne() {
        val cap = FrameRateCap(30)
        assertTrue(cap.accept(1_000_000_000L))
        assertFalse(cap.accept(1_000_000_000L))
        assertFalse(cap.accept(999_000_000L))
        assertTrue(cap.accept(1_033_333_333L))
    }
}
