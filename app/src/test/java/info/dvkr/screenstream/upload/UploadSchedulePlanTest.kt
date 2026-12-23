package info.dvkr.screenstream.upload

import kotlin.test.Test
import kotlin.test.assertEquals

class UploadSchedulePlanTest {

    private fun decide(e: ExistingWork, r: RequiredNetwork, user: Boolean = false, ready: Boolean = true, now: Long = 1_000_000, idleAt: Long? = null) =
        UploadSchedulePlan.decide(e, r, user, ready, now, idleAt)

    @Test fun notReadyNeverCancelsOrEnqueues() {
        assertEquals(ScheduleAction.Keep, decide(ExistingWork.Enqueued(RequiredNetwork.ANY), RequiredNetwork.NONE, ready = false))
        assertEquals(ScheduleAction.Keep, decide(ExistingWork.None, RequiredNetwork.ANY, user = true, ready = false))
    }
    @Test fun nothingToSendCancelsOnlyWaitingWork() {
        assertEquals(ScheduleAction.Cancel, decide(ExistingWork.Enqueued(RequiredNetwork.UNMETERED), RequiredNetwork.NONE))
        assertEquals(ScheduleAction.Keep, decide(ExistingWork.Running, RequiredNetwork.NONE)); assertEquals(ScheduleAction.Keep, decide(ExistingWork.None, RequiredNetwork.NONE))
    }
    @Test fun aRunningWorkerIsLeftAlone() = assertEquals(ScheduleAction.Keep, decide(ExistingWork.Running, RequiredNetwork.ANY, user = true))
    @Test fun waitingWorkWithTheSameNetworkKeepsItsBackoff() = assertEquals(ScheduleAction.Keep, decide(ExistingWork.Enqueued(RequiredNetwork.ANY), RequiredNetwork.ANY))
    @Test fun aUserRequestOrAChangedNetworkReplacesWaitingWork() {
        assertEquals(ScheduleAction.Enqueue(RequiredNetwork.ANY, 0), decide(ExistingWork.Enqueued(RequiredNetwork.ANY), RequiredNetwork.ANY, user = true))
        assertEquals(ScheduleAction.Enqueue(RequiredNetwork.ANY, 0), decide(ExistingWork.Enqueued(RequiredNetwork.UNMETERED), RequiredNetwork.ANY))
    }
    @Test fun anIdleExitDelaysTheNextAutomaticRun() {
        assertEquals(ScheduleAction.Enqueue(RequiredNetwork.UNMETERED, 50_000), decide(ExistingWork.None, RequiredNetwork.UNMETERED, now = 110_000, idleAt = 100_000))
        assertEquals(ScheduleAction.Enqueue(RequiredNetwork.UNMETERED, 0), decide(ExistingWork.None, RequiredNetwork.UNMETERED, now = 170_000, idleAt = 100_000))
        assertEquals(ScheduleAction.Enqueue(RequiredNetwork.UNMETERED, 0), decide(ExistingWork.None, RequiredNetwork.UNMETERED, user = true, now = 110_000, idleAt = 100_000))
    }
}
