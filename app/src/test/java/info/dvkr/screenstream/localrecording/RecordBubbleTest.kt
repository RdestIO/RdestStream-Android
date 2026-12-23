package info.dvkr.screenstream.localrecording

import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingFile
import info.dvkr.screenstream.recording.RecordingSession
import info.dvkr.screenstream.recording.RecordingState
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

class RecordBubbleTest {

    private val recording = RecordingState.Recording(startedAtElapsedRealtimeMs = 1_000L, segmentIndex = 0, audio = RecordingAudio.ON)

    private fun decide(state: RecordingState, blocker: RecordingError? = null, background: Boolean = false): RecordBubbleTap =
        RecordBubbleTap.decide(state, startBlocker = { blocker }, canStartFromBackground = { background })

    @Test
    fun recordingOrStartingStops() {
        assertEquals(RecordBubbleTap.STOP, decide(recording))
        assertEquals(RecordBubbleTap.STOP, decide(RecordingState.Starting))
    }

    @Test
    fun stoppingDoesNothing() {
        assertEquals(RecordBubbleTap.NONE, decide(RecordingState.Stopping))
    }

    @Test
    fun activeStatesReadNeitherBlockerNorBackgroundStart() {
        for (state in listOf(recording, RecordingState.Starting, RecordingState.Stopping)) {
            RecordBubbleTap.decide(state, startBlocker = { fail("startBlocker read in $state") }, canStartFromBackground = { fail("canStart read in $state") })
        }
    }

    @Test
    fun noUsableFolderOpensTheFolderSetting() {
        assertEquals(RecordBubbleTap.OPEN_FOLDER_SETTING, decide(RecordingState.Idle(), RecordingError.NO_FOLDER, background = true))
        assertEquals(RecordBubbleTap.OPEN_FOLDER_SETTING, decide(RecordingState.Idle(), RecordingError.FOLDER_UNAVAILABLE, background = true))
    }

    @Test
    fun anotherBlockerGoesThroughTheApp() {
        assertEquals(RecordBubbleTap.SHOW_BLOCKER_IN_APP, decide(RecordingState.Idle(), RecordingError.NO_SPACE, background = true))
        assertEquals(RecordBubbleTap.SHOW_BLOCKER_IN_APP, decide(RecordingState.Idle(), RecordingError.UNSUPPORTED))
    }

    @Test
    fun noBlockerStartsInTheBackgroundWhenTheModuleCan() {
        assertEquals(RecordBubbleTap.START_IN_BACKGROUND, decide(RecordingState.Idle(), background = true))
        assertEquals(RecordBubbleTap.START_VIA_APP, decide(RecordingState.Idle(), background = false))
    }

    @Test
    fun aPreviousErrorDoesNotChangeTheTap() {
        val idleAfterError = RecordingState.Idle(RecordingError.ENCODER)
        assertEquals(RecordBubbleTap.START_IN_BACKGROUND, decide(idleAfterError, background = true))
        assertEquals(RecordBubbleTap.OPEN_FOLDER_SETTING, decide(idleAfterError, RecordingError.NO_FOLDER))
    }

    @Test
    fun look() {
        assertEquals(RecordBubbleLook.IDLE, RecordBubbleLook.of(RecordingState.Idle()))
        assertEquals(RecordBubbleLook.ERROR, RecordBubbleLook.of(RecordingState.Idle(RecordingError.WRITE)))
        assertEquals(RecordBubbleLook.RECORDING, RecordBubbleLook.of(RecordingState.Starting))
        assertEquals(RecordBubbleLook.RECORDING, RecordBubbleLook.of(recording))
        assertEquals(RecordBubbleLook.RECORDING, RecordBubbleLook.of(recording.copy(audio = RecordingAudio.UNAVAILABLE)))
        assertEquals(RecordBubbleLook.RECORDING, RecordBubbleLook.of(RecordingState.Stopping))
    }

    @Test
    fun aRecordingWithSoundHasNoMark() = assertFalse(RecordBubbleSound.silent(recording))

    @Test
    fun aMutedOrUnavailableRecordingIsMarked() {
        assertTrue(RecordBubbleSound.silent(recording.copy(audio = RecordingAudio.MUTED)))
        assertTrue(RecordBubbleSound.silent(recording.copy(audio = RecordingAudio.UNAVAILABLE)))
    }

    @Test
    fun onlyARunningRecordingCanBeMarked() {
        listOf(RecordingState.Idle(), RecordingState.Idle(RecordingError.ENCODER), RecordingState.Starting, RecordingState.Stopping)
            .forEach { assertFalse(RecordBubbleSound.silent(it), "$it") }
    }

    @Test
    fun theMarkFollowsTheAudioOfTheRunningRecording() {
        val states = listOf(RecordingAudio.ON, RecordingAudio.MUTED, RecordingAudio.ON, RecordingAudio.UNAVAILABLE)
        assertEquals(listOf(false, true, false, true), states.map { RecordBubbleSound.silent(recording.copy(audio = it)) })
    }

    /** markStarting and abortStarting as RecordingController documents them. */
    private class FakeController(private val blocker: RecordingError?) : RecordingController {
        private val mutableState = MutableStateFlow<RecordingState>(RecordingState.Idle())
        override val state: StateFlow<RecordingState> = mutableState
        override val finishedFiles: SharedFlow<RecordingFile> = MutableSharedFlow()
        override val isSupported: Boolean = true
        override fun startBlocker(): RecordingError? = blocker

        override fun markStarting(): Boolean {
            if (mutableState.value !is RecordingState.Idle) return false
            mutableState.value = blocker?.let { RecordingState.Idle(it) } ?: RecordingState.Starting
            return blocker == null
        }

        override fun beginSession(micAllowed: Boolean, micMuted: Boolean, onEnded: (RecordingError) -> Unit): RecordingSession? = fail("beginSession")

        override fun abortStarting(error: RecordingError?) {
            if (mutableState.value == RecordingState.Starting) mutableState.value = RecordingState.Idle(error)
        }

        override fun clearLastError() {
            fail("clearLastError")
        }

        override val savingId: StateFlow<Long?> = MutableStateFlow(null)
        override fun abandonSaving(saveId: Long) = fail("abandonSaving")
    }

    @Test
    fun aFolderTapLeavesTheBlockerAsTheLastError() {
        for (blocker in listOf(RecordingError.FOLDER_UNAVAILABLE, RecordingError.NO_FOLDER)) {
            val controller = FakeController(blocker)
            controller.keepStartBlocker()
            assertEquals(RecordingState.Idle(blocker), controller.state.value)
        }
    }

    @Test
    fun aBlockerGoneSinceTheTapLeavesNoStart() {
        val controller = FakeController(blocker = null)
        controller.keepStartBlocker()
        assertEquals(RecordingState.Idle(), controller.state.value)
    }
}
