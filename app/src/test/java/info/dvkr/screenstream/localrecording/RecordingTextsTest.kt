package info.dvkr.screenstream.localrecording

import info.dvkr.screenstream.R
import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingFolder
import info.dvkr.screenstream.recording.RecordingState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecordingTextsTest {

    @Test
    fun everyErrorHasItsOwnMessage() {
        assertEquals(RecordingError.entries.size, RecordingError.entries.map { it.messageRes() }.toSet().size)
    }

    @Test
    fun onlyAFolderProblemOffersToChooseTheFolder() =
        assertEquals(setOf(RecordingError.NO_FOLDER, RecordingError.FOLDER_UNAVAILABLE), RecordingError.entries.filter { it.offersFolderChoice() }.toSet())

    @Test
    fun aGoodPickClearsAFolderErrorAndNothingElse() {
        val running = RecordingState.Recording(1_000L, 0, RecordingAudio.ON)
        assertTrue(folderPickClearsError(RecordingState.Idle(RecordingError.FOLDER_UNAVAILABLE), RecordingFolder.Probe.Ok))
        assertTrue(folderPickClearsError(RecordingState.Idle(RecordingError.NO_FOLDER), RecordingFolder.Probe.Ok))
        assertFalse(folderPickClearsError(RecordingState.Idle(RecordingError.ENCODER), RecordingFolder.Probe.Ok))
        assertFalse(folderPickClearsError(RecordingState.Idle(), RecordingFolder.Probe.Ok))
        assertFalse(folderPickClearsError(RecordingState.Idle(RecordingError.FOLDER_UNAVAILABLE), RecordingFolder.Probe.NotWritable))
        assertFalse(folderPickClearsError(running, RecordingFolder.Probe.Ok))
    }

    // With no folder chosen the card's main action is the picker already.
    @Test
    fun theErrorRowOffersTheFolderOnlyWhereTheCardDoesNot() {
        val chosen = RecordingFolderLabel.Chosen("primary:Rec", found = false)
        assertTrue(RecordingError.FOLDER_UNAVAILABLE.offersFolderChoiceBeside(chosen))
        assertTrue(RecordingError.FOLDER_UNAVAILABLE.offersFolderChoiceBeside(RecordingFolderLabel.Unknown))
        assertFalse(RecordingError.FOLDER_UNAVAILABLE.offersFolderChoiceBeside(RecordingFolderLabel.NotChosen))
        assertFalse(RecordingError.NO_FOLDER.offersFolderChoiceBeside(RecordingFolderLabel.NotChosen))
        assertFalse(RecordingError.WRITE.offersFolderChoiceBeside(chosen))
    }

    // The folder setting has no dismiss of its own: a folder the provider finds again takes the error's place.
    @Test
    fun theFolderSettingNamesAFolderErrorUntilTheFolderIsFoundAgain() {
        val unavailable = RecordingState.Idle(RecordingError.FOLDER_UNAVAILABLE)
        assertEquals(RecordingError.FOLDER_UNAVAILABLE, folderSettingError(unavailable, RecordingFolderLabel.Chosen("primary:Rec", found = false)))
        assertEquals(RecordingError.FOLDER_UNAVAILABLE, folderSettingError(unavailable, RecordingFolderLabel.Unknown))
        assertEquals(RecordingError.FOLDER_UNAVAILABLE, folderSettingError(unavailable, RecordingFolderLabel.NotChosen))
        assertNull(folderSettingError(unavailable, RecordingFolderLabel.Chosen("Rec", found = true)))

        val noFolder = RecordingState.Idle(RecordingError.NO_FOLDER)
        assertEquals(RecordingError.NO_FOLDER, folderSettingError(noFolder, RecordingFolderLabel.NotChosen))
        assertNull(folderSettingError(noFolder, RecordingFolderLabel.Chosen("Rec", found = true)))

        assertNull(folderSettingError(RecordingState.Idle(RecordingError.WRITE), RecordingFolderLabel.Chosen("primary:Rec", found = false)))
        assertNull(folderSettingError(RecordingState.Recording(1_000L, 0, RecordingAudio.ON), RecordingFolderLabel.Unknown))
    }

    @Test
    fun elapsedUnderAnHour() {
        assertEquals("0:00", formatRecordingElapsed(0L))
        assertEquals("0:00", formatRecordingElapsed(999L))
        assertEquals("0:01", formatRecordingElapsed(1_000L))
        assertEquals("0:59", formatRecordingElapsed(59_999L))
        assertEquals("1:00", formatRecordingElapsed(60_000L))
        assertEquals("59:59", formatRecordingElapsed(3_599_999L))
    }

    @Test
    fun elapsedFromAnHour() {
        assertEquals("1:00:00", formatRecordingElapsed(3_600_000L))
        assertEquals("1:02:03", formatRecordingElapsed(3_723_000L))
        assertEquals("12:00:05", formatRecordingElapsed(43_205_000L))
    }

    @Test
    fun elapsedBeforeTheStartReadsAsZero() {
        assertEquals("0:00", formatRecordingElapsed(-1_500L))
    }

    @Test
    fun folderProbeMessages() {
        assertNull(RecordingFolder.Probe.Ok.rejectionRes())
        assertEquals(R.string.app_recording_folder_not_writable, RecordingFolder.Probe.NotWritable.rejectionRes())
        assertEquals(R.string.app_recording_folder_not_writable, RecordingFolder.Probe.PermissionMissing.rejectionRes())
        assertEquals(R.string.app_recording_folder_not_suitable, RecordingFolder.Probe.NotSeekable.rejectionRes())
    }

    @Test
    fun grantReleasedAfterAPick() {
        val old = "content://com.android.externalstorage.documents/tree/primary%3AMovies"
        val new = "content://com.android.externalstorage.documents/tree/primary%3ADCIM"
        // Accepted: the replaced folder's grant goes; a first pick has nothing to give back.
        assertEquals(old, RecordingFolderGrants.toRelease(previous = old, chosen = new, accepted = true))
        assertNull(RecordingFolderGrants.toRelease(previous = "", chosen = new, accepted = true))
        // Refused: the grant taken for the probe goes, the setting's own stays.
        assertEquals(new, RecordingFolderGrants.toRelease(previous = old, chosen = new, accepted = false))
        assertEquals(new, RecordingFolderGrants.toRelease(previous = "", chosen = new, accepted = false))
        // The current folder picked again: its grant is the one the setting points at.
        assertNull(RecordingFolderGrants.toRelease(previous = old, chosen = old, accepted = true))
        assertNull(RecordingFolderGrants.toRelease(previous = old, chosen = old, accepted = false))
    }
}
