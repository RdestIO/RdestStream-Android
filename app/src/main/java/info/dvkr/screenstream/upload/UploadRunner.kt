package info.dvkr.screenstream.upload

import android.app.Notification
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import androidx.core.net.toUri
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.pairing.PairingSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import kotlin.time.Duration.Companion.seconds

/** What the progress notification shows. */
internal data class ProgressNotice(val fileName: String, val fraction: Float, val remaining: Int) {

    companion object {
        /** [sentBytes] of [record] are sent; [records] are the queue's records, of any stream. */
        fun of(record: UploadRecord, sentBytes: Long, records: List<UploadRecord>): ProgressNotice = ProgressNotice(
            fileName = record.fileName,
            fraction = if (record.sizeBytes > 0) (sentBytes.toDouble() / record.sizeBytes).coerceIn(0.0, 1.0).toFloat() else 0f,
            remaining = records.count { it.streamId == record.streamId && it.status == UploadStatus.QUEUED && it.key != record.key }
        )
    }
}

/**
 * Puts the run in the foreground through [setForeground]. Android 12+ may refuse that to work started in the background
 * (`ForegroundServiceStartNotAllowedException`, `IllegalStateException`): then [onRefused] gets the cause, the answer is
 * `false`, and the run goes on as ordinary background work. A stop of the work passes through.
 */
internal suspend fun tryForeground(setForeground: suspend () -> Unit, onRefused: (Exception) -> Unit): Boolean = try {
    setForeground()
    true
} catch (cause: CancellationException) {
    throw cause
} catch (cause: Exception) {
    onRefused(cause)
    false
}

/**
 * Posts a run's progress notification [N]. The first post puts the run in the foreground ([goForeground]); after a
 * refusal ([tryForeground]) and for every later post it is a plain notification ([show]). A notice equal to the one shown
 * is not posted again, and one that cannot be built ([build] gives `null`) is left to the next post, the foreground too.
 */
internal class ProgressPoster<N : Any>(
    private val intervalMs: Long,
    private val now: () -> Long,
    private val build: (ProgressNotice) -> N?,
    private val goForeground: suspend (N) -> Unit,
    private val show: (N) -> Unit,
    private val onRefused: (Exception) -> Unit,
) {
    @Volatile
    private var shown: ProgressNotice? = null

    @Volatile
    private var shownAtMs = 0L

    @Volatile
    private var foregroundTried = false

    /** A file starts: posted at once when nothing is shown yet or the last post is [intervalMs] old, else at the next [tick]. */
    suspend fun fileStarted(notice: ProgressNotice) {
        if (shown == null || now() - shownAtMs >= intervalMs) post(notice)
    }

    /** The follower's tick, [intervalMs] after the file started or after the previous tick. */
    suspend fun tick(notice: ProgressNotice) = post(notice)

    private suspend fun post(notice: ProgressNotice) {
        if (notice == shown) return
        val notification = build(notice) ?: return
        if (foregroundTried) {
            show(notification)
        } else {
            foregroundTried = true
            tryForeground(setForeground = { goForeground(notification) }, onRefused = { onRefused(it); show(notification) })
        }
        shown = notice
        shownAtMs = now()
    }
}

/**
 * One run of the upload work: the paired stream's eligible queued files, one at a time, oldest first, until none is
 * eligible. Each file resumes from the count the server confirms ([UploadTransfer]).
 *
 * A run that finds nothing eligible ends at once, before any request and without a notification, and tells
 * [UploadController.onRunFinished] whether queued files remain (an idle exit, which delays the next automatic run).
 * WorkManager's stop arrives as cancellation.
 */
internal class UploadRunner(
    private val context: Context,
    private val pairingSettings: PairingSettings,
    private val appSettings: AppSettings,
    private val store: UploadStore,
    private val uploadApi: UploadApi,
    private val controller: UploadController,
    private val notifier: UploadNotifier,
) {
    private companion object {
        /** Before they load, the token looks blank and the queue empty. */
        val STORES_LOAD_TIMEOUT = 10.seconds

        /** [UploadController.active] follows a chunk in steps of at least 1% of the file. */
        const val PROGRESS_STEPS = 100L

        /** The progress notification changes at most this often. */
        val NOTIFICATION_INTERVAL = 1.seconds
    }

    suspend fun run(worker: CoroutineWorker): ListenableWorker.Result {
        XLog.d(getLog("run", "Attempt ${worker.runAttemptCount}"))
        var idle = false
        var foregroundHold: ForegroundHolds.Hold? = null
        try {
            val loaded = withTimeoutOrNull(STORES_LOAD_TIMEOUT) {
                pairingSettings.loaded.first { it }
                appSettings.loaded.first { it }
                store.loaded.first { it }
            }
            if (loaded == null) {
                XLog.w(getLog("run", "Stores not loaded"))
                return ListenableWorker.Result.retry()
            }

            val pairing = pairingSettings.data.value
            val token = pairing.deviceToken
            val streamId = pairing.uploadStreamId(controller::isHalted) ?: return ListenableWorker.Result.success()
            val service by lazy { uploadApi.service(pairing.serverBaseUrl, token) }
            val poster = progressPoster(worker) { foregroundHold = foregroundHold ?: notifier.holdForeground() }
            // Unpaired or paired again meanwhile: this run's server and token are not the current ones.
            val samePairing = {
                pairingSettings.data.value.let { it.serverBaseUrl == pairing.serverBaseUrl && it.deviceToken == token }
            }

            while (true) {
                // Checked here as well as before each chunk, so a stopped transfer does not take the same item again.
                if (samePairing().not()) {
                    XLog.i(getLog("run", "The pairing changed"))
                    return ListenableWorker.Result.success()
                }
                val records = store.current().forStream(streamId)
                val next = UploadQueue.next(records, controller.conditions())
                if (next == null) {
                    idle = records.any { it.status == UploadStatus.QUEUED }
                    XLog.d(getLog("run", "Nothing eligible, idle: $idle"))
                    return ListenableWorker.Result.success()
                }

                // Only from here may a run show itself (foreground, notification): an idle wake-up, which can repeat every
                // minute while WorkManager and this app disagree about a metered network, stays invisible.
                controller.onItemTaken(next)
                controller.publishActive(ActiveUpload(next.key, next.receivedBytes))
                val progress = Progress(next, samePairing)
                poster.fileStarted(progress.notice())
                val source = SafUploadSource(context, next.documentUri.toUri())
                val outcome = following(poster, progress) {
                    UploadTransfer(service, source, ZoneId.systemDefault(), sleep = { delay(it) }, progress).run(next)
                }
                // A failed file is announced by UploadController, which follows the store's failed records.
                when (outcome) {
                    TransferOutcome.Sent -> store.update { it.sent(it.find(next.key) ?: next) }
                    is TransferOutcome.Failed -> {
                        if (outcome.failure == UploadFailure.FILE_CHANGED) {
                            XLog.i(getLog("run", "${next.fileName} changed or was deleted during its upload, its record is dropped"))
                        }
                        store.update { it.failed(next.key, outcome.failure, outcome.detail) }
                    }
                    TransferOutcome.Retry -> return ListenableWorker.Result.retry()
                    TransferOutcome.Unauthorized -> {
                        controller.onUnauthorized(token)
                        notifier.showUnauthorized()
                        return ListenableWorker.Result.success()
                    }

                    TransferOutcome.NotSupported -> {
                        store.update { it.failAllQueued(streamId, UploadFailure.UNSUPPORTED) }
                        controller.onServerUnsupported()
                        return ListenableWorker.Result.success()
                    }

                    TransferOutcome.Stopped -> Unit
                }
                controller.publishActive(null)
            }
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Throwable) {
            // An Error too (OutOfMemoryError on a chunk buffer): a FAILED work would be enqueued again at once by the next
            // plan, retry() waits out the backoff.
            XLog.e(getLog("run", "Failed: ${cause.message}"), cause)
            return ListenableWorker.Result.retry()
        } finally {
            controller.publishActive(null)
            notifier.cancelProgress()
            controller.onRunFinished(idle)
            foregroundHold?.release()
        }
    }

    /**
     * The run's progress notification, [UploadNotifier.ID_PROGRESS]; a notification that cannot be built is logged and
     * skipped. [holdForeground] runs right before the run asks for the foreground.
     */
    private fun progressPoster(worker: CoroutineWorker, holdForeground: () -> Unit): ProgressPoster<Notification> = ProgressPoster(
        intervalMs = NOTIFICATION_INTERVAL.inWholeMilliseconds,
        now = SystemClock::elapsedRealtime,
        build = { notice ->
            runCatching { notifier.progress(notice.fileName, notice.fraction, notice.remaining) }
                .onFailure { XLog.w(getLog("progressPoster", "Build: ${it.message}"), it) }
                .getOrNull()
        },
        goForeground = { notification ->
            holdForeground()
            worker.setForeground(foregroundInfo(notification))
        },
        show = notifier::showProgress,
        onRefused = { cause -> XLog.w(getLog("progressPoster", "Not in the foreground, uploading in the background: ${cause.message}"), cause) }
    )

    private fun foregroundInfo(notification: Notification): ForegroundInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(UploadNotifier.ID_PROGRESS, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(UploadNotifier.ID_PROGRESS, notification)
        }

    /**
     * Runs [send]; meanwhile [poster] follows [progress] once per [NOTIFICATION_INTERVAL]. Every post happens before this
     * returns, so none can come after the run's `cancelProgress()`.
     */
    private suspend fun <T> following(poster: ProgressPoster<Notification>, progress: Progress, send: suspend () -> T): T =
        coroutineScope {
            val follower = launch {
                while (true) {
                    delay(NOTIFICATION_INTERVAL)
                    poster.tick(progress.notice())
                }
            }
            try {
                send()
            } finally {
                follower.cancel()
            }
        }

    /** Saves each count the server confirms and publishes the progress of [record]. */
    private inner class Progress(private val record: UploadRecord, private val samePairing: () -> Boolean) : UploadTransfer.Listener {
        private val stepBytes = maxOf(1L, record.sizeBytes / PROGRESS_STEPS)

        @Volatile
        private var publishedBytes = record.receivedBytes

        /** The notification's view of the last published progress; the queue as the store last published it. */
        fun notice(): ProgressNotice = ProgressNotice.of(record, publishedBytes, store.records.value.records)

        override suspend fun onConfirmed(uploadId: String, chunkMaxBytes: Long, receivedBytes: Long) {
            // First: once the record is cancelled the store keeps no id, and the stopped work may not get past the update.
            controller.onEntryKnown(record, uploadId)
            store.update { it.progress(record.key, uploadId, chunkMaxBytes, receivedBytes) }
            publish(receivedBytes)
        }

        override fun onSending(receivedBytes: Long, chunkSentBytes: Long) {
            val sentBytes = receivedBytes + chunkSentBytes
            if (sentBytes - publishedBytes >= stepBytes) publish(sentBytes)
        }

        /**
         * [UploadQueue.isEligible] does not look at the status: a cancelled or finished record stops here, and so does a run
         * whose pairing is no longer the current one.
         */
        override suspend fun shouldContinue(): Boolean {
            if (samePairing().not()) return false
            val current = store.current().find(record.key) ?: return false
            return current.status == UploadStatus.QUEUED && UploadQueue.isEligible(current, controller.conditions())
        }

        private fun publish(sentBytes: Long) {
            publishedBytes = sentBytes
            controller.publishActive(ActiveUpload(record.key, sentBytes))
        }
    }
}
