package info.dvkr.screenstream.recording.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AudioClockTest {

    @Test
    fun anchorIsTheFrameAfterTheReadOnTheTimestampClock() {
        val clock = AudioClock(48_000)
        assertFalse(clock.isAnchored)
        // The timestamp says frame 960 was captured at t = 5 s; 2048 frames have been read so far.
        clock.anchor(timestampNs = 5_000_000_000L, timestampFramePosition = 960, framesRead = 2048)
        assertTrue(clock.isAnchored)
        // (2048 - 960) frames at 48 kHz = 22.666 ms after the timestamp.
        assertEquals(5_022_666L, clock.ptsUs(0))
    }

    @Test
    fun ptsAdvancesBySampleCount() {
        val clock = AudioClock(48_000)
        clock.anchorAt(1_000_000_000L)
        assertEquals(1_000_000L, clock.ptsUs(0))
        assertEquals(1_021_333L, clock.ptsUs(1024))
        assertEquals(2_000_000L, clock.ptsUs(48_000))
        // One hour later the pts is still exact (no accumulated rounding).
        assertEquals(1_000_000L + 3_600_000_000L, clock.ptsUs(48_000L * 3600))
    }

    @Test
    fun aSilentChunkIsDueWhenItsLastFrameIs() {
        val clock = AudioClock(48_000)
        clock.anchorAt(1_000_000_000L)
        // The first 1024-frame chunk ends 21.333 ms after the anchor.
        assertEquals(21_333_333L, clock.dueInNs(1024, nowNs = 1_000_000_000L))
        assertEquals(0L, clock.dueInNs(1024, nowNs = 1_021_333_333L))
        assertTrue(clock.dueInNs(1024, nowNs = 1_030_000_000L) < 0)
        // Paced this way, an hour of silence is exactly an hour of samples on the capture clock.
        assertEquals(0L, clock.dueInNs(48_000L * 3600, nowNs = 1_000_000_000L + 3_600_000_000_000L))
    }

    @Test
    fun silenceAfterALostMicrophoneContinuesTheMicrophonesTimeline() {
        // The microphone anchored the clock and delivered 10 chunks; silence goes on from frame 10 240, no gap, no overlap.
        val clock = AudioClock(48_000)
        clock.anchor(timestampNs = 2_000_000_000L, timestampFramePosition = 0, framesRead = 0)
        val lastMicPts = clock.ptsUs(9 * 1024L)
        val firstSilentPts = clock.ptsUs(10 * 1024L)
        assertEquals(21_333L, firstSilentPts - lastMicPts)
    }
}
