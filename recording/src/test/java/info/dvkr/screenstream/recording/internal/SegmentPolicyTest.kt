package info.dvkr.screenstream.recording.internal

import info.dvkr.screenstream.recording.internal.SegmentPolicy.VideoAction
import kotlin.test.Test
import kotlin.test.assertEquals

class SegmentPolicyTest {

    private val tenMinutesUs = 10L * 60 * 1_000_000

    private fun action(start: Long?, pts: Long, key: Boolean, ready: Boolean = true, syncRequested: Boolean = false) =
        SegmentPolicy.videoAction(start, pts, key, ready, syncRequested)

    @Test
    fun rotationIntervalIsTenMinutes() {
        assertEquals(tenMinutesUs, SegmentPolicy.ROTATE_AFTER_US)
    }

    // before the first file of an input

    @Test
    fun framesAreDroppedUntilTheTrackFormatsAreKnown() {
        assertEquals(VideoAction.DROP, action(null, 0, key = true, ready = false))
        assertEquals(VideoAction.DROP, action(null, 0, key = false, ready = false))
    }

    @Test
    fun firstFileOpensOnAKeyFrame() {
        assertEquals(VideoAction.OPEN_FIRST, action(null, 5_000, key = true))
        assertEquals(VideoAction.OPEN_FIRST, action(null, 5_000, key = true, syncRequested = true))
    }

    @Test
    fun aDeltaFrameBeforeTheFirstFileAsksForAKeyFrameOnce() {
        assertEquals(VideoAction.DROP_AND_REQUEST_SYNC, action(null, 5_000, key = false))
        assertEquals(VideoAction.DROP, action(null, 5_000, key = false, syncRequested = true))
    }

    // while a file is open

    @Test
    fun framesBeforeTheThresholdAreWritten() {
        assertEquals(VideoAction.WRITE, action(1_000, 1_000, key = true))
        assertEquals(VideoAction.WRITE, action(1_000, 1_000 + tenMinutesUs - 1, key = false))
        assertEquals(VideoAction.WRITE, action(1_000, 1_000 + tenMinutesUs - 1, key = true))
    }

    @Test
    fun atTheThresholdADeltaFrameIsWrittenAndAKeyFrameRequestedOnce() {
        assertEquals(VideoAction.WRITE_AND_REQUEST_SYNC, action(1_000, 1_000 + tenMinutesUs, key = false))
        assertEquals(VideoAction.WRITE, action(1_000, 1_000 + tenMinutesUs + 33_333, key = false, syncRequested = true))
    }

    @Test
    fun theFirstKeyFrameAtOrAfterTheThresholdStartsTheNextFile() {
        assertEquals(VideoAction.ROTATE, action(1_000, 1_000 + tenMinutesUs, key = true))
        assertEquals(VideoAction.ROTATE, action(1_000, 1_000 + tenMinutesUs + 66_666, key = true, syncRequested = true))
    }

    @Test
    fun customIntervalIsHonoured() {
        assertEquals(VideoAction.ROTATE, SegmentPolicy.videoAction(0, 2_000_000, true, ready = true, syncRequested = false, rotateAfterUs = 2_000_000))
        assertEquals(VideoAction.WRITE, SegmentPolicy.videoAction(0, 1_999_999, true, ready = true, syncRequested = false, rotateAfterUs = 2_000_000))
    }
}
