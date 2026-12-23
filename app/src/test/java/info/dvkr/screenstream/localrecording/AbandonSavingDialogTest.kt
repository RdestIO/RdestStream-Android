package info.dvkr.screenstream.localrecording

import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The card's button and its "Abandon saving" confirmation, driven as the card drives them. */
class AbandonSavingDialogTest {

    private val recording = RecordingState.Recording(startedAtElapsedRealtimeMs = 1_000L, segmentIndex = 0, audio = RecordingAudio.ON)

    /** The controller as the card sees it: every stop is a save with its own id; the writer or an abandon of that id ends it. */
    private inner class Controller {
        var state: RecordingState = recording
        var savingId: Long? = null
        var abandoned = 0
        private var lastId = 0L

        fun stop() {
            if (state !is RecordingState.Recording) return
            savingId = ++lastId
            state = RecordingState.Stopping
        }

        fun saved() {
            if (state != RecordingState.Stopping) return
            savingId = null
            state = RecordingState.Idle()
        }

        fun start() {
            if (state is RecordingState.Idle) state = recording
        }

        fun abandonSaving(saveId: Long) {
            if (state != RecordingState.Stopping || saveId != savingId) return
            abandoned++
            savingId = null
            state = RecordingState.Idle(RecordingError.WRITE)
        }
    }

    private val controller = Controller()
    private var dialog = AbandonSavingDialog()

    /** A tap on the card's button. */
    private fun tap() {
        when (RecordingCardButton.of(controller.state, folderNotChosen = false)) {
            RecordingCardButton.STOP -> controller.stop()
            RecordingCardButton.ABANDON_SAVING -> dialog = dialog.onButton(controller.savingId)
            else -> error("unexpected button in ${controller.state}")
        }
    }

    /** What the card does whenever it sees a new save id (it does not while the app is in the background). */
    private fun observe() {
        dialog = dialog.onSavingId(controller.savingId)
    }

    private val shown: Boolean get() = dialog.shown(controller.savingId)

    private fun confirm() {
        dialog = dialog.onConfirm(controller.savingId, controller::abandonSaving)
    }

    @Test
    fun aDoubleTapOnStopOnlyOpensTheDialogAndASaveThatCompletesClosesIt() {
        tap()
        observe()
        tap()
        assertTrue(shown)
        assertEquals(RecordingState.Stopping, controller.state)
        assertEquals(0, controller.abandoned)

        controller.saved()
        observe()
        assertFalse(shown)
        assertEquals(RecordingState.Idle(), controller.state)
        assertEquals(0, controller.abandoned)
    }

    @Test
    fun aDialogLeftOpenAtHomeIsGoneWhenTheAppReturnsDuringAnotherSave() {
        tap()
        observe()
        tap()
        assertTrue(shown)

        // Home: the screen leaves the foreground; the card sees nothing until it returns.
        dialog = dialog.onLeftForeground()
        controller.saved()
        controller.start()
        controller.stop()

        // Back in the app, in the same Stopping state, for another save.
        observe()
        assertEquals(RecordingState.Stopping, controller.state)
        assertFalse(shown)
        confirm()
        assertEquals(0, controller.abandoned)
        assertEquals(RecordingState.Stopping, controller.state)
    }

    @Test
    fun aDialogOpenedForOneSaveNeverAbandonsAnother() {
        tap()
        observe()
        tap()
        val stale = dialog

        // The save completes and a new one starts while the card misses every state in between.
        controller.saved()
        controller.start()
        controller.stop()

        assertFalse(stale.shown(controller.savingId))
        assertFalse(stale.onConfirm(controller.savingId, controller::abandonSaving).shown(controller.savingId))
        assertEquals(0, controller.abandoned)
        assertEquals(RecordingState.Stopping, controller.state)
    }

    @Test
    fun abandonInTheDialogAbandonsOnceAndClosesIt() {
        tap()
        observe()
        tap()
        confirm()
        assertEquals(1, controller.abandoned)
        assertEquals(RecordingState.Idle(RecordingError.WRITE), controller.state)
        assertFalse(shown)

        confirm()
        assertEquals(1, controller.abandoned)
    }

    @Test
    fun waitInTheDialogDoesNothingButCloseIt() {
        tap()
        observe()
        tap()
        dialog = dialog.onWait()
        assertFalse(shown)
        assertEquals(RecordingState.Stopping, controller.state)
        assertEquals(0, controller.abandoned)
    }

    @Test
    fun aConfirmAfterTheSaveCompletedAbandonsNothing() {
        tap()
        observe()
        tap()
        controller.saved()
        confirm()
        assertEquals(0, controller.abandoned)
        assertEquals(RecordingState.Idle(), controller.state)
    }

    @Test
    fun theButtonOutsideASaveOpensNothing() {
        assertFalse(AbandonSavingDialog().onButton(null).shown(null))
        assertFalse(AbandonSavingDialog().onButton(null).shown(7L))
    }
}
