package info.dvkr.screenstream.localrecording

import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingState
import kotlin.test.Test
import kotlin.test.assertEquals

class RecordingCardButtonTest {

    private val recording = RecordingState.Recording(startedAtElapsedRealtimeMs = 1_000L, segmentIndex = 0, audio = RecordingAudio.ON)

    @Test
    fun idleOffersTheFolderPickerUntilAFolderIsChosenThenStart() {
        assertEquals(RecordingCardButton.CHOOSE_FOLDER, RecordingCardButton.of(RecordingState.Idle(), folderNotChosen = true))
        assertEquals(RecordingCardButton.START, RecordingCardButton.of(RecordingState.Idle(RecordingError.WRITE), folderNotChosen = false))
    }

    @Test
    fun aRunningRecordingStops() {
        assertEquals(RecordingCardButton.STOP, RecordingCardButton.of(RecordingState.Starting, folderNotChosen = false))
        assertEquals(RecordingCardButton.STOP, RecordingCardButton.of(recording, folderNotChosen = true))
    }

    @Test
    fun whileTheFileIsSavedTheButtonAbandonsTheSaving() {
        assertEquals(RecordingCardButton.ABANDON_SAVING, RecordingCardButton.of(RecordingState.Stopping, folderNotChosen = false))
        assertEquals(RecordingCardButton.ABANDON_SAVING, RecordingCardButton.of(RecordingState.Stopping, folderNotChosen = true))
    }
}
