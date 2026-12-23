package info.dvkr.screenstream.upload

/** The unique upload work as WorkManager reports it. */
internal sealed interface ExistingWork {
    data object None : ExistingWork
    data object Running : ExistingWork
    data class Enqueued(val network: RequiredNetwork) : ExistingWork
}

internal sealed interface ScheduleAction {
    data object Keep : ScheduleAction
    data object Cancel : ScheduleAction
    data class Enqueue(val network: RequiredNetwork, val initialDelayMs: Long) : ScheduleAction
}

/** What to do with the unique upload work. */
internal object UploadSchedulePlan {

    /** Minimum gap between a run that ended with nothing eligible and the next automatic run, so no restart loop drains the battery. */
    const val IDLE_RESTART_DELAY_MS: Long = 60_000

    /**
     * Not [ready] (stores not loaded, so the token looks empty) never cancels or enqueues. Waiting work on the same network
     * keeps its backoff unless [userRequested]. A replacement waits out the rest of [IDLE_RESTART_DELAY_MS] after an idle
     * exit ([lastIdleExitAtMs], same clock as [nowMs]) unless [userRequested].
     */
    fun decide(
        existing: ExistingWork,
        required: RequiredNetwork,
        userRequested: Boolean,
        ready: Boolean,
        nowMs: Long,
        lastIdleExitAtMs: Long?,
    ): ScheduleAction {
        if (!ready) return ScheduleAction.Keep
        if (required == RequiredNetwork.NONE) return if (existing is ExistingWork.Enqueued) ScheduleAction.Cancel else ScheduleAction.Keep
        if (existing == ExistingWork.Running) return ScheduleAction.Keep
        if (existing is ExistingWork.Enqueued && existing.network == required && !userRequested) return ScheduleAction.Keep
        val sinceIdleExitMs = lastIdleExitAtMs?.let { nowMs - it }
        val delayMs =
            if (!userRequested && sinceIdleExitMs != null && sinceIdleExitMs < IDLE_RESTART_DELAY_MS) IDLE_RESTART_DELAY_MS - sinceIdleExitMs
            else 0L
        return ScheduleAction.Enqueue(required, delayMs)
    }
}
