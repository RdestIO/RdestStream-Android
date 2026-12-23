package info.dvkr.screenstream.upload

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.R
import info.dvkr.screenstream.SingleActivity
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.notification.NotificationHelper

/**
 * The upload's notifications (spec 6.7): the progress of the file being sent, with Cancel for the whole queue, which is
 * also the notification of the dataSync foreground work, and one error notification for the files that need the operator
 * (or for a `401`). Both channels are silent. Creating channels, posting and cancelling never throw: the process may have
 * been started by WorkManager.
 */
internal class UploadNotifier(private val context: Context, private val notificationHelper: NotificationHelper) {

    companion object {
        // 400/401 the floating windows, 500/510 local recording, 520 server recording.
        const val ID_PROGRESS = 600
        const val ID_ERROR = 610

        private const val CHANNEL_UPLOAD = "info.dvkr.screenstream.NOTIFICATION_CHANNEL_UPLOAD"
        private const val CHANNEL_UPLOAD_ERROR = "info.dvkr.screenstream.NOTIFICATION_CHANNEL_UPLOAD_ERROR"

        // PendingIntent request codes 0 and 2-8 are taken by the other notifications. Extras do not tell PendingIntents apart,
        // so the Recordings screen needs its own code.
        private const val REQUEST_OPEN_APP = 9
        private const val REQUEST_CANCEL = 10
        private const val REQUEST_OPEN_RECORDINGS = 11

        private const val PROGRESS_MAX = 1000

        /**
         * WorkManager's foreground service, declared in the manifest with type dataSync.
         * Re-check [removeLeftoverProgress] against WorkManager's sources on every androidx-work bump (written for 2.12.0).
         */
        internal const val FOREGROUND_SERVICE = "androidx.work.impl.foreground.SystemForegroundService"
    }

    private val foreground = ForegroundHolds(remove = ::stopServiceAndCancelProgress)

    fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            NotificationChannel(CHANNEL_UPLOAD, context.getString(R.string.app_upload_notification_channel), NotificationManager.IMPORTANCE_LOW)
                .apply {
                    setSound(null, null)
                    enableLights(false)
                    enableVibration(false)
                    setShowBadge(false)
                }
                .let { manager.createNotificationChannel(it) }
            NotificationChannel(
                CHANNEL_UPLOAD_ERROR,
                context.getString(R.string.app_upload_notification_channel_error),
                NotificationManager.IMPORTANCE_DEFAULT
            )
                .apply {
                    setSound(null, null)
                    enableLights(false)
                    enableVibration(false)
                }
                .let { manager.createNotificationChannel(it) }
        }.onFailure { XLog.w(getLog("createChannels", "${it.message}"), it) }
    }

    /** [fraction] of the file is sent; [remaining] files of the queue wait after it. */
    fun progress(fileName: String, fraction: Float, remaining: Int): Notification {
        val cancelPendingIntent = PendingIntent.getBroadcast(
            context, REQUEST_CANCEL, Intent(context, UploadCancelReceiver::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_UPLOAD)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSmallIcon(R.drawable.ic_notification_small_24dp)
            .setContentTitle(context.getString(R.string.app_upload_notification_title, fileName))
            .setContentText(context.getString(R.string.app_upload_notification_remaining, remaining))
            .setProgress(PROGRESS_MAX, (fraction * PROGRESS_MAX).toInt(), false)
            .setContentIntent(openAppPendingIntent())
            .addAction(NotificationCompat.Action(null, context.getString(R.string.app_upload_notification_cancel), cancelPendingIntent))
            .build()
    }

    fun showProgress(notification: Notification) = show(ID_PROGRESS) { notification }

    fun cancelProgress() {
        runCatching { notificationHelper.cancelNotification(ID_PROGRESS) }
            .onFailure { XLog.w(getLog("cancelProgress", "${it.message}"), it) }
    }

    /** Taken by a run right before it asks WorkManager for the foreground; the run releases it when it ends. */
    fun holdForeground(): ForegroundHolds.Hold = foreground.take()

    /**
     * Removes the progress notification unless a run of this process holds the foreground. When the process dies in the
     * foreground, the system restarts WorkManager's foreground service with the run's start requests, which post the run's
     * first notification again, held by the service, which [cancelProgress] cannot remove; WorkManager stops that service
     * only when a run of its own process leaves the foreground. So the service is stopped here, and the notification
     * cancelled too: requests a stopped service still handles post it as a plain one.
     */
    fun removeLeftoverProgress() {
        runCatching { foreground.removeLeftover() }
            .onFailure { XLog.w(getLog("removeLeftoverProgress", "${it.message}"), it) }
    }

    private fun stopServiceAndCancelProgress() {
        val wasRunning = runCatching { context.stopService(Intent().setClassName(context, FOREGROUND_SERVICE)) }
            .onFailure { XLog.w(getLog("stopServiceAndCancelProgress", "stopService: ${it.message}"), it) }
            .getOrDefault(false)
        if (wasRunning) XLog.i(getLog("stopServiceAndCancelProgress", "Stopped a foreground service no run holds"))
        cancelProgress()
    }

    /** The paired stream's failed files; [FailureNotice.None] removes the notification. Tapping it opens the Recordings screen. */
    fun showFailures(notice: FailureNotice) {
        when (notice) {
            FailureNotice.None -> runCatching { notificationHelper.cancelNotification(ID_ERROR) }
                .onFailure { XLog.w(getLog("showFailures", "${it.message}"), it) }

            is FailureNotice.Single -> show(ID_ERROR) {
                error(
                    context.getString(R.string.app_upload_notification_failed_title, notice.fileName),
                    notice.failure.message(context, notice.detail),
                    openRecordingsPendingIntent()
                )
            }

            is FailureNotice.Count -> show(ID_ERROR) {
                error(
                    context.resources.getQuantityString(R.plurals.app_upload_notification_failed_count, notice.count, notice.count),
                    message = null,
                    openRecordingsPendingIntent()
                )
            }
        }
    }

    /** The server answered `401`: the queue stays put until the phone is paired again. */
    fun showUnauthorized() = show(ID_ERROR) {
        error(
            context.getString(R.string.app_upload_notification_stopped_title),
            context.getString(R.string.app_pairing_error_invalid_token),
            openAppPendingIntent()
        )
    }

    // Without POST_NOTIFICATIONS (API 33+) nothing is posted; the app asks for it on launch.
    private fun show(id: Int, build: () -> Notification) {
        runCatching {
            if (notificationHelper.notificationPermissionGranted(context).not()) {
                XLog.i(getLog("show", "No notification permission. Skipping $id."))
                return
            }
            notificationHelper.showNotification(id, build())
        }.onFailure { XLog.w(getLog("show", "$id: ${it.message}"), it) }
    }

    private fun openAppPendingIntent(): PendingIntent =
        PendingIntent.getActivity(context, REQUEST_OPEN_APP, SingleActivity.getIntent(context), PendingIntent.FLAG_IMMUTABLE)

    private fun openRecordingsPendingIntent(): PendingIntent = PendingIntent.getActivity(
        context,
        REQUEST_OPEN_RECORDINGS,
        SingleActivity.getIntent(context).putExtra(SingleActivity.EXTRA_OPEN_RECORDINGS, true),
        PendingIntent.FLAG_IMMUTABLE
    )

    private fun error(title: String, message: String?, contentIntent: PendingIntent): Notification =
        NotificationCompat.Builder(context, CHANNEL_UPLOAD_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_ERROR)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(true)
            .setAutoCancel(true)
            .setSmallIcon(R.drawable.ic_notification_small_24dp)
            .setContentTitle(title)
            .apply { if (message != null) setContentText(message).setStyle(NotificationCompat.BigTextStyle().bigText(message)) }
            .setContentIntent(contentIntent)
            .build()
}

/**
 * The runs of this process that asked WorkManager for the foreground. [remove] (WorkManager's foreground service
 * and the progress notification) runs only while none did: a run takes its hold before it asks, and the two never
 * interleave, so a service a run is starting is never stopped before it reaches the foreground (Android would crash the
 * process for that), and no notification of a run is removed.
 *
 * The count is this process's own: it is right only while every run, WorkManager's foreground service and every caller of
 * [removeLeftover] share the app's one process (no `android:process`).
 */
internal class ForegroundHolds(private val remove: () -> Unit) {
    private var holds = 0

    /** A run is about to ask for the foreground; it releases the hold when it ends. */
    @Synchronized
    fun take(): Hold {
        holds++
        return Hold()
    }

    /** Runs [remove] unless a run holds the foreground; `true` when it ran. */
    @Synchronized
    fun removeLeftover(): Boolean {
        if (holds > 0) return false
        remove()
        return true
    }

    inner class Hold {
        private var released = false

        fun release() = synchronized(this@ForegroundHolds) {
            if (released.not()) {
                released = true
                holds--
            }
        }
    }
}

/** The error notification of the paired stream's failed files (one names its file and reason, more are counted). */
internal sealed interface FailureNotice {
    data object None : FailureNotice
    data class Single(val fileName: String, val failure: UploadFailure, val detail: String) : FailureNotice
    data class Count(val count: Int) : FailureNotice

    companion object {
        /** [failed] are the records [failedOf] picks. */
        fun of(failed: List<UploadRecord>): FailureNotice = when (failed.size) {
            0 -> None
            1 -> failed.single().let { Single(it.fileName, it.failure ?: UploadFailure.UNEXPECTED, it.failureDetail) }
            else -> Count(failed.size)
        }
    }
}

/** The FAILED records of [streamId], the ones the Recordings screen shows as errors; none without a paired stream. */
internal fun UploadRecords.failedOf(streamId: String?): List<UploadRecord> =
    if (streamId.isNullOrBlank()) emptyList() else records.filter { it.streamId == streamId && it.status == UploadStatus.FAILED }
