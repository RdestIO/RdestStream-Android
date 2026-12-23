package info.dvkr.screenstream.recording

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecordingStateTest {

    @Test
    fun theForegroundIsHeldFromTheFirstFileUntilTheLastOneIsFinal() {
        assertFalse(RecordingState.Idle().holdsForeground)
        assertFalse(RecordingState.Idle(RecordingError.WRITE).holdsForeground)
        assertFalse(RecordingState.Starting.holdsForeground)
        assertTrue(RecordingState.Recording(0L, 0, RecordingAudio.ON).holdsForeground)
        assertTrue(RecordingState.Stopping.holdsForeground)
    }
}
