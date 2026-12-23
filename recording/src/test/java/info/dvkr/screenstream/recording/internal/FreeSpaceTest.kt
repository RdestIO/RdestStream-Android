package info.dvkr.screenstream.recording.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FreeSpaceTest {

    @Test
    fun thresholdIsFiveHundredMebibytes() {
        assertEquals(500L * 1024 * 1024, FreeSpace.MIN_BYTES)
    }

    @Test
    fun belowThresholdIsNotEnough() {
        assertFalse(FreeSpace.isEnough(FreeSpace.MIN_BYTES - 1))
        assertFalse(FreeSpace.isEnough(0))
    }

    @Test
    fun atOrAboveThresholdIsEnough() {
        assertTrue(FreeSpace.isEnough(FreeSpace.MIN_BYTES))
        assertTrue(FreeSpace.isEnough(96_478L * 1024 * 1024))
    }

    @Test
    fun availableBytesIsAvailableBlocksTimesFragmentSize() {
        assertEquals(128_000L * 4096, FreeSpace.availableBytes(128_000L, 4096L))
        assertFalse(FreeSpace.isEnough(FreeSpace.availableBytes(127_999L, 4096L)))
        assertTrue(FreeSpace.isEnough(FreeSpace.availableBytes(128_000L, 4096L)))
    }

    @Test
    fun availableBytesSaturatesAndTreatsNonsenseAsZero() {
        assertEquals(Long.MAX_VALUE, FreeSpace.availableBytes(Long.MAX_VALUE / 2, 4096L))
        assertEquals(0L, FreeSpace.availableBytes(-1L, 4096L))
        assertEquals(0L, FreeSpace.availableBytes(100L, 0L))
    }

    @Test
    fun periodicCheckRunsEveryThirtySeconds() {
        assertEquals(30_000L, FreeSpace.CHECK_INTERVAL_MS)
    }
}
