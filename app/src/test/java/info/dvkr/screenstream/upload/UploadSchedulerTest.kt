package info.dvkr.screenstream.upload

import androidx.work.Constraints
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.WorkInfo
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UploadSchedulerTest {

    private fun work(state: WorkInfo.State, network: NetworkType = NetworkType.CONNECTED) =
        WorkInfo(UUID.randomUUID(), state, emptySet(), Data.EMPTY, Data.EMPTY, 0, 0, Constraints(requiredNetworkType = network))

    @Test fun aRunningEntryWinsOverWaitingAndFinishedOnes() = assertEquals(
        ExistingWork.Running,
        listOf(work(WorkInfo.State.SUCCEEDED), work(WorkInfo.State.ENQUEUED), work(WorkInfo.State.RUNNING)).toExistingWork()
    )

    @Test fun waitingWorkCarriesItsNetwork() {
        assertEquals(ExistingWork.Enqueued(RequiredNetwork.UNMETERED), listOf(work(WorkInfo.State.ENQUEUED, NetworkType.UNMETERED)).toExistingWork())
        assertEquals(ExistingWork.Enqueued(RequiredNetwork.ANY), listOf(work(WorkInfo.State.CANCELLED), work(WorkInfo.State.BLOCKED)).toExistingWork())
    }

    @Test fun noEntryOrOnlyFinishedOnesIsNone() {
        assertEquals(ExistingWork.None, emptyList<WorkInfo>().toExistingWork())
        assertEquals(
            ExistingWork.None,
            listOf(work(WorkInfo.State.SUCCEEDED), work(WorkInfo.State.FAILED), work(WorkInfo.State.CANCELLED)).toExistingWork()
        )
    }

    private fun ends(vararg snapshots: List<WorkInfo>): Int = runBlocking { flowOf(*snapshots).runEnds().toList().size }

    @Test fun aRunThatFinishesOrIsPutBackIsReportedOnce() {
        val a = work(WorkInfo.State.RUNNING)
        val b = work(WorkInfo.State.RUNNING)
        assertEquals(1, ends(listOf(a), listOf(a), listOf(a.copyAs(WorkInfo.State.SUCCEEDED)), listOf(a.copyAs(WorkInfo.State.SUCCEEDED))))
        assertEquals(1, ends(listOf(b), listOf(b.copyAs(WorkInfo.State.ENQUEUED)), listOf(b.copyAs(WorkInfo.State.ENQUEUED))))
    }

    @Test fun aRunNeverSeenRunningIsReportedWhenItShowsUpFinished() {
        val waiting = work(WorkInfo.State.ENQUEUED)
        assertEquals(1, ends(listOf(waiting), listOf(waiting.copyAs(WorkInfo.State.SUCCEEDED))))
        assertEquals(1, ends(listOf(work(WorkInfo.State.CANCELLED))))
    }

    @Test fun waitingWorkReportsNothing() {
        val waiting = work(WorkInfo.State.ENQUEUED)
        assertEquals(0, ends(emptyList(), listOf(waiting), listOf(waiting)))
    }

    private fun WorkInfo.copyAs(state: WorkInfo.State) = WorkInfo(id, state, emptySet(), Data.EMPTY, Data.EMPTY, 0, 0, constraints)

    @Test fun aUserRequestWhileRunningSkipsTheIdleDelayOfThePlanAfterIt() {
        val held = HeldUserRequest()
        held.take(ExistingWork.Running, userRequested = true)
        held.take(ExistingWork.Running, userRequested = false)
        val user = held.take(ExistingWork.None, userRequested = false)
        assertTrue(user)
        assertEquals(
            ScheduleAction.Enqueue(RequiredNetwork.ANY, 0),
            UploadSchedulePlan.decide(ExistingWork.None, RequiredNetwork.ANY, user, ready = true, nowMs = 110_000, lastIdleExitAtMs = 100_000)
        )
    }

    @Test fun aHeldRequestIsUsedByOnePlanOnly() {
        val held = HeldUserRequest()
        held.take(ExistingWork.Running, userRequested = true)
        assertTrue(held.take(ExistingWork.Enqueued(RequiredNetwork.ANY), userRequested = false))
        assertFalse(held.take(ExistingWork.None, userRequested = false))
    }

    @Test fun withoutARequestWhileRunningNothingIsHeld() {
        val held = HeldUserRequest()
        held.take(ExistingWork.Running, userRequested = false)
        assertFalse(held.take(ExistingWork.None, userRequested = false))
        assertTrue(held.take(ExistingWork.None, userRequested = true))
    }
}
