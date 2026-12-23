package info.dvkr.screenstream.localrecording

import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CaptureLockTest {

    private val idle = RecordingState.Idle()
    private val recording = RecordingState.Recording(startedAtElapsedRealtimeMs = 0L, segmentIndex = 2, audio = RecordingAudio.MUTED)

    @Test
    fun nothingHeldLocksNothing() {
        assertNull(CaptureLock.of(streaming = false, capturing = false, recording = idle))
        assertNull(CaptureLock.of(streaming = false, capturing = false, recording = RecordingState.Idle(RecordingError.NO_SPACE)))
    }

    @Test
    fun aModuleWithoutRecordingBehavesAsBefore() {
        // StreamingModule.isCapturing defaults to isStreaming.
        assertEquals(CaptureLock.STREAM, CaptureLock.of(streaming = true, capturing = true, recording = idle))
    }

    @Test
    fun aRecordingLocksFromStartingToTheEndOfStopping() {
        assertEquals(CaptureLock.RECORDING, CaptureLock.of(streaming = false, capturing = false, recording = RecordingState.Starting))
        assertEquals(CaptureLock.RECORDING, CaptureLock.of(streaming = false, capturing = true, recording = recording))
        assertEquals(CaptureLock.RECORDING, CaptureLock.of(streaming = false, capturing = true, recording = RecordingState.Stopping))
    }

    @Test
    fun aCaptureUpWithoutAStreamCountsAsRecording() {
        assertEquals(CaptureLock.RECORDING, CaptureLock.of(streaming = false, capturing = true, recording = idle))
    }

    @Test
    fun streamAndRecording() {
        assertEquals(CaptureLock.STREAM_AND_RECORDING, CaptureLock.of(streaming = true, capturing = true, recording = recording))
        assertEquals(CaptureLock.STREAM_AND_RECORDING, CaptureLock.of(streaming = true, capturing = true, recording = RecordingState.Starting))
    }

    @Test
    fun everyLockHasItsOwnTexts() {
        assertEquals(CaptureLock.entries.size, CaptureLock.entries.map { it.videoSourceLockedRes() }.toSet().size)
        assertEquals(CaptureLock.entries.size, CaptureLock.entries.map { it.updateBlockedRes() }.toSet().size)
    }
}
