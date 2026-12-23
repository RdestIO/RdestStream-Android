package info.dvkr.screenstream.localrecording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.R
import info.dvkr.screenstream.SingleActivity
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.StreamingModuleManager
import info.dvkr.screenstream.common.notification.NotificationHelper
import info.dvkr.screenstream.recording.RecordingController
import info.dvkr.screenstream.recording.RecordingError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/**
 * The recording's own notifications, apart from the streaming service's foreground one: "recording" with a stop
 * action while a recording runs next to a stream, and the error a recording ended with. In record-only the streaming
 * service's notification is the recording's (its Stop ends the recording); it is also what is left after unpairing,
 * which stops the stream. App-scoped, started once from ScreenStreamApp.onCreate.
 */
internal class RecordingNotifier(
    private val context: Context,
    private val recordingController: RecordingController,
    private val streamingModulesManager: StreamingModuleManager,
    private val notificationHelper: NotificationHelper,
) {
    private companion object {
        private const val CHANNEL_RECORDING = "info.dvkr.screenstream.NOTIFICATION_CHANNEL_RECORDING"
        private const val CHANNEL_RECORDING_ERROR = "info.dvkr.screenstream.NOTIFICATION_CHANNEL_RECORDING_ERROR"

        // 200/210 WebRTC, 300/310 RTSP, 400/401 the overlay and the grabber window.
        private const val NOTIFICATION_ID_RECORDING = 500
        private const val NOTIFICATION_ID_ERROR = 510
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun start() {
        if (recordingController.isSupported.not()) return
        XLog.d(getLog("start"))
        createChannels()
        val plan = RecordingNotificationPlan()
        val streaming = streamingModulesManager.activeModuleStateFlow
            .flatMapLatest { module -> module?.isStreaming ?: flowOf(false) }
            .distinctUntilChanged()
        combine(recordingController.state, streaming) { state, isStreaming -> state to isStreaming }
            .onEach { (state, isStreaming) -> plan.next(state, isStreaming).forEach(::apply) }
            .catch { XLog.e(getLog("state.catch: ${it.message}"), it) }
            .launchIn(scope)
    }

    private fun apply(action: RecordingNotificationPlan.Action) {
        when (action) {
            is RecordingNotificationPlan.Action.ShowOngoing ->
                show(NOTIFICATION_ID_RECORDING) { ongoingNotification(action.startedAtElapsedRealtimeMs, action.noSound, action.saving) }

            RecordingNotificationPlan.Action.CancelOngoing -> cancel(NOTIFICATION_ID_RECORDING)
            is RecordingNotificationPlan.Action.ShowError -> show(NOTIFICATION_ID_ERROR) { errorNotification(action.error) }
            RecordingNotificationPlan.Action.CancelError -> cancel(NOTIFICATION_ID_ERROR)
        }
    }

    // Without POST_NOTIFICATIONS (API 33+) nothing is posted; the app asks for it on launch.
    private fun show(id: Int, build: () -> Notification) {
        if (notificationHelper.notificationPermissionGranted(context).not()) {
            XLog.i(getLog("show", "No notification permission. Skipping $id."))
            return
        }
        runCatching { notificationHelper.showNotification(id, build()) }
            .onFailure { XLog.w(getLog("show", "$id: ${it.message}"), it) }
    }

    private fun cancel(id: Int) {
        runCatching { notificationHelper.cancelNotification(id) }
            .onFailure { XLog.w(getLog("cancel", "$id: ${it.message}"), it) }
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            NotificationChannel(CHANNEL_RECORDING, context.getString(R.string.app_recording_notification_channel), NotificationManager.IMPORTANCE_LOW)
                .apply {
                    setSound(null, null)
                    enableLights(false)
                    enableVibration(false)
                    setShowBadge(false)
                }
                .let { manager.createNotificationChannel(it) }
            NotificationChannel(
                CHANNEL_RECORDING_ERROR,
                context.getString(R.string.app_recording_notification_channel_error),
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

    private fun openAppPendingIntent(): PendingIntent =
        PendingIntent.getActivity(context, 6, SingleActivity.getIntent(context), PendingIntent.FLAG_IMMUTABLE)

    private fun openFolderSettingPendingIntent(): PendingIntent = PendingIntent.getActivity(
        context,
        14,
        SingleActivity.getIntent(context).putExtra(SingleActivity.EXTRA_OPEN_RECORDING_FOLDER, true),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    // [saving]: the file is being saved; no clock.
    private fun ongoingNotification(startedAtElapsedRealtimeMs: Long, noSound: Boolean, saving: Boolean): Notification {
        val startedAtWallClockMs = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - startedAtElapsedRealtimeMs)
        val stopPendingIntent = PendingIntent.getBroadcast(
            context,
            7,
            Intent(context, RecordingStopReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(context, CHANNEL_RECORDING)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOngoing(true)
            .setSmallIcon(R.drawable.ic_notification_recording_24dp)
            .setContentTitle(context.getString(R.string.app_recording_notification_title))
            .apply { if (noSound) setContentText(context.getString(R.string.app_recording_no_sound)) }
            .setWhen(startedAtWallClockMs)
            .setShowWhen(saving.not())
            .setUsesChronometer(saving.not())
            .setContentIntent(openAppPendingIntent())
            .addAction(NotificationCompat.Action(null, context.getString(R.string.app_recording_notification_stop), stopPendingIntent))
            .build()
    }

    private fun errorNotification(error: RecordingError): Notification {
        val message = context.getString(error.messageRes())
        return NotificationCompat.Builder(context, CHANNEL_RECORDING_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_ERROR)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setSilent(true)
            .setAutoCancel(true)
            .setSmallIcon(R.drawable.ic_notification_recording_24dp)
            .setContentTitle(context.getString(R.string.app_recording_notification_error_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(if (error.offersFolderChoice()) openFolderSettingPendingIntent() else openAppPendingIntent())
            .build()
    }
}
