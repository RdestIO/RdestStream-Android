package info.dvkr.screenstream.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.R
import info.dvkr.screenstream.SingleActivity
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.notification.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * Posts [ServerRecordingController.changes]: a silent heads-up that removes itself after [TIMEOUT_MS] (API 26+), each
 * one in place of the last. App-scoped, started once from ScreenStreamApp.onCreate.
 */
internal class ServerRecordingNotifier(
    private val context: Context,
    private val serverRecording: ServerRecordingController,
    private val notificationHelper: NotificationHelper,
) {
    private companion object {
        private const val CHANNEL_SERVER_RECORDING = "info.dvkr.screenstream.NOTIFICATION_CHANNEL_SERVER_RECORDING_ALERT"

        // 500/510 local recording; 600/610 recording upload.
        private const val NOTIFICATION_ID = 520
        private const val TIMEOUT_MS = 1_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    internal fun start() {
        XLog.d(getLog("start"))
        createChannel()
        serverRecording.changes
            .onEach(::show)
            .catch { XLog.e(this@ServerRecordingNotifier.getLog("changes.catch: ${it.message}"), it) }
            .launchIn(scope)
    }

    // Without POST_NOTIFICATIONS (API 33+) nothing is posted.
    private fun show(change: ServerRecordingChange.Notify) {
        if (notificationHelper.notificationPermissionGranted(context).not()) {
            XLog.i(getLog("show", "No notification permission. Skipping $change."))
            return
        }
        runCatching { notificationHelper.showNotification(NOTIFICATION_ID, notification(change.enabled)) }
            .onFailure { XLog.w(getLog("show", "${it.message}"), it) }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            NotificationChannel(
                CHANNEL_SERVER_RECORDING,
                context.getString(R.string.app_server_recording_notification_channel),
                NotificationManager.IMPORTANCE_HIGH
            )
                .apply {
                    setSound(null, null)
                    enableLights(false)
                    enableVibration(false)
                    setShowBadge(false)
                }
                .let { manager.createNotificationChannel(it) }
        }.onFailure { XLog.w(getLog("createChannel", "${it.message}"), it) }
    }

    private fun notification(enabled: Boolean): Notification =
        NotificationCompat.Builder(context, CHANNEL_SERVER_RECORDING)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_STATUS)
            // No setSilent(true): on API 26+ it puts the notification in a muted group, which never peeks. The
            // channel has no sound and no vibration.
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setSmallIcon(R.drawable.ic_notification_recording_24dp)
            .setContentTitle(
                context.getString(if (enabled) R.string.app_server_recording_notification_on else R.string.app_server_recording_notification_off)
            )
            .setTimeoutAfter(TIMEOUT_MS)
            .setContentIntent(PendingIntent.getActivity(context, 8, SingleActivity.getIntent(context), PendingIntent.FLAG_IMMUTABLE))
            .build()
}
