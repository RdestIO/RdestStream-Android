package info.dvkr.screenstream.upload

/** Retries inside one worker run, then WorkManager's backoff (unlimited attempts). */
internal object UploadRetryPolicy {

    /** Initial delay of WorkManager's EXPONENTIAL backoff after a run gives up; WorkManager caps it at 5 h. */
    const val WORK_BACKOFF_INITIAL_MS: Long = 60_000

    private const val IN_RUN_FIRST_DELAY_MS: Long = 5_000
    private const val IN_RUN_ATTEMPTS: Int = 5

    /**
     * Wait before retrying after [consecutiveFailures] transient failures in a row: 5, 10, 20, 40 and 80 s.
     * `null` from the sixth on: the run ends with `Result.retry()`. Counts below 1 are the first failure.
     */
    fun inRunDelayMs(consecutiveFailures: Int): Long? {
        val failures = consecutiveFailures.coerceAtLeast(1)
        if (failures > IN_RUN_ATTEMPTS) return null
        return IN_RUN_FIRST_DELAY_MS shl (failures - 1)
    }
}
