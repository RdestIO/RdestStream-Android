package info.dvkr.screenstream.ui.recording

import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingFile
import info.dvkr.screenstream.recording.RecordingFolder
import info.dvkr.screenstream.recording.RecordingSession
import info.dvkr.screenstream.recording.RecordingState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class RecordingFolderPickTest {

    private class Controller(lastError: RecordingError?) : RecordingController {
        private val mutableState = MutableStateFlow<RecordingState>(RecordingState.Idle(lastError))
        override val state: StateFlow<RecordingState> = mutableState
        override val finishedFiles: SharedFlow<RecordingFile> = MutableSharedFlow()
        override val isSupported: Boolean = true
        override fun startBlocker(): RecordingError? = fail("startBlocker")
        override fun markStarting(): Boolean = fail("markStarting")
        override fun beginSession(micAllowed: Boolean, micMuted: Boolean, onEnded: (RecordingError) -> Unit): RecordingSession? = fail("beginSession")
        override fun abortStarting(error: RecordingError?) = fail("abortStarting")

        override fun clearLastError() {
            val idle = mutableState.value as? RecordingState.Idle ?: return
            if (idle.lastError != null) mutableState.value = RecordingState.Idle()
        }

        override val savingId: StateFlow<Long?> = MutableStateFlow(null)
        override fun abandonSaving(saveId: Long) = fail("abandonSaving")
    }

    // As RecordingFolderChooser.choose: it stores the folder to the end on the IO dispatcher, even when its caller is cancelled.
    private fun choose(stored: CompletableDeferred<Unit>, chosen: () -> Unit): suspend () -> RecordingFolder.Probe = {
        withContext(NonCancellable + Dispatchers.IO) {
            stored.await()
            chosen()
            RecordingFolder.Probe.Ok
        }
    }

    // The picker's composable leaves while the folder is being stored: its scope is cancelled, the folder is stored all the same.
    @Test
    fun theErrorAGoodPickFixesGoesAlsoWhenThePickerLeftMeanwhile() = runBlocking {
        val controller = Controller(RecordingError.FOLDER_UNAVAILABLE)
        val stored = CompletableDeferred<Unit>()
        var chosen = false
        val pick = launch(start = CoroutineStart.UNDISPATCHED) { chooseClearingError(controller, choose(stored) { chosen = true }) }
        pick.cancel()
        stored.complete(Unit)
        pick.join()
        assertTrue(chosen)
        assertEquals(RecordingState.Idle(), controller.state.value)
    }

    @Test
    fun aGoodPickClearsTheFolderError() = runBlocking {
        val controller = Controller(RecordingError.NO_FOLDER)
        val stored = CompletableDeferred(Unit)
        assertEquals(RecordingFolder.Probe.Ok, chooseClearingError(controller, choose(stored) {}))
        assertEquals(RecordingState.Idle(), controller.state.value)
    }
}
