package info.dvkr.screenstream.upload

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import java.util.UUID
import java.util.concurrent.TimeUnit

/** The unique WorkManager work that drains the upload queue; what happens to it is [UploadSchedulePlan]'s decision. */
internal class UploadScheduler(context: Context) {

    companion object {
        const val WORK_NAME = "recording-upload"
    }

    private val appContext = context.applicationContext

    // Not in the constructor: Koin builds this in Application.onCreate, and WorkManager is first needed after the stores load.
    private val workManager: WorkManager by lazy { WorkManager.getInstance(appContext) }

    private val heldUserRequest = HeldUserRequest()

    /** Called under the controller's plan lock only; the enqueue is awaited so the next call reads the work it made. */
    suspend fun apply(required: RequiredNetwork, userRequested: Boolean, ready: Boolean, nowMs: Long, lastIdleExitAtMs: Long?) {
        val existing = workManager.getWorkInfosForUniqueWorkFlow(WORK_NAME).first().toExistingWork()
        val user = heldUserRequest.take(existing, userRequested)
        val action = UploadSchedulePlan.decide(existing, required, user, ready, nowMs, lastIdleExitAtMs)
        XLog.d(getLog("apply", "$existing, required $required, user $user, ready $ready: $action"))
        when (action) {
            ScheduleAction.Keep -> Unit
            ScheduleAction.Cancel -> workManager.cancelUniqueWork(WORK_NAME).await()
            is ScheduleAction.Enqueue -> workManager.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request(action)).await()
        }
    }

    suspend fun cancel() {
        workManager.cancelUniqueWork(WORK_NAME).await()
    }

    /**
     * One emission each time a run ends: the work stops RUNNING (it finished, or WorkManager stopped it and put it back to
     * ENQUEUED with the network it had, which a manual item added meanwhile may not want), or a finished run shows up.
     */
    val leftRunning: Flow<Unit> = flow { emitAll(workManager.getWorkInfosForUniqueWorkFlow(WORK_NAME).runEnds()) }

    private fun request(action: ScheduleAction.Enqueue): OneTimeWorkRequest {
        val network = if (action.network == RequiredNetwork.UNMETERED) NetworkType.UNMETERED else NetworkType.CONNECTED
        return OneTimeWorkRequestBuilder<RecordingUploadWorker>()
            .setConstraints(Constraints(requiredNetworkType = network))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, UploadRetryPolicy.WORK_BACKOFF_INITIAL_MS, TimeUnit.MILLISECONDS)
            .setInitialDelay(action.initialDelayMs, TimeUnit.MILLISECONDS)
            .build()
    }
}

/** RUNNING wins over waiting work (ENQUEUED, BLOCKED); finished entries count as none. */
internal fun List<WorkInfo>.toExistingWork(): ExistingWork {
    if (any { it.state == WorkInfo.State.RUNNING }) return ExistingWork.Running
    val waiting = firstOrNull { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED } ?: return ExistingWork.None
    val network = if (waiting.constraints.requiredNetworkType == NetworkType.UNMETERED) RequiredNetwork.UNMETERED else RequiredNetwork.ANY
    return ExistingWork.Enqueued(network)
}

/**
 * One emission per snapshot in which a run ended: RUNNING in the previous snapshot and not now, or a finished entry not
 * in the previous snapshot. The second covers a run short enough (an idle exit) to pass RUNNING between two reads, so no
 * snapshot shows it running. A finished entry already in the first snapshot counts too: one extra plan.
 */
internal fun Flow<List<WorkInfo>>.runEnds(): Flow<Unit> = flow {
    var wasRunning = false
    var finished = emptySet<UUID>()
    collect { works ->
        val running = works.any { it.state == WorkInfo.State.RUNNING }
        val nowFinished = works.filter { it.state.isFinished }.map { it.id }.toSet()
        if ((wasRunning && running.not()) || (nowFinished - finished).isNotEmpty()) emit(Unit)
        wasRunning = running
        finished = nowFinished
    }
}

/**
 * A user request that finds the work RUNNING cannot act ([UploadSchedulePlan.decide] keeps running work), so it is held for
 * the first plan that finds the work not running, which then skips the idle delay. That plan uses it up whatever it decides.
 */
internal class HeldUserRequest {
    private var held = false

    /** The user flag for [UploadSchedulePlan.decide] given [existing]. */
    fun take(existing: ExistingWork, userRequested: Boolean): Boolean {
        if (existing == ExistingWork.Running) {
            held = held || userRequested
            return userRequested
        }
        return (userRequested || held).also { held = false }
    }
}
