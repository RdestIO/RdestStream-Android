package info.dvkr.screenstream.localrecording

import info.dvkr.screenstream.localrecording.RecordingNotificationPlan.Action
import info.dvkr.screenstream.recording.RecordingAudio
import info.dvkr.screenstream.recording.RecordingError
import info.dvkr.screenstream.recording.RecordingState
import kotlin.test.Test
import kotlin.test.assertEquals

class RecordingNotificationPlanTest {

    private fun recording(audio: RecordingAudio = RecordingAudio.ON, segment: Int = 0) =
        RecordingState.Recording(startedAtElapsedRealtimeMs = 5_000L, segmentIndex = segment, audio = audio)

    @Test
    fun theFirstIdleClearsWhatAKilledProcessLeft() {
        val plan = RecordingNotificationPlan()
        assertEquals(listOf<Action>(Action.CancelOngoing), plan.next(RecordingState.Idle(), streaming = true))
        assertEquals(emptyList(), plan.next(RecordingState.Idle(), streaming = true))
    }

    @Test
    fun aRecordingShowsTheOngoingOnceAndClearsAnOldError() {
        val plan = RecordingNotificationPlan()
        plan.next(RecordingState.Idle(), streaming = true)
        assertEquals(emptyList(), plan.next(RecordingState.Starting, streaming = true))
        assertEquals(listOf(Action.CancelError, Action.ShowOngoing(5_000L, noSound = false)), plan.next(recording(), streaming = true))
        // A new segment changes nothing on screen.
        assertEquals(emptyList(), plan.next(recording(segment = 1), streaming = true))
    }

    @Test
    fun lostSoundIsPostedAgain() {
        val plan = RecordingNotificationPlan()
        plan.next(recording(), streaming = true)
        assertEquals(listOf<Action>(Action.ShowOngoing(5_000L, noSound = true)), plan.next(recording(audio = RecordingAudio.UNAVAILABLE), streaming = true))
    }

    // As the record bubble's mark: a muted recording's file has a silent track.
    @Test
    fun aMuteIsPostedAsNoSoundAndAnUnmuteBack() {
        val plan = RecordingNotificationPlan()
        plan.next(recording(), streaming = true)
        assertEquals(listOf<Action>(Action.ShowOngoing(5_000L, noSound = true)), plan.next(recording(audio = RecordingAudio.MUTED), streaming = true))
        assertEquals(emptyList(), plan.next(recording(audio = RecordingAudio.MUTED, segment = 1), streaming = true))
        assertEquals(listOf<Action>(Action.ShowOngoing(5_000L, noSound = false)), plan.next(recording(segment = 1), streaming = true))
    }

    @Test
    fun whileTheFileIsSavedTheOngoingShowsItOnceAndIdleClearsIt() {
        val plan = RecordingNotificationPlan()
        plan.next(recording(audio = RecordingAudio.MUTED), streaming = true)
        assertEquals(
            listOf<Action>(Action.ShowOngoing(5_000L, noSound = true, saving = true)),
            plan.next(RecordingState.Stopping, streaming = true)
        )
        assertEquals(emptyList(), plan.next(RecordingState.Stopping, streaming = true))
        assertEquals(listOf<Action>(Action.CancelOngoing), plan.next(RecordingState.Idle(), streaming = true))
    }

    @Test
    fun anEndWithAnErrorIsNotified() {
        val plan = RecordingNotificationPlan()
        plan.next(recording(), streaming = true)
        plan.next(RecordingState.Stopping, streaming = true)
        assertEquals(listOf(Action.CancelOngoing, Action.ShowError(RecordingError.NO_SPACE)), plan.next(RecordingState.Idle(RecordingError.NO_SPACE), streaming = true))
    }

    @Test
    fun inRecordOnlyTheSavingPostsNothing() {
        val plan = RecordingNotificationPlan()
        plan.next(RecordingState.Idle(), streaming = false)
        plan.next(recording(), streaming = false)
        assertEquals(emptyList(), plan.next(RecordingState.Stopping, streaming = false))
    }

    @Test
    fun aStreamThatEndsWhileTheFileIsSavedClearsTheOngoing() {
        val plan = RecordingNotificationPlan()
        plan.next(recording(), streaming = true)
        plan.next(RecordingState.Stopping, streaming = true)
        assertEquals(listOf<Action>(Action.CancelOngoing), plan.next(RecordingState.Stopping, streaming = false))
        assertEquals(emptyList(), plan.next(RecordingState.Idle(), streaming = false))
    }

    @Test
    fun aConflatedStopIsStillAnEnd() {
        // Recording -> Stopping -> Idle(error) seen as Recording -> Idle(error).
        val plan = RecordingNotificationPlan()
        plan.next(recording(), streaming = true)
        assertEquals(listOf(Action.CancelOngoing, Action.ShowError(RecordingError.CAPTURE_LOST)), plan.next(RecordingState.Idle(RecordingError.CAPTURE_LOST), streaming = true))
    }

    @Test
    fun aBlockedOrFailedStartIsNotNotified() {
        val plan = RecordingNotificationPlan()
        plan.next(RecordingState.Idle(), streaming = true)
        assertEquals(emptyList(), plan.next(RecordingState.Idle(RecordingError.NO_FOLDER), streaming = true))
        plan.next(RecordingState.Starting, streaming = true)
        assertEquals(emptyList(), plan.next(RecordingState.Idle(RecordingError.ENCODER), streaming = true))
    }

    @Test
    fun theErrorIsNotRepeatedWhenItIsDismissedInTheApp() {
        val plan = RecordingNotificationPlan()
        plan.next(recording(), streaming = true)
        plan.next(RecordingState.Idle(RecordingError.WRITE), streaming = true)
        // clearLastError(): Idle(WRITE) -> Idle(null).
        assertEquals(emptyList(), plan.next(RecordingState.Idle(), streaming = true))
    }

    // Record-only: the streaming module's foreground notification is the only one.

    @Test
    fun aRecordingWithoutAStreamPostsNoOngoing() {
        val plan = RecordingNotificationPlan()
        plan.next(RecordingState.Idle(), streaming = false)
        assertEquals(listOf<Action>(Action.CancelError), plan.next(recording(), streaming = false))
        assertEquals(emptyList(), plan.next(recording(audio = RecordingAudio.UNAVAILABLE, segment = 1), streaming = false))
        assertEquals(emptyList(), plan.next(RecordingState.Idle(), streaming = false))
    }

    @Test
    fun aStreamJoiningTheRecordingPostsTheOngoingAndItsStopRemovesIt() {
        val plan = RecordingNotificationPlan()
        plan.next(RecordingState.Idle(), streaming = false)
        plan.next(recording(), streaming = false)
        assertEquals(listOf<Action>(Action.ShowOngoing(5_000L, noSound = false)), plan.next(recording(), streaming = true))
        assertEquals(listOf<Action>(Action.CancelOngoing), plan.next(recording(), streaming = false))
        assertEquals(emptyList(), plan.next(recording(segment = 1), streaming = false))
    }

    @Test
    fun aRecordingJoiningAStreamPostsTheOngoingAndAStreamStopRemovesIt() {
        val plan = RecordingNotificationPlan()
        plan.next(RecordingState.Idle(), streaming = true)
        assertEquals(emptyList(), plan.next(RecordingState.Starting, streaming = true))
        assertEquals(listOf(Action.CancelError, Action.ShowOngoing(5_000L, noSound = false)), plan.next(recording(), streaming = true))
        assertEquals(listOf<Action>(Action.CancelOngoing), plan.next(recording(), streaming = false))
    }

    @Test
    fun aRecordOnlyEndWithAnErrorIsStillNotified() {
        val plan = RecordingNotificationPlan()
        plan.next(RecordingState.Idle(), streaming = false)
        plan.next(recording(), streaming = false)
        assertEquals(listOf<Action>(Action.ShowError(RecordingError.NO_SPACE)), plan.next(RecordingState.Idle(RecordingError.NO_SPACE), streaming = false))
    }

    @Test
    fun anOngoingLeftByAKilledProcessIsClearedByARecordOnlyRecording() {
        val plan = RecordingNotificationPlan()
        assertEquals(listOf(Action.CancelError, Action.CancelOngoing), plan.next(recording(), streaming = false))
    }
}
